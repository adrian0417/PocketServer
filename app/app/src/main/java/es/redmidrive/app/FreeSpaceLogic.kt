package es.redmidrive.app

import java.util.Base64
import java.util.Locale

/**
 * «Liberar espacio en el realme con seguridad» (v1.15.0): lógica pura,
 * sin Android, para decidir qué originales locales pueden salir del
 * teléfono porque el servidor ya guarda ese contenido exacto.
 *
 * Contrato servidor (autenticado, solo archivos vivos):
 * `GET /api/files/live-hashes?cursor=&limit=` →
 * `{items:[{sha256,size,favorite,taken_at,backup_confirmed,
 * object_verified}], next_cursor}`.
 *
 * Regla de oro: un archivo local solo es candidato si su SHA-256 exacto
 * aparece vivo en el servidor, con el mismo tamaño y con
 * `object_verified=true` (el objeto físico de NestStore se ha comprobado).
 * «Verificado en el servidor» NO es backup externo: si `backup_confirmed`
 * es false, al liberar quedará una sola copia, la de NestStore, y la UI lo
 * dice antes de confirmar.
 */

/** Una fila de `/api/files/live-hashes` (archivo vivo en el servidor). */
data class ServerLiveHash(
    val sha256: String,
    val size: Long,
    val favorite: Boolean,
    val takenAtSec: Long?,
    val backupConfirmed: Boolean,
    val objectVerified: Boolean
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ServerLiveHash? {
            val sha = (map["sha256"] as? String)
                ?.trim()?.lowercase()
                ?.takeIf { TakenAtReconcileLogic.isSha256(it) }
                ?: return null
            val size = (map["size"] as? Number)?.toLong()
                ?.takeIf { it > 0 } ?: return null
            return ServerLiveHash(
                sha256 = sha,
                size = size,
                favorite = map["favorite"] as? Boolean ?: false,
                takenAtSec = (map["taken_at"] as? Number)?.toLong()
                    ?.takeIf { it > 0 },
                backupConfirmed = map["backup_confirmed"] as? Boolean
                    ?: false,
                // Sin declaración explícita no hay verificación: un
                // servidor que omita el campo nunca habilita borrados.
                objectVerified = map["object_verified"] as? Boolean
                    ?: false
            )
        }
    }
}

/** Página de `/api/files/live-hashes` con cursor opaco. */
data class LiveHashPage(
    val items: List<ServerLiveHash>,
    val nextCursor: String?
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): LiveHashPage {
            val raw = map["items"] as? List<*> ?: emptyList<Any?>()
            val items = raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(ServerLiveHash::fromMap)
            }
            val cursor = (map["next_cursor"] as? String)
                ?.takeIf { it.isNotBlank() }
            return LiveHashPage(items, cursor)
        }

        fun fromJson(json: org.json.JSONObject): LiveHashPage =
            fromMap(json.toMap())
    }
}

/** Archivo local MediaStore tal como lo vio el escaneo (sin URI). */
data class FreeSpaceLocalItem(
    val kind: StateDb.MediaKind,
    val mediaId: Long,
    val name: String,
    val size: Long,
    val modifiedSec: Long,
    val dateAddedSec: Long,
    val mime: String,
    /** Ruta relativa MediaStore (p. ej. DCIM/Camera); "" = raíz. */
    val folder: String,
    val takenAtSec: Long? = null
) {
    /** Identidad local estable dentro de la selección. */
    val key: String get() = "${kind.name}:$mediaId"

    val folderLabel: String
        get() = folder.trim('/').ifEmpty { "Raíz / sin carpeta" }

    val typeLabel: String get() = FileType.category(name, mime)

    /**
     * Fecha que manda para «reciente» y desglose: captura si se conoce;
     * si no, cuándo entró en el teléfono; en último caso modificación.
     * 0 = sin fecha utilizable (no cuenta como reciente).
     */
    val effectiveDateSec: Long
        get() = takenAtSec?.takeIf { it > 0 }
            ?: dateAddedSec.takeIf { it > 0 }
            ?: modifiedSec.takeIf { it > 0 }
            ?: 0L
}

/** Archivo local con su SHA-256 ya conocido o calculado. */
data class FreeSpaceHashedLocal(
    val item: FreeSpaceLocalItem,
    val sha256: String
)

/**
 * Candidato a liberar: el contenido exacto (hash + tamaño) está vivo y
 * verificado en el servidor. [server] ya viene fusionado si el servidor
 * tiene duplicados vivos del mismo contenido.
 */
data class FreeSpaceCandidate(
    val local: FreeSpaceLocalItem,
    val sha256: String,
    val server: ServerLiveHash
) {
    val key: String get() = local.key
    val size: Long get() = local.size
    val favorite: Boolean get() = server.favorite
    val backupConfirmed: Boolean get() = server.backupConfirmed
}

/** Protecciones por defecto: favoritos y últimos 30 días se quedan. */
data class FreeSpaceProtections(
    val keepFavorites: Boolean = true,
    val keepRecent30Days: Boolean = true
)

/** Cómo sale el original del teléfono; siempre con diálogo del sistema. */
enum class FreeSpaceMethod {
    /** MediaStore.createTrashRequest (API 30+): papelera del sistema. */
    TRASH,

    /** MediaStore.createDeleteRequest (API 30+): borrado definitivo. */
    DELETE
}

/** Motivo por el que un seleccionado sale en la revalidación previa. */
enum class FreeSpaceExclusion {
    MISSING_LOCAL,
    CHANGED_LOCAL,
    HASH_CHANGED,
    NOT_LIVE_ON_SERVER,
    SERVER_NOT_VERIFIED,
    NOW_PROTECTED
}

data class FreeSpaceExcluded(
    val candidate: FreeSpaceCandidate,
    val reason: FreeSpaceExclusion
) {
    val reasonLabel: String
        get() = when (reason) {
            FreeSpaceExclusion.MISSING_LOCAL ->
                "ya no está en el teléfono"
            FreeSpaceExclusion.CHANGED_LOCAL ->
                "cambió de tamaño o fecha de modificación"
            FreeSpaceExclusion.HASH_CHANGED ->
                "su contenido ya no coincide con el de NestStore"
            FreeSpaceExclusion.NOT_LIVE_ON_SERVER ->
                "ya no está vivo en el servidor"
            FreeSpaceExclusion.SERVER_NOT_VERIFIED ->
                "el objeto de NestStore ya no consta verificado"
            FreeSpaceExclusion.NOW_PROTECTED ->
                "ahora está protegido (favorito/reciente)"
        }
}

/** Resultado de revalidar la selección justo antes de pedir el borrado. */
data class FreeSpaceRevalidation(
    /** Siguen siendo liberables, con datos frescos del servidor. */
    val kept: List<FreeSpaceCandidate>,
    val excluded: List<FreeSpaceExcluded>
) {
    val changed: Boolean get() = excluded.isNotEmpty()
}

/** Fila de desglose (carpeta/tipo/fecha) con recuento y tamaño exactos. */
data class FreeSpaceBreakdownEntry(
    val label: String,
    val count: Int,
    val bytes: Long
)

/** Resumen exacto de un conjunto de candidatos (total o selección). */
data class FreeSpaceSummary(
    val count: Int,
    val bytes: Long,
    val byFolder: List<FreeSpaceBreakdownEntry>,
    val byType: List<FreeSpaceBreakdownEntry>,
    val byAge: List<FreeSpaceBreakdownEntry>,
    val favoriteCount: Int,
    val favoriteBytes: Long,
    val recentCount: Int,
    val recentBytes: Long,
    /** Sin copia externa confirmada: quedaría solo la copia de NestStore. */
    val withoutBackupCount: Int,
    val withoutBackupBytes: Long,
    val withBackupCount: Int,
    val withBackupBytes: Long,
    val oldestSec: Long?,
    val newestSec: Long?
) {
    companion object {
        val EMPTY = FreeSpaceSummary(
            0, 0, emptyList(), emptyList(), emptyList(),
            0, 0, 0, 0, 0, 0, 0, 0, null, null
        )
    }
}

/** Grupo por carpeta local para seleccionar de golpe o abrir archivos. */
data class FreeSpaceGroup(
    val folderLabel: String,
    val candidates: List<FreeSpaceCandidate>
) {
    val count: Int get() = candidates.size
    val bytes: Long get() = candidates.sumOf { it.size }
}

/** Observación tras el diálogo del sistema: ¿sigue en la biblioteca? */
data class FreeSpaceObservation(
    val candidate: FreeSpaceCandidate,
    /** true = sigue presente; false = ya no; null = no se pudo comprobar. */
    val existsAfter: Boolean?
)

/** Informe final, también con cancelación o fallos parciales. */
data class FreeSpaceOutcome(
    val method: FreeSpaceMethod,
    /**
     * El diálogo del sistema terminó en OK (false = cancelado/falló;
     * null = comprobación posterior sin código, p. ej. tras morir el
     * proceso con el diálogo abierto).
     */
    val systemConfirmed: Boolean?,
    val removed: List<FreeSpaceCandidate>,
    val stillPresent: List<FreeSpaceCandidate>,
    val unknown: List<FreeSpaceCandidate>
) {
    val removedBytes: Long get() = removed.sumOf { it.size }
    val stillPresentBytes: Long get() = stillPresent.sumOf { it.size }
    val unknownBytes: Long get() = unknown.sumOf { it.size }
    val totalCount: Int
        get() = removed.size + stillPresent.size + unknown.size
    val partial: Boolean
        get() = stillPresent.isNotEmpty() || unknown.isNotEmpty()
}

/**
 * Petición de borrado ya lanzada al sistema, persistida para poder
 * verificar el resultado aunque el proceso muera con el diálogo abierto.
 */
data class FreeSpacePending(
    val method: FreeSpaceMethod,
    val startedAtMs: Long,
    val candidates: List<FreeSpaceCandidate>
)

object FreeSpaceLogic {

    const val RECENT_DAYS = 30L
    const val RECENT_WINDOW_SEC = RECENT_DAYS * 86_400L

    /** Palabra exigida además del resumen para el borrado definitivo. */
    const val DELETE_CONFIRM_WORD = "BORRAR"

    /** Tamaño de página al pedir hashes vivos (como el resto de listados). */
    const val LIVE_HASH_PAGE_SIZE = 200

    /**
     * SHA guardado reutilizable sin rehashear: el registro local describe
     * este mismo archivo (tipo+id+tamaño+mtime) y el hash es válido. La
     * selección final se rehashea igualmente antes de borrar, así que la
     * caché solo ahorra trabajo en el escaneo, nunca decide el borrado.
     */
    fun cachedSha256(
        recordKind: StateDb.MediaKind?,
        recordMediaId: Long?,
        recordSize: Long?,
        recordModifiedSec: Long?,
        recordSha256: String?,
        item: FreeSpaceLocalItem
    ): String? {
        if (recordKind != item.kind || recordMediaId != item.mediaId) {
            return null
        }
        if (recordSize != item.size ||
            recordModifiedSec != item.modifiedSec
        ) {
            return null
        }
        return recordSha256?.trim()?.lowercase()
            ?.takeIf { TakenAtReconcileLogic.isSha256(it) }
    }

    /**
     * Fusiona duplicados vivos del servidor con el mismo contenido
     * (hash+tamaño): basta una copia viva verificada para conservar el
     * contenido, pero un favorito en cualquiera protege, y el backup
     * externo cuenta si alguna copia del contenido está confirmada.
     */
    fun mergeServerHashes(
        hashes: List<ServerLiveHash>
    ): Map<String, ServerLiveHash> {
        val merged = linkedMapOf<String, ServerLiveHash>()
        for (hash in hashes) {
            val key = "${hash.sha256}:${hash.size}"
            val previous = merged[key]
            merged[key] = if (previous == null) {
                hash
            } else {
                ServerLiveHash(
                    sha256 = hash.sha256,
                    size = hash.size,
                    favorite = previous.favorite || hash.favorite,
                    takenAtSec = listOfNotNull(
                        previous.takenAtSec, hash.takenAtSec
                    ).minOrNull(),
                    backupConfirmed = previous.backupConfirmed ||
                        hash.backupConfirmed,
                    objectVerified = previous.objectVerified ||
                        hash.objectVerified
                )
            }
        }
        return merged
    }

    /**
     * Cruza locales hasheados con el servidor: candidato solo con hash
     * exacto, mismo tamaño y objeto verificado. Orden: mayor tamaño
     * primero (lo que más libera, arriba), desempate estable por nombre.
     */
    fun matchCandidates(
        locals: List<FreeSpaceHashedLocal>,
        serverHashes: List<ServerLiveHash>
    ): List<FreeSpaceCandidate> {
        val server = mergeServerHashes(serverHashes)
        val seen = mutableSetOf<String>()
        val out = mutableListOf<FreeSpaceCandidate>()
        for (local in locals) {
            if (!seen.add(local.item.key)) continue
            val sha = local.sha256.trim().lowercase()
            if (!TakenAtReconcileLogic.isSha256(sha)) continue
            val match = server["$sha:${local.item.size}"] ?: continue
            if (!match.objectVerified) continue
            out += FreeSpaceCandidate(local.item, sha, match)
        }
        return out.sortedWith(
            compareByDescending<FreeSpaceCandidate> { it.size }
                .thenBy { it.local.name.lowercase(Locale.ROOT) }
                .thenBy { it.key }
        )
    }

    /** Reciente = fecha efectiva dentro de los últimos 30 días (o futura). */
    fun isRecent(candidate: FreeSpaceCandidate, nowSec: Long): Boolean {
        val date = candidate.local.effectiveDateSec
        if (date <= 0) return false
        return date >= nowSec - RECENT_WINDOW_SEC
    }

    fun isProtected(
        candidate: FreeSpaceCandidate,
        protections: FreeSpaceProtections,
        nowSec: Long
    ): Boolean =
        (protections.keepFavorites && candidate.favorite) ||
            (protections.keepRecent30Days && isRecent(candidate, nowSec))

    /** Selección inicial: todo lo no protegido. */
    fun defaultSelection(
        candidates: List<FreeSpaceCandidate>,
        protections: FreeSpaceProtections,
        nowSec: Long
    ): Set<String> = candidates
        .filterNot { isProtected(it, protections, nowSec) }
        .map { it.key }
        .toSet()

    /**
     * Al activar una protección, lo protegido sale de la selección. Al
     * desactivarla NO se selecciona nada automáticamente: incluir
     * favoritos/recientes exige tocar el grupo o el archivo.
     */
    fun applyProtections(
        selected: Set<String>,
        candidates: List<FreeSpaceCandidate>,
        protections: FreeSpaceProtections,
        nowSec: Long
    ): Set<String> {
        val protectedKeys = candidates
            .filter { isProtected(it, protections, nowSec) }
            .map { it.key }
            .toSet()
        return selected - protectedKeys
    }

    /** Marca/desmarca un archivo; un protegido nunca entra seleccionado. */
    fun toggleCandidate(
        selected: Set<String>,
        candidate: FreeSpaceCandidate,
        protections: FreeSpaceProtections,
        nowSec: Long,
        select: Boolean
    ): Set<String> = when {
        !select -> selected - candidate.key
        isProtected(candidate, protections, nowSec) -> selected
        else -> selected + candidate.key
    }

    /** Marca/desmarca un grupo entero respetando las protecciones. */
    fun toggleGroup(
        selected: Set<String>,
        group: List<FreeSpaceCandidate>,
        protections: FreeSpaceProtections,
        nowSec: Long,
        select: Boolean
    ): Set<String> {
        val keys = group.map { it.key }.toSet()
        if (!select) return selected - keys
        val selectable = group
            .filterNot { isProtected(it, protections, nowSec) }
            .map { it.key }
            .toSet()
        return selected + selectable
    }

    /** Grupos por carpeta, mayor tamaño total primero. */
    fun groups(
        candidates: List<FreeSpaceCandidate>
    ): List<FreeSpaceGroup> = candidates
        .groupBy { it.local.folderLabel }
        .map { (folder, items) -> FreeSpaceGroup(folder, items) }
        .sortedWith(
            compareByDescending<FreeSpaceGroup> { it.bytes }
                .thenBy { it.folderLabel.lowercase(Locale.ROOT) }
        )

    /** Tramo de antigüedad para el desglose por fecha. */
    fun ageBucketLabel(effectiveDateSec: Long, nowSec: Long): String {
        if (effectiveDateSec <= 0) return "Sin fecha"
        val ageDays = (nowSec - effectiveDateSec) / 86_400L
        return when {
            ageDays < 0 -> "Últimos 30 días"
            ageDays <= 30 -> "Últimos 30 días"
            ageDays <= 90 -> "31–90 días"
            ageDays <= 365 -> "91 días – 1 año"
            else -> "Más de 1 año"
        }
    }

    private val AGE_ORDER = listOf(
        "Últimos 30 días", "31–90 días", "91 días – 1 año",
        "Más de 1 año", "Sin fecha"
    )

    private fun breakdown(
        candidates: List<FreeSpaceCandidate>,
        labelOf: (FreeSpaceCandidate) -> String,
        order: List<String>? = null
    ): List<FreeSpaceBreakdownEntry> {
        val entries = candidates
            .groupBy(labelOf)
            .map { (label, items) ->
                FreeSpaceBreakdownEntry(
                    label, items.size, items.sumOf { it.size }
                )
            }
        return if (order != null) {
            entries.sortedBy { entry ->
                order.indexOf(entry.label).takeIf { it >= 0 }
                    ?: order.size
            }
        } else {
            entries.sortedWith(
                compareByDescending<FreeSpaceBreakdownEntry> { it.bytes }
                    .thenBy { it.label.lowercase(Locale.ROOT) }
            )
        }
    }

    /** Resumen exacto con desgloses y avisos de favorito/reciente/backup. */
    fun summarize(
        candidates: List<FreeSpaceCandidate>,
        nowSec: Long
    ): FreeSpaceSummary {
        if (candidates.isEmpty()) return FreeSpaceSummary.EMPTY
        val favorites = candidates.filter { it.favorite }
        val recent = candidates.filter { isRecent(it, nowSec) }
        val withoutBackup = candidates.filterNot { it.backupConfirmed }
        val withBackup = candidates.filter { it.backupConfirmed }
        val dates = candidates
            .map { it.local.effectiveDateSec }
            .filter { it > 0 }
        return FreeSpaceSummary(
            count = candidates.size,
            bytes = candidates.sumOf { it.size },
            byFolder = breakdown(candidates, { it.local.folderLabel }),
            byType = breakdown(candidates, { it.local.typeLabel }),
            byAge = breakdown(
                candidates,
                { ageBucketLabel(it.local.effectiveDateSec, nowSec) },
                AGE_ORDER
            ),
            favoriteCount = favorites.size,
            favoriteBytes = favorites.sumOf { it.size },
            recentCount = recent.size,
            recentBytes = recent.sumOf { it.size },
            withoutBackupCount = withoutBackup.size,
            withoutBackupBytes = withoutBackup.sumOf { it.size },
            withBackupCount = withBackup.size,
            withBackupBytes = withBackup.sumOf { it.size },
            oldestSec = dates.minOrNull(),
            newestSec = dates.maxOrNull()
        )
    }

    /**
     * Revalidación completa justo antes de pedir el borrado al sistema:
     * cada seleccionado debe seguir existiendo localmente con el mismo
     * id/tamaño/mtime, su SHA-256 recalculado debe ser el mismo, y el
     * servidor debe seguir teniéndolo vivo y verificado con ese tamaño.
     * Lo que no cumpla sale con su motivo; nunca se borra «por si acaso».
     *
     * [currentLocals] = foto fresca de MediaStore por clave;
     * [recomputedSha256] = hash recalculado por clave (ausente = no se
     * pudo leer); [freshServerHashes] = live-hashes recién pedido.
     */
    fun revalidate(
        selected: List<FreeSpaceCandidate>,
        currentLocals: Map<String, FreeSpaceLocalItem>,
        recomputedSha256: Map<String, String?>,
        freshServerHashes: List<ServerLiveHash>,
        protections: FreeSpaceProtections,
        nowSec: Long
    ): FreeSpaceRevalidation {
        val server = mergeServerHashes(freshServerHashes)
        val kept = mutableListOf<FreeSpaceCandidate>()
        val excluded = mutableListOf<FreeSpaceExcluded>()
        for (candidate in selected) {
            val current = currentLocals[candidate.key]
            val reason = when {
                current == null -> FreeSpaceExclusion.MISSING_LOCAL
                current.size != candidate.local.size ||
                    current.modifiedSec != candidate.local.modifiedSec ->
                    FreeSpaceExclusion.CHANGED_LOCAL
                recomputedSha256[candidate.key]
                    ?.trim()?.lowercase() != candidate.sha256 ->
                    FreeSpaceExclusion.HASH_CHANGED
                else -> {
                    val fresh = server[
                        "${candidate.sha256}:${candidate.local.size}"
                    ]
                    when {
                        fresh == null ->
                            FreeSpaceExclusion.NOT_LIVE_ON_SERVER
                        !fresh.objectVerified ->
                            FreeSpaceExclusion.SERVER_NOT_VERIFIED
                        else -> null
                    }
                }
            }
            if (reason != null) {
                excluded += FreeSpaceExcluded(candidate, reason)
                continue
            }
            // Datos frescos del servidor (favorito/backup pueden haber
            // cambiado desde el escaneo) y foto local fresca.
            val fresh = server.getValue(
                "${candidate.sha256}:${candidate.local.size}"
            )
            val updated = candidate.copy(
                local = current!!,
                server = fresh
            )
            if (isProtected(updated, protections, nowSec)) {
                excluded += FreeSpaceExcluded(
                    updated, FreeSpaceExclusion.NOW_PROTECTED
                )
            } else {
                kept += updated
            }
        }
        return FreeSpaceRevalidation(kept, excluded)
    }

    /** Clasifica el resultado verificando existencia, no el resultCode. */
    fun outcome(
        method: FreeSpaceMethod,
        systemConfirmed: Boolean?,
        observations: List<FreeSpaceObservation>
    ): FreeSpaceOutcome = FreeSpaceOutcome(
        method = method,
        systemConfirmed = systemConfirmed,
        removed = observations
            .filter { it.existsAfter == false }
            .map { it.candidate },
        stillPresent = observations
            .filter { it.existsAfter == true }
            .map { it.candidate },
        unknown = observations
            .filter { it.existsAfter == null }
            .map { it.candidate }
    )

    /**
     * Confirmación reforzada: hace falta marcar el acuse de recibo y, si
     * el método es borrado definitivo, escribir además [DELETE_CONFIRM_WORD].
     */
    fun confirmationEnabled(
        method: FreeSpaceMethod,
        acknowledged: Boolean,
        typedWord: String
    ): Boolean = acknowledged && when (method) {
        FreeSpaceMethod.TRASH -> true
        FreeSpaceMethod.DELETE ->
            typedWord.trim().uppercase(Locale.ROOT) == DELETE_CONFIRM_WORD
    }

    fun methodLabel(method: FreeSpaceMethod): String = when (method) {
        FreeSpaceMethod.TRASH -> "papelera del sistema"
        FreeSpaceMethod.DELETE -> "borrado definitivo"
    }

    /**
     * Texto exacto de la confirmación reforzada. [formatBytes] y
     * [formatDate] llegan de la UI para no duplicar formatos.
     */
    fun confirmationText(
        summary: FreeSpaceSummary,
        method: FreeSpaceMethod,
        formatBytes: (Long) -> String,
        formatDate: (Long) -> String
    ): String = buildString {
        append(
            "Se pedirán a Android ${summary.count} archivo(s) " +
                "(${formatBytes(summary.bytes)}) para " +
                "${methodLabel(method)} en este teléfono. " +
                "El diálogo final lo muestra el sistema; nada se borra " +
                "en silencio.\n\n"
        )
        append("Por carpeta:\n")
        summary.byFolder.forEach { entry ->
            append(
                "• ${entry.label}: ${entry.count} · " +
                    "${formatBytes(entry.bytes)}\n"
            )
        }
        append("Por tipo: ")
        append(
            summary.byType.joinToString(", ") { entry ->
                "${entry.label} ${entry.count} (${formatBytes(entry.bytes)})"
            }
        )
        append("\nPor fecha: ")
        append(
            summary.byAge.joinToString(", ") { entry ->
                "${entry.label} ${entry.count} (${formatBytes(entry.bytes)})"
            }
        )
        if (summary.oldestSec != null && summary.newestSec != null) {
            append(
                "\nFechas: ${formatDate(summary.oldestSec)} – " +
                    formatDate(summary.newestSec)
            )
        }
        if (summary.favoriteCount > 0) {
            append(
                "\nIncluye ${summary.favoriteCount} favorito(s) " +
                    "(${formatBytes(summary.favoriteBytes)})."
            )
        }
        if (summary.recentCount > 0) {
            append(
                "\nIncluye ${summary.recentCount} de los últimos " +
                    "$RECENT_DAYS días (${formatBytes(summary.recentBytes)})."
            )
        }
        append(
            "\n\nEl contenido exacto está vivo y verificado en el servidor, " +
                "pero eso no es un backup externo."
        )
        if (summary.withoutBackupCount > 0) {
            append(
                "\n⚠ ${summary.withoutBackupCount} archivo(s) " +
                    "(${formatBytes(summary.withoutBackupBytes)}) no " +
                    "tienen copia externa confirmada: tras liberar " +
                    "quedará una sola copia, la de NestStore."
            )
        }
        if (summary.withBackupCount > 0) {
            append(
                "\n${summary.withBackupCount} archivo(s) " +
                    "(${formatBytes(summary.withBackupBytes)}) sí " +
                    "tienen copia externa confirmada."
            )
        }
        when (method) {
            FreeSpaceMethod.TRASH -> append(
                "\n\nEspacio estimado: ${formatBytes(summary.bytes)}, " +
                    "pero la papelera del sistema puede no liberarlo " +
                    "hasta vaciarla o que expire (unos 30 días). " +
                    "Mientras tanto puedes restaurarlos desde la " +
                    "galería del sistema."
            )
            FreeSpaceMethod.DELETE -> append(
                "\n\nEspacio estimado a liberar: " +
                    "${formatBytes(summary.bytes)}. El borrado es " +
                    "definitivo en este teléfono: la única copia " +
                    "restante será la de NestStore" +
                    if (summary.withoutBackupCount > 0) {
                        " (sin backup externo en parte de la selección)."
                    } else {
                        " y su copia externa confirmada."
                    }
            )
        }
    }

    /** Informe final tras verificar existencia archivo a archivo. */
    fun outcomeText(
        outcome: FreeSpaceOutcome,
        formatBytes: (Long) -> String
    ): String = buildString {
        if (outcome.systemConfirmed == null) {
            append("Comprobación posterior de una liberación anterior. ")
        }
        if (outcome.systemConfirmed == false && outcome.removed.isEmpty()) {
            append(
                "El diálogo del sistema se canceló o no se confirmó: " +
                    "no se ha liberado nada."
            )
        } else {
            append(
                "Liberados de la biblioteca: ${outcome.removed.size} " +
                    "archivo(s) (${formatBytes(outcome.removedBytes)})."
            )
            if (outcome.systemConfirmed == false) {
                append(
                    " El diálogo no terminó en OK, pero la comprobación " +
                        "archivo a archivo manda sobre el código devuelto."
                )
            }
        }
        if (outcome.stillPresent.isNotEmpty()) {
            append(
                "\nSiguen en el teléfono: ${outcome.stillPresent.size} " +
                    "(${formatBytes(outcome.stillPresentBytes)}): " +
                    outcome.stillPresent.take(5)
                        .joinToString(", ") { it.local.name } +
                    if (outcome.stillPresent.size > 5) "…" else ""
            )
        }
        if (outcome.unknown.isNotEmpty()) {
            append(
                "\nNo se pudo comprobar: ${outcome.unknown.size} " +
                    "(${formatBytes(outcome.unknownBytes)}). Vuelve a " +
                    "escanear antes de reintentar."
            )
        }
        when (outcome.method) {
            FreeSpaceMethod.TRASH -> if (outcome.removed.isNotEmpty()) {
                append(
                    "\nEspacio estimado: " +
                        "${formatBytes(outcome.removedBytes)}, pero la " +
                        "papelera del sistema puede no liberarlo hasta " +
                        "vaciarla o que expire. Si restauras algo desde " +
                        "la papelera, la sincronización no lo duplicará: " +
                        "ya consta subido y el servidor deduplica por " +
                        "SHA-256."
                )
            }
            FreeSpaceMethod.DELETE -> if (outcome.removed.isNotEmpty()) {
                append(
                    "\nEspacio estimado liberado: " +
                        "${formatBytes(outcome.removedBytes)}."
                )
            }
        }
    }

    // ---- Petición pendiente persistida (sobrevive a muerte del proceso) ----

    /**
     * Codifica la petición lanzada al sistema. El nombre viaja en
     * Base64 para que tabuladores/saltos no rompan el formato; no hay
     * secretos (ni frase ni token), solo identidad local + hash.
     */
    fun encodePending(pending: FreeSpacePending): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = listOf(
            "v1", pending.method.name, pending.startedAtMs.toString()
        ).joinToString("\t")
        val lines = pending.candidates.map { candidate ->
            listOf(
                candidate.local.kind.name,
                candidate.local.mediaId.toString(),
                candidate.local.size.toString(),
                candidate.local.modifiedSec.toString(),
                candidate.local.dateAddedSec.toString(),
                candidate.sha256,
                encoder.encodeToString(
                    candidate.local.name.toByteArray(Charsets.UTF_8)
                ),
                encoder.encodeToString(
                    candidate.local.folder.toByteArray(Charsets.UTF_8)
                ),
                encoder.encodeToString(
                    candidate.local.mime.toByteArray(Charsets.UTF_8)
                ),
                candidate.local.takenAtSec?.toString() ?: "",
                if (candidate.favorite) "1" else "0",
                if (candidate.backupConfirmed) "1" else "0"
            ).joinToString("\t")
        }
        return (listOf(header) + lines).joinToString("\n")
    }

    /** Decodifica; null si el formato no es el esperado (no se adivina). */
    fun decodePending(raw: String?): FreeSpacePending? {
        if (raw.isNullOrBlank()) return null
        val decoder = Base64.getUrlDecoder()
        return try {
            val lines = raw.lines().filter { it.isNotBlank() }
            val header = lines.firstOrNull()?.split("\t") ?: return null
            if (header.size != 3 || header[0] != "v1") return null
            val method = FreeSpaceMethod.valueOf(header[1])
            val startedAtMs = header[2].toLong()
            val candidates = lines.drop(1).map { line ->
                val fields = line.split("\t")
                require(fields.size == 12)
                val kind = StateDb.MediaKind.valueOf(fields[0])
                val size = fields[2].toLong()
                val sha = fields[5].trim().lowercase()
                require(TakenAtReconcileLogic.isSha256(sha))
                FreeSpaceCandidate(
                    local = FreeSpaceLocalItem(
                        kind = kind,
                        mediaId = fields[1].toLong(),
                        name = String(
                            decoder.decode(fields[6]), Charsets.UTF_8
                        ),
                        size = size,
                        modifiedSec = fields[3].toLong(),
                        dateAddedSec = fields[4].toLong(),
                        mime = String(
                            decoder.decode(fields[8]), Charsets.UTF_8
                        ),
                        folder = String(
                            decoder.decode(fields[7]), Charsets.UTF_8
                        ),
                        takenAtSec = fields[9].toLongOrNull()
                    ),
                    sha256 = sha,
                    server = ServerLiveHash(
                        sha256 = sha,
                        size = size,
                        favorite = fields[10] == "1",
                        takenAtSec = fields[9].toLongOrNull(),
                        backupConfirmed = fields[11] == "1",
                        objectVerified = true
                    )
                )
            }
            if (candidates.isEmpty()) null
            else FreeSpacePending(method, startedAtMs, candidates)
        } catch (e: Exception) {
            null
        }
    }
}

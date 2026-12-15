package es.redmidrive.app

import android.content.Context
import java.util.concurrent.CancellationException
import es.redmidrive.app.i18n.I18n

/**
 * Reconciliación local de `taken_at` sin resubir (v1.13.1).
 *
 * Contrato servidor:
 * `POST /api/files/taken-at/reconcile`
 * `{"items":[{"sha256","taken_at","source":"mediastore"|"date_modified"}]}`
 * → `{matched, updated, skipped, unknown}`. El servidor decide por
 * prioridad de fuente si actualiza; la app solo aporta la fecha local
 * emparejada por SHA-256, nunca sube el archivo ni activa el histórico.
 *
 * Orden para no hashear indiscriminadamente:
 * 1. DONE sin cambios con SHA guardado en [StateDb] (pasada ligera
 *    automática tras actualizar, sin hash masivo).
 * 2. Otros registros sin cambios con SHA ya conocido (reutilizado).
 * 3. Solo en la pasada completa manual: SHA calculado al momento del
 *    resto de detectados con fecha, con progreso y cancelación.
 */

/** Un ítem del lote que viaja al servidor. */
data class TakenAtReconcileItem(
    val sha256: String,
    val takenAtSec: Long,
    /** `mediastore` (DATE_TAKEN fiable) o `date_modified` (fallback). */
    val source: String
)

/** Recuentos de un lote o de la pasada entera, tal como los da el servidor. */
data class TakenAtReconcileCounts(
    val matched: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val unknown: Int = 0
) {
    operator fun plus(other: TakenAtReconcileCounts): TakenAtReconcileCounts =
        TakenAtReconcileCounts(
            matched + other.matched,
            updated + other.updated,
            skipped + other.skipped,
            unknown + other.unknown
        )

    companion object {
        fun fromMap(map: Map<String, Any?>): TakenAtReconcileCounts {
            fun count(key: String): Int =
                (map[key] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
            return TakenAtReconcileCounts(
                matched = count("matched"),
                updated = count("updated"),
                skipped = count("skipped"),
                unknown = count("unknown")
            )
        }
    }
}

/** Etiquetas en español de `taken_source` para el detalle. */
object TakenSourceLabels {
    fun label(source: String?): String = when (source?.trim()?.lowercase()) {
        "exif" -> "EXIF"
        "mediastore" -> "MediaStore"
        "container" -> "vídeo"
        "pdf" -> "PDF"
        "filename" -> "nombre"
        "date_modified" -> "modificación local"
        "capture" -> "captura"
        "upload" -> "subida"
        else -> "desconocida"
    }
}

/** Progreso de una pasada: unidades = ítems enviados o hasheados. */
data class TakenAtReconcileProgress(
    val phase: String,
    val done: Int,
    val total: Int,
    val detail: String
)

/** Resultado completo de una pasada (también si se canceló o falló a medias). */
data class TakenAtReconcileSummary(
    val scanned: Int = 0,
    val sent: Int = 0,
    val counts: TakenAtReconcileCounts = TakenAtReconcileCounts(),
    val hashed: Int = 0,
    /** Duplicados locales (mismo SHA) no reenviados. */
    val deduped: Int = 0,
    /** Sin fecha utilizable o audio/archivo solo con DATE_MODIFIED. */
    val excluded: Int = 0,
    /** No se pudieron leer al hashear (permiso, archivo movido…). */
    val unreadable: Int = 0,
    /** Cambiaron entre el escaneo y el hash: no se envía una fecha dudosa. */
    val changedDuringHash: Int = 0,
    val cancelled: Boolean = false,
    val error: String? = null,
    val notes: List<String> = emptyList()
)

/**
 * Candidato puro: un ítem MediaStore con su fecha/fuente y el registro
 * local que lo empareja (si existe). Sin Android: se prueba en unit tests.
 */
data class TakenAtCandidate(
    val kind: StateDb.MediaKind,
    val mediaId: Long,
    val name: String,
    val size: Long,
    val modifiedSec: Long,
    val takenAtSec: Long?,
    val takenSource: String?,
    val recordStatus: StateDb.Status? = null,
    val recordSha256: String? = null,
    val recordSize: Long? = null,
    val recordModifiedSec: Long? = null
) {
    val key: String get() = "${kind.name}:$mediaId"
    val done: Boolean get() = recordStatus == StateDb.Status.DONE

    /** El registro describe este mismo contenido (tamaño y modificación). */
    val unchanged: Boolean
        get() = recordSize == size && recordModifiedSec == modifiedSec

    /** SHA guardado reutilizable sin hashear: registro sin cambios y SHA válido. */
    val knownSha256: String?
        get() = recordSha256
            ?.trim()?.lowercase()
            ?.takeIf { unchanged && TakenAtReconcileLogic.isSha256(it) }
}

/** Plan puro de una pasada: qué va primero y qué necesitaría hash. */
data class TakenAtReconcilePlan(
    /** DONE con SHA: la única fase de la pasada ligera automática. */
    val doneKnown: List<TakenAtReconcileItem>,
    /** SHA ya conocido de registros no DONE sin cambios. */
    val otherKnown: List<TakenAtReconcileItem>,
    /** Detectados con fecha sin SHA reutilizable (solo pasada completa). */
    val needsHash: List<TakenAtCandidate>,
    val excluded: Int,
    val deduped: Int
)

object TakenAtReconcileLogic {

    const val BATCH_SIZE = 200
    const val SOURCE_MEDIASTORE = "mediastore"
    const val SOURCE_DATE_MODIFIED = "date_modified"

    private val SHA256_REGEX = Regex("[0-9a-f]{64}")

    fun isSha256(value: String?): Boolean =
        value != null && SHA256_REGEX.matches(value.trim().lowercase())

    /**
     * Fecha utilizable para reconciliar: imágenes/vídeos aceptan
     * DATE_TAKEN (`mediastore`) y el fallback DATE_MODIFIED etiquetado
     * como tal; audio/archivos solo si hay DATE_TAKEN fiable, porque su
     * DATE_MODIFIED no es una captura y el servidor ya extrae
     * contenedor/PDF/nombre de esos archivos.
     */
    fun eligible(candidate: TakenAtCandidate, nowSec: Long): Boolean {
        val taken = candidate.takenAtSec ?: return false
        if (taken !in 1..nowSec) return false
        return when (candidate.takenSource) {
            SOURCE_MEDIASTORE -> true
            SOURCE_DATE_MODIFIED ->
                candidate.kind == StateDb.MediaKind.IMAGE ||
                    candidate.kind == StateDb.MediaKind.VIDEO
            else -> false
        }
    }

    /** Fiabilidad de la fuente local: DATE_TAKEN manda sobre el fallback. */
    fun sourceRank(source: String?): Int = when (source) {
        SOURCE_MEDIASTORE -> 2
        SOURCE_DATE_MODIFIED -> 1
        else -> 0
    }

    /**
     * ¿[candidate] aporta una fecha mejor que [current] para el mismo
     * contenido? Fuente más fiable, o misma fuente y fecha más antigua
     * (la copia original frente a una copia posterior).
     */
    fun isBetter(
        candidate: TakenAtReconcileItem,
        current: TakenAtReconcileItem
    ): Boolean {
        val rank = sourceRank(candidate.source) - sourceRank(current.source)
        if (rank != 0) return rank > 0
        return candidate.takenAtSec < current.takenAtSec
    }

    /**
     * Selección y orden de la pasada. Los SHA conocidos se deduplican
     * quedándose con la mejor fecha; un SHA presente en un DONE va en la
     * primera fase aunque otro duplicado aporte la fecha elegida.
     */
    fun plan(
        candidates: List<TakenAtCandidate>,
        nowSec: Long
    ): TakenAtReconcilePlan {
        var excluded = 0
        var deduped = 0
        // Mismo ítem detectado dos veces (colecciones solapadas): una vez.
        val unique = linkedMapOf<String, TakenAtCandidate>()
        for (candidate in candidates) {
            val previous = unique[candidate.key]
            if (previous == null) {
                unique[candidate.key] = candidate
            } else {
                deduped++
                if (sourceRank(candidate.takenSource) >
                    sourceRank(previous.takenSource)
                ) {
                    unique[candidate.key] = candidate
                }
            }
        }
        val knownBySha = linkedMapOf<String, Pair<TakenAtReconcileItem, Boolean>>()
        val needsHash = mutableListOf<TakenAtCandidate>()
        for (candidate in unique.values) {
            if (!eligible(candidate, nowSec)) {
                excluded++
                continue
            }
            val sha = candidate.knownSha256
            if (sha == null) {
                needsHash += candidate
                continue
            }
            val item = TakenAtReconcileItem(
                sha, candidate.takenAtSec!!, candidate.takenSource!!
            )
            val previous = knownBySha[sha]
            if (previous == null) {
                knownBySha[sha] = item to candidate.done
            } else {
                deduped++
                val best = if (isBetter(item, previous.first)) item else previous.first
                knownBySha[sha] = best to (previous.second || candidate.done)
            }
        }
        // Hash: primero los DONE sin SHA (casi seguro en el servidor),
        // después el resto en orden de escaneo (estable).
        val orderedNeedsHash = needsHash.sortedBy { candidate ->
            when {
                candidate.done && candidate.unchanged -> 0
                candidate.recordStatus != null -> 1
                else -> 2
            }
        }
        return TakenAtReconcilePlan(
            doneKnown = knownBySha.values.filter { it.second }.map { it.first },
            otherKnown = knownBySha.values.filter { !it.second }.map { it.first },
            needsHash = orderedNeedsHash,
            excluded = excluded,
            deduped = deduped
        )
    }

    /** Lotes de [BATCH_SIZE] como máximo, en orden. */
    fun batches(
        items: List<TakenAtReconcileItem>,
        batchSize: Int = BATCH_SIZE
    ): List<List<TakenAtReconcileItem>> =
        items.chunked(batchSize.coerceAtLeast(1))

    /** Cuerpo puro del POST, listo para serializar a JSON. */
    fun payload(items: List<TakenAtReconcileItem>): Map<String, Any?> =
        mapOf(
            "items" to items.map { item ->
                mapOf<String, Any?>(
                    "sha256" to item.sha256,
                    "taken_at" to item.takenAtSec,
                    "source" to item.source
                )
            }
        )

    /** Resumen en español para Sincronización, con lo que el servidor dijo. */
    fun summaryText(summary: TakenAtReconcileSummary): String = buildString {
        if (summary.cancelled) append("Recuperación de fechas cancelada. ")
        append(
            "Fechas originales: ${summary.counts.updated} actualizados, " +
                "${summary.counts.skipped} ya correctos, " +
                "${summary.counts.unknown} no encontrados en el servidor"
        )
        if (summary.sent == 0) append(" (nada que enviar)")
        append(".")
        if (summary.hashed > 0) {
            append(" SHA-256 calculado en ${summary.hashed} archivos locales.")
        }
        if (summary.unreadable > 0) {
            append(" ${summary.unreadable} no se pudieron leer.")
        }
        if (summary.changedDuringHash > 0) {
            append(
                " ${summary.changedDuringHash} cambiaron durante la pasada" +
                    " y se omitieron."
            )
        }
        summary.error?.let { append(" Error: $it") }
        summary.notes.forEach { append("\n$it") }
    }

    /**
     * Resumen guardado (canónico en español) -> idioma actual como
     * plantilla completa. Sin esto, la traducción por fragmentos
     * mezclaba «Fechas originales… on the server» (captura v1.52.0).
     */
    fun displaySummary(
        text: String, locale: String = I18n.current
    ): String {
        if (locale != "en" || text.isBlank()) return text
        val match = Regex(
            """^(Recuperación de fechas cancelada\. )?""" +
                """Fechas originales: (\d+) actualizados, """ +
                """(\d+) ya correctos, (\d+) no encontrados """ +
                """en el servidor( \(nada que enviar\))?\.(.*)$""",
            RegexOption.DOT_MATCHES_ALL
        ).matchEntire(text.trim()) ?: return I18n.translateUiText(
            text, locale)
        val suffix = match.groupValues[6]
            .replace(
                Regex(""" SHA-256 calculado en (\d+) archivos locales\."""),
                " SHA-256 computed for $1 local files.")
            .replace(
                Regex(""" (\d+) no se pudieron leer\."""),
                " $1 could not be read.")
            .replace(
                Regex(
                    """ (\d+) cambiaron durante la pasada y se omitieron\."""),
                " $1 changed during the pass and were skipped.")
        return buildString {
            if (match.groupValues[1].isNotBlank()) {
                append("Date recovery cancelled. ")
            }
            append(I18n.t(
                "dates.summary", locale, match.groupValues[2],
                match.groupValues[3], match.groupValues[4]))
            if (match.groupValues[5].isNotBlank()) {
                append(" (nothing to send)")
            }
            append(".").append(suffix)
        }
    }
}

/**
 * Ejecutor Android de la pasada: escanea MediaStore completo (sin corte
 * de histórico ni filtros de subida: no sube nada), cruza con [StateDb]
 * y envía lotes por [sendBatch] (el cliente verificado del repositorio).
 */
class TakenAtReconciler(private val context: Context) {

    enum class Mode {
        /** Solo DONE con SHA guardado: sin hash, tras actualizar/conectar. */
        LIGHT,

        /** Pasada completa manual: incluye hashear el resto detectado. */
        FULL
    }

    fun run(
        mode: Mode,
        sendBatch: (List<TakenAtReconcileItem>) -> TakenAtReconcileCounts,
        isCancelled: () -> Boolean = { false },
        onProgress: (TakenAtReconcileProgress) -> Unit = {}
    ): TakenAtReconcileSummary {
        onProgress(
            TakenAtReconcileProgress(
                "Escaneando", 0, 0, "Buscando fechas en este teléfono…"
            )
        )
        val catalog = MediaCatalog.scan(
            context, StateDb.MediaKind.entries.toSet()
        )
        val db = StateDb(context)
        val records = db.allRecords().associateBy { it.kind to it.mediaId }
        val itemsByKey = catalog.items.associateBy { "${it.kind.name}:${it.mediaId}" }
        val candidates = catalog.items.map { item ->
            val record = records[item.kind to item.mediaId]
            TakenAtCandidate(
                kind = item.kind,
                mediaId = item.mediaId,
                name = item.name,
                size = item.size,
                modifiedSec = item.modifiedSec,
                takenAtSec = item.takenAtSec,
                takenSource = item.takenSource,
                recordStatus = record?.status,
                recordSha256 = record?.sha256,
                recordSize = record?.size,
                recordModifiedSec = record?.modifiedSec
            )
        }
        val plan = TakenAtReconcileLogic.plan(
            candidates, System.currentTimeMillis() / 1000
        )
        val knownPhases = when (mode) {
            Mode.LIGHT -> listOf(
                "Fechas ya conocidas" to plan.doneKnown
            )
            Mode.FULL -> listOf(
                "Fechas ya conocidas" to plan.doneKnown,
                "Fechas ya conocidas" to plan.otherKnown
            )
        }
        val hashCandidates = if (mode == Mode.FULL) plan.needsHash else emptyList()
        val total = knownPhases.sumOf { it.second.size } + hashCandidates.size

        var sent = 0
        var counts = TakenAtReconcileCounts()
        var hashed = 0
        var deduped = plan.deduped
        var unreadable = 0
        var changedDuringHash = 0
        var doneUnits = 0
        val sentBestBySha = mutableMapOf<String, TakenAtReconcileItem>()

        fun summary(cancelled: Boolean = false, error: String? = null) =
            TakenAtReconcileSummary(
                scanned = catalog.items.size,
                sent = sent,
                counts = counts,
                hashed = hashed,
                deduped = deduped,
                excluded = plan.excluded,
                unreadable = unreadable,
                changedDuringHash = changedDuringHash,
                cancelled = cancelled,
                error = error,
                notes = catalog.notes
            )

        fun send(items: List<TakenAtReconcileItem>, phase: String): Boolean {
            for (batch in TakenAtReconcileLogic.batches(items)) {
                if (isCancelled()) return false
                counts += sendBatch(batch)
                sent += batch.size
                batch.forEach { sentBestBySha[it.sha256] = it }
                doneUnits += batch.size
                onProgress(
                    TakenAtReconcileProgress(
                        phase, doneUnits, total,
                        "Enviadas $sent fechas a NestStore…"
                    )
                )
            }
            return true
        }

        try {
            for ((phase, items) in knownPhases) {
                if (!send(items, phase)) return summary(cancelled = true)
            }
            if (hashCandidates.isEmpty()) return summary()

            // Pasada completa: hash secuencial reutilizando el del
            // uploader, enviando cada lote de 200 en cuanto se llena.
            val uploader = ResumableUploader(context)
            val pending = mutableListOf<TakenAtReconcileItem>()
            for (candidate in hashCandidates) {
                if (isCancelled()) return summary(cancelled = true)
                val item = itemsByKey[candidate.key] ?: continue
                onProgress(
                    TakenAtReconcileProgress(
                        "Calculando SHA-256", doneUnits, total,
                        "Calculando SHA-256 de ${candidate.name}…"
                    )
                )
                val scanned = try {
                    uploader.sha256(item.uri, isCancelled)
                } catch (e: CancellationException) {
                    return summary(cancelled = true)
                } catch (e: Exception) {
                    unreadable++
                    doneUnits++
                    continue
                }
                hashed++
                doneUnits++
                if (scanned.second != candidate.size) {
                    changedDuringHash++
                    continue
                }
                // DONE sin SHA: guardar el calculado para no rehashear
                // en la próxima pasada. El resto no se marca de ninguna
                // forma: reconciliar no es subir ni activar histórico.
                if (candidate.done && candidate.unchanged) {
                    records[candidate.kind to candidate.mediaId]?.let { record ->
                        db.upsert(record.copy(sha256 = scanned.first))
                    }
                }
                val reconcileItem = TakenAtReconcileItem(
                    scanned.first, candidate.takenAtSec!!, candidate.takenSource!!
                )
                val previous = sentBestBySha[reconcileItem.sha256]
                if (previous != null &&
                    !TakenAtReconcileLogic.isBetter(reconcileItem, previous)
                ) {
                    deduped++
                    continue
                }
                // Si mejora a un duplicado ya enviado, se reenvía: el
                // servidor aplica su prioridad y cuenta el resultado.
                sentBestBySha[reconcileItem.sha256] = reconcileItem
                pending += reconcileItem
                if (pending.size >= TakenAtReconcileLogic.BATCH_SIZE) {
                    val batch = pending.toList()
                    pending.clear()
                    // Las unidades ya contaron al hashear; send() suma
                    // las suyas, así que se descuentan antes.
                    doneUnits -= batch.size
                    if (!send(batch, "Enviando fechas")) {
                        return summary(cancelled = true)
                    }
                }
            }
            if (pending.isNotEmpty()) {
                if (isCancelled()) return summary(cancelled = true)
                val batch = pending.toList()
                doneUnits -= batch.size
                if (!send(batch, "Enviando fechas")) {
                    return summary(cancelled = true)
                }
            }
            return summary()
        } catch (e: CancellationException) {
            return summary(cancelled = true)
        } catch (e: Exception) {
            // Fallo a medias (red, servidor viejo sin la ruta…): se
            // devuelve lo ya hecho con el error, sin reintento ciego.
            return summary(error = e.message ?: "error desconocido")
        }
    }
}

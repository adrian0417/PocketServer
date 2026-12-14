package es.redmidrive.app.cleanup

import es.redmidrive.app.DetailLogic
import es.redmidrive.app.DriveFile
import es.redmidrive.app.Responsive
import es.redmidrive.app.TakenSourceLabels
import es.redmidrive.app.UiLogic

/**
 * Comparación visual de duplicados exactos (v1.23.0): lógica pura.
 *
 * Solo duplicados exactos por SHA-256 (mismo contenido byte a byte).
 * No hay similitud visual/perceptual: dos fotos parecidas con hashes
 * distintos nunca aparecen aquí.
 *
 * Recomendación de conservación, en este orden de peso:
 * favorito > álbumes > carpeta principal > fecha original conocida >
 * copia más antigua (subida). Adrian puede conservar una o varias;
 * la acción a papelera exige al menos una conservada y al menos una
 * repetida, y siempre confirmación exacta previa. Es papelera lógica
 * recuperable: nunca purga ni automático.
 */

/** Copia del grupo con si sus álbumes ya se cargaron del detalle. */
data class CompareCopy(
    val file: DriveFile,
    /** False mientras no se cargó el detalle (álbumes desconocidos). */
    val albumsKnown: Boolean = false
)

enum class CompareLayout {
    /** Dos copias lado a lado (ancho suficiente). */
    SIDE_BY_SIDE,

    /** Copias apiladas (vertical/estrecho/fuente grande). */
    STACKED,

    /** >2 copias: carrusel horizontal, referencia primero. */
    CAROUSEL
}

data class KeepRecommendation(
    val fileId: String,
    /** Motivos legibles de la recomendada, en orden de peso. */
    val reasons: List<String>,
    /** Explicación completa lista para la UI. */
    val explanation: String
)

object DuplicateCompareLogic {

    /** Carpetas «de paso»: no cuentan como carpeta principal. */
    private val GENERIC_FOLDERS = setOf(
        "download", "downloads", "descargas", "whatsapp",
        "whatsapp images", "whatsapp video", "telegram",
        "telegram images", "screenshots", "capturas",
        "copia", "copias", "duplicados", "temp", "tmp",
        "cache", ".trashed", "recibidos", "received"
    )

    /**
     * Layout según ventana y nº de copias. Lado a lado solo con
     * ancho real para dos previews legibles (≥600 dp) y fuente no
     * grande; en vertical/estrecho se apila. Con >2, carrusel en
     * ancho y lista apilada en estrecho, siempre con la referencia
     * elegida primero.
     */
    fun layout(window: Responsive.Window, copies: Int): CompareLayout =
        when {
            copies > 2 ->
                if (window.widthDp >= 600 && !window.largeFont) {
                    CompareLayout.CAROUSEL
                } else {
                    CompareLayout.STACKED
                }
            window.widthDp >= 600 && !window.largeFont ->
                CompareLayout.SIDE_BY_SIDE
            else -> CompareLayout.STACKED
        }

    /** Alto de la preview grande según layout y ventana. */
    fun previewHeightDp(
        window: Responsive.Window,
        layout: CompareLayout
    ): Int = when (layout) {
        CompareLayout.SIDE_BY_SIDE ->
            (window.heightDp * 0.42f).toInt().coerceIn(200, 380)
        CompareLayout.CAROUSEL -> 260
        CompareLayout.STACKED ->
            (window.heightDp * 0.36f).toInt().coerceIn(220, 360)
    }

    /** Ancho de tarjeta en carrusel: legible sin tapar la siguiente. */
    fun carouselCardWidthDp(window: Responsive.Window): Int =
        (window.widthDp * 0.72f).toInt().coerceIn(280, 420)

    /** ¿Carpeta principal (nombrada y no «de paso»)? */
    fun isMainFolder(folder: String): Boolean {
        val segments = folder.split('/')
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        return segments.none { it.lowercase() in GENERIC_FOLDERS }
    }

    /** Puntuación de conservación; desempate: más antigua, luego id. */
    fun keepScore(copy: CompareCopy): Int {
        val file = copy.file
        // Pesos lexicográficos: ningún nivel inferior supera al
        // superior (favorito > álbumes > carpeta > fecha original).
        var score = 0
        if (file.favorite) score += 1000
        if (copy.albumsKnown) {
            score += minOf(file.albums.size, 3) * 100
        }
        if (isMainFolder(file.folder)) score += 40
        if (file.hasCaptureDate) score += 10
        return score
    }

    /** Motivos de conservación de una copia, en orden de peso. */
    fun keepReasons(copy: CompareCopy, oldestId: String?): List<String> {
        val file = copy.file
        val reasons = mutableListOf<String>()
        if (file.favorite) reasons += "es favorita"
        if (copy.albumsKnown && file.albums.isNotEmpty()) {
            val names = file.albums.joinToString(", ") { "«${it.name}»" }
            reasons += if (file.albums.size == 1) {
                "está en el álbum $names"
            } else {
                "está en ${file.albums.size} álbumes ($names)"
            }
        }
        if (isMainFolder(file.folder)) {
            reasons += "está en la carpeta principal " +
                "«${UiLogic.breadcrumb(file.folder)}»"
        }
        if (file.hasCaptureDate) {
            reasons += "conserva la fecha original"
        }
        if (file.id == oldestId) reasons += "es la copia más antigua"
        return reasons
    }

    /** Orden de preferencia: puntuación, antigüedad, id estable. */
    fun ranked(copies: List<CompareCopy>): List<CompareCopy> =
        copies.sortedWith(
            compareByDescending<CompareCopy> { keepScore(it) }
                .thenBy { it.file.createdAtSec }
                .thenBy { it.file.id }
        )

    fun recommend(copies: List<CompareCopy>): KeepRecommendation? {
        if (copies.isEmpty()) return null
        val oldestId = copies.minWithOrNull(
            compareBy<CompareCopy> { it.file.createdAtSec }
                .thenBy { it.file.id }
        )?.file?.id
        val best = ranked(copies).first()
        val reasons = keepReasons(best, oldestId)
        val explanation = buildString {
            append("Se recomienda conservar «${best.file.name}»")
            append(
                " (${UiLogic.breadcrumb(best.file.folder)})")
            if (reasons.isNotEmpty()) {
                append(" porque ")
                append(reasons.joinToString(", "))
                append(".")
            } else {
                append(": ninguna copia es favorita, está en un " +
                    "álbum o en carpeta principal, así que se " +
                    "propone la más antigua.")
            }
            append(
                " Criterio: favorito > álbumes > carpeta " +
                    "principal > fecha original > más antigua. " +
                    "Puedes conservar una o varias copias.")
        }
        return KeepRecommendation(best.file.id, reasons, explanation)
    }

    /**
     * Orden de presentación: la referencia elegida primero y el
     * resto en orden de preferencia. Sin referencia válida, orden
     * de preferencia completo.
     */
    fun ordered(
        copies: List<CompareCopy>,
        referenceId: String?
    ): List<CompareCopy> {
        val sorted = ranked(copies)
        val reference = sorted.firstOrNull { it.file.id == referenceId }
            ?: return sorted
        return listOf(reference) +
            sorted.filter { it.file.id != reference.file.id }
    }

    /**
     * Filas de metadatos comparables de una copia. Formatos
     * inyectados para probar sin Android. Honesto con lo que falta:
     * sin fecha original se dice, no se disfraza la subida.
     */
    fun metadataLines(
        copy: CompareCopy,
        formatBytes: (Long) -> String,
        formatDate: (Long) -> String
    ): List<Pair<String, String>> {
        val file = copy.file
        val lines = mutableListOf<Pair<String, String>>()
        lines += "Nombre" to file.name
        lines += "Carpeta" to UiLogic.breadcrumb(file.folder)
        lines += "Álbumes" to when {
            !copy.albumsKnown -> "cargando…"
            file.albums.isEmpty() -> "ninguno"
            else -> file.albums.joinToString(", ") { it.name }
        }
        lines += "Favorito" to if (file.favorite) "sí ★" else "no"
        lines += "Fecha original" to if (file.hasCaptureDate) {
            formatDate(file.takenAtSec!!)
        } else {
            "no consta"
        }
        lines += "Subida" to formatDate(file.createdAtSec)
        DetailLogic.dimensions(file.width, file.height)
            ?.let { lines += "Dimensiones" to it }
        DetailLogic.duration(file.durationMs)
            ?.let { lines += "Duración" to it }
        lines += "Tipo" to file.typeLabel
        lines += "Tamaño" to formatBytes(file.size)
        lines += "SHA-256" to DetailLogic.shortHash(file.sha256)
        lines += "Origen" to UiLogic.breadcrumb(file.folder) +
            " · fecha: " + TakenSourceLabels.label(file.takenSource)
        return lines
    }

    /**
     * Texto exacto de confirmación: nº, nombres con carpeta,
     * tamaño lógico, qué se conserva y la verdad sobre el espacio
     * físico (objeto compartido por SHA: 0 ahora y 0 al purgar la
     * papelera mientras quede una copia viva).
     */
    fun confirmationText(
        copies: List<CompareCopy>,
        selection: DuplicateSelection,
        formatBytes: (Long) -> String
    ): String {
        val byId = copies.associateBy { it.file.id }
        val trash = selection.trashIds.mapNotNull { byId[it]?.file }
        val keep = selection.keepIds.mapNotNull { byId[it]?.file }
        return buildString {
            append(
                "Se moverán a la papelera lógica " +
                    "${trash.size} copia(s) repetida(s) " +
                    "(${formatBytes(selection.trashBytes)} " +
                    "lógicos):\n")
            for (file in trash) {
                append(
                    "• ${file.name} · " +
                        "${UiLogic.breadcrumb(file.folder)} " +
                        "(${formatBytes(file.size)})\n")
            }
            append("\nSe conserva(n) ${keep.size} copia(s):\n")
            for (file in keep) {
                append(
                    "• ${file.name} · " +
                        "${UiLogic.breadcrumb(file.folder)}\n")
            }
            append(
                "\nEs borrado lógico recuperable desde Papelera: " +
                    "no se purga nada y no es automático.\n")
            append(
                "Espacio físico: todas comparten el mismo objeto " +
                    "por SHA-256, así que moverlas libera 0 bytes " +
                    "ahora; y purgarlas de la papelera seguirá " +
                    "liberando 0 mientras quede una copia viva " +
                    "con ese contenido.")
        }
    }
}

/**
 * Selección conservar/repetidas de un grupo. Invariantes: nunca se
 * puede desmarcar la última conservada (siempre queda ≥1 viva) y
 * la acción solo es válida con ≥1 repetida. El servidor refuerza
 * la misma guarda (keep_one_copy_required).
 */
class DuplicateSelection(
    copies: List<CompareCopy>,
    initialKeepIds: Set<String>
) {
    private val files: List<DriveFile> = copies.map { it.file }
    private val allIds: Set<String> = files.map { it.id }.toSet()
    private val keep: MutableSet<String> =
        initialKeepIds.intersect(allIds).toMutableSet()
            .ifEmpty {
                files.firstOrNull()?.let { mutableSetOf(it.id) }
                    ?: mutableSetOf()
            }

    /** Ids conservados en orden del grupo. */
    val keepIds: List<String>
        get() = files.map { it.id }.filter { it in keep }

    /** Ids que irían a la papelera, en orden del grupo. */
    val trashIds: List<String>
        get() = files.map { it.id }.filter { it !in keep }

    val trashBytes: Long
        get() = files.filter { it.id !in keep }.sumOf { it.size }

    val keepBytes: Long
        get() = files.filter { it.id in keep }.sumOf { it.size }

    fun isKept(fileId: String): Boolean = fileId in keep

    /**
     * Alterna conservar una copia. Devuelve el error a mostrar si
     * se intenta desmarcar la última conservada; null si se aplicó.
     */
    fun toggleKeep(fileId: String): String? {
        if (fileId !in allIds) return "Copia desconocida."
        return if (fileId in keep) {
            if (keep.size <= 1) {
                "Debe quedar al menos una copia conservada."
            } else {
                keep.remove(fileId)
                null
            }
        } else {
            keep.add(fileId)
            null
        }
    }

    fun keepOnly(fileId: String) {
        if (fileId in allIds) {
            keep.clear()
            keep.add(fileId)
        }
    }

    fun keepAll() {
        keep.clear()
        keep.addAll(allIds)
    }

    /** Null si la acción a papelera es válida ahora. */
    fun validationError(): String? = when {
        files.size < 2 -> "Este grupo ya no tiene duplicados."
        keep.isEmpty() ->
            "Debe quedar al menos una copia conservada."
        trashIds.isEmpty() ->
            "Conservas todas las copias: no hay repetidas que mover."
        else -> null
    }

    val canTrash: Boolean get() = validationError() == null
}

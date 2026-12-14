package es.redmidrive.app.analysis

import es.redmidrive.app.DriveFile
import es.redmidrive.app.boolean
import es.redmidrive.app.cleanup.DuplicateGroup
import es.redmidrive.app.long
import es.redmidrive.app.nullableString
import es.redmidrive.app.string

/**
 * Análisis derivado local (v1.25.0 / servidor 1.19.0, bloque C1):
 * lógica pura de duplicados perceptuales, OCR y etiquetas sugeridas.
 *
 * Privacidad: todo opt-in y apagado por defecto. El OCR/etiquetado
 * se calcula en este teléfono (ML Kit on-device, sin nube) y solo
 * el resultado pequeño viaja a NestStore por LAN. Nada se borra desde
 * aquí: los similares reutilizan la comparación visual y la
 * papelera lógica con confirmación conservando el keeper.
 */

enum class AnalysisKind(val wire: String, val label: String) {
    PHASH("phash", "Similares (hash perceptual)"),
    OCR("ocr", "Texto en imágenes (OCR)"),
    LABELS("labels", "Objetos y escenas (etiquetas)");

    companion object {
        fun fromWire(wire: String?): AnalysisKind? =
            entries.firstOrNull { it.wire == wire }
    }
}

/** dHash 64 bits: misma definición que el servidor (analysis.py). */
object PerceptualHash {
    /**
     * Desde matriz gris 8 filas x 9 columnas: bit=1 si el píxel es
     * más claro que su vecino derecho. Hex de 16 para el servidor.
     */
    fun dhash64Hex(grayRows: List<IntArray>): String {
        require(grayRows.size == 8 && grayRows.all { it.size == 9 }) {
            "dHash necesita una matriz 8x9"
        }
        var value = 0L
        for (row in grayRows) {
            for (x in 0 until 8) {
                value = (value shl 1) or
                    (if (row[x] > row[x + 1]) 1L else 0L)
            }
        }
        return "%016x".format(value)
    }

    /** Gris 8x9 desde píxeles ARGB ya reducidos a 9x8 (luminancia). */
    fun grayRowsFromArgb(pixels: IntArray): List<IntArray> {
        require(pixels.size == 72) { "Se esperaban 72 píxeles 9x8" }
        return (0 until 8).map { y ->
            IntArray(9) { x ->
                val pixel = pixels[y * 9 + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                (r * 299 + g * 587 + b * 114) / 1000
            }
        }
    }

    fun hammingHex(a: String, b: String): Int {
        val av = a.toULongOrNull(16) ?: return 64
        val bv = b.toULongOrNull(16) ?: return 64
        return (av xor bv).countOneBits()
    }
}

data class KindProgress(
    val kind: AnalysisKind,
    val done: Long,
    val pending: Long,
    val errors: Long,
    val totalImages: Long
) {
    val percent: Int
        get() = if (totalImages <= 0) 100
        else (done * 100 / totalImages).toInt().coerceIn(0, 100)
}

data class AnalysisStatus(
    val fts5: Boolean,
    val kinds: List<KindProgress>,
    val suggestedLabels: Long,
    val acceptedLabels: Long,
    val rejectedLabels: Long,
    val hashedImages: Long,
    val threshold: Long
) {
    fun formatLines(): List<String> = buildList {
        add(
            "Índice de texto: " +
                if (fts5) "FTS5 en el servidor" else "búsqueda LIKE de reserva"
        )
        for (progress in kinds) {
            add(
                "${progress.kind.label}: ${progress.done}/" +
                    "${progress.totalImages} (${progress.percent} %)" +
                    if (progress.errors > 0) {
                        " · ${progress.errors} con error"
                    } else {
                        ""
                    }
            )
        }
        add(
            "Etiquetas sugeridas: $suggestedLabels · aceptadas " +
                "$acceptedLabels · rechazadas $rejectedLabels"
        )
        add(
            "Similares: $hashedImages imágenes con hash, umbral " +
                "conservador ≤$threshold/64 (exactos aparte)"
        )
    }

    companion object {
        fun fromMap(map: Map<String, Any?>): AnalysisStatus {
            @Suppress("UNCHECKED_CAST")
            val kindsMap = map["kinds"] as? Map<String, Any?>
                ?: emptyMap()
            val kinds = AnalysisKind.entries.map { kind ->
                @Suppress("UNCHECKED_CAST")
                val entry = kindsMap[kind.wire] as? Map<String, Any?>
                    ?: emptyMap()
                KindProgress(
                    kind = kind,
                    done = entry.long("done"),
                    pending = entry.long("pending"),
                    errors = entry.long("errors"),
                    totalImages = entry.long("total_images")
                )
            }
            @Suppress("UNCHECKED_CAST")
            val labels = map["auto_labels"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val similar = map["similar"] as? Map<String, Any?>
                ?: emptyMap()
            return AnalysisStatus(
                fts5 = map.boolean("fts5"),
                kinds = kinds,
                suggestedLabels = labels.long("suggested"),
                acceptedLabels = labels.long("accepted"),
                rejectedLabels = labels.long("rejected"),
                hashedImages = similar.long("hashed_images"),
                threshold = similar.long("threshold", 6)
            )
        }
    }
}

data class SimilarGroup(
    val groupId: String,
    val threshold: Long,
    val keeperFileId: String?,
    val suggestedTrashIds: List<String>,
    val redundantBytes: Long,
    val maxDistance: Long,
    val files: List<DriveFile>,
    val distances: Map<String, Long> = emptyMap(),
    val exactCopies: Map<String, Long> = emptyMap()
) {
    /**
     * Reutiliza la comparación visual de duplicados exactos: mismo
     * grupo, distinta semántica (contenidos distintos parecidos).
     * El sha256 del grupo es el id sintético del servidor, no un
     * contenido: la pantalla de similares no lo presenta como SHA.
     */
    fun toDuplicateGroup(): DuplicateGroup = DuplicateGroup(
        sha256 = groupId,
        size = files.maxOfOrNull { it.size } ?: 0,
        copies = files.size.toLong(),
        redundantBytes = redundantBytes,
        keeperFileId = keeperFileId,
        suggestedTrashIds = suggestedTrashIds,
        files = files
    )

    companion object {
        fun fromMap(map: Map<String, Any?>): SimilarGroup {
            val rawFiles = map["files"] as? List<*> ?: emptyList<Any?>()
            val files = mutableListOf<DriveFile>()
            val distances = mutableMapOf<String, Long>()
            val exact = mutableMapOf<String, Long>()
            for (item in rawFiles) {
                @Suppress("UNCHECKED_CAST")
                val entry = item as? Map<String, Any?> ?: continue
                val file = DriveFile.fromMap(entry)
                if (file.id.isEmpty()) continue
                files += file
                distances[file.id] = entry.long("distance_to_keeper")
                exact[file.id] = entry.long("exact_copies", 1)
            }
            val rawIds = map["suggested_trash_ids"] as? List<*>
                ?: emptyList<Any?>()
            return SimilarGroup(
                groupId = map.string("group_id"),
                threshold = map.long("threshold", 6),
                keeperFileId = map.nullableString("keeper_file_id"),
                suggestedTrashIds = rawIds.filterIsInstance<String>(),
                redundantBytes = map.long("redundant_logical_bytes"),
                maxDistance = map.long("max_distance"),
                files = files,
                distances = distances,
                exactCopies = exact
            )
        }

        fun listFromMap(map: Map<String, Any?>): List<SimilarGroup> {
            val raw = map["similar_groups"] as? List<*>
                ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(::fromMap)
                    ?.takeIf { it.files.size >= 2 }
            }
        }
    }
}

data class AutoLabel(
    val label: String,
    val confidence: Double,
    val status: String,
    val source: String
) {
    val statusLabel: String
        get() = when (status) {
            "accepted" -> "aceptada"
            "rejected" -> "rechazada"
            else -> "sugerida"
        }

    companion object {
        fun fromMap(map: Map<String, Any?>): AutoLabel = AutoLabel(
            label = map.string("label"),
            confidence = (map["confidence"] as? Number)?.toDouble()
                ?: 0.0,
            status = map.string("status", "suggested"),
            source = map.string("source")
        )
    }
}

data class FileAnalysis(
    val fileId: String,
    val phash: String?,
    val ocrStatus: String,
    val ocrText: String,
    val autoLabels: List<AutoLabel>,
    val labelsStatus: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): FileAnalysis {
            @Suppress("UNCHECKED_CAST")
            val ocr = map["ocr"] as? Map<String, Any?> ?: emptyMap()
            val rawLabels = map["auto_labels"] as? List<*>
                ?: emptyList<Any?>()
            return FileAnalysis(
                fileId = map.string("file_id"),
                phash = map.nullableString("phash"),
                ocrStatus = ocr.string("status", "pending"),
                ocrText = ocr.string("text"),
                autoLabels = rawLabels.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)?.let(AutoLabel::fromMap)
                        ?.takeIf { it.label.isNotBlank() }
                },
                labelsStatus = map.string("labels_status", "pending")
            )
        }
    }
}

/** Preferencias opt-in del análisis (apagado por defecto). */
data class AnalysisPrefs(
    val phashEnabled: Boolean = false,
    val ocrEnabled: Boolean = false,
    val labelsEnabled: Boolean = false,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = true
) {
    val anyEnabled: Boolean
        get() = phashEnabled || ocrEnabled || labelsEnabled

    fun enabledKinds(): List<AnalysisKind> = buildList {
        if (phashEnabled) add(AnalysisKind.PHASH)
        if (ocrEnabled) add(AnalysisKind.OCR)
        if (labelsEnabled) add(AnalysisKind.LABELS)
    }

    fun summary(): String = when {
        !anyEnabled -> "Análisis local apagado (opt-in)."
        else -> "Activo: " + enabledKinds().joinToString(", ") {
            it.label
        } + " · " + listOfNotNull(
            if (wifiOnly) "solo Wi-Fi" else null,
            if (chargingOnly) "solo cargando" else null
        ).joinToString(" y ").ifEmpty { "sin restricción de red/carga" }
    }
}

object AnalysisLogic {
    /** Tope de original a descargar para OCR si no hay preview. */
    const val OCR_ORIGINAL_MAX_BYTES = 12L * 1024 * 1024
    const val BATCH_LIMIT = 25
    const val MAX_BATCHES_PER_RUN = 20

    /**
     * Qué imagen pedir para cada tipo: pHash/etiquetas con la
     * miniatura/preview basta; OCR prefiere preview (más resolución)
     * y solo baja el original si es pequeño y no hay derivado.
     * Devuelve null si no hay nada utilizable (se marca error).
     */
    fun imageSource(kind: AnalysisKind, file: DriveFile): String? =
        when (kind) {
            AnalysisKind.PHASH -> when {
                file.hasThumbnail -> "thumbnail"
                file.hasPreview -> "preview"
                file.isImage && file.size <= OCR_ORIGINAL_MAX_BYTES ->
                    "original"
                else -> null
            }
            AnalysisKind.OCR, AnalysisKind.LABELS -> when {
                file.hasPreview -> "preview"
                file.hasThumbnail -> "thumbnail"
                file.isImage && file.size <= OCR_ORIGINAL_MAX_BYTES ->
                    "original"
                else -> null
            }
        }

    /** Payload de un resultado para POST /api/analysis/results. */
    fun resultPayload(
        file: DriveFile,
        kind: AnalysisKind,
        phash: String? = null,
        text: String? = null,
        labels: List<Pair<String, Double>>? = null,
        error: String? = null
    ): Map<String, Any?> = buildMap {
        put("sha256", file.sha256)
        put("kind", kind.wire)
        if (error != null) {
            put("status", "error")
            put("error", error.take(200))
        } else {
            put("status", "done")
            when (kind) {
                AnalysisKind.PHASH -> put("phash", phash.orEmpty())
                AnalysisKind.OCR -> put("text", text.orEmpty())
                AnalysisKind.LABELS -> put(
                    "labels",
                    labels.orEmpty().map {
                        mapOf("label" to it.first,
                            "confidence" to it.second)
                    }
                )
            }
        }
    }
}

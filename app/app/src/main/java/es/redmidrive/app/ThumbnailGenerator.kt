package es.redmidrive.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Derivado que el realme genera y sube a NestStore (contrato servidor 1.6.0). */
enum class DerivativeKind(val segment: String, val maxSidePx: Int, val maxBytes: Int) {
    THUMBNAIL("thumbnail", 512, 512 * 1024),
    PREVIEW("preview", 1280, 2 * 1024 * 1024)
}

/**
 * Lógica pura (sin Android) de miniaturas: tiempos de frame, escalado,
 * intentos de codificación dentro de los límites del contrato y decisión
 * de backfill. Separada para poder testearla en JVM.
 */
object ThumbnailLogic {

    /** Backfill desde detalle: descargar el original solo hasta este tamaño. */
    const val BACKFILL_MAX_BYTES = 50L * 1024 * 1024

    /** Visor PDF interno: descarga a caché solo hasta este tamaño. */
    const val PDF_VIEW_MAX_BYTES = 100L * 1024 * 1024

    fun isVideo(name: String, mime: String): Boolean =
        FileType.category(name, mime) == "Vídeo"

    fun isPdf(name: String, mime: String): Boolean =
        FileType.category(name, mime) == "PDF"

    fun supportsThumbnail(name: String, mime: String): Boolean =
        isVideo(name, mime) || isPdf(name, mime)

    /** Derivados que faltan según lo que declara el servidor. */
    fun missingKinds(hasThumbnail: Boolean, hasPreview: Boolean): Set<DerivativeKind> =
        buildSet {
            if (!hasThumbnail) add(DerivativeKind.THUMBNAIL)
            if (!hasPreview) add(DerivativeKind.PREVIEW)
        }

    enum class BackfillDecision {
        /** Vídeo/PDF sin algún derivado y tamaño descargable: generar. */
        GENERATE,
        /** Ya tiene miniatura y preview. */
        ALREADY_HAS,
        /** Tipo sin miniatura (ni vídeo ni PDF). */
        UNSUPPORTED,
        /** >50 MiB: no descargar; se generará al resubir desde el teléfono. */
        TOO_LARGE
    }

    fun backfillDecision(
        name: String,
        mime: String,
        size: Long,
        hasThumbnail: Boolean,
        hasPreview: Boolean
    ): BackfillDecision = when {
        !supportsThumbnail(name, mime) -> BackfillDecision.UNSUPPORTED
        hasThumbnail && hasPreview -> BackfillDecision.ALREADY_HAS
        size > BACKFILL_MAX_BYTES -> BackfillDecision.TOO_LARGE
        else -> BackfillDecision.GENERATE
    }

    /** ¿Cabe el PDF en el visor interno (descarga a caché acotada)? */
    fun pdfViewDecision(size: Long): Boolean = size in 1..PDF_VIEW_MAX_BYTES

    /**
     * Instantes candidatos (µs) para el frame representativo, en orden de
     * preferencia: 10 % de la duración acotado a [1 s, 30 s], 1 s y el
     * primer frame. Sin duración conocida: 1 s y 0. Nunca más allá del
     * final (se deja un margen para que exista frame sincronizable).
     */
    fun frameCandidateTimesUs(durationMs: Long): List<Long> {
        if (durationMs <= 0) return listOf(1_000_000L, 0L)
        val lastUs = maxOf(0L, durationMs * 1000L - 100_000L)
        val tenPercentMs = (durationMs / 10).coerceIn(1_000L, 30_000L)
        return listOf(tenPercentMs * 1000L, 1_000_000L, 0L)
            .map { it.coerceAtMost(lastUs) }
            .distinct()
    }

    /** Tamaño escalado para que el lado mayor sea como mucho [maxSide]. */
    fun scaledSize(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxSide <= 0) return 1 to 1
        val largest = maxOf(width, height)
        if (largest <= maxSide) return width to height
        val scale = maxSide.toDouble() / largest
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    /**
     * Tamaño de render de una página PDF: ancho objetivo acotado y lado
     * mayor acotado (una página muy alta no debe agotar la memoria).
     */
    fun pdfRenderSize(
        pageWidthPt: Int,
        pageHeightPt: Int,
        targetWidthPx: Int,
        maxSidePx: Int = 2048
    ): Pair<Int, Int> {
        if (pageWidthPt <= 0 || pageHeightPt <= 0) return 1 to 1
        val width = targetWidthPx.coerceIn(1, maxSidePx)
        val height = (width.toLong() * pageHeightPt / pageWidthPt).toInt().coerceAtLeast(1)
        return if (height <= maxSidePx) width to height
        else scaledSize(width, height, maxSidePx)
    }

    data class EncodeAttempt(val maxSidePx: Int, val jpegQuality: Int)

    /**
     * Intentos de codificación JPEG en orden: calidad ~80 al tamaño del
     * contrato y, si excede los bytes permitidos, menor calidad y tamaño.
     */
    fun encodeAttempts(kind: DerivativeKind): List<EncodeAttempt> {
        val side = kind.maxSidePx
        return listOf(
            EncodeAttempt(side, 80),
            EncodeAttempt(side, 65),
            EncodeAttempt(side * 3 / 4, 60),
            EncodeAttempt(side / 2, 55),
            EncodeAttempt(maxOf(160, side / 3), 45)
        ).distinct()
    }

    /**
     * ¿Hay que rotar el frame devuelto por MediaMetadataRetriever? El
     * retriever devuelve el frame en orientación cruda en la mayoría de
     * dispositivos; si las dimensiones ya vienen intercambiadas respecto
     * a lo pedido (aspecto no cuadrado), la plataforma ya rotó y no se
     * debe rotar otra vez.
     */
    fun shouldRotateFrame(
        requestedWidth: Int,
        requestedHeight: Int,
        returnedWidth: Int,
        returnedHeight: Int,
        rotationDegrees: Int
    ): Boolean {
        val normalized = ((rotationDegrees % 360) + 360) % 360
        if (normalized == 0) return false
        if (normalized != 90 && normalized != 270) return true
        val alreadySwapped = requestedWidth != requestedHeight &&
            returnedWidth == requestedHeight && returnedHeight == requestedWidth
        return !alreadySwapped
    }

    /** Página PDF válida tras navegar (acotada a [0, total-1]). */
    fun clampPage(page: Int, totalPages: Int): Int =
        if (totalPages <= 0) 0 else page.coerceIn(0, totalPages - 1)
}

/**
 * Genera miniatura/preview de vídeo y PDF en el propio realme, sin
 * dependencias: MediaMetadataRetriever (frame representativo, rotación
 * de metadatos) y PdfRenderer (primera página). La salida es JPEG
 * acotada en píxeles y bytes según el contrato del servidor; todo el
 * trabajo es best-effort y nunca debe bloquear la subida del original.
 */
class ThumbnailGenerator(private val context: Context) {

    /** Fuente local aún accesible: URI (MediaStore/SAF) o archivo en caché. */
    sealed class Source {
        data class FromUri(val uri: Uri) : Source()
        data class FromFile(val file: File) : Source()
    }

    /**
     * Genera los derivados pedidos. Lanza IOException con mensaje claro
     * si no se pudo extraer ninguna imagen (códec no soportado, PDF
     * cifrado/corrupto, permiso revocado…); el llamante lo registra y
     * sigue sin marcar la subida como fallida.
     */
    fun generate(
        source: Source,
        name: String,
        mime: String,
        kinds: Set<DerivativeKind>
    ): Map<DerivativeKind, ByteArray> {
        if (kinds.isEmpty()) return emptyMap()
        val bitmap = when {
            ThumbnailLogic.isVideo(name, mime) -> videoFrame(source)
            ThumbnailLogic.isPdf(name, mime) -> pdfFirstPage(source)
            else -> throw IOException("Tipo sin miniatura: $mime")
        } ?: throw IOException(
            "No se pudo extraer imagen de «$name» " +
                "(códec/formato no soportado por Android en este teléfono)."
        )
        try {
            val result = mutableMapOf<DerivativeKind, ByteArray>()
            for (kind in kinds) {
                result[kind] = encodeWithinLimits(bitmap, kind)
            }
            return result
        } finally {
            bitmap.recycle()
        }
    }

    /** JPEG acotado: reintenta a menor calidad/tamaño si excede el contrato. */
    private fun encodeWithinLimits(bitmap: Bitmap, kind: DerivativeKind): ByteArray {
        var last: ByteArray? = null
        for (attempt in ThumbnailLogic.encodeAttempts(kind)) {
            val scaled = scaleTo(bitmap, attempt.maxSidePx)
            try {
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, attempt.jpegQuality, out)) {
                    continue
                }
                val bytes = out.toByteArray()
                last = bytes
                if (bytes.size <= kind.maxBytes) return bytes
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }
        val smallest = last ?: throw IOException("No se pudo codificar la miniatura.")
        if (smallest.size > kind.maxBytes) {
            throw IOException(
                "La miniatura ${kind.segment} excede el límite del servidor " +
                    "(${smallest.size} > ${kind.maxBytes} bytes) incluso reducida."
            )
        }
        return smallest
    }

    private fun scaleTo(bitmap: Bitmap, maxSide: Int): Bitmap {
        val (width, height) = ThumbnailLogic.scaledSize(bitmap.width, bitmap.height, maxSide)
        if (width == bitmap.width && height == bitmap.height) return bitmap
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    // ---- Vídeo ----

    private fun videoFrame(source: Source): Bitmap? {
        val retriever = MediaMetadataRetriever()
        var fd: ParcelFileDescriptor? = null
        try {
            fd = openFd(source)
            if (fd != null) {
                retriever.setDataSource(fd.fileDescriptor)
            } else when (source) {
                is Source.FromUri -> retriever.setDataSource(context, source.uri)
                is Source.FromFile -> retriever.setDataSource(source.file.absolutePath)
            }
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val rotation = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val rawWidth = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val rawHeight = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            // Tamaño objetivo en orientación cruda (antes de rotar), para
            // no decodificar nunca el frame a resolución completa.
            val knownSize = rawWidth > 0 && rawHeight > 0
            val (targetW, targetH) = if (knownSize) {
                ThumbnailLogic.scaledSize(
                    rawWidth, rawHeight, DerivativeKind.PREVIEW.maxSidePx
                )
            } else {
                // Sin dimensiones conocidas, un frame escalado a cuadrado
                // deformaría el aspecto: se pide el frame y se escala.
                0 to 0
            }
            for (timeUs in ThumbnailLogic.frameCandidateTimesUs(durationMs)) {
                val frame = (if (knownSize) runCatching {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetW, targetH
                    )
                }.getOrNull() else null) ?: runCatching {
                    retriever.getFrameAtTime(
                        timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )?.let { full ->
                        val scaled = scaleTo(full, DerivativeKind.PREVIEW.maxSidePx)
                        if (scaled !== full) full.recycle()
                        scaled
                    }
                }.getOrNull()
                if (frame != null) {
                    return rotateIfNeeded(frame, targetW, targetH, rotation)
                }
            }
        } catch (e: Exception) {
            // Se intenta el fallback de loadThumbnail abajo.
            CrashLog.record(context, "miniatura vídeo (retriever)", e)
        } finally {
            runCatching { retriever.release() }
            runCatching { fd?.close() }
        }
        // Fallback API 29+ (minSdk): miniatura del sistema para el URI.
        if (source is Source.FromUri) {
            return runCatching {
                context.contentResolver.loadThumbnail(
                    source.uri,
                    Size(DerivativeKind.PREVIEW.maxSidePx, DerivativeKind.PREVIEW.maxSidePx),
                    null
                )
            }.getOrNull()
        }
        return null
    }

    private fun rotateIfNeeded(
        frame: Bitmap,
        requestedWidth: Int,
        requestedHeight: Int,
        rotationDegrees: Int
    ): Bitmap {
        if (!ThumbnailLogic.shouldRotateFrame(
                requestedWidth, requestedHeight, frame.width, frame.height, rotationDegrees
            )
        ) return frame
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true)
        if (rotated !== frame) frame.recycle()
        return rotated
    }

    // ---- PDF ----

    private fun pdfFirstPage(source: Source): Bitmap? {
        val fd = openFd(source) ?: return null
        return fd.use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val (width, height) = ThumbnailLogic.pdfRenderSize(
                        page.width, page.height, DerivativeKind.PREVIEW.maxSidePx,
                        maxSidePx = DerivativeKind.PREVIEW.maxSidePx
                    )
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    Canvas(bitmap).drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            }
        }
    }

    private fun openFd(source: Source): ParcelFileDescriptor? = when (source) {
        is Source.FromUri -> runCatching {
            context.contentResolver.openFileDescriptor(source.uri, "r")
        }.getOrNull()
        is Source.FromFile -> runCatching {
            ParcelFileDescriptor.open(source.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()
    }
}

/**
 * Orquestación reutilizable «generar y subir derivados que falten»:
 * la usan la subida (MediaStore/SAF, tras complete/dedup) y el backfill
 * desde el detalle. Best-effort: devuelve el archivo actualizado si el
 * servidor lo manda y el error (si lo hubo) sin lanzar, para que un
 * fallo de miniatura nunca marque la subida del original como fallida.
 */
object DerivativeSync {

    data class Result(val updatedFile: DriveFile?, val error: String?)

    fun uploadMissing(
        context: Context,
        client: DriveClient,
        fileId: String,
        knownFile: DriveFile?,
        source: ThumbnailGenerator.Source,
        name: String,
        mime: String
    ): Result = uploadMissing(
        context, fileId, knownFile, source, name, mime,
        getFile = { client.getFile(it) },
        uploadDerivative = { id, kind, bytes -> client.uploadDerivative(id, kind, bytes) }
    )

    /** Variante con operaciones inyectadas (p. ej. GalleryRepository). */
    fun uploadMissing(
        context: Context,
        fileId: String,
        knownFile: DriveFile?,
        source: ThumbnailGenerator.Source,
        name: String,
        mime: String,
        getFile: (String) -> DriveFile,
        uploadDerivative: (String, DerivativeKind, ByteArray) -> DriveFile
    ): Result {
        if (!ThumbnailLogic.supportsThumbnail(name, mime)) return Result(knownFile, null)
        return try {
            val file = knownFile ?: getFile(fileId)
            val missing = ThumbnailLogic.missingKinds(file.hasThumbnail, file.hasPreview)
            if (missing.isEmpty()) return Result(file, null)
            val generated = ThumbnailGenerator(context).generate(source, name, mime, missing)
            var updated: DriveFile? = file
            val errors = mutableListOf<String>()
            for ((kind, bytes) in generated) {
                try {
                    updated = uploadDerivative(fileId, kind, bytes)
                } catch (e: Exception) {
                    errors += "${kind.segment}: ${e.message ?: "error"}"
                }
            }
            Result(updated, errors.takeIf { it.isNotEmpty() }?.joinToString("; "))
        } catch (e: Throwable) {
            CrashLog.record(context, "miniatura de $name", e)
            Result(knownFile, e.message ?: e.javaClass.simpleName)
        }
    }
}

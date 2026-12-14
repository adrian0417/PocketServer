package es.redmidrive.app

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import es.redmidrive.app.sync.UploadPipelineLogic

/**
 * Motor de subida único y reutilizable para cualquier origen legible por
 * URI: fotos/vídeos de MediaStore y archivos elegidos con SAF comparten
 * hash SHA-256 en streaming, deduplicación del servidor, subida por
 * fragmentos reanudable por offset y complete idempotente.
 *
 * Nunca borra ni modifica el original: «subido a NestStore» no significa
 * respaldado hasta la segunda copia externa verificada.
 */
class ResumableUploader(private val context: Context) {

    /** Origen a subir; [size] puede ser null si el proveedor no lo declara. */
    data class Source(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long?,
        /** Ruta destino (MediaStore) cuando [useFolderId] es false. */
        val folder: String = "",
        /** Carpeta destino existente o null=raíz, si [useFolderId]. */
        val folderId: String? = null,
        val useFolderId: Boolean = false,
        /** Fecha de captura (epoch s) si se conoce; va en el init. */
        val takenAtSec: Long? = null,
        /** auto|manual|version: solo manual/version crean versión. */
        val source: String? = null,
        val versionOfFileId: String? = null
    )

    data class Outcome(
        val deduplicated: Boolean,
        val sha256: String,
        val size: Long,
        val uploadId: String?,
        /** Id del archivo en el servidor, si el servidor lo dio a conocer. */
        val fileId: String? = null,
        /** Fallo best-effort de miniatura; la subida NO es fallida por esto. */
        val derivativeError: String? = null,
        val versionCreated: Boolean = false,
        /** Tiempos medidos para el diagnóstico de cuello (v1.22.0). */
        val hashMs: Long = 0L,
        val transferMs: Long = 0L,
        val bytesTransferred: Long = 0L
    )

    /**
     * Sube [source] reanudando desde [existingUploadId] si el servidor aún
     * lo conoce. [onState] persiste (sha256, uploadId) en cuanto se conocen
     * para poder reanudar tras muerte del proceso; [onProgress] recibe
     * bytes confirmados por el servidor.
     */
    fun upload(
        client: DriveClient,
        source: Source,
        existingSha256: String? = null,
        existingUploadId: String? = null,
        onState: (sha256: String, uploadId: String?) -> Unit = { _, _ -> },
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onStatus: (String) -> Unit = {}
    ): Outcome {
        // Hash (y tamaño si el proveedor no lo dio) en una sola pasada.
        // Con 2 archivos en paralelo el hash de uno solapa la red del
        // otro (pipeline), sin leer el archivo dos veces.
        val uploadStartedMs = System.currentTimeMillis()
        var hashMs = 0L
        var size = source.size?.takeIf { it >= 0 }
        var sha256 = existingSha256
        if (sha256 == null || size == null) {
            onStatus("Calculando SHA-256 de ${source.name}…")
            val hashStarted = System.currentTimeMillis()
            val scanned = scan(source.uri)
            hashMs = System.currentTimeMillis() - hashStarted
            sha256 = scanned.first
            size = scanned.second
            onState(sha256, existingUploadId)
        }
        val total = size
        val hash = sha256

        var uploadId = existingUploadId
        var offset = 0L
        if (uploadId != null) {
            try {
                val status = client.uploadStatus(uploadId)
                when {
                    status.status == "complete" -> {
                        onProgress(total, total)
                        val derivativeError = maybeDerivatives(
                            client, source, status.fileId, null, hash, total, onStatus
                        )
                        return Outcome(
                            false, hash, total, uploadId,
                            fileId = status.fileId, derivativeError = derivativeError,
                            hashMs = hashMs,
                            transferMs = System.currentTimeMillis() -
                                uploadStartedMs
                        )
                    }
                    status.size == total -> offset = status.offset
                    else -> uploadId = null
                }
            } catch (e: DriveException) {
                if (e.httpCode == 404) uploadId = null else throw e
            }
        }

        if (uploadId == null) {
            onStatus("Comprobando deduplicación de ${source.name}…")
            when (val init = client.initUpload(
                name = source.name,
                folder = source.folder,
                mime = source.mime,
                size = total,
                sha256 = hash,
                folderId = source.folderId,
                useFolderId = source.useFolderId,
                takenAtSec = source.takenAtSec,
                source = source.source,
                versionOfFileId = source.versionOfFileId
            )) {
                is DriveClient.InitResult.Deduplicated -> {
                    onState(hash, null)
                    onProgress(total, total)
                    // Dedup: si el archivo ya existía sin miniatura (p. ej.
                    // subido antes de v1.6.0), se genera ahora desde la
                    // fuente local aún accesible.
                    val derivativeError = maybeDerivatives(
                        client, source, init.fileId, init.file, hash, total, onStatus
                    )
                    return Outcome(
                        true, hash, total, null,
                        fileId = init.fileId, derivativeError = derivativeError,
                        versionCreated = init.versionCreated,
                        hashMs = hashMs,
                        transferMs = System.currentTimeMillis() -
                            uploadStartedMs
                    )
                }
                is DriveClient.InitResult.Started -> {
                    uploadId = init.uploadId
                    offset = init.offset
                }
            }
        }
        val activeUploadId = uploadId
        onState(hash, activeUploadId)
        onProgress(offset, total)

        val transferStartedMs = System.currentTimeMillis()
        val startOffset = offset
        offset = sendChunks(client, source, activeUploadId, offset, total, onProgress)

        onStatus("Confirmando ${source.name} en el servidor…")
        // Complete es idempotente: si la respuesta se pierde, se reintenta.
        var completeFailures = 0
        var completedFileId: String? = null
        var versionCreated = false
        while (true) {
            try {
                val completed = client.complete(activeUploadId)
                completedFileId = completed.fileId
                versionCreated = completed.versionCreated
                break
            } catch (e: DriveException) {
                completeFailures++
                if (e.httpCode == 409) {
                    val status = client.uploadStatus(activeUploadId)
                    if (status.offset < total) {
                        sendChunks(
                            client, source, activeUploadId, status.offset, total, onProgress
                        )
                        continue
                    }
                    throw e
                }
                if (completeFailures > MAX_CHUNK_FAILURES) throw e
                Thread.sleep(backoffMs(completeFailures))
            }
        }
        onProgress(total, total)
        val fileId = completedFileId ?: runCatching {
            client.uploadStatus(activeUploadId).fileId
        }.getOrNull()
        val derivativeError = maybeDerivatives(client, source, fileId, null, hash, total, onStatus)
        return Outcome(
            false, hash, total, activeUploadId,
            fileId = fileId, derivativeError = derivativeError,
            versionCreated = versionCreated,
            hashMs = hashMs,
            transferMs = System.currentTimeMillis() - transferStartedMs,
            bytesTransferred = (total - startOffset).coerceAtLeast(0L)
        )
    }

    /**
     * Miniatura/preview de vídeo/PDF tras complete o dedup, best-effort:
     * si falta y la fuente local sigue accesible se genera en el realme
     * y se sube; cualquier fallo se registra y se devuelve como aviso,
     * nunca como subida fallida del original.
     */
    private fun maybeDerivatives(
        client: DriveClient,
        source: Source,
        fileId: String?,
        knownFile: DriveFile?,
        sha256: String,
        size: Long,
        onStatus: (String) -> Unit
    ): String? {
        if (!ThumbnailLogic.supportsThumbnail(source.name, source.mime)) return null
        // Si complete/dedup no dieron el id, se localiza por nombre+sha256.
        val resolved = knownFile ?: if (!fileId.isNullOrEmpty()) null else runCatching {
            client.listFiles(GalleryFilter(query = source.name)).files
                .firstOrNull { it.sha256.equals(sha256, true) && it.size == size }
        }.getOrNull()
        val resolvedId = fileId?.takeIf { it.isNotEmpty() } ?: resolved?.id
        if (resolvedId.isNullOrEmpty()) {
            return "el servidor no dio el id del archivo; miniatura pendiente"
        }
        val known = knownFile ?: resolved
        if (known != null && known.hasThumbnail && known.hasPreview) return null
        onStatus("Generando miniatura de ${source.name}…")
        return DerivativeSync.uploadMissing(
            context, client, resolvedId, known,
            ThumbnailGenerator.Source.FromUri(source.uri), source.name, source.mime
        ).error
    }

    /**
     * Envía fragmentos desde [startOffset] con el stream abierto una sola
     * vez (seek inicial y lectura secuencial: un vídeo grande no se
     * reabre ni se salta entero por cada fragmento). Ante 409/corte, el
     * offset del servidor manda y se reabre el stream en ese punto.
     */
    private fun sendChunks(
        client: DriveClient,
        source: Source,
        uploadId: String,
        startOffset: Long,
        total: Long,
        onProgress: (Long, Long) -> Unit
    ): Long {
        var offset = startOffset
        var failures = 0
        // Chunk adaptativo (v1.22.0): 4 MiB de salida, 8 MiB si el
        // fragmento anterior fue rápido; ante fallo/lentitud vuelve a
        // 4 MiB. Mitad de peticiones y fsync en LAN sana sin arriesgar
        // reintentos caros en LAN mala.
        var chunkBytes = DriveClient.CHUNK_BYTES
        while (offset < total) {
            try {
                openStream(source.uri).use { input ->
                    skipFully(input, offset)
                    while (offset < total) {
                        val want = minOf(
                            chunkBytes.toLong(), total - offset
                        ).toInt()
                        val chunk = readFully(input, want)
                        if (chunk.isEmpty()) {
                            throw IOException(
                                "No se pudo leer ${source.name} en el offset $offset. " +
                                    "¿Sigue existiendo el archivo y el permiso?"
                            )
                        }
                        val patchStarted = System.currentTimeMillis()
                        offset = client.patchChunk(
                            uploadId, offset, chunk, chunk.size)
                        val patchMs =
                            System.currentTimeMillis() - patchStarted
                        failures = 0
                        chunkBytes = UploadPipelineLogic.nextChunkBytes(
                            remainingBytes = total - offset,
                            lastChunkBytes = chunk.size,
                            lastDurationMs = patchMs,
                            lastFailed = false
                        ).coerceAtLeast(DriveClient.CHUNK_BYTES)
                            .coerceAtMost(DriveClient.CHUNK_MAX_BYTES)
                        onProgress(offset, total)
                    }
                }
            } catch (e: DriveException) {
                failures++
                if (failures > MAX_CHUNK_FAILURES) throw e
                chunkBytes = DriveClient.CHUNK_BYTES
                offset = try {
                    client.uploadStatus(uploadId).offset
                } catch (statusError: DriveException) {
                    e.serverOffset ?: throw e
                }
                onProgress(offset, total)
                Thread.sleep(backoffMs(failures))
            }
        }
        return offset
    }

    /**
     * SHA-256 + tamaño real en streaming, sin subir nada: lo reutiliza
     * la reconciliación de fechas. [isCancelled] se comprueba por bloque
     * para poder cancelar el hash de un vídeo grande a mitad.
     */
    fun sha256(
        uri: Uri,
        isCancelled: () -> Boolean = { false }
    ): Pair<String, Long> = scan(uri, isCancelled)

    /** SHA-256 + tamaño real en streaming. */
    private fun scan(
        uri: Uri,
        isCancelled: () -> Boolean = { false }
    ): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        openStream(uri).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                if (isCancelled()) {
                    throw CancellationException("Hash cancelado.")
                }
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                total += read
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    }

    private fun readFully(input: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val read = input.read(buffer, total, maxBytes - total)
            if (read <= 0) break
            total += read
        }
        // Buffer exacto sin copia en el caso normal (fragmento lleno).
        return if (total == maxBytes) buffer else buffer.copyOf(total)
    }

    private fun openStream(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri)
            ?: throw IOException(
                "Android no permitió abrir el archivo (permiso revocado o " +
                    "archivo movido/borrado)."
            )

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(64 * 1024)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = input.read(
                    scratch, 0, minOf(scratch.size.toLong(), remaining).toInt()
                )
                if (read <= 0) break
                remaining -= read
            }
        }
    }

    private fun backoffMs(failures: Int): Long =
        minOf(30_000L, 1_000L shl minOf(failures, 5))

    companion object {
        const val MAX_CHUNK_FAILURES = 5
    }
}

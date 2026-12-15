package es.redmidrive.app.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.ImageCacheKey
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * Cargador de imágenes autenticadas con caché en memoria (LRU por
 * bytes) y disco con límite. Cada ImageView lleva un token en su tag:
 * al reciclar la vista el token cambia y la respuesta tardía se
 * descarta (cancelación lógica); shutdown() cancela lo pendiente.
 *
 * v1.21.0 (refactor guiado por métricas):
 * - Decodificación a tamaño visible ([ImageDecodePolicy]): la clave de
 *   memoria incluye el bucket; la de disco no (los bytes originales
 *   del derivado se guardan una sola vez).
 * - Coalescing: celdas que piden la misma imagen a la vez comparten
 *   una única carga (antes: una descarga/decode por celda).
 * - Acierto de disco decodifica desde archivo, sin cargar los bytes
 *   enteros en RAM.
 * - Contadores locales para Ajustes → Diagnóstico (sin telemetría).
 */
class ImageLoader(
    context: Context,
    private val fetcher: (DriveFile, DriveClient.ImageKind) -> ByteArray
) {
    private val diskDir = File(context.cacheDir, "gallery-images").apply { mkdirs() }
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val futures = mutableSetOf<Future<*>>()
    private val inFlight = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()

    val memoryHits = AtomicLong(0)
    val diskHits = AtomicLong(0)
    val networkLoads = AtomicLong(0)
    val coalescedLoads = AtomicLong(0)

    private val memory = object : LruCache<String, Bitmap>(memoryBudgetBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(
        imageView: ImageView,
        file: DriveFile,
        kind: DriveClient.ImageKind,
        placeholderRes: Int = android.R.drawable.ic_menu_gallery,
        targetPx: Int = 0,
        onError: (() -> Unit)? = null,
        onBitmap: ((Bitmap) -> Unit)? = null
    ) {
        val diskKey = ImageCacheKey.of(file, kind.action)
        val kindMax = if (kind == DriveClient.ImageKind.THUMBNAIL) 512 else 1600
        val visiblePx = when {
            targetPx > 0 -> targetPx
            imageView.width > 0 -> maxOf(imageView.width, imageView.height)
            imageView.layoutParams?.height ?: 0 > 0 ->
                imageView.layoutParams.height
            else -> 0
        }
        val bucket = ImageDecodePolicy.bucketFor(visiblePx, kindMax)
        val key = "$diskKey@$bucket"
        imageView.tag = key
        memory.get(key)?.let {
            memoryHits.incrementAndGet()
            imageView.setImageBitmap(it)
            onBitmap?.invoke(it)
            return
        }
        imageView.setImageResource(placeholderRes)
        // También derivados de vídeo/PDF: quien llama decide según
        // has_thumbnail/has_preview; aquí solo se bloquea la papelera.
        if (file.trashed) {
            onError?.invoke()
            return
        }
        val deliver: (Bitmap?) -> Unit = { bitmap ->
            if (imageView.tag == key) {
                if (bitmap != null) {
                    imageView.setImageBitmap(bitmap)
                    onBitmap?.invoke(bitmap)
                }
                else onError?.invoke()
            }
        }
        synchronized(inFlight) {
            val waiting = inFlight[key]
            if (waiting != null) {
                waiting += deliver
                coalescedLoads.incrementAndGet()
                return
            }
            inFlight[key] = mutableListOf(deliver)
        }
        val future = runCatching {
            executor.submit {
                val bitmap = runCatching {
                    loadBitmap(diskKey, key, file, kind, bucket)
                }.getOrNull()
                val callbacks = synchronized(inFlight) {
                    inFlight.remove(key).orEmpty()
                }
                main.post { callbacks.forEach { runCatching { it(bitmap) } } }
            }
        }.getOrNull() ?: run {
            synchronized(inFlight) { inFlight.remove(key) }
            onError?.invoke()
            return
        }
        synchronized(futures) { futures += future }
    }

    private fun loadBitmap(
        diskKey: String,
        memoryKey: String,
        file: DriveFile,
        kind: DriveClient.ImageKind,
        bucket: Int
    ): Bitmap? {
        val diskFile = File(diskDir, diskKey)
        if (diskFile.isFile) {
            decodeSampledFile(diskFile, bucket)?.let { bitmap ->
                diskHits.incrementAndGet()
                diskFile.setLastModified(System.currentTimeMillis())
                memory.put(memoryKey, bitmap)
                return bitmap
            }
            diskFile.delete()
        }
        networkLoads.incrementAndGet()
        val bytes = fetcher(file, kind)
        val bitmap = decodeSampled(bytes, bucket) ?: return null
        runCatching {
            val temp = File(diskDir, "$diskKey.tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(diskFile)) temp.delete()
            pruneDisk()
        }
        memory.put(memoryKey, bitmap)
        return bitmap
    }

    /**
     * Decodifica con muestreo a tamaño visible: una preview grande
     * nunca debe agotar la memoria (un OutOfMemoryError al abrir
     * cerraba la app) y una miniatura de grid no necesita 512 px.
     */
    private fun decodeSampled(bytes: ByteArray, bucket: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImageDecodePolicy.sampleSize(
                bounds.outWidth, bounds.outHeight, bucket
            )
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun decodeSampledFile(file: File, bucket: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImageDecodePolicy.sampleSize(
                bounds.outWidth, bounds.outHeight, bucket
            )
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun pruneDisk() {
        val files = diskDir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_LIMIT_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_LIMIT_BYTES) break
            total -= file.length()
            file.delete()
        }
    }

    /** Resumen local para diagnóstico (contadores desde que se creó). */
    fun statsLine(): String = es.redmidrive.app.i18n.I18n.t(
        "diag.thumbs", es.redmidrive.app.i18n.I18n.current,
        es.redmidrive.app.i18n.I18n.formatNumber(memoryHits.get()),
        es.redmidrive.app.i18n.I18n.formatNumber(diskHits.get()),
        es.redmidrive.app.i18n.I18n.formatNumber(networkLoads.get()))

    fun shutdown() {
        synchronized(futures) {
            futures.forEach { it.cancel(true) }
            futures.clear()
        }
        synchronized(inFlight) { inFlight.clear() }
        executor.shutdownNow()
    }

    companion object {
        private const val DISK_LIMIT_BYTES = 32L * 1024 * 1024

        private fun memoryBudgetBytes(): Int {
            val maxHeapKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
            return (maxHeapKb / 8).coerceIn(4 * 1024, 32 * 1024) * 1024
        }
    }
}

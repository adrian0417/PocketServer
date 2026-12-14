package es.redmidrive.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import es.redmidrive.app.UiKit.button
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.theme
import java.io.File
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Visor PDF interno básico con PdfRenderer de la plataforma.
 *
 * Descarga el original a caché verificando tamaño y SHA-256 (límite
 * [ThumbnailLogic.PDF_VIEW_MAX_BYTES]; por encima se avisa y queda
 * «Abrir con app externa»/«Guardar copia»). La caché se reutiliza por
 * fileId+sha256 si sigue íntegra y se podan los PDF antiguos. Render
 * acotado al ancho de pantalla (lado mayor 2048 px), navegación
 * anterior/siguiente y página n/total. Renderer y descriptor se
 * liberan al cerrar. Si algo falla, [onError] permite el fallback a
 * app externa desde el detalle.
 */
class PdfViewerScreen(
    private val activity: Activity,
    private val downloadOriginal: (DriveFile, OutputStream) -> Unit,
    private val onClose: () -> Unit,
    private val onError: (DriveFile, String) -> Unit
) {
    val root: FrameLayout = FrameLayout(activity).apply {
        visibility = View.GONE
        setBackgroundColor(activity.theme().background)
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var pageView: TextView
    private lateinit var imageView: ImageView
    private lateinit var prevButton: android.widget.Button
    private lateinit var nextButton: android.widget.Button

    private var file: DriveFile? = null
    private var renderer: PdfRenderer? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var currentPage = 0
    private var totalPages = 0
    private var rendering = false
    private var generation = 0
    private var column: LinearLayout? = null

    val isShowing: Boolean get() = root.visibility == View.VISIBLE

    init {
        buildUi()
    }

    private fun buildUi() {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = activity.dp(
                Responsive.screenPaddingDp(activity.responsiveWindow())
            )
            setPadding(pad, activity.dp(8), pad, activity.dp(16))
        }
        this.column = column
        UiKit.applySafeArea(column)
        column.addView(activity.secondaryButton("Volver", R.drawable.ic_back) { close() })
        titleView = activity.label("", 18f, bold = true, topMarginDp = 8).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        column.addView(titleView)
        statusView = activity.label("", 14f, topMarginDp = 4)
        column.addView(statusView)

        imageView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            contentDescription = "Página del PDF"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = activity.dp(8) }
            addView(imageView)
        }
        column.addView(scroll)

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        prevButton = activity.rowButton("Anterior") { goToPage(currentPage - 1) }
        nextButton = activity.rowButton("Siguiente") { goToPage(currentPage + 1) }
        controls.addView(prevButton)
        controls.addView(nextButton)
        column.addView(controls)
        pageView = activity.label("", 14f, bold = true, topMarginDp = 4).apply {
            gravity = android.view.Gravity.CENTER
        }
        column.addView(pageView)
        root.addView(column)
    }

    /** Abre el visor: descarga verificada a caché (o reutiliza) y renderiza. */
    fun show(file: DriveFile) {
        closeRenderer()
        generation++
        val myGeneration = generation
        this.file = file
        currentPage = 0
        totalPages = 0
        titleView.text = file.name
        pageView.text = ""
        imageView.setImageBitmap(null)
        root.visibility = View.VISIBLE
        if (!ThumbnailLogic.pdfViewDecision(file.size)) {
            statusView.text = "Este PDF pesa ${UiKit.formatBytes(file.size)} y supera " +
                "el límite del visor interno " +
                "(${UiKit.formatBytes(ThumbnailLogic.PDF_VIEW_MAX_BYTES)}). " +
                "Usa «Abrir con app externa» o «Guardar copia» en el detalle."
            return
        }
        statusView.text = "Descargando PDF a caché (verificando SHA-256)…"
        thread {
            try {
                val cached = ensureCached(file)
                if (myGeneration != generation) return@thread
                val fd = ParcelFileDescriptor.open(
                    cached, ParcelFileDescriptor.MODE_READ_ONLY
                )
                val pdf = try {
                    PdfRenderer(fd)
                } catch (e: Exception) {
                    runCatching { fd.close() }
                    throw DriveException(
                        0,
                        "Android no pudo abrir el PDF (¿cifrado o dañado?): ${e.message}"
                    )
                }
                ui {
                    if (myGeneration != generation) {
                        runCatching { pdf.close() }
                        runCatching { fd.close() }
                        return@ui
                    }
                    descriptor = fd
                    renderer = pdf
                    totalPages = pdf.pageCount
                    if (totalPages <= 0) {
                        statusView.text = "El PDF no tiene páginas legibles."
                    } else {
                        statusView.text = ""
                        renderPage(0)
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "visor PDF", e)
                ui {
                    if (myGeneration == generation) {
                        statusView.text = "No se pudo abrir el PDF: ${e.message}"
                        onError(file, e.message ?: "error desconocido")
                    }
                }
            }
        }
    }

    private fun goToPage(page: Int) {
        if (rendering || totalPages <= 0) return
        renderPage(ThumbnailLogic.clampPage(page, totalPages))
    }

    private fun renderPage(pageIndex: Int) {
        val pdf = renderer ?: return
        if (rendering) return
        rendering = true
        val myGeneration = generation
        statusView.text = "Renderizando página ${pageIndex + 1}…"
        val targetWidth = minOf(
            activity.resources.displayMetrics.widthPixels, MAX_RENDER_SIDE_PX
        ).coerceAtLeast(1)
        thread {
            var bitmap: Bitmap? = null
            var error: String? = null
            try {
                // PdfRenderer no es thread-safe: un render cada vez y el
                // renderer solo se cierra desde UI al cerrar el visor.
                synchronized(this) {
                    if (myGeneration == generation && renderer === pdf) {
                        pdf.openPage(pageIndex).use { page ->
                            val (width, height) = ThumbnailLogic.pdfRenderSize(
                                page.width, page.height, targetWidth,
                                maxSidePx = MAX_RENDER_SIDE_PX
                            )
                            val rendered = Bitmap.createBitmap(
                                width, height, Bitmap.Config.ARGB_8888
                            )
                            Canvas(rendered).drawColor(Color.WHITE)
                            page.render(
                                rendered, null, null,
                                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                            )
                            bitmap = rendered
                        }
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "visor PDF render", e)
                error = e.message
            }
            ui {
                rendering = false
                if (myGeneration != generation) {
                    bitmap?.recycle()
                    return@ui
                }
                val rendered = bitmap
                if (rendered != null) {
                    currentPage = pageIndex
                    imageView.setImageBitmap(rendered)
                    statusView.text = ""
                } else {
                    statusView.text = "No se pudo renderizar la página: " +
                        (error ?: "error desconocido")
                }
                syncControls()
            }
        }
    }

    private fun syncControls() {
        pageView.text = if (totalPages > 0) {
            "Página ${currentPage + 1} de $totalPages"
        } else ""
        prevButton.isEnabled = currentPage > 0
        nextButton.isEnabled = currentPage < totalPages - 1
    }

    /**
     * Caché por fileId+sha256: reutiliza si tamaño y hash siguen
     * coincidiendo; si no, descarga en streaming verificando ambos y
     * descarta lo que no coincida. Nunca se abre un PDF no verificado.
     */
    private fun ensureCached(file: DriveFile): File {
        val dir = File(activity.cacheDir, "pdf-viewer").apply { mkdirs() }
        val safeId = file.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, "$safeId-${file.sha256.take(16).ifEmpty { "sin-hash" }}.pdf")
        if (target.isFile && target.length() == file.size &&
            (file.sha256.isEmpty() || sha256Of(target) == file.sha256.lowercase())
        ) {
            target.setLastModified(System.currentTimeMillis())
            pruneCache(dir, keep = target)
            return target
        }
        val temp = File(dir, "${target.name}.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        try {
            temp.outputStream().use { raw ->
                // Contador seguro: delega directo al subyacente. El antiguo
                // FilterOutputStream recursaba (write(array)->write(int)->
                // write(array)) y desbordaba la pila al descargar el PDF.
                val counting = LimitedCountingOutputStream(
                    raw,
                    ThumbnailLogic.PDF_VIEW_MAX_BYTES,
                    "El PDF supera el límite del visor interno."
                )
                DigestOutputStream(counting, digest).use { out ->
                    downloadOriginal(file, out)
                }
                written = counting.written
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (written != file.size ||
                (file.sha256.isNotEmpty() && sha != file.sha256.lowercase())
            ) {
                throw DriveException(
                    0, "La descarga no coincide con el original (tamaño/SHA-256); " +
                        "no se abre."
                )
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
        pruneCache(dir, keep = target)
        return target
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Conserva el PDF actual y los dos más recientes; borra el resto. */
    private fun pruneCache(dir: File, keep: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".pdf") }
            ?: return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_CACHED_PDFS)
            .filter { it.absolutePath != keep.absolutePath }
            .forEach { it.delete() }
    }

    /** Padding según el ancho actual (rotación/multiwindow). */
    fun applyResponsive() {
        val pad = activity.dp(
            Responsive.screenPaddingDp(activity.responsiveWindow())
        )
        column?.setPadding(pad, activity.dp(8), pad, activity.dp(16))
    }

    fun close() {
        generation++
        closeRenderer()
        root.visibility = View.GONE
        onClose()
    }

    /** Libera renderer/descriptor (cierre del detalle o de la actividad). */
    fun release() {
        generation++
        closeRenderer()
        root.visibility = View.GONE
    }

    private fun closeRenderer() {
        synchronized(this) {
            runCatching { renderer?.close() }
            renderer = null
            runCatching { descriptor?.close() }
            descriptor = null
        }
        totalPages = 0
        rendering = false
    }

    private fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                if (!activity.isDestroyed) block()
            } catch (t: Throwable) {
                CrashLog.record(activity, "visor PDF UI", t)
            }
        }
    }

    companion object {
        private const val MAX_RENDER_SIDE_PX = 2048
        private const val MAX_CACHED_PDFS = 3
    }
}

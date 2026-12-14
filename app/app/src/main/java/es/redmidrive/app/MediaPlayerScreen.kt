package es.redmidrive.app

import android.app.Activity
import android.content.pm.ActivityInfo
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import es.redmidrive.app.UiKit.button
import es.redmidrive.app.UiKit.dp
import android.content.res.ColorStateList
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.rowPrimaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.themeFor
import java.util.Locale
import es.redmidrive.app.settings.Settings

/** Lógica pura del reproductor (formato de tiempos, seek, progreso). */
object PlayerLogic {

    fun isPlayable(name: String, mime: String): Boolean =
        FileType.category(name, mime) in setOf("Vídeo", "Audio")

    /** "1:23" o "1:02:03"; valores negativos/desconocidos -> "0:00". */
    fun formatTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun timeLabel(positionMs: Long, durationMs: Long): String =
        "${formatTime(positionMs)} / ${formatTime(durationMs)}"

    /** Posición de seek acotada a [0, duración] (duración 0 = sin seek). */
    fun clampSeek(positionMs: Long, durationMs: Long): Long =
        if (durationMs <= 0) 0 else positionMs.coerceIn(0, durationMs)

    /** Progreso 0..1000 para la SeekBar; 0 si aún no hay duración. */
    fun progressPermille(positionMs: Long, durationMs: Long): Int =
        if (durationMs <= 0) 0
        else (clampSeek(positionMs, durationMs) * 1000 / durationMs).toInt()

    /** Inverso de [progressPermille]: permille de la SeekBar -> ms. */
    fun seekTargetMs(permille: Int, durationMs: Long): Long =
        if (durationMs <= 0) 0
        else clampSeek(durationMs * permille.coerceIn(0, 1000) / 1000, durationMs)
}

/**
 * Reproductor interno de vídeo/audio por streaming Range autenticado.
 *
 * Decisión: VideoView/MediaPlayer de la plataforma, sin dependencia
 * nueva (Media3/ExoPlayer aportaría más códecs/contenedores, pero suma
 * varios MB y otra capa; el servidor ya sirve Range y el realme decodifica
 * por hardware MP4/H.264/H.265, WebM, MP3/AAC/OGG/FLAC habituales).
 * La frase viaja solo en la cabecera Authorization que VideoView manda
 * en cada petición (incluidos los Range al hacer seek), nunca en la URL.
 * Limitación: contenedores/códecs que Android no soporta (p. ej. algunos
 * MKV/AVI o audio AC3/DTS) darán error claro y queda «Abrir con app
 * externa» / «Guardar copia» en el detalle.
 *
 * Es una vista overlay reutilizable sobre la actividad (cubre también la
 * navegación); pantalla completa = landscape + UI inmersiva. La
 * actividad declara configChanges de orientación, así que al rotar no
 * se recrea y la posición se mantiene.
 */
class MediaPlayerScreen(
    private val activity: Activity,
    private val onClose: () -> Unit
) {
    val root: FrameLayout = FrameLayout(activity).apply {
        visibility = View.GONE
        setBackgroundColor(
            activity.themeFor(Settings.readPalette(activity), dark = true)
                .mediaBackground
        )
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var timeView: TextView
    private lateinit var playButton: android.widget.Button
    private lateinit var fullscreenButton: android.widget.Button
    private lateinit var seekBar: SeekBar
    private var videoView: VideoView? = null
    private var videoContainer: FrameLayout? = null
    private var column: LinearLayout? = null

    private var file: DriveFile? = null
    private var prepared = false
    private var userSeeking = false
    private var fullscreen = false
    private var savedPositionMs = 0
    private var savedFileId: String? = null
    /** Clave de posición: archivo, o archivo+":motion" en foto en movimiento. */
    private var streamKey: String? = null

    val isShowing: Boolean get() = root.visibility == View.VISIBLE

    init {
        buildUi()
    }

    private fun buildUi() {
        // Reproductor siempre oscuro, pero con la paleta elegida.
        val media = activity.themeFor(
            Settings.readPalette(activity), dark = true
        )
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
        titleView.setTextColor(media.onMedia)
        column.addView(titleView)

        videoContainer = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = activity.dp(8) }
            background = activity.rounded(
                media.mediaSurface, UiKit.Tokens.RADIUS_THUMBNAIL
            )
            clipToOutline = true
        }
        column.addView(videoContainer)

        statusView = activity.label("", 14f, topMarginDp = 8)
        statusView.setTextColor(media.onMedia)
        column.addView(statusView)

        seekBar = SeekBar(activity).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(media.primaryText)
            thumbTintList = ColorStateList.valueOf(media.onMedia)
            progressBackgroundTintList =
                ColorStateList.valueOf(media.outline)
            minimumHeight = activity.dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(4) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val duration = videoView?.duration?.toLong() ?: 0L
                        timeView.text = PlayerLogic.timeLabel(
                            PlayerLogic.seekTargetMs(progress, duration), duration
                        )
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    userSeeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    userSeeking = false
                    val view = videoView ?: return
                    val duration = view.duration.toLong()
                    if (prepared && duration > 0) {
                        view.seekTo(
                            PlayerLogic.seekTargetMs(bar?.progress ?: 0, duration).toInt()
                        )
                    }
                }
            })
        }
        column.addView(seekBar)
        timeView = activity.label("0:00 / 0:00", 14f, topMarginDp = 2)
        timeView.setTextColor(media.onMedia)
        column.addView(timeView)

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        playButton = activity.rowPrimaryButton("Reproducir") { togglePlay() }
        controls.addView(playButton)
        controls.addView(activity.rowButton("−10 s") { seekBy(-10_000) })
        controls.addView(activity.rowButton("+10 s") { seekBy(10_000) })
        fullscreenButton = activity.rowButton("Pantalla completa") { toggleFullscreen() }
        controls.addView(fullscreenButton)
        column.addView(controls)
        root.addView(column)
        applyResponsive()
    }

    /**
     * Muestra el reproductor y empieza el streaming. [url] es la URL del
     * original del cliente ya verificado; [headers] lleva Authorization.
     */
    fun show(
        file: DriveFile,
        url: String,
        headers: Map<String, String>,
        title: String = file.name,
        streamKey: String = file.id
    ) {
        releasePlayer()
        this.file = file
        this.streamKey = streamKey
        prepared = false
        titleView.text = title
        statusView.text = "Conectando con el servidor (streaming, sin descargar entero)…"
        seekBar.progress = 0
        timeView.text = PlayerLogic.timeLabel(0, 0)
        playButton.text = "Reproducir"
        root.visibility = View.VISIBLE
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val view = VideoView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnPreparedListener { player ->
                prepared = true
                player.setOnBufferingUpdateListener { _, _ -> }
                statusView.text = if (file.isAudio) {
                    "${file.typeLabel} · streaming desde el servidor"
                } else {
                    "Streaming desde el servidor (Range autenticado)"
                }
                // Reanuda donde se dejó este mismo archivo, si se conoce.
                if (savedFileId == streamKey && savedPositionMs > 0) {
                    seekTo(savedPositionMs)
                }
                start()
                playButton.text = "Pausar"
                scheduleProgress()
            }
            setOnCompletionListener {
                playButton.text = "Reproducir"
                statusView.text = "Fin de la reproducción."
                savedPositionMs = 0
                updateProgress()
            }
            setOnErrorListener { _, what, extra ->
                prepared = false
                playButton.text = "Reproducir"
                statusView.text = "No se pudo reproducir «${file.name}» en este " +
                    "teléfono (error $what/$extra). Puede ser un códec o " +
                    "contenedor no soportado por Android (p. ej. algunos " +
                    "MKV/AVI/AC3), o que el servidor no responda. Prueba " +
                    "«Abrir con app externa» o «Guardar copia» en el detalle."
                true // sin diálogo del sistema: el mensaje ya es claro
            }
            setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START ->
                        statusView.text = "Cargando (buffer)…"
                    MediaPlayer.MEDIA_INFO_BUFFERING_END ->
                        statusView.text = "Streaming desde el servidor"
                }
                true
            }
        }
        videoView = view
        videoContainer?.removeAllViews()
        videoContainer?.addView(view)
        // La frase va en cabecera, nunca en la URL ni en logs.
        view.setVideoURI(Uri.parse(url), headers)
        view.requestFocus()
    }

    private fun togglePlay() {
        val view = videoView ?: return
        if (!prepared) {
            statusView.text = "Aún conectando/cargando…"
            return
        }
        if (view.isPlaying) {
            view.pause()
            playButton.text = "Reproducir"
        } else {
            // Si terminó, reproducir desde el principio.
            val duration = view.duration
            if (duration > 0 && view.currentPosition >= duration - 250) view.seekTo(0)
            view.start()
            playButton.text = "Pausar"
            scheduleProgress()
        }
    }

    private fun seekBy(deltaMs: Int) {
        val view = videoView ?: return
        if (!prepared) return
        val target = PlayerLogic.clampSeek(
            view.currentPosition.toLong() + deltaMs, view.duration.toLong()
        )
        view.seekTo(target.toInt())
        updateProgress()
    }

    /** Etiqueta corta en ventanas estrechas; descripción completa siempre. */
    private fun fullscreenLabel(): String {
        val narrow = activity.responsiveWindow().widthDp < 600
        return when {
            fullscreen && narrow -> "Salir"
            fullscreen -> "Salir de pantalla completa"
            narrow -> "Completa"
            else -> "Pantalla completa"
        }
    }

    /** Padding y etiquetas según el ancho actual (rotación/multiwindow). */
    fun applyResponsive() {
        val pad = activity.dp(
            Responsive.screenPaddingDp(activity.responsiveWindow())
        )
        column?.setPadding(pad, activity.dp(8), pad, activity.dp(16))
        if (::fullscreenButton.isInitialized) {
            fullscreenButton.text = fullscreenLabel()
            fullscreenButton.contentDescription =
                if (fullscreen) "Salir de pantalla completa"
                else "Pantalla completa"
        }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        if (fullscreen) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            @Suppress("DEPRECATION")
            activity.window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            fullscreenButton.text = fullscreenLabel()
        } else {
            exitFullscreenUi()
        }
    }

    private fun exitFullscreenUi() {
        fullscreen = false
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        if (::fullscreenButton.isInitialized) {
            fullscreenButton.text = fullscreenLabel()
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (!isShowing) return
            updateProgress()
            if (videoView?.isPlaying == true) scheduleProgress()
        }
    }

    private fun scheduleProgress() {
        handler.removeCallbacks(progressRunnable)
        handler.postDelayed(progressRunnable, 500)
    }

    private fun updateProgress() {
        val view = videoView ?: return
        val duration = runCatching { view.duration }.getOrDefault(0).toLong()
        val position = runCatching { view.currentPosition }.getOrDefault(0).toLong()
        if (!userSeeking) {
            seekBar.progress = PlayerLogic.progressPermille(position, duration)
            timeView.text = PlayerLogic.timeLabel(position, duration)
        }
        if (view.isPlaying) playButton.text = "Pausar"
    }

    /** Pausa al salir de la pantalla/app sin perder la posición. */
    fun onPause() {
        val view = videoView ?: return
        runCatching {
            if (prepared) {
                savedPositionMs = view.currentPosition
                savedFileId = streamKey
            }
            if (view.isPlaying) view.pause()
        }
        playButton.text = "Reproducir"
        handler.removeCallbacks(progressRunnable)
    }

    /** Cierra el overlay y libera el reproductor. */
    fun close() {
        onPause()
        releasePlayer()
        exitFullscreenUi()
        root.visibility = View.GONE
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onClose()
    }

    /** Libera recursos (onDestroy de la actividad / cierre del detalle). */
    fun release() {
        handler.removeCallbacks(progressRunnable)
        releasePlayer()
        if (isShowing) {
            exitFullscreenUi()
            root.visibility = View.GONE
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun releasePlayer() {
        handler.removeCallbacks(progressRunnable)
        videoView?.let { view ->
            runCatching {
                if (prepared) {
                    savedPositionMs = view.currentPosition
                    savedFileId = streamKey
                }
            }
            runCatching { view.stopPlayback() }
        }
        videoView = null
        videoContainer?.removeAllViews()
        prepared = false
    }
}

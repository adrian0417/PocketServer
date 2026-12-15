package es.redmidrive.app

import android.content.Context
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Sistema responsive de NestStore (v1.7.1): decisiones puras a partir del
 * ancho/alto disponibles en dp y la escala de fuente del sistema. Sin
 * referencias a modelos concretos: compact < 600 dp, medium 600–839 dp,
 * expanded >= 840 dp (breakpoints habituales de ventana Android). La misma
 * lógica se reaplica al rotar, redimensionar o entrar en multiwindow porque
 * la actividad declara configChanges y llama a applyResponsive().
 */
object Responsive {

    enum class WindowClass { COMPACT, MEDIUM, EXPANDED }

    /** Medidas de la ventana actual (dp) y escala de fuente del sistema. */
    data class Window(
        val widthDp: Int,
        val heightDp: Int,
        val fontScale: Float = 1f
    ) {
        val windowClass: WindowClass get() = windowClass(widthDp)
        val isLandscape: Boolean get() = widthDp > heightDp
        /** Alto escaso (landscape de teléfono, ventana partida baja…). */
        val isShort: Boolean get() = heightDp in 1..519
        val largeFont: Boolean get() = fontScale > 1.3f
    }

    fun windowClass(widthDp: Int): WindowClass = when {
        widthDp >= 840 -> WindowClass.EXPANDED
        widthDp >= 600 -> WindowClass.MEDIUM
        else -> WindowClass.COMPACT
    }

    /** Padding lateral de pantalla: menos en estrecho/fuente grande. */
    fun screenPaddingDp(window: Window): Int = when {
        window.widthDp < 360 || window.largeFont -> 12
        window.widthDp < 600 -> 16
        window.widthDp < 840 -> 24
        else -> 32
    }

    /** Ancho máximo del contenido; en expanded no se estira sin límite. */
    fun contentMaxWidthDp(window: Window): Int = when (window.windowClass) {
        WindowClass.COMPACT -> Int.MAX_VALUE
        WindowClass.MEDIUM -> 760
        WindowClass.EXPANDED -> 1080
    }

    /**
     * Columnas de la galería según ancho útil y celda mínima. Con fuente
     * grande la celda crece (el nombre necesita sitio) y salen menos
     * columnas; nunca menos de 2 ni más de 6.
     */
    fun galleryColumns(
        window: Window,
        scrubberLane: Boolean = false
    ): Int {
        val available = galleryAvailableWidthDp(window, scrubberLane)
        val spacing = gallerySpacingDp(window)
        val minCell = if (window.largeFont) 118 else 98
        val columns = floor((available + spacing).toDouble() / (minCell + spacing))
            .toInt()
        return columns.coerceIn(2, 6)
    }

    /**
     * Gutter fino entre fotos (v1.62.0): 3 dp en todas las
     * densidades y anchos. Antes 8–10 dp de spacing más 3 dp de
     * padding de tarjeta por lado separaban demasiado las
     * miniaturas; ahora la imagen va a sangre y solo queda esta
     * línea de fondo entre foto y foto.
     */
    const val GALLERY_GUTTER_DP = 3

    fun gallerySpacingDp(window: Window): Int = GALLERY_GUTTER_DP

    /**
     * Carril propio del scrubber cronológico (v1.62.0): cuando el
     * asa es visible, la lista reserva este ancho a la derecha y
     * ninguna miniatura entra en él. El asa (centro a 20 dp del
     * borde, semiancho máximo ~17 dp al crecer) queda entera
     * dentro del carril con unos 3 dp de separación de las fotos.
     */
    const val SCRUBBER_LANE_DP = 40

    /** Padding derecho de la lista: carril si hay scrubber. */
    fun galleryRightPaddingDp(
        window: Window,
        scrubberVisible: Boolean
    ): Int = if (scrubberVisible) {
        maxOf(SCRUBBER_LANE_DP, screenPaddingDp(window))
    } else {
        screenPaddingDp(window)
    }

    /** Ancho útil del grid descontando padding y carril. */
    fun galleryAvailableWidthDp(
        window: Window,
        scrubberLane: Boolean = false
    ): Int = window.widthDp - screenPaddingDp(window) -
        galleryRightPaddingDp(window, scrubberLane)

    /** Ancho de celda resultante (dp) para [columns] columnas. */
    fun galleryCellWidthDp(
        window: Window,
        columns: Int,
        scrubberLane: Boolean = false
    ): Int {
        val available = galleryAvailableWidthDp(window, scrubberLane)
        val spacing = gallerySpacingDp(window)
        return ((available - spacing * (columns - 1)) / columns).coerceAtLeast(72)
    }

    /** Alto de miniatura: aspecto 4:3 acotado, igual para toda la fila. */
    fun galleryThumbHeightDp(cellWidthDp: Int): Int =
        (cellWidthDp * 3 / 4).coerceIn(64, 168)

    /**
     * Etiqueta de navegación: una sola línea siempre. «Sincronización» se
     * acorta a «Sincronizar» cuando el hueco por pestaña o la fuente no
     * dejan sitio; el contentDescription conserva el nombre completo.
     */
    fun navLabel(fullLabel: String, window: Window, itemCount: Int = 5): String {
        val perItem = if (useNavRail(window)) 96 else window.widthDp / itemCount
        val tight = perItem < 104 || window.fontScale > 1.15f
        if (!tight) return fullLabel
        // Inglés largo / fuente grande: forma corta visible, nombre
        // completo siempre en contentDescription (TalkBack).
        return when (fullLabel) {
            "Sincronización" -> "Sincronizar"
            "Synchronization" -> "Sync"
            "Settings" -> if (perItem < 72) "Setup" else fullLabel
            else -> fullLabel
        }
    }

    /** Rail lateral en expanded; barra inferior en compact/medium. */
    fun useNavRail(window: Window): Boolean =
        window.windowClass == WindowClass.EXPANDED && !window.isShort

    /** Alto reservado a la etiqueta (11 sp) según la escala de fuente. */
    fun navLabelHeightDp(window: Window): Int =
        ceil(20f * window.fontScale.coerceAtLeast(0.85f)).toInt()

    /**
     * Alto intrínseco de un destino de navegación: padding vertical del
     * destino (5+5) + icono (24) + separación (2) + etiqueta escalada.
     * La píldora seleccionada es el fondo de este destino, así que debe
     * caber entero dentro del área útil de la barra.
     */
    fun navItemContentHeightDp(window: Window): Int =
        5 + 24 + 2 + navLabelHeightDp(window) + 5

    // Chrome vertical completo de la barra inferior. La cápsula de
    // servicios+NestStore añade márgenes y padding propios: si no se
    // reservan aquí, sus destinos quedan recortados aunque Home y
    // Settings (fuera de la cápsula) se vean bien (captura v1.55.0).
    const val NAV_BAR_TOP_PADDING_DP = 4
    const val NAV_BAR_BOTTOM_PADDING_DP = 4
    const val NAV_CAPSULE_MARGIN_DP = 3
    const val NAV_CAPSULE_PADDING_DP = 3

    /**
     * Alto útil de la barra inferior sin el inset del sistema:
     * padding de barra + márgenes/padding de cápsula + destino
     * completo. Es el alto que necesita el destino más exigente
     * (el de dentro de la cápsula), no solo Home/Settings.
     */
    fun navBarHeightDp(window: Window): Int =
        NAV_BAR_TOP_PADDING_DP + NAV_CAPSULE_MARGIN_DP +
            NAV_CAPSULE_PADDING_DP + navItemContentHeightDp(window) +
            NAV_CAPSULE_PADDING_DP + NAV_CAPSULE_MARGIN_DP +
            NAV_BAR_BOTTOM_PADDING_DP

    /** Padding inferior de la barra: respiro propio + inset real. */
    fun navBarBottomPaddingDp(insetBottomDp: Int): Int =
        NAV_BAR_BOTTOM_PADDING_DP + insetBottomDp.coerceAtLeast(0)

    /**
     * Alto total de la barra inferior. El inset se suma una sola vez al
     * alto útil; nunca se absorbe recortando icono, etiqueta o píldora.
     */
    fun navBarTotalHeightDp(window: Window, insetBottomDp: Int): Int =
        navBarHeightDp(window) + insetBottomDp.coerceAtLeast(0)

    /**
     * Botón flotante de subida solo en compact vertical; en medium/expanded
     * o con poco alto pasa a acción de cabecera para no tapar contenido.
     */
    fun useUploadFab(window: Window): Boolean =
        window.windowClass == WindowClass.COMPACT && !window.isShort

    /** Padding inferior del grid para que el FAB nunca tape la última fila. */
    fun galleryBottomPaddingDp(window: Window): Int =
        if (useUploadFab(window)) 96 else 24

    /** Cabecera compacta cuando el alto escasea (landscape, multiwindow). */
    fun headerTitleSp(window: Window): Float = if (window.isShort) 20f else 26f

    fun headerSubtitleMaxLines(window: Window): Int = if (window.isShort) 1 else 3

    fun showHeaderSubtitle(window: Window): Boolean = window.heightDp >= 360

    /**
     * Filas de botones: se apilan en vertical si el ancho es estrecho o la
     * fuente grande; en caso contrario comparten fila con pesos iguales.
     */
    fun stackButtonRow(window: Window, buttonCount: Int = 2): Boolean =
        window.widthDp < 380 || window.largeFont ||
            (buttonCount >= 4 && window.widthDp < 600)

    /** Alto de la preview del detalle: proporción del alto, acotado. */
    fun detailPreviewHeightDp(window: Window): Int {
        val proportional = (window.heightDp * 0.38f).toInt()
        return proportional.coerceIn(180, 420)
    }

    /**
     * Rectángulo exacto del medio en detalle (v1.39.0): encaja el
     * aspecto real —ya orientado por EXIF en servidor/derivado— dentro
     * del ancho útil y un alto máximo, sin estirar ni recortar. El
     * contenedor adopta este tamaño, así no quedan franjas vacías ni
     * el badge de motion cae fuera de la foto. Sin dimensiones
     * conocidas se usa 4:3 provisional y la app reajusta al decodificar.
     */
    fun detailMediaSizeDp(
        window: Window,
        mediaWidth: Long?,
        mediaHeight: Long?
    ): Pair<Int, Int> {
        val maxWidth = (window.widthDp - 2 * screenPaddingDp(window))
            .coerceAtLeast(1)
        val maxHeight = minOf(
            640,
            (window.heightDp * 0.68f).toInt().coerceAtLeast(180)
        )
        val width = mediaWidth?.takeIf { it > 0 } ?: 4L
        val height = mediaHeight?.takeIf { it > 0 } ?: 3L
        val scale = minOf(
            maxWidth.toDouble() / width.toDouble(),
            maxHeight.toDouble() / height.toDouble()
        )
        return maxOf(1, floor(width * scale).toInt()) to
            maxOf(1, floor(height * scale).toInt())
    }

    /** Padding interno de tarjeta según ancho/fuente. */
    fun cardPaddingDp(window: Window): Int =
        if (window.widthDp < 360 || window.largeFont) 12 else 16
}

/** Ventana actual desde la configuración (multiwindow incluido). */
fun Context.responsiveWindow(): Responsive.Window {
    val config = resources.configuration
    val metrics = resources.displayMetrics
    val width = if (config.screenWidthDp > 0) {
        config.screenWidthDp
    } else {
        (metrics.widthPixels / metrics.density).toInt()
    }
    val height = if (config.screenHeightDp > 0) {
        config.screenHeightDp
    } else {
        (metrics.heightPixels / metrics.density).toInt()
    }
    return Responsive.Window(width, height, config.fontScale)
}

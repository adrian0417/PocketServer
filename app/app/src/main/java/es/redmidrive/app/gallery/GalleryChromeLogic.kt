package es.redmidrive.app.gallery

import es.redmidrive.app.DriveFile
import es.redmidrive.app.Responsive
import kotlin.math.floor

/**
 * Chrome inmersivo de Galería, rehecho en v1.31.0.
 *
 * Mecanismo único y simple (KISS): el chrome es un overlay sobre la
 * lista. Su único desplazamiento es `translationY = -offset`, donde
 * offset sigue el delta de scroll acumulado (bajar despeja, subir
 * recupera). Nunca se anima la altura ni se toca el layout, así la
 * lista no se desplaza bajo el dedo ni realimenta el gesto: esa era
 * la causa raíz del bug que sobrevivió a v1.29/v1.30.
 *
 * Estado único con histéresis: Visible / Ocultando / Oculto /
 * Mostrando. Al parar el scroll, [settle] completa hacia el extremo
 * según la fracción recorrida y la última dirección, para no quedar
 * a medias ni parpadear con gestos cortos contrarios.
 */
object GalleryChromeLogic {
    const val ANIMATION_MS = 220L
    /** Fracción desde la que al parar se completa la ocultación. */
    const val SETTLE_HIDE_FRACTION = 0.35f
    /** Fracción bajo la que al parar se completa la recuperación. */
    const val SETTLE_SHOW_FRACTION = 0.65f

    enum class Phase { VISIBLE, HIDING, HIDDEN, SHOWING }

    /**
     * [offsetDp] 0 = chrome dentro, [heightDp] = fuera por arriba.
     * [targetHidden] recuerda el extremo buscado (histéresis).
     */
    data class State(
        val phase: Phase = Phase.VISIBLE,
        val offsetDp: Float = 0f,
        val targetHidden: Boolean = false,
        val lastDirection: Int = 0
    ) {
        val visible: Boolean get() = phase != Phase.HIDDEN
        fun hiddenFraction(heightDp: Float): Float =
            if (heightDp <= 0f) 0f else
                (offsetDp / heightDp).coerceIn(0f, 1f)
    }

    /**
     * Razones para forzar el chrome visible: buscador con foco,
     * detalle abierto o exploración táctil. La selección NO fuerza
     * los filtros: en selección la galería puede seguir despejada y
     * la barra de selección vive abajo, estable.
     */
    fun forceVisible(
        searchFocused: Boolean = false,
        detailOpen: Boolean = false,
        touchExploration: Boolean = false
    ): Boolean = searchFocused || detailOpen || touchExploration

    /**
     * Aplica un delta de scroll real. Positivo = contenido hacia
     * abajo en pantalla no; aquí positivo = bajar por las fotos
     * (dedo hacia arriba), que despeja. Negativo = subir, recupera.
     * [frozen] (pulsación larga/pinza en curso) ignora el delta sin
     * cambiar el estado: ese toque no mueve el chrome.
     * [atTop] y [forceVisible] devuelven el chrome dentro.
     */
    fun onScroll(
        state: State,
        deltaDp: Float,
        heightDp: Float,
        atTop: Boolean,
        frozen: Boolean = false,
        forceVisible: Boolean = false
    ): State {
        if (heightDp <= 0f) return state
        if (atTop || forceVisible) return State()
        if (frozen || deltaDp == 0f) return state
        val offset = (state.offsetDp + deltaDp).coerceIn(0f, heightDp)
        val direction = if (deltaDp > 0f) 1 else -1
        val phase = when {
            offset <= 0f -> Phase.VISIBLE
            offset >= heightDp -> Phase.HIDDEN
            direction > 0 -> Phase.HIDING
            else -> Phase.SHOWING
        }
        return State(
            phase = phase,
            offsetDp = offset,
            targetHidden = when (phase) {
                Phase.HIDDEN -> true
                Phase.VISIBLE -> false
                else -> state.targetHidden
            },
            lastDirection = direction
        )
    }

    /**
     * Al parar el scroll (idle o fin de animación interrumpida):
     * decide el extremo con histéresis. Si ya está en un extremo, se
     * queda. En la banda intermedia manda la última dirección.
     */
    fun settle(state: State, heightDp: Float): State {
        if (heightDp <= 0f) return state
        val fraction = state.hiddenFraction(heightDp)
        val hide = when {
            fraction <= 0f -> false
            fraction >= 1f -> true
            fraction >= SETTLE_SHOW_FRACTION -> true
            fraction <= SETTLE_HIDE_FRACTION -> false
            else -> state.lastDirection > 0 ||
                (state.lastDirection == 0 && state.targetHidden)
        }
        return if (hide) {
            State(Phase.HIDDEN, heightDp, true, state.lastDirection)
        } else {
            State(Phase.VISIBLE, 0f, false, state.lastDirection)
        }
    }

    /** Estado intermedio de la animación de settle (interrumpible). */
    fun animatingTo(
        state: State,
        offsetDp: Float,
        heightDp: Float,
        hide: Boolean
    ): State {
        if (heightDp <= 0f) return state
        val offset = offsetDp.coerceIn(0f, heightDp)
        val phase = when {
            offset <= 0f -> Phase.VISIBLE
            offset >= heightDp -> Phase.HIDDEN
            hide -> Phase.HIDING
            else -> Phase.SHOWING
        }
        return State(phase, offset, hide, if (hide) 1 else -1)
    }

    /**
     * Delta de scroll real entre dos lecturas de la lista, con la
     * altura real de fila. Sin altura conocida no se inventa delta
     * al cambiar de fila (conservador).
     */
    fun scrollDeltaDp(
        previousFirst: Int,
        previousTopDp: Int,
        first: Int,
        topDp: Int,
        rowHeightDp: Int
    ): Int {
        val rows = first - previousFirst
        if (rows == 0) return previousTopDp - topDp
        if (rowHeightDp <= 0) return 0
        return rows * rowHeightDp + (previousTopDp - topDp)
    }

    /** Duración según preferencia de movimiento reducido del sistema. */
    fun animationMs(reduceMotion: Boolean): Long =
        if (reduceMotion) 0L else ANIMATION_MS

    /**
     * Badges esenciales de la celda cuadrícula: nunca nombre ni
     * tamaño (quedan en detalle y vista lista).
     */
    fun gridBadges(
        file: DriveFile,
        offline: Boolean = false
    ): List<String> = buildList {
        if (file.trashed) add("Papelera")
        if (file.isMotion) add(
            es.redmidrive.app.MotionLogic.badgeText(file.motionDurationMs))
        if (file.isVideo) add("▶")
        if (offline) add("Sin conexión")
        if (!file.isImage && !file.isVideo && !file.isMotion &&
            !file.hasThumbnail) {
            add(file.typeLabel)
        }
    }

    /** La celda cuadrícula jamás pinta nombre ni tamaño. */
    const val GRID_SHOWS_NAME = false
    const val GRID_SHOWS_SIZE = false
}

/**
 * Guarda del toque en curso sobre la cuadrícula (v1.31.0).
 *
 * - [Phase.IDLE]: sin dedo.
 * - [Phase.TOUCHING]: dedo apoyado, aún sin pulsación larga.
 * - [Phase.LONG_PRESSED]: la pulsación larga ya entró en selección
 *   en este toque. El padre no intercepta el resto del gesto
 *   (requestDisallowInterceptTouchEvent + GalleryListView), no hay
 *   scroll accidental hasta soltar y el chrome queda congelado tal
 *   cual estaba (visible u oculto: no se fuerza ninguno).
 * - [Phase.PINCHING]: dos dedos; manda la pinza de densidad.
 */
object GalleryGestureGuard {

    enum class Phase { IDLE, TOUCHING, LONG_PRESSED, PINCHING }

    data class State(val phase: Phase = Phase.IDLE) {
        /** Este toque ya seleccionó: su scroll accidental se cancela. */
        val suppressScroll: Boolean get() = phase == Phase.LONG_PRESSED
        /** El chrome no se mueve durante pulsación larga ni pinza. */
        val freezeChrome: Boolean
            get() = phase == Phase.LONG_PRESSED ||
                phase == Phase.PINCHING
        /** Compatibilidad de lectura: mismo significado que freeze. */
        val suppressAutoHide: Boolean get() = freezeChrome
    }

    /** Un DOWN nuevo siempre abre gesto: nunca hereda el anterior. */
    fun onDown(state: State): State = State(Phase.TOUCHING)

    /** Segundo dedo: pinza; cancela cualquier pulsación pendiente. */
    fun onPointerDown(state: State): State = State(Phase.PINCHING)

    /**
     * La pulsación larga entró en selección. Vale desde toque simple
     * o desde IDLE (la celda hija consume el DOWN y la lista puede
     * no verlo). En pinza no selecciona.
     */
    fun onLongPress(state: State): State =
        if (state.phase == Phase.PINCHING) {
            state
        } else {
            State(Phase.LONG_PRESSED)
        }

    /** Soltar o cancelación del sistema: el gesto termina limpio. */
    fun onUpOrCancel(state: State): State = State(Phase.IDLE)

    /** ¿Debe consumirse este MOVE sin hacer scroll? */
    fun consumeMove(state: State): Boolean = state.suppressScroll
}

/**
 * Traza local de gestos para diagnóstico (v1.31.0): anillo en
 * memoria con eventos sin datos personales (sin coordenadas, sin
 * nombres de archivo, sin ids). Solo se vuelca a logcat si la
 * propiedad `debug.redmidrive.gesture_trace` vale 1; en uso normal
 * no escribe nada fuera de memoria.
 */
object GalleryGestureTrace {
    const val CAPACITY = 80
    private val events = ArrayDeque<String>()

    @Synchronized
    fun record(event: String) {
        if (events.size >= CAPACITY) events.removeFirst()
        events.addLast(event)
    }

    @Synchronized
    fun snapshot(): List<String> = events.toList()

    @Synchronized
    fun clear() = events.clear()

    /** Resumen de una línea para diagnóstico, sin datos personales. */
    @Synchronized
    fun summary(): String =
        if (events.isEmpty()) {
            "sin trazas de gesto"
        } else {
            events.takeLast(12).joinToString(" · ")
        }
}

/** Densidad de la cuadrícula elegida por Adrian y persistida. */
enum class GalleryDensity(
    val wire: String,
    val label: String,
    /** Celda mínima (dp) que define cuántas columnas caben. */
    val minCellDp: Int,
    val minCellLargeFontDp: Int,
    val maxColumns: Int
) {
    SMALL("small", "Pequeña", 72, 82, 8),
    MEDIUM("medium", "Mediana", 98, 118, 6),
    LARGE("large", "Grande", 148, 168, 4);

    fun next(): GalleryDensity = when (this) {
        SMALL -> MEDIUM
        MEDIUM -> LARGE
        LARGE -> SMALL
    }

    /** Pinza hacia fuera agranda; hacia dentro reduce; acotado. */
    fun pinched(scaleFactor: Float): GalleryDensity = when {
        scaleFactor > 1.18f -> when (this) {
            SMALL -> MEDIUM
            MEDIUM, LARGE -> LARGE
        }
        scaleFactor < 0.85f -> when (this) {
            LARGE -> MEDIUM
            MEDIUM, SMALL -> SMALL
        }
        else -> this
    }

    companion object {
        val DEFAULT = MEDIUM
        fun decode(value: String?): GalleryDensity =
            entries.firstOrNull { it.wire == value } ?: DEFAULT
    }
}

/** Columnas por ancho útil y densidad; nunca menos de 2. */
fun Responsive.galleryColumns(
    window: Responsive.Window,
    density: GalleryDensity
): Int {
    val available = window.widthDp - 2 * screenPaddingDp(window)
    val spacing = gallerySpacingDp(window)
    val minCell = if (window.largeFont) {
        density.minCellLargeFontDp
    } else {
        density.minCellDp
    }
    val columns = floor(
        (available + spacing).toDouble() / (minCell + spacing)
    ).toInt()
    return columns.coerceIn(2, density.maxColumns)
}

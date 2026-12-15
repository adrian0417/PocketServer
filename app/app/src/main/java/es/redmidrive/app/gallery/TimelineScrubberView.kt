package es.redmidrive.app.gallery

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.i18n.I18n
import kotlin.math.max
import kotlin.math.min

/**
 * Asa lateral de cronología (v1.39.0; completa en v1.40.0;
 * casi toda la altura útil en v1.41.0): pista
 * fina, marcas de año, asa pill y burbuja con mes/año animada en
 * escala/opacidad/desplazamiento al tocar, arrastrar y soltar,
 * como Google Fotos. Con el índice del servidor recorre todo el
 * rango hasta lo más antiguo aunque esas secciones sean aún
 * placeholders. La lista reserva un carril propio a la derecha
 * cuando el asa es visible (v1.62.0): pista, marcas y asa no
 * invaden las miniaturas; solo la burbuja mes/año se dibuja a la
 * izquierda del asa mientras se arrastra. Un solo dedo arrastra;
 * un segundo dedo
 * cancela el arrastre para no competir con la pinza de densidad.
 * Accesible: foco, teclas arriba/abajo y acción de desplazamiento
 * de TalkBack saltan de sección en sección.
 *
 * Arrastrar emite [onScrubPreview] (la lista se mueve ya, con
 * placeholders si hace falta) y soltar/teclear emite
 * [onScrubCommit] (cargar la página de la sección destino).
 */
class TimelineScrubberView(context: Context) : View(context) {

    /** Anclas mes/año vigentes y total de filas virtuales. */
    var anchors: List<TimelineScrubberLogic.Anchor> = emptyList()
        set(value) {
            field = value
            // La burbuja en curso adopta el estado nuevo de su
            // sección (p. ej. «cargando…» desaparece al llegar).
            val current = bubbleAnchor
            if (current != null) {
                bubbleAnchor = value.firstOrNull {
                    it.year == current.year && it.month == current.month
                } ?: current
            }
            updateAccessibility()
            invalidate()
        }
    var totalRows: Int = 0

    /** Fracción 0..1 del asa según la primera fila visible. */
    var fraction: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            if (!dragging) invalidate()
        }

    /** Sección bajo el dedo mientras se arrastra (sin cargar aún). */
    var onScrubPreview: ((TimelineScrubberLogic.Anchor) -> Unit)? = null
    /** Sección destino al soltar/teclear: cargar su página. */
    var onScrubCommit: ((TimelineScrubberLogic.Anchor) -> Unit)? = null
    /** Inicio/fin de arrastre (FAB fuera, chrome congelado). */
    var onDraggingChanged: ((Boolean) -> Unit)? = null

    /** Página del salto en curso: anillo pulsante en el asa. */
    var loading: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** Movimiento reducido del sistema: burbuja sin animación. */
    var reduceMotion: Boolean = false

    var dragging: Boolean = false
        private set

    private var bubbleAnchor: TimelineScrubberLogic.Anchor? = null
    private var bubbleAnim = TimelineScrubberLogic.BubbleAnim.State()
    private var lastFrameMs = 0L
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isFocusable = true
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        updateAccessibility()
    }

    private fun updateAccessibility() {
        contentDescription = TimelineScrubberLogic.accessibilityText(
            TimelineScrubberLogic.anchorForRow(
                anchors,
                TimelineScrubberLogic.rowForFraction(fraction, totalRows)
            ),
            I18n.current
        )
    }

    /**
     * Geometría vigente (v1.41.0): la vista ocupa todo el alto del
     * contenedor y el recorrido se estira entre el chrome visible
     * (o la cabecera pegajosa) y el borde inferior útil. La
     * actualiza GalleryScreen al moverse el chrome, sin layout.
     */
    var trackLayout: TimelineScrubberLogic.TrackLayout =
        TimelineScrubberLogic.trackLayout(0f, 1f, 0f)
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val densityPx: Float
        get() = context.resources.displayMetrics.density
    private val trackTop: Float get() = trackLayout.topDp * densityPx
    private val trackBottom: Float
        get() = max(
            trackTop,
            height - trackLayout.bottomInsetDp * densityPx
        )

    private fun fractionForY(y: Float): Float {
        val span = trackBottom - trackTop
        if (span <= 0f) return 0f
        return ((y - trackTop) / span).coerceIn(0f, 1f)
    }

    private fun yForFraction(value: Float): Float =
        trackTop + value.coerceIn(0f, 1f) * (trackBottom - trackTop)

    /** Avanza la burbuja con el reloj de frames hasta asentarse. */
    private fun scheduleBubbleFrames() {
        if (bubbleAnim.phase !=
            TimelineScrubberLogic.BubbleAnim.Phase.ENTERING &&
            bubbleAnim.phase !=
            TimelineScrubberLogic.BubbleAnim.Phase.EXITING
        ) {
            return
        }
        lastFrameMs = SystemClock.uptimeMillis()
        postOnAnimation {
            val now = SystemClock.uptimeMillis()
            bubbleAnim = TimelineScrubberLogic.BubbleAnim.advance(
                bubbleAnim, now - lastFrameMs)
            lastFrameMs = now
            if (!bubbleAnim.drawn) bubbleAnchor = null
            invalidate()
            scheduleBubbleFrames()
        }
    }

    private fun previewFraction(value: Float) {
        val anchor = TimelineScrubberLogic.anchorForFraction(
            anchors, value, totalRows
        ) ?: return
        val changed = anchor != bubbleAnchor
        bubbleAnchor = anchor
        fraction = TimelineScrubberLogic.fractionForRow(
            anchor.rowIndex, totalRows
        )
        bubbleAnim = TimelineScrubberLogic.BubbleAnim.onDrag(
            bubbleAnim, reduceMotion)
        scheduleBubbleFrames()
        updateAccessibility()
        if (changed) onScrubPreview?.invoke(anchor)
        invalidate()
    }

    private fun commitAnchor(anchor: TimelineScrubberLogic.Anchor) {
        bubbleAnchor = anchor
        fraction = TimelineScrubberLogic.fractionForRow(
            anchor.rowIndex, totalRows
        )
        updateAccessibility()
        onScrubCommit?.invoke(anchor)
        invalidate()
    }

    private fun stepSection(delta: Int): Boolean {
        if (anchors.isEmpty()) return false
        val current = TimelineScrubberLogic.anchorForRow(
            anchors,
            TimelineScrubberLogic.rowForFraction(fraction, totalRows)
        ) ?: return false
        val index = anchors.indexOf(current)
        val target = anchors.getOrNull(
            (index + delta).coerceIn(0, anchors.lastIndex)
        ) ?: return false
        if (target == current) return true
        // Teclado/TalkBack: burbuja breve y salto confirmado.
        bubbleAnim = TimelineScrubberLogic.BubbleAnim.onTouch(
            bubbleAnim, reduceMotion)
        scheduleBubbleFrames()
        onScrubPreview?.invoke(target)
        commitAnchor(target)
        announceForAccessibility(
            TimelineScrubberLogic.bubbleText(target, I18n.current)
                .replace("\n", " ")
        )
        bubbleAnim = TimelineScrubberLogic.BubbleAnim.onRelease(
            bubbleAnim, reduceMotion)
        scheduleBubbleFrames()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (anchors.size < 2) return false
                // Solo el asa (borde derecho) captura: el resto del
                // overlay es transparente al toque y la burbuja puede
                // dibujarse a la izquierda sin bloquear las fotos.
                if (event.x < width - context.dp(trackLayout.touchWidthDp)) {
                    return false
                }
                // El overlay es de alto completo, pero solo captura
                // sobre el recorrido (con holgura para el asa): por
                // encima manda el chrome/cabecera pegajosa.
                val slop = context.dp(36).toFloat()
                if (event.y < trackTop - slop ||
                    event.y > trackBottom + slop
                ) {
                    return false
                }
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                onDraggingChanged?.invoke(true)
                bubbleAnim = TimelineScrubberLogic.BubbleAnim.onTouch(
                    bubbleAnim, reduceMotion)
                scheduleBubbleFrames()
                previewFraction(fractionForY(event.y))
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Segundo dedo: pinza de densidad, no scrubber.
                endDrag(commit = false)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                previewFraction(fractionForY(event.y))
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) return false
                endDrag(commit = true)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                endDrag(commit = false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun endDrag(commit: Boolean) {
        if (!dragging) return
        dragging = false
        val target = bubbleAnchor
        // La burbuja se retira animada; el ancla se conserva hasta
        // que el progreso llega a cero (scheduleBubbleFrames).
        bubbleAnim = TimelineScrubberLogic.BubbleAnim.onRelease(
            bubbleAnim, reduceMotion)
        if (!bubbleAnim.drawn) bubbleAnchor = null
        scheduleBubbleFrames()
        parent?.requestDisallowInterceptTouchEvent(false)
        if (commit && target != null) onScrubCommit?.invoke(target)
        onDraggingChanged?.invoke(false)
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN -> stepSection(1)
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_PAGE_UP -> stepSection(-1)
            else -> super.onKeyDown(keyCode, event)
        }

    override fun performAccessibilityAction(
        action: Int,
        arguments: android.os.Bundle?
    ): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> stepSection(1)
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> stepSection(-1)
        else -> super.performAccessibilityAction(action, arguments)
    }

    override fun onInitializeAccessibilityNodeInfo(
        info: AccessibilityNodeInfo
    ) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(
            AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                if (I18n.current == "en") "Next month" else "Mes siguiente"
            )
        )
        info.addAction(
            AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                if (I18n.current == "en") {
                    "Previous month"
                } else {
                    "Mes anterior"
                }
            )
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (anchors.size < 2 || totalRows <= 1) return
        val theme = context.theme()
        // Centro dentro del carril reservado: el asa entera, aun
        // crecida, queda a la derecha de las miniaturas.
        val centerX = width -
            TimelineScrubberLogic.HANDLE_CENTER_FROM_END_DP * densityPx
        val bubble = bubbleAnim
        // Pista fina semitransparente; se refuerza al arrastrar.
        trackPaint.color = theme.outline
        trackPaint.alpha = (90 + 90 * bubble.alpha).toInt()
        trackPaint.strokeWidth = context.dp(3).toFloat()
        trackPaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(
            centerX, trackTop, centerX, trackBottom, trackPaint
        )
        // Marcas de mes repartidas por todo el recorrido: tick
        // corto por sección, para leer la densidad de meses.
        trackPaint.alpha = (70 + 70 * bubble.alpha).toInt()
        trackPaint.strokeWidth = context.dp(2).toFloat()
        for (anchor in anchors) {
            val y = yForFraction(
                TimelineScrubberLogic.fractionForRow(
                    anchor.rowIndex, totalRows
                )
            )
            canvas.drawLine(
                centerX - context.dp(7), y, centerX, y, trackPaint
            )
        }
        // Marcas de año: punto sobre la pista, dentro del carril.
        // El año en texto ya lo dan la burbuja y la cabecera
        // pegajosa; dibujarlo aquí invadía las fotos (v1.62.0).
        for (anchor in TimelineScrubberLogic.yearMarks(
            anchors, totalRows)
        ) {
            val y = yForFraction(
                TimelineScrubberLogic.fractionForRow(
                    anchor.rowIndex, totalRows
                )
            )
            trackPaint.alpha = 200
            canvas.drawCircle(centerX, y, context.dp(3).toFloat(), trackPaint)
        }
        // Asa pill con «↕», crece con la burbuja sin salir del carril.
        val handleY = yForFraction(fraction)
        val handleHalfW =
            TimelineScrubberLogic.HANDLE_HALF_WIDTH_DP * densityPx *
                bubble.handleScale
        val handleHalfH = trackLayout.thumbHalfHeightDp * densityPx *
            bubble.handleScale
        handlePaint.color = theme.primary
        handlePaint.alpha = 255
        val handleRect = RectF(
            centerX - handleHalfW, handleY - handleHalfH,
            centerX + handleHalfW, handleY + handleHalfH
        )
        canvas.drawRoundRect(
            handleRect, handleHalfW, handleHalfW, handlePaint
        )
        textPaint.color = theme.onPrimary
        textPaint.alpha = 255
        textPaint.textSize = context.dp(15).toFloat() * bubble.handleScale
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.isFakeBoldText = true
        canvas.drawText(
            "↕", centerX, handleY + context.dp(5), textPaint
        )
        // Carga de la página destino: anillo pulsante sobre el asa.
        if (loading) {
            val pulse = 0.5f + 0.5f * kotlin.math.sin(
                SystemClock.uptimeMillis() / 180.0).toFloat()
            handlePaint.style = Paint.Style.STROKE
            handlePaint.strokeWidth = context.dp(3).toFloat()
            handlePaint.alpha = (90 + 140 * pulse).toInt()
            // Anillo pegado al asa: tampoco sale del carril.
            val ring = RectF(
                centerX - handleHalfW - context.dp(2),
                handleY - handleHalfH - context.dp(2),
                centerX + handleHalfW + context.dp(2),
                handleY + handleHalfH + context.dp(2)
            )
            canvas.drawRoundRect(
                ring, handleHalfW, handleHalfW, handlePaint)
            handlePaint.style = Paint.Style.FILL
            postInvalidateOnAnimation()
        }
        // Burbuja mes/año a la izquierda del asa: escala, opacidad y
        // desplazamiento según el progreso de entrada/salida.
        val anchor = bubbleAnchor
        if (bubble.drawn && anchor != null) {
            val lines = TimelineScrubberLogic.bubbleText(
                anchor, I18n.current
            ).split("\n")
            textPaint.textSize = context.dp(15).toFloat()
            val textWidth = lines.maxOf {
                textPaint.measureText(it)
            }
            val lineHeight = context.dp(19).toFloat()
            val bubbleW = textWidth + context.dp(24)
            val bubbleH = lineHeight * lines.size + context.dp(14)
            val bubbleRight = centerX - handleHalfW - context.dp(10)
            val bubbleLeft = max(context.dp(4).toFloat(), bubbleRight - bubbleW)
            val bubbleMinTop = max(
                context.dp(4).toFloat(),
                trackTop - trackLayout.thumbHalfHeightDp * densityPx -
                    context.dp(4)
            )
            val bubbleTop = min(
                max(bubbleMinTop, handleY - bubbleH / 2),
                max(bubbleMinTop, height - bubbleH - context.dp(4))
            )
            canvas.save()
            // Escala desde el borde pegado al asa + desplazamiento
            // de entrada; la opacidad va en los paints.
            val densityPx = context.resources.displayMetrics.density
            canvas.translate(
                bubble.translationXDp * densityPx,
                bubble.translationYDp * densityPx
            )
            canvas.scale(
                bubble.scale, bubble.scale,
                bubbleLeft + bubbleW, bubbleTop + bubbleH / 2
            )
            bubblePaint.color = theme.primary
            bubblePaint.alpha = (255 * bubble.alpha).toInt()
            canvas.drawRoundRect(
                RectF(
                    bubbleLeft, bubbleTop,
                    bubbleLeft + bubbleW, bubbleTop + bubbleH
                ),
                context.dp(14).toFloat(), context.dp(14).toFloat(),
                bubblePaint
            )
            textPaint.color = theme.onPrimary
            textPaint.alpha = (255 * bubble.alpha).toInt()
            textPaint.textAlign = Paint.Align.LEFT
            lines.forEachIndexed { index, line ->
                textPaint.isFakeBoldText = index < 2
                textPaint.textSize = context.dp(
                    if (index < 2) 15 else 11
                ).toFloat()
                canvas.drawText(
                    line,
                    bubbleLeft + context.dp(12),
                    bubbleTop + context.dp(7) +
                        lineHeight * (index + 1) - context.dp(4),
                    textPaint
                )
            }
            canvas.restore()
        }
    }
}

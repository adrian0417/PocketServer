package es.redmidrive.app.gallery

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.abs

/**
 * Visor de foto entera (v1.63.0): lógica pura de zoom/swipe +
 * ImageView con matriz. Pellizco y doble toque para zoom, arrastre
 * para pan con zoom y swipe horizontal a escala de ajuste para
 * cambiar de foto del contexto. Sin dependencias nuevas.
 */
object PhotoViewerLogic {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.5f
    /** Umbral de swipe en dp (se convierte a px en la vista). */
    const val SWIPE_THRESHOLD_DP = 64f

    fun clampScale(scale: Float): Float =
        scale.coerceIn(MIN_SCALE, MAX_SCALE)

    /** Doble toque: alterna ajuste <-> zoom; con zoom vuelve a ajuste. */
    fun doubleTapTarget(current: Float): Float =
        if (current > MIN_SCALE + 0.05f) MIN_SCALE
        else DOUBLE_TAP_SCALE

    fun isZoomed(scale: Float): Boolean = scale > MIN_SCALE + 0.05f

    /**
     * Dirección de swipe: -1 foto anterior, +1 siguiente, 0 ninguno.
     * Solo a escala de ajuste y con gesto claramente horizontal.
     */
    fun swipeDirection(
        dxPx: Float, dyPx: Float, scale: Float, thresholdPx: Float
    ): Int {
        if (isZoomed(scale)) return 0
        if (abs(dxPx) < thresholdPx) return 0
        if (abs(dxPx) < abs(dyPx) * 1.5f) return 0
        return if (dxPx < 0) 1 else -1
    }

    /** Índice vecino acotado; sin bucle al llegar a los extremos. */
    fun neighborIndex(current: Int, direction: Int, count: Int): Int {
        if (count <= 0) return 0
        return (current + direction).coerceIn(0, count - 1)
    }

    /** Fotos navegables del contexto: imágenes vivas, en orden. */
    fun <T> contextPhotos(
        files: List<T>, isImage: (T) -> Boolean,
        isTrashed: (T) -> Boolean
    ): List<T> = files.filter { isImage(it) && !isTrashed(it) }
}

class ZoomableImageView(context: Context) : ImageView(context) {
    var onSingleTap: (() -> Unit)? = null
    var onSwipe: ((Int) -> Unit)? = null
    var onLongPressStart: (() -> Unit)? = null
    var onLongPressEnd: (() -> Unit)? = null

    private val matrix = Matrix()
    private var baseScale = 1f
    private var scale = 1f
    private var translateX = 0f
    private var translateY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var longPressing = false
    private var scaling = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(
                detector: ScaleGestureDetector
            ): Boolean {
                scaling = true
                return true
            }

            override fun onScale(
                detector: ScaleGestureDetector
            ): Boolean {
                val target = PhotoViewerLogic.clampScale(
                    scale * detector.scaleFactor)
                applyScale(target, detector.focusX, detector.focusY)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(
                e: MotionEvent
            ): Boolean {
                if (!longPressing) onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target =
                    PhotoViewerLogic.doubleTapTarget(scale)
                if (target == PhotoViewerLogic.MIN_SCALE) {
                    resetZoom()
                } else {
                    applyScale(target, e.x, e.y)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                longPressing = true
                onLongPressStart?.invoke()
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
        isLongClickable = true
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        resetZoom()
    }

    fun resetZoom() {
        scale = PhotoViewerLogic.MIN_SCALE
        translateX = 0f
        translateY = 0f
        updateMatrix()
    }

    val currentScale: Float get() = scale

    override fun onSizeChanged(
        w: Int, h: Int, oldw: Int, oldh: Int
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateMatrix()
    }

    private fun applyScale(target: Float, focusX: Float, focusY: Float) {
        if (target == scale) return
        // Mantener el punto bajo el foco: t' = f - (f - t) * k.
        val k = target / scale
        translateX = focusX - (focusX - translateX) * k
        translateY = focusY - (focusY - translateY) * k
        scale = target
        clampTranslation()
        updateMatrix()
    }

    private fun clampTranslation() {
        val d = drawable ?: return
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0 || viewH <= 0) return
        val imgW = d.intrinsicWidth * baseScale * scale
        val imgH = d.intrinsicHeight * baseScale * scale
        translateX = if (imgW <= viewW) {
            (viewW - imgW) / 2f
        } else {
            translateX.coerceIn(viewW - imgW, 0f)
        }
        translateY = if (imgH <= viewH) {
            (viewH - imgH) / 2f
        } else {
            translateY.coerceIn(viewH - imgH, 0f)
        }
    }

    private fun updateMatrix() {
        val d = drawable
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (d == null || viewW <= 0 || viewH <= 0 ||
            d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) {
            imageMatrix = Matrix()
            return
        }
        baseScale = minOf(
            viewW / d.intrinsicWidth, viewH / d.intrinsicHeight)
        if (!PhotoViewerLogic.isZoomed(scale)) {
            translateX =
                (viewW - d.intrinsicWidth * baseScale) / 2f
            translateY =
                (viewH - d.intrinsicHeight * baseScale) / 2f
        } else {
            clampTranslation()
        }
        matrix.reset()
        matrix.postScale(baseScale * scale, baseScale * scale)
        matrix.postTranslate(translateX, translateY)
        imageMatrix = matrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaling && event.pointerCount == 1 &&
                    PhotoViewerLogic.isZoomed(scale)) {
                    translateX += event.x - lastX
                    translateY += event.y - lastY
                    clampTranslation()
                    updateMatrix()
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (longPressing) {
                    longPressing = false
                    onLongPressEnd?.invoke()
                } else if (event.actionMasked ==
                    MotionEvent.ACTION_UP && !scaling) {
                    val threshold = PhotoViewerLogic
                        .SWIPE_THRESHOLD_DP *
                        resources.displayMetrics.density
                    val direction = PhotoViewerLogic.swipeDirection(
                        event.x - downX, event.y - downY,
                        scale, threshold)
                    if (direction != 0) onSwipe?.invoke(direction)
                }
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }
}

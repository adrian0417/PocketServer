package es.redmidrive.app.gallery

import android.content.Context
import android.view.MotionEvent
import android.widget.ListView

/**
 * Lista de Galería con intercepto táctil explícito (v1.31.0).
 *
 * Cuando una pulsación larga ya entró en selección, la lista no
 * intercepta el resto de ese toque: el dedo puede moverse sin que
 * AbsListView robe el gesto a la celda, cancele su estado y haga
 * scroll accidental. La celda además pide
 * requestDisallowInterceptTouchEvent(true) al seleccionar; esta
 * clase es la segunda barrera y el punto único de traza.
 *
 * Fuera de ese caso se comporta como un ListView normal: scroll,
 * fling y pinza (gestionada por la pantalla) intactos.
 */
class GalleryListView(context: Context) : ListView(context) {

    /** True entre la pulsación larga que selecciona y UP/CANCEL. */
    var longPressActive: Boolean = false

    /** Observador de eventos para la pantalla (sin consumir). */
    var onGestureEvent: ((MotionEvent) -> Unit)? = null

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Un toque nuevo nunca hereda el bloqueo del anterior:
            // en selección, scroll normal con un dedo funciona.
            longPressActive = false
            return super.onInterceptTouchEvent(event)
        }
        if (longPressActive) {
            // Ese toque ya seleccionó: el padre no lo intercepta.
            return false
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            longPressActive = false
        }
        onGestureEvent?.invoke(event)
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            longPressActive = false
        }
        return super.dispatchTouchEvent(event)
    }
}

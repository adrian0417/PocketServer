package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryChromeLogic
import es.redmidrive.app.gallery.GalleryDensity
import es.redmidrive.app.gallery.GalleryGestureGuard
import es.redmidrive.app.gallery.GalleryGestureTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresión v1.31.0: el chrome es overlay con translationY ligado
 * al delta de scroll (sin animar altura ni desplazar la lista).
 * Bajar despeja la galería, subir recupera filtros, arriba del
 * todo siempre visible. La pulsación larga entra en selección sin
 * que el padre intercepte ese toque y sin forzar los filtros: la
 * barra de selección inferior es la estable.
 */
class GalleryGestureSelectionTest {

    private val height = 300f

    @Test
    fun `secuencia MotionEvent pulsacion larga y arrastre sin soltar`() {
        // DOWN -> pulsación larga (selección) -> MOVE abajo -> UP.
        var guard = GalleryGestureGuard.onDown(
            GalleryGestureGuard.State())
        assertFalse(GalleryGestureGuard.consumeMove(guard))
        guard = GalleryGestureGuard.onLongPress(guard)
        assertEquals(
            GalleryGestureGuard.Phase.LONG_PRESSED, guard.phase)
        assertTrue(GalleryGestureGuard.consumeMove(guard))
        assertTrue(guard.freezeChrome)
        // Chrome oculto antes de seleccionar: se queda oculto, el
        // arrastre de ese toque no lo mueve ni lo resucita.
        var chrome = GalleryChromeLogic.State(
            GalleryChromeLogic.Phase.HIDDEN, height, true, 1)
        repeat(10) {
            chrome = GalleryChromeLogic.onScroll(
                chrome, 40f, height, atTop = false,
                frozen = guard.freezeChrome)
            assertEquals(height, chrome.offsetDp, 0.01f)
            assertEquals(
                GalleryChromeLogic.Phase.HIDDEN, chrome.phase)
        }
        guard = GalleryGestureGuard.onUpOrCancel(guard)
        assertEquals(GalleryGestureGuard.Phase.IDLE, guard.phase)
        assertFalse(GalleryGestureGuard.consumeMove(guard))
    }

    @Test
    fun `pulsacion larga sin DOWN visible tambien protege el gesto`() {
        val guard = GalleryGestureGuard.onLongPress(
            GalleryGestureGuard.State())
        assertTrue(guard.suppressScroll)
        assertTrue(guard.freezeChrome)
    }

    @Test
    fun `un DOWN nuevo nunca hereda la guarda del gesto anterior`() {
        var guard = GalleryGestureGuard.onLongPress(
            GalleryGestureGuard.State())
        guard = GalleryGestureGuard.onDown(guard)
        assertEquals(GalleryGestureGuard.Phase.TOUCHING, guard.phase)
        assertFalse(GalleryGestureGuard.consumeMove(guard))
    }

    @Test
    fun `pinza no selecciona congela chrome y densidad intacta`() {
        var guard = GalleryGestureGuard.onDown(
            GalleryGestureGuard.State())
        guard = GalleryGestureGuard.onPointerDown(guard)
        assertEquals(GalleryGestureGuard.Phase.PINCHING, guard.phase)
        guard = GalleryGestureGuard.onLongPress(guard)
        assertEquals(GalleryGestureGuard.Phase.PINCHING, guard.phase)
        assertTrue(guard.freezeChrome)
        assertFalse(guard.suppressScroll)
        guard = GalleryGestureGuard.onUpOrCancel(guard)
        assertEquals(GalleryGestureGuard.Phase.IDLE, guard.phase)
        assertEquals(
            GalleryDensity.LARGE, GalleryDensity.MEDIUM.pinched(1.4f))
        assertEquals(
            GalleryDensity.SMALL, GalleryDensity.MEDIUM.pinched(0.6f))
    }

    @Test
    fun `seleccion no fuerza filtros y arrastrar no parpadea`() {
        // forceVisible ya no incluye selección: solo buscador,
        // detalle y exploración táctil.
        assertFalse(GalleryChromeLogic.forceVisible())
        assertTrue(
            GalleryChromeLogic.forceVisible(searchFocused = true))
        assertTrue(
            GalleryChromeLogic.forceVisible(detailOpen = true))
        assertTrue(
            GalleryChromeLogic.forceVisible(touchExploration = true))
        // Con selección activa y chrome oculto, bajar sigue
        // despejado y subir recupera: sin parpadeo porque el
        // offset es continuo y acotado.
        var chrome = GalleryChromeLogic.State(
            GalleryChromeLogic.Phase.HIDDEN, height, true, 1)
        for (delta in listOf(120f, 120f, -60f, 60f, 500f)) {
            chrome = GalleryChromeLogic.onScroll(
                chrome, delta, height, atTop = false)
            assertTrue(chrome.offsetDp in 0f..height)
        }
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN, chrome.phase)
        chrome = GalleryChromeLogic.onScroll(
            chrome, -height, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE, chrome.phase)
    }

    @Test
    fun `animacion explicita interrumpida por scroll contrario`() {
        // Animación de selección ocultando a mitad de camino...
        var chrome = GalleryChromeLogic.State(
            GalleryChromeLogic.Phase.HIDING, 150f, true, 1)
        chrome = GalleryChromeLogic.animatingTo(
            chrome, 210f, height, hide = true)
        assertEquals(210f, chrome.offsetDp, 0.01f)
        // ...y el usuario sube: se continúa desde 210, sin salto.
        chrome = GalleryChromeLogic.onScroll(
            chrome, -90f, height, atTop = false)
        assertEquals(120f, chrome.offsetDp, 0.01f)
        assertEquals(
            GalleryChromeLogic.Phase.SHOWING, chrome.phase)
        // Al parar no hay snap: queda parcial donde estaba.
        chrome = GalleryChromeLogic.settle(chrome, height)
        assertEquals(
            GalleryChromeLogic.Phase.SHOWING, chrome.phase)
        assertEquals(120f, chrome.offsetDp, 0.01f)
    }

    @Test
    fun `rotacion resetea a visible sin estado heredado`() {
        // applyResponsive/showChrome construyen State() nuevo.
        val rotated = GalleryChromeLogic.State()
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE, rotated.phase)
        assertEquals(0f, rotated.offsetDp, 0.01f)
        assertEquals(0f, rotated.hiddenFraction(height), 0.01f)
        // Con otro alto (landscape) el offset se acota igual.
        var chrome = GalleryChromeLogic.onScroll(
            rotated, 500f, 180f, atTop = false)
        assertEquals(180f, chrome.offsetDp, 0.01f)
        chrome = GalleryChromeLogic.onScroll(
            chrome, -500f, 180f, atTop = true)
        assertEquals(0f, chrome.offsetDp, 0.01f)
    }

    @Test
    fun `delta real por altura de fila sin fabricar fijo`() {
        assertEquals(
            20,
            GalleryChromeLogic.scrollDeltaDp(
                previousFirst = 4, previousTopDp = 0,
                first = 4, topDp = -20, rowHeightDp = 120))
        assertEquals(
            110,
            GalleryChromeLogic.scrollDeltaDp(
                previousFirst = 4, previousTopDp = -100,
                first = 5, topDp = -90, rowHeightDp = 120))
        assertEquals(
            0,
            GalleryChromeLogic.scrollDeltaDp(
                previousFirst = 4, previousTopDp = -100,
                first = 5, topDp = 0, rowHeightDp = 0))
        assertTrue(
            GalleryChromeLogic.scrollDeltaDp(
                previousFirst = 5, previousTopDp = 0,
                first = 4, topDp = -30, rowHeightDp = 120) < 0)
    }

    @Test
    fun `traza local acotada sin datos personales`() {
        GalleryGestureTrace.clear()
        repeat(GalleryGestureTrace.CAPACITY + 20) { index ->
            GalleryGestureTrace.record("scroll d=$index HIDING")
        }
        val snapshot = GalleryGestureTrace.snapshot()
        assertEquals(GalleryGestureTrace.CAPACITY, snapshot.size)
        assertTrue(snapshot.first().contains("d=20"))
        assertFalse(GalleryGestureTrace.summary().contains(".jpg"))
        GalleryGestureTrace.clear()
        assertEquals(
            "sin trazas de gesto", GalleryGestureTrace.summary())
    }

    @Test
    fun `escenario completo bajar despeja seleccionar subir recupera`() {
        // 1) Bajar por las fotos: galería despejada.
        var chrome = GalleryChromeLogic.State()
        chrome = GalleryChromeLogic.onScroll(
            chrome, 180f, height, atTop = false)
        chrome = GalleryChromeLogic.settle(chrome, height)
        assertEquals(180f, chrome.offsetDp, 0.01f)
        assertEquals(
            GalleryChromeLogic.Phase.HIDING, chrome.phase)
        chrome = GalleryChromeLogic.onScroll(
            chrome, 180f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN, chrome.phase)
        // 2) Pulsación larga con filtros ocultos: entra selección,
        //    arrastre sin soltar no mueve nada.
        var guard = GalleryGestureGuard.onDown(
            GalleryGestureGuard.State())
        guard = GalleryGestureGuard.onLongPress(guard)
        repeat(5) {
            chrome = GalleryChromeLogic.onScroll(
                chrome, 60f, height, atTop = false,
                frozen = guard.freezeChrome)
        }
        assertEquals(height, chrome.offsetDp, 0.01f)
        guard = GalleryGestureGuard.onUpOrCancel(guard)
        // 3) Scroll en selección: bajar sigue despejado...
        chrome = GalleryChromeLogic.onScroll(
            chrome, 100f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN, chrome.phase)
        // 4) ...y subir recupera los filtros.
        chrome = GalleryChromeLogic.onScroll(
            chrome, -160f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.SHOWING, chrome.phase)
        chrome = GalleryChromeLogic.settle(chrome, height)
        assertEquals(140f, chrome.offsetDp, 0.01f)
        chrome = GalleryChromeLogic.onScroll(
            chrome, -160f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE, chrome.phase)
        // 5) Arriba del todo siempre visible.
        chrome = GalleryChromeLogic.onScroll(
            GalleryChromeLogic.State(
                GalleryChromeLogic.Phase.HIDDEN, height, true, 1),
            50f, height, atTop = true)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE, chrome.phase)
    }
}

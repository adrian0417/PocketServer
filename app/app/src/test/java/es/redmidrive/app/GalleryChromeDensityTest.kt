package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryChromeLogic
import es.redmidrive.app.gallery.GalleryDensity
import es.redmidrive.app.gallery.GalleryFabLogic
import es.redmidrive.app.gallery.galleryColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Chrome overlay, densidades y celda solo imagen (v1.31.0). */
class GalleryChromeDensityTest {

    private fun file(
        name: String = "IMG20261203.jpg",
        mime: String = "image/jpeg",
        favorite: Boolean = false,
        trashed: Boolean = false,
        hasThumbnail: Boolean = true
    ) = DriveFile(
        id = name, name = name, folder = "", folderId = null,
        mime = mime, size = 3_700_000, sha256 = name,
        status = "stored", favorite = favorite,
        hasThumbnail = hasThumbnail, hasPreview = true,
        createdAtSec = 1, updatedAtSec = 1, backedUpAtSec = null,
        deletedAtSec = if (trashed) 2 else null)

    @Test
    fun `offset sigue el delta bajar despeja y subir recupera`() {
        val height = 300f
        var state = GalleryChromeLogic.State()
        state = GalleryChromeLogic.onScroll(
            state, 120f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.HIDING, state.phase)
        assertEquals(120f, state.offsetDp, 0.01f)
        state = GalleryChromeLogic.onScroll(
            state, 240f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN, state.phase)
        assertEquals(height, state.offsetDp, 0.01f)
        // Seguir bajando no lo resucita ni pasa del alto.
        state = GalleryChromeLogic.onScroll(
            state, 80f, height, atTop = false)
        assertEquals(height, state.offsetDp, 0.01f)
        // Subir recupera proporcionalmente, sin umbral que esperar.
        state = GalleryChromeLogic.onScroll(
            state, -100f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.SHOWING, state.phase)
        assertEquals(200f, state.offsetDp, 0.01f)
        state = GalleryChromeLogic.onScroll(
            state, -500f, height, atTop = false)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE, state.phase)
        assertEquals(0f, state.offsetDp, 0.01f)
    }

    @Test
    fun `arriba o forzado siempre visible y congelado no se mueve`() {
        val height = 300f
        val hidden = GalleryChromeLogic.State(
            GalleryChromeLogic.Phase.HIDDEN, height, true, 1)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.onScroll(
                hidden, 100f, height, atTop = true).phase)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.onScroll(
                hidden, 100f, height, atTop = false,
                forceVisible = true).phase)
        // Congelado (pulsación larga/pinza): ni oculta ni muestra.
        assertEquals(
            hidden,
            GalleryChromeLogic.onScroll(
                hidden, -100f, height, atTop = false, frozen = true))
        assertEquals(
            0L, GalleryChromeLogic.animationMs(reduceMotion = true))
        assertTrue(
            GalleryChromeLogic.animationMs(reduceMotion = false) > 0)
    }

    @Test
    fun `settle con histeresis segun fraccion y direccion`() {
        val height = 300f
        fun state(offset: Float, direction: Int) =
            GalleryChromeLogic.State(
                if (direction > 0) {
                    GalleryChromeLogic.Phase.HIDING
                } else {
                    GalleryChromeLogic.Phase.SHOWING
                },
                offset, direction > 0, direction)
        // Poco recorrido bajando: vuelve dentro.
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.settle(state(60f, 1), height).phase)
        // Mucho recorrido bajando: completa fuera.
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN,
            GalleryChromeLogic.settle(state(180f, 1), height).phase)
        // Banda intermedia: manda la última dirección.
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN,
            GalleryChromeLogic.settle(state(150f, 1), height).phase)
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.settle(state(150f, -1), height).phase)
        // Casi recuperado subiendo: dentro; apenas subido: fuera.
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.settle(state(90f, -1), height).phase)
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN,
            GalleryChromeLogic.settle(state(240f, -1), height).phase)
    }

    @Test
    fun `densidad persiste por wire y pinza acota`() {
        for (density in GalleryDensity.entries) {
            assertEquals(density, GalleryDensity.decode(density.wire))
        }
        assertEquals(
            GalleryDensity.MEDIUM, GalleryDensity.decode(null))
        assertEquals(
            GalleryDensity.MEDIUM, GalleryDensity.decode("basura"))
        assertEquals(
            GalleryDensity.LARGE, GalleryDensity.MEDIUM.pinched(1.4f))
        assertEquals(
            GalleryDensity.LARGE, GalleryDensity.LARGE.pinched(2f))
        assertEquals(
            GalleryDensity.SMALL, GalleryDensity.MEDIUM.pinched(0.6f))
        assertEquals(
            GalleryDensity.SMALL, GalleryDensity.SMALL.pinched(0.5f))
        assertEquals(
            GalleryDensity.MEDIUM, GalleryDensity.MEDIUM.pinched(1.05f))
    }

    @Test
    fun `columnas por densidad en anchos reales y fuente grande`() {
        for (width in listOf(320, 360, 411, 600, 840)) {
            val window = Responsive.Window(width, 800)
            val small = Responsive.galleryColumns(
                window, GalleryDensity.SMALL)
            val medium = Responsive.galleryColumns(
                window, GalleryDensity.MEDIUM)
            val large = Responsive.galleryColumns(
                window, GalleryDensity.LARGE)
            assertTrue("$width: $small>=$medium>=$large",
                small >= medium && medium >= large)
            assertTrue(large >= 2)
            assertTrue(small <= GalleryDensity.SMALL.maxColumns)
            val cell = Responsive.galleryCellWidthDp(window, medium)
            assertTrue(cell in 72..240)
        }
        assertEquals(4, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.SMALL))
        assertEquals(3, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.MEDIUM))
        assertEquals(2, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.LARGE))
        // Rotación/landscape y fuente grande siguen acotados.
        val landscape = Responsive.Window(840, 411)
        assertTrue(Responsive.galleryColumns(
            landscape, GalleryDensity.SMALL) >=
            Responsive.galleryColumns(landscape, GalleryDensity.LARGE))
        val largeFont = Responsive.Window(411, 800, fontScale = 1.5f)
        assertTrue(Responsive.galleryColumns(
            largeFont, GalleryDensity.MEDIUM) <= 3)
    }

    @Test
    fun `cuadricula sin nombre ni tamano solo badges esenciales`() {
        assertFalse(GalleryChromeLogic.GRID_SHOWS_NAME)
        assertFalse(GalleryChromeLogic.GRID_SHOWS_SIZE)
        assertEquals(
            emptyList<String>(),
            GalleryChromeLogic.gridBadges(file()))
        assertEquals(
            listOf("▶"),
            GalleryChromeLogic.gridBadges(
                file(name = "clip.mp4", mime = "video/mp4")))
        assertEquals(
            listOf("Sin conexión"),
            GalleryChromeLogic.gridBadges(file(), offline = true))
        assertEquals(
            listOf("Papelera"),
            GalleryChromeLogic.gridBadges(file(trashed = true)))
        val badges = GalleryChromeLogic.gridBadges(
            file(name = "clip.mp4", mime = "video/mp4"), offline = true)
        assertFalse(badges.any { it.contains("clip") })
        assertFalse(badges.any { it.contains("MB") })
    }

    // ---- FAB «Subir» animado (v1.40.0) ----

    @Test
    fun `fab sigue al chrome bajar oculta y subir devuelve`() {
        assertEquals(0f, GalleryFabLogic.targetHiddenFraction(0f))
        assertEquals(0.5f, GalleryFabLogic.targetHiddenFraction(0.5f))
        assertEquals(1f, GalleryFabLogic.targetHiddenFraction(1f))
        // Arriba del todo o chrome forzado: siempre dentro.
        assertEquals(0f, GalleryFabLogic.targetHiddenFraction(
            1f, atTop = true))
        assertEquals(0f, GalleryFabLogic.targetHiddenFraction(
            1f, forceVisible = true))
        // Scrubbing lo retira aunque el chrome esté visible.
        assertEquals(1f, GalleryFabLogic.targetHiddenFraction(
            0f, scrubbing = true, atTop = true))
        // Al detener, queda como asiente el chrome (visible u oculto).
        val settledHidden = GalleryChromeLogic.settle(
            GalleryChromeLogic.State(
                GalleryChromeLogic.Phase.HIDING, 240f, true, 1), 300f)
        assertEquals(1f, GalleryFabLogic.targetHiddenFraction(
            settledHidden.hiddenFraction(300f)))
        val settledVisible = GalleryChromeLogic.settle(
            GalleryChromeLogic.State(
                GalleryChromeLogic.Phase.SHOWING, 60f, false, -1), 300f)
        assertEquals(0f, GalleryFabLogic.targetHiddenFraction(
            settledVisible.hiddenFraction(300f)))
    }

    @Test
    fun `fab transforma alpha desplazamiento y escala sin layout`() {
        val shown = GalleryFabLogic.transform(0f)
        assertEquals(1f, shown.alpha, 0.001f)
        assertEquals(0f, shown.translationYDp, 0.001f)
        assertEquals(1f, shown.scale, 0.001f)
        assertTrue(shown.clickable)
        assertFalse(shown.fullyHidden)
        val half = GalleryFabLogic.transform(0.5f)
        assertTrue(half.alpha in 0.1f..0.9f)
        assertTrue(half.translationYDp > 0f)
        assertTrue(half.scale < 1f)
        assertFalse(half.clickable)
        val hidden = GalleryFabLogic.transform(1f)
        assertEquals(0f, hidden.alpha, 0.001f)
        assertEquals(GalleryFabLogic.HIDE_TRANSLATION_DP,
            hidden.translationYDp, 0.001f)
        assertFalse(hidden.clickable)
        assertTrue(hidden.fullyHidden)
        // Fuera de rango se acota.
        assertEquals(1f, GalleryFabLogic.transform(2f).hiddenFraction)
        assertEquals(0f, GalleryFabLogic.transform(-1f).hiddenFraction)
    }

    @Test
    fun `fab anima al asentar y sigue al dedo al hacer scroll`() {
        assertTrue(GalleryFabLogic.shouldAnimate(
            0f, 1f, scrolling = false))
        assertFalse(GalleryFabLogic.shouldAnimate(
            0f, 1f, scrolling = true))
        assertFalse(GalleryFabLogic.shouldAnimate(
            0f, 1f, scrolling = false, reduceMotion = true))
        assertFalse(GalleryFabLogic.shouldAnimate(
            0.5f, 0.5f, scrolling = false))
        assertEquals(0L, GalleryFabLogic.animationMs(true))
        assertTrue(GalleryFabLogic.animationMs(false) > 0)
    }

    @Test
    fun `fab no tapa la ultima fila en ventana compacta`() {
        val compact = Responsive.Window(411, 800)
        assertTrue(Responsive.useUploadFab(compact))
        // El padding inferior reserva el hueco del FAB siempre,
        // visible u oculto: la última fila sale de debajo.
        assertEquals(96, Responsive.galleryBottomPaddingDp(compact))
        assertTrue(Responsive.galleryBottomPaddingDp(compact) >
            GalleryFabLogic.HIDE_TRANSLATION_DP.toInt())
    }
}

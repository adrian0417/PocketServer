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
    fun `parcial estable al parar sin snap tipo youtube`() {
        val height = 300f
        fun state(offset: Float, direction: Int) =
            GalleryChromeLogic.State(
                if (direction > 0) {
                    GalleryChromeLogic.Phase.HIDING
                } else {
                    GalleryChromeLogic.Phase.SHOWING
                },
                offset, direction > 0, direction)
        // Al soltar/terminar inercia queda donde estaba, a medias.
        for ((offset, direction) in listOf(
            60f to 1, 150f to 1, 150f to -1,
            90f to -1, 240f to -1)) {
            val settled = GalleryChromeLogic.settle(
                state(offset, direction), height)
            assertEquals(offset, settled.offsetDp, 0.01f)
            assertEquals(
                if (direction > 0) {
                    GalleryChromeLogic.Phase.HIDING
                } else {
                    GalleryChromeLogic.Phase.SHOWING
                }, settled.phase)
        }
        // Solo los extremos reales son visible/oculto.
        assertEquals(
            GalleryChromeLogic.Phase.VISIBLE,
            GalleryChromeLogic.settle(state(0f, -1), height).phase)
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN,
            GalleryChromeLogic.settle(state(height, 1), height).phase)
        // Delta exacto: fracciones de dp no se pierden por evento.
        assertEquals(
            0.5f,
            GalleryChromeLogic.scrollDeltaDpExact(
                previousFirst = 4, previousTopPx = 0,
                first = 4, topPx = -1, rowHeightPx = 240,
                density = 2f), 0.001f)
        assertEquals(
            109.5f,
            GalleryChromeLogic.scrollDeltaDpExact(
                previousFirst = 4, previousTopPx = -201,
                first = 5, topPx = -180, rowHeightPx = 240,
                density = 2f), 0.001f)
    }

    @Test
    fun `tocar scrubber oculta chrome y soltar no lo resucita`() {
        val height = 300f
        // Tocar/arrastrar: destino totalmente oculto, animado por
        // la pantalla sin snap ni hueco.
        val hidden = GalleryChromeLogic.scrubberHidden(height)!!
        assertEquals(
            GalleryChromeLogic.Phase.HIDDEN, hidden.phase)
        assertEquals(height, hidden.offsetDp, 0.01f)
        assertTrue(hidden.targetHidden)
        // Forzado visible (exploración táctil/detalle): no oculta.
        assertEquals(
            null,
            GalleryChromeLogic.scrubberHidden(
                height, forceVisible = true))
        // Soltar lejos de arriba: sigue oculto, sin reaparición.
        assertEquals(
            hidden,
            GalleryChromeLogic.afterScrubberRelease(
                hidden, height, atTop = false))
        // Soltar a media animación: parcial estable, sin snap.
        val partial = GalleryChromeLogic.animatingTo(
            GalleryChromeLogic.State(), 120f, height, hide = true)
        val released = GalleryChromeLogic.afterScrubberRelease(
            partial, height, atTop = false)
        assertEquals(120f, released.offsetDp, 0.01f)
        assertEquals(
            GalleryChromeLogic.Phase.HIDING, released.phase)
        // Scroll posterior proporcional tipo YouTube desde ahí.
        val revealed = GalleryChromeLogic.onScroll(
            hidden, -100f, height, atTop = false)
        assertEquals(200f, revealed.offsetDp, 0.01f)
        assertEquals(
            GalleryChromeLogic.Phase.SHOWING, revealed.phase)
        // Arriba del todo al soltar: vuelve visible (animado).
        assertEquals(
            GalleryChromeLogic.State(),
            GalleryChromeLogic.afterScrubberRelease(
                hidden, height, atTop = true))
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
        // Gutter fino de 3 dp (v1.62.0): la densidad pequeña gana
        // una columna en 411 dp sin encoger la celda bajo su mínimo.
        assertEquals(5, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.SMALL))
        assertEquals(3, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.MEDIUM))
        assertEquals(2, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.LARGE))
        // Con el carril del scrubber reservado ninguna densidad
        // mete una columna bajo el asa: columnas y celda se
        // calculan sin ese ancho y la fila cabe entera a su izquierda.
        for (density in GalleryDensity.entries) {
            val window = Responsive.Window(411, 800)
            val withLane = Responsive.galleryColumns(
                window, density, scrubberLane = true)
            val withoutLane = Responsive.galleryColumns(window, density)
            assertTrue(withLane <= withoutLane)
            val cell = Responsive.galleryCellWidthDp(
                window, withLane, scrubberLane = true)
            val rowWidth = Responsive.screenPaddingDp(window) +
                withLane * cell +
                (withLane - 1) * Responsive.gallerySpacingDp(window)
            assertTrue(
                "$density fila $rowWidth invade el carril",
                rowWidth <= window.widthDp - Responsive.SCRUBBER_LANE_DP)
        }
        assertEquals(4, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.SMALL,
            scrubberLane = true))
        assertEquals(3, Responsive.galleryColumns(
            Responsive.Window(411, 800), GalleryDensity.MEDIUM,
            scrubberLane = true))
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
        // Al detener, el FAB sigue la fracción parcial estable.
        val partialHidden = GalleryChromeLogic.settle(
            GalleryChromeLogic.State(
                GalleryChromeLogic.Phase.HIDING, 240f, true, 1), 300f)
        assertEquals(0.8f, GalleryFabLogic.targetHiddenFraction(
            partialHidden.hiddenFraction(300f)), 0.001f)
        val partialVisible = GalleryChromeLogic.settle(
            GalleryChromeLogic.State(
                GalleryChromeLogic.Phase.SHOWING, 60f, false, -1), 300f)
        assertEquals(0.2f, GalleryFabLogic.targetHiddenFraction(
            partialVisible.hiddenFraction(300f)), 0.001f)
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
    fun `fab anima al volver de scrubbing y sigue al dedo`() {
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

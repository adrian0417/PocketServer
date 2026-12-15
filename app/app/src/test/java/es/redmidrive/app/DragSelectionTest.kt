package es.redmidrive.app

import es.redmidrive.app.gallery.DragSelectionLogic
import es.redmidrive.app.gallery.SelectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DragSelectionTest {
    private val ids = listOf("a", "b", "c", "d", "e", "f")

    @Test
    fun longPressUnselectedDragSelectsRangeAndBacktrackingShrinks() {
        var session = DragSelectionLogic.start(ids, emptySet(), "b")!!
        assertTrue(session.selectMode)
        assertEquals(setOf("b"), session.selectedIds)

        session = DragSelectionLogic.moveToId(session, "e")
        assertEquals(setOf("b", "c", "d", "e"), session.selectedIds)

        // Retroceder no alterna: restaura el baseline fuera del rango.
        session = DragSelectionLogic.moveToId(session, "c")
        assertEquals(setOf("b", "c"), session.selectedIds)

        // Cruzar el ancla hacia arriba selecciona el otro lado.
        session = DragSelectionLogic.moveToId(session, "a")
        assertEquals(setOf("a", "b"), session.selectedIds)
    }

    @Test
    fun longPressSelectedDragDeselectsRangeKeepingBaselineOutside() {
        var session = DragSelectionLogic.start(
            ids, setOf("a", "c", "d", "f"), "c")!!
        assertFalse(session.selectMode)
        assertEquals(setOf("a", "d", "f"), session.selectedIds)

        session = DragSelectionLogic.moveToId(session, "e")
        assertEquals(setOf("a", "f"), session.selectedIds)

        session = DragSelectionLogic.moveToId(session, "d")
        assertEquals(setOf("a", "f"), session.selectedIds)

        session = DragSelectionLogic.moveToId(session, "c")
        assertEquals(setOf("a", "d", "f"), session.selectedIds)
    }

    @Test
    fun anchorOutsideSequenceDoesNotStartAndMoveClamps() {
        assertNull(DragSelectionLogic.start(ids, emptySet(), "zzz"))
        var session = DragSelectionLogic.start(ids, emptySet(), "c")!!
        session = DragSelectionLogic.moveTo(session, 999)
        assertEquals(ids.lastIndex, session.currentIndex)
        session = DragSelectionLogic.moveTo(session, -10)
        assertEquals(0, session.currentIndex)
        // Id desconocido (placeholder/fila sin archivo): no mueve.
        assertEquals(
            session,
            DragSelectionLogic.moveToId(session, "placeholder"))
    }

    @Test
    fun selectionStateReplaceAppliesDragResult() {
        val selection = SelectionState()
        selection.startWith("a")
        selection.replace(listOf("b", "c", ""))
        assertEquals(listOf("b", "c"), selection.selectedIds)
        selection.replace(emptyList())
        assertFalse(selection.active)
    }

    @Test
    fun autoScrollOnlyNearEdgesAndProportional() {
        val geometry = DragSelectionLogic.EdgeGeometry(
            zoneTopPx = 100f, zoneBottomPx = 900f,
            topEdgePx = 80f, bottomEdgePx = 80f)
        fun velocity(y: Float) =
            DragSelectionLogic.autoScrollPxPerFrame(
                yPx = y, geometry = geometry,
                maxPxPerFrame = 20f)
        assertEquals(0, velocity(500f))
        assertTrue(velocity(179f) < 0)
        assertTrue(velocity(120f) < velocity(170f))
        assertEquals(-20, velocity(100f))
        assertTrue(velocity(821f) > 0)
        assertTrue(velocity(880f) > velocity(830f))
        assertEquals(20, velocity(900f))
        // Más allá del borde sigue acotado.
        assertEquals(20, velocity(1200f))
        assertEquals(-20, velocity(-50f))
    }

    @Test
    fun autoScrollAcceleratesWithDepthAndBarWaitsForRelease() {
        val geometry = DragSelectionLogic.EdgeGeometry(
            100f, 900f, 128f, 128f)
        fun velocity(y: Float) =
            DragSelectionLogic.autoScrollPxPerFrame(
                y, geometry, 16f)
        val shallow = velocity(804f)
        val middle = velocity(836f)
        val deep = velocity(868f)
        val bottom = velocity(900f)
        assertTrue(shallow in 1..2)
        assertTrue(middle > shallow)
        assertTrue(deep > middle * 2)
        assertEquals(16, bottom)
        assertTrue(bottom > deep)
        // Simetría arriba: cuanto más cerca del techo, más rápido.
        assertTrue(velocity(132f) < velocity(164f))
        assertEquals(-16, velocity(100f))
        assertEquals(128, DragSelectionLogic.EDGE_ZONE_DP)
        assertEquals(
            16, DragSelectionLogic.MAX_AUTO_SCROLL_DP_PER_FRAME)
        assertFalse(DragSelectionLogic.selectionBarVisible(
            selectionActive = true, dragging = true))
        assertTrue(DragSelectionLogic.selectionBarVisible(
            selectionActive = true, dragging = false))
        assertFalse(DragSelectionLogic.selectionBarVisible(
            selectionActive = false, dragging = false))
    }

    @Test
    fun autoScrollCubicRampAndTopPadding() {
        val geometry = DragSelectionLogic.EdgeGeometry(
            100f, 900f, 80f, 80f)
        fun velocity(y: Float) =
            DragSelectionLogic.autoScrollPxPerFrame(
                y, geometry, 20f)
        // Entrar en el borde apenas mueve; el tope solo al final.
        assertTrue(velocity(825f) in 1..3)
        assertEquals(20, velocity(900f))
        var current = 0f
        repeat(3) {
            current = DragSelectionLogic.rampVelocity(
                current, 20f, 16L)
        }
        assertTrue(current in 1f..12f)
        assertEquals(0f, DragSelectionLogic.rampVelocity(
            current, 0f, 16L))
        assertEquals(8, DragSelectionLogic.topPaddingPx(0, 8))
        assertEquals(308, DragSelectionLogic.topPaddingPx(300, 8))
    }

    @Test
    fun edgeZonesExtendToPhysicalScreenEdges() {
        // Viewport útil 100..900 con base 128: las zonas empiezan
        // en 228 (arriba) y 772 (abajo) y se extienden hasta el
        // borde físico útil superior (24, bajo status bar) y el
        // fondo físico (1080, sobre tabs/barra oculta).
        val geometry = DragSelectionLogic.edgeGeometry(
            viewportTopPx = 100f, viewportBottomPx = 900f,
            physicalTopPx = 24f, physicalBottomPx = 1080f,
            baseEdgePx = 128f)
        assertEquals(24f, geometry.zoneTopPx)
        assertEquals(1080f, geometry.zoneBottomPx)
        // Profundidad completa recalculada: 228-24 y 1080-772.
        assertEquals(204f, geometry.topEdgePx)
        assertEquals(308f, geometry.bottomEdgePx)
        fun zone(y: Float) =
            DragSelectionLogic.edgeZone(y, geometry)
        // Arriba: desde lo más alto hasta el inicio de siempre.
        assertEquals(DragSelectionLogic.EdgeZone.TOP, zone(24f))
        assertEquals(DragSelectionLogic.EdgeZone.TOP, zone(100f))
        assertEquals(DragSelectionLogic.EdgeZone.TOP, zone(227f))
        assertEquals(DragSelectionLogic.EdgeZone.NONE, zone(228f))
        assertEquals(DragSelectionLogic.EdgeZone.NONE, zone(500f))
        // Abajo: desde el inicio de siempre hasta el fondo,
        // incluido el área sobre tabs (900..1080).
        assertEquals(DragSelectionLogic.EdgeZone.NONE, zone(772f))
        assertEquals(DragSelectionLogic.EdgeZone.BOTTOM, zone(773f))
        assertEquals(DragSelectionLogic.EdgeZone.BOTTOM, zone(900f))
        assertEquals(DragSelectionLogic.EdgeZone.BOTTOM, zone(1000f))
        assertEquals(DragSelectionLogic.EdgeZone.BOTTOM, zone(1080f))
        // Más allá del extremo físico: sigue en zona, acotado.
        assertEquals(DragSelectionLogic.EdgeZone.TOP, zone(0f))
        assertEquals(DragSelectionLogic.EdgeZone.BOTTOM, zone(1200f))
        assertEquals(-1f, DragSelectionLogic.edgeFraction(
            24f, geometry))
        assertEquals(1f, DragSelectionLogic.edgeFraction(
            1080f, geometry))
        assertEquals(0f, DragSelectionLogic.edgeFraction(
            500f, geometry))
    }

    @Test
    fun accelerationRecalculatedOverExtendedZone() {
        val geometry = DragSelectionLogic.edgeGeometry(
            viewportTopPx = 100f, viewportBottomPx = 900f,
            physicalTopPx = 24f, physicalBottomPx = 1080f,
            baseEdgePx = 128f)
        fun velocity(y: Float) =
            DragSelectionLogic.autoScrollPxPerFrame(
                y, geometry, 16f)
        // Suave al entrar, más rápido sobre los tabs y máximo
        // solo en el fondo físico; simétrico arriba.
        assertTrue(velocity(800f) in 1..2)
        assertTrue(velocity(950f) > velocity(800f))
        assertTrue(velocity(1050f) > velocity(950f))
        assertEquals(16, velocity(1080f))
        assertEquals(16, velocity(1400f))
        assertTrue(velocity(200f) > velocity(100f))
        assertTrue(velocity(100f) > velocity(24f))
        assertEquals(-16, velocity(24f))
        assertEquals(-16, velocity(-100f))
        assertEquals(0, velocity(500f))
        // Sin extensión física la geometría no se encoge.
        val plain = DragSelectionLogic.edgeGeometry(
            100f, 900f, 100f, 900f, 128f)
        assertEquals(128f, plain.topEdgePx)
        assertEquals(128f, plain.bottomEdgePx)
    }

    @Test
    fun monthLabelLocalized() {
        val previous = es.redmidrive.app.i18n.I18n.current
        try {
            es.redmidrive.app.i18n.I18n.current = "en"
            assertEquals("December 2026",
                es.redmidrive.app.gallery.TimelineLogic
                    .monthLabel(2026, 11))
            es.redmidrive.app.i18n.I18n.current = "es"
            assertEquals("diciembre de 2026",
                es.redmidrive.app.gallery.TimelineLogic
                    .monthLabel(2026, 11))
        } finally {
            es.redmidrive.app.i18n.I18n.current = previous
        }
    }

    @Test
    fun nearestColumnCoversSpacingGaps() {
        val centers = listOf(50f, 150f, 250f)
        assertEquals(0, DragSelectionLogic.nearestColumn(99f, centers))
        assertEquals(1, DragSelectionLogic.nearestColumn(101f, centers))
        assertEquals(2, DragSelectionLogic.nearestColumn(999f, centers))
        assertEquals(-1, DragSelectionLogic.nearestColumn(0f, emptyList()))
    }

    @Test
    fun galleryWiresDragSelectWithoutBreakingGestureGuards() {
        fun source(path: String): String = listOf(
            File("app/$path"), File(path)
        ).first { it.isFile }.readText(Charsets.UTF_8)
        val gallery = source(
            "src/main/java/es/redmidrive/app/GalleryScreen.kt")
        // Entrada única: pulsación larga crea sesión con baseline.
        assertTrue(gallery.contains("DragSelectionLogic.start("))
        assertTrue(gallery.contains("baseline = selection.selectedIds"))
        // Recorrer actualiza por hit-test de filas compuestas.
        assertTrue(gallery.contains("updateDragSelectionAt("))
        assertTrue(gallery.contains("fileAtListPoint("))
        assertTrue(gallery.contains("RowType.FILE_CELLS"))
        assertTrue(gallery.contains("RowType.FILE_LIST"))
        // Auto-scroll de bordes y fin de sesión al soltar/pinza.
        assertTrue(gallery.contains("dragAutoScrollRunnable"))
        assertTrue(gallery.contains("scrollListBy(dy)"))
        assertTrue(gallery.contains("endDragSelection()"))
        // Sin doble toggle del primer elemento tras soltar.
        assertTrue(gallery.contains("suppressFileTapUntilMs"))
        // Chrome congelado y FAB fuera durante el arrastre.
        assertTrue(gallery.contains("dragSelection != null ||"))
        assertTrue(gallery.contains("gestureGuard.freezeChrome"))
        // Scroll normal en selección: toque nuevo reinicia guardas.
        assertTrue(gallery.contains("longPressActive = false"))
        assertTrue(gallery.contains("postOnAnimation"))
        assertTrue(gallery.contains("syncTopPadding = true"))
        // Zonas invisibles: sin overlays, textos ni vistas que
        // capturen toques; menú ☰ con Sync/Copias/Actualizar.
        assertFalse(gallery.contains("buildDragEdgeZone"))
        assertFalse(gallery.contains("dragEdgeTopZone"))
        assertFalse(gallery.contains("dragEdgeBottomZone"))
        assertFalse(gallery.contains("Mantén para seleccionar"))
        assertTrue(gallery.contains("DragSelectionLogic.EDGE_ZONE_DP"))
        // Zonas hasta extremos físicos: marco visible de ventana
        // y geometría extendida; barra solo al soltar.
        assertTrue(gallery.contains("dragEdgeGeometryPx()"))
        assertTrue(gallery.contains("getWindowVisibleDisplayFrame"))
        assertTrue(gallery.contains("getLocationOnScreen"))
        assertTrue(gallery.contains("extremeFileAtListPoint("))
        assertTrue(gallery.contains(
            "DragSelectionLogic.MAX_AUTO_SCROLL_DP_PER_FRAME"))
        assertTrue(gallery.contains(
            "DragSelectionLogic.selectionBarVisible("))
        assertTrue(gallery.contains("promptNestStoreMenu()"))
        assertTrue(gallery.contains("Menú de NestStore"))
        assertFalse(gallery.contains("nestAccessChip("))
        // Chrome tipo YouTube: sin settle/snap al parar el scroll.
        assertFalse(gallery.contains("settleChrome()"))
        assertTrue(gallery.contains("scrollDeltaDpExact("))
    }
}

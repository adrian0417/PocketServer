package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryChips
import es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Navegación scaffold de Galería (v1.28.0). */
class GalleryNavigationScaffoldTest {

    @Test
    fun `solo cuatro tabs principales y resto en explorar`() {
        assertEquals(
            listOf(
                GalleryView.HOME, GalleryView.TIMELINE,
                GalleryView.ALBUMS, GalleryView.FOLDERS),
            GalleryChips.order)
        assertEquals(
            listOf(
                GalleryView.RECENT, GalleryView.FAVORITES,
                GalleryView.SHARED, GalleryView.ACTIVITY,
                GalleryView.CLEANUP, GalleryView.TRASH,
                GalleryView.OFFLINE),
            GalleryNavigationScaffoldLogic.exploreViews)
        assertTrue(GalleryNavigationScaffoldLogic.primaryViews
            .intersect(GalleryNavigationScaffoldLogic.exploreViews)
            .isEmpty())
        assertEquals(
            GalleryView.entries.toSet(),
            (GalleryNavigationScaffoldLogic.primaryViews +
                GalleryNavigationScaffoldLogic.exploreViews).toSet())
    }

    @Test
    fun `scaffolds plegados por defecto y toggle persistente logico`() {
        assertFalse(GalleryNavigationScaffoldLogic.DEFAULT_EXPLORE_EXPANDED)
        assertFalse(GalleryNavigationScaffoldLogic.DEFAULT_TOOLS_EXPANDED)
        assertFalse(
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_STARRED_EXPANDED)
        assertFalse(
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_SHARED_EXPANDED)
        assertFalse(
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_ACTIVITY_EXPANDED)
        var expanded = GalleryNavigationScaffoldLogic
            .DEFAULT_EXPLORE_EXPANDED
        repeat(4) {
            expanded = GalleryNavigationScaffoldLogic.toggled(expanded)
        }
        assertFalse(expanded)
        assertEquals("⌄", GalleryNavigationScaffoldLogic.chevron(false))
        assertEquals("⌃", GalleryNavigationScaffoldLogic.chevron(true))
    }

    @Test
    fun `cabecera scaffold texto ancho no cero en tamanos reales`() {
        for (width in listOf(320, 360, 411, 600, 840)) {
            val textWidth = GalleryNavigationScaffoldLogic
                .headerTextWidthDp(width - 32, 12)
            assertTrue("$width dp sin texto", textWidth >= 180)
        }
        assertTrue(
            GalleryNavigationScaffoldLogic.HEADER_MIN_HEIGHT_DP >= 48)
        assertTrue(
            GalleryNavigationScaffoldLogic.HEADER_MAX_COLLAPSED_DP <= 72)
        assertEquals(32, GalleryNavigationScaffoldLogic.CHEVRON_WIDTH_DP)
        assertEquals(1, GalleryNavigationScaffoldLogic.SUMMARY_MAX_LINES)
    }

    @Test
    fun `resumenes explorar y herramientas`() {
        assertEquals(
            "Recientes, Destacados, Actividad…",
            GalleryNavigationScaffoldLogic.exploreSummary(
                GalleryView.HOME))
        assertEquals(
            "Actual: Limpieza",
            GalleryNavigationScaffoldLogic.exploreSummary(
                GalleryView.CLEANUP))
        assertEquals(
            "Cuadrícula mediana · Fecha ↓ · Sin filtros",
            GalleryNavigationScaffoldLogic.toolsSummary(
                GalleryLayout.GRID, FileSort.TAKEN_DESC,
                AdvancedSearch(), ""))
        assertEquals(
            "Lista · Nombre A–Z · 2 filtros",
            GalleryNavigationScaffoldLogic.toolsSummary(
                GalleryLayout.LIST, FileSort.NAME_ASC,
                AdvancedSearch(type = "image"), "playa"))
    }

    @Test
    fun `inicio recientes abierto y resto plegado`() {
        val rows = GalleryScrollLogic.homeRows(
            recentCount = 7, starredCount = 2, shareCount = 1,
            activityCount = 3, fileColumns = 3, cardColumns = 2)
        assertEquals(
            GalleryScrollLogic.RowType.HOME_HEADER, rows.first().type)
        assertTrue(rows.any { it.key == "recent" &&
            it.type == GalleryScrollLogic.RowType.FILE_CELLS })
        assertTrue(rows.any { it.key == "starred" &&
            it.type == GalleryScrollLogic.RowType.SECTION_HEADER })
        assertFalse(rows.any { it.key == "starred" &&
            it.type == GalleryScrollLogic.RowType.FILE_CELLS })
        assertFalse(rows.any {
            it.type == GalleryScrollLogic.RowType.SHARE_CARDS })
        assertFalse(rows.any {
            it.type == GalleryScrollLogic.RowType.ACTIVITY_ITEMS })
        assertFalse(rows.any { it.key == "albums" || it.key == "folders" })

        val expanded = GalleryScrollLogic.homeRows(
            recentCount = 7, starredCount = 2, shareCount = 1,
            activityCount = 3, fileColumns = 3, cardColumns = 2,
            starredExpanded = true, sharedExpanded = true,
            activityExpanded = true)
        assertTrue(expanded.any { it.key == "starred" &&
            it.type == GalleryScrollLogic.RowType.FILE_CELLS })
        assertTrue(expanded.any {
            it.type == GalleryScrollLogic.RowType.SHARE_CARDS })
        assertTrue(expanded.any {
            it.type == GalleryScrollLogic.RowType.ACTIVITY_ITEMS })
    }

    @Test
    fun `seleccion visible inicio respeta destacados plegados`() {
        fun file(id: String) = DriveFile(
            id = id, name = "$id.jpg", folder = "", folderId = null,
            mime = "image/jpeg", size = 1, sha256 = id, status = "stored",
            favorite = false, hasThumbnail = true, hasPreview = true,
            createdAtSec = 1, updatedAtSec = 1,
            backedUpAtSec = null, deletedAtSec = null)
        val recent = listOf(file("a"), file("b"))
        val starred = listOf(file("b"), file("c"))
        assertEquals(
            listOf("a", "b"),
            SelectionLogic.visibleSelectableIds(
                GalleryView.HOME, recent, emptyList(), emptyList()))
        assertEquals(
            listOf("a", "b", "c"),
            SelectionLogic.visibleSelectableIds(
                GalleryView.HOME, recent, starred, emptyList()))
    }
}

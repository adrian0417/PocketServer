package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryChromeLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionAction
import es.redmidrive.app.gallery.SelectionDownloadLogic
import es.redmidrive.app.gallery.SelectionLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.57.0: selección compacta, chrome oculto y descarga ZIP. */
class SelectionDownloadTest {

    @Test
    fun `principales en orden exacto y resto en mas opciones`() {
        assertEquals(
            listOf(
                SelectionAction.DOWNLOAD,
                SelectionAction.MOVE,
                SelectionAction.TRASH,
                SelectionAction.MORE
            ),
            SelectionLogic.primaryActions(GalleryView.TIMELINE, false)
        )
        assertEquals(
            listOf("Descargar", "Mover", "Borrar", "Más opciones"),
            SelectionLogic.BarLayout.primaryLabels(
                GalleryView.TIMELINE, false)
        )
        val more = SelectionLogic.moreActions(GalleryView.ALBUMS, true)
        assertTrue(SelectionAction.SELECT_VISIBLE in more)
        assertTrue(SelectionAction.FAVORITE in more)
        assertTrue(SelectionAction.UNFAVORITE in more)
        assertTrue(SelectionAction.ADD_TO_ALBUM in more)
        assertTrue(SelectionAction.REMOVE_FROM_ALBUM in more)
        assertTrue(SelectionAction.SHARE in more)
        assertTrue(SelectionAction.DETAILS in more)
        assertFalse(SelectionAction.DOWNLOAD in more)
        assertTrue(
            SelectionLogic.primaryActions(GalleryView.TRASH, false)
                .isEmpty()
        )
    }

    @Test
    fun `contador sin mezcla en english y espanol`() {
        assertEquals("1 selected", SelectionLogic.countText(1, "en"))
        assertEquals("3 selected", SelectionLogic.countText(3, "en"))
        assertEquals("No selection", SelectionLogic.countText(0, "en"))
        assertEquals("1 seleccionado", SelectionLogic.countText(1, "es"))
        assertEquals("3 seleccionados", SelectionLogic.countText(3, "es"))
    }

    @Test
    fun `nombres zip seguros y sin colision`() {
        val names = SelectionDownloadLogic.uniqueEntryNames(
            listOf(
                "foto.jpg" to "a",
                "FOTO.JPG" to "b",
                "foto.jpg" to "c",
                "../etc/passwd" to "d",
                "carpeta\\foto 1.png" to "e",
                "" to "f-1",
                ".oculto" to "g",
                "sin-extension" to "h",
                "sin-extension" to "i"
            )
        )
        assertEquals(
            listOf(
                "foto.jpg",
                "FOTO (2).JPG",
                "foto (3).jpg",
                "_etc_passwd",
                "carpeta_foto 1.png",
                "archivo-f-1",
                "oculto",
                "sin-extension",
                "sin-extension (2)"
            ),
            names
        )
        assertTrue(names.none { it.contains('/') || it.contains('\\') })
        assertEquals(
            names.size, names.map { it.lowercase() }.distinct().size)
        assertFalse(SelectionDownloadLogic.isZip(1))
        assertTrue(SelectionDownloadLogic.isZip(2))
        assertEquals(
            "neststore-seleccion-4-archivos.zip",
            SelectionDownloadLogic.zipFileName(4)
        )
    }

    @Test
    fun `chrome oculto en seleccion y restaurado al salir`() {
        val hidden = GalleryChromeLogic.selectionHidden(280f)
        assertEquals(GalleryChromeLogic.Phase.HIDDEN, hidden.phase)
        assertEquals(1f, hidden.hiddenFraction(280f), 0.001f)

        val previous = GalleryChromeLogic.State(
            GalleryChromeLogic.Phase.HIDING, 140f, true, 1)
        val restored = GalleryChromeLogic.restoredAfterSelection(
            previous, 280f, 560f)
        assertEquals(280f, restored.offsetDp, 0.001f)
        assertEquals(0.5f, restored.hiddenFraction(560f), 0.001f)

        val visible = GalleryChromeLogic.restoredAfterSelection(
            GalleryChromeLogic.State(), 280f, 280f)
        assertEquals(GalleryChromeLogic.Phase.VISIBLE, visible.phase)
        assertEquals(0f, visible.offsetDp, 0.001f)
    }

    @Test
    fun `galeria cablea chrome seleccion barra y zip`() {
        val gallery = listOf(
            java.io.File(
                "app/src/main/java/es/redmidrive/app/GalleryScreen.kt"),
            java.io.File(
                "src/main/java/es/redmidrive/app/GalleryScreen.kt")
        ).first { it.isFile }.readText()
        assertTrue(gallery.contains("syncSelectionChrome()"))
        assertTrue(gallery.contains("selectionHidden("))
        assertTrue(gallery.contains("restoredAfterSelection("))
        assertTrue(gallery.contains("primaryActions("))
        assertTrue(gallery.contains("promptMoreSelectionOptions()"))
        assertTrue(gallery.contains("ZipOutputStream"))
        assertTrue(gallery.contains("uniqueEntryNames("))
        assertTrue(gallery.contains("pendingSaveSelectionIds"))
        // La barra desciende hasta justo encima de los tabs.
        assertTrue(gallery.contains("uploadStripReservePx * (1f - fraction)"))
    }
}

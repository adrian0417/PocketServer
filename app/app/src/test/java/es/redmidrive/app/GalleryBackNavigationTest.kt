package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryBackNavigation
import es.redmidrive.app.gallery.GalleryView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GalleryBackNavigationTest {

    private fun state(
        view: GalleryView = GalleryView.HOME,
        detail: Boolean = false,
        selection: Boolean = false,
        album: Boolean = false,
        folder: GalleryBackNavigation.FolderLevel =
            GalleryBackNavigation.FolderLevel.ALL,
        path: String = "",
        search: Boolean = false,
        filters: Boolean = false
    ) = GalleryBackNavigation.State(
        view = view,
        detailOpen = detail,
        selectionActive = selection,
        albumOpen = album,
        folderLevel = folder,
        folderPath = path,
        searchActive = search,
        advancedFiltersActive = filters
    )

    @Test
    fun `detalle vuelve a la cuadricula antes que nada`() {
        assertEquals(
            GalleryBackNavigation.Action.CLOSE_DETAIL,
            GalleryBackNavigation.backAction(
                state(GalleryView.FOLDERS, detail = true,
                    folder = GalleryBackNavigation.FolderLevel.SPECIFIC,
                    path = "Pictures/Camera")
            )
        )
    }

    @Test
    fun `carpeta hace cd punto punto hasta todas y luego inicio`() {
        assertEquals(
            GalleryBackNavigation.Action.FOLDER_PARENT,
            GalleryBackNavigation.backAction(
                state(GalleryView.FOLDERS,
                    folder = GalleryBackNavigation.FolderLevel.SPECIFIC,
                    path = "Pictures/Camera")
            )
        )
        assertEquals(
            "Pictures",
            GalleryBackNavigation.parentFolderPath("Pictures/Camera")
        )
        assertNull(GalleryBackNavigation.parentFolderPath("Pictures"))
        assertEquals(
            GalleryBackNavigation.Action.FOLDER_ALL,
            GalleryBackNavigation.backAction(
                state(GalleryView.FOLDERS,
                    folder = GalleryBackNavigation.FolderLevel.ROOT)
            )
        )
        assertEquals(
            GalleryBackNavigation.Action.GO_HOME,
            GalleryBackNavigation.backAction(
                state(GalleryView.FOLDERS)
            )
        )
    }

    @Test
    fun `album cierra a lista y lista vuelve a inicio`() {
        assertEquals(
            GalleryBackNavigation.Action.CLOSE_ALBUM,
            GalleryBackNavigation.backAction(
                state(GalleryView.ALBUMS, album = true)
            )
        )
        assertEquals(
            GalleryBackNavigation.Action.GO_HOME,
            GalleryBackNavigation.backAction(
                state(GalleryView.ALBUMS)
            )
        )
    }

    @Test
    fun `seleccion busqueda y filtros se limpian por pasos`() {
        assertEquals(
            GalleryBackNavigation.Action.CLEAR_SELECTION,
            GalleryBackNavigation.backAction(
                state(GalleryView.TIMELINE, selection = true,
                    search = true, filters = true)
            )
        )
        assertEquals(
            GalleryBackNavigation.Action.CLEAR_SEARCH,
            GalleryBackNavigation.backAction(
                state(GalleryView.TIMELINE, search = true,
                    filters = true)
            )
        )
        assertEquals(
            GalleryBackNavigation.Action.CLEAR_ADVANCED_FILTERS,
            GalleryBackNavigation.backAction(
                state(GalleryView.TIMELINE, filters = true)
            )
        )
        assertEquals(
            GalleryBackNavigation.Action.GO_HOME,
            GalleryBackNavigation.backAction(
                state(GalleryView.TIMELINE)
            )
        )
    }

    @Test
    fun `en inicio no se sale de la app`() {
        assertEquals(
            GalleryBackNavigation.Action.AT_HOME,
            GalleryBackNavigation.backAction(state())
        )
    }
}

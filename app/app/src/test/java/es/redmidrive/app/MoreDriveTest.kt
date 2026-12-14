package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionLogic

/** Más Drive v1.19.0: búsqueda, orden, actividad, home y detalles. */
class MoreDriveTest {

    @Test
    fun `busqueda avanzada parametros y resumen`() {
        val filters = AdvancedSearch(
            type = "image",
            favorite = true,
            folderId = "f1",
            folderLabel = "Pictures/Camera",
            albumId = "a1",
            albumLabel = "Verano",
            takenFromSec = 100,
            uploadedToSec = 200,
            minSizeBytes = 10,
            maxSizeBytes = 20
        )
        val params = filters.queryParams(
            " playa ", FileSort.SIZE_DESC, cursor = "cur")
        assertEquals("playa", params["q"])
        assertEquals("size", params["sort"])
        assertEquals("desc", params["direction"])
        assertEquals("image", params["type"])
        assertEquals("true", params["favorite"])
        assertEquals("f1", params["folder_id"])
        assertEquals("a1", params["album_id"])
        assertEquals("100", params["taken_from"])
        assertEquals("200", params["uploaded_to"])
        assertEquals("10", params["min_size"])
        assertEquals("20", params["max_size"])
        assertEquals("cur", params["cursor"])
        assertTrue(filters.isActive)
        assertEquals(8, filters.activeCount)
        assertTrue(filters.summary().contains("Imágenes"))
        assertTrue(filters.summary().contains("Verano"))
        assertFalse(AdvancedSearch().isActive)
        assertEquals("", AdvancedSearch().summary())
    }

    @Test
    fun `orden y layout persistentes con defecto seguro`() {
        assertEquals(FileSort.NAME_ASC, FileSort.decode("name:asc"))
        assertEquals(FileSort.TAKEN_DESC, FileSort.decode("basura"))
        assertEquals(FileSort.TAKEN_DESC, FileSort.decode(null))
        assertEquals(GalleryLayout.LIST, GalleryLayout.decode("list"))
        assertEquals(GalleryLayout.GRID, GalleryLayout.decode(null))
        assertEquals(8, FileSort.entries.size)
    }

    @Test
    fun `actividad etiquetas y categorias`() {
        val item = ActivityItem(
            1, "upload", "file", "f1", "foto.jpg", null, 100)
        assertEquals("Subido: foto.jpg", item.label)
        val bulk = ActivityItem(
            2, "bulk_trash", "file", null, null, 12, 100)
        assertEquals("Todo a la papelera (12 archivos)", bulk.label)
        val page = ActivityPage.fromMap(
            mapOf(
                "activity" to listOf(
                    mapOf(
                        "id" to 3L, "event" to "share_create",
                        "target_type" to "album", "target_id" to "s1",
                        "target_name" to "Verano", "item_count" to null,
                        "created_at" to 200L
                    )
                ),
                "next_cursor" to "next"
            )
        )
        assertEquals(1, page.items.size)
        assertEquals("next", page.nextCursor)
        assertEquals(6, ActivityLogic.CATEGORIES.size)
    }

    @Test
    fun `home parsea secciones`() {
        val home = HomeData.fromMap(
            mapOf(
                "recent_files" to listOf(
                    mapOf(
                        "id" to "f1", "name" to "a.jpg",
                        "folder" to "", "mime" to "image/jpeg",
                        "size" to 10L, "sha256" to "x",
                        "created_at" to 100L
                    )
                ),
                "active_share_count" to 2L,
                "upload_status" to mapOf(
                    "active_uploads" to 1L,
                    "uploaded_bytes" to 5L,
                    "expected_bytes" to 10L,
                    "last_upload_at" to 90L
                ),
                "counts" to mapOf(
                    "live_files" to 7L,
                    "favorite_files" to 2L,
                    "trashed_files" to 1L
                )
            )
        )
        assertEquals(1, home.recentFiles.size)
        assertEquals(2L, home.activeShareCount)
        assertEquals(1L, home.activeUploads)
        assertEquals(7L, home.liveFiles)
    }

    @Test
    fun `detalles ricos formato honesto`() {
        assertEquals("1920 × 1080 px", DetailLogic.dimensions(1920, 1080))
        assertNull(DetailLogic.dimensions(null, 1080))
        assertEquals("1:05", DetailLogic.duration(65_000))
        assertEquals("1:01:01", DetailLogic.duration(3_661_000))
        assertNull(DetailLogic.duration(null))
        assertEquals(
            "01234567…89abcdef",
            DetailLogic.shortHash("0123456789abcdef0123456789abcdef")
        )
        assertEquals(
            "40.416800, -3.703800",
            DetailLogic.locationText(40.4168, -3.7038)
        )
    }

    @Test
    fun `filas inicio y lista virtualizadas`() {
        val rows = GalleryScrollLogic.homeRows(
            recentCount = 7, starredCount = 2, albumCount = 3,
            folderCount = 2, shareCount = 1,
            fileColumns = 3, cardColumns = 2
        )
        assertEquals(
            GalleryScrollLogic.RowType.HOME_HEADER, rows.first().type)
        assertTrue(rows.any { it.key == "recent" })
        assertTrue(rows.any { it.key == "starred" &&
            it.type == GalleryScrollLogic.RowType.SECTION_HEADER })
        assertFalse(rows.any {
            it.type == GalleryScrollLogic.RowType.SHARE_CARDS
        })
        val listRows = GalleryScrollLogic.rows(
            showFolderHeader = false, folderCount = 0, fileCount = 5,
            folderColumns = 2, fileColumns = 3, listLayout = true
        )
        assertEquals(5, listRows.size)
        assertTrue(listRows.all {
            it.type == GalleryScrollLogic.RowType.FILE_LIST
        })
        val activity = GalleryScrollLogic.simpleRows(
            GalleryScrollLogic.RowType.ACTIVITY_ITEMS, 0)
        assertEquals(
            GalleryScrollLogic.RowType.EMPTY_STATE, activity.last().type)
    }

    @Test
    fun `seleccion no entra en compartidos ni actividad`() {
        assertFalse(SelectionLogic.selectionAllowed(GalleryView.SHARED))
        assertFalse(SelectionLogic.selectionAllowed(GalleryView.ACTIVITY))
        assertTrue(SelectionLogic.selectionAllowed(GalleryView.HOME))
        assertTrue(SelectionLogic.selectionAllowed(GalleryView.RECENT))
    }
}

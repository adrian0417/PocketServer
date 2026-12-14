package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryModelsTest {

    @Test
    fun `parsea DTO de archivo con nulos y favorito`() {
        val file = DriveFile.fromMap(
            mapOf(
                "id" to "f1", "name" to "foto.jpg", "folder" to "Pictures/Camera",
                "folder_id" to "dir1", "mime" to "image/jpeg", "size" to 1234,
                "sha256" to "abc", "status" to "stored", "favorite" to true,
                "has_thumbnail" to true, "has_preview" to false,
                "created_at" to 100, "updated_at" to 200,
                "backed_up_at" to null, "deleted_at" to null
            )
        )
        assertEquals("foto.jpg", file.name)
        assertEquals("dir1", file.folderId)
        assertTrue(file.favorite)
        assertTrue(file.isImage)
        assertFalse(file.trashed)
        assertNull(file.backedUpAtSec)
    }

    @Test
    fun `parsea pagina con cursor y carpeta`() {
        val page = FilePage.fromMap(
            mapOf(
                "files" to listOf(mapOf("id" to "a", "name" to "a.jpg")),
                "next_cursor" to "cursor-2"
            )
        )
        assertEquals(1, page.files.size)
        assertEquals("cursor-2", page.nextCursor)
        val folder = DriveFolder.fromMap(
            mapOf(
                "id" to "d1", "parent_id" to null, "name" to "Camera",
                "path" to "Pictures/Camera", "file_count" to 7, "child_folder_count" to 1
            )
        )
        assertEquals("Pictures/Camera", folder.path)
        assertEquals(7L, folder.fileCount)
        assertNull(folder.parentId)
    }

    @Test
    fun `filtro traduce busqueda favoritos papelera carpeta y cursor`() {
        val folder = DriveFolder("d1", null, "Camera", "Pictures/Camera", 0, 0)
        val params = GalleryFilter(
            query = "  playa ", favoritesOnly = true, trashed = true,
            folder = FolderSelection.Specific(folder)
        ).queryParams(cursor = "c9", limit = 60)
        assertEquals("playa", params["q"])
        assertEquals("true", params["favorite"])
        assertEquals("true", params["trashed"])
        assertEquals("d1", params["folder_id"])
        assertEquals("c9", params["cursor"])
        assertEquals("60", params["limit"])

        val root = GalleryFilter(folder = FolderSelection.Root).queryParams()
        assertEquals("root", root["folder_id"])
        assertEquals("false", root["trashed"])
        assertFalse(root.containsKey("favorite"))

        val all = GalleryFilter().queryParams()
        assertFalse(all.containsKey("folder_id"))
        assertFalse(all.containsKey("cursor"))
    }

    @Test
    fun `safe area usa el maximo entre barras y camara`() {
        val padding = SafeAreaPadding.compute(
            systemLeft = 0, systemTop = 80, systemRight = 0, systemBottom = 60,
            cutoutLeft = 24, cutoutTop = 100, cutoutRight = 0, cutoutBottom = 0
        )
        assertEquals(SafeAreaPadding(24, 100, 0, 60), padding)
        assertEquals(
            SafeAreaPadding(0, 0, 0, 0),
            SafeAreaPadding.compute(-1, -2, 0, 0)
        )
    }

    @Test
    fun `clave de cache cambia con accion y version del archivo`() {
        val file = DriveFile.fromMap(
            mapOf("id" to "f1", "sha256" to "abc", "updated_at" to 10)
        )
        val thumb = ImageCacheKey.of(file, "thumbnail")
        val preview = ImageCacheKey.of(file, "preview")
        val newer = ImageCacheKey.of(file.copy(updatedAtSec = 11), "thumbnail")
        assertTrue(thumb != preview)
        assertTrue(thumb != newer)
        assertEquals(64, thumb.length)
    }
}

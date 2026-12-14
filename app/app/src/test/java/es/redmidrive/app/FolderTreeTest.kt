package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderTreeTest {

    private fun folder(
        id: String, parent: String?, name: String, path: String,
        recursive: Long, trashed: Long = 0, latest: Long? = null,
        cover: String? = null, nonemptyChildren: Long = 0
    ) = DriveFolder(
        id = id, parentId = parent, name = name, path = path,
        fileCount = 0, childFolderCount = 0,
        recursiveFileCount = recursive, recursiveSize = recursive * 100,
        recursiveTrashedCount = trashed,
        nonemptyChildFolderCount = nonemptyChildren,
        latestFileAtSec = latest, coverFileId = cover
    )

    private val tree = listOf(
        folder("p", null, "Pictures", "Pictures", 5, latest = 100,
            cover = "f1", nonemptyChildren = 1),
        folder("c", "p", "Camera", "Pictures/Camera", 5, latest = 100),
        folder("e", null, "Vacia", "Vacia", 0),
        folder("es", "e", "Sub", "Vacia/Sub", 0),
        folder("t", null, "SoloPapelera", "SoloPapelera", 0, trashed = 3),
        folder("d", null, "Docs", "Docs", 2, latest = 200)
    )

    @Test
    fun emptyAndTrashOnlyHiddenByDefault() {
        val root = FolderTree.visibleChildren(tree, null, showEmpty = false)
        assertEquals(listOf("Docs", "Pictures"), root.map { it.name })
        assertEquals(2, FolderTree.hiddenEmptyCount(tree, null))
        assertTrue(FolderTree.isTrashOnly(tree.first { it.id == "t" }))
    }

    @Test
    fun showEmptyRevealsForManagement() {
        val root = FolderTree.visibleChildren(tree, null, showEmpty = true)
        assertEquals(
            setOf("Pictures", "Vacia", "SoloPapelera", "Docs"),
            root.map { it.name }.toSet()
        )
        val sub = FolderTree.visibleChildren(tree, "e", showEmpty = true)
        assertEquals(listOf("Sub"), sub.map { it.name })
        assertTrue(FolderTree.visibleChildren(tree, "e", false).isEmpty())
    }

    @Test
    fun parentWithoutDirectFilesButChildWithContentIsVisible() {
        // Pictures: 0 directos, 5 recursivos vía Camera.
        val pictures = tree.first { it.id == "p" }
        assertEquals(0, pictures.fileCount)
        assertFalse(FolderTree.isEmpty(pictures))
        assertEquals(
            listOf("Camera"),
            FolderTree.visibleChildren(tree, "p", false).map { it.name }
        )
        assertTrue(
            FolderTree.statsParts(pictures)
                .any { it.contains("subcarpeta con contenido") }
        )
    }

    @Test
    fun missingCoverIsFineAndUnknownCountNeverHides() {
        assertNull(tree.first { it.id == "d" }.coverFileId)
        val unknown = folder("u", null, "Vieja", "Vieja", -1)
        assertFalse(FolderTree.isEmpty(unknown))
        assertEquals(
            listOf("Vieja"),
            FolderTree.visibleChildren(listOf(unknown), null, false)
                .map { it.name }
        )
    }

    @Test
    fun breadcrumbAndDestinations() {
        assertEquals(
            listOf("Pictures", "Camera"),
            FolderTree.breadcrumbSegments("Pictures/Camera")
        )
        assertEquals(
            "Pictures",
            FolderTree.ancestorByPath(tree, "Pictures")?.name
        )
        val destinations = FolderTree.destinationFolders(tree)
        assertEquals(tree.size, destinations.size) // vacías = destino válido
        assertTrue(
            FolderTree.destinationLabel(tree.first { it.id == "e" })
                .endsWith("· vacía")
        )
        assertTrue(
            FolderTree.destinationLabel(tree.first { it.id == "t" })
                .endsWith("· solo papelera")
        )
    }

    @Test
    fun responsiveCardColumns() {
        assertEquals(2, FolderTree.cardColumns(320, 1f))
        assertEquals(2, FolderTree.cardColumns(411, 1f))
        assertEquals(3, FolderTree.cardColumns(600, 1f))
        assertEquals(4, FolderTree.cardColumns(840, 1f))
        // Fuente grande reduce columnas efectivas.
        assertEquals(2, FolderTree.cardColumns(600, 1.5f))
    }

    @Test
    fun modelParsesRecursiveAggregatesAndOldServerFallback() {
        val parsed = DriveFolder.fromMap(
            mapOf(
                "id" to "x", "name" to "Camera", "path" to "Pictures/Camera",
                "file_count" to 0, "child_folder_count" to 1,
                "recursive_file_count" to 7, "recursive_size" to 1234,
                "recursive_trashed_count" to 1,
                "nonempty_child_folder_count" to 1,
                "latest_file_at" to 999, "cover_file_id" to "f9"
            )
        )
        assertEquals(7, parsed.recursiveFileCount)
        assertEquals("f9", parsed.coverFileId)
        val oldServer = DriveFolder.fromMap(
            mapOf(
                "id" to "y", "name" to "Pictures", "path" to "Pictures",
                "file_count" to 0, "child_folder_count" to 2
            )
        )
        assertEquals(-1, oldServer.recursiveFileCount)
        assertFalse(FolderTree.isEmpty(oldServer))
    }
}

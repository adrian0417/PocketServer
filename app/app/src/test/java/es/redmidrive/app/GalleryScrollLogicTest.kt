package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.gallery.GalleryScrollLogic

class GalleryScrollLogicTest {

    @Test
    fun manyFoldersThenFilesAllReachableInOneList() {
        // Compacto (320 dp): 2 columnas de carpetas, 2 de archivos.
        val rows = GalleryScrollLogic.rows(
            showFolderHeader = true,
            folderCount = 37,
            fileCount = 257,
            folderColumns = 2,
            fileColumns = 2
        )
        assertEquals(
            GalleryScrollLogic.RowType.FOLDER_HEADER, rows.first().type
        )
        val folderRows = rows.filter {
            it.type == GalleryScrollLogic.RowType.FOLDER_CARDS
        }
        val fileRows = rows.filter {
            it.type == GalleryScrollLogic.RowType.FILE_CELLS
        }
        assertEquals(19, folderRows.size)
        assertEquals(37, folderRows.sumOf { it.count })
        assertEquals(36, folderRows.last().start)
        assertEquals(129, fileRows.size)
        assertEquals(257, fileRows.sumOf { it.count })
        assertEquals(256, fileRows.last().start)
        // Orden: cabecera, todas las carpetas, todos los archivos.
        assertEquals(
            GalleryScrollLogic.RowType.FILE_CELLS, rows.last().type
        )
        assertTrue(
            rows.indexOf(folderRows.last()) < rows.indexOf(fileRows.first())
        )
        assertEquals(rows.lastIndex, GalleryScrollLogic.lastRowIndex(rows))
    }

    @Test
    fun noFolderSectionMeansOnlyFileRows() {
        val rows = GalleryScrollLogic.rows(
            showFolderHeader = false,
            folderCount = 0,
            fileCount = 7,
            folderColumns = 2,
            fileColumns = 3
        )
        assertEquals(3, rows.size)
        assertTrue(rows.all {
            it.type == GalleryScrollLogic.RowType.FILE_CELLS
        })
    }

    @Test
    fun emptyFoldersStillShowHeaderAndFiles() {
        val rows = GalleryScrollLogic.rows(
            showFolderHeader = true,
            folderCount = 0,
            fileCount = 4,
            folderColumns = 4,
            fileColumns = 6
        )
        assertEquals(2, rows.size)
        assertEquals(
            GalleryScrollLogic.RowType.FOLDER_HEADER, rows[0].type
        )
        assertEquals(4, rows[1].count)
    }

    @Test
    fun responsiveWidthsAndLargeFontKeepEveryFolder() {
        for ((width, font) in listOf(
            320 to 1f, 360 to 1f, 411 to 1.3f, 600 to 1f,
            600 to 1.5f, 840 to 1f, 840 to 1.5f
        )) {
            val window = Responsive.Window(width, 640, font)
            val rows = GalleryScrollLogic.rows(
                showFolderHeader = true,
                folderCount = 41,
                fileCount = 90,
                folderColumns = FolderTree.cardColumns(width, font),
                fileColumns = Responsive.galleryColumns(window)
            )
            assertEquals(
                "ancho $width fuente $font", 41,
                rows.filter {
                    it.type == GalleryScrollLogic.RowType.FOLDER_CARDS
                }.sumOf { it.count }
            )
            assertEquals(
                "ancho $width fuente $font", 90,
                rows.filter {
                    it.type == GalleryScrollLogic.RowType.FILE_CELLS
                }.sumOf { it.count }
            )
        }
    }
}

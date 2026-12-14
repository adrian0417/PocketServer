package es.redmidrive.app

import es.redmidrive.app.albums.AlbumUploadLogic
import es.redmidrive.app.experience.MemoryGridLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.47 (lote Adrian): selector custom de destino de subida
 * (regresión setMessage+setItems que ocultaba las opciones),
 * flujo crear álbum -> subir -> ver la foto en el álbum,
 * cuadrícula de recuerdos sin nombres y resumen Storage.
 */
class UploadDestinationMemoriesTest {

    private fun folder(
        id: String, parentId: String?, path: String,
        recursive: Long = 3
    ) = DriveFolder(
        id = id, parentId = parentId,
        name = path.substringAfterLast('/'), path = path,
        fileCount = 1, childFolderCount = 0,
        recursiveFileCount = recursive
    )

    private fun file(
        id: String = "f1", name: String = "IMG_1.jpg"
    ) = DriveFile(
        id = id, name = name, folder = "Pictures/Camera",
        folderId = "cam", mime = "image/jpeg", size = 2048,
        sha256 = "a".repeat(64), status = "stored",
        favorite = true, hasThumbnail = true, hasPreview = true,
        createdAtSec = 1_700_000_000, updatedAtSec = 1_700_000_000,
        backedUpAtSec = null, deletedAtSec = null,
        takenAtSec = 1_600_000_000, timelineAtSec = 1_600_000_000,
        takenSource = "exif", width = 4000, height = 3000
    )

    @Test
    fun `carpeta destino raiz todas y subcarpetas indentadas`() {
        val options = UploadDestinationLogic.folderOptions(
            listOf(
                folder("cam", "pic", "Pictures/Camera"),
                folder("pic", null, "Pictures"),
                folder("vac", null, "Vacía", recursive = 0),
                folder("deep", "cam", "Pictures/Camera/2026")
            )
        )
        // Raíz/Todas siempre primera y seleccionable (id null).
        assertNull(options.first().id)
        assertTrue(options.first().label.contains("Todas"))
        assertTrue(options.first().label.contains("raíz"))
        assertEquals(0, options.first().depth)
        // Orden por ruta: padre antes que hijas, profundidad real.
        assertEquals(
            listOf("pic", "cam", "deep", "vac"),
            options.drop(1).map { it.id })
        assertEquals(listOf(1, 2, 3, 1),
            options.drop(1).map { it.depth })
        assertEquals("Camera", options[2].label)
        assertEquals("Pictures/Camera", options[2].path)
        assertTrue(options.last().label.contains("vacía"))
    }

    @Test
    fun `sin carpetas cargadas la raiz sigue disponible`() {
        // Error de carga: el diálogo no bloquea subir a la raíz.
        val options = UploadDestinationLogic.folderOptions(emptyList())
        assertEquals(1, options.size)
        assertNull(options.single().id)
    }

    @Test
    fun `album abierto preseleccionado y sin duplicar`() {
        val abierto = Album(id = "a1", name = "Viaje", fileCount = 0)
        val options = UploadDestinationLogic.albumOptions(
            listOf(
                abierto,
                Album(id = "a2", name = "Familia", fileCount = 5)
            ),
            preselected = abierto
        )
        assertEquals(listOf("a1", null, "a2"),
            options.map { it.id })
        assertTrue(options.first().label.contains("este álbum"))
        assertEquals("Sin álbum", options[1].label)
        assertEquals(
            "a1", UploadDestinationLogic.defaultAlbumId(abierto))
        // Genérico: por defecto sin álbum.
        assertNull(UploadDestinationLogic.defaultAlbumId(null))
        assertEquals(
            listOf(null, "a2"),
            UploadDestinationLogic.albumOptions(
                listOf(Album(id = "a2", name = "Familia")), null
            ).map { it.id })
    }

    @Test
    fun `album recien creado sobrevive a fallo de carga`() {
        // Crear álbum -> se abre -> subir: aunque albums() falle
        // (lista vacía), el álbum abierto sigue preseleccionado.
        val creado = Album(id = "nuevo", name = "Viaje", fileCount = 0)
        val options = UploadDestinationLogic.albumOptions(
            emptyList(), preselected = creado)
        assertEquals(listOf("nuevo", null), options.map { it.id })
        assertEquals(
            "nuevo", UploadDestinationLogic.defaultAlbumId(creado))
    }

    @Test
    fun `crear carpeta valida nombre y padre`() {
        val folders = listOf(
            folder("pic", null, "Pictures"),
            folder("cam", "pic", "Pictures/Camera")
        )
        assertNull(UploadDestinationLogic.newFolderError(
            "Viaje 2026", folders, parentId = null))
        assertNull(UploadDestinationLogic.newFolderError(
            "Camera", folders, parentId = null))
        assertTrue(UploadDestinationLogic.newFolderError(
            "  ", folders, null) != null)
        assertTrue(UploadDestinationLogic.newFolderError(
            "a/b", folders, null) != null)
        assertTrue(UploadDestinationLogic.newFolderError(
            "..", folders, null) != null)
        // Duplicada entre hermanas, sin distinguir mayúsculas.
        assertTrue(UploadDestinationLogic.newFolderError(
            "camera", folders, parentId = "pic") != null)
        assertTrue(UploadDestinationLogic.newFolderError(
            "PICTURES", folders, parentId = null) != null)
    }

    @Test
    fun `flujo crear album subir y ver foto end to end logico`() {
        // 1) Álbum recién creado y abierto: destino preseleccionado.
        val creado = Album(id = "alb1", name = "Viaje", fileCount = 0)
        val albumId = UploadDestinationLogic.defaultAlbumId(creado)
        // 2) Carpeta destino elegida en el selector (o raíz).
        val carpeta = UploadDestinationLogic.folderOptions(
            listOf(folder("pic", null, "Pictures"))
        )[1]
        // 3) La cola guarda carpeta + álbum: identidad distinta de
        //    subir el mismo URI sin álbum o a otra carpeta.
        val identidad = AlbumUploadLogic.manualIdentity(
            "content://foto/1", carpeta.id, albumId, null)
        assertFalse(identidad == AlbumUploadLogic.manualIdentity(
            "content://foto/1", carpeta.id, null, null))
        assertFalse(identidad == AlbumUploadLogic.manualIdentity(
            "content://foto/1", null, albumId, null))
        assertEquals(
            "Pictures · álbum «Viaje»",
            AlbumUploadLogic.destinationLabel(carpeta.path, "Viaje"))
        // 4) Tras subir, se añade al álbum antes de DONE: la foto
        //    se ve dentro del álbum; sin fileId se reintenta.
        assertEquals(
            AlbumUploadLogic.AddOutcome.ADD_THEN_DONE,
            AlbumUploadLogic.outcomeBeforeDone(albumId, "file9"))
        assertEquals(
            AlbumUploadLogic.AddOutcome.RETRY_NO_FILE_ID,
            AlbumUploadLogic.outcomeBeforeDone(albumId, null))
        assertEquals(
            AlbumUploadLogic.AddOutcome.NO_ALBUM,
            AlbumUploadLogic.outcomeBeforeDone(null, "file9"))
    }

    @Test
    fun `resumen storage menciona fiabilidad integridad y copia`() {
        for (offline in listOf(true, false)) {
            val summary =
                UploadDestinationLogic.storageSummary(offline)
            assertTrue(summary.contains("Fiabilidad"))
            assertTrue(summary.contains("integridad"))
            assertTrue(summary.contains("copia externa"))
        }
        assertTrue(UploadDestinationLogic.storageSummary(true)
            .contains("activada"))
        assertTrue(UploadDestinationLogic.storageSummary(false)
            .contains("pausada"))
    }

    @Test
    fun `recuerdos estados carga vacio error y contenido`() {
        assertEquals(
            MemoryGridLogic.GridState.LOADING,
            MemoryGridLogic.state(true, null, 0))
        assertEquals(
            MemoryGridLogic.GridState.ERROR,
            MemoryGridLogic.state(false, "sin red", 0))
        assertEquals(
            MemoryGridLogic.GridState.EMPTY,
            MemoryGridLogic.state(false, null, 0))
        assertEquals(
            MemoryGridLogic.GridState.CONTENT,
            MemoryGridLogic.state(false, null, 7))
        // Error manda sobre contenido viejo: se ofrece reintento.
        assertEquals(
            MemoryGridLogic.GridState.ERROR,
            MemoryGridLogic.state(false, "sin red", 7))
    }

    @Test
    fun `cuadricula recuerdos responsive columnas y filas`() {
        assertEquals(3, MemoryGridLogic.columns(360, 1f))
        assertEquals(3, MemoryGridLogic.columns(411, 1f))
        assertEquals(2, MemoryGridLogic.columns(320, 1.3f))
        assertEquals(5, MemoryGridLogic.columns(600, 1f))
        assertEquals(6, MemoryGridLogic.columns(1280, 1f))
        assertEquals(2, MemoryGridLogic.columns(200, 1f))
        // La celda cabe en el ancho útil y nunca es minúscula.
        for (width in listOf(320, 360, 411, 600, 840)) {
            val columns = MemoryGridLogic.columns(width, 1f)
            val cell = MemoryGridLogic.cellDp(width, columns)
            assertTrue(cell >= 72)
            assertTrue(cell * columns <= width)
        }
        val files = (1..7).map { file(id = "f$it") }
        val rows = MemoryGridLogic.rows(files, 3)
        assertEquals(listOf(3, 3, 1), rows.map { it.size })
        assertEquals(files, rows.flatten())
        assertTrue(MemoryGridLogic.rows(emptyList<DriveFile>(), 3)
            .isEmpty())
    }

    @Test
    fun `detalle recuerdo metadatos completos`() {
        val lines = MemoryGridLogic.metadataLines(
            file(), { "fecha:$it" }, { "bytes:$it" })
        val map = lines.toMap()
        assertEquals("fecha:1600000000", map["Fecha de captura"])
        assertEquals("bytes:2048", map["Tamaño"])
        assertEquals("Pictures/Camera", map["Carpeta"])
        assertEquals("4000 × 3000", map["Dimensiones"])
        assertEquals("Sí", map["Favorito"])
        assertTrue(map.containsKey("Tipo"))
        // Sin fecha de captura se etiqueta como subida y raíz.
        val subida = file().copy(
            folder = "", takenAtSec = null,
            timelineAtSec = 0, takenSource = "upload",
            width = null, height = null, favorite = false)
        val map2 = MemoryGridLogic.metadataLines(
            subida, { "fecha:$it" }, { "bytes:$it" }).toMap()
        assertEquals("fecha:1700000000", map2["Fecha de subida"])
        assertEquals("Raíz", map2["Carpeta"])
        assertFalse(map2.containsKey("Dimensiones"))
    }
}

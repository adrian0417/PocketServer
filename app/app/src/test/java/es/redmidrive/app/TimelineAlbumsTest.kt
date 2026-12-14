package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone
import es.redmidrive.app.gallery.GalleryChips
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionAction
import es.redmidrive.app.gallery.SelectionLogic
import es.redmidrive.app.gallery.SelectionState
import es.redmidrive.app.gallery.TakenAtLogic
import es.redmidrive.app.gallery.TimelineLogic

/**
 * v1.13.0: agrupación timeline mes/año, parseo álbumes/bulk, estado de
 * selección múltiple, elección taken_at y chips responsive.
 */
class TimelineAlbumsTest {

    private fun file(
        id: String,
        timelineAt: Long,
        takenAt: Long? = null,
        createdAt: Long = timelineAt
    ) = DriveFile(
        id = id, name = "$id.jpg", folder = "", folderId = null,
        mime = "image/jpeg", size = 100, sha256 = "", status = "stored",
        favorite = false, hasThumbnail = true, hasPreview = false,
        createdAtSec = createdAt, updatedAtSec = createdAt,
        backedUpAtSec = null, deletedAtSec = null,
        takenAtSec = takenAt, timelineAtSec = timelineAt,
        takenSource = if (takenAt != null) "capture" else "upload"
    )

    // 2026-12-11, 2026-12-01, 2026-11-30, 2025-12-25 (UTC)
    private val dec11 = 1_796_947_200L
    private val dec01 = 1_796_083_200L
    private val nov30 = 1_795_996_800L
    private val dec2025 = 1_766_620_800L

    @Test
    fun `timeline agrupa por mes y ano en espanol conservando orden`() {
        val files = listOf(
            file("a", dec11), file("b", dec01),
            file("c", nov30), file("d", dec2025)
        )
        val sections = TimelineLogic.sections(
            files, TimeZone.getTimeZone("UTC")
        )
        assertEquals(3, sections.size)
        assertEquals("diciembre de 2026", sections[0].label)
        assertEquals("2026-12", sections[0].key)
        assertEquals(listOf("a", "b"), sections[0].files.map { it.id })
        assertEquals(0, sections[0].startIndex)
        assertEquals("noviembre de 2026", sections[1].label)
        assertEquals(2, sections[1].startIndex)
        // Mismo mes, otro año: sección distinta.
        assertEquals("diciembre de 2025", sections[2].label)
        assertEquals(3, sections[2].startIndex)
        assertEquals(
            files.map { it.id },
            sections.flatMap { it.files }.map { it.id }
        )
    }

    @Test
    fun `timeline vacia y filas de la lista unica`() {
        assertTrue(TimelineLogic.sections(emptyList()).isEmpty())
        val files = (1..7).map { file("f$it", dec11 - it) } +
            listOf(file("old", nov30))
        val sections = TimelineLogic.sections(
            files, TimeZone.getTimeZone("UTC")
        )
        val rows = GalleryScrollLogic.timelineRows(sections, fileColumns = 3)
        // Cabecera dic + 3 filas (3+3+1) + cabecera nov + 1 fila.
        assertEquals(6, rows.size)
        assertEquals(
            GalleryScrollLogic.RowType.SECTION_HEADER, rows[0].type
        )
        assertEquals("diciembre de 2026", rows[0].label)
        val cells = rows.filter {
            it.type == GalleryScrollLogic.RowType.FILE_CELLS
        }
        assertEquals(8, cells.sumOf { it.count })
        assertEquals(7, cells.last().start)
        // Con cabecera de álbum delante, sin scroll anidado.
        val albumRows = GalleryScrollLogic.timelineRows(
            sections, fileColumns = 2, showAlbumHeader = true
        )
        assertEquals(
            GalleryScrollLogic.RowType.ALBUM_HEADER, albumRows[0].type
        )
        assertEquals(8, albumRows.filter {
            it.type == GalleryScrollLogic.RowType.FILE_CELLS
        }.sumOf { it.count })
    }

    @Test
    fun `filas de albumes y estado vacio`() {
        val empty = GalleryScrollLogic.albumRows(0, albumColumns = 2)
        assertEquals(2, empty.size)
        assertEquals(
            GalleryScrollLogic.RowType.EMPTY_STATE, empty[1].type
        )
        val rows = GalleryScrollLogic.albumRows(5, albumColumns = 2)
        assertEquals(4, rows.size) // cabecera + 2+2+1
        assertEquals(5, rows.drop(1).sumOf { it.count })
    }

    @Test
    fun `parseo de archivo con taken_at y albumes del detalle`() {
        val parsed = DriveFile.fromMap(
            mapOf(
                "id" to "f1", "name" to "foto.jpg", "folder" to "DCIM",
                "mime" to "image/jpeg", "size" to 1234L,
                "created_at" to 1_800_000_000L,
                "taken_at" to dec11,
                "timeline_at" to dec11,
                "taken_source" to "capture",
                "albums" to listOf(
                    mapOf("id" to "a1", "name" to "Viajes"),
                    mapOf("id" to "a2", "name" to "Familia")
                )
            )
        )
        assertEquals(dec11, parsed.takenAtSec)
        assertEquals(dec11, parsed.timelineAt)
        assertTrue(parsed.hasCaptureDate)
        assertEquals(listOf("Viajes", "Familia"), parsed.albums.map { it.name })
        assertEquals("Fecha de captura", TimelineLogic.detailDateLabel(parsed))
        assertEquals(dec11, TimelineLogic.detailDateSec(parsed))

        // Sin captura: timeline cae a subida y se etiqueta como subida.
        val uploaded = DriveFile.fromMap(
            mapOf(
                "id" to "f2", "name" to "doc.pdf",
                "created_at" to 1_800_000_000L,
                "taken_at" to null,
                "timeline_at" to 1_800_000_000L,
                "taken_source" to "upload"
            )
        )
        assertNull(uploaded.takenAtSec)
        assertFalse(uploaded.hasCaptureDate)
        assertEquals(1_800_000_000L, uploaded.timelineAt)
        assertEquals("Fecha de subida", TimelineLogic.detailDateLabel(uploaded))
        assertTrue(uploaded.albums.isEmpty())

        // Servidor viejo sin campos nuevos.
        val legacy = DriveFile.fromMap(
            mapOf("id" to "f3", "created_at" to 42L)
        )
        assertEquals(42L, legacy.timelineAt)
        assertEquals("upload", legacy.takenSource)
    }

    @Test
    fun `parseo de albumes y pagina de album`() {
        val albums = Album.listFromMap(
            mapOf(
                "albums" to listOf(
                    mapOf(
                        "id" to "a1", "name" to "Viajes",
                        "created_at" to 10L, "updated_at" to 20L,
                        "file_count" to 12L, "total_size" to 999L,
                        "cover_file_id" to "f9", "latest_at" to dec11
                    ),
                    mapOf(
                        "id" to "a2", "name" to "Vacío",
                        "file_count" to 0L, "total_size" to 0L,
                        "cover_file_id" to null, "latest_at" to null
                    )
                )
            )
        )
        assertEquals(2, albums.size)
        assertEquals(12L, albums[0].fileCount)
        assertEquals("f9", albums[0].coverFileId)
        assertEquals(dec11, albums[0].latestAtSec)
        assertNull(albums[1].coverFileId)
        assertNull(albums[1].latestAtSec)

        val created = Album.fromEnvelopeMap(
            mapOf("album" to mapOf("id" to "a3", "name" to "Nuevo"))
        )
        assertEquals("a3", created.id)
        assertEquals(0L, created.fileCount)

        val page = FilePage.fromMap(
            mapOf(
                "files" to listOf(mapOf("id" to "f1")),
                "next_cursor" to "cur",
                "album" to mapOf("id" to "a1", "name" to "Viajes")
            )
        )
        assertEquals("cur", page.nextCursor)
        assertEquals("Viajes", page.album?.name)
    }

    @Test
    fun `parseo bulk-actions y membresia de album`() {
        val bulk = BulkFilesResult.fromMap(
            mapOf(
                "action" to "trash", "affected" to 3L,
                "skipped" to 1L, "total" to 4L
            )
        )
        assertEquals(BulkFileAction.TRASH, bulk.action)
        assertEquals(3L, bulk.affected)
        assertEquals(1L, bulk.skipped)

        val added = AlbumMembershipResult.fromMap(
            mapOf(
                "added" to 2L, "already_present" to 1L,
                "skipped" to 0L, "total" to 3L
            )
        )
        assertEquals(2L, added.changed)
        assertEquals(1L, added.unchanged)

        val removed = AlbumMembershipResult.fromMap(
            mapOf("removed" to 5L, "not_present" to 1L, "total" to 6L)
        )
        assertEquals(5L, removed.changed)
        assertEquals(1L, removed.unchanged)
    }

    @Test
    fun `payloads bulk y query timeline`() {
        val trash = AlbumPayloads.bulkAction(
            BulkFileAction.TRASH, listOf("a", "b", "a"), confirm = true
        )
        assertEquals("trash", trash["action"])
        assertEquals(listOf("a", "b"), trash["file_ids"])
        assertEquals(true, trash["confirm"])

        // Mover a raíz: folder_id presente y nulo.
        val moveRoot = AlbumPayloads.bulkAction(
            BulkFileAction.MOVE, listOf("a"), folderId = null
        )
        assertTrue(moveRoot.containsKey("folder_id"))
        assertNull(moveRoot["folder_id"])

        val add = AlbumPayloads.bulkAction(
            BulkFileAction.ADD_TO_ALBUM, listOf("a"), albumId = "alb1"
        )
        assertEquals("alb1", add["album_id"])
        assertFalse(add.containsKey("confirm"))

        val params = TimelineQuery(
            query = " playa ", favoritesOnly = true, type = "image"
        ).queryParams(cursor = "c1", limit = 60)
        assertEquals("playa", params["q"])
        assertEquals("true", params["favorite"])
        assertEquals("image", params["type"])
        assertEquals("c1", params["cursor"])
        // Tipo desconocido no viaja.
        assertNull(
            TimelineQuery(type = "raro").queryParams()["type"]
        )
    }

    @Test
    fun `seleccion multiple estado y acciones por vista`() {
        val selection = SelectionState()
        assertFalse(selection.active)
        selection.startWith("a")
        assertTrue(selection.active)
        assertEquals(1, selection.count)
        assertTrue(selection.toggle("b"))
        assertEquals(listOf("a", "b"), selection.selectedIds)
        // Seleccionar visibles no pierde lo ya elegido ni duplica.
        selection.selectVisible(listOf("b", "c", "d"))
        assertEquals(4, selection.count)
        assertTrue(selection.toggle("a"))
        assertEquals(listOf("b", "c", "d"), selection.selectedIds)
        selection.retainOnly(listOf("c", "d", "x"))
        assertEquals(listOf("c", "d"), selection.selectedIds)
        selection.toggle("c")
        assertFalse(selection.toggle("d")) // a cero sale del modo
        assertFalse(selection.active)
        assertEquals("1 seleccionado", SelectionLogic.countText(1))
        assertEquals("3 seleccionados", SelectionLogic.countText(3))

        // Acciones: álbum añade quitar; papelera no selecciona.
        assertTrue(
            SelectionAction.REMOVE_FROM_ALBUM in
                SelectionLogic.availableActions(GalleryView.ALBUMS, true)
        )
        assertFalse(
            SelectionAction.REMOVE_FROM_ALBUM in
                SelectionLogic.availableActions(GalleryView.TIMELINE, false)
        )
        assertTrue(
            SelectionLogic.availableActions(GalleryView.TRASH, false)
                .isEmpty()
        )
        assertFalse(SelectionLogic.selectionAllowed(GalleryView.TRASH))
        for (view in listOf(
            GalleryView.TIMELINE, GalleryView.ALBUMS,
            GalleryView.FOLDERS, GalleryView.FAVORITES
        )) {
            assertTrue(SelectionLogic.selectionAllowed(view))
            assertTrue(
                SelectionAction.TRASH in
                    SelectionLogic.availableActions(view, false)
            )
        }
        // Éxito sale de selección; error la conserva.
        assertFalse(SelectionLogic.keepSelectionAfter(success = true))
        assertTrue(SelectionLogic.keepSelectionAfter(success = false))
    }

    @Test
    fun `eleccion taken_at mediastore y saf`() {
        val now = 1_800_000_000L
        // DATE_TAKEN (ms) manda sobre DATE_MODIFIED.
        assertEquals(
            dec11,
            TakenAtLogic.fromMediaStore(dec11 * 1000, now - 10, now)
        )
        // Sin DATE_TAKEN: modificado válido.
        assertEquals(
            now - 10,
            TakenAtLogic.fromMediaStore(null, now - 10, now)
        )
        assertEquals(
            now - 10,
            TakenAtLogic.fromMediaStore(0L, now - 10, now)
        )
        // Captura futura imposible: cae a modificado.
        assertEquals(
            now - 10,
            TakenAtLogic.fromMediaStore((now + 86_400) * 1000, now - 10, now)
        )
        // Modificado futuro o cero: sin fecha, no se inventa.
        assertNull(TakenAtLogic.fromMediaStore(null, now + 100, now))
        assertNull(TakenAtLogic.fromMediaStore(null, 0L, now))
        assertNull(TakenAtLogic.fromMediaStore(null, null, now))
        // SAF lastModified (ms) con la misma cordura.
        assertEquals(
            dec11, TakenAtLogic.fromSafLastModified(dec11 * 1000, now)
        )
        assertNull(TakenAtLogic.fromSafLastModified(null, now))
        assertNull(TakenAtLogic.fromSafLastModified(0L, now))
        assertNull(
            TakenAtLogic.fromSafLastModified((now + 100) * 1000, now)
        )
    }

    @Test
    fun `chips responsive orden y etiquetas cortas`() {
        assertEquals(
            listOf(
                GalleryView.HOME, GalleryView.TIMELINE,
                GalleryView.ALBUMS, GalleryView.FOLDERS
            ),
            GalleryChips.order
        )
        fun window(width: Int, font: Float = 1f) =
            Responsive.Window(width, 800, font)
        // Tab principal compacta: siempre Cronología.
        assertEquals(
            "Cronología",
            GalleryChips.label(GalleryView.TIMELINE, window(411))
        )
        assertEquals(
            "Cronología",
            GalleryChips.label(GalleryView.TIMELINE, window(840))
        )
        // Estrecho o fuente grande: corto, una línea, sin recorte.
        assertEquals(
            "Cronología",
            GalleryChips.label(GalleryView.TIMELINE, window(320))
        )
        assertEquals(
            "Cronología",
            GalleryChips.label(GalleryView.TIMELINE, window(411, 1.5f))
        )
        // El resto nunca se acorta.
        for (view in GalleryChips.order.filter { it != GalleryView.TIMELINE }) {
            assertEquals(
                view.title, GalleryChips.label(view, window(320, 1.5f))
            )
        }
        // En compacto con fuente grande cada chip cabe en la ventana
        // (la fila desplaza, pero ningún chip solo satura la pantalla).
        for (view in GalleryChips.order) {
            val label = GalleryChips.label(view, window(320, 1.5f))
            assertTrue(
                "$label demasiado ancho",
                GalleryChips.estimatedChipWidthDp(label, 1.5f) < 320
            )
        }
    }
}

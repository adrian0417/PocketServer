package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumDraft
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.AlbumThemeLogic
import es.redmidrive.app.theme.ThemePalette

/**
 * v1.18.0: álbumes tematizados — parseo con defectos legacy,
 * plantillas/sugerencias, validación y payloads del borrador,
 * orden manual y filas planas nombre/manual.
 */
class AlbumThemeTest {

    @Test
    fun `parseo tematizado y defectos legacy`() {
        val themed = Album.fromMap(mapOf(
            "id" to "a1", "name" to "Ruta",
            "file_count" to 3L, "total_size" to 300L,
            "cover_file_id" to "f1", "auto_cover_file_id" to "f2",
            "latest_at" to 1_800_000_000L,
            "template" to "viaje", "description" to "Verano",
            "accent" to "oceano", "cover_mode" to "chosen",
            "chosen_cover_file_id" to "f1", "cover_is_chosen" to true,
            "sort_order" to "manual"
        ))
        assertEquals(AlbumTemplate.VIAJE, themed.template)
        assertEquals("Verano", themed.description)
        assertEquals(ThemePalette.OCEANO, themed.accent)
        assertEquals(AlbumCoverMode.CHOSEN, themed.coverMode)
        assertEquals("f1", themed.chosenCoverFileId)
        assertEquals("f2", themed.autoCoverFileId)
        assertTrue(themed.coverIsChosen)
        assertEquals(AlbumSortOrder.MANUAL, themed.sortOrder)

        // Servidor viejo / valores ajenos: defectos seguros.
        val legacy = Album.fromMap(mapOf(
            "id" to "a2", "name" to "Viejo", "cover_file_id" to "f9"))
        assertEquals(AlbumTemplate.MINIMAL, legacy.template)
        assertEquals(ThemePalette.DEFAULT, legacy.accent)
        assertEquals(AlbumCoverMode.AUTO, legacy.coverMode)
        assertEquals(
            AlbumSortOrder.REVERSE_CHRONOLOGICAL, legacy.sortOrder)
        assertEquals("", legacy.description)
        assertEquals("f9", legacy.autoCoverFileId)
        val foreign = Album.fromMap(mapOf(
            "id" to "a3", "name" to "X", "template" to "neon",
            "accent" to "#FF0000", "cover_mode" to "fija",
            "sort_order" to "random"))
        assertEquals(AlbumTemplate.MINIMAL, foreign.template)
        assertEquals(ThemePalette.DEFAULT, foreign.accent)
        assertEquals(AlbumCoverMode.AUTO, foreign.coverMode)
        assertEquals(
            AlbumSortOrder.REVERSE_CHRONOLOGICAL, foreign.sortOrder)
    }

    @Test
    fun `plantillas sugieren acento y orden`() {
        assertEquals(
            ThemePalette.OCEANO,
            AlbumDraft.forTemplate(AlbumTemplate.VIAJE).accent)
        assertEquals(
            AlbumSortOrder.CHRONOLOGICAL,
            AlbumDraft.forTemplate(AlbumTemplate.VIAJE).sortOrder)
        assertEquals(
            ThemePalette.ATARDECER,
            AlbumDraft.forTemplate(AlbumTemplate.FAMILIA).accent)
        assertEquals(
            AlbumSortOrder.NAME,
            AlbumDraft.forTemplate(AlbumTemplate.TRABAJO).sortOrder)
        assertEquals(
            ThemePalette.DEFAULT,
            AlbumDraft.forTemplate(AlbumTemplate.MINIMAL).accent)
        // Solo los órdenes por fecha agrupan por mes.
        assertTrue(AlbumSortOrder.CHRONOLOGICAL.groupedByMonth)
        assertTrue(
            AlbumSortOrder.REVERSE_CHRONOLOGICAL.groupedByMonth)
        assertFalse(AlbumSortOrder.NAME.groupedByMonth)
        assertFalse(AlbumSortOrder.MANUAL.groupedByMonth)
    }

    @Test
    fun `validacion y payloads crear editar`() {
        assertTrue(AlbumDraft(name = "  ")
            .validationErrors(creating = true).isNotEmpty())
        assertTrue(AlbumDraft(
            name = "Ruta", description = "x".repeat(501))
            .validationErrors(creating = true).isNotEmpty())
        // Portada elegida al crear: aún no hay archivos.
        assertTrue(AlbumDraft(
            name = "Ruta", coverMode = AlbumCoverMode.CHOSEN,
            chosenCoverFileId = "f1")
            .validationErrors(creating = true).isNotEmpty())
        assertTrue(AlbumDraft(
            name = "Ruta", coverMode = AlbumCoverMode.CHOSEN)
            .validationErrors(creating = false).isNotEmpty())
        assertTrue(AlbumDraft(
            name = "Ruta", coverMode = AlbumCoverMode.CHOSEN,
            chosenCoverFileId = "f1")
            .validationErrors(creating = false).isEmpty())

        val create = AlbumPayloads.createAlbum(AlbumDraft(
            name = " Ruta ", template = AlbumTemplate.VIAJE,
            description = " Verano ", accent = ThemePalette.OCEANO,
            sortOrder = AlbumSortOrder.CHRONOLOGICAL))
        assertEquals("Ruta", create["name"])
        assertEquals("viaje", create["template"])
        assertEquals("Verano", create["description"])
        assertEquals("oceano", create["accent"])
        assertEquals("chronological", create["sort_order"])
        assertFalse(create.containsKey("cover_mode"))

        val edit = AlbumPayloads.updateAlbum(
            AlbumDraft(
                name = "Ruta", coverMode = AlbumCoverMode.CHOSEN,
                chosenCoverFileId = "f1",
                sortOrder = AlbumSortOrder.MANUAL),
            manualOrder = listOf("f2", "f1", "f2"))
        assertEquals("chosen", edit["cover_mode"])
        assertEquals("f1", edit["chosen_cover_file_id"])
        assertEquals(listOf("f2", "f1"), edit["manual_order"])

        // Automática no borra la elección guardada en el servidor.
        val auto = AlbumPayloads.updateAlbum(AlbumDraft(
            name = "Ruta", coverMode = AlbumCoverMode.AUTO,
            chosenCoverFileId = "f1"))
        assertEquals("auto", auto["cover_mode"])
        assertFalse(auto.containsKey("chosen_cover_file_id"))
    }

    @Test
    fun `orden manual mover y enviar solo si cambio`() {
        val ids = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"),
            AlbumThemeLogic.moveManual(ids, 1, -1))
        assertEquals(listOf("a", "c", "b"),
            AlbumThemeLogic.moveManual(ids, 1, 1))
        assertEquals(ids, AlbumThemeLogic.moveManual(ids, 0, -1))
        assertEquals(ids, AlbumThemeLogic.moveManual(ids, 2, 1))
        assertEquals(ids, AlbumThemeLogic.moveManual(ids, 9, 1))

        assertNull(AlbumThemeLogic.manualOrderToSend(
            AlbumSortOrder.MANUAL, ids, ids))
        assertNull(AlbumThemeLogic.manualOrderToSend(
            AlbumSortOrder.NAME, ids, listOf("b", "a", "c")))
        assertEquals(listOf("b", "a", "c"),
            AlbumThemeLogic.manualOrderToSend(
                AlbumSortOrder.MANUAL, ids, listOf("b", "a", "c")))
    }

    @Test
    fun `filas planas y firma de tema`() {
        val rows = GalleryScrollLogic.albumFileRows(
            fileCount = 7, fileColumns = 3)
        assertEquals(
            GalleryScrollLogic.RowType.ALBUM_HEADER, rows[0].type)
        assertEquals(7, rows.drop(1).sumOf { it.count })
        assertTrue(rows.none {
            it.type == GalleryScrollLogic.RowType.SECTION_HEADER
        })

        val base = Album(id = "a1", name = "Ruta")
        val themed = base.copy(
            template = AlbumTemplate.VIAJE,
            accent = ThemePalette.OCEANO,
            sortOrder = AlbumSortOrder.MANUAL)
        assertTrue(
            AlbumThemeLogic.signature(base) !=
                AlbumThemeLogic.signature(themed))
        assertEquals("Viaje · Océano · Manual",
            AlbumThemeLogic.themeLabel(themed))
    }
}

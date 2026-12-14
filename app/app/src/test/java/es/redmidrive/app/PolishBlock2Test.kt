package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.cleanup.OfflineEntry
import es.redmidrive.app.cleanup.OfflineLogic
import es.redmidrive.app.experience.ExperienceLogic
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.NotesLogic

/** v1.49.0: histórico/hash, offline explícito, búsqueda, Notas. */
class PolishBlock2Test {

    @Test
    fun previewPendingKindsAndPurged() {
        val config = UploadFilterConfig()
        val candidates = listOf(
            FilterCandidate("a.jpg", "image/jpeg", "DCIM",
                100, alreadyUploaded = true, kind = "IMAGE"),
            FilterCandidate("b.mp4", "video/mp4", "DCIM",
                200, alreadyUploaded = false, kind = "VIDEO",
                purgedOnServer = true),
            FilterCandidate("c.jpg", "image/jpeg", "DCIM",
                300, alreadyUploaded = false, kind = "IMAGE")
        )
        val preview = FilterPreviewLogic.compute(
            config, candidates, reconciledWithServer = true)
        assertEquals(setOf("VIDEO", "IMAGE"), preview.pendingKinds)
        assertEquals(1, preview.purgedCount)
        assertTrue(preview.reconciledWithServer)
        val lines = preview.summaryLines().joinToString("\n")
        assertTrue(lines.contains("purgados"))
        // Sin pendientes de vídeo no se activa vídeo.
        val onlyImages = FilterPreviewLogic.compute(
            config, candidates.filter { it.kind == "IMAGE" })
        assertFalse("VIDEO" in onlyImages.pendingKinds)
    }

    @Test
    fun offlineExplicitEvictedLast() {
        fun entry(id: String, explicit: Boolean, fav: Boolean,
                  access: Long) = OfflineEntry(
            fileId = id, name = id, mime = "image/jpeg", size = 100,
            sha256 = "x", favorite = fav, createdAtSec = 0,
            cachedAtMs = 0, lastAccessMs = access,
            blobs = mapOf("thumbnail" to 100L), explicit = explicit)
        val entries = listOf(
            entry("explicit", true, false, 1),
            entry("fav", false, true, 2),
            entry("plain", false, false, 3)
        )
        // Cabe 1: salen plain y fav antes que explicit.
        val evict = OfflineLogic.evictions(entries, 100)
        assertEquals(listOf("plain", "fav"), evict)
    }

    @Test
    fun searchItemsHaveTargets() {
        val groups = ExperienceLogic.parseSearch(mapOf(
            "groups" to listOf(
                mapOf("id" to "files", "label" to "Archivos",
                    "items" to listOf(mapOf(
                        "id" to "f1", "name" to "foto.jpg"))),
                mapOf("id" to "services", "label" to "Servicios",
                    "items" to listOf(mapOf(
                        "id" to "notas", "name" to "Notas"))),
                mapOf("id" to "notes", "label" to "Notas",
                    "items" to listOf(mapOf(
                        "id" to 7, "text" to "hola")))
            )))
        val targets = groups.flatMap { it.items }
            .map { it.target }
        assertTrue("file:f1" in targets)
        assertTrue("service:notas" in targets)
        assertEquals(2, targets.count { it == "service:notas" })
    }

    @Test
    fun notesParseAndEnglish() {
        val notes = NotesLogic.parseNotes(mapOf("notes" to listOf(
            mapOf("id" to 1, "text" to "primera",
                "created_at" to 100),
            mapOf("id" to 2, "text" to "segunda",
                "created_at" to 200),
            mapOf("id" to 3, "text" to "  ")
        )))
        assertEquals(listOf("segunda", "primera"),
            notes.map { it.text })
        fun en(s: String) = I18n.translateUiText(s, "en")
        assertEquals("Save note", en("Guardar nota"))
        assertEquals("3 note(s)", en("3 nota(s)"))
        assertFalse(I18n.hasSpanishResidual(
            en("Sin notas todavía. Escribe la primera abajo.")))
    }
}

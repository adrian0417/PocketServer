package es.redmidrive.app

import es.redmidrive.app.experience.BlockDLogic
import es.redmidrive.app.experience.PlayQueue
import es.redmidrive.app.experience.RepeatMode
import es.redmidrive.app.experience.Track
import es.redmidrive.app.settings.SettingsScaffoldLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Bloque D v1.45.0: cola, reglas, parseo y mapa de nodos. */
class BlockDTest {

    private fun track(id: String, artist: String = "Artista"): Track =
        Track.fromMap(
            mapOf(
                "id" to id, "name" to "$id.mp3",
                "mime" to "audio/mpeg", "size" to 1000L,
                "sha256" to "a".repeat(64),
                "title" to "Tema $id", "artist" to artist,
                "album" to "Álbum", "has_cover" to true,
                "play_count" to 2L
            )
        )

    @Test
    fun `cola siguiente anterior repetir y aleatorio`() {
        val tracks = listOf(track("1"), track("2"), track("3"))
        val queue = PlayQueue(tracks, index = 0)
        assertEquals(1, queue.onCompletion())
        assertNull(PlayQueue(tracks, index = 2).onCompletion())
        assertEquals(
            0,
            PlayQueue(tracks, index = 2, repeat = RepeatMode.ALL)
                .onCompletion()
        )
        assertEquals(
            1,
            PlayQueue(tracks, index = 1, repeat = RepeatMode.ONE)
                .onCompletion()
        )
        val shuffled = PlayQueue(tracks, index = 1, shuffle = true)
            .onCompletion(Random(42))
        assertTrue(shuffled != 1)
        // Anterior con la pista avanzada reinicia; al principio, no.
        assertEquals(1, PlayQueue(tracks, index = 1)
            .previousIndex(10_000))
        assertEquals(0, PlayQueue(tracks, index = 1)
            .previousIndex(1_000))
    }

    @Test
    fun `cola mover quitar y payload`() {
        val tracks = listOf(track("1"), track("2"), track("3"))
        val moved = PlayQueue(tracks, index = 0).moved(0, 2)
        assertEquals(listOf("2", "3", "1"),
            moved.tracks.map { it.file.id })
        assertEquals(2, moved.index)
        val removed = PlayQueue(tracks, index = 2).removed(2)
        assertEquals(1, removed.index)
        val payload = PlayQueue(tracks, index = 1, shuffle = true,
            repeat = RepeatMode.ALL).payload(1234)
        assertEquals(listOf("1", "2", "3"), payload["file_ids"])
        assertEquals("all", payload["repeat_mode"])
        assertEquals(1234L, payload["position_ms"])
    }

    @Test
    fun `parseo recuerdos smart personas y nodos`() {
        val memories = BlockDLogic.memories(mapOf(
            "memories" to listOf(mapOf(
                "key" to "favorites", "title" to "Tus favoritos",
                "subtitle" to "estrella", "file_count" to 3L,
                "cover_file_id" to "f1", "state" to "pinned",
                "rule" to mapOf("kind" to "favorites")
            ))
        ))
        assertEquals(1, memories.size)
        assertEquals("pinned", memories[0].state)
        val albums = BlockDLogic.smartAlbums(mapOf(
            "smart_albums" to listOf(mapOf(
                "id" to "s1", "name" to "Recientes",
                "file_count" to 5L, "enabled" to true,
                "my_permission" to "edit",
                "rule" to mapOf("kind" to "recent", "days" to 30,
                    "media_type" to "image")
            ))
        ))
        assertTrue(albums[0].ruleLabel.contains("30 días"))
        val people = BlockDLogic.people(mapOf(
            "people" to listOf(mapOf(
                "id" to "p1", "name" to "Lucía",
                "file_count" to 2L, "my_permission" to "edit"))
        ))
        assertEquals("Lucía", people[0].name)
        assertTrue(BlockDLogic.PEOPLE_EXPLANATION
            .contains("sin reconocimiento"))
        val nodeMap = mapOf(
            "summary" to mapOf(
                "headline" to "Todo replicado",
                "detail" to "Una sola biblioteca"),
            "replicas" to mapOf(
                "plain" to "Cada archivo tiene las copias pedidas."),
            "nodes" to listOf(mapOf(
                "name" to "Redmi", "is_self" to true,
                "online" to true, "health_label" to "bien",
                "free_bytes" to 100L, "total_bytes" to 200L,
                "used_ratio" to 0.5, "version" to "1.32.0"))
        )
        assertTrue(BlockDLogic.nodeSummary(nodeMap)
            .contains("Todo replicado"))
        assertEquals(0.5, BlockDLogic.nodes(nodeMap)[0].usedRatio!!,
            0.001)
    }

    @Test
    fun `musica agrupada y documentos editables`() {
        val tracks = listOf(track("1", "B"), track("2", "A"),
            track("3", ""))
        val grouped = BlockDLogic.byArtist(tracks)
        assertEquals(listOf("A", "B", "Sin clasificar"),
            grouped.keys.toList())
        assertTrue(BlockDLogic.isEditableDocument(
            "nota.md", "text/markdown"))
        assertFalse(BlockDLogic.isEditableDocument(
            "informe.docx",
            "application/vnd.openxmlformats-officedocument." +
                "wordprocessingml.document"))
        assertFalse(BlockDLogic.isEditableDocument(
            "pagina.html", "text/html"))
    }

    @Test
    fun `seccion experiencia en ajustes`() {
        assertTrue(SettingsScaffoldLogic.sections.any {
            it == SettingsScaffoldLogic.Section.EXPERIENCE
        })
        assertTrue(SettingsScaffoldLogic.matches(
            SettingsScaffoldLogic.Section.EXPERIENCE,
            "", "musica offline"))
        assertTrue(SettingsScaffoldLogic.matches(
            SettingsScaffoldLogic.Section.EXPERIENCE,
            "", "personas"))
    }
}

package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Liberar espacio» v1.15.0: solo es candidato el contenido exacto vivo
 * y verificado en el servidor; protecciones, revalidación y resultado
 * parcial se deciden en lógica pura antes de tocar MediaStore.
 */
class FreeSpaceTest {

    private val now = 1_800_000_000L
    private val day = 86_400L

    private fun sha(seed: String): String =
        seed.repeat(64).take(64)

    private fun local(
        id: Long,
        name: String = "foto-$id.jpg",
        size: Long = 1_000L,
        modifiedSec: Long = now - 100 * day,
        dateAddedSec: Long = now - 100 * day,
        folder: String = "DCIM/Camera",
        mime: String = "image/jpeg",
        takenAtSec: Long? = now - 100 * day,
        kind: StateDb.MediaKind = StateDb.MediaKind.IMAGE
    ) = FreeSpaceLocalItem(
        kind, id, name, size, modifiedSec, dateAddedSec, mime, folder,
        takenAtSec
    )

    private fun server(
        hash: String,
        size: Long = 1_000L,
        favorite: Boolean = false,
        backup: Boolean = false,
        verified: Boolean = true
    ) = ServerLiveHash(hash, size, favorite, now - 100 * day, backup, verified)

    private fun candidate(
        id: Long,
        hash: String = sha("a"),
        size: Long = 1_000L,
        favorite: Boolean = false,
        backup: Boolean = false,
        takenAtSec: Long? = now - 100 * day,
        folder: String = "DCIM/Camera",
        name: String = "foto-$id.jpg",
        mime: String = "image/jpeg"
    ) = FreeSpaceCandidate(
        local(id, name, size, takenAtSec = takenAtSec, folder = folder, mime = mime),
        hash,
        server(hash, size, favorite, backup)
    )

    @Test
    fun `solo candidato con hash exacto mismo tamano y objeto verificado`() {
        val locals = listOf(
            FreeSpaceHashedLocal(local(1), sha("a")),
            FreeSpaceHashedLocal(local(2), sha("b")),
            FreeSpaceHashedLocal(local(3, size = 2_000), sha("c")),
            FreeSpaceHashedLocal(local(4), sha("d")),
            FreeSpaceHashedLocal(local(5), "no-es-un-hash")
        )
        val hashes = listOf(
            server(sha("a")),
            server(sha("b"), verified = false),
            server(sha("c"), size = 1_000),
            server(sha("e"))
        )
        val candidates = FreeSpaceLogic.matchCandidates(locals, hashes)
        assertEquals(listOf(1L), candidates.map { it.local.mediaId })
    }

    @Test
    fun `duplicados vivos del servidor se fusionan a favor de proteger`() {
        val locals = listOf(FreeSpaceHashedLocal(local(1), sha("a")))
        val hashes = listOf(
            server(sha("a"), verified = false),
            server(sha("a"), favorite = true, backup = true)
        )
        val candidate = FreeSpaceLogic.matchCandidates(locals, hashes).single()
        assertTrue(candidate.favorite)
        assertTrue(candidate.backupConfirmed)
        assertTrue(candidate.server.objectVerified)
    }

    @Test
    fun `pagina live-hashes sin object_verified nunca verifica`() {
        val page = LiveHashPage.fromMap(
            mapOf(
                "items" to listOf(
                    mapOf<String, Any?>(
                        "sha256" to sha("a"), "size" to 10L,
                        "favorite" to true, "taken_at" to 123L,
                        "backup_confirmed" to true
                    ),
                    mapOf<String, Any?>(
                        "sha256" to "malo", "size" to 10L,
                        "object_verified" to true
                    )
                ),
                "next_cursor" to "cursor-2"
            )
        )
        assertEquals(1, page.items.size)
        assertFalse(page.items.single().objectVerified)
        assertEquals("cursor-2", page.nextCursor)
    }

    @Test
    fun `cache de hash solo con id tamano y mtime identicos`() {
        val item = local(7, size = 500, modifiedSec = 42)
        assertEquals(
            sha("a"),
            FreeSpaceLogic.cachedSha256(
                StateDb.MediaKind.IMAGE, 7, 500, 42, sha("a"), item
            )
        )
        assertNull(
            FreeSpaceLogic.cachedSha256(
                StateDb.MediaKind.IMAGE, 7, 501, 42, sha("a"), item
            )
        )
        assertNull(
            FreeSpaceLogic.cachedSha256(
                StateDb.MediaKind.IMAGE, 7, 500, 43, sha("a"), item
            )
        )
        assertNull(
            FreeSpaceLogic.cachedSha256(
                StateDb.MediaKind.VIDEO, 7, 500, 42, sha("a"), item
            )
        )
    }

    @Test
    fun `protecciones por defecto excluyen favoritos y recientes`() {
        val old = candidate(1)
        val favorite = candidate(2, hash = sha("b"), favorite = true)
        val recent = candidate(
            3, hash = sha("c"), takenAtSec = now - 10 * day
        )
        val boundary = candidate(
            4, hash = sha("d"), takenAtSec = now - 30 * day
        )
        val candidates = listOf(old, favorite, recent, boundary)
        val selected = FreeSpaceLogic.defaultSelection(
            candidates, FreeSpaceProtections(), now
        )
        assertEquals(setOf(old.key), selected)
    }

    @Test
    fun `desactivar proteccion no selecciona y reactivarla excluye`() {
        val favorite = candidate(1, favorite = true)
        val candidates = listOf(favorite)
        val off = FreeSpaceProtections(keepFavorites = false)
        // Desactivar no marca nada por sí solo.
        assertEquals(
            emptySet<String>(),
            FreeSpaceLogic.applyProtections(emptySet(), candidates, off, now)
        )
        // Marcado a mano con la protección apagada: entra.
        val manual = FreeSpaceLogic.toggleCandidate(
            emptySet(), favorite, off, now, select = true
        )
        assertEquals(setOf(favorite.key), manual)
        // Reactivar la protección lo saca de la selección.
        assertEquals(
            emptySet<String>(),
            FreeSpaceLogic.applyProtections(
                manual, candidates, FreeSpaceProtections(), now
            )
        )
        // Con protección activa, marcar a mano no entra.
        assertEquals(
            emptySet<String>(),
            FreeSpaceLogic.toggleCandidate(
                emptySet(), favorite, FreeSpaceProtections(), now, true
            )
        )
    }

    @Test
    fun `seleccion por grupo respeta protecciones`() {
        val old = candidate(1)
        val favorite = candidate(2, hash = sha("b"), favorite = true)
        val group = listOf(old, favorite)
        val selected = FreeSpaceLogic.toggleGroup(
            emptySet(), group, FreeSpaceProtections(), now, select = true
        )
        assertEquals(setOf(old.key), selected)
        assertEquals(
            emptySet<String>(),
            FreeSpaceLogic.toggleGroup(
                selected, group, FreeSpaceProtections(), now, select = false
            )
        )
    }

    @Test
    fun `resumen exacto con desgloses y aviso sin backup`() {
        val candidates = listOf(
            candidate(1, size = 1_000),
            candidate(
                2, hash = sha("b"), size = 2_000, backup = true,
                folder = "Movies", name = "video.mp4", mime = "video/mp4",
                takenAtSec = now - 10 * day
            ),
            candidate(
                3, hash = sha("c"), size = 4_000, favorite = true,
                takenAtSec = now - 400 * day
            )
        )
        val summary = FreeSpaceLogic.summarize(candidates, now)
        assertEquals(3, summary.count)
        assertEquals(7_000L, summary.bytes)
        assertEquals(2, summary.withoutBackupCount)
        assertEquals(5_000L, summary.withoutBackupBytes)
        assertEquals(1, summary.withBackupCount)
        assertEquals(1, summary.favoriteCount)
        assertEquals(1, summary.recentCount)
        assertEquals(
            listOf("DCIM/Camera", "Movies"),
            summary.byFolder.map { it.label }
        )
        assertEquals(
            setOf("Imagen", "Vídeo"),
            summary.byType.map { it.label }.toSet()
        )
        assertEquals(
            listOf("Últimos 30 días", "91 días – 1 año", "Más de 1 año"),
            summary.byAge.map { it.label }
        )
    }

    @Test
    fun `revalidacion excluye cambiados y deja solo lo seguro`() {
        val ok = candidate(1)
        val changedMtime = candidate(2, hash = sha("b"))
        val changedHash = candidate(3, hash = sha("c"))
        val goneLocal = candidate(4, hash = sha("d"))
        val goneServer = candidate(5, hash = sha("e"))
        val unverified = candidate(6, hash = sha("f"))
        val nowFavorite = candidate(7, hash = sha("1"))
        val selected = listOf(
            ok, changedMtime, changedHash, goneLocal, goneServer,
            unverified, nowFavorite
        )
        val current = selected.associate { it.key to it.local }
            .toMutableMap()
        current.remove(goneLocal.key)
        current[changedMtime.key] =
            changedMtime.local.copy(modifiedSec = now)
        val recomputed = selected.associate {
            it.key to it.sha256
        }.toMutableMap()
        recomputed[changedHash.key] = sha("9")
        val fresh = listOf(
            server(sha("a")),
            server(sha("b")),
            server(sha("c")),
            server(sha("d")),
            // sha e ya no está vivo en el servidor.
            server(sha("f"), verified = false),
            server(sha("1"), favorite = true)
        )
        val result = FreeSpaceLogic.revalidate(
            selected, current, recomputed, fresh,
            FreeSpaceProtections(), now
        )
        assertEquals(listOf(ok.key), result.kept.map { it.key })
        val reasons = result.excluded.associate {
            it.candidate.key to it.reason
        }
        assertEquals(
            FreeSpaceExclusion.CHANGED_LOCAL, reasons[changedMtime.key]
        )
        assertEquals(
            FreeSpaceExclusion.HASH_CHANGED, reasons[changedHash.key]
        )
        assertEquals(
            FreeSpaceExclusion.MISSING_LOCAL, reasons[goneLocal.key]
        )
        assertEquals(
            FreeSpaceExclusion.NOT_LIVE_ON_SERVER, reasons[goneServer.key]
        )
        assertEquals(
            FreeSpaceExclusion.SERVER_NOT_VERIFIED, reasons[unverified.key]
        )
        assertEquals(
            FreeSpaceExclusion.NOW_PROTECTED, reasons[nowFavorite.key]
        )
    }

    @Test
    fun `revalidacion refresca backup y favorito del servidor`() {
        val item = candidate(1, backup = false)
        val result = FreeSpaceLogic.revalidate(
            listOf(item),
            mapOf(item.key to item.local),
            mapOf(item.key to item.sha256),
            listOf(server(sha("a"), backup = true)),
            FreeSpaceProtections(keepFavorites = false),
            now
        )
        assertTrue(result.kept.single().backupConfirmed)
        assertFalse(result.changed)
    }

    @Test
    fun `resultado parcial manda la existencia no el codigo`() {
        val removed = candidate(1)
        val still = candidate(2, hash = sha("b"), size = 2_000)
        val unknown = candidate(3, hash = sha("c"), size = 4_000)
        val outcome = FreeSpaceLogic.outcome(
            FreeSpaceMethod.TRASH,
            systemConfirmed = false,
            observations = listOf(
                FreeSpaceObservation(removed, false),
                FreeSpaceObservation(still, true),
                FreeSpaceObservation(unknown, null)
            )
        )
        assertEquals(listOf(removed), outcome.removed)
        assertEquals(listOf(still), outcome.stillPresent)
        assertEquals(listOf(unknown), outcome.unknown)
        assertTrue(outcome.partial)
        val text = FreeSpaceLogic.outcomeText(outcome) { "$it B" }
        assertTrue(text.contains("Siguen en el teléfono: 1"))
        assertTrue(text.contains("puede no liberarlo"))
        assertTrue(text.contains("no lo duplicará"))
    }

    @Test
    fun `confirmacion reforzada papelera y definitivo`() {
        assertFalse(
            FreeSpaceLogic.confirmationEnabled(
                FreeSpaceMethod.TRASH, acknowledged = false, ""
            )
        )
        assertTrue(
            FreeSpaceLogic.confirmationEnabled(
                FreeSpaceMethod.TRASH, acknowledged = true, ""
            )
        )
        assertFalse(
            FreeSpaceLogic.confirmationEnabled(
                FreeSpaceMethod.DELETE, acknowledged = true, "borra"
            )
        )
        assertTrue(
            FreeSpaceLogic.confirmationEnabled(
                FreeSpaceMethod.DELETE, acknowledged = true, " BORRAR "
            )
        )
    }

    @Test
    fun `texto de confirmacion avisa de copia unica en el servidor`() {
        val summary = FreeSpaceLogic.summarize(
            listOf(candidate(1), candidate(2, hash = sha("b"), backup = true)),
            now
        )
        val text = FreeSpaceLogic.confirmationText(
            summary, FreeSpaceMethod.TRASH,
            formatBytes = { "$it B" },
            formatDate = { "fecha-$it" }
        )
        assertTrue(text.contains("2 archivo(s) (2000 B)"))
        assertTrue(text.contains("no es un backup externo"))
        assertTrue(text.contains("una sola copia, la de NestStore"))
        assertTrue(text.contains("puede no liberarlo"))
    }

    @Test
    fun `pendiente persistida ida y vuelta sin perder identidad`() {
        val item = candidate(
            9, name = "foto\tcon\nsaltos.jpg", folder = "DCIM/Camera"
        )
        val pending = FreeSpacePending(
            FreeSpaceMethod.DELETE, 123_456L, listOf(item)
        )
        val decoded = FreeSpaceLogic.decodePending(
            FreeSpaceLogic.encodePending(pending)
        )
        assertEquals(FreeSpaceMethod.DELETE, decoded?.method)
        assertEquals(123_456L, decoded?.startedAtMs)
        assertEquals(item.local, decoded?.candidates?.single()?.local)
        assertEquals(item.sha256, decoded?.candidates?.single()?.sha256)
        assertNull(FreeSpaceLogic.decodePending("basura"))
        assertNull(FreeSpaceLogic.decodePending(""))
        assertNull(FreeSpaceLogic.decodePending(null))
    }
}

package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Borrado masivo v1.10.0 contra el contrato real del servidor 1.8.0. */
class BulkActionsTest {

    @Test
    fun `rutas reales trash y bulk sin recursar ni confundir con id`() {
        assertEquals(
            "http://192.168.1.84:8080/api/trash",
            DriveClient.buildApiUrl("http://192.168.1.84:8080", listOf("trash"))
        )
        for ((action, segment) in listOf(
            BulkAction.TRASH_ALL to "trash",
            BulkAction.RESTORE_ALL to "restore",
            BulkAction.PURGE_TRASH to "purge"
        )) {
            assertEquals(segment, action.segment)
            assertEquals(
                "http://192.168.1.84:8080/api/files/bulk/$segment",
                DriveClient.buildApiUrl(
                    "http://192.168.1.84:8080",
                    listOf("files", "bulk", action.segment)
                )
            )
        }
    }

    @Test
    fun `parsea api trash y stats y los combina`() {
        val trash = BulkSummary.fromTrashMap(
            mapOf(
                "trashed_files" to 4, "logical_bytes" to 1234,
                "trash_only_physical_bytes" to 1000,
                "oldest_deleted_at" to 1_700_000_000,
                "newest_deleted_at" to 1_700_100_000,
                "oldest_age_seconds" to 100_000,
                "generated_at" to 1_700_100_000,
                "retention" to mapOf("auto_purge" to false, "mode" to "manual")
            )
        )
        assertNull(trash.liveCount)
        assertEquals(4L, trash.trashedCount)
        assertEquals(1234L, trash.trashedBytes)
        assertEquals(1000L, trash.trashOnlyPhysicalBytes)
        assertEquals(false, trash.autoPurge)

        val stats = BulkSummary.fromStatsMap(
            mapOf(
                "files" to 120, "logical_bytes" to 5_000_000,
                "trashed_files" to 4, "trashed_logical_bytes" to 1234,
                "trashed_only_physical_bytes" to 1000,
                "trashed_oldest_deleted_at" to 1_700_000_000,
                "trashed_newest_deleted_at" to 1_700_100_000,
                "trash_auto_purge" to false
            )
        )
        val summary = trash.mergedWithStats(stats)
        assertEquals(120L, summary.liveCount)
        assertEquals(5_000_000L, summary.liveBytes)
        assertEquals(4L, summary.trashedCount)
        assertEquals(1234L, summary.trashedBytes)
        assertEquals(120L, summary.countFor(BulkAction.TRASH_ALL))
        assertEquals(4L, summary.countFor(BulkAction.PURGE_TRASH))
        assertFalse(BulkLogic.isEmpty(BulkAction.TRASH_ALL, summary))
        assertEquals(false, summary.autoPurge)

        val empty = BulkSummary.fromTrashMap(
            mapOf(
                "trashed_files" to 0, "logical_bytes" to 0,
                "trash_only_physical_bytes" to 0,
                "oldest_deleted_at" to null, "newest_deleted_at" to null,
                "retention" to mapOf("auto_purge" to false, "mode" to "manual")
            )
        ).mergedWithStats(
            BulkSummary.fromStatsMap(mapOf("files" to 0, "logical_bytes" to 0))
        )
        assertTrue(BulkLogic.isEmpty(BulkAction.TRASH_ALL, empty))
        assertTrue(BulkLogic.isEmpty(BulkAction.RESTORE_ALL, empty))
        assertNull(empty.oldestDeletedAtSec)
    }

    @Test
    fun `parsea resultado bulk real affected_files y logical_bytes`() {
        val trash = BulkResult.fromMap(
            BulkAction.TRASH_ALL,
            mapOf(
                "action" to "trash_all", "affected_files" to 120,
                "logical_bytes" to 5_000_000, "trashed_at" to 1_700_200_000,
                "live_files" to 0, "live_logical_bytes" to 0,
                "trashed_files" to 124, "trashed_logical_bytes" to 5_001_234,
                "already_trashed_files" to 4
            )
        )
        assertEquals(120L, trash.affectedFiles)
        assertEquals(5_000_000L, trash.logicalBytes)
        assertEquals(0L, trash.liveFiles)
        assertEquals(124L, trash.trashedFiles)
        assertEquals(5_001_234L, trash.trashedLogicalBytes)

        val purge = BulkResult.fromMap(
            BulkAction.PURGE_TRASH,
            mapOf(
                "action" to "purge_trash", "affected_files" to 4,
                "logical_bytes" to 1234, "live_files" to 120,
                "live_logical_bytes" to 5_000_000,
                "trashed_files" to 0, "trashed_logical_bytes" to 0,
                "physical_bytes_freed" to 1000, "total_bytes_freed" to 1100
            )
        )
        assertEquals(4L, purge.affectedFiles)
        assertEquals(0L, purge.trashedFiles)
        assertEquals(1000L, purge.physicalBytesFreed)
        assertEquals(1100L, purge.totalBytesFreed)

        val noop = BulkResult.fromMap(
            BulkAction.RESTORE_ALL,
            mapOf(
                "action" to "restore_all", "affected_files" to 0,
                "logical_bytes" to 0, "trashed_files" to 0
            )
        )
        assertEquals(0L, noop.affectedFiles)
    }

    @Test
    fun `vaciar exige escribir VACIAR`() {
        assertTrue(BulkLogic.purgeConfirmed("VACIAR"))
        assertTrue(BulkLogic.purgeConfirmed("  vaciar "))
        assertFalse(BulkLogic.purgeConfirmed(""))
        assertFalse(BulkLogic.purgeConfirmed("VACIA"))
        assertFalse(BulkLogic.purgeConfirmed("BORRAR"))
        assertFalse(BulkLogic.purgeConfirmed("VACIAR TODO"))
    }

    @Test
    fun `antiguedad de la papelera legible`() {
        val now = 1_700_000_000L
        assertNull(BulkLogic.trashAgeText(null, now))
        assertNull(BulkLogic.trashAgeText(0, now))
        assertTrue(BulkLogic.trashAgeText(now - 30, now)!!.contains("menos de un minuto"))
        assertTrue(BulkLogic.trashAgeText(now - 3_600, now)!!.contains("1 hora"))
        assertTrue(BulkLogic.trashAgeText(now - 3 * 86_400, now)!!.contains("3 días"))
        assertTrue(BulkLogic.trashAgeText(now + 9999, now)!!.contains("menos de un minuto"))
    }

    @Test
    fun `texto de archivos y error bulk 404 accionable`() {
        assertEquals("1 archivo", BulkLogic.filesText(1))
        assertEquals("7 archivos", BulkLogic.filesText(7))
        assertTrue(BulkLogic.filesText(null).contains("desconocido"))
        val message = UiLogic.friendlyError("Not found (404, /api/files/bulk/trash)")
        assertTrue(message.contains("borrado masivo"))
        assertTrue(message.contains("no se ha borrado nada"))
    }
}

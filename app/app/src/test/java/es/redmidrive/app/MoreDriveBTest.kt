package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.cleanup.CleanupData
import es.redmidrive.app.cleanup.DriveComment
import es.redmidrive.app.cleanup.FileVersion
import es.redmidrive.app.cleanup.OfflineEntry
import es.redmidrive.app.cleanup.OfflineKind
import es.redmidrive.app.cleanup.OfflineLogic
import es.redmidrive.app.cleanup.OfflinePolicy
import es.redmidrive.app.cleanup.TagInfo
import es.redmidrive.app.cleanup.TagLogic
import es.redmidrive.app.gallery.GalleryChips
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionAction
import es.redmidrive.app.gallery.SelectionLogic

/** Más Drive 3B: etiquetas, caché offline, limpieza, versiones. */
class MoreDriveBTest {

    @Test fun tagsNormalizeAndParse() {
        assertEquals("Viaje 2026", TagLogic.normalize("  #Viaje   2026 "))
        assertNull(TagLogic.normalize("a/b"))
        assertNull(TagLogic.normalize("   "))
        assertEquals(
            listOf("Viaje", "familia"),
            TagLogic.parse("Viaje, familia, VIAJE, #Viaje"))
        assertEquals(20, TagLogic.parse(
            (1..30).joinToString(",") { "t$it" }).size)
        assertNull(TagLogic.commentError("hola"))
        assertTrue(TagLogic.commentError("  ") != null)
        assertTrue(TagLogic.commentError("x".repeat(1001)) != null)
    }

    private fun file(
        id: String, size: Long, mime: String = "image/jpeg",
        favorite: Boolean = false, thumb: Boolean = true,
        preview: Boolean = true
    ) = DriveFile(
        id = id, name = "$id.jpg", folder = "", folderId = null,
        size = size, mime = mime, sha256 = "x", status = "stored",
        favorite = favorite, hasThumbnail = thumb,
        hasPreview = preview, createdAtSec = 0, updatedAtSec = 0,
        backedUpAtSec = null, deletedAtSec = null)

    @Test fun offlinePolicyKinds() {
        val limit = OfflinePolicy.DEFAULT_LIMIT_BYTES
        assertEquals(
            listOf(OfflineKind.THUMBNAIL, OfflineKind.PREVIEW,
                OfflineKind.ORIGINAL),
            OfflinePolicy.kindsFor(file("a", 2_000_000), limit))
        // Vídeo grande: sin original, con preview si existe.
        assertEquals(
            listOf(OfflineKind.THUMBNAIL, OfflineKind.PREVIEW),
            OfflinePolicy.kindsFor(
                file("v", 200_000_000, "video/mp4"), limit))
        // Original mayor que la mitad del límite no entra.
        val smallLimit = OfflinePolicy.LIMIT_OPTIONS.first().second
        assertFalse(
            OfflineKind.ORIGINAL in OfflinePolicy.kindsFor(
                file("b", 26L * 1024 * 1024), smallLimit))
        assertEquals(
            OfflinePolicy.DEFAULT_LIMIT_BYTES,
            OfflinePolicy.decodeLimit(12345))
        assertTrue(
            OfflinePolicy.LIMIT_OPTIONS.any {
                it.second == limit && it.first.contains("500")
            })
    }

    private fun entry(
        id: String, bytes: Long, favorite: Boolean,
        lastAccess: Long
    ) = OfflineEntry(
        fileId = id, name = id, mime = "image/jpeg", size = bytes,
        sha256 = "x", favorite = favorite, createdAtSec = 0,
        cachedAtMs = 0, lastAccessMs = lastAccess,
        blobs = mapOf("original" to bytes),
        blobHashes = mapOf("original" to "y"))

    @Test fun offlineEvictionLruFavoritesLast() {
        val entries = listOf(
            entry("fav", 60, true, 1),
            entry("old", 60, false, 2),
            entry("new", 60, false, 3))
        assertEquals(
            listOf("old"), OfflineLogic.evictions(entries, 120))
        assertEquals(
            listOf("old", "new"),
            OfflineLogic.evictions(entries, 60))
        assertTrue(OfflineLogic.evictions(entries, 180).isEmpty())
        assertEquals(
            listOf("old"),
            OfflineLogic.evictions(
                entries, 60, protectedIds = setOf("new", "fav")))
    }

    @Test fun cleanupAndVersionParsing() {
        val cleanup = CleanupData.fromMap(mapOf(
            "summary" to mapOf(
                "duplicate_groups" to 1.0, "redundant_copies" to 1.0,
                "redundant_logical_bytes" to 10.0, "old_trash_files" to 0.0,
                "old_trash_bytes" to 0.0, "auto_purge" to false),
            "duplicate_groups" to listOf(mapOf(
                "sha256" to "abc", "size" to 10.0, "copies" to 2.0,
                "redundant_logical_bytes" to 10.0, "keeper_file_id" to "a",
                "suggested_trash_ids" to listOf("b"),
                "files" to listOf(
                    mapOf("id" to "a", "name" to "a.txt",
                        "size" to 10.0),
                    mapOf("id" to "b", "name" to "b.txt",
                        "size" to 10.0)))),
            "large_files" to emptyList<Any>(),
            "old_trash" to emptyList<Any>(),
            "trash_older_than_days" to 30.0))
                assertEquals("a", cleanup.groups[0].keeperFileId)
        assertEquals(listOf("b"), cleanup.groups[0].suggestedTrashIds)

        val version = FileVersion.fromMap(mapOf(
            "id" to "v2", "file_id" to "a", "version_no" to 2.0,
            "size" to 12.0, "sha256" to "def", "source" to "manual",
            "is_current" to true))
        assertTrue(version.isCurrent)
        assertEquals("subida manual mismo nombre", version.sourceLabel)

        val tag = TagInfo.fromMap(mapOf(
            "id" to "t1", "name" to "Viaje", "file_count" to 3.0,
            "album_count" to 1.0))
        assertEquals(3L, tag.fileCount)
        val comment = DriveComment.fromMap(mapOf(
            "id" to "c1", "target_type" to "file",
            "target_id" to "a", "body" to "hola"))
        assertEquals("hola", comment.body)
    }

    @Test fun tagFilterAndBulkPayload() {
        val search = AdvancedSearch(tag = "Viaje")
        assertTrue(search.isActive)
        assertEquals("Viaje", search.queryParams("", FileSort.entries.first())["tag"])
        assertTrue(search.summary().contains("Viaje"))
        val payload = AlbumPayloads.bulkAction(
            BulkFileAction.ADD_TAGS, listOf("a"), tags = listOf("Viaje"))
        assertEquals("add_tags", payload["action"])
        assertEquals(listOf("Viaje"), payload["tags"])
    }

    @Test fun galleryViewsCleanupOffline() {
        assertTrue(es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic.exploreViews.contains(GalleryView.CLEANUP))
        assertTrue(es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic.exploreViews.contains(GalleryView.OFFLINE))
        assertFalse(SelectionLogic.selectionAllowed(GalleryView.CLEANUP))
        assertFalse(SelectionLogic.selectionAllowed(GalleryView.OFFLINE))
        assertTrue(
            SelectionAction.ADD_TAGS in SelectionLogic.availableActions(
                GalleryView.RECENT, false))
        val rows = GalleryScrollLogic.moreBRows(3)
        assertEquals(4, rows.size)
        assertEquals(
            GalleryScrollLogic.RowType.MORE_B_HEADER, rows[0].type)
        assertEquals(2, GalleryScrollLogic.moreBRows(0).size)
    }
}

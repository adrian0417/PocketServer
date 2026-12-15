package es.redmidrive.app

import es.redmidrive.app.analysis.AnalysisKind
import es.redmidrive.app.analysis.AnalysisLogic
import es.redmidrive.app.analysis.AnalysisPrefs
import es.redmidrive.app.analysis.AnalysisStatus
import es.redmidrive.app.analysis.FileAnalysis
import es.redmidrive.app.analysis.PerceptualHash
import es.redmidrive.app.analysis.SimilarGroup
import es.redmidrive.app.settings.DiagnosticsSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bloque C1 (v1.25.0): análisis local opt-in, lógica pura. */
class AnalysisTest {

    private fun file(
        id: String = "f1", size: Long = 1_000_000,
        thumbnail: Boolean = true, preview: Boolean = false
    ) = DriveFile(
        id = id, name = "$id.jpg", folder = "Pictures/Camera",
        folderId = null, mime = "image/jpeg", size = size,
        sha256 = "a".repeat(64), status = "stored", favorite = false,
        hasThumbnail = thumbnail, hasPreview = preview,
        createdAtSec = 100, updatedAtSec = 100,
        backedUpAtSec = null, deletedAtSec = null
    )

    @Test
    fun dhashMatchesServerDefinition() {
        val flat = List(8) { IntArray(9) { 100 } }
        assertEquals("0000000000000000",
            PerceptualHash.dhash64Hex(flat))
        val gradient = List(8) { IntArray(9) { x -> 255 - x * 20 } }
        assertEquals("ffffffffffffffff",
            PerceptualHash.dhash64Hex(gradient))
        assertEquals(3, PerceptualHash.hammingHex(
            "0000000000000000", "0000000000000007"))
        val pixels = IntArray(72) { 0xFF808080.toInt() }
        assertEquals("0000000000000000", PerceptualHash.dhash64Hex(
            PerceptualHash.grayRowsFromArgb(pixels)))
    }

    @Test
    fun prefsDefaultOffAndWifiCharging() {
        val prefs = AnalysisPrefs()
        assertFalse(prefs.anyEnabled)
        assertTrue(prefs.wifiOnly)
        assertTrue(prefs.chargingOnly)
        val on = prefs.copy(ocrEnabled = true, labelsEnabled = true)
        assertEquals(
            listOf(AnalysisKind.OCR, AnalysisKind.LABELS),
            on.enabledKinds())
        assertTrue(on.summary().contains("solo Wi-Fi"))
    }

    @Test
    fun imageSourcePrefersDerivativesAndCapsOriginal() {
        assertEquals("thumbnail", AnalysisLogic.imageSource(
            AnalysisKind.PHASH, file(thumbnail = true, preview = true)))
        assertEquals("preview", AnalysisLogic.imageSource(
            AnalysisKind.OCR, file(thumbnail = true, preview = true)))
        assertEquals("original", AnalysisLogic.imageSource(
            AnalysisKind.OCR,
            file(thumbnail = false, preview = false, size = 5_000_000)))
        assertNull(AnalysisLogic.imageSource(
            AnalysisKind.OCR,
            file(thumbnail = false, preview = false,
                size = 50_000_000)))
    }

    @Test
    fun resultPayloadShapes() {
        val ocr = AnalysisLogic.resultPayload(
            file(), AnalysisKind.OCR, text = "Factura 123")
        assertEquals("ocr", ocr["kind"])
        assertEquals("Factura 123", ocr["text"])
        val error = AnalysisLogic.resultPayload(
            file(), AnalysisKind.LABELS, error = "boom")
        assertEquals("error", error["status"])
        @Suppress("UNCHECKED_CAST")
        val labels = AnalysisLogic.resultPayload(
            file(), AnalysisKind.LABELS,
            labels = listOf("Dog" to 0.9))["labels"]
            as List<Map<String, Any?>>
        assertEquals("Dog", labels[0]["label"])
    }

    @Test
    fun statusAndSimilarGroupParsing() {
        val status = AnalysisStatus.fromMap(mapOf(
            "fts5" to true,
            "kinds" to mapOf(
                "phash" to mapOf("done" to 10L, "pending" to 5L,
                    "errors" to 1L, "total_images" to 15L),
                "ocr" to mapOf("done" to 3L, "pending" to 12L,
                    "errors" to 0L, "total_images" to 15L),
                "labels" to mapOf("done" to 0L, "pending" to 15L,
                    "errors" to 0L, "total_images" to 15L)
            ),
            "auto_labels" to mapOf("suggested" to 4L,
                "accepted" to 2L, "rejected" to 1L),
            "similar" to mapOf("hashed_images" to 10L,
                "threshold" to 6L)
        ))
        assertTrue(status.fts5)
        assertEquals(66, status.kinds[0].percent)
        assertTrue(status.formatLines().any { it.contains("FTS5") })

        fun fileMap(id: String, distance: Long) = mapOf<String, Any?>(
            "id" to id, "name" to "$id.jpg", "folder" to "Pictures",
            "mime" to "image/jpeg", "size" to 1000L,
            "sha256" to id.repeat(64).take(64), "status" to "stored",
            "favorite" to false, "has_thumbnail" to true,
            "has_preview" to false, "created_at" to 100L,
            "updated_at" to 100L, "distance_to_keeper" to distance,
            "exact_copies" to 1L
        )
        val groups = SimilarGroup.listFromMap(mapOf(
            "similar_groups" to listOf(mapOf(
                "group_id" to "sim-abc", "threshold" to 6L,
                "keeper_file_id" to "a",
                "suggested_trash_ids" to listOf("b"),
                "redundant_logical_bytes" to 1000L,
                "max_distance" to 4L,
                "files" to listOf(fileMap("a", 0), fileMap("b", 4))
            ))))
        assertEquals(1, groups.size)
        assertEquals("a", groups[0].keeperFileId)
        assertEquals(4L, groups[0].distances["b"])
        // Reutiliza la comparación de exactos sin fingir SHA.
        assertEquals("sim-abc", groups[0].toDuplicateGroup().sha256)
    }

    @Test
    fun fileAnalysisAndDiagnosticsHealthParsing() {
        val analysis = FileAnalysis.fromMap(mapOf(
            "file_id" to "f1", "phash" to "0123456789abcdef",
            "ocr" to mapOf("status" to "done",
                "text" to "Factura número 1"),
            "auto_labels" to listOf(mapOf(
                "label" to "playa", "confidence" to 0.92,
                "status" to "suggested", "source" to "mlkit")),
            "labels_status" to "done"
        ))
        assertEquals("playa", analysis.autoLabels[0].label)
        assertEquals("sugerida", analysis.autoLabels[0].statusLabel)

        val diag = DiagnosticsSummary.fromMap(mapOf(
            "server_version" to "1.19.0", "schema_version" to 11L,
            "catalog" to mapOf("live_files" to 700L,
                "trashed_files" to 3L, "folders" to 19L,
                "albums" to 1L),
            "metrics" to mapOf(
                "requests" to 100L, "errors" to 2L,
                "response_bytes" to 2048L, "error_rate" to 0.02,
                "throughput" to mapOf(
                    "requests_per_minute" to 12.5),
                "routes" to listOf(mapOf(
                    "route" to "GET /api/search", "avg_ms" to 40.0,
                    "p95_ms" to 90.0, "over_budget" to false))
            ),
            "health" to mapOf(
                "disk_free_bytes" to 30_000_000_000L,
                "disk_total_bytes" to 64_000_000_000L,
                "quota_bytes" to 29_000_000_000L,
                "db_bytes" to 5_000_000L, "wal_bytes" to 100_000L,
                "battery" to null
            ),
            "analysis" to mapOf(
                "fts5" to true,
                "kinds" to mapOf(
                    "phash" to mapOf("done" to 10L),
                    "ocr" to mapOf("done" to 3L),
                    "labels" to mapOf("done" to 1L))
            )
        ))
        val lines = diag.formatLines().joinToString("\n")
        assertTrue(lines, lines.contains("90 ms"))
        assertTrue(lines, lines.contains("Espacio del servidor"))
        assertTrue(lines, lines.contains("Batería del servidor: no se puede leer"))
        assertFalse(lines.contains("FTS5"))
        assertFalse(lines.contains("/api/"))
        assertFalse(lines.contains("token"))
    }
}

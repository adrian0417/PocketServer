package es.redmidrive.app

import es.redmidrive.app.gallery.ImageDecodePolicy
import es.redmidrive.app.settings.DiagnosticsSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.21.0 refactor: decode a tamaño visible + diagnóstico local. */
class RefactorPerfTest {
    @Test fun bucketRoundsUpAndCapsByKind() {
        assertEquals(256, ImageDecodePolicy.bucketFor(240, 512))
        assertEquals(384, ImageDecodePolicy.bucketFor(300, 512))
        assertEquals(512, ImageDecodePolicy.bucketFor(900, 512))
        assertEquals(1600, ImageDecodePolicy.bucketFor(0, 1600))
        assertEquals(128, ImageDecodePolicy.bucketFor(100, 512))
    }

    @Test fun sampleNeverDecodesBelowVisibleSize() {
        // Miniatura 512 para celda 256: mitad en cada eje, ×4 menos RAM.
        assertEquals(2, ImageDecodePolicy.sampleSize(512, 512, 256))
        assertEquals(256L * 256 * 4,
            ImageDecodePolicy.estimatedBytes(512, 512, 2))
        // Fuente 400 para celda 256: muestrear daría 200 < 256.
        assertEquals(1, ImageDecodePolicy.sampleSize(400, 400, 256))
        // Preview 3200×2400 para pantalla 1024.
        assertEquals(2, ImageDecodePolicy.sampleSize(3200, 2400, 1024))
        assertEquals(1, ImageDecodePolicy.sampleSize(0, 0, 256))
    }

    @Test fun diagnosticsParsesAndFormatsWithoutSecrets() {
        val summary = DiagnosticsSummary.fromMap(mapOf(
            "server_version" to "1.16.0",
            "schema_version" to 10L,
            "catalog" to mapOf("live_files" to 485L, "trashed_files" to 3L,
                "folders" to 20L, "albums" to 2L),
            "metrics" to mapOf(
                "requests" to 120L, "errors" to 2L,
                "response_bytes" to 204800L,
                "routes" to listOf(
                    mapOf("route" to "GET /api/home", "avg_ms" to 12.4,
                        "over_budget" to false),
                    mapOf("route" to "GET /api/stats", "avg_ms" to 640.0,
                        "over_budget" to true)
                )
            )
        ))
        assertEquals(485L, summary.liveFiles)
        assertEquals(1, summary.overBudgetCount)
        val text = summary.formatLines().joinToString("\n")
        assertTrue(text.contains("Servidor 1.16.0"))
        assertTrue(text, text.contains("tarda más de lo deseado"))
        assertFalse(text.contains("/api/"))
    }
}

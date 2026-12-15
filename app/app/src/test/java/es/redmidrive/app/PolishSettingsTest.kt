package es.redmidrive.app

import es.redmidrive.app.c3.ScheduleLogic
import es.redmidrive.app.experience.ExperienceLogic
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.reliability.ReliabilityLogic
import es.redmidrive.app.settings.DiagnosticsSummary
import es.redmidrive.app.settings.NotesLogic
import es.redmidrive.app.settings.PlatformSummary
import es.redmidrive.app.settings.SectionLoad
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pulido Ajustes: auto-carga sin «Ver estado», sin texto crudo
 * (rutas API/running/bytes/verificado=/lat-lon) y ES/EN completos
 * vía I18n en Plataforma/Diagnóstico/Fiabilidad/C2/C3/Notas.
 */
class PolishSettingsTest {

    @After fun restoreLocale() {
        I18n.current = "es"
    }

    @Test fun sectionLoadAutoRetryAndNoRepeat() {
        val load = SectionLoad()
        assertFalse(load.shouldAutoLoad(expanded = false))
        assertTrue(load.shouldAutoLoad(expanded = true))
        assertTrue(load.begin())
        assertFalse(load.begin(force = true))
        load.finish(success = false)
        // Fallo: el siguiente despliegue reintenta solo.
        assertTrue(load.shouldAutoLoad(expanded = true))
        assertTrue(load.begin())
        load.finish(success = true)
        // Éxito: plegar/desplegar no recarga; Actualizar sí.
        assertFalse(load.shouldAutoLoad(expanded = true))
        assertFalse(load.begin())
        assertTrue(load.begin(force = true))
        load.finish(success = true)
    }

    @Test fun i18nKeysHaveSameEsAndEn() {
        assertEquals(
            I18n.STRINGS.getValue("es").keys,
            I18n.STRINGS.getValue("en").keys)
    }

    private fun platform() = PlatformSummary.fromMaps(
        mapOf(
            "server_version" to "1.35.2", "adapter" to "termux",
            "profile_source" to "auto",
            "configured_quota_bytes" to 27L * 1073741824,
            "recommended_quota_bytes" to 20L * 1073741824,
            "profile" to mapOf(
                "name" to "low", "max_concurrent_requests" to 12,
                "max_parallel_uploads" to 2,
                "idle_stop_seconds" to 300,
                "service_memory_mb" to 128, "budget_ram_mb" to 220,
                "budget_battery" to "sin trabajo en segundo plano"),
            "contracts" to mapOf("api_version" to "v1")),
        mapOf(
            "isolation" to "directorio/puerto por servicio",
            "network" to "loopback tras proxy autenticado",
            "services" to listOf(
                mapOf(
                    "id" to "notas", "name" to "Notas (ejemplo)",
                    "description" to "Servicio ligero de ejemplo",
                    "status" to "running", "healthy" to true,
                    "on_demand" to true, "autostart" to false,
                    "effective_idle_stop_seconds" to 300,
                    "effective_memory_mb" to 128,
                    "effective_max_concurrency" to 2,
                    "proxy_path" to "/svc/notas/",
                    "installed" to true, "enabled" to true,
                    "available_version" to "1.1.0",
                    "category" to "productividad",
                    "permissions" to listOf("data:own"),
                    "quota_mb" to 64, "data_bytes" to 2048,
                    "hash_verified" to true,
                    "last_error" to "boom /svc/notas 500"))))

    @Test fun platformTextHasNoRawTokensInEsOrEn() {
        for (locale in listOf("es", "en")) {
            I18n.current = locale
            val text = platform().formatLines().joinToString("\n")
            for (raw in listOf(
                "/svc/", "/api/", "bytes",
                "data:own", "termux", "loopback", "boom",
                "hash", "productividad", "ejemplo")) {
                assertFalse("$locale: $raw en\n$text",
                    text.contains(raw, ignoreCase = true))
            }
        }
        I18n.current = "en"
        val en = platform().formatLines().joinToString("\n")
        assertTrue(en, en.contains("installed and running"))
        assertTrue(en, en.contains("Notes"))
        assertFalse(en, I18n.hasSpanishResidual(en))
    }

    @Test fun diagnosticsTextHasNoRawTokensInEsOrEn() {
        val summary = DiagnosticsSummary.fromMap(mapOf(
            "server_version" to "1.35.2", "schema_version" to 10L,
            "catalog" to mapOf(
                "live_files" to 10L, "trashed_files" to 1L,
                "folders" to 2L, "albums" to 3L),
            "metrics" to mapOf(
                "requests" to 100L, "errors" to 1L,
                "response_bytes" to 204800L, "error_rate" to 0.01,
                "throughput" to mapOf(
                    "requests_per_minute" to 5.0),
                "routes" to listOf(mapOf(
                    "route" to "GET /api/search", "avg_ms" to 40.0,
                    "p95_ms" to 90.0, "over_budget" to true))),
            "pipeline" to mapOf(
                "http_keep_alive" to true,
                "incremental_hash_uploads" to 1L,
                "max_chunk_bytes" to 1048576L,
                "derivatives" to mapOf(
                    "pending" to 2L, "processed" to 7L,
                    "avg_ms" to 30.0, "dropped" to 0L)),
            "health" to mapOf(
                "disk_free_bytes" to 30_000_000_000L,
                "disk_total_bytes" to 64_000_000_000L,
                "quota_bytes" to 29_000_000_000L,
                "db_bytes" to 5_000_000L, "wal_bytes" to 100_000L,
                "battery" to mapOf(
                    "percent" to 80L, "charging" to true)),
            "analysis" to mapOf(
                "fts5" to true,
                "kinds" to mapOf(
                    "phash" to mapOf("done" to 10L),
                    "ocr" to mapOf("done" to 3L),
                    "labels" to mapOf("done" to 1L)))))
        for (locale in listOf("es", "en")) {
            I18n.current = locale
            val text = summary.formatLines().joinToString("\n")
            for (raw in listOf(
                "/api/", "bytes", "FTS5", "WAL", "keep-alive",
                "schema", "p95", "SQLite", "pHash", "OCR")) {
                assertFalse("$locale: $raw en\n$text",
                    text.contains(raw, ignoreCase = true))
            }
            assertTrue(text, text.contains("90 ms"))
        }
    }

    @Test fun reliabilityTextHasNoRawTokensInEsOrEn() {
        val data = mapOf<String, Any?>(
            "external_copy" to mapOf(
                "first_copy_pending" to true,
                "unbacked_bytes" to 5000L),
            "integrity" to mapOf(
                "last_run" to mapOf(
                    "mode" to "sample", "status" to "running",
                    "checked_objects" to 64L)),
            "health" to mapOf(
                "battery" to mapOf("percent" to 70L),
                "thermal" to mapOf("hottest_c" to 36.5),
                "storage" to mapOf("disk_free_bytes" to 999999L)),
            "expansion" to mapOf("volumes" to listOf(mapOf(
                "label" to "SD", "free_bytes" to 123456L))))
        for (locale in listOf("es", "en")) {
            I18n.current = locale
            val text = ReliabilityLogic.statusText(data) + "\n" +
                ReliabilityLogic.rehearsalText(mapOf(
                    "verified" to true, "files" to 3L,
                    "objects_verified" to 3L, "would_create" to 0L,
                    "next_step" to "raw step")) + "\n" +
                ScheduleLogic.statusText(true, 7, 4, 2)
            for (raw in listOf(
                "bytes", "verificado=",
                "verified=", "raw step")) {
                assertFalse("$locale: $raw en\n$text",
                    text.contains(raw, ignoreCase = true))
            }
        }
        I18n.current = "en"
        assertTrue(
            ReliabilityLogic.statusText(data)
                .contains("Without an external backup"))
    }

    @Test fun notesKeepFullTextAndDates() {
        val longText = "x".repeat(5000)
        val notes = NotesLogic.parseNotes(mapOf("notes" to listOf(
            mapOf(
                "id" to 1, "text" to longText,
                "created_at" to 1_700_000_000L,
                "updated_at" to 1_700_100_000_000L),
            mapOf(
                "id" to 2, "text" to "corta",
                "created_at" to 1_700_200_000L))))
        assertEquals("corta", notes[0].text)
        assertEquals(longText, notes[1].text)
        assertTrue(notes[1].edited)
        assertTrue(
            NotesLogic.dateLabel(notes[1]).startsWith("Editada"))
        I18n.current = "en"
        assertTrue(
            NotesLogic.dateLabel(notes[0]).startsWith("Created"))
    }

    @Test fun serviceStateLabelIsHuman() {
        I18n.current = "en"
        assertEquals(
            "installed and running",
            ExperienceLogic.humanStateLabel("running"))
        assertEquals("", ExperienceLogic.humanStateLabel("weird_code"))
        I18n.current = "es"
        assertEquals(
            "instalado y parado",
            ExperienceLogic.humanStateLabel("stopped"))
    }
}

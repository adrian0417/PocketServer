package es.redmidrive.app

import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.SensorsLogic
import es.redmidrive.app.settings.SettingsScaffoldLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresión captura Adrian v1.47.5 (Settings English mezclado) y
 * Sensores localizable (v1.47.6).
 */
class I18nSettingsSensorsTest {
    private fun en(text: String) = I18n.translateUiText(text, "en")

    @Test
    fun screenshotStringsTranslateWhole() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = (1..5).map { "DCIM/c$it" }.toSet(),
            excludedFolders = (1..20).map { "DCIM/x$it" }.toSet()
        )
        assertEquals(
            "Only selected · 5 active folder(s) · 20 excluded",
            en(FolderFilterScaffoldLogic.headerSummary(config)))
        assertEquals(
            "Formats of images…", en("Formatos de imágenes…"))
        assertEquals(
            "Formats of videos…", en("Formatos de vídeos…"))
        assertEquals(
            "Formats of documents (2 excluded)…",
            en("Formatos de documentos (2 excluidos)…"))
        assertEquals(
            "Allowed formats: Images",
            en("Formatos permitidos: Imágenes"))
    }

    @Test
    fun folderSummaryVariantsAndConfigSummaryTranslate() {
        val cases = mapOf(
            "Solo elegidas · ninguna carpeta activa" to
                "Only selected · no active folders",
            "Todas excepto… · sin carpetas excluidas" to
                "All except… · no excluded folders",
            "Todas excepto… · 3 excluida(s) · 1 incluida(s) puntual(es)" to
                "All except… · 3 excluded · 1 one-off included",
            "Carpetas: 5 carpeta(s) elegida(s). Categorías: " +
                "imágenes, vídeos, audio. Formatos: " +
                "sin formatos excluidos." to
                "Folders: 5 selected folder(s). Categories: " +
                "images, videos, audio. Formats: " +
                "no excluded formats.",
            "Histórico: no incluido (solo archivos nuevos)." to
                "Historical: not included (new files only)."
        )
        for ((es, expected) in cases) {
            assertEquals(es, expected, en(es))
            assertFalse(es, I18n.hasSpanishResidual(en(es)))
        }
        // Idempotente y rápido (anti-ANR): repetidos desde caché.
        val start = System.nanoTime()
        repeat(200) {
            en("Solo elegidas · 5 carpeta(s) activa(s) · 20 excluida(s)")
            en("Formatos de imágenes…")
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
    }

    @Test
    fun sensorsLinesFromRealPayloadAndNulls() {
        val lines = SensorsLogic.formatLines(mapOf(
            "battery" to mapOf(
                "percent" to 85, "status" to "Charging",
                "temperature_c" to 31.5),
            "thermal" to listOf(
                mapOf("zone" to "thermal_zone0",
                    "temperature_c" to 40.0)),
            "memory" to mapOf(
                "total_bytes" to 4_294_967_296L,
                "available_bytes" to 2_147_483_648L),
            "disk" to mapOf(
                "free_bytes" to 26_000_000_000L,
                "total_bytes" to 64_000_000_000L),
            "uptime_seconds" to 190_800.0,
            "load_average" to listOf(0.5, 0.4, 0.3),
            "cpu_count" to 8
        ))
        assertEquals("Batería: 85 % · cargando", lines[0])
        assertTrue(lines[1].startsWith("Temperatura: 31"))
        assertTrue(lines[2].contains("libres de"))
        assertEquals("Wi-Fi: no lo expone el servidor", lines[4])
        assertEquals("Tiempo encendido: 2 d 5 h", lines[5])
        // English sin mezcla.
        for (line in lines) {
            assertFalse(line, I18n.hasSpanishResidual(en(line)))
        }
        assertEquals("Battery: 85 % · charging", en(lines[0]))
        assertEquals("Wi-Fi: not exposed by the server", en(lines[4]))

        val nulls = SensorsLogic.formatLines(emptyMap())
        assertTrue(nulls[0].contains("no consta"))
        assertTrue(nulls[1].contains("no consta"))
        assertEquals("Tiempo encendido: no consta", nulls[5])
        for (line in nulls) {
            assertFalse(line, I18n.hasSpanishResidual(en(line)))
        }
    }

    /**
     * Regresión v1.47.6: la tarjeta cargaba (200 en servidor) pero
     * quedaba fuera de pantalla al final de Servicios. Ahora es
     * pantalla dedicada propia, visible al abrir, y el error nunca
     * vuelca JSON crudo.
     */
    @Test
    fun sensorsDedicatedScreenAndErrorNeverJson() {
        assertEquals("sensores", SensorsLogic.SCREEN_ID)
        val jsonError = SensorsLogic.errorText(
            "{\"error\": \"boom\", \"battery\": {\"percent\": 1}}")
        assertFalse(jsonError.contains('{'))
        assertTrue(jsonError.contains("error de red"))
        assertFalse(I18n.hasSpanishResidual(en(jsonError)))
        val longError = SensorsLogic.errorText("x".repeat(300))
        assertFalse(longError.contains("xxx"))
        assertEquals(
            "Live status of the server phone.",
            en("Estado del móvil servidor en tiempo real."))
        assertEquals("Back", en("Volver"))
        assertEquals("Refresh sensors", en("Actualizar sensores"))
    }

    @Test
    fun sensorsFindableInSettingsSearchBothLanguages() {
        val services = SettingsScaffoldLogic.Section.SERVICES
        for (query in listOf(
            "sensores", "sensors", "batería", "battery",
            "temperatura", "temperature", "wifi", "uptime"
        )) {
            assertTrue(query,
                SettingsScaffoldLogic.matches(services, "", query))
        }
    }
}

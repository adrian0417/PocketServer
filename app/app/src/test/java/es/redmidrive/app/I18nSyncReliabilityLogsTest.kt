package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.reliability.ReliabilityLogic
import es.redmidrive.app.settings.SensorsLogic
import es.redmidrive.app.settings.SettingsScaffoldLogic
import es.redmidrive.app.sync.DiscoveryAttempt
import es.redmidrive.app.sync.DiscoveryDiagnostic
import es.redmidrive.app.sync.DiscoveryMethod
import es.redmidrive.app.sync.SyncDiagnostic
import es.redmidrive.app.sync.SyncTrigger
import es.redmidrive.app.sync.ReliabilityLogic as SyncReliabilityLogic

/**
 * Bloque i18n v1.54: English sin mezcla en Sync (botón de espacio
 * liberable), Reliability completo y logs visibles (actividad,
 * CrashLog, diagnósticos de descubrimiento/sync). Los nombres de
 * archivo y datos del usuario quedan intactos.
 */
class I18nSyncReliabilityLogsTest {

    private fun en(text: String) = I18n.translateUiText(text, "en")
    private fun es(text: String) = I18n.translateUiText(text, "es")

    /** Residual fuera de «nombres» y nombres de archivo. */
    private fun residual(text: String): Boolean {
        val clean = text.replace(Regex("«[^»]*»"), "«»")
            .replace(
                Regex(
                    """(?i)[^\s/\\]+\.(jpe?g|png|webp|mp4|mp3|pdf|zip|tar|gz|txt|apk)"""),
                "file")
        return I18n.hasSpanishResidual(clean)
    }

    private fun assertEn(esText: String, vararg fragments: String) {
        val translated = en(esText)
        for (fragment in fragments) {
            assertTrue("$esText -> $translated", fragment in translated)
        }
        assertFalse("$esText -> $translated", residual(translated))
        assertEquals(esText, es(esText))
    }

    @Test
    fun freeSpaceButtonAndComposed() {
        // Botón principal de Sync (antes quedaba en español).
        assertEquals("Scan freeable space", en("Escanear espacio liberable"))
        assertEn(
            "Por tipo: Imagen 12 (1,5 GB), Vídeo 3 (2,0 GB)\n" +
                "Por fecha: Últimos 30 días 4 (1,0 GB), " +
                "Más de 1 año 11 (2,5 GB)",
            "By type:", "Image", "Video",
            "By date:", "Last 30 days", "Over 1 year")
        assertEn(
            "Con copia externa confirmada: 3 · 1,5 GB · " +
                "Sin ella: 3 · 2,0 GB",
            "With confirmed external backup:", "Without it:")
        assertEn(
            "Entiendo el resumen y que la copia que queda es la " +
                "de NestStore, sin backup externo en parte de la " +
                "selección.",
            "I understand the summary", "with no external backup")
        assertEn("Seleccionar carpeta DCIM", "Select folder DCIM")
        assertEn("Seleccionar foto.jpg", "Select foto.jpg")
        assertEn(
            "Calculando SHA-256 de foto.jpg… (3/10)",
            "Calculating SHA-256 of foto.jpg")
    }

    @Test
    fun reliabilityUiTextsAndAnchors() {
        assertEn(
            "Fiabilidad: integridad y copia externa",
            "Reliability: integrity and external backup")
        assertEn(
            "Integridad ahora (muestra acotada)",
            "Integrity now (bounded sample)")
        assertEn(
            "No hay paquete listo para ensayar: prepáralo en " +
                "Copias y pulsa «Actualizar».",
            "No ready package to rehearse")
        // Etiquetas accesibles completas (contentDescription vía tr).
        assertFalse(residual(en(
            SettingsScaffoldLogic.RELIABILITY_ANCHOR_LABEL)))
        assertFalse(residual(en(SensorsLogic.ANCHOR_LABEL)))
        assertTrue(en(SensorsLogic.ANCHOR_LABEL)
            .startsWith("Sensors."))
        assertTrue(en(SettingsScaffoldLogic.RELIABILITY_ANCHOR_LABEL)
            .startsWith("Reliability:"))
    }

    @Test
    fun reliabilityStatusTranslatesKnownAlerts() {
        val payload = mapOf<String, Any?>(
            "external_copy" to mapOf(
                "first_copy_pending" to true,
                "unbacked_bytes" to 1_500_000_000L),
            "integrity" to mapOf<String, Any?>(),
            "health" to mapOf(
                "battery" to mapOf("percent" to 20),
                "thermal" to mapOf("hottest_c" to 56.0),
                "storage" to mapOf("disk_free_bytes" to 35_000_000_000L)),
            "alerts" to listOf(mapOf(
                "level" to "warning",
                "message" to "Batería al 20% sin cargar")),
            "recommendations" to listOf(mapOf(
                "text" to "Enchufa el móvil servidor; las " +
                    "comprobaciones pesadas se aplazan solas.")),
            "expansion" to mapOf("volumes" to emptyList<Any>())
        )
        val previous = I18n.current
        try {
            I18n.current = "en"
            val text = ReliabilityLogic.statusText(payload)
            assertTrue(text, "Battery at 20% not charging" in text)
            assertTrue(text, "Plug in the server phone" in text)
            assertFalse(text, residual(text))
            I18n.current = "es"
            val esText = ReliabilityLogic.statusText(payload)
            assertTrue(esText, "Batería al 20% sin cargar" in esText)
            assertTrue(esText, "Enchufa el móvil servidor" in esText)
        } finally {
            I18n.current = previous
        }
    }

    @Test
    fun syncReliabilityLocalizedAtDisplay() {
        val previous = I18n.current
        try {
            I18n.current = "en"
            val diagnostic = DiscoveryDiagnostic(
                atMs = 1_700_000_000_000,
                isTest = true,
                found = true,
                method = DiscoveryMethod.BROADCAST,
                url = "http://192.168.1.84:8080",
                durationMs = 1_250,
                attempts = listOf(
                    DiscoveryAttempt(
                        DiscoveryMethod.MDNS, 0, 1, 5_000,
                        "sin candidatos"),
                    DiscoveryAttempt(
                        DiscoveryMethod.BROADCAST, 1, 0, 420,
                        "encontrado")
                ),
                message = "NestStore encontrado por broadcast LAN."
            )
            val summary = diagnostic.summary()
            assertTrue(summary, "found by" in summary)
            assertTrue(summary, "no candidates" in summary)
            assertTrue(summary, "192.168.1.84" in summary)
            assertFalse(summary, residual(summary))

            val line = SyncDiagnostic(
                atMs = 1_700_000_000_000,
                trigger = SyncTrigger.MANUAL,
                result = "correcta",
                summary = "3 subidos, 2 ya existían, 1 sin cambios, " +
                    "0 con error."
            ).line()
            assertTrue(line, "manual" in line.lowercase())
            assertFalse(line, residual(line))

            val blockers = SyncReliabilityLogic.blockers(
                SyncReliabilityLogic.ConstraintSnapshot(
                    autoSync = true,
                    hasCredential = true,
                    hasPhotoPermission = true,
                    unmeteredNetwork = false,
                    batteryLow = true,
                    ignoringBatteryOptimization = false))
            assertEquals(3, blockers.size)
            blockers.forEach { assertFalse(it, residual(it)) }
            assertEquals("queued",
                SyncReliabilityLogic.workStateLabel("ENQUEUED"))
            val next = SyncReliabilityLogic.nextAttemptText(
                1_700_000_600_000, 1_700_000_000_000)
            assertTrue(next.orEmpty(), "next attempt" in next.orEmpty())

            // En español la salida es la de siempre.
            I18n.current = "es"
            assertTrue(diagnostic.summary()
                .contains("prueba sin última URL"))
            assertEquals("en cola",
                SyncReliabilityLogic.workStateLabel("ENQUEUED"))
        } finally {
            I18n.current = previous
        }
    }

    @Test
    fun activityLogKeepsFileNames() {
        val uploaded = ActivityItem(
            id = 1, event = "upload", targetType = "file",
            targetId = "x", targetName = "foto-playa.jpg",
            itemCount = 3, createdAtSec = 0)
        assertEn(uploaded.label, "Uploaded: foto-playa.jpg", "3 files")
        val trashed = ActivityItem(
            id = 2, event = "trash", targetType = "album",
            targetId = "y", targetName = "Vacaciones",
            itemCount = null, createdAtSec = 0)
        assertEn(trashed.label, "Moved to trash: Vacaciones")
        val bulk = ActivityItem(
            id = 3, event = "bulk_trash", targetType = null,
            targetId = null, targetName = null,
            itemCount = 12, createdAtSec = 0)
        assertEn(bulk.label, "Everything to trash", "12 files")
    }

    @Test
    fun crashLogSummaryLocalizesLabelsOnly() {
        val raw = "Fecha: 2026-03-12 10:30:00\n" +
            "Dónde: escaneo liberar espacio\n" +
            "Error: java.lang.IllegalStateException: foto.jpg\n" +
            "\tat es.redmidrive.app.MainActivity.onCreate(MainActivity.kt:1)"
        val previous = I18n.current
        try {
            I18n.current = "en"
            val localized = CrashLog.localizeSummary(raw)
            assertTrue(localized, localized.startsWith("Date: "))
            assertTrue(localized, "Where: " in localized)
            // Mensaje y traza crudos intactos.
            assertTrue(localized,
                "Error: java.lang.IllegalStateException: foto.jpg"
                    in localized)
            assertTrue(localized, "MainActivity.onCreate" in localized)
            I18n.current = "es"
            assertEquals(raw, CrashLog.localizeSummary(raw))
        } finally {
            I18n.current = previous
        }
    }

    @Test
    fun voiceAssistantSensorsDynamic() {
        assertEn(
            "Hablando en el móvil servidor · 2 en cola",
            "Speaking on the server phone", "2 queued")
        assertEn(
            "Listo para hablar por el altavoz del servidor · " +
                "volumen 80 de 100",
            "Ready to speak", "volume 80 of 100")
        assertEn("Respuesta en 3 segundos", "Answer in 3 seconds")
        assertEn(
            "No se pudieron leer los sensores: error de red. " +
                "Comprueba que estás en casa (Wi-Fi) y pulsa " +
                "«Ver sensores» para reintentar.",
            "Could not read the sensors", "network error")
        assertEn(
            "Memoria RAM: 1,5 GiB libres de 4,0 GiB",
            "RAM:", "free of")
    }

    @Test
    fun backupsGalleryMainComposed() {
        assertEn(
            "Se leyó el estado, pero no la lista de paquetes: " +
                "error de red",
            "package list", "network error")
        assertEn(
            "Descarga verificada en este teléfono: copia.zip " +
                "(12/03/2026 10:30), SHA-256 abc123… correcto.",
            "Verified download on this phone: copia.zip")
        assertEn(
            "Histórico incluido: fotos, vídeos (por tandas; " +
                "puedes pausarlo abajo).",
            "Historical included: photos, videos")
        assertEn(
            "Fiabilidad, integridad y copia externa · caché " +
                "offline activada · copias y papelera",
            "Reliability, integrity and external backup")
        assertEn(
            "Álbum «Vacaciones» · 3 archivos · Viaje",
            "Album «Vacaciones»", "3 files")
        assertEn(
            "Conservar: 2 · A papelera: 1 (1,5 GB lógicos)",
            "Keep: 2", "To trash: 1")
        assertEn(
            "12 archivos · 1,5 GB físicos de 27 GB de cuota (5 %)",
            "12 files", "physical", "quota")
    }
}

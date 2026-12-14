package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.sync.DiscoveryAttempt
import es.redmidrive.app.sync.DiscoveryDiagnostic
import es.redmidrive.app.sync.DiscoveryMethod
import es.redmidrive.app.sync.ReliabilityLogic
import es.redmidrive.app.sync.SyncDiagnostic
import es.redmidrive.app.sync.SyncTrigger

class ReliabilityTest {

    @Test
    fun `diagnostico descubrimiento ida y vuelta sin secretos`() {
        val diagnostic = DiscoveryDiagnostic(
            atMs = 1_700_000_000_000,
            isTest = true,
            found = true,
            method = DiscoveryMethod.BROADCAST,
            url = "http://192.168.1.84:8080",
            durationMs = 1_250,
            attempts = listOf(
                DiscoveryAttempt(
                    DiscoveryMethod.MDNS, 0, 1, 5_000, "sin candidatos"
                ),
                DiscoveryAttempt(
                    DiscoveryMethod.BROADCAST, 1, 0, 420, "encontrado"
                )
            ),
            message = "NestStore encontrado por broadcast LAN."
        )
        val decoded = DiscoveryDiagnostic.decode(diagnostic.encode())
        assertEquals(diagnostic, decoded)
        assertTrue(decoded!!.summary().contains("prueba sin última URL"))
        assertTrue(decoded.summary().contains("mDNS: sin candidatos"))
        assertFalse(decoded.encode().contains("Bearer"))
    }

    @Test
    fun `diagnostico fallido conserva metodos y fallos`() {
        val diagnostic = DiscoveryDiagnostic(
            atMs = 1_700_000_000_000,
            isTest = true,
            found = false,
            method = null,
            url = null,
            durationMs = 18_000,
            attempts = listOf(
                DiscoveryAttempt(DiscoveryMethod.MDNS, 0, 1, 5_000, "sin candidatos"),
                DiscoveryAttempt(DiscoveryMethod.BROADCAST, 0, 1, 2_500, "sin candidatos"),
                DiscoveryAttempt(DiscoveryMethod.SCAN, 0, 1, 9_000, "sin candidatos")
            ),
            message = "No se encontró el servidor."
        )
        val decoded = DiscoveryDiagnostic.decode(diagnostic.encode())!!
        assertFalse(decoded.found)
        assertEquals(3, decoded.attempts.size)
        assertTrue(decoded.summary().contains("escaneo LAN"))
    }

    @Test
    fun `diagnosticos sync distinguen automatica y manual y se acotan`() {
        val items = (1..12).map {
            SyncDiagnostic(
                atMs = it.toLong(),
                trigger = if (it % 2 == 0) {
                    SyncTrigger.MEDIA_CHANGE
                } else {
                    SyncTrigger.MANUAL
                },
                result = "correcta",
                summary = "$it subidos."
            )
        }
        val decoded = SyncDiagnostic.decodeAll(SyncDiagnostic.encodeAll(items))
        assertEquals(SyncDiagnostic.MAX_SYNC_DIAGNOSTICS, decoded.size)
        assertTrue(decoded.first { it.trigger == SyncTrigger.MEDIA_CHANGE }
            .trigger.automatic)
        assertFalse(decoded.first { it.trigger == SyncTrigger.MANUAL }
            .trigger.automatic)
    }

    @Test
    fun `debounce media store evita rafagas pero no pierde fotos posteriores`() {
        val now = 100_000L
        assertTrue(ReliabilityLogic.shouldEnqueueContentSync(0, now))
        assertFalse(ReliabilityLogic.shouldEnqueueContentSync(now - 1_000, now))
        assertFalse(ReliabilityLogic.shouldEnqueueContentSync(
            now - ReliabilityLogic.CONTENT_DEBOUNCE_MS + 1, now
        ))
        assertTrue(ReliabilityLogic.shouldEnqueueContentSync(
            now - ReliabilityLogic.CONTENT_DEBOUNCE_MS, now
        ))
    }

    @Test
    fun `bloqueos explican restricciones actuales`() {
        val blockers = ReliabilityLogic.blockers(
            ReliabilityLogic.ConstraintSnapshot(
                autoSync = true,
                hasCredential = true,
                hasPhotoPermission = true,
                unmeteredNetwork = false,
                batteryLow = true,
                ignoringBatteryOptimization = false
            )
        )
        assertEquals(3, blockers.size)
        assertTrue(blockers.any { "red no medida" in it })
        assertTrue(blockers.any { "batería baja" in it })
        assertTrue(blockers.any { "optimización de batería" in it })
        assertTrue(ReliabilityLogic.blockers(
            ReliabilityLogic.ConstraintSnapshot(
                autoSync = true,
                hasCredential = true,
                hasPhotoPermission = true,
                unmeteredNetwork = true,
                batteryLow = false,
                ignoringBatteryOptimization = true
            )
        ).isEmpty())
    }

    @Test
    fun `proximo intento workmanager es honesto si no se conoce`() {
        assertNull(ReliabilityLogic.nextAttemptText(0, 1_000))
        assertTrue(
            ReliabilityLogic.nextAttemptText(61_000, 1_000)!!
                .contains("en cuanto Android")
        )
        assertTrue(
            ReliabilityLogic.nextAttemptText(31 * 60_000, 1_000)!!
                .contains("30 min")
        )
        assertEquals("en cola", ReliabilityLogic.workStateLabel("ENQUEUED"))
    }

    @Test
    fun `diagnostico detallado con URL sobrevive a la persistencia`() {
        val diagnostic = DiscoveryDiagnostic(
            atMs = 1_700_000_000_000,
            isTest = false,
            found = false,
            method = DiscoveryMethod.LAST_URL,
            url = "http://192.168.1.84:8080",
            durationMs = 10_500,
            attempts = listOf(
                DiscoveryAttempt(
                    DiscoveryMethod.LAST_URL, 1, 1, 10_500,
                    "timeout /health en http://192.168.1.84:8080 tras 8000 ms (2 intentos)"
                ),
                DiscoveryAttempt(
                    DiscoveryMethod.BROADCAST, 1, 1, 400,
                    "servicio rechazado en http://192.168.1.90:8080: declara 'otra' (esperado neststore o redmi-drive)"
                )
            ),
            message = "No se encontró NestStore."
        )
        val decoded = DiscoveryDiagnostic.decode(diagnostic.encode())!!
        assertEquals(2, decoded.attempts.size)
        assertTrue(decoded.summary().contains("timeout /health"))
        assertTrue(decoded.summary().contains("servicio rechazado"))
        assertTrue(decoded.summary().contains("192.168.1.84"))
    }
}

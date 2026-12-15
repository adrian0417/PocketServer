package es.redmidrive.app

import es.redmidrive.app.reliability.ReliabilityLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Bloque 4 fase 3 (v1.36.0): evidencia y estado de fiabilidad. */
class ReliabilityBlock4Test {
    private val sha = "a".repeat(64)

    @Test
    fun evidenceRequiresTypeShaSizeAndAck() {
        val ev = ReliabilityLogic.evidence(
            "verified_download", sha, 1234L, "disco/USB casa")
        assertEquals("verified_download", ev["type"])
        assertEquals(sha, ev["sha256"])
        assertEquals(1234L, ev["size"])
        assertEquals(true, ev["external_copy_ack"])
        // La etiqueta nunca es una ruta.
        assertEquals("disco USB casa", ev["destination_label"])
        for (bad in listOf(
            { ReliabilityLogic.evidence("inventado", sha, 1L, "x") },
            { ReliabilityLogic.evidence(
                "manual_external", "corto", 1L, "x") },
            { ReliabilityLogic.evidence(
                "manual_external", sha, 0L, "x") }
        )) {
            try {
                bad()
                fail("debió rechazar la evidencia")
            } catch (expected: IllegalArgumentException) {
                // ok
            }
        }
    }

    @Test
    fun statusTextIsHonestAboutUnknownsAndFirstCopy() {
        val text = ReliabilityLogic.statusText(mapOf(
            "external_copy" to mapOf(
                "first_copy_pending" to true,
                "unbacked_bytes" to 500L,
                "snoozed_until" to 123L),
            "integrity" to mapOf(
                "due" to true,
                "last_run" to mapOf(
                    "mode" to "sample", "status" to "ok",
                    "checked_objects" to 64L)),
            "health" to mapOf(
                "battery" to mapOf("percent" to null),
                "thermal" to mapOf("hottest_c" to null),
                "storage" to mapOf("disk_free_bytes" to 999L)),
            "alerts" to listOf(mapOf(
                "level" to "warning", "message" to "cuota alta")),
            "recommendations" to listOf(mapOf(
                "text" to "Prepara copia externa.")),
            "expansion" to mapOf("volumes" to emptyList<Any>())
        ))
        assertTrue(text.contains("sin forzar"))
        assertTrue(text.contains("aplazado"))
        assertTrue(text.contains("Batería: no consta"))
        assertTrue(text.contains("Temperatura: no consta"))
        assertTrue(text.contains("cuota alta"))
        assertTrue(text, text.contains("Sin tarjetas ni discos"))
    }

    @Test
    fun publicationTextBlockE() {
        val text = ReliabilityLogic.statusText(mapOf(
            "external_copy" to mapOf("first_copy_pending" to true),
            "publication" to mapOf("license" to mapOf(
                "spdx" to "Apache-2.0")),
            "expansion" to mapOf("volumes" to emptyList<Any>())))
        assertTrue(text, text.contains("nada se ha subido fuera"))
        assertTrue(text, text.contains("licencia Apache-2.0"))
        assertFalse(text.contains("keystore"))
    }

    @Test
    fun integrityAndRehearsalTextsStateNoDeletion() {
        val integrity = ReliabilityLogic.integrityText(mapOf(
            "mode" to "full", "status" to "problems",
            "checked_objects" to 10L, "referenced_objects" to 10L,
            "missing_count" to 1L, "corrupt_count" to 0L,
            "db_ok" to true))
        assertTrue(integrity, integrity.contains("no se ha borrado"))
        val rehearsal = ReliabilityLogic.rehearsalText(mapOf(
            "verified" to true, "files" to 3L,
            "objects_verified" to 3L, "would_create" to 0L,
            "next_step" to "Restaurar en destino vacío."))
        assertTrue(rehearsal.contains("tus datos intactos"))
    }
}

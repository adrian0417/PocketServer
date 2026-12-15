package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.c3.BackupCryptoLogic
import es.redmidrive.app.c3.DeviceProfileLogic
import es.redmidrive.app.c3.ScheduleLogic

/** Bloque C3 (v1.27.0): lógica pura de copia cifrada/programada,
 *  multi-dispositivo y personas desactivadas. */
class C3Test {
    @Test fun passphraseValidation() {
        assertNotNull(BackupCryptoLogic.passphraseError("corta"))
        assertNull(BackupCryptoLogic.passphraseError("frase-larga-ok"))
        assertNotNull(BackupCryptoLogic.confirmError(
            "frase-larga-ok", "otra-frase-larga"))
        assertNull(BackupCryptoLogic.confirmError(
            "frase-larga-ok", "frase-larga-ok"))
    }

    @Test fun scheduleReminder() {
        assertTrue(ScheduleLogic.reminder(3, 3, false, 0))
        assertFalse(ScheduleLogic.reminder(2, 3, false, 5))
        assertTrue(ScheduleLogic.reminder(null, 3, true, 1))
        assertFalse(ScheduleLogic.reminder(null, 3, true, 0))
        val text = ScheduleLogic.statusText(true, 7, 4, 2)
        assertTrue(text.contains("no es copia externa"))
    }

    @Test fun deviceProfileSummary() {
        val summary = DeviceProfileLogic.filterSummary(
            "only_selected", 2, listOf("image", "video"), true)
        assertEquals("only_selected", summary["mode"])
        assertEquals(2, summary["folder_count"])
        val line = DeviceProfileLogic.deviceLine(
            "Tablet", "active", 12, "Viajes")
        assertTrue(line.contains("destino: Viajes"))
        assertTrue(DeviceProfileLogic.deviceLine(
            "Viejo", "revoked", 0, null).contains("revocado"))
    }

    @Test fun profileLineIsHumanAndLocalized() {
        val line = DeviceProfileLogic.profileLine(
            mapOf(
                "mode" to "only_selected", "folder_count" to 2,
                "categories" to listOf("image", "video"),
                "auto_upload" to true),
            "Viajes")
        assertTrue(line, line.contains("solo lo elegido"))
        assertTrue(line, line.contains("destino: Viajes"))
        assertFalse(line.contains("only_selected"))
        assertFalse(line.contains("{"))
    }
}

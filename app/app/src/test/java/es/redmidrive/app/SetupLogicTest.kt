package es.redmidrive.app

import org.junit.Assert.*
import org.junit.Test

class SetupLogicTest {
    private fun ok(text: String): SetupLogic.PairingLink {
        val result = SetupLogic.parsePairingText(text)
        assertTrue(result is SetupLogic.ParseResult.Ok)
        return (result as SetupLogic.ParseResult.Ok).link
    }

    @Test fun parsesNestStorePairingLink() {
        val link = ok(
            "neststore://pair?v=1&server_id=abc-123" +
                "&url=http%3A%2F%2F192.168.1.2%3A8080" +
                "&version=1.23.0&profile=low")
        assertEquals("abc-123", link.serverId)
        assertEquals("http://192.168.1.2:8080", link.url)
        assertFalse(link.legacyScheme)
    }

    @Test fun parsesLegacyPairingLink() {
        val link = ok(
            "redmidrive://pair?server_id=x&url=http://10.0.0.2:8080")
        assertTrue(link.legacyScheme)
        assertEquals("x", link.serverId)
    }

    @Test fun rejectsSecretInPairingText() {
        val result = SetupLogic.parsePairingText(
            "neststore://pair?server_id=x&url=http://h:8080" +
                "&passphrase=secreto")
        assertTrue(result is SetupLogic.ParseResult.Error)
    }

    @Test fun rejectsGarbageAndMissingFields() {
        assertTrue(SetupLogic.parsePairingText("hola")
            is SetupLogic.ParseResult.Error)
        assertTrue(SetupLogic.parsePairingText(
            "neststore://pair?url=http://h:8080")
            is SetupLogic.ParseResult.Error)
        assertTrue(SetupLogic.parsePairingText(
            "neststore://pair?server_id=x&url=ftp://h")
            is SetupLogic.ParseResult.Error)
    }

    @Test fun firstRunState() {
        val fresh = SetupLogic.State(
            hasCredential = false, hasPinnedServer = false,
            hasPhotoPermission = false, wizardDone = false)
        assertTrue(fresh.shouldAutoShow)
        assertEquals(SetupLogic.Step.SERVER, fresh.firstIncompleteStep)
        val paired = fresh.copy(hasCredential = true,
            hasPinnedServer = true)
        assertFalse(paired.shouldAutoShow)
        assertEquals(SetupLogic.Step.PERMISSIONS,
            paired.firstIncompleteStep)
        val done = paired.copy(hasPhotoPermission = true,
            wizardDone = true)
        assertEquals(SetupLogic.Step.FOLDERS, done.firstIncompleteStep)
    }

    @Test fun brandSchemesAndPrefixes() {
        assertEquals("neststore", Brand.PAIRING_SCHEME)
        assertTrue(Brand.ACCEPTED_PAIRING_SCHEMES.contains("redmidrive"))
        assertTrue(Brand.UPDATE_FILENAME_PREFIX.startsWith("neststore"))
        assertTrue(Brand.BACKUP_FILENAME_PREFIX.startsWith("neststore"))
        assertTrue(Brand.THEME_FILENAME_PREFIX.startsWith("neststore"))
    }
}

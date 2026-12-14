package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DevicePairingTest {

    private fun deviceMap(
        id: String = "dev-1",
        name: String = "realme RMX3842",
        revokedAt: Any? = null
    ): Map<String, Any?> = mapOf(
        "id" to id,
        "name" to name,
        "scopes" to listOf("drive"),
        "created_at" to 1_700_000_000L,
        "last_used_at" to 1_700_100_000L,
        "revoked_at" to revokedAt
    )

    // ---- Modelos ----

    @Test
    fun `DriveDevice parsea campos y revocado`() {
        val device = DriveDevice.fromMap(deviceMap(revokedAt = 1_700_200_000L))
        assertEquals("dev-1", device.id)
        assertEquals("realme RMX3842", device.name)
        assertEquals(listOf("drive"), device.scopes)
        assertEquals(1_700_000_000L, device.createdAtSec)
        assertEquals(1_700_100_000L, device.lastUsedAtSec)
        assertTrue(device.isRevoked)
    }

    @Test
    fun `DriveDevice acepta nulos, scopes texto y fechas ISO`() {
        val device = DriveDevice.fromMap(
            mapOf(
                "id" to 7,
                "name" to "Tablet",
                "scopes" to "drive, backup",
                "created_at" to "2023-11-14T22:13:20Z",
                "last_used_at" to null,
                "revoked_at" to null
            )
        )
        assertEquals("7", device.id)
        assertEquals(listOf("drive", "backup"), device.scopes)
        assertEquals(1_700_000_000L, device.createdAtSec)
        assertNull(device.lastUsedAtSec)
        assertFalse(device.isRevoked)
    }

    @Test
    fun `lista de dispositivos envuelta y filtrado de ids vacios`() {
        val devices = DriveDevice.listFromMap(
            mapOf("devices" to listOf(deviceMap("a"), deviceMap(""), deviceMap("b")))
        )
        assertEquals(listOf("a", "b"), devices.map { it.id })
        assertTrue(DriveDevice.listFromMap(emptyMap()).isEmpty())
    }

    @Test
    fun `PairResult exige token y dispositivo y no expone el token`() {
        val result = PairResult.fromMap(
            mapOf("device" to deviceMap(), "token" to "secreto-123")
        )
        assertEquals("dev-1", result.device.id)
        assertEquals("secreto-123", result.token)
        assertFalse(result.toString().contains("secreto-123"))
        try {
            PairResult.fromMap(mapOf("device" to deviceMap(), "token" to ""))
            fail("token vacío debe fallar")
        } catch (expected: DriveException) {
            assertFalse(expected.message.orEmpty().contains("secreto"))
        }
    }

    @Test
    fun `DeviceMe distingue maestra, dispositivo y respuesta sin dispositivo`() {
        val byToken = DeviceMe.fromMap(
            mapOf("device" to deviceMap(), "auth_type" to "device")
        )
        assertEquals("dev-1", byToken.device?.id)
        assertEquals(false, byToken.isMaster)

        val byMaster = DeviceMe.fromMap(mapOf("auth_type" to "master"))
        assertNull(byMaster.device)
        assertEquals(true, byMaster.isMaster)

        val bare = DeviceMe.fromMap(deviceMap())
        assertEquals("dev-1", bare.device?.id)
        assertNull(bare.isMaster)
    }

    @Test
    fun `StoredDeviceCredential codifica y decodifica sin exponer token`() {
        val stored = StoredDeviceCredential(
            token = "tok\tcon\\raros\n",
            deviceId = "dev-9",
            name = "realme\tde Adrian",
            verified = true
        )
        val decoded = StoredDeviceCredential.decode(stored.encode())
        assertEquals(stored.token, decoded?.token)
        assertEquals("dev-9", decoded?.deviceId)
        assertEquals(stored.name, decoded?.name)
        assertEquals(true, decoded?.verified)
        assertFalse(stored.toString().contains(stored.token))
        assertNull(StoredDeviceCredential.decode("basura"))
        assertNull(StoredDeviceCredential.decode("\tdev\tNombre\t1"))
    }

    // ---- Decisión de credencial y estado ----

    @Test
    fun `credencial normal prefiere token verificado sobre maestra`() {
        val verified = StoredDeviceCredential("tok", "d1", "X", verified = true)
        val normal = PairingLogic.normalCredential(verified, "maestra")
        assertEquals("tok", normal?.value)
        assertEquals(CredentialKind.DEVICE_TOKEN, normal?.kind)
    }

    @Test
    fun `token pendiente nunca es credencial normal`() {
        val pending = StoredDeviceCredential("tok", "d1", "X", verified = false)
        assertEquals(
            CredentialKind.MASTER,
            PairingLogic.normalCredential(pending, "maestra")?.kind
        )
        assertNull(PairingLogic.normalCredential(pending, null))
        assertNull(PairingLogic.normalCredential(null, "  "))
    }

    @Test
    fun `accion segun estado de emparejamiento`() {
        fun action(verified: Boolean, pending: Boolean, master: Boolean, revoked: Boolean) =
            PairingLogic.nextAction(PairingState(verified, pending, master, revoked))

        assertEquals(
            PairingAction.ALREADY_PAIRED, action(true, false, true, false)
        )
        assertEquals(
            PairingAction.VERIFY_PENDING, action(false, true, true, false)
        )
        assertEquals(
            PairingAction.PAIR_WITH_MASTER, action(false, false, true, false)
        )
        assertEquals(
            PairingAction.REVOKED_NEED_MASTER, action(false, false, false, true)
        )
        assertEquals(
            PairingAction.NEED_MASTER, action(false, false, false, false)
        )
    }

    @Test
    fun `transiciones de verificacion conservan o borran la maestra`() {
        val ok = PairingLogic.afterTokenVerification(
            PairingLogic.VerifyOutcome.SUCCESS
        )
        assertTrue(ok.markVerified)
        assertTrue(ok.clearMaster)
        assertFalse(ok.discardToken)

        val unauthorized = PairingLogic.afterTokenVerification(
            PairingLogic.VerifyOutcome.UNAUTHORIZED
        )
        assertTrue(unauthorized.discardToken)
        assertTrue(unauthorized.keepMaster)
        assertFalse(unauthorized.clearMaster)

        val transient = PairingLogic.afterTokenVerification(
            PairingLogic.VerifyOutcome.TRANSIENT
        )
        assertFalse(transient.discardToken)
        assertTrue(transient.keepMaster)
        assertFalse(transient.markVerified)
    }

    @Test
    fun `401 del token verificado descarta y marca revocado sin maestra`() {
        val withMaster = PairingLogic.afterVerifiedTokenRejected(hasMaster = true)
        assertTrue(withMaster.discardToken)
        assertTrue(withMaster.keepMaster)
        assertFalse(withMaster.markRevoked)

        val withoutMaster = PairingLogic.afterVerifiedTokenRejected(hasMaster = false)
        assertTrue(withoutMaster.discardToken)
        assertTrue(withoutMaster.markRevoked)
    }

    @Test
    fun `texto de estado revocado es claro`() {
        val text = PairingLogic.statusText(
            PairingState(false, false, false, revokedKnown = true), "realme"
        )
        assertTrue(text.contains("revocado"))
        assertTrue(text.contains("frase maestra"))
    }

    // ---- Nombre ----

    @Test
    fun `nombre por defecto desde fabricante y modelo`() {
        assertEquals(
            "realme RMX3842",
            PairingLogic.defaultDeviceName("realme", "RMX3842")
        )
        assertEquals(
            "Xiaomi 14",
            PairingLogic.defaultDeviceName("Xiaomi", "Xiaomi 14")
        )
        assertEquals("Android", PairingLogic.defaultDeviceName(null, null))
        assertEquals(
            "Pixel 8", PairingLogic.defaultDeviceName("", "  Pixel   8 ")
        )
        assertEquals(
            "realme", PairingLogic.defaultDeviceName("realme", "unknown")
        )
    }

    @Test
    fun `sanitize acota, limpia controles y usa fallback`() {
        assertEquals(
            "Mi teléfono",
            PairingLogic.sanitizeDeviceName("  Mi\u0001   teléfono\n", "Android")
        )
        assertEquals("Android", PairingLogic.sanitizeDeviceName("   ", "Android"))
        assertEquals(
            PairingLogic.MAX_NAME_LENGTH,
            PairingLogic.sanitizeDeviceName("x".repeat(200), "Android").length
        )
    }

    // ---- Errores accionables ----

    @Test
    fun `errores distinguen maestra, token, 403 y servidor viejo`() {
        assertTrue(
            PairingLogic.actionableError(401, masterOperation = true)
                .contains("frase maestra")
        )
        assertTrue(
            PairingLogic.actionableError(401, masterOperation = false)
                .contains("revocado")
        )
        assertTrue(PairingLogic.actionableError(403).contains("frase maestra"))
        assertTrue(PairingLogic.actionableError(404).contains("1.7.0"))
        assertTrue(PairingLogic.actionableError(0).contains("Wi-Fi"))
    }

    // ---- URLs de dispositivos (sin credencial en la URL) ----

    @Test
    fun `urls de dispositivos`() {
        assertEquals(
            "http://192.168.1.84:8080/api/devices/pair",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("devices", "pair")
            )
        )
        assertEquals(
            "http://192.168.1.84:8080/api/devices/me/revoke",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("devices", "me", "revoke")
            )
        )
        assertEquals(
            "http://192.168.1.84:8080/api/devices/dev-1/revoke",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("devices", "dev-1", "revoke")
            )
        )
    }
}

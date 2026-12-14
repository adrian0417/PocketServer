package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryLogicTest {

    @Test
    fun `acepta identidad sin fijar y la misma ya fijada`() {
        val health = DiscoveryLogic.Health("redmi-drive", "abc-123", "1.1.0")
        assertEquals(
            DiscoveryLogic.IdentityDecision.ACCEPT,
            DiscoveryLogic.identityDecision(health, "")
        )
        assertEquals(
            DiscoveryLogic.IdentityDecision.ACCEPT,
            DiscoveryLogic.identityDecision(health, "abc-123")
        )
    }

    @Test
    fun `rechaza otro servidor u otro servicio antes de enviar la frase`() {
        assertEquals(
            DiscoveryLogic.IdentityDecision.REJECT_IDENTITY,
            DiscoveryLogic.identityDecision(
                DiscoveryLogic.Health("neststore", "otro", "1.1.0"), "abc-123"
            )
        )
        assertEquals(
            DiscoveryLogic.IdentityDecision.REJECT_SERVICE,
            DiscoveryLogic.identityDecision(
                DiscoveryLogic.Health("otra-cosa", "abc-123", "1.0"), ""
            )
        )
        assertEquals(
            DiscoveryLogic.IdentityDecision.REJECT_SERVICE,
            DiscoveryLogic.identityDecision(
                DiscoveryLogic.Health("redmi-drive", "", "1.1.0"), ""
            )
        )
    }

    @Test
    fun `candidatos ordenados sin duplicados ni destinos publicos`() {
        val result = DiscoveryLogic.orderedCandidates(
            listOf("http://192.168.1.84:8080/"),
            listOf("http://192.168.1.90:8080", "http://192.168.1.84:8080"),
            listOf("http://8.8.8.8:8080", "http://100.64.0.1:8080")
        )
        assertEquals(
            listOf("http://192.168.1.84:8080", "http://192.168.1.90:8080"),
            result
        )
    }

    @Test
    fun `url desde host descubierto solo si es LAN`() {
        assertEquals(
            "http://192.168.1.90:8080",
            DiscoveryLogic.urlFor("192.168.1.90", 8080)
        )
        assertNull(DiscoveryLogic.urlFor("8.8.8.8", 8080))
        assertNull(DiscoveryLogic.urlFor("192.168.1.90", 0))
    }

    @Test
    fun `escaneo de subred excluye el propio telefono`() {
        val hosts = DiscoveryLogic.subnetHosts("192.168.1.50")
        assertEquals(253, hosts.size)
        assertTrue("192.168.1.84" in hosts)
        assertTrue("192.168.1.50" !in hosts)
        assertEquals("192.168.1.255", DiscoveryLogic.broadcastAddress("192.168.1.50"))
        assertTrue(DiscoveryLogic.subnetHosts("8.8.8.8").isEmpty())
    }

    @Test
    fun `diagnosticos distinguen servicio identidad timeout y 401 con URL`() {
        val url = "http://192.168.1.84:8080"
        val service = DiscoveryLogic.serviceRejectedText(
            url, DiscoveryLogic.Health("otra-cosa", "id", "1.0"))
        assertTrue(service.contains("servicio rechazado"))
        assertTrue(service.contains(url))
        assertTrue(service.contains("otra-cosa"))
        val noId = DiscoveryLogic.serviceRejectedText(
            url, DiscoveryLogic.Health("neststore", "", "1.22.1",
                serviceName = "neststore"))
        assertTrue(noId.contains("sin server_id"))
        assertTrue(DiscoveryLogic.identityRejectedText(url)
            .contains("identidad distinta"))
        assertTrue(DiscoveryLogic.healthTimeoutText(url, 8_000, 2)
            .contains("timeout /health"))
        assertTrue(DiscoveryLogic.healthTimeoutText(url, 8_000, 2)
            .contains("2 intentos"))
        assertTrue(DiscoveryLogic.healthUnreachableText(url, "ConnectException")
            .contains("ConnectException"))
        assertTrue(DiscoveryLogic.healthHttpText(url, 503).contains("503"))
        val auth = DiscoveryLogic.authRejectedText(url, "token de dispositivo")
        assertTrue(auth.contains("401") && auth.contains(url))
        // Sin comas: el diagnóstico persistido separa intentos por comas.
        listOf(service, noId, auth).forEach { assertFalse(it.contains(',')) }
    }

    @Test
    fun `reintento ultima URL solo tras timeout o inalcanzable`() {
        assertTrue(DiscoveryLogic.shouldRetryLastUrl("timeout"))
        assertTrue(DiscoveryLogic.shouldRetryLastUrl("unreachable"))
        assertFalse(DiscoveryLogic.shouldRetryLastUrl("http"))
        assertFalse(DiscoveryLogic.shouldRetryLastUrl("invalid"))
        assertFalse(DiscoveryLogic.shouldRetryLastUrl(""))
        assertTrue(
            DiscoveryLogic.LAST_URL_RETRY_TIMEOUT_MS >
                DiscoveryLogic.LAST_URL_TIMEOUT_MS)
    }
}

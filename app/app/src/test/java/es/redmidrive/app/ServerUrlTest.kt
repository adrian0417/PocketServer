package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {

    @Test
    fun `acepta la IP LAN por defecto`() {
        val result = ServerUrl.validate(ServerUrl.DEFAULT)
        assertTrue(result is ServerUrl.Result.Ok)
        assertEquals(ServerUrl.DEFAULT, (result as ServerUrl.Result.Ok).normalized)
    }

    @Test
    fun `acepta LAN privada y nombres locales`() {
        assertTrue(ServerUrl.validate("http://192.168.1.84:8080") is ServerUrl.Result.Ok)
        assertTrue(ServerUrl.validate("http://10.0.0.5:8080") is ServerUrl.Result.Ok)
        assertTrue(ServerUrl.validate("http://172.16.0.9:8080") is ServerUrl.Result.Ok)
        assertTrue(ServerUrl.validate("http://redmi.local:8080") is ServerUrl.Result.Ok)
        assertTrue(ServerUrl.validate("http://localhost:8080") is ServerUrl.Result.Ok)
    }

    @Test
    fun `rechaza HTTP hacia internet`() {
        assertTrue(ServerUrl.validate("http://8.8.8.8:8080") is ServerUrl.Result.Error)
        assertTrue(ServerUrl.validate("http://ejemplo.com:8080") is ServerUrl.Result.Error)
        assertTrue(ServerUrl.validate("http://172.32.0.1:8080") is ServerUrl.Result.Error)
        assertTrue(ServerUrl.validate("http://100.128.0.1:8080") is ServerUrl.Result.Error)
        // Sin Tailscale en el realme: tampoco se acepta CGNAT 100.64/10.
        assertTrue(ServerUrl.validate("http://100.64.0.1:8080") is ServerUrl.Result.Error)
    }

    @Test
    fun `acepta HTTPS publico`() {
        assertTrue(ServerUrl.validate("https://ejemplo.com") is ServerUrl.Result.Ok)
    }

    @Test
    fun `rechaza credenciales query y rutas`() {
        assertTrue(
            ServerUrl.validate("http://usuario:clave@192.168.1.84:8080")
                is ServerUrl.Result.Error
        )
        assertTrue(
            ServerUrl.validate("http://192.168.1.84:8080/?token=x")
                is ServerUrl.Result.Error
        )
        assertTrue(
            ServerUrl.validate("http://192.168.1.84:8080/api/stats")
                is ServerUrl.Result.Error
        )
    }

    @Test
    fun `normaliza barra final`() {
        val result = ServerUrl.validate("http://192.168.1.84:8080/")
        assertEquals(
            "http://192.168.1.84:8080",
            (result as ServerUrl.Result.Ok).normalized
        )
    }
}

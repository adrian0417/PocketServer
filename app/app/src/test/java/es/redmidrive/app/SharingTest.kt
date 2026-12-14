package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import es.redmidrive.app.sharing.QrCode
import es.redmidrive.app.sharing.ShareLogic
import es.redmidrive.app.sharing.ShareTargetType
import es.redmidrive.app.sharing.TemporaryShare

/** Compartir temporal LAN: payload, URL solo LAN, estados y QR local. */
class SharingTest {

    @Test
    fun payloadValidoEInvalido() {
        val payload = ShareLogic.payload(
            ShareTargetType.FOLDER, "f1", 3600, 3)
        assertEquals("folder", payload["target_type"])
        assertEquals("f1", payload["target_id"])
        assertEquals(3600L, payload["expires_in_seconds"])
        assertEquals(3L, payload["max_downloads"])
        assertNull(
            ShareLogic.payload(ShareTargetType.FILE, "a", 900, null)
                ["max_downloads"])
        for ((expiry, limit) in listOf(60L to null, 900L to 0L, 900L to 101L)) {
            try {
                ShareLogic.payload(ShareTargetType.FILE, "a", expiry, limit)
                fail("debió rechazar $expiry/$limit")
            } catch (expected: IllegalArgumentException) {
                // esperado
            }
        }
    }

    @Test
    fun urlSoloLanNuncaTailscaleNiPublica() {
        val path = "/s/" + "a".repeat(43)
        assertEquals(
            "http://192.168.1.84:8080$path",
            ShareLogic.shareUrl("http://192.168.1.84:8080", path))
        assertEquals(
            "http://10.0.0.5:8080$path",
            ShareLogic.shareUrl("http://10.0.0.5:8080", path))
        assertEquals(
            "http://redmi.local:8080$path",
            ShareLogic.shareUrl("http://redmi.local:8080", path))
        // Tailscale/CGNAT, pública, loopback, https y ruta inválida.
        assertNull(ShareLogic.shareUrl("http://100.64.0.1:8080", path))
        assertNull(ShareLogic.shareUrl("http://8.8.8.8:8080", path))
        assertNull(ShareLogic.shareUrl("http://127.0.0.1:8080", path))
        assertNull(ShareLogic.shareUrl("http://localhost:8080", path))
        assertNull(ShareLogic.shareUrl("https://192.168.1.84:8080", path))
        assertNull(ShareLogic.shareUrl(
            "http://192.168.1.84:8080", "/s/corto"))
        assertNull(ShareLogic.shareUrl(
            "http://192.168.1.84:8080", "/api/files"))
        assertFalse(ShareLogic.isLanHost("100.64.0.1"))
        assertTrue(ShareLogic.isLanHost("172.16.0.9"))
        assertFalse(ShareLogic.isLanHost("172.32.0.9"))
    }

    @Test
    fun modeloEstadosYTextos() {
        val share = TemporaryShare.fromMap(mapOf(
            "id" to "s1", "target_type" to "album", "target_id" to "a1",
            "target_name" to "Viaje", "target_exists" to true,
            "status" to "active", "created_at" to 1000L,
            "expires_at" to 4600L, "max_downloads" to 5L,
            "download_count" to 2L, "downloads_remaining" to 3L,
            "file_count" to 12L, "total_size" to 3456L
        ))
        assertEquals(ShareTargetType.ALBUM, share.targetType)
        assertTrue(share.isActive)
        assertEquals("Activo", ShareLogic.statusLabel(share.status))
        assertEquals("Caducado", ShareLogic.statusLabel("expired"))
        assertEquals("Revocado", ShareLogic.statusLabel("revoked"))
        assertEquals(
            "Descargas agotadas", ShareLogic.statusLabel("exhausted"))
        assertEquals("caduca en 1 h", ShareLogic.expiryText(share, 1000))
        assertEquals("caduca en 30 min", ShareLogic.expiryText(share, 2800))
        assertEquals("caducado", ShareLogic.expiryText(share, 4600))
        assertEquals("2/5 descargas", ShareLogic.downloadsText(share))
        assertEquals(
            "Sin límite", ShareLogic.downloadLimitLabel(null))
        assertEquals("1 descarga", ShareLogic.downloadLimitLabel(1))
    }

    @Test
    fun qrUrlLanVersionYMatrizVerificada() {
        // Matriz verificada decodificando con zxing-cpp durante el
        // desarrollo (v1.17.0): la URL de ejemplo decodifica exacta.
        val url = "http://192.168.1.84:8080/s/" +
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
        val qr = QrCode.encode(url)
        assertEquals(5, qr.version)
        assertEquals(37, qr.size)
        fun row(y: Int) = (0 until qr.size)
            .joinToString("") { if (qr.dark(it, y)) "1" else "0" }
        assertEquals("1111111000100100100000000001101111111", row(0))
        assertEquals("1111111010100000010000110100011110111", row(36))
        // Buscadores y módulo oscuro.
        assertTrue(qr.dark(0, 0) && qr.dark(6, 0) && qr.dark(0, 6))
        assertTrue(qr.dark(qr.size - 1, 0))
        assertTrue(qr.dark(8, qr.size - 8))
        // Determinista.
        val again = QrCode.encode(url)
        assertEquals(row(10), (0 until again.size)
            .joinToString("") { if (again.dark(it, 10)) "1" else "0" })
    }

    @Test
    fun qrVersionesYCapacidad() {
        assertEquals(1, QrCode.encode("HELLO").version)
        assertEquals(21, QrCode.encode("HELLO").size)
        val long = "http://192.168.100.200:8080/s/" + "a".repeat(120)
        assertEquals(8, QrCode.encode(long).version)
        try {
            QrCode.encode("x".repeat(500))
            fail("debió rechazar texto demasiado largo")
        } catch (expected: IllegalArgumentException) {
            // esperado
        }
    }
}

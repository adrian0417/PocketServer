package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveClientTest {

    /**
     * Regresión v1.3.1: listFiles construía la URL mediante una sobrecarga
     * apiUrl(segment, query) que se llamaba a sí misma (StackOverflowError,
     * «stack size 1037KB» al abrir una carpeta). La construcción con query
     * debe terminar y producir la URL esperada.
     */
    @Test
    fun `buildApiUrl con segmento y query no recursa y codifica parametros`() {
        val folder = DriveFolder("d1", null, "Mis dibujos", "Pictures/Gallery/owner/Mis dibujos", 0, 0)
        val query = GalleryFilter(folder = FolderSelection.Specific(folder))
            .queryParams(cursor = "c9", limit = 60)
        val url = DriveClient.buildApiUrl("http://192.168.1.84:8080", listOf("files"), query)
        assertTrue(url.startsWith("http://192.168.1.84:8080/api/files?"))
        assertTrue(url.contains("folder_id=d1"))
        assertTrue(url.contains("cursor=c9"))
        assertTrue(url.contains("limit=60"))
        assertTrue(url.contains("trashed=false"))
    }

    @Test
    fun `buildApiUrl con varios segmentos sin query`() {
        assertEquals(
            "http://192.168.1.84:8080/api/files/f1/thumbnail",
            DriveClient.buildApiUrl("http://192.168.1.84:8080", listOf("files", "f1", "thumbnail"))
        )
        assertEquals(
            "http://192.168.1.84:8080/api/app-update/download",
            DriveClient.buildApiUrl("http://192.168.1.84:8080", listOf("app-update", "download"))
        )
    }
}

package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTypeTest {

    @Test
    fun `clasifica por mime y extension`() {
        assertEquals("PDF", FileType.label("informe.pdf", "application/pdf"))
        assertEquals("Comprimido ZIP", FileType.label("copia.zip", "application/zip"))
        assertEquals("Vídeo MP4", FileType.label("clip.mp4", "video/mp4"))
        assertEquals("Audio MP3", FileType.label("tema.mp3", "audio/mpeg"))
        assertEquals("Imagen JPG", FileType.label("foto.jpg", "image/jpeg"))
        assertEquals(
            "Documento DOCX",
            FileType.label(
                "carta.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )
        )
        assertEquals("Hoja de cálculo XLSX", FileType.label("datos.xlsx", "application/octet-stream"))
        assertEquals("Archivo BIN", FileType.label("firmware.bin", "application/octet-stream"))
        assertEquals("Archivo", FileType.label("sin-extension", "application/octet-stream"))
    }

    @Test
    fun `extension manda con mime generico y se sanea`() {
        // SAF a veces declara octet-stream para vídeos/PDF conocidos.
        assertEquals("Vídeo", FileType.category("grabacion.MKV", "application/octet-stream"))
        assertEquals("PDF", FileType.category("doc.PDF", "application/octet-stream"))
        assertEquals("", FileType.extension("archivo."))
        assertEquals("", FileType.extension("archivo.tar.gz-backup-largo"))
        assertEquals("gz", FileType.extension("paquete.tar.gz"))
    }

    @Test
    fun `drivefile expone tipo video y audio`() {
        val video = DriveFile.fromMap(
            mapOf("id" to "v1", "name" to "clip.mp4", "mime" to "video/mp4")
        )
        assertTrue(video.isVideo)
        assertFalse(video.isImage)
        assertEquals("Vídeo MP4", video.typeLabel)
        val audio = DriveFile.fromMap(
            mapOf("id" to "a1", "name" to "tema.ogg", "mime" to "audio/ogg")
        )
        assertTrue(audio.isAudio)
    }
}

package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultimediaTest {

    // ---- Selección de tiempo de frame ----

    @Test
    fun `frame al 10 por ciento acotado entre 1 y 30 segundos`() {
        // 60 s -> 6 s; después 1 s y 0 como fallbacks.
        assertEquals(
            listOf(6_000_000L, 1_000_000L, 0L),
            ThumbnailLogic.frameCandidateTimesUs(60_000)
        )
        // 5 s -> 10% = 0,5 s, acotado a 1 s (sin duplicados).
        assertEquals(
            listOf(1_000_000L, 0L),
            ThumbnailLogic.frameCandidateTimesUs(5_000)
        )
        // 10 min -> 10% = 60 s, acotado a 30 s.
        assertEquals(30_000_000L, ThumbnailLogic.frameCandidateTimesUs(600_000).first())
    }

    @Test
    fun `frame sin duracion o muy corto nunca pasa del final`() {
        assertEquals(listOf(1_000_000L, 0L), ThumbnailLogic.frameCandidateTimesUs(0))
        assertEquals(listOf(1_000_000L, 0L), ThumbnailLogic.frameCandidateTimesUs(-5))
        // Vídeo de 0,5 s: todos los candidatos dentro del vídeo.
        val times = ThumbnailLogic.frameCandidateTimesUs(500)
        assertTrue(times.all { it in 0..400_000L })
        assertEquals(0L, times.last())
    }

    // ---- Escala y límites del contrato ----

    @Test
    fun `escala conserva aspecto y acota el lado mayor`() {
        assertEquals(512 to 288, ThumbnailLogic.scaledSize(1920, 1080, 512))
        assertEquals(288 to 512, ThumbnailLogic.scaledSize(1080, 1920, 512))
        assertEquals(1280 to 720, ThumbnailLogic.scaledSize(3840, 2160, 1280))
        // Sin ampliar si ya cabe.
        assertEquals(320 to 240, ThumbnailLogic.scaledSize(320, 240, 512))
        assertEquals(1 to 1, ThumbnailLogic.scaledSize(0, 0, 512))
    }

    @Test
    fun `limites de derivados segun contrato servidor`() {
        assertEquals(512, DerivativeKind.THUMBNAIL.maxSidePx)
        assertEquals(512 * 1024, DerivativeKind.THUMBNAIL.maxBytes)
        assertEquals(1280, DerivativeKind.PREVIEW.maxSidePx)
        assertEquals(2 * 1024 * 1024, DerivativeKind.PREVIEW.maxBytes)
        assertEquals("thumbnail", DerivativeKind.THUMBNAIL.segment)
        assertEquals("preview", DerivativeKind.PREVIEW.segment)
        // URL del PUT de derivado (sin frase en la URL).
        assertEquals(
            "http://192.168.1.84:8080/api/files/f1/derivatives/thumbnail",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080",
                listOf("files", "f1", "derivatives", DerivativeKind.THUMBNAIL.segment)
            )
        )
        assertEquals(
            "http://192.168.1.84:8080/api/files/f1/download",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("files", "f1", "download")
            )
        )
    }

    @Test
    fun `intentos de codificacion bajan calidad y tamano`() {
        for (kind in DerivativeKind.values()) {
            val attempts = ThumbnailLogic.encodeAttempts(kind)
            assertEquals(kind.maxSidePx, attempts.first().maxSidePx)
            assertEquals(80, attempts.first().jpegQuality)
            assertTrue(attempts.all { it.maxSidePx <= kind.maxSidePx })
            assertTrue(
                attempts.zipWithNext().all { (a, b) ->
                    b.jpegQuality < a.jpegQuality && b.maxSidePx <= a.maxSidePx
                }
            )
        }
    }

    @Test
    fun `rotacion de frame solo si la plataforma no roto ya`() {
        // Frame crudo 1280x720 con rotación 90: hay que rotar.
        assertTrue(ThumbnailLogic.shouldRotateFrame(1280, 720, 1280, 720, 90))
        // Ya viene intercambiado: no rotar otra vez.
        assertFalse(ThumbnailLogic.shouldRotateFrame(1280, 720, 720, 1280, 90))
        assertFalse(ThumbnailLogic.shouldRotateFrame(1280, 720, 1280, 720, 0))
        assertTrue(ThumbnailLogic.shouldRotateFrame(1280, 720, 1280, 720, 180))
        assertTrue(ThumbnailLogic.shouldRotateFrame(720, 720, 720, 720, 270))
    }

    @Test
    fun `render pdf acotado a ancho y lado mayor`() {
        // A4 vertical a ancho de preview.
        assertEquals(1280 to 1811, ThumbnailLogic.pdfRenderSize(595, 842, 1280, 2048))
        // Página altísima: manda el lado mayor.
        val (w, h) = ThumbnailLogic.pdfRenderSize(595, 5000, 1280, 2048)
        assertTrue(h <= 2048 && w in 1..1280)
        assertEquals(1 to 1, ThumbnailLogic.pdfRenderSize(0, 0, 1280))
        assertEquals(0, ThumbnailLogic.clampPage(-3, 10))
        assertEquals(9, ThumbnailLogic.clampPage(99, 10))
        assertEquals(0, ThumbnailLogic.clampPage(5, 0))
    }

    // ---- Decisión de backfill ----

    @Test
    fun `backfill solo video o pdf sin derivado y hasta 50 MiB`() {
        val mib = 1024L * 1024
        assertEquals(
            ThumbnailLogic.BackfillDecision.GENERATE,
            ThumbnailLogic.backfillDecision("clip.mp4", "video/mp4", 40 * mib, false, false)
        )
        assertEquals(
            ThumbnailLogic.BackfillDecision.GENERATE,
            ThumbnailLogic.backfillDecision("doc.pdf", "application/pdf", 50 * mib, true, false)
        )
        // Extensión manda con MIME genérico (SAF).
        assertEquals(
            ThumbnailLogic.BackfillDecision.GENERATE,
            ThumbnailLogic.backfillDecision("clip.mkv", "application/octet-stream", mib, false, true)
        )
        assertEquals(
            ThumbnailLogic.BackfillDecision.TOO_LARGE,
            ThumbnailLogic.backfillDecision("clip.mp4", "video/mp4", 50 * mib + 1, false, false)
        )
        assertEquals(
            ThumbnailLogic.BackfillDecision.ALREADY_HAS,
            ThumbnailLogic.backfillDecision("clip.mp4", "video/mp4", mib, true, true)
        )
        assertEquals(
            ThumbnailLogic.BackfillDecision.UNSUPPORTED,
            ThumbnailLogic.backfillDecision("foto.jpg", "image/jpeg", mib, false, false)
        )
        assertEquals(
            ThumbnailLogic.BackfillDecision.UNSUPPORTED,
            ThumbnailLogic.backfillDecision("tema.mp3", "audio/mpeg", mib, false, false)
        )
        assertEquals(
            setOf(DerivativeKind.THUMBNAIL, DerivativeKind.PREVIEW),
            ThumbnailLogic.missingKinds(hasThumbnail = false, hasPreview = false)
        )
        assertEquals(
            setOf(DerivativeKind.PREVIEW),
            ThumbnailLogic.missingKinds(hasThumbnail = true, hasPreview = false)
        )
        assertTrue(ThumbnailLogic.missingKinds(true, true).isEmpty())
    }

    @Test
    fun `visor pdf hasta 100 MiB`() {
        val mib = 1024L * 1024
        assertTrue(ThumbnailLogic.pdfViewDecision(100 * mib))
        assertFalse(ThumbnailLogic.pdfViewDecision(100 * mib + 1))
        assertFalse(ThumbnailLogic.pdfViewDecision(0))
    }

    @Test
    fun `drivefile clasifica pdf y video por extension`() {
        val pdf = DriveFile.fromMap(
            mapOf("id" to "p1", "name" to "doc.pdf", "mime" to "application/octet-stream")
        )
        assertTrue(pdf.isPdf)
        assertFalse(pdf.isVideo)
        val video = DriveFile.fromMap(
            mapOf("id" to "v1", "name" to "clip.mov", "mime" to "application/octet-stream")
        )
        assertTrue(video.isVideo)
        assertTrue(PlayerLogic.isPlayable(video.name, video.mime))
        assertTrue(PlayerLogic.isPlayable("tema.flac", "audio/flac"))
        assertFalse(PlayerLogic.isPlayable("doc.pdf", "application/pdf"))
    }

    // ---- Reproductor: formato y seek ----

    @Test
    fun `formato de tiempos del reproductor`() {
        assertEquals("0:00", PlayerLogic.formatTime(0))
        assertEquals("0:00", PlayerLogic.formatTime(-100))
        assertEquals("0:09", PlayerLogic.formatTime(9_999))
        assertEquals("1:23", PlayerLogic.formatTime(83_000))
        assertEquals("59:59", PlayerLogic.formatTime(3_599_000))
        assertEquals("1:02:03", PlayerLogic.formatTime(3_723_000))
        assertEquals("1:23 / 2:00", PlayerLogic.timeLabel(83_000, 120_000))
    }

    @Test
    fun `seek y progreso acotados a la duracion`() {
        assertEquals(0L, PlayerLogic.clampSeek(-5, 60_000))
        assertEquals(60_000L, PlayerLogic.clampSeek(999_999, 60_000))
        assertEquals(0L, PlayerLogic.clampSeek(10_000, 0))
        assertEquals(500, PlayerLogic.progressPermille(30_000, 60_000))
        assertEquals(1000, PlayerLogic.progressPermille(90_000, 60_000))
        assertEquals(0, PlayerLogic.progressPermille(30_000, 0))
        assertEquals(30_000L, PlayerLogic.seekTargetMs(500, 60_000))
        assertEquals(60_000L, PlayerLogic.seekTargetMs(5000, 60_000))
        assertEquals(0L, PlayerLogic.seekTargetMs(500, 0))
        // Ida y vuelta permille <-> ms.
        assertEquals(
            250,
            PlayerLogic.progressPermille(PlayerLogic.seekTargetMs(250, 80_000), 80_000)
        )
    }
}

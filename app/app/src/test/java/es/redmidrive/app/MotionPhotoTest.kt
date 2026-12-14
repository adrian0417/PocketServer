package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryChromeLogic
import es.redmidrive.app.i18n.I18n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Foto en movimiento (v1.38.0): parser, badge, hold, filtro, i18n. */
class MotionPhotoTest {

    private fun motionFile(
        name: String = "IMG_1.jpg",
        trashed: Boolean = false
    ) = DriveFile(
        id = "f1", name = name, folder = "", folderId = null,
        mime = "image/jpeg", size = 5_000_000, sha256 = "abc",
        status = "stored", favorite = false,
        hasThumbnail = true, hasPreview = true,
        createdAtSec = 1, updatedAtSec = 1, backedUpAtSec = null,
        deletedAtSec = if (trashed) 2 else null,
        isMotion = true, motionOffset = 3_000_000,
        motionLength = 2_000_000, motionDurationMs = 3_200
    )

    @Test
    fun `parser lee campos motion del servidor`() {
        val file = DriveFile.fromMap(
            mapOf(
                "id" to "f1", "name" to "IMG_1.jpg",
                "mime" to "image/jpeg", "size" to 5_000_000L,
                "is_motion" to true,
                "motion_offset" to 3_000_000L,
                "motion_length" to 2_000_000L,
                "motion_duration_ms" to 3_200L
            )
        )
        assertTrue(file.isMotion)
        assertEquals(3_000_000L, file.motionOffset)
        assertEquals(2_000_000L, file.motionLength)
        assertEquals(3_200L, file.motionDurationMs)
        assertTrue(MotionLogic.isPlayable(file))
    }

    @Test
    fun `servidor viejo sin campos motion no es motion`() {
        val file = DriveFile.fromMap(
            mapOf("id" to "f1", "name" to "IMG_1.jpg")
        )
        assertFalse(file.isMotion)
        assertNull(file.motionOffset)
        assertNull(file.motionLength)
        assertNull(file.motionDurationMs)
        assertFalse(MotionLogic.isPlayable(file))
    }

    @Test
    fun `parser descarta valores motion imposibles`() {
        val file = DriveFile.fromMap(
            mapOf(
                "id" to "f1", "name" to "IMG_1.jpg",
                "is_motion" to 1,
                "motion_offset" to -5L,
                "motion_length" to 0L,
                "motion_duration_ms" to -1L
            )
        )
        assertTrue(file.isMotion)
        assertNull(file.motionOffset)
        assertNull(file.motionLength)
        assertNull(file.motionDurationMs)
    }

    @Test
    fun `badge cuadrícula con duración y sin nombre ni tamaño`() {
        val badges = GalleryChromeLogic.gridBadges(motionFile())
        assertEquals(listOf("◉ 0:03"), badges)
        assertFalse(badges.any { it.contains("IMG_1") })
        assertEquals("◉", MotionLogic.badgeText(null))
        assertEquals("◉", MotionLogic.badgeText(0))
        // Foto normal: sin badge motion.
        val plain = motionFile().copy(isMotion = false)
        assertTrue(GalleryChromeLogic.gridBadges(plain).isEmpty())
    }

    @Test
    fun `mantener pulsado reproduce y soltar pausa`() {
        var state = MotionLogic.HoldState()
        assertFalse(state.playing)
        state = MotionLogic.onDown(state)
        assertFalse(state.playing)
        state = MotionLogic.onLongPress(state)
        assertTrue(state.playing)
        state = MotionLogic.onUpOrCancel(state)
        assertFalse(state.playing)
        assertEquals(MotionLogic.HoldPhase.IDLE, state.phase)
    }

    @Test
    fun `toque corto no reproduce y long press sin dedo no reproduce`() {
        var state = MotionLogic.onDown(MotionLogic.HoldState())
        state = MotionLogic.onUpOrCancel(state)
        assertFalse(state.playing)
        // Long press espurio sin DOWN previo: no entra en PLAYING.
        assertFalse(
            MotionLogic.onLongPress(MotionLogic.HoldState()).playing)
    }

    @Test
    fun `nombre y verificación del vídeo exportado`() {
        assertEquals(
            "IMG_1_motion.mp4", MotionLogic.videoFileName("IMG_1.jpg"))
        assertEquals(
            "foto_motion.mp4", MotionLogic.videoFileName(".jpg"))
        assertEquals(
            "IMG_1_motion.mp4",
            MotionLogic.videoFileName("IMG_1_motion.heic"))
        assertEquals("video/mp4", MotionLogic.VIDEO_MIME)
        val file = motionFile()
        assertTrue(MotionLogic.lengthMatches(file, 2_000_000))
        assertFalse(MotionLogic.lengthMatches(file, 1_999_999))
        val unknown = file.copy(motionLength = null)
        assertTrue(MotionLogic.lengthMatches(unknown, 123))
        assertFalse(MotionLogic.lengthMatches(unknown, 0))
    }

    @Test
    fun `en papelera no se ofrece movimiento`() {
        assertFalse(MotionLogic.isPlayable(motionFile(trashed = true)))
    }

    @Test
    fun `filtro motion en búsqueda avanzada y timeline`() {
        val params = AdvancedSearch(type = "motion")
            .queryParams("", FileSort.TAKEN_DESC)
        assertEquals("motion", params["type"])
        assertTrue(AdvancedSearch(type = "motion").isActive)
        assertEquals(
            "motion",
            TimelineQuery(type = "motion").queryParams()["type"])
        assertTrue("motion" in AdvancedSearch.TYPE_LABELS)
    }

    @Test
    fun `url motion de streaming y descarga`() {
        val client = DriveClient("http://192.168.1.50:8765", "secreto")
        assertEquals(
            "http://192.168.1.50:8765/api/files/f1/motion",
            client.motionUrl("f1"))
        assertEquals(
            "http://192.168.1.50:8765/api/files/f1/motion?download=1",
            client.motionUrl("f1", download = true))
        // La credencial nunca viaja en la URL.
        assertFalse(client.motionUrl("f1").contains("secreto"))
    }

    @Test
    fun `textos motion en español e inglés`() {
        val keys = listOf(
            "motion.badge", "motion.play", "motion.hold_hint",
            "motion.filter", "motion.save_original",
            "motion.share_original", "motion.save_video",
            "motion.share_video", "motion.downloading",
            "motion.mismatch"
        )
        for (key in keys) {
            assertTrue(key, I18n.t(key, "es") != key)
            assertTrue(key, I18n.t(key, "en") != key)
            assertTrue(key, I18n.t(key, "es") != I18n.t(key, "en"))
        }
        assertEquals("Play motion", I18n.t("motion.play", "en"))
        assertEquals(
            "Reproducir movimiento", I18n.t("motion.play", "es"))
        assertEquals(
            "Motion photo · video 0:03 · 2 MB",
            I18n.t("motion.detail", "en", "0:03", "2 MB"))
    }
}

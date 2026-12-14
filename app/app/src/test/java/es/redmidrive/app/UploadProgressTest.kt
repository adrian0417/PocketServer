package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.sync.UploadProgressPhase
import es.redmidrive.app.sync.UploadProgressSnapshot
import es.redmidrive.app.sync.UploadProgressTracker

class UploadProgressTest {

    @Test
    fun neverShows100BeforeFileAndBatchFinish() {
        var now = 0L
        val published = mutableListOf<UploadProgressSnapshot>()
        val tracker = UploadProgressTracker(
            nowMs = { now },
            publish = { published += it }
        )
        tracker.batch(filesTotal = 1, bytesTotal = 100)
        tracker.fileStarted("foto.jpg", 100)
        tracker.fileProgress(100, 100)
        // Bytes confirmados pero complete/miniatura aún pendientes.
        tracker.status("Generando miniatura de foto.jpg…")
        assertEquals(99, tracker.snapshot().percent)
        assertEquals(0, tracker.snapshot().filesDone)
        tracker.fileFinished(success = true, actualBytes = 100)
        assertEquals(99, tracker.snapshot().percent)
        tracker.done("Todo sincronizado.")
        assertEquals(100, tracker.snapshot().percent)
        assertEquals(1, tracker.snapshot().filesDone)
        assertTrue(published.isNotEmpty())
    }

    @Test
    fun countsConfirmedBytesAndCompletedFiles() {
        val tracker = UploadProgressTracker(nowMs = { 0L }, publish = {})
        tracker.batch(filesTotal = 2, bytesTotal = 300, remainingAfterBatch = 4)
        tracker.fileStarted("a.jpg", 100)
        tracker.fileProgress(50, 100)
        var snapshot = tracker.snapshot()
        assertEquals(50L, snapshot.bytesDone)
        assertEquals(16, snapshot.percent)
        tracker.fileFinished(success = true, actualBytes = 100)
        tracker.fileStarted("b.mp4", 200)
        tracker.fileProgress(100, 200)
        snapshot = tracker.snapshot()
        assertEquals(1, snapshot.filesDone)
        assertEquals(200L, snapshot.bytesDone)
        assertEquals(66, snapshot.percent)
        assertEquals(4, snapshot.remainingAfterBatch)
        assertTrue(snapshot.detailText().contains("b.mp4"))
    }

    @Test
    fun failedFileDoesNotCountAsCompleted() {
        val tracker = UploadProgressTracker(nowMs = { 0L }, publish = {})
        tracker.batch(filesTotal = 2, bytesTotal = 200)
        tracker.fileStarted("a.jpg", 100)
        tracker.fileProgress(80, 100)
        tracker.fileFinished(success = false, actualBytes = 100)
        val snapshot = tracker.snapshot()
        assertEquals(0, snapshot.filesDone)
        assertEquals(1, snapshot.filesFailed)
        assertEquals(0L, snapshot.bytesDone)
        assertEquals(100L, snapshot.bytesTotal)
        tracker.error("Tanda terminada con 1 error.")
        assertEquals(UploadProgressPhase.ERROR, tracker.snapshot().phase)
    }

    @Test
    fun speedAndEtaOnlyWithEnoughConfirmedData() {
        var now = 1_000L
        val tracker = UploadProgressTracker(nowMs = { now }, publish = {})
        tracker.batch(filesTotal = 1, bytesTotal = 10_000)
        tracker.fileStarted("video.mp4", 10_000)
        tracker.fileProgress(1_000, 10_000)
        assertNull(tracker.snapshot().speedBytesPerSec)
        assertNull(tracker.snapshot().etaSec)
        now += 1_000L
        tracker.fileProgress(2_000, 10_000)
        assertNull(tracker.snapshot().speedBytesPerSec)
        now += 1_000L
        tracker.fileProgress(3_000, 10_000)
        val snapshot = tracker.snapshot()
        assertEquals(1_000L, snapshot.speedBytesPerSec)
        assertEquals(7L, snapshot.etaSec)
    }

    @Test
    fun waitingPausedAndUnknownSizeStates() {
        val tracker = UploadProgressTracker(nowMs = { 0L }, publish = {})
        tracker.waiting("Esperando Wi-Fi.")
        assertEquals(UploadProgressPhase.WAITING, tracker.snapshot().phase)
        assertTrue(tracker.snapshot().indeterminate)
        tracker.paused("Histórico pausado.")
        assertEquals(UploadProgressPhase.PAUSED, tracker.snapshot().phase)

        tracker.batch(filesTotal = 1, bytesTotal = 0)
        tracker.fileStarted("manual.pdf", 0)
        tracker.fileProgress(25, 100)
        val snapshot = tracker.snapshot()
        assertEquals(100L, snapshot.bytesTotal)
        assertEquals(25, snapshot.percent)
    }
}

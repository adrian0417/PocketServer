package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.albums.AlbumUploadLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionLogic
import es.redmidrive.app.gallery.SelectionState
import es.redmidrive.app.sync.UploadPipelineLogic
import es.redmidrive.app.sync.UploadProgressTracker
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemePreference

/**
 * v1.22.0: barra de selección 2 filas, «Seleccionar visibles» por
 * vista, destino álbum solo cliente y pipeline continuo de subida.
 */
class SelectionAlbumPerfTest {

    private fun file(id: String, trashed: Boolean = false) = DriveFile(
        id = id, name = "$id.jpg", folder = "", folderId = null,
        mime = "image/jpeg", size = 100, sha256 = "", status = "stored",
        favorite = false, hasThumbnail = true, hasPreview = false,
        createdAtSec = 1_796_947_200L, updatedAtSec = 1_796_947_200L,
        backedUpAtSec = null,
        deletedAtSec = if (trashed) 1_796_947_200L else null
    )

    @Test
    fun `seleccionar visibles en inicio usa recientes y destacados`() {
        // El adaptador paginado está vacío en Inicio: antes el botón
        // no seleccionaba nada.
        val ids = SelectionLogic.visibleSelectableIds(
            view = GalleryView.HOME,
            homeRecent = listOf(file("a"), file("b"), file("c", true)),
            homeStarred = listOf(file("b"), file("d")),
            loaded = emptyList()
        )
        assertEquals(listOf("a", "b", "d"), ids)
        val selection = SelectionState()
        selection.startWith("a")
        selection.selectVisible(ids)
        assertEquals(3, selection.count)
    }

    @Test
    fun `seleccionar visibles resto de vistas usa cargados sin papelera`() {
        val loaded = listOf(file("x"), file("y", true), file("x"))
        for (view in listOf(
            GalleryView.RECENT, GalleryView.TIMELINE,
            GalleryView.ALBUMS, GalleryView.FOLDERS,
            GalleryView.FAVORITES
        )) {
            assertEquals(
                view.name, listOf("x"),
                SelectionLogic.visibleSelectableIds(
                    view, listOf(file("home")), emptyList(), loaded)
            )
        }
        for (view in listOf(
            GalleryView.TRASH, GalleryView.SHARED,
            GalleryView.ACTIVITY, GalleryView.CLEANUP,
            GalleryView.OFFLINE
        )) {
            assertTrue(
                view.name,
                SelectionLogic.visibleSelectableIds(
                    view, listOf(file("home")), emptyList(), loaded)
                    .isEmpty()
            )
        }
    }

    @Test
    fun `barra seleccion contador cabe 320 a 840 con fuente grande`() {
        for (width in listOf(320, 360, 411, 600, 840)) {
            for (fontScale in listOf(0.85f, 1f, 1.3f, 1.6f)) {
                assertTrue(
                    "ancho $width fuente $fontScale: contador " +
                        SelectionLogic.BarLayout.counterWidthDp(
                            width, fontScale),
                    SelectionLogic.BarLayout.counterFits(width, fontScale)
                )
            }
        }
        // Rotación: landscape estrecho de alto pero ancho de sobra;
        // el modelo solo depende del ancho, como la fila real.
        assertTrue(SelectionLogic.BarLayout.counterFits(840, 1.6f))
        assertTrue(SelectionLogic.BarLayout.counterFits(600, 1.3f))
    }

    @Test
    fun `acciones seleccion una linea en orden con album y papelera`() {
        val labels = SelectionLogic.BarLayout.actionLabels(
            GalleryView.ALBUMS, inAlbum = true)
        assertEquals(
            listOf("Descargar", "Mover", "Borrar", "Más opciones"),
            labels.take(4))
        assertTrue(labels.contains("Seleccionar visibles"))
        assertTrue(labels.contains("Favorito"))
        assertTrue(labels.contains("Añadir a álbum"))
        assertTrue(labels.contains("Etiquetar"))
        assertTrue(labels.contains("Quitar del álbum"))
        assertEquals("Detalles", labels.last())
        // Temas: la barra usa tokens (claro/oscuro y paletas) sin
        // colores literales; el modelo de layout no depende del tema.
        for (palette in ThemePalette.entries) {
            for (mode in ThemePreference.entries) {
                assertTrue(palette.storageValue.isNotBlank())
                assertTrue(mode.storageValue.isNotBlank())
                assertEquals(
                    labels,
                    SelectionLogic.BarLayout.actionLabels(
                        GalleryView.ALBUMS, inAlbum = true)
                )
            }
        }
    }

    @Test
    fun `identidad cola manual incluye carpeta album y version`() {
        val base = AlbumUploadLogic.manualIdentity(
            "content://a", "folder1", "album1", null)
        assertEquals(
            base,
            AlbumUploadLogic.manualIdentity(
                "content://a", "folder1", "album1", null)
        )
        assertFalse(
            base == AlbumUploadLogic.manualIdentity(
                "content://a", "folder1", "album2", null))
        assertFalse(
            base == AlbumUploadLogic.manualIdentity(
                "content://a", null, "album1", null))
        assertFalse(
            base == AlbumUploadLogic.manualIdentity(
                "content://a", "folder1", null, null))
        assertFalse(
            base == AlbumUploadLogic.manualIdentity(
                "content://a", "folder1", "album1", "file9"))
    }

    @Test
    fun `decision album tras subida y clasificacion de fallos`() {
        assertEquals(
            AlbumUploadLogic.AddOutcome.NO_ALBUM,
            AlbumUploadLogic.outcomeBeforeDone(null, "f1"))
        assertEquals(
            AlbumUploadLogic.AddOutcome.ADD_THEN_DONE,
            AlbumUploadLogic.outcomeBeforeDone("album1", "f1"))
        assertEquals(
            AlbumUploadLogic.AddOutcome.RETRY_NO_FILE_ID,
            AlbumUploadLogic.outcomeBeforeDone("album1", null))
        assertEquals(
            AlbumUploadLogic.AddOutcome.RETRY_NO_FILE_ID,
            AlbumUploadLogic.outcomeBeforeDone("album1", ""))
        assertEquals(
            AlbumUploadLogic.AddFailure.TERMINAL_ALBUM_GONE,
            AlbumUploadLogic.classifyAddFailure(404))
        for (code in listOf(0, 401, 409, 500, 503)) {
            assertEquals(
                AlbumUploadLogic.AddFailure.RETRYABLE,
                AlbumUploadLogic.classifyAddFailure(code))
        }
    }

    @Test
    fun `pendiente album nunca sobrevive a generico version o cancel`() {
        for (event in AlbumUploadLogic.PendingEvent.entries) {
            assertFalse(AlbumUploadLogic.pendingAlbumSurvives(event))
        }
        assertEquals(
            "Raíz · álbum «Viaje»",
            AlbumUploadLogic.destinationLabel("Raíz", "Viaje"))
        assertEquals(
            "Pictures", AlbumUploadLogic.destinationLabel("Pictures", null))
    }

    @Test
    fun `pipeline tandas encadenadas sin backoff si no hay fallos`() {
        // Quedan 200 tras una tanda de 50 sin fallos: seguir en el
        // mismo Worker (antes: retry con backoff y muerte a los 5).
        assertEquals(
            UploadPipelineLogic.NextStep.CONTINUE_IN_WORKER,
            UploadPipelineLogic.nextStep(
                remaining = 200, failedThisRun = 0,
                elapsedMs = 60_000, bytesThisRun = 100_000_000,
                budgetMs = UploadPipelineLogic.WORKER_BUDGET_MS,
                budgetBytes = UploadPipelineLogic.WORKER_BUDGET_BYTES)
        )
        // Presupuesto agotado sin fallos: continuación inmediata.
        assertEquals(
            UploadPipelineLogic.NextStep.CHAIN_CONTINUATION,
            UploadPipelineLogic.nextStep(
                remaining = 200, failedThisRun = 0,
                elapsedMs = UploadPipelineLogic.WORKER_BUDGET_MS,
                bytesThisRun = 0,
                budgetMs = UploadPipelineLogic.WORKER_BUDGET_MS,
                budgetBytes = UploadPipelineLogic.WORKER_BUDGET_BYTES)
        )
        // Con fallos sí hay retry con backoff, con tope.
        assertEquals(
            UploadPipelineLogic.NextStep.RETRY_WITH_BACKOFF,
            UploadPipelineLogic.nextStep(
                remaining = 10, failedThisRun = 1,
                elapsedMs = 0, bytesThisRun = 0,
                budgetMs = 1000, budgetBytes = 1000)
        )
        assertTrue(UploadPipelineLogic.shouldRetryWorker(1, 0))
        assertFalse(UploadPipelineLogic.shouldRetryWorker(1, 5))
        assertFalse(UploadPipelineLogic.shouldRetryWorker(0, 0))
        assertEquals(
            UploadPipelineLogic.NextStep.FINISH,
            UploadPipelineLogic.nextStep(
                remaining = 0, failedThisRun = 0,
                elapsedMs = 0, bytesThisRun = 0,
                budgetMs = 1000, budgetBytes = 1000)
        )
        assertEquals(
            UploadPipelineLogic.NextStep.FINISH,
            UploadPipelineLogic.nextStep(
                remaining = 50, failedThisRun = 0,
                elapsedMs = 0, bytesThisRun = 0,
                budgetMs = 1000, budgetBytes = 1000,
                cancelled = true)
        )
        assertEquals(2, UploadPipelineLogic.PARALLEL_FILES)
    }

    @Test
    fun `chunk adaptativo 4 a 8 MiB y vuelta ante lentitud o fallo`() {
        val mib = 1024 * 1024
        assertEquals(
            8 * mib,
            UploadPipelineLogic.nextChunkBytes(
                remainingBytes = 100L * mib,
                lastChunkBytes = 4 * mib, lastDurationMs = 800,
                lastFailed = false)
        )
        assertEquals(
            4 * mib,
            UploadPipelineLogic.nextChunkBytes(
                remainingBytes = 100L * mib,
                lastChunkBytes = 8 * mib, lastDurationMs = 25_000,
                lastFailed = false)
        )
        assertEquals(
            4 * mib,
            UploadPipelineLogic.nextChunkBytes(
                remainingBytes = 100L * mib,
                lastChunkBytes = 8 * mib, lastDurationMs = 800,
                lastFailed = true)
        )
        // Nunca más de lo que queda ni del máximo del servidor.
        assertEquals(
            1 * mib,
            UploadPipelineLogic.nextChunkBytes(
                remainingBytes = 1L * mib,
                lastChunkBytes = 8 * mib, lastDurationMs = 100,
                lastFailed = false)
        )
    }

    @Test
    fun `progreso dos archivos en paralelo suma bytes y velocidad`() {
        var now = 0L
        val tracker = UploadProgressTracker(
            nowMs = { now }, publish = {})
        tracker.batch(filesTotal = 2, bytesTotal = 400)
        tracker.fileStarted("a.jpg", 100, key = "a")
        tracker.fileStarted("b.jpg", 300, key = "b")
        tracker.fileProgress(100, 100, key = "a")
        now = 1_000
        tracker.fileProgress(100, 300, key = "b")
        var snapshot = tracker.snapshot()
        assertEquals(2, snapshot.activeFiles)
        assertEquals(200L, snapshot.bytesDone)
        assertTrue(snapshot.detailText().contains("2 archivos"))
        tracker.fileFinished(true, 100, key = "a")
        now = 3_000
        tracker.fileProgress(300, 300, key = "b")
        snapshot = tracker.snapshot()
        assertEquals(1, snapshot.activeFiles)
        assertEquals(400L, snapshot.bytesDone)
        assertTrue(snapshot.speedBytesPerSec != null)
        tracker.fileFinished(true, 300, key = "b")
        tracker.done("Todo sincronizado.")
        assertEquals(100, tracker.snapshot().percent)
    }

    @Test
    fun `diagnostico cuello con velocidad medida y continuacion`() {
        val text = UploadPipelineLogic.bottleneckText(
            UploadPipelineLogic.PhaseTimes(
                files = 50, deduplicated = 5,
                bytesTransferred = 100L * 1024 * 1024,
                hashMs = 5_000, transferMs = 50_000,
                totalMs = 60_000, failed = 0, remaining = 120)
        )
        assertTrue(text.contains("MiB/s"))
        assertTrue(text.contains("hash local"))
        assertTrue(text.contains("continúa sin espera"))
    }
}

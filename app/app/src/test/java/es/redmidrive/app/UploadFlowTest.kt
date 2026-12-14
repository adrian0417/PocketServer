package es.redmidrive.app

import es.redmidrive.app.albums.AlbumUploadLogic
import es.redmidrive.app.albums.UploadFlowLogic
import es.redmidrive.app.albums.UploadFlowLogic.Entry
import es.redmidrive.app.albums.UploadFlowLogic.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.47.2 (reporte de Adrian): «En subir a este álbum sale para
 * elegir carpeta cuando se debería poder elegir directamente un
 * archivo». Regresión del orden: SAF siempre primero; en álbum la
 * carpeta es opcional secundaria tras elegir archivos; en genérico
 * el destino va después de SAF; cancelar limpia el pendiente.
 */
class UploadFlowTest {

    @Test
    fun `album abre SAF directo sin pedir carpeta antes`() {
        val steps = UploadFlowLogic.steps(Entry.ALBUM)
        assertEquals(Step.SAF_PICK, steps.first())
        assertEquals(Step.SAF_PICK, UploadFlowLogic.firstStep(Entry.ALBUM))
        // La carpeta NO es paso obligatorio del flujo álbum.
        assertFalse(Step.FOLDER_DESTINATION in steps)
        assertFalse(Step.ALBUM_DESTINATION in steps)
        assertTrue(UploadFlowLogic.folderIsOptionalSecondary(Entry.ALBUM))
        // Tras SAF: confirmación con álbum fijado y encolar.
        assertEquals(
            listOf(Step.SAF_PICK, Step.ALBUM_CONFIRM, Step.ENQUEUE),
            steps)
        // Sin abrir la opción secundaria, destino físico = raíz.
        assertNull(UploadFlowLogic.defaultFolderId(Entry.ALBUM))
    }

    @Test
    fun `generico elige archivos antes que destino`() {
        val steps = UploadFlowLogic.steps(Entry.GENERIC)
        assertEquals(
            listOf(
                Step.SAF_PICK, Step.FOLDER_DESTINATION,
                Step.ALBUM_DESTINATION, Step.ENQUEUE),
            steps)
        assertTrue(
            steps.indexOf(Step.SAF_PICK) <
                steps.indexOf(Step.FOLDER_DESTINATION))
        assertFalse(UploadFlowLogic.folderIsOptionalSecondary(Entry.GENERIC))
    }

    @Test
    fun `nueva version SAF y encolar sin destino`() {
        assertEquals(
            listOf(Step.SAF_PICK, Step.ENQUEUE),
            UploadFlowLogic.steps(Entry.NEW_VERSION))
    }

    @Test
    fun `cancelar cualquier paso limpia el pendiente`() {
        for (step in Step.values()) {
            assertTrue(
                "cancelar $step debe limpiar",
                UploadFlowLogic.clearsPendingOnCancel(step))
        }
        // Y el álbum pendiente nunca sobrevive a cancelar SAF ni a
        // empezar otra subida (lógica previa, sigue vigente).
        assertFalse(AlbumUploadLogic.pendingAlbumSurvives(
            AlbumUploadLogic.PendingEvent.SAF_CANCELLED))
        assertFalse(AlbumUploadLogic.pendingAlbumSurvives(
            AlbumUploadLogic.PendingEvent.GENERIC_UPLOAD))
        assertFalse(AlbumUploadLogic.pendingAlbumSurvives(
            AlbumUploadLogic.PendingEvent.NEW_VERSION))
    }

    @Test
    fun `entrada al volver de SAF segun pendiente`() {
        // Álbum fijado antes de SAF -> confirmación álbum.
        assertEquals(
            Entry.ALBUM,
            UploadFlowLogic.entryForPending(null, "alb1"))
        // Sin nada pendiente -> genérico (destino tras SAF).
        assertEquals(
            Entry.GENERIC,
            UploadFlowLogic.entryForPending(null, null))
        assertEquals(
            Entry.GENERIC,
            UploadFlowLogic.entryForPending("", "  "))
        // Nueva versión manda y nunca arrastra álbum.
        assertEquals(
            Entry.NEW_VERSION,
            UploadFlowLogic.entryForPending("file9", "alb1"))
        assertEquals(
            Entry.NEW_VERSION,
            UploadFlowLogic.entryForPending("file9", null))
    }

    @Test
    fun `flujo album raiz por defecto y carpeta secundaria encola igual`() {
        // Confirmar sin tocar carpeta: raíz + álbum en la cola.
        val raiz = AlbumUploadLogic.manualIdentity(
            "content://foto/1",
            UploadFlowLogic.defaultFolderId(Entry.ALBUM), "alb1", null)
        // Elegir carpeta en la opción secundaria: otra identidad,
        // mismo álbum destino; tras subir se añade al álbum.
        val conCarpeta = AlbumUploadLogic.manualIdentity(
            "content://foto/1", "pic", "alb1", null)
        assertFalse(raiz == conCarpeta)
        assertEquals(
            "Raíz · álbum «Viaje»",
            AlbumUploadLogic.destinationLabel("Raíz", "Viaje"))
        assertEquals(
            AlbumUploadLogic.AddOutcome.ADD_THEN_DONE,
            AlbumUploadLogic.outcomeBeforeDone("alb1", "file9"))
    }
}

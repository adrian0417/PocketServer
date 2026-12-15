package es.redmidrive.app

import es.redmidrive.app.gallery.PhotoViewerLogic
import es.redmidrive.app.i18n.I18n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Visor foto entera + detalle EN + PocketServer en Ajustes (v1.63.0). */
class PhotoViewerTest {

    @Test fun zoomClampAndDoubleTap() {
        assertEquals(1f, PhotoViewerLogic.clampScale(0.5f), 0f)
        assertEquals(5f, PhotoViewerLogic.clampScale(9f), 0f)
        assertEquals(2.5f, PhotoViewerLogic.doubleTapTarget(1f), 0f)
        assertEquals(1f, PhotoViewerLogic.doubleTapTarget(2.5f), 0f)
        assertFalse(PhotoViewerLogic.isZoomed(1f))
        assertTrue(PhotoViewerLogic.isZoomed(1.5f))
    }

    @Test fun swipeOnlyAtFitAndHorizontal() {
        val th = 64f
        assertEquals(1, PhotoViewerLogic.swipeDirection(-100f, 10f, 1f, th))
        assertEquals(-1, PhotoViewerLogic.swipeDirection(100f, 10f, 1f, th))
        assertEquals(0, PhotoViewerLogic.swipeDirection(-30f, 0f, 1f, th))
        assertEquals(0, PhotoViewerLogic.swipeDirection(-100f, 90f, 1f, th))
        // Con zoom el arrastre es pan, nunca cambio de foto.
        assertEquals(0, PhotoViewerLogic.swipeDirection(-200f, 0f, 2f, th))
    }

    @Test fun neighborClampedAndContextFilters() {
        assertEquals(0, PhotoViewerLogic.neighborIndex(0, -1, 5))
        assertEquals(4, PhotoViewerLogic.neighborIndex(4, 1, 5))
        assertEquals(3, PhotoViewerLogic.neighborIndex(2, 1, 5))
        val files = listOf("img", "vid", "img-trash", "img2")
        val ctx = PhotoViewerLogic.contextPhotos(
            files,
            { it.startsWith("img") },
            { it.endsWith("trash") })
        assertEquals(listOf("img", "img2"), ctx)
    }

    @Test fun detailLinesEnglishNoMix() {
        fun en(s: String) = I18n.translateUiText(s, "en")
        assertEquals("Image JPG", en("Imagen JPG"))
        assertEquals("capture date", en("fecha de captura"))
        assertEquals("Dimensions: 4096 × 3072 px",
            en("Dimensiones: 4096 × 3072 px"))
        assertEquals("Updated: 12/11/2026 19:46",
            en("Actualizado: 12/11/2026 19:46"))
        assertEquals("Starred: no", en("Favorito: no"))
        assertEquals("Starred: yes", en("Favorito: sí"))
        assertEquals("Version: 1 of 1 in history",
            en("Versión: 1 de 1 en el historial"))
        assertEquals("External backup: pending",
            en("Copia externa: pendiente"))
        assertEquals("Size: 4.9 MB · image/jpeg",
            en("Tamaño: 4.9 MB · image/jpeg"))
        assertEquals("Date source: file name",
            en("Fuente de la fecha: nombre"))
        // Bloque completo multilínea como el de la captura.
        val block = listOf(
            "Tamaño: 4.9 MB · image/jpeg",
            "Dimensiones: 4096 × 3072 px",
            "Actualizado: 12/11/2026 19:46",
            "Favorito: no",
            "Versión: 1 de 1 en el historial",
            "Copia externa: pendiente"
        ).joinToString("\n") { en(it) }
        assertFalse(block.contains("Dimensiones"))
        assertFalse(block.contains("pendiente"))
        assertFalse(block.contains("historial"))
    }

    @Test fun settingsPlatformIsPocketServer() {
        fun en(s: String) = I18n.translateUiText(s, "en")
        assertEquals(
            "PocketServer connection, upload, appearance and " +
                "security. Tap a section to expand it.",
            en("Conexión, subida, apariencia y seguridad de " +
                "PocketServer. Toca una sección para desplegarla."))
        assertEquals("PocketServer URL (manual fallback)",
            en("URL del servidor PocketServer (respaldo manual)"))
        assertEquals("Find PocketServer", en("Buscar PocketServer"))
        assertEquals("Close viewer", I18n.t("viewer.close", "en"))
        assertEquals("Cerrar visor", I18n.t("viewer.close", "es"))
    }
}

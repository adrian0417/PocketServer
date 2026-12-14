package es.redmidrive.app

import es.redmidrive.app.gallery.GalleryDensity
import es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.i18n.I18n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresión captura Adrian v1.47.4: textos dinámicos de Galería
 * asignados tras translateTree quedaban en español con English.
 */
class I18nGalleryDynamicTest {
    private fun en(text: String) = I18n.translateUiText(text, "en")

    @Test
    fun screenshotStringsTranslateWhole() {
        assertEquals("Explore", en("Explorar"))
        assertEquals(
            "Recent, Starred, Activity…",
            en(GalleryNavigationScaffoldLogic.exploreSummary(
                GalleryView.HOME)))
        assertEquals(
            "Medium grid · Upload ↓ · No filters",
            en(GalleryNavigationScaffoldLogic.toolsSummary(
                GalleryLayout.GRID, FileSort.UPLOADED_DESC,
                AdvancedSearch(), "", GalleryDensity.MEDIUM)))
        assertEquals(
            "Uploading 7 · 12.0 MB of 36.8 MB",
            en("Subiendo 7 · 12.0 MB de 36.8 MB"))
        assertEquals("Upload", en("Subir"))
        assertEquals(
            "Upload a file to NestStore",
            en("Subir un archivo a NestStore"))
    }

    @Test
    fun scaffoldChipsAndStatusVariantsTranslate() {
        val cases = mapOf(
            "Actual: Limpieza" to "Current: Cleanup",
            "Cuadrícula pequeña · Fecha ↓ · 1 filtro" to
                "Small grid · Date ↓ · 1 filter",
            "Lista · Nombre A–Z · 2 filtros" to
                "List · Name A–Z · 2 filters",
            "Sincronizado · 710 archivos" to "Synced · 710 files",
            "710 archivos · Subiendo 7 · 12.0 MB/36.8 MB" to
                "710 files · Uploading 7 · 12.0 MB/36.8 MB",
            "Filtros (2)" to "Filters (2)",
            "Tamaño: Mediana" to "Size: Medium",
            "Explorar, Recientes, Destacados, Actividad…. " +
                "Sección plegada; toca para desplegar." to
                "Explore, Recent, Starred, Activity…. " +
                "Section collapsed; tap to expand.",
            "Subir archivos nuevos al álbum Vacaciones" to
                "Upload new files to the album Vacaciones"
        )
        for ((es, expected) in cases) {
            assertEquals(es, expected, en(es))
            assertFalse(expected, I18n.hasSpanishResidual(
                expected.replace("Vacaciones", "Holidays")))
        }
    }

    @Test
    fun repeatedDynamicTextsStayFastAndIdempotent() {
        val texts = listOf(
            "Explorar",
            "Recientes, Destacados, Actividad…",
            "Cuadrícula mediana · Subida ↓ · Sin filtros",
            "Subiendo 7 · 12.0 MB de 36.8 MB",
            "Subir"
        )
        val expected = texts.map { en(it) }
        val start = System.nanoTime()
        repeat(500) {
            assertEquals(expected, texts.map { en(it) })
            assertEquals(expected, expected.map { en(it) })
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("dinámicos repetidos ${elapsedMs} ms",
            elapsedMs < 2_000)
    }
}

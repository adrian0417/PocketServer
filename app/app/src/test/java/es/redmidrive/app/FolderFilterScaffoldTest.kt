package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scaffold plegable del filtro de carpetas (v1.12.2). */
class FolderFilterScaffoldTest {

    @Test
    fun collapsedByDefaultAndToggleRoundTrips() {
        assertFalse(FolderFilterScaffoldLogic.DEFAULT_EXPANDED)
        assertTrue(FolderFilterScaffoldLogic.toggled(false))
        assertFalse(FolderFilterScaffoldLogic.toggled(true))
        assertEquals("▸", FolderFilterScaffoldLogic.chevron(false))
        assertEquals("▾", FolderFilterScaffoldLogic.chevron(true))
    }

    @Test
    fun headerSummaryAllExcept() {
        assertEquals(
            "Todas excepto… · sin carpetas excluidas",
            FolderFilterScaffoldLogic.headerSummary(UploadFilterConfig())
        )
        val config = UploadFilterConfig(
            folderMode = FolderMode.ALL_EXCEPT,
            includedFolders = setOf("DCIM/Camera/RAW"),
            excludedFolders = setOf("Pictures/Screenshots", "Download")
        )
        assertEquals(
            "Todas excepto… · 2 excluida(s) · 1 incluida(s) puntual(es)",
            FolderFilterScaffoldLogic.headerSummary(config)
        )
    }

    @Test
    fun headerSummaryOnlySelected() {
        val empty = UploadFilterConfig(folderMode = FolderMode.ONLY_SELECTED)
        assertEquals(
            "Solo elegidas · ninguna carpeta activa",
            FolderFilterScaffoldLogic.headerSummary(empty)
        )
        val config = empty.copy(
            includedFolders = setOf("DCIM/Camera", "Pictures/Dibujos"),
            excludedFolders = setOf("DCIM/Camera/Privado")
        )
        assertEquals(
            "Solo elegidas · 2 carpeta(s) activa(s) · 1 excluida(s)",
            FolderFilterScaffoldLogic.headerSummary(config)
        )
    }

    @Test
    fun collapsedHeaderMeasuresStayCompactAtEveryWidth() {
        // Regresión v1.12.2: chevron MATCH_PARENT dejaba los textos a
        // 0 px y la cabecera crecía a pantalla completa. Icono y
        // chevron fijos dejan texto útil incluso a 320 dp, y la
        // cabecera plegada queda acotada a una fila compacta.
        for ((width, padding) in listOf(
            320 to 12, 360 to 16, 411 to 16, 600 to 16, 840 to 16
        )) {
            val textWidth = FolderFilterScaffoldLogic.headerTextWidthDp(
                width, padding
            )
            assertTrue("ancho $width", textWidth >= 180)
        }
        assertTrue(FolderFilterScaffoldLogic.HEADER_MIN_HEIGHT_DP >= 56)
        assertTrue(
            FolderFilterScaffoldLogic.HEADER_MAX_COLLAPSED_DP in 64..96
        )
        assertEquals(2, FolderFilterScaffoldLogic.SUMMARY_MAX_LINES)
    }

    @Test
    fun foldingNeverAltersSavedRules() {
        // Plegar/desplegar es solo presentación: la config codificada
        // debe ser idéntica antes y después de cualquier secuencia.
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("DCIM/Camera"),
            excludedFolders = setOf("Pictures/Screenshots")
        )
        var expanded = FolderFilterScaffoldLogic.DEFAULT_EXPANDED
        repeat(5) { expanded = FolderFilterScaffoldLogic.toggled(expanded) }
        assertTrue(expanded)
        assertEquals(
            config.encode(),
            UploadFilterConfig.decode(config.encode()).encode()
        )
        assertTrue(
            FolderFilterScaffoldLogic.accessibilityLabel(config, expanded)
                .contains("desplegada")
        )
        assertTrue(
            FolderFilterScaffoldLogic.accessibilityLabel(config, false)
                .contains("plegada")
        )
    }
}

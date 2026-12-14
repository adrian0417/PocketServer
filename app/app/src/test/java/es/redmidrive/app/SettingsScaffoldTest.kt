package es.redmidrive.app

import es.redmidrive.app.settings.SettingsScaffoldLogic
import es.redmidrive.app.settings.SettingsScaffoldLogic.Section
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ajustes en scaffolds (v1.30.0): once secciones por uso con
 * resumen, estado plegado persistente exacto, buscador ligero que
 * no reescribe lo guardado y cabecera responsive con chevron fijo.
 */
class SettingsScaffoldTest {

    @Test
    fun `once secciones en orden de uso con ids unicos`() {
        assertEquals(
            listOf(
                "Conexión y servidor",
                "Sincronización y subida",
                "Galería y apariencia",
                "Análisis local",
                "Seguridad y dispositivos",
                "Familia y permisos",
                "Experiencia",
                "Servicios",
                "Clúster doméstico",
                "Almacenamiento, copias y fiabilidad",
                "Avanzado y diagnóstico"
            ),
            SettingsScaffoldLogic.sections.map { it.title }
        )
        assertEquals(
            11,
            SettingsScaffoldLogic.sections.map { it.id }.toSet().size
        )
        // Lo destructivo vive al final de Almacenamiento, lejos del
        // uso diario: ninguna sección posterior lo contiene.
        assertTrue(
            SettingsScaffoldLogic.sections.indexOf(Section.STORAGE) >
                SettingsScaffoldLogic.sections.indexOf(Section.SYNC)
        )
    }

    @Test
    fun `primera vez solo conexion desplegada`() {
        assertEquals(
            setOf(Section.CONNECTION),
            SettingsScaffoldLogic.decodeExpanded(null)
        )
        assertTrue(SettingsScaffoldLogic.defaultExpanded(
            Section.CONNECTION))
        assertFalse(SettingsScaffoldLogic.defaultExpanded(
            Section.STORAGE))
    }

    @Test
    fun `persistencia ida y vuelta exacta incluido todo plegado`() {
        val expanded = setOf(Section.SYNC, Section.GALLERY, Section.STORAGE)
        assertEquals(
            expanded,
            SettingsScaffoldLogic.decodeExpanded(
                SettingsScaffoldLogic.encodeExpanded(expanded)
            )
        )
        // Todo plegado es elección válida y se respeta al reabrir.
        assertEquals(
            emptySet<Section>(),
            SettingsScaffoldLogic.decodeExpanded(
                SettingsScaffoldLogic.encodeExpanded(emptySet())
            )
        )
        // Ids desconocidos (versión futura) se ignoran sin romper.
        assertEquals(
            setOf(Section.SYNC),
            SettingsScaffoldLogic.decodeExpanded(
                "sincronizacion,seccion_futura"
            )
        )
    }

    @Test
    fun `alternar una seccion no toca las demas`() {
        val before = setOf(Section.CONNECTION, Section.SYNC, Section.STORAGE)
        val after = SettingsScaffoldLogic.toggle(before, Section.SYNC)
        assertEquals(setOf(Section.CONNECTION, Section.STORAGE), after)
        assertEquals(
            before, SettingsScaffoldLogic.toggle(after, Section.SYNC)
        )
        // Reabrir tras reinicio: lo guardado vuelve tal cual.
        assertEquals(
            after,
            SettingsScaffoldLogic.decodeExpanded(
                SettingsScaffoldLogic.encodeExpanded(after)
            )
        )
    }

    @Test
    fun `buscador sin acentos por titulo resumen y palabras clave`() {
        assertTrue(SettingsScaffoldLogic.matches(
            Section.CONNECTION, "", "conexion"))
        assertTrue(SettingsScaffoldLogic.matches(
            Section.SYNC, "Subida automática activada", "filtros"))
        assertTrue(SettingsScaffoldLogic.matches(
            Section.ANALYSIS, "", "OCR"))
        assertTrue(SettingsScaffoldLogic.matches(
            Section.SECURITY, "", "revocar dispositivo"))
        assertTrue(SettingsScaffoldLogic.matches(
            Section.STORAGE, "", "papelera"))
        assertTrue(SettingsScaffoldLogic.matches(
            Section.ADVANCED, "Versión 1.30.0", "diagnostico"))
        assertFalse(SettingsScaffoldLogic.matches(
            Section.SERVICES, "", "papelera"))
        // AND entre palabras: una que no aparece descarta.
        assertFalse(SettingsScaffoldLogic.matches(
            Section.SECURITY, "", "revocar papelera"))
        // Consulta vacía: todo visible.
        assertEquals(
            SettingsScaffoldLogic.sections,
            SettingsScaffoldLogic.visibleSections(emptyMap(), "  ")
        )
        assertEquals(
            listOf(Section.STORAGE),
            SettingsScaffoldLogic.visibleSections(
                emptyMap(), "vaciar papelera"
            )
        )
    }

    @Test
    fun `buscar despliega temporal sin reescribir lo guardado`() {
        val persisted = setOf(Section.CONNECTION)
        // Con búsqueda, la coincidente se ve desplegada…
        assertTrue(SettingsScaffoldLogic.effectiveExpanded(
            persisted, Section.STORAGE, "papelera", ""))
        assertFalse(SettingsScaffoldLogic.effectiveExpanded(
            persisted, Section.SYNC, "papelera", ""))
        // …y al borrar la búsqueda vuelve el estado persistido.
        assertFalse(SettingsScaffoldLogic.effectiveExpanded(
            persisted, Section.STORAGE, "", ""))
        assertTrue(SettingsScaffoldLogic.effectiveExpanded(
            persisted, Section.CONNECTION, "", ""))
    }

    @Test
    fun `buscador encuentra fiabilidad en espanol e ingles`() {
        // Resumen real de la sección: no menciona fiabilidad, así
        // que el acierto viene del título/palabras clave, no de él.
        val summary = "Caché offline activada · copias y papelera"
        val queries = listOf(
            // ES, con y sin acentos.
            "fiabilidad", "integridad", "copia externa",
            "restauración", "restauracion", "migración",
            "expansión", "ensayo de restauración",
            // EN.
            "reliability", "integrity", "external copy",
            "external backup", "restore", "restoration",
            "migration", "expansion"
        )
        for (query in queries) {
            assertTrue(
                query,
                SettingsScaffoldLogic.matches(
                    Section.STORAGE, summary, query
                )
            )
            // Sin resumen también: las palabras clave bastan.
            assertTrue(
                query,
                SettingsScaffoldLogic.matches(Section.STORAGE, "", query)
            )
        }
        // Los términos de fiabilidad señalan solo a Almacenamiento:
        // ninguna otra sección compite por ellos.
        for (query in listOf(
            "fiabilidad", "integridad", "copia externa",
            "restauración", "migración", "expansión",
            "reliability", "integrity", "external copy",
            "restore", "migration", "expansion"
        )) {
            assertEquals(
                query,
                listOf(Section.STORAGE),
                SettingsScaffoldLogic.visibleSections(
                    mapOf(Section.STORAGE to summary), query
                )
            )
        }
    }

    @Test
    fun `buscar fiabilidad despliega almacenamiento sin persistir`() {
        val persisted = setOf(Section.CONNECTION)
        val summary = "Caché offline pausada · copias y papelera"
        for (query in listOf("fiabilidad", "reliability", "integridad")) {
            assertTrue(
                query,
                SettingsScaffoldLogic.effectiveExpanded(
                    persisted, Section.STORAGE, query, summary
                )
            )
            assertFalse(
                query,
                SettingsScaffoldLogic.effectiveExpanded(
                    persisted, Section.SERVICES, query, ""
                )
            )
        }
        // Al borrar la búsqueda vuelve lo persistido: Almacenamiento
        // no quedó desplegado por haberlo buscado.
        assertFalse(SettingsScaffoldLogic.effectiveExpanded(
            persisted, Section.STORAGE, "", summary))
    }

    @Test
    fun `fiabilidad visible en titulo y ancla con ruta completa`() {
        // Título de sección: visible con la sección plegada.
        assertTrue(Section.STORAGE.title.contains(
            "fiabilidad", ignoreCase = true))
        // Ancla del bloque Fiabilidad: id estable y etiqueta con
        // la ruta Ajustes → Almacenamiento… → Fiabilidad y temas.
        assertEquals(
            "ajustes-fiabilidad",
            SettingsScaffoldLogic.RELIABILITY_ANCHOR_ID
        )
        val label = SettingsScaffoldLogic.RELIABILITY_ANCHOR_LABEL
        for (term in listOf(
            "Fiabilidad", "Almacenamiento", "integridad",
            "copia externa", "restauración", "migración", "expansión"
        )) {
            assertTrue(term, label.contains(term, ignoreCase = true))
        }
        // La etiqueta accesible de la cabecera lleva título+resumen.
        val header = SettingsScaffoldLogic.accessibilityLabel(
            Section.STORAGE,
            "Caché offline activada · copias y papelera",
            expanded = false
        )
        assertTrue(header.contains("fiabilidad", ignoreCase = true))
        assertTrue(header.contains("Caché offline activada"))
    }

    @Test
    fun `cabecera responsive chevron fijo y texto con ancho`() {
        // Anchos reales (compacto/medio/expandido) y fuente grande:
        // el bloque título+resumen nunca queda a 0 dp.
        for (width in listOf(320, 360, 411, 600, 840)) {
            val textWidth = SettingsScaffoldLogic.headerTextWidthDp(
                width, paddingDp = 16
            )
            assertTrue("$width -> $textWidth", textWidth > 120)
        }
        assertEquals(32, SettingsScaffoldLogic.CHEVRON_WIDTH_DP)
        assertEquals(40, SettingsScaffoldLogic.ICON_SIZE_DP)
        assertTrue(SettingsScaffoldLogic.HEADER_MIN_HEIGHT_DP >= 56)
        assertEquals("▸", SettingsScaffoldLogic.chevron(false))
        assertEquals("▾", SettingsScaffoldLogic.chevron(true))
        assertTrue(SettingsScaffoldLogic.toggled(false))
        assertFalse(SettingsScaffoldLogic.toggled(true))
    }

    @Test
    fun `etiqueta accesible con titulo resumen y estado`() {
        val label = SettingsScaffoldLogic.accessibilityLabel(
            Section.SYNC, "Subida automática activada", expanded = false
        )
        assertTrue(label.contains("Sincronización y subida"))
        assertTrue(label.contains("Subida automática activada"))
        assertTrue(label.contains("plegada"))
    }
}

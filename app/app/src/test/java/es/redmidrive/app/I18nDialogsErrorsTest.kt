package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.i18n.I18n
import java.io.File

/** v1.48.0: diálogos traducidos al mostrar y errores sin JSON. */
class I18nDialogsErrorsTest {

    @Test
    fun dialogTextsTranslate() {
        fun en(s: String) = I18n.translateUiText(s, "en")
        assertEquals("Cancel", en("Cancelar"))
        assertFalse(I18n.hasSpanishResidual(
            en("Añadir a álbum (ya en el Drive)")))
        assertFalse(I18n.hasSpanishResidual(
            en("Mover 3 archivo(s) a carpeta")))
        assertFalse(I18n.hasSpanishResidual(
            en("Vaciar la papelera")))
    }

    @Test
    fun friendlyErrorNeverRawJson() {
        val previous = I18n.current
        try {
            I18n.current = "en"
            val out = UiLogic.friendlyError(
                """{"error":"boom","token":"x"}""")
            assertFalse(out.contains("{"))
            assertFalse(out.contains("boom"))
            I18n.current = "es"
            val outEs = UiLogic.friendlyError("[1,2,3]")
            assertFalse(outEs.contains("["))
        } finally {
            I18n.current = previous
        }
    }

    @Test
    fun noDialogShownWithoutTranslation() {
        // Inventario: ningún .show() de diálogo sin traducir en el
        // código (Toast excluido). La ruta del árbol de tests es
        // relativa al proyecto en la build manual.
        val roots = listOf(
            File("app/src/main/java"),
            File("src/main/java")
        ).filter { it.isDirectory }
        if (roots.isEmpty()) return
        val offenders = mutableListOf<String>()
        roots.first().walkTopDown()
            .filter { it.extension == "kt" && it.name != "UiKit.kt" }
            .forEach { file ->
                val lines = file.readLines()
                lines.forEachIndexed { index, line ->
                    val context = lines.subList(
                        maxOf(0, index - 3), index + 1
                    ).joinToString(" ")
                    if (".show()" in line &&
                        "Toast" !in context &&
                        "LENGTH_" !in context
                    ) {
                        offenders += "${file.name}:${index + 1}"
                    }
                }
            }
        assertTrue(offenders.joinToString(), offenders.isEmpty())
    }
}

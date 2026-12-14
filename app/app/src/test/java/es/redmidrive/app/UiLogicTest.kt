package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lógica pura del rediseño v1.7.0: contraste, breadcrumb, errores, pasos. */
class UiLogicTest {

    @Test
    fun `contraste AA en pares principales claro y oscuro`() {
        for (theme in listOf(UiKit.lightTheme, UiKit.darkTheme)) {
            assertTrue(UiLogic.contrastRatio(theme.onSurface, theme.surface) >= 4.5)
            assertTrue(UiLogic.contrastRatio(theme.onBackground, theme.background) >= 4.5)
            assertTrue(UiLogic.contrastRatio(theme.muted, theme.surface) >= 4.5)
            assertTrue(UiLogic.contrastRatio(theme.onPrimary, theme.primary) >= 4.5)
            assertTrue(
                UiLogic.contrastRatio(
                    theme.onPrimaryContainer, theme.primaryContainer
                ) >= 4.5
            )
            assertTrue(UiLogic.contrastRatio(theme.danger, theme.dangerContainer) >= 4.5)
            assertTrue(UiLogic.contrastRatio(theme.warning, theme.warningContainer) >= 4.5)
            assertTrue(UiLogic.contrastRatio(theme.success, theme.successContainer) >= 4.5)
            // Primario como texto/icono y muted sobre fondos reales:
            // en oscuro el azul de relleno no llegaba a AA como texto.
            assertTrue(
                UiLogic.contrastRatio(theme.primaryText, theme.surface) >= 4.5
            )
            assertTrue(
                UiLogic.contrastRatio(theme.primaryText, theme.background) >= 4.5
            )
            assertTrue(
                UiLogic.contrastRatio(theme.muted, theme.background) >= 4.5
            )
            assertTrue(
                UiLogic.contrastRatio(theme.muted, theme.surfaceVariant) >= 4.5
            )
            assertTrue(
                UiLogic.contrastRatio(theme.onSurface, theme.surfaceVariant) >= 4.5
            )
        }
    }

    @Test
    fun `breadcrumb legible y raiz`() {
        assertEquals(
            "Pictures › Gallery › owner › Mis dibujos",
            UiLogic.breadcrumb("Pictures/Gallery/owner/Mis dibujos")
        )
        assertEquals("Raíz", UiLogic.breadcrumb(""))
        assertEquals("Raíz", UiLogic.breadcrumb("/"))
    }

    @Test
    fun `errores tecnicos se traducen a accionables`() {
        assertTrue(UiLogic.friendlyError("HTTP 401").contains("frase de paso"))
        assertTrue(
            UiLogic.friendlyError("Sin conexión con el servidor")
                .contains("Wi-Fi")
        )
        assertTrue(UiLogic.friendlyError("413 quota").contains("cuota"))
        assertTrue(UiLogic.friendlyError(null).isNotBlank())
        // Mensajes ya claros del servidor se conservan.
        assertEquals(
            "Ya hay un paquete listo.",
            UiLogic.friendlyError("Ya hay un paquete listo.")
        )
    }

    @Test
    fun `paso actual del flujo de copias`() {
        assertEquals(1, UiLogic.backupStep(false, false, false))
        assertEquals(2, UiLogic.backupStep(true, false, false))
        assertEquals(3, UiLogic.backupStep(true, true, false))
        assertEquals(3, UiLogic.backupStep(false, false, true))
    }

    @Test
    fun `indicador de chips sin fade segun scroll y ancho`() {
        // Todo cabe (pantalla ancha): sin indicador.
        assertFalse(UiLogic.chipMoreIndicatorVisible(0, 800, 600))
        assertFalse(UiLogic.chipMoreIndicatorVisible(0, 600, 600))
        // Inicio con overflow: hay más a la derecha.
        assertTrue(UiLogic.chipMoreIndicatorVisible(0, 360, 520))
        // Mitad del scroll: sigue habiendo más.
        assertTrue(UiLogic.chipMoreIndicatorVisible(80, 360, 520))
        // Final exacto: «Actualizar» completo, indicador oculto.
        assertFalse(UiLogic.chipMoreIndicatorVisible(160, 360, 520))
        // Último píxel / overscroll: no parpadea.
        assertFalse(UiLogic.chipMoreIndicatorVisible(159, 360, 520))
        assertFalse(UiLogic.chipMoreIndicatorVisible(200, 360, 520))
        // Anchos degenerados (antes de medir): nunca visible.
        assertFalse(UiLogic.chipMoreIndicatorVisible(0, 0, 520))
    }

    @Test
    fun `progreso sin backup acotado`() {
        assertEquals(0, UiLogic.unbackedPermille(0, 100))
        assertEquals(500, UiLogic.unbackedPermille(50, 100))
        assertEquals(1000, UiLogic.unbackedPermille(500, 100))
        assertEquals(0, UiLogic.unbackedPermille(50, 0))
    }
}

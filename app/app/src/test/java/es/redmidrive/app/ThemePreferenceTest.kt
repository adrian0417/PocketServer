package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.gallery.GalleryStateSnapshot
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.SelectionState
import es.redmidrive.app.theme.ThemePreference
import es.redmidrive.app.theme.ThemeSelectorLogic

/** Selector de tema Sistema/Claro/Oscuro (v1.14.0). */
class ThemePreferenceTest {

    @Test
    fun `sistema sigue al sistema y claro oscuro fuerzan`() {
        assertFalse(ThemePreference.SYSTEM.resolveDark(systemDark = false))
        assertTrue(ThemePreference.SYSTEM.resolveDark(systemDark = true))
        assertFalse(ThemePreference.LIGHT.resolveDark(systemDark = true))
        assertFalse(ThemePreference.LIGHT.resolveDark(systemDark = false))
        assertTrue(ThemePreference.DARK.resolveDark(systemDark = false))
        assertTrue(ThemePreference.DARK.resolveDark(systemDark = true))
    }

    @Test
    fun `persistencia ida y vuelta y valor desconocido a sistema`() {
        for (preference in ThemePreference.values()) {
            assertEquals(
                preference,
                ThemePreference.decode(preference.storageValue)
            )
        }
        assertEquals(ThemePreference.SYSTEM, ThemePreference.decode(null))
        assertEquals(ThemePreference.SYSTEM, ThemePreference.decode(""))
        assertEquals(ThemePreference.SYSTEM, ThemePreference.decode("sepia"))
    }

    @Test
    fun `selector cabe en fila en anchos habituales y se apila si no`() {
        // 320 dp de ventana menos padding: fila con fuente normal.
        assertFalse(ThemeSelectorLogic.stackOptions(288, 1.0f))
        assertFalse(ThemeSelectorLogic.stackOptions(379, 1.0f))
        assertFalse(ThemeSelectorLogic.stackOptions(808, 1.3f))
        // Ventana muy estrecha o fuente enorme: apilado, sin recortes.
        assertTrue(ThemeSelectorLogic.stackOptions(200, 1.0f))
        assertTrue(ThemeSelectorLogic.stackOptions(288, 1.6f))
    }

    @Test
    fun `snapshot de galeria conserva vista y seleccion`() {
        val snapshot = GalleryStateSnapshot(
            viewName = GalleryView.ALBUMS.name,
            searchQuery = "playa",
            albumId = "a1",
            albumName = "Verano",
            selectedIds = listOf("f1", "f2"),
            firstVisibleRow = 7
        )
        assertEquals(GalleryView.ALBUMS, snapshot.view)
        assertEquals(listOf("f1", "f2"), snapshot.selectedIds)
        // Vista desconocida (versión futura): Inicio, nunca crash.
        assertEquals(
            GalleryView.HOME,
            GalleryStateSnapshot(viewName = "FUTURA").view
        )
        val selection = SelectionState()
        selection.restore(listOf("f1", "", "f2"))
        assertEquals(listOf("f1", "f2"), selection.selectedIds)
        assertTrue(selection.active)
    }
}

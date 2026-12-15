package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.c2.AccessibilityLogic
import es.redmidrive.app.c2.NotificationLogic
import es.redmidrive.app.experience.ExperienceLogic
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.i18n.LangPref

/** Bloque 5 fase 3 (v1.37.0): experiencia + idiomas ES/EN. */
class ExperienceI18nTest {

    @Test
    fun catalogKeyParityAndFallback() {
        assertEquals(I18n.STRINGS["es"]!!.keys,
            I18n.STRINGS["en"]!!.keys)
        assertTrue(I18n.STRINGS["es"]!!.size >= 80)
        for ((key, value) in I18n.STRINGS["en"]!!) {
            assertTrue(key, value.isNotBlank())
        }
        assertEquals("Home", I18n.t("nav.home", "en"))
        assertEquals("Inicio", I18n.t("nav.home", "fr"))
        assertEquals("clave.inexistente",
            I18n.t("clave.inexistente", "en"))
        assertEquals("en", I18n.resolve(LangPref.SYSTEM, "en-US"))
        assertEquals("es", I18n.resolve(LangPref.SYSTEM, "fr-FR"))
        assertEquals("es", I18n.resolve(LangPref.ES, "en-US"))
        assertEquals(LangPref.EN, LangPref.decode("en"))
        assertEquals(LangPref.SYSTEM, LangPref.decode("xx"))
        assertEquals(LangPref.SYSTEM, LangPref.decode(null))
    }

    @Test
    fun localFormatsPluralsAndErrors() {
        assertEquals("1.234", I18n.formatNumber(1234, "es"))
        assertEquals("1,234", I18n.formatNumber(1234, "en"))
        assertTrue(I18n.formatBytes(1536, "es").contains(","))
        assertTrue(I18n.formatBytes(1536, "en").contains("."))
        assertTrue(I18n.formatDate(1767225600, "es")
            .startsWith("01/01/2026") ||
            I18n.formatDate(1767225600, "es")
                .startsWith("31/12/2025"))
        assertTrue(I18n.formatDate(1767225600, "en")
            .startsWith("01/01/2026") ||
            I18n.formatDate(1767225600, "en")
                .startsWith("12/31/2025"))
        assertEquals("1 archivo", I18n.plural("files", 1, "es"))
        assertEquals("2 files", I18n.plural("files", 2, "en"))
        assertTrue(I18n.errorFor(401, locale = "en")
            .contains("credential", ignoreCase = true))
        assertTrue(I18n.errorFor(0, locale = "es")
            .contains("Wi-Fi"))
    }

    @Test
    fun longEnglishLayoutAndAccessibility() {
        val longEn = listOf("Upload now", "Global search",
            "Settings", "Backups")
        assertTrue(I18n.stackActions(320, 1.3f, longEn))
        assertTrue(I18n.stackActions(360, 1f, longEn))
        assertFalse(I18n.stackActions(900, 1f, listOf("Home")))
        assertEquals(1, I18n.serviceColumns(411, 1.3f))
        assertEquals(2, I18n.serviceColumns(700, 1f))
        assertEquals(3, I18n.serviceColumns(1000, 1f))
        assertEquals(56, I18n.minTouchDp(1.3f))
        assertEquals(48, I18n.minTouchDp(1f))
        assertEquals("Settings, on",
            I18n.a11yLabel("Settings", "on", "en"))
        // Nav: forma corta visible, completo para TalkBack.
        val tight = Responsive.Window(360, 800, 1.3f)
        assertEquals("Sincronizar",
            Responsive.navLabel("Sincronización", tight))
        assertEquals("Sync",
            Responsive.navLabel("Synchronization", tight))
        assertTrue(AccessibilityLogic.describe(true, 1.3f, "en")
            .contains("TalkBack"))
        assertTrue(AccessibilityLogic.describe(false, 1f, "es")
            .contains("TalkBack"))
    }

    @Test
    fun notificationsLocalized() {
        val en = NotificationLogic.evaluate(
            pendingUploads = 3, lastSyncMs = 1,
            nowMs = 1 + 25L * 3600 * 1000,
            serverFreeBytes = 10, backupReady = true,
            shareExpiringSoon = true, enabled = true, locale = "en")
        assertEquals(4, en.size)
        assertTrue(en[0].title.contains("stuck", ignoreCase = true))
        assertTrue(en[0].text.contains("3"))
        val es = NotificationLogic.evaluate(
            0, 0, 0, null, false, false, true, "es")
        assertTrue(es.isEmpty())
    }

    @Test
    fun experienceParsingAndGrouping() {
        val (services, actions) = ExperienceLogic.parseHome(mapOf(
            "services" to listOf(
                mapOf("id" to "drive", "name" to "Drive",
                    "description" to "Files",
                    "state_label" to "resident",
                    "installed" to true),
                mapOf("id" to "notas", "name" to "Notes",
                    "description" to "Text notes",
                    "state_label" to "stopped (starts on demand)",
                    "installed" to true,
                    "update_available" to true)),
            "quick_actions" to listOf(
                mapOf("id" to "search", "target" to "search",
                    "label" to "Search"),
                mapOf("id" to "sync", "target" to "sync",
                    "label" to "Sync"))))
        assertEquals(2, services.size)
        assertTrue(services[1].updateAvailable)
        assertEquals(1, actions.size)
        assertEquals("sync", actions[0].target)
        assertTrue(ExperienceLogic.serviceLine(services[1])
            .contains("Notes"))

        val groups = ExperienceLogic.parseSearch(mapOf(
            "groups" to listOf(
                mapOf("id" to "notes", "label" to "Notes",
                    "items" to listOf(mapOf(
                        "id" to 1, "text" to "Buy milk"))),
                mapOf("id" to "music", "label" to "Music",
                    "items" to listOf(mapOf(
                        "id" to "f1", "name" to "song.mp3",
                        "size_label" to "3.0 MB"))),
                mapOf("id" to "services", "label" to "Services",
                    "items" to listOf(mapOf(
                        "id" to "notas", "name" to "Notes",
                        "state_label" to "stopped"))))))
        assertEquals(listOf("services", "music", "notes"),
            groups.map { it.id })
        assertTrue(groups[1].lines[0].contains("song.mp3"))

        // Reserva local sin servidor: acciones completas ES/EN.
        assertEquals("Upload now",
            ExperienceLogic.localQuickActions("en")[0].label)
        assertEquals("Subir ahora",
            ExperienceLogic.localQuickActions("es")[0].label)
    }

    /** v1.47: capa ES->EN de UI hardcodeada (ajustes/galería). */
    @Test
    fun hardcodedUiDictionarySettingsGalleryHome() {
        fun en(text: String) = I18n.translateUiText(text, "en")
        // Ajustes: secciones scaffold, resúmenes, botones, switches.
        assertEquals("Connection and server",
            en("Conexión y servidor"))
        assertEquals("Gallery and appearance",
            en("Galería y apariencia"))
        assertEquals("Storage and backups",
            en("Almacenamiento y copias"))
        assertEquals("Automatic upload on · new photos only",
            en("Subida automática activada · solo fotos nuevas"))
        assertEquals("Default · System · medium photos",
            en("Predeterminada · Sistema · fotos mediana"))
        assertEquals("Save settings", en("Guardar configuración"))
        assertEquals("Pair this device",
            en("Emparejar este dispositivo"))
        assertEquals("Search Settings…", en("Buscar en Ajustes…"))
        assertEquals("Danger zone", en("Zona de riesgo"))
        // Galería / inicio / diálogos.
        assertEquals("Favourites", en("Favoritos"))
        assertEquals("Trash", en("Papelera"))
        assertEquals("Select visible", en("Seleccionar visibles"))
        assertEquals("Move to folder", en("Mover a carpeta"))
        assertEquals("Cancel", en("Cancelar"))
        assertEquals("Delete permanently",
            en("Borrar definitivamente"))
        assertEquals("Home by services", en("Inicio por servicios"))
        assertEquals("January 2026", en("enero 2026"))
        assertTrue(I18n.uiDictionarySize >= 400)
    }

    @Test
    fun hardcodedUiPatternsAndUserDataProtection() {
        fun en(text: String) = I18n.translateUiText(text, "en")
        // Dinámicos: conteos, nombres entre «», estados.
        assertEquals("12 files", en("12 archivos"))
        assertEquals("1 file", en("1 archivo"))
        assertEquals("3 of 10", en("3 de 10"))
        assertEquals("Revoke «Mi teléfono»",
            en("Revocar «Mi teléfono»"))
        assertEquals("Loading album files…",
            en("Cargando archivos del álbum…"))
        assertEquals("Error: Trash is empty.",
            en("Error: Papelera vacía."))
        assertEquals("Folder: Vacaciones 2026",
            en("Carpeta: Vacaciones 2026"))
        // Datos del usuario intactos: archivo, ruta, URL, álbum.
        assertEquals("foto-playa.jpg", en("foto-playa.jpg"))
        assertEquals("Cancelar.pdf", en("Cancelar.pdf"))
        assertEquals("/storage/emulated/0/DCIM",
            en("/storage/emulated/0/DCIM"))
        assertEquals("Mi álbum bonito", en("Mi álbum bonito"))
        assertTrue(I18n.looksLikeUserData("clip.mp4"))
        assertFalse(I18n.looksLikeUserData("Cancelar"))
        // Español = identidad; EN idempotente; desconocido intacto.
        assertEquals("Cancelar",
            I18n.translateUiText("Cancelar", "es"))
        assertEquals("Cancel", en(en("Cancelar")))
        assertEquals("Texto sin traducir xyz",
            en("Texto sin traducir xyz"))
    }
}

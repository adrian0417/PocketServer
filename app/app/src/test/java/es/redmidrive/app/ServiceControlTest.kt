package es.redmidrive.app

import es.redmidrive.app.experience.ExperienceLogic
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.ServiceControlLogic
import es.redmidrive.app.settings.ServiceEntry
import es.redmidrive.app.sync.UploadProgressPhase
import es.redmidrive.app.sync.UploadProgressSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServiceControlTest {
    private fun entry(
        id: String, status: String = "stopped",
        installed: Boolean = true, enabled: Boolean = true
    ) = ServiceEntry(
        id = id, name = id, description = "", status = status,
        healthy = status == "running", onDemand = id != "drive",
        autostart = id == "drive", idleStopSeconds = 300,
        memoryMb = 64, maxConcurrency = 2, proxyPath = "",
        lastError = "", installed = installed, enabled = enabled)

    @Test
    fun oneToggleFollowsServiceState() {
        assertEquals(ServiceControlLogic.PrimaryAction.START,
            ServiceControlLogic.primaryAction(entry("voz")))
        assertEquals(ServiceControlLogic.PrimaryAction.STOP,
            ServiceControlLogic.primaryAction(
                entry("voz", status = "running")))
        assertEquals(ServiceControlLogic.PrimaryAction.INSTALL,
            ServiceControlLogic.primaryAction(
                entry("voz", installed = false, enabled = false)))
        assertEquals(ServiceControlLogic.PrimaryAction.STARTING,
            ServiceControlLogic.primaryAction(entry("voz"), "start"))
        assertFalse(ServiceControlLogic.primaryEnabled(
            entry("voz"), "start"))
        assertEquals("Start", ServiceControlLogic.primaryLabel(
            entry("voz"), locale = "en"))
        assertEquals("Cerrar", ServiceControlLogic.primaryLabel(
            entry("voz", status = "running"), locale = "es"))
    }

    @Test
    fun runningServicesBecomeTabsWithoutDuplicatesOrDrive() {
        val tabs = ServiceControlLogic.runningTabs(listOf(
            entry("drive", status = "running"),
            entry("notas", status = "running"),
            entry("voz"),
            entry("asistente", status = "running"),
            entry("notas", status = "running")))
        assertEquals(listOf("notas", "asistente"),
            tabs.map { it.id })
    }

    @Test
    fun startupNavUsesFrameLayoutParamsInsideHorizontalScroll() {
        // Regresión v1.53.0: navBar vive dentro de un
        // HorizontalScrollView (FrameLayout). Asignarle unos
        // ViewGroup.LayoutParams genéricos hacía ClassCastException
        // al medir y la app crasheaba al abrir en el realme.
        val source = listOf(
            File("app/src/main/java/es/redmidrive/app/MainActivity.kt"),
            File("src/main/java/es/redmidrive/app/MainActivity.kt")
        ).first { it.isFile }.readText(Charsets.UTF_8)
        assertFalse(source.contains(
            "navBar.layoutParams = ViewGroup.LayoutParams"))
        assertFalse(source.contains(
            "addView(nav, ViewGroup.LayoutParams"))
        assertTrue(source.contains(
            "navBar.layoutParams = FrameLayout.LayoutParams"))
        assertTrue(source.contains(
            "addView(nav, FrameLayout.LayoutParams"))
    }

    @Test
    fun bottomNavOrderCapsuleAndNestStoreSync() {
        assertEquals(
            listOf("home", "service:voz", "service:notas",
                "neststore", "settings"),
            ServiceControlLogic.bottomNavOrder(
                listOf("voz", "notas", "voz", "drive")))
        assertTrue(ServiceControlLogic.hasColorIcon("drive"))
        assertTrue(ServiceControlLogic.hasColorIcon("voz"))
        assertTrue(ServiceControlLogic.hasColorIcon("notas"))
        assertFalse(ServiceControlLogic.hasColorIcon("asistente"))

        fun source(path: String): String = listOf(
            File("app/$path"), File(path)
        ).first { it.isFile }.readText(Charsets.UTF_8)
        val main = source(
            "src/main/java/es/redmidrive/app/MainActivity.kt")
        assertFalse(main.contains(
            "Triple(SCREEN_SYNC, I18n.t(\"nav.sync\")"))
        assertFalse(main.contains(
            "Triple(SCREEN_BACKUPS, I18n.t(\"nav.backups\")"))
        assertTrue(main.contains("serviceNavCapsule"))
        // Cápsula [servicios, NestStore]: NestStore dentro y los
        // servicios se insertan delante de él, nunca sueltos.
        assertTrue(main.contains(
            "SCREEN_GALLERY -> serviceNavCapsule.addView(item)"))
        assertTrue(main.contains(
            "serviceNavCapsule.addView(item, nestIndex)"))
        assertTrue(main.contains("dp(84)"))
        assertTrue(main.contains(
            "currentScreen == SCREEN_BACKUPS -> SCREEN_GALLERY") ||
            main.contains("SCREEN_BACKUPS -> SCREEN_GALLERY") ||
            main.contains(
                "currentScreen == SCREEN_BACKUPS) {\n" +
                    "            showScreen(SCREEN_GALLERY)"))
        assertTrue(main.contains("R.drawable.ic_service_neststore"))
        val home = source(
            "src/main/java/es/redmidrive/app/experience/Experience.kt")
        assertTrue(home.indexOf("home.services") <
            home.indexOf("home.quick_actions"))
        val ui = source("src/main/java/es/redmidrive/app/UiKit.kt")
        assertTrue(ui.contains("ScaleType.FIT_CENTER"))
        assertTrue(ui.contains("icon.clearColorFilter()"))
    }

    @Test
    fun homeQuickActionsHaveNoDuplicateSearch() {
        assertFalse(ExperienceLogic.localQuickActions("en")
            .any { it.id == "search" || it.target == "search" })
        val parsed = ExperienceLogic.parseHome(mapOf(
            "services" to emptyList<Any>(),
            "quick_actions" to listOf(
                mapOf("id" to "search", "target" to "search",
                    "label" to "Search"),
                mapOf("id" to "upload", "target" to "sync",
                    "label" to "Upload now"))))
        assertEquals(listOf("upload"),
            parsed.second.map { it.id })
    }

    @Test
    fun uploadEnglishIsWholeTemplateAndErrorIsNot100() {
        val uploading = UploadProgressSnapshot(
            phase = UploadProgressPhase.UPLOADING,
            message = "Subiendo 2 archivos en paralelo…",
            filesDone = 450, filesTotal = 4548,
            bytesDone = 1_400_000_000, bytesTotal = 2_200_000_000,
            activeFiles = 2, currentBytesDone = 0,
            currentBytesTotal = 4_200_000,
            speedBytesPerSec = 35_100_000, etaSec = 11,
            remainingAfterBatch = 458)
        assertEquals("Uploading to NestStore",
            uploading.title("en"))
        val detail = uploading.detailText("en")
        assertTrue(detail, detail.contains("in parallel"))
        assertFalse(detail, detail.contains("paralelo"))
        assertFalse(detail, detail.contains("Subiendo"))
        assertTrue(detail, detail.contains("1.3 GB of 2.0 GB"))

        val failed = uploading.copy(
            phase = UploadProgressPhase.ERROR,
            filesDone = 694, filesFailed = 6, filesTotal = 7073,
            bytesDone = 2_200_000_000, activeFiles = 0)
        assertEquals(99, failed.percent)
        assertEquals("Upload finished with errors",
            failed.title("en"))
        assertTrue(failed.detailText("en")
            .contains("Tap to review and retry in Sync"))
    }

    @Test
    fun originalDatesSummaryDoesNotMixLanguages() {
        val text = TakenAtReconcileLogic.displaySummary(
            "Fechas originales: 0 actualizados, 659 ya correctos, " +
                "99 no encontrados en el servidor.", "en")
        assertEquals(
            "Original dates: 0 updated, 659 already correct, " +
                "99 not found on the server.", text)
        assertEquals("NestStore", I18n.t("service.drive", "en"))
        assertTrue(I18n.t("platform.intro", "en")
            .startsWith("Server profile"))
    }
}

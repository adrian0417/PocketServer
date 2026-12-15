package es.redmidrive.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.work.WorkManager
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import es.redmidrive.app.albums.AlbumUploadLogic
import es.redmidrive.app.albums.UploadFlowLogic
import es.redmidrive.app.UiKit.button
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dialogField
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.header
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.navItem
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.progressBar
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.segmentedOption
import es.redmidrive.app.UiKit.paletteOption
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.styleNavItem
import es.redmidrive.app.UiKit.switchRow
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.UiKit.actionRow
import es.redmidrive.app.UiKit.refreshActionRow
import es.redmidrive.app.UiKit.refreshNavLabel
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.view.WindowInsets
import kotlin.concurrent.thread
import es.redmidrive.app.c2.C2Ui
import es.redmidrive.app.c3.C3Ui
import es.redmidrive.app.c2.ShortcutsC2
import es.redmidrive.app.c2.SmartNotifications
import es.redmidrive.app.c2.StatusWidget
import es.redmidrive.app.cleanup.OfflineLogic
import es.redmidrive.app.analysis.AnalysisPrefs
import es.redmidrive.app.analysis.AnalysisWorker
import es.redmidrive.app.cleanup.OfflinePolicy
import es.redmidrive.app.gallery.GalleryStateSnapshot
import es.redmidrive.app.gallery.ImageLoader
import es.redmidrive.app.gallery.TakenAtLogic
import es.redmidrive.app.offline.OfflineCache
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.settings.SettingsScaffold
import es.redmidrive.app.settings.NotesUi
import es.redmidrive.app.settings.SensorsUi
import es.redmidrive.app.settings.AssistantUi
import es.redmidrive.app.settings.VoiceUi
import es.redmidrive.app.settings.PlatformSummary
import es.redmidrive.app.settings.SectionLoad
import es.redmidrive.app.settings.ServiceControlLogic
import es.redmidrive.app.settings.ServiceEntry
import es.redmidrive.app.settings.SettingsScaffoldLogic
import es.redmidrive.app.sharing.SharingUi
import es.redmidrive.app.sync.ReliabilityLogic
import es.redmidrive.app.sync.SyncDiagnostic
import es.redmidrive.app.sync.SyncTrigger
import es.redmidrive.app.sync.UploadProgressPhase
import es.redmidrive.app.sync.UploadProgressSnapshot
import es.redmidrive.app.sync.UploadProgressStore
import es.redmidrive.app.sync.formatReliabilityTime
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemePreference
import es.redmidrive.app.theme.ThemeSelectorLogic
import es.redmidrive.app.theme.ThemeStyle
import es.redmidrive.app.theme.ThemeTokens
import es.redmidrive.app.experience.BlockDUi
import es.redmidrive.app.experience.ExperienceUi
import es.redmidrive.app.cluster.ClusterUi
import es.redmidrive.app.family.FamilyLogic
import es.redmidrive.app.family.FamilyUi
import es.redmidrive.app.cluster.QrScannerActivity
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.i18n.LangPref

/**
 * Lógica pura del selector de destino de subida (v1.47): opciones de
 * carpeta (raíz/Todas + árbol indentado), opciones de álbum con el
 * álbum abierto preseleccionado, validación de carpeta nueva y el
 * resumen de la sección Storage. Separada de la UI para poder
 * probarla sin Android; el diálogo es custom (setView) porque
 * setMessage+setItems oculta la lista en AlertDialog.
 */
object UploadDestinationLogic {

    /** Carpeta destino: [id] null = raíz del Drive («Todas»). */
    data class FolderOption(
        val id: String?,
        val label: String,
        val path: String,
        val depth: Int
    )

    /** Álbum destino: [id] null = sin álbum. */
    data class AlbumOption(
        val id: String?,
        val label: String,
        val name: String?
    )

    /**
     * Raíz primero y después todas las carpetas (también vacías: son
     * destino legítimo) ordenadas por ruta, con la profundidad de la
     * ruta para indentar subcarpetas bajo su padre.
     */
    fun folderOptions(folders: List<DriveFolder>): List<FolderOption> {
        val options = mutableListOf(
            FolderOption(null, "Todas · raíz del Drive", "Raíz", 0)
        )
        for (folder in FolderTree.destinationFolders(folders)) {
            val suffix = when {
                FolderTree.isTrashOnly(folder) -> " · solo papelera"
                FolderTree.isEmpty(folder) -> " · vacía"
                else -> ""
            }
            options += FolderOption(
                id = folder.id,
                label = folder.name + suffix,
                path = folder.path,
                depth = FolderTree.breadcrumbSegments(folder.path)
                    .size.coerceAtLeast(1)
            )
        }
        return options
    }

    /**
     * Álbum abierto primero (preseleccionado), después «Sin álbum» y
     * el resto sin duplicar. Si la carga de álbumes falló (lista
     * vacía) el álbum abierto sigue presente: su id ya se conoce.
     */
    fun albumOptions(
        albums: List<Album>,
        preselected: Album?
    ): List<AlbumOption> {
        val options = mutableListOf<AlbumOption>()
        if (preselected != null) {
            options += AlbumOption(
                preselected.id,
                "Álbum «${preselected.name}» (este álbum)",
                preselected.name
            )
        }
        options += AlbumOption(null, "Sin álbum", null)
        for (candidate in albums) {
            if (candidate.id != preselected?.id) {
                options += AlbumOption(
                    candidate.id,
                    "Álbum «${candidate.name}» · " +
                        "${candidate.fileCount}",
                    candidate.name
                )
            }
        }
        return options
    }

    /** Selección inicial: el álbum abierto si lo hay; si no, sin álbum. */
    fun defaultAlbumId(preselected: Album?): String? = preselected?.id

    /**
     * Error de nombre para una carpeta nueva bajo [parentId]
     * (null = raíz), o null si es válido. Sin separadores de ruta ni
     * duplicado entre hermanas (sin distinguir mayúsculas).
     */
    fun newFolderError(
        name: String,
        folders: List<DriveFolder>,
        parentId: String?
    ): String? {
        val clean = name.trim()
        return when {
            clean.isEmpty() -> "Escribe un nombre para la carpeta."
            clean == "." || clean == ".." ->
                "Ese nombre no es válido."
            clean.contains('/') || clean.contains('\\') ->
                "El nombre no puede contener / ni \\."
            clean.length > 80 ->
                "El nombre es demasiado largo (máx. 80)."
            folders.any {
                it.parentId == parentId &&
                    it.name.equals(clean, ignoreCase = true)
            } -> "Ya existe una carpeta «$clean» ahí."
            else -> null
        }
    }

    /** Resumen del scaffold Storage: fiabilidad siempre visible. */
    fun storageSummary(offlineEnabled: Boolean): String =
        "Fiabilidad, integridad y copia externa · " +
            if (offlineEnabled) {
                "caché offline activada · copias y papelera"
            } else {
                "caché offline pausada · copias y papelera"
            }
}

/**
 * Actividad principal con navegación Galería / Sincronización / Copias / Ajustes.
 * El safe-area se aplica al contenedor exterior para que ninguna pantalla
 * quede bajo la barra de estado o la cámara, tampoco al hacer scroll.
 */
class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var urlField: EditText
    private lateinit var passphraseField: EditText
    private lateinit var securityStatusView: TextView
    private lateinit var deviceNameField: EditText
    private lateinit var pairButton: Button
    private lateinit var revokeThisButton: Button
    private var securityBusy = false
    private var devicesDialog: AlertDialog? = null

    /**
     * Archivos ya elegidos en SAF esperando destino (v1.47.2: SAF
     * va primero y los diálogos de destino después). Solo memoria:
     * si el proceso muere con un diálogo abierto no queda nada
     * encolado ni pendiente que contamine la siguiente subida.
     */
    private var pendingPickedFiles: List<PickedFile>? = null

    /**
     * Generación del flujo de subida: cancelar o empezar otra
     * subida la incrementa, y una carga de destino en vuelo de la
     * generación anterior ya no resucita su diálogo.
     */
    private var uploadFlowGeneration = 0
    private lateinit var autoSwitch: Switch
    private lateinit var existingSwitch: Switch
    private lateinit var videosSwitch: Switch
    private lateinit var queueView: TextView
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var recentView: TextView
    private var galleryScreen: GalleryScreen? = null
    private var backupScreen: BackupScreen? = null
    private var imageLoader: ImageLoader? = null
    private lateinit var galleryContainer: FrameLayout
    private lateinit var homeContainer: FrameLayout
    private var homeBuilt = false
    private lateinit var backupContainer: FrameLayout
    private lateinit var crashLogView: TextView
    private lateinit var repository: GalleryRepository
    private lateinit var updateManager: UpdateManager
    private lateinit var updateStatusView: TextView
    private var updateDialogShown = false
    private var updateBusy = false
    private var syncBusy = false
    private var reliabilityView: TextView? = null
    private var clusterUi: ClusterUi? = null
    private var familyUi: FamilyUi? = null
    private var blockDUi: BlockDUi? = null
    private var sensorsUi: SensorsUi? = null
    private var notesUi: NotesUi? = null
    private var voiceUi: VoiceUi? = null
    private var assistantUi: AssistantUi? = null
    private var notesReturnScreen: String = SCREEN_HOME
    private var voiceReturnScreen: String = SCREEN_HOME
    private var assistantReturnScreen: String = SCREEN_HOME
    /** Pantalla a la que vuelve Sensores (Inicio o Ajustes). */
    private var sensorsReturnScreen: String = SCREEN_SETTINGS
    private var bulkSummaryView: TextView? = null
    private var bulkSettingsButtons: List<Button> = emptyList()
    private var bulkSettingsBusy = false
    private var lastBulkSummary: BulkSummary? = null
    private val bulkController: BulkActionsController by lazy {
        BulkActionsController(
            this, repository,
            onChanged = { _, _ ->
                // Galería/papelera y stats/recuento con el estado real.
                runCatching { galleryScreen?.onBulkChanged() }
                refreshBulkAndStats()
            },
            onBusyChanged = { busy ->
                bulkSettingsBusy = busy
                syncBulkSettingsButtons()
            },
            reportStatus = { message ->
                bulkSummaryView?.text = message
            }
        )
    }
    private var reliabilityBusy = false
    private var filtersSection: FiltersSection? = null
    /** Scaffolds de Ajustes v1.30.0 por sección (una sola instancia). */
    private val settingsScaffolds =
        mutableMapOf<SettingsScaffoldLogic.Section, SettingsScaffold>()
    private var settingsSearchQuery = ""
    /**
     * Cargadores automáticos de tarjetas de Ajustes por sección
     * (Plataforma/Diagnóstico/Fiabilidad/C2/C3): se disparan al
     * abrir Ajustes y al desplegar/buscar su sección; cada tarjeta
     * guarda su estado loading/error/éxito en su SectionLoad.
     */
    private val settingsAutoLoaders = mutableMapOf<
        SettingsScaffoldLogic.Section, MutableList<() -> Unit>>()
    private var pendingSearchFocus = false

    private fun registerSettingsAutoLoad(
        section: SettingsScaffoldLogic.Section, loader: () -> Unit
    ) {
        settingsAutoLoaders.getOrPut(section) { mutableListOf() }
            .add(loader)
    }

    /** Carga sola cada tarjeta cuya sección está desplegada. */
    private fun autoLoadExpandedSettingsSections() {
        for ((section, loaders) in settingsAutoLoaders) {
            if (settingsScaffolds[section]?.expanded == true) {
                loaders.forEach { loader ->
                    runCatching { loader() }
                        .onFailure {
                            CrashLog.record(
                                this, "auto-carga ajustes", it)
                        }
                }
            }
        }
    }

    /** Única entrada a Copias: nav, Inicio, atajo y Ajustes. */
    private fun openBackups() = showScreen(SCREEN_BACKUPS)

    /** Atajo/acción Buscar: Inicio con el buscador enfocado. */
    private fun openSearch() {
        pendingSearchFocus = true
        showScreen(SCREEN_HOME)
    }
    private var settingsNoResultsView: TextView? = null
    private var freeSpaceSection: FreeSpaceSection? = null
    private lateinit var syncProgressTitle: TextView
    private lateinit var syncProgressDetail: TextView
    private lateinit var syncProgressBar: android.widget.ProgressBar
    private lateinit var globalProgressStrip: LinearLayout
    private lateinit var globalProgressTitle: TextView
    private lateinit var globalProgressDetail: TextView
    private lateinit var globalProgressBar: android.widget.ProgressBar
    private var progressStripDesired = false
    /** Fracción oculta del chrome de Galería (0 visible, 1 fuera). */
    private var galleryChromeHiddenFraction = 0f
    private var progressStripHeightPx = 0
    private val progressStripFixedHeightDp = 88
    private val uploadProgressListener: (UploadProgressSnapshot) -> Unit =
        { snapshot -> ui { renderUploadProgress(snapshot) } }
    private var rediscoveryBusy = false
    private var reconcileBusy = false
    private val reconcileCancel =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private var reconcileStatusView: TextView? = null
    private var reconcileProgressBar: android.widget.ProgressBar? = null
    private var reconcileProgressDetail: TextView? = null
    private var reconcileButton: Button? = null
    private var reconcileCancelButton: Button? = null
    private val screens = mutableMapOf<String, View>()
    private val navButtons = mutableMapOf<String, LinearLayout>()
    // Sync y Copias viven dentro del tab NestStore, no como tabs.
    // La cápsula inferior encapsula servicios encendidos + NestStore.
    private val baseNavKeys = listOf(
        SCREEN_HOME, SCREEN_GALLERY, SCREEN_SETTINGS)
    private var serviceEntries: List<ServiceEntry> = emptyList()
    private val serviceBusy = mutableMapOf<String, String>()
    private var serviceRefreshInFlight = false
    private var previousRunningServices = emptySet<String>()
    private var platformRefresh: (() -> Unit)? = null
    private val servicePollHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val servicePoll = object : Runnable {
        override fun run() {
            refreshServiceState()
            servicePollHandler.postDelayed(this, 30_000L)
        }
    }
    private lateinit var outerLayout: LinearLayout
    private lateinit var contentColumn: FrameLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var navBar: LinearLayout
    private lateinit var serviceNavCapsule: LinearLayout
    private lateinit var navScroll: HorizontalScrollView
    private val scrollRoots = mutableListOf<LinearLayout>()
    private var discoverRow: LinearLayout? = null
    private var navRailMode: Boolean? = null
    private var insetBottomPx = 0
    private var currentScreen: String = SCREEN_GALLERY
    /** Snapshot de galería pendiente de aplicar al construirla. */
    private var pendingGallerySnapshot: GalleryStateSnapshot? = null

    /**
     * Aplica modo Sistema/Claro/Oscuro y paleta Aurora antes de crear vistas:
     * se fuerza Configuration.uiMode (noche sí/no) conservando el resto
     * de la configuración. Así tokens UiKit, tema nativo de diálogos,
     * barras del sistema e iconos nacen con el tema elegido, y no con
     * el del sistema cuando Adrian fuerza claro u oscuro.
     */
    override fun attachBaseContext(newBase: Context) {
        // Tokens CSV cargados antes de crear ninguna vista (v1.16.0).
        UiKit.initialize(newBase)
        // Idioma Sistema/Español/English (v1.37.0): locale de
        // recursos + catálogo I18n antes de crear vistas.
        val langPref = Settings.readLanguagePreference(newBase)
        val systemLang = newBase.resources.configuration
            .locales[0]?.language
        I18n.current = I18n.resolve(langPref, systemLang)
        val preference = Settings.readThemePreference(newBase)
        val themedBase = if (preference == ThemePreference.SYSTEM) {
            newBase
        } else {
            val config = Configuration(newBase.resources.configuration)
            val night = if (preference == ThemePreference.DARK) {
                Configuration.UI_MODE_NIGHT_YES
            } else {
                Configuration.UI_MODE_NIGHT_NO
            }
            config.uiMode = (config.uiMode and
                Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            newBase.createConfigurationContext(config)
        }
        val base = if (langPref == LangPref.SYSTEM) {
            themedBase
        } else {
            val config = Configuration(
                themedBase.resources.configuration)
            config.setLocale(I18n.javaLocale(I18n.current))
            themedBase.createConfigurationContext(config)
        }
        // Estilo nativo de la paleta: diálogos, switches e inputs del
        // sistema siguen la paleta en claro y oscuro (themes.xml).
        val paletteStyle = when (Settings.readPalette(newBase)) {
            ThemePalette.DEFAULT -> R.style.Theme_NestStore_Palette_Default
            ThemePalette.OCEANO -> R.style.Theme_NestStore_Palette_Oceano
            ThemePalette.BOSQUE -> R.style.Theme_NestStore_Palette_Bosque
            ThemePalette.ATARDECER ->
                R.style.Theme_NestStore_Palette_Atardecer
        }
        super.attachBaseContext(
            android.view.ContextThemeWrapper(base, paletteStyle)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        settings = Settings(this)
        // Índices i18n fuera del hilo principal (v1.47.3): el
        // primer texto compuesto en English compilaba ~1.000
        // regex de plantillas bloqueando el arranque.
        if (es.redmidrive.app.i18n.I18n.current == "en") {
            Thread {
                es.redmidrive.app.i18n.I18n.warmUp()
            }.apply { isDaemon = true }.start()
        }
        repository = GalleryRepository(this, settings)
        updateManager = UpdateManager(this, repository)
        // La galería se construye perezosamente y aislada en ensureGallery():
        // un fallo suyo nunca debe impedir abrir la app ni llegar a Ajustes.
        buildUi()
        runCatching { ShortcutsC2.install(this) }
        runCatching { StatusWidget.refresh(this) }
        UploadProgressStore.addListener(uploadProgressListener)
        // Migración v1.9.0: si la automática ya estaba activada, armar
        // periódico + watcher MediaStore sin esperar a guardar ajustes.
        if (settings.autoSync) {
            runCatching { SyncWorker.schedulePeriodic(this) }
            runCatching { SyncWorker.scheduleContentWatcher(this) }
        }
        runCatching { loadIntoUi() }
            .onFailure { CrashLog.record(this, "loadIntoUi", it) }
        runCatching { refreshStatus() }
            .onFailure { CrashLog.record(this, "refreshStatus inicial", it) }
        // Recreación controlada por cambio de tema (o del sistema): se
        // vuelve a la misma pestaña, con scroll y galería restaurados.
        if (intent?.getStringExtra("shortcut") == "search") {
            pendingSearchFocus = true
        }
        val shortcutScreen = when (intent?.getStringExtra("shortcut")) {
            "home", "search" -> SCREEN_HOME
            "sync" -> SCREEN_SYNC
            "backups" -> SCREEN_BACKUPS
            "settings" -> SCREEN_SETTINGS
            "gallery" -> SCREEN_GALLERY
            else -> null
        }
        val restoredScreen = shortcutScreen ?: savedInstanceState
            ?.getString(STATE_SCREEN)
            ?.takeIf { it in screens } ?: SCREEN_GALLERY
        pendingGallerySnapshot = savedInstanceState?.let {
            gallerySnapshotFromBundle(it)
        }
        showScreen(restoredScreen)
        if (savedInstanceState != null) {
            restoreScrollPositions(savedInstanceState)
            // Interruptores aún sin guardar: no perderlos por el tema.
            if (savedInstanceState.containsKey(STATE_AUTO_SWITCH)) {
                autoSwitch.isChecked =
                    savedInstanceState.getBoolean(STATE_AUTO_SWITCH)
                existingSwitch.isChecked =
                    savedInstanceState.getBoolean(STATE_EXISTING_SWITCH)
                videosSwitch.isChecked =
                    savedInstanceState.getBoolean(STATE_VIDEOS_SWITCH)
            }
            savedInstanceState.getString(STATE_URL_FIELD)?.let {
                urlField.setText(it)
            }
            savedInstanceState.getString(STATE_DEVICE_NAME_FIELD)?.let {
                deviceNameField.setText(it)
            }
        }
        if (settings.hasNormalCredential()) {
            // Un solo descubrimiento al abrir: lo hace la galería vía
            // GalleryRepository. Antes competían galería + descubrimiento
            // automático + actualización (3 resoluciones LAN simultáneas).
            // La actualización se comprueba diferida y reutiliza el cliente
            // ya verificado por la galería.
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    runCatching { checkForUpdate(manual = false) }
                        .onFailure { CrashLog.record(this, "checkForUpdate diferido", it) }
                }
            }, UPDATE_CHECK_DELAY_MS)
            // Pasada ligera de fechas tras actualizar: una vez por
            // versionCode, diferida y en segundo plano, solo con los
            // DONE que ya tienen SHA guardado (sin hashear ni subir).
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    runCatching { maybeAutoReconcileTakenAt() }
                        .onFailure {
                            CrashLog.record(this, "reconciliación ligera", it)
                        }
                }
            }, RECONCILE_AUTO_DELAY_MS)
        }
        // Asistente cliente (fase 3): enlace QR neststore://pair o
        // primera vez sin emparejar. Nunca bloquea la app: cerrar el
        // asistente deja todo como estaba.
        intent?.dataString?.let { data ->
            if (FamilyLogic.parseInvite(data) != null) {
                window.decorView.post {
                    if (!isFinishing && !isDestroyed) {
                        acceptFamilyInvite(data)
                    }
                }
            }
        }
        val pairingLink = intent?.dataString?.let {
            (SetupLogic.parsePairingText(it)
                as? SetupLogic.ParseResult.Ok)?.link
        }
        if (pairingLink != null) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) {
                    confirmPairingLink(pairingLink)
                }
            }
        } else if (savedInstanceState == null &&
            setupState().shouldAutoShow) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) showSetupWizard()
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Atajos con la app ya abierta: antes se ignoraban.
        when (intent?.getStringExtra("shortcut")) {
            "search" -> { openSearch(); return }
            "home" -> { showScreen(SCREEN_HOME); return }
            "sync" -> { showScreen(SCREEN_SYNC); return }
            "backups" -> { openBackups(); return }
            "settings" -> { showScreen(SCREEN_SETTINGS); return }
            "gallery" -> { showScreen(SCREEN_GALLERY); return }
        }
        val link = intent?.dataString?.let {
            (SetupLogic.parsePairingText(it)
                as? SetupLogic.ParseResult.Ok)?.link
        } ?: return
        confirmPairingLink(link)
    }


    /**
     * Acepta una invitación familiar: verifica identidad del
     * servidor ANTES de consumir el código de un solo uso, crea el
     * token de este dispositivo ligado al usuario invitado y lo
     * guarda cifrado como credencial normal. Sin frase maestra.
     */
    private fun acceptFamilyInvite(qrText: String) {
        val parsed = FamilyLogic.parseInvite(qrText) ?: run {
            toast("Invitación no válida")
            return
        }
        val (url, _) = parsed
        toast("Aceptando invitación…")
        thread {
            try {
                val probe = DriveClient(url, "").healthProbe()
                val serverId = probe.health?.serverId.orEmpty()
                if (serverId.isBlank()) {
                    throw IllegalStateException(
                        "No se pudo verificar el servidor")
                }
                if (settings.pinnedServerId.isNotBlank() &&
                    settings.pinnedServerId != serverId) {
                    throw IllegalStateException(
                        "La invitación es de otro servidor")
                }
                val deviceName = PairingLogic.sanitizeDeviceName(
                    settings.preferredDeviceName.ifBlank {
                        PairingLogic.defaultDeviceName(
                            Build.MANUFACTURER, Build.MODEL)
                    }, "Móvil familiar")
                val accepted = DriveClient(url, "")
                    .familyAcceptInvite(qrText, deviceName)
                val token = accepted["token"] as? String ?: ""
                val deviceId = accepted["device_id"] as? String ?: ""
                if (token.isBlank() || deviceId.isBlank()) {
                    throw IllegalStateException(
                        "Respuesta de invitación incompleta")
                }
                // Verificar el token antes de darlo por bueno.
                DriveClient(url, token).familyOverview()
                settings.serverUrl = url
                settings.pinnedServerId = serverId
                settings.saveDeviceCredential(
                    StoredDeviceCredential(
                        token, deviceId, deviceName, true))
                settings.deviceRevoked = false
                settings.pairingSummary =
                    "Emparejado por invitación familiar."
                repository.invalidate()
                runOnUiThread {
                    toast("Invitación aceptada: ya eres parte de " +
                        "la familia en NestStore")
                    familyUi?.refresh()
            blockDUi?.refresh()
                    refreshSecurityUi()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("No se pudo aceptar: " +
                        (e.message ?: "error"))
                }
            }
        }
    }

    private fun setupState(): SetupLogic.State = SetupLogic.State(
        hasCredential = settings.hasNormalCredential(),
        hasPinnedServer = settings.pinnedServerId.isNotBlank(),
        hasPhotoPermission = hasPhotoPermission(),
        wizardDone = settings.setupWizardDone
    )

    /** Fija URL + server_id del QR; la frase se pide al emparejar. */
    private fun applyPairingLink(link: SetupLogic.PairingLink) {
        if (settings.pinnedServerId.isNotBlank() &&
            settings.pinnedServerId != link.serverId
        ) {
            // Otro servidor: no tocar ni URL ni identidad fijada
            // (antes la URL sí cambiaba y la app apuntaba al
            // servidor equivocado con el pin antiguo).
            toast("Ese enlace es de otro servidor distinto al " +
                "fijado: no se cambia nada.")
            return
        }
        settings.serverUrl = link.url
        settings.pinnedServerId = link.serverId
        if (::urlField.isInitialized) urlField.setText(link.url)
        toast("Servidor NestStore fijado desde el enlace de " +
            "emparejamiento; introduce la frase para emparejar.")
    }

    /**
     * Enlace externo neststore://pair: confirmar antes de fijar
     * servidor. Cualquier app/web puede lanzar el intent; sin
     * confirmación podría reapuntar la app a otro servidor.
     */
    private fun confirmPairingLink(link: SetupLogic.PairingLink) {
        AlertDialog.Builder(this)
            .setTitle("Enlace de emparejamiento NestStore")
            .setMessage(
                "¿Fijar este servidor para NestStore?\n\n" +
                    link.url + "\n\nEl enlace no contiene la frase " +
                    "maestra: se te pedirá al emparejar.")
            .setPositiveButton("Fijar servidor") { _, _ ->
                applyPairingLink(link)
                showSetupWizard()
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun showSetupWizard() {
        SetupWizardUi.show(this, object : SetupWizardUi.Actions {
            override fun state(): SetupLogic.State = setupState()
            override fun onPairingLink(link: SetupLogic.PairingLink) =
                applyPairingLink(link)
            override fun discover() {
                // Descubrir no necesita credencial: primero se
                // localiza el servidor, luego se empareja.
                showScreen(SCREEN_SYNC)
                discoverServer()
            }
            override fun goPair() = showScreen(SCREEN_SETTINGS)
            override fun requestPermissions() {
                requestMediaPermission()
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        REQ_NOTIFICATIONS)
                }
            }
            override fun goFolders() = showScreen(SCREEN_SETTINGS)
            override fun firstSync() {
                settings.setupWizardDone = true
                showScreen(SCREEN_SYNC)
                syncNow()
            }
            override fun onFinished() {
                settings.setupWizardDone = true
            }
        })
    }

    /** Construye la galería la primera vez; si falla, deja un aviso y la app sigue. */
    private fun ensureGallery() {
        if (galleryScreen != null) return
        try {
            val loader = ImageLoader(this) { file, kind -> repository.imageBytes(file, kind) }
            imageLoader = loader
            val screen = GalleryScreen(
                this, repository, loader, settings,
                onUploadClick = { album ->
                    chooseUploadDestination(album)
                },
                onNewVersionClick = { file -> chooseNewVersion(file) },
                onChromeHiddenFractionChanged = { fraction ->
                    galleryChromeHiddenFraction = fraction
                    applyProgressStripVisibility()
                },
                onSyncClick = { showScreen(SCREEN_SYNC) },
                onBackupsClick = { openBackups() }
            )
            galleryScreen = screen
            pendingGallerySnapshot?.let { snapshot ->
                pendingGallerySnapshot = null
                runCatching { screen.restoreState(snapshot) }
                    .onFailure {
                        CrashLog.record(this, "restaurar galería", it)
                    }
            }
            galleryContainer.removeAllViews()
            galleryContainer.addView(screen.root)
        } catch (t: Throwable) {
            CrashLog.record(this, "construir galería", t)
            galleryContainer.removeAllViews()
            galleryContainer.addView(label(
                "La galería no pudo iniciarse (${t.javaClass.simpleName}: ${t.message}).\n" +
                    "La sincronización y los ajustes siguen disponibles. " +
                    "El detalle quedó en Ajustes → Último fallo registrado.",
                15f
            ).apply { setPadding(dp(20), dp(20), dp(20), dp(20)) })
        }
    }

    /** Construye Copias la primera vez; si falla, deja un aviso y la app sigue. */
    private fun ensureBackups() {
        if (backupScreen != null) return
        try {
            val screen = BackupScreen(
                this, repository, settings,
                onBackToNestStore = { showScreen(SCREEN_GALLERY) })
            backupScreen = screen
            backupContainer.removeAllViews()
            backupContainer.addView(screen.root)
        } catch (t: Throwable) {
            CrashLog.record(this, "construir copias", t)
            backupContainer.removeAllViews()
            backupContainer.addView(label(
                "La pantalla de copias no pudo iniciarse " +
                    "(${t.javaClass.simpleName}: ${t.message}).\n" +
                    "El resto de la app sigue disponible. El detalle quedó en " +
                    "Ajustes → Último fallo registrado.",
                15f
            ).apply { setPadding(dp(20), dp(20), dp(20), dp(20)) })
        }
    }

    /** runOnUiThread protegido: un callback nunca cierra la app. */
    private fun ui(block: () -> Unit) {
        runOnUiThread {
            try {
                if (!isDestroyed) block()
            } catch (t: Throwable) {
                CrashLog.record(this, "callback UI", t)
            }
        }
    }

    /**
     * Estado que sobrevive a la recreación por tema: pestaña, scroll de
     * Sincronización/Ajustes, galería (vista/búsqueda/selección/scroll)
     * e interruptores sin guardar. Nunca la frase maestra tecleada.
     * Las subidas WorkManager no se tocan: siguen en segundo plano.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SCREEN, currentScreen)
        (screens[SCREEN_SYNC] as? ScrollView)?.let {
            outState.putInt(STATE_SYNC_SCROLL, it.scrollY)
        }
        (screens[SCREEN_SETTINGS] as? ScrollView)?.let {
            outState.putInt(STATE_SETTINGS_SCROLL, it.scrollY)
        }
        val snapshot = galleryScreen?.snapshotState()
            ?: pendingGallerySnapshot
        if (snapshot != null) {
            outState.putString(STATE_GALLERY_VIEW, snapshot.viewName)
            outState.putString(STATE_GALLERY_QUERY, snapshot.searchQuery)
            outState.putString(STATE_GALLERY_FOLDER_KIND, snapshot.folderKind)
            outState.putString(STATE_GALLERY_FOLDER_ID, snapshot.folderId)
            outState.putString(STATE_GALLERY_FOLDER_PATH, snapshot.folderPath)
            outState.putString(STATE_GALLERY_ALBUM_ID, snapshot.albumId)
            outState.putString(STATE_GALLERY_ALBUM_NAME, snapshot.albumName)
            outState.putLong(
                STATE_GALLERY_ALBUM_COUNT, snapshot.albumFileCount
            )
            outState.putLong(
                STATE_GALLERY_ALBUM_SIZE, snapshot.albumTotalSize
            )
            outState.putString(
                STATE_GALLERY_ALBUM_TEMPLATE, snapshot.albumTemplate)
            outState.putString(
                STATE_GALLERY_ALBUM_DESCRIPTION,
                snapshot.albumDescription)
            outState.putString(
                STATE_GALLERY_ALBUM_ACCENT, snapshot.albumAccent)
            outState.putString(
                STATE_GALLERY_ALBUM_COVER_MODE, snapshot.albumCoverMode)
            outState.putString(
                STATE_GALLERY_ALBUM_CHOSEN_COVER,
                snapshot.albumChosenCoverFileId)
            outState.putString(
                STATE_GALLERY_ALBUM_COVER, snapshot.albumCoverFileId)
            outState.putString(
                STATE_GALLERY_ALBUM_SORT, snapshot.albumSortOrder)
            outState.putLong(
                STATE_GALLERY_ALBUM_LATEST, snapshot.albumLatestAtSec)
            outState.putStringArrayList(
                STATE_GALLERY_SELECTION,
                ArrayList(snapshot.selectedIds)
            )
            outState.putBoolean(
                STATE_GALLERY_SHOW_EMPTY, snapshot.showEmptyFolders
            )
            outState.putInt(STATE_GALLERY_ROW, snapshot.firstVisibleRow)
            outState.putInt(
                STATE_GALLERY_OFFSET, snapshot.firstVisibleOffsetPx
            )
        }
        if (::autoSwitch.isInitialized) {
            outState.putBoolean(STATE_AUTO_SWITCH, autoSwitch.isChecked)
            outState.putBoolean(
                STATE_EXISTING_SWITCH, existingSwitch.isChecked
            )
            outState.putBoolean(STATE_VIDEOS_SWITCH, videosSwitch.isChecked)
        }
        if (::urlField.isInitialized) {
            outState.putString(STATE_URL_FIELD, urlField.text.toString())
        }
        if (::deviceNameField.isInitialized) {
            outState.putString(
                STATE_DEVICE_NAME_FIELD, deviceNameField.text.toString()
            )
        }
    }

    private fun gallerySnapshotFromBundle(
        state: Bundle
    ): GalleryStateSnapshot? {
        val viewName = state.getString(STATE_GALLERY_VIEW) ?: return null
        return GalleryStateSnapshot(
            viewName = viewName,
            searchQuery = state.getString(STATE_GALLERY_QUERY) ?: "",
            folderKind = state.getString(STATE_GALLERY_FOLDER_KIND) ?: "all",
            folderId = state.getString(STATE_GALLERY_FOLDER_ID) ?: "",
            folderPath = state.getString(STATE_GALLERY_FOLDER_PATH) ?: "",
            albumId = state.getString(STATE_GALLERY_ALBUM_ID) ?: "",
            albumName = state.getString(STATE_GALLERY_ALBUM_NAME) ?: "",
            albumFileCount = state.getLong(STATE_GALLERY_ALBUM_COUNT),
            albumTotalSize = state.getLong(STATE_GALLERY_ALBUM_SIZE),
            albumTemplate = state.getString(
                STATE_GALLERY_ALBUM_TEMPLATE)
                ?: AlbumTemplate.MINIMAL.wire,
            albumDescription = state.getString(
                STATE_GALLERY_ALBUM_DESCRIPTION) ?: "",
            albumAccent = state.getString(STATE_GALLERY_ALBUM_ACCENT)
                ?: ThemePalette.DEFAULT.storageValue,
            albumCoverMode = state.getString(
                STATE_GALLERY_ALBUM_COVER_MODE)
                ?: AlbumCoverMode.AUTO.wire,
            albumChosenCoverFileId = state.getString(
                STATE_GALLERY_ALBUM_CHOSEN_COVER) ?: "",
            albumCoverFileId = state.getString(
                STATE_GALLERY_ALBUM_COVER) ?: "",
            albumSortOrder = state.getString(STATE_GALLERY_ALBUM_SORT)
                ?: AlbumSortOrder.REVERSE_CHRONOLOGICAL.wire,
            albumLatestAtSec = state.getLong(STATE_GALLERY_ALBUM_LATEST),
            selectedIds = state.getStringArrayList(STATE_GALLERY_SELECTION)
                ?: emptyList(),
            showEmptyFolders = state.getBoolean(STATE_GALLERY_SHOW_EMPTY),
            firstVisibleRow = state.getInt(STATE_GALLERY_ROW),
            firstVisibleOffsetPx = state.getInt(STATE_GALLERY_OFFSET)
        )
    }

    private fun restoreScrollPositions(state: Bundle) {
        val syncScroll = state.getInt(STATE_SYNC_SCROLL)
        val settingsScroll = state.getInt(STATE_SETTINGS_SCROLL)
        (screens[SCREEN_SYNC] as? ScrollView)?.post {
            (screens[SCREEN_SYNC] as? ScrollView)?.scrollTo(0, syncScroll)
        }
        (screens[SCREEN_SETTINGS] as? ScrollView)?.post {
            (screens[SCREEN_SETTINGS] as? ScrollView)
                ?.scrollTo(0, settingsScroll)
        }
    }

    /**
     * Cambia el tema al instante: guarda con commit() y recrea la
     * actividad de forma controlada. onSaveInstanceState conserva
     * pestaña/scroll/galería; WorkManager y reglas no se tocan.
     */
    private fun changeThemePreference(preference: ThemePreference) {
        if (settings.themePreference == preference) return
        settings.themePreference = preference
        recreate()
    }

    /**
     * Cambia la paleta al instante con la misma recreación controlada:
     * onSaveInstanceState conserva pestaña/scroll/selección/filtros y
     * WorkManager sigue subiendo en segundo plano sin tocarse.
     */
    private fun changeThemePalette(palette: ThemePalette) {
        if (settings.themePalette == palette) return
        settings.themePalette = palette
        recreate()
    }

    /**
     * Exporta/comparte el CSV efectivo de la paleta actual (mismo
     * formato versionado que consume la app; la importación validada
     * llegará después reutilizando el mismo parser). Sin secretos:
     * solo tokens de diseño.
     */
    private fun pickThemeCsv() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_THEME_CSV)
        }.onFailure { toast("No se pudo abrir el selector de archivos.") }
    }

    private fun exportThemeCsv() {
        try {
            UiKit.initialize(this)
            val palette = settings.themePalette
            val csv = ThemeTokens.parse(
                assets.open(ThemeTokens.ASSET_NAME)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
            ).exportCsv(palette)
            val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
            val file = java.io.File(
                dir, "neststore-tema-${palette.storageValue}.csv"
            )
            file.writeText(csv, Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_SUBJECT,
                    "Tema PocketServer · Aurora Material · ${palette.label}"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(
                Intent.createChooser(intent, "Exportar tema CSV")
            )
        } catch (t: Throwable) {
            CrashLog.record(this, "exportar tema CSV", t)
            toast("No se pudo exportar el tema: ${t.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) refreshStatus()
        servicePollHandler.removeCallbacks(servicePoll)
        servicePollHandler.post(servicePoll)
    }

    override fun onPause() {
        servicePollHandler.removeCallbacks(servicePoll)
        // El reproductor interno se pausa (conserva posición) al salir.
        runCatching { galleryScreen?.onPause() }
        super.onPause()
    }

    private fun buildUi() {
        applyWindowColors()
        // Contenedor exterior; los insets se reparten en applyInsets():
        // arriba/laterales al contenedor y abajo a la barra de navegación,
        // para que su superficie llegue al borde sin franja muerta.
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme().background)
        }
        outerLayout = outer

        val content = FrameLayout(this)
        contentFrame = content
        galleryContainer = FrameLayout(this)
        backupContainer = FrameLayout(this)
        homeContainer = FrameLayout(this)
        screens[SCREEN_HOME] = homeContainer
        screens[SCREEN_GALLERY] = galleryContainer
        screens[SCREEN_SYNC] = buildSyncScreen()
        screens[SCREEN_BACKUPS] = backupContainer
        screens[SCREEN_SETTINGS] = buildSettingsScreen()
        screens[SCREEN_SENSORS] = buildSensorsScreen()
        screens[SCREEN_NOTES] = buildNotesScreen()
        screens[SCREEN_VOICE] = buildVoiceScreen()
        screens[SCREEN_ASSISTANT] = buildAssistantScreen()
        screens.values.forEach { content.addView(it) }
        content.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Escenario overlay v1.31.0: contenido a todo el alto y
        // franja de subida flotando abajo, sobre la navegación.
        // Retirarla es solo translationY: nunca cambia la altura
        // del contenido ni desplaza la galería bajo el dedo.
        val column = FrameLayout(this)
        contentColumn = column
        column.addView(content)
        column.addView(buildGlobalProgressStrip())
        outer.addView(column)

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navBar = nav
        navScroll = HorizontalScrollView(this).apply {
            setBackgroundColor(theme().surface)
            elevation = dp(UiKit.Tokens.ELEVATION_NAV).toFloat()
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            // HorizontalScrollView es un FrameLayout: su hijo debe
            // llevar FrameLayout.LayoutParams. Asignar después unos
            // ViewGroup.LayoutParams genéricos crasheaba al medir en
            // el realme (v1.53.0). WRAP_CONTENT + fillViewport deja
            // crecer la barra y hacer scroll con tabs de servicios.
            addView(nav, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
        }
        // Orden: Home fuera, cápsula [servicios encendidos,
        // NestStore] y Settings fuera. Sync/Copias van dentro
        // de NestStore, sin tabs inferiores propios.
        serviceNavCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            contentDescription = I18n.t("home.services")
            setPadding(
                dp(6), dp(Responsive.NAV_CAPSULE_PADDING_DP),
                dp(6), dp(Responsive.NAV_CAPSULE_PADDING_DP))
            background = rounded(
                theme().surfaceVariant,
                UiKit.Tokens.RADIUS_NAV_PILL, theme().outline)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
        for ((key, text, icon) in listOf(
            Triple(SCREEN_HOME, I18n.t("nav.home"),
                R.drawable.ic_gallery),
            Triple(SCREEN_GALLERY, "NestStore",
                R.drawable.ic_service_neststore),
            Triple(SCREEN_SETTINGS, I18n.t("nav.settings"),
                R.drawable.ic_settings)
        )) {
            val item = navItem(
                text, icon,
                tintIcon = key != SCREEN_GALLERY) {
                if (key == SCREEN_GALLERY &&
                    currentScreen == SCREEN_GALLERY
                ) {
                    // Ya en NestStore: el icono retrocede un paso
                    // (detalle -> cuadrícula -> carpeta padre ->
                    // Inicio), igual que el atrás del sistema.
                    ensureGallery()
                    runCatching { galleryScreen?.onGalleryReselected() }
                        .onFailure {
                            CrashLog.record(this, "galería atrás", it)
                        }
                } else {
                    showScreen(key)
                }
            }
            navButtons[key] = item
            when (key) {
                SCREEN_HOME -> {
                    nav.addView(item)
                    nav.addView(serviceNavCapsule)
                }
                // NestStore vive dentro de la cápsula, tras los
                // servicios encendidos que se inserten delante.
                SCREEN_GALLERY -> serviceNavCapsule.addView(item)
                else -> nav.addView(item)
            }
        }
        outer.addView(navScroll)
        setContentView(outer)
        outer.setOnApplyWindowInsetsListener { _, insets ->
            val padding = if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout()
                )
                SafeAreaPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                SafeAreaPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insetBottomPx = padding.bottom
            outer.setPadding(padding.left, padding.top, padding.right, 0)
            applyNavInsets()
            insets
        }
        outer.requestApplyInsets()
        applyResponsive()
    }

    /** Barras del sistema y fondo de ventana coherentes con el tema. */
    private fun applyWindowColors() {
        val theme = theme()
        window.setBackgroundDrawable(ColorDrawable(theme.background))
        window.decorView.setBackgroundColor(theme.background)
        @Suppress("DEPRECATION")
        window.statusBarColor = theme.background
        @Suppress("DEPRECATION")
        window.navigationBarColor = theme.surface
        val lightBars = !theme.dark
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = if (lightBars) {
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            } else {
                0
            }
            window.insetsController?.setSystemBarsAppearance(
                appearance,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (lightBars) {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                0
            }
        }
    }

    /**
     * El inset inferior lo absorbe la navegación (o el contenido en rail).
     * Al llegar/cambiar el inset hay que recalcular también el alto total:
     * aumentar solo el padding dentro de un alto fijo recortaba icono,
     * etiqueta y píldora en el realme (capturas v1.7.2).
     */
    private fun applyNavInsets() {
        if (!::navBar.isInitialized || !::navScroll.isInitialized ||
            !::contentFrame.isInitialized) return
        val window = responsiveWindow()
        if (navRailMode == true) {
            navScroll.setPadding(
                dp(8), dp(12), dp(8), dp(12) + insetBottomPx)
            contentColumn.setPadding(0, 0, 0, insetBottomPx)
        } else {
            val insetBottomDp = insetBottomPx.toFloat() /
                resources.displayMetrics.density
            navScroll.setPadding(
                dp(8), dp(Responsive.NAV_BAR_TOP_PADDING_DP), dp(8),
                dp(Responsive.navBarBottomPaddingDp(
                    kotlin.math.ceil(insetBottomDp).toInt()
                ))
            )
            contentColumn.setPadding(0, 0, 0, 0)
            // Alto útil completo + inset con el mismo redondeo al
            // alza que el padding inferior: si el alto usara el
            // inset exacto en px y el padding el ceil en dp, el
            // área útil quedaría hasta 1 dp corta y la cápsula
            // volvería a recortar icono/etiqueta.
            navScroll.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(Responsive.navBarTotalHeightDp(
                    window,
                    kotlin.math.ceil(insetBottomDp).toInt()
                ))
            )
            navBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    /**
     * Layout según el tamaño de ventana actual: barra inferior o rail
     * lateral (expanded), etiquetas de navegación, ancho máximo del
     * contenido, padding de pantallas con scroll y filas de botones.
     * Se reaplica al rotar/redimensionar/multiwindow sin recrear la
     * actividad (el reproductor conserva su posición).
     */
    private fun applyResponsive() {
        if (!::outerLayout.isInitialized || !::contentFrame.isInitialized ||
            !::navBar.isInitialized || !::navScroll.isInitialized
        ) return
        val window = responsiveWindow()
        val rail = Responsive.useNavRail(window)
        if (navRailMode != rail) {
            navRailMode = rail
            outerLayout.removeView(contentColumn)
            outerLayout.removeView(navScroll)
            outerLayout.orientation =
                if (rail) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (rail) {
                outerLayout.addView(navScroll)
                outerLayout.addView(contentColumn)
            } else {
                outerLayout.addView(contentColumn)
                outerLayout.addView(navScroll)
            }
        }
        navBar.orientation =
            if (rail) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (::serviceNavCapsule.isInitialized) {
            serviceNavCapsule.orientation =
                if (rail) LinearLayout.VERTICAL
                else LinearLayout.HORIZONTAL
            serviceNavCapsule.background = rounded(
                theme().surfaceVariant,
                UiKit.Tokens.RADIUS_NAV_PILL, theme().outline)
            serviceNavCapsule.layoutParams = if (rail) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                }
            } else {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                    topMargin = dp(Responsive.NAV_CAPSULE_MARGIN_DP)
                    bottomMargin = dp(Responsive.NAV_CAPSULE_MARGIN_DP)
                }
            }
        }
        if (rail) {
            navScroll.layoutParams = LinearLayout.LayoutParams(
                dp(96), ViewGroup.LayoutParams.MATCH_PARENT
            )
            navBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // En barra inferior, applyNavInsets() fija padding y alto total
        // (útil + inset) de forma atómica al final de este método.
        val hasServiceTabs = navButtons.keys.any { it !in baseNavKeys }
        navButtons.forEach { (key, item) ->
            item.layoutParams = when {
                rail -> LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                // Sin servicios: Home/Settings reparten el sobrante
                // y NestStore conserva ancho fijo dentro de la
                // cápsula; su etiqueta nunca se recorta.
                !hasServiceTabs && key != SCREEN_GALLERY ->
                    LinearLayout.LayoutParams(
                        0,
                        dp(Responsive.navItemContentHeightDp(window)),
                        1f)
                else -> LinearLayout.LayoutParams(
                    dp(84),
                    dp(Responsive.navItemContentHeightDp(window)))
            }
            refreshNavLabel(item)
        }
        val maxWidth = Responsive.contentMaxWidthDp(window)
        contentColumn.layoutParams = if (rail) {
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
        } else if (maxWidth == Int.MAX_VALUE) {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        } else {
            LinearLayout.LayoutParams(dp(maxWidth), 0, 1f).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
            }
        }
        applyNavInsets()
        val pad = dp(Responsive.screenPaddingDp(window))
        val stripReserve = if (progressStripDesired) {
            progressStripHeightPx
        } else {
            0
        }
        scrollRoots.forEach {
            it.setPadding(pad, dp(4), pad, dp(28) + stripReserve)
        }
        discoverRow?.let { refreshActionRow(it) }
        runCatching { galleryScreen?.applyResponsive() }
        runCatching { backupScreen?.applyResponsive() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotación/resize/multiwindow sin recrear: se reaplica el layout.
        runCatching { applyResponsive() }
            .onFailure { CrashLog.record(this, "applyResponsive", it) }
    }


    private fun serviceScreenKey(serviceId: String): String =
        when (serviceId) {
            "notas" -> SCREEN_NOTES
            "voz" -> SCREEN_VOICE
            "asistente" -> SCREEN_ASSISTANT
            "sensores" -> SCREEN_SENSORS
            else -> ServiceControlLogic.screenKey(serviceId)
        }

    private fun serviceIdForScreen(key: String): String? = when (key) {
        SCREEN_NOTES -> "notas"
        SCREEN_VOICE -> "voz"
        SCREEN_ASSISTANT -> "asistente"
        SCREEN_SENSORS -> "sensores"
        else -> key.removePrefix("service:")
            .takeIf { key.startsWith("service:") }
    }

    /** Estado real del servidor -> tabs; sin tabs fantasma. */
    private fun updateServiceEntries(services: List<ServiceEntry>) {
        val running = ServiceControlLogic.runningTabs(services)
        val runningIds = running.map { it.id }.toSet()
        val closedCurrent = serviceIdForScreen(currentScreen)
            ?.takeIf {
                it in previousRunningServices && it !in runningIds &&
                    it !in serviceBusy
            }
        serviceEntries = services
        previousRunningServices = runningIds
        rebuildServiceTabs(running)
        if (closedCurrent != null) showScreen(SCREEN_HOME)
        else styleNavSelection()
    }

    private fun rebuildServiceTabs(running: List<ServiceEntry>) {
        if (!::navBar.isInitialized) return
        val dynamicKeys = navButtons.keys.filter {
            it !in baseNavKeys
        }
        dynamicKeys.forEach { key ->
            navButtons.remove(key)?.let { item ->
                (item.parent as? ViewGroup)?.removeView(item)
            }
        }
        running.forEach { entry ->
            val key = serviceScreenKey(entry.id)
            val item = navItem(
                entry.displayName,
                ServiceControlLogic.iconRes(entry.id),
                tintIcon = !ServiceControlLogic.hasColorIcon(entry.id)) {
                openService(entry.id, currentScreen)
            }
            navButtons[key] = item
            // Servicios delante de NestStore, dentro de la misma
            // cápsula: [Notes, Voice, ..., NestStore].
            val nestIndex = navButtons[SCREEN_GALLERY]
                ?.let { serviceNavCapsule.indexOfChild(it) }
                ?: serviceNavCapsule.childCount
            serviceNavCapsule.addView(item, nestIndex)
        }
        // La cápsula siempre se ve: contiene NestStore aunque no
        // haya ningún servicio encendido.
        serviceNavCapsule.visibility = View.VISIBLE
        applyResponsive()
    }

    private fun styleNavSelection() {
        if (!::navBar.isInitialized) return
        val navKey = when {
            currentScreen == SCREEN_SYNC ||
                currentScreen == SCREEN_BACKUPS -> SCREEN_GALLERY
            currentScreen in navButtons -> currentScreen
            currentScreen == SCREEN_SENSORS -> SCREEN_SETTINGS
            currentScreen in setOf(
                SCREEN_NOTES, SCREEN_VOICE, SCREEN_ASSISTANT) ->
                SCREEN_HOME
            else -> currentScreen
        }
        navButtons.forEach { (name, item) ->
            styleNavItem(item, name == navKey)
        }
        navButtons[navKey]?.let { item ->
            // ensureVisible: el tab activo queda entero en pantalla
            // (icono + etiqueta + padding de cápsula), nunca cortado
            // como Notes en la captura v1.55.0.
            item.post {
                if (::navScroll.isInitialized &&
                    navRailMode != true && item.width > 0) {
                    var left = item.left
                    var parent = item.parent as? View
                    while (parent != null && parent != navBar) {
                        left += parent.left
                        parent = parent.parent as? View
                    }
                    val right = left + item.width
                    val pad = dp(12)
                    val viewLeft = navScroll.scrollX + pad
                    val viewRight = navScroll.scrollX +
                        navScroll.width - pad
                    val target = when {
                        left < viewLeft -> left - pad
                        right > viewRight ->
                            right - navScroll.width + pad
                        else -> navScroll.scrollX
                    }.coerceAtLeast(0)
                    if (target != navScroll.scrollX) {
                        navScroll.smoothScrollTo(target, 0)
                    }
                }
            }
        }
    }

    /** Consulta única en vuelo; se repite en primer plano. */
    private fun refreshServiceState() {
        if (!::repository.isInitialized ||
            !settings.hasNormalCredential() ||
            serviceRefreshInFlight) return
        serviceRefreshInFlight = true
        thread {
            val result = runCatching {
                repository.platformServices().services
            }
            ui {
                serviceRefreshInFlight = false
                result.onSuccess { updateServiceEntries(it) }
            }
        }
    }

    private fun setServiceBusy(serviceId: String, action: String?) {
        if (action == null) serviceBusy.remove(serviceId)
        else serviceBusy[serviceId] = action
        ExperienceUi.setBusy(serviceId, action)
        platformRefresh?.invoke()
    }

    /**
     * Único botón principal: Arrancar encadena instalar/activar;
     * Cerrar apaga y retira su tab. Sin botones duplicados.
     */
    private fun toggleService(serviceId: String) {
        if (serviceId in serviceBusy) return
        val known = serviceEntries.firstOrNull { it.id == serviceId }
        val busyAction = when {
            known?.isRunning == true -> "stop"
            known != null && !known.installed -> "install"
            else -> "start"
        }
        setServiceBusy(serviceId, busyAction)
        thread {
            val result = runCatching {
                var entry = known ?: repository.platformServices()
                    .services.firstOrNull { it.id == serviceId }
                    ?: error(I18n.t("error.not_found"))
                entry = when {
                    entry.isRunning ->
                        repository.serviceAction(serviceId, "stop")
                    !entry.installed -> {
                        repository.serviceAction(serviceId, "install")
                        repository.serviceAction(serviceId, "enable")
                        repository.serviceAction(serviceId, "start")
                    }
                    !entry.enabled -> {
                        repository.serviceAction(serviceId, "enable")
                        repository.serviceAction(serviceId, "start")
                    }
                    else -> repository.serviceAction(serviceId, "start")
                }
                entry
            }
            ui {
                setServiceBusy(serviceId, null)
                result.onSuccess { entry ->
                    toast("${entry.displayName}: ${entry.stateLabel}")
                    if (!entry.isRunning &&
                        serviceIdForScreen(currentScreen) == serviceId) {
                        showScreen(SCREEN_HOME)
                    }
                }.onFailure {
                    toast(UiLogic.friendlyError(it.message))
                }
                refreshServiceState()
                platformRefresh?.invoke()
                ExperienceUi.refresh()
            }
        }
    }

    private fun serviceManagementAction(
        entry: ServiceEntry, action: String
    ) {
        if (entry.id in serviceBusy) return
        setServiceBusy(entry.id, action)
        thread {
            val result = runCatching {
                repository.serviceAction(entry.id, action)
            }
            ui {
                setServiceBusy(entry.id, null)
                result.onSuccess {
                    toast("${it.displayName}: ${it.stateLabel}")
                    if (!it.isRunning &&
                        serviceIdForScreen(currentScreen) == entry.id) {
                        showScreen(SCREEN_HOME)
                    }
                }.onFailure {
                    toast(UiLogic.friendlyError(it.message))
                }
                refreshServiceState()
                platformRefresh?.invoke()
                ExperienceUi.refresh()
            }
        }
    }

    /** Detalle completo y gestión secundaria tras el botón «i». */
    private fun showServiceInfo(
        entry: ServiceEntry, fromScreen: String
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(label(
                entry.formatLine(), 14f, topMarginDp = 0).apply {
                setTextIsSelectable(true)
            })
            val management =
                ServiceControlLogic.managementActions(entry)
            if (management.isNotEmpty()) {
                addView(sectionTitle(I18n.t("service.management")))
                management.forEach { (action, labelText) ->
                    addView(secondaryButton(labelText) {
                        serviceManagementAction(entry, action)
                    })
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(I18n.t(
                "service.info", I18n.current, entry.displayName))
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(I18n.t("action.open")) { _, _ ->
                openService(entry.id, fromScreen)
            }
            .setNegativeButton(I18n.t("action.cancel"), null)
            .showTranslated()
    }

    /** Fila compacta: icono, nombre/estado, «i» y un toggle. */
    private fun buildServiceRow(
        entry: ServiceEntry, fromScreen: String
    ): View {
        val rowCard = card()
        if (entry.id == "sensores") {
            rowCard.tag =
                es.redmidrive.app.settings.SensorsLogic.ANCHOR_ID
            rowCard.contentDescription =
                es.redmidrive.app.settings.SensorsLogic.ANCHOR_LABEL
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(ImageView(this).apply {
            setImageResource(ServiceControlLogic.iconRes(entry.id))
            contentDescription = entry.displayName
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = false
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        })
        row.addView(label(
            entry.displayName + "\n" + entry.stateLabel,
            15f, topMarginDp = 0).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(8), 0)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val info = secondaryButton("i") {
            showServiceInfo(entry, fromScreen)
        }
        info.contentDescription = I18n.t(
            "service.info", I18n.current, entry.displayName)
        info.layoutParams = LinearLayout.LayoutParams(
            dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
        row.addView(info)
        if (entry.id != "drive") {
            val busy = serviceBusy[entry.id]
            val toggle = secondaryButton(
                ServiceControlLogic.primaryLabel(entry, busy)) {
                toggleService(entry.id)
            }
            toggle.isEnabled =
                ServiceControlLogic.primaryEnabled(entry, busy)
            toggle.contentDescription =
                ServiceControlLogic.primaryLabel(entry, busy) +
                    " " + entry.displayName
            toggle.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            row.addView(toggle)
        }
        rowCard.addView(row)
        rowCard.isClickable = true
        rowCard.isFocusable = true
        if (entry.id != "sensores") {
            rowCard.contentDescription = I18n.a11yLabel(
                entry.displayName, entry.stateLabel)
        }
        rowCard.setOnClickListener {
            openService(entry.id, fromScreen)
        }
        return rowCard
    }

    /** Inicio por servicios perezoso: no compite con descubrimiento. */
    private fun ensureHome() {
        if (homeBuilt) return
        homeBuilt = true
        runCatching {
            homeContainer.addView(ExperienceUi.build(
                this, repository,
                onServiceToggle = { serviceId ->
                    toggleService(serviceId)
                }) { target ->
                when {
                    target == "gallery" -> showScreen(SCREEN_GALLERY)
                    target == "sync" -> showScreen(SCREEN_SYNC)
                    target == "backups" -> openBackups()
                    target == "search" -> openSearch()
                    // Música/Documentos viven en Experiencia
                    // (bloque D); el resto de servicios, en
                    // Ajustes → Servicios.
                    target.startsWith("service:") ->
                        openService(
                            target.removePrefix("service:"),
                            SCREEN_HOME)
                    target.startsWith("file:") -> {
                        showScreen(SCREEN_GALLERY)
                        ensureGallery()
                        galleryScreen?.openFileById(
                            target.removePrefix("file:"))
                    }
                    else -> showScreen(SCREEN_SETTINGS)
                }
            })
        }.onFailure { CrashLog.record(this, "ensureHome", it) }
    }

    private fun showScreen(key: String) {
        currentScreen = key
        if (key != SCREEN_GALLERY) {
            galleryChromeHiddenFraction = 0f
        }
        applyProgressStripVisibility()
        screens.forEach { (name, view) ->
            view.visibility = if (name == key) View.VISIBLE else View.GONE
        }
        // Servicio encendido: su tab propio manda. Si aún no hay
        // tab (arrancando), se resalta Inicio/Ajustes como antes.
        styleNavSelection()
        if (key != SCREEN_GALLERY) {
            runCatching { galleryScreen?.onPause() }
        }
        if (key == SCREEN_GALLERY) {
            ensureGallery()
            runCatching { galleryScreen?.onShown() }
                .onFailure { CrashLog.record(this, "gallery onShown", it) }
        }
        if (key == SCREEN_HOME) {
            ensureHome()
            if (pendingSearchFocus) {
                pendingSearchFocus = false
                ExperienceUi.focusSearch(this)
            }
        }
        if (key == SCREEN_SYNC) refreshStatus()
        if (key == SCREEN_SETTINGS) {
            autoLoadExpandedSettingsSections()
            refreshSettingsSummaries()
            refreshSecurityUi()
            clusterUi?.refresh()
            familyUi?.refresh()
            blockDUi?.refresh()
            existingSwitch.isChecked = settings.includeExisting
            videosSwitch.isChecked = settings.includeVideos
            filtersSection?.onShown()
        }
        screens[key]?.post {
            runCatching { UiKit.translateTree(screens[key]!!) }
                .onFailure {
                    CrashLog.record(this, "translateTree", it)
                }
        }
        if (key == SCREEN_BACKUPS) {
            ensureBackups()
            runCatching { backupScreen?.onShown() }
                .onFailure { CrashLog.record(this, "backups onShown", it) }
        }
    }

    /**
     * Abre la pantalla dedicada de Sensores (v1.47.7): visible al
     * instante, scroll arriba y lectura automática con carga/error.
     */
    private fun openSensors(fromScreen: String) {
        sensorsReturnScreen = fromScreen
        showScreen(SCREEN_SENSORS)
        (screens[SCREEN_SENSORS] as? ScrollView)?.scrollTo(0, 0)
        sensorsUi?.refresh()
    }

    /** Pantalla Sensores: un solo scroll, tarjeta arriba del todo. */
    private fun buildSensorsScreen(): ScrollView = scrollScreen {
        addView(header(
            "Sensores",
            "Estado del móvil servidor en tiempo real."
        ))
        sensorsUi = SensorsUi(this@MainActivity, repository).also {
            it.build(this)
        }
        addView(secondaryButton("Volver") {
            showScreen(sensorsReturnScreen)
        })
    }

    /** Abre Notas (pantalla dedicada listar/crear, v1.49.0). */
    private fun openNotes(fromScreen: String) {
        notesReturnScreen = fromScreen
        showScreen(SCREEN_NOTES)
        (screens[SCREEN_NOTES] as? ScrollView)?.scrollTo(0, 0)
        notesUi?.refresh()
    }

    private fun buildNotesScreen(): ScrollView = scrollScreen {
        addView(header(
            "Notas",
            "Notas de texto en tu servidor doméstico."
        ))
        notesUi = NotesUi(this@MainActivity, repository).also {
            it.build(this)
        }
        addView(secondaryButton("Volver") {
            showScreen(notesReturnScreen)
        })
    }

    private fun openVoice(fromScreen: String) {
        voiceReturnScreen = fromScreen
        showScreen(SCREEN_VOICE)
        (screens[SCREEN_VOICE] as? ScrollView)?.scrollTo(0, 0)
        voiceUi?.refresh()
    }

    private fun buildVoiceScreen(): ScrollView = scrollScreen {
        addView(header(
            "Voz",
            "Texto y efectos por el altavoz del móvil servidor."
        ))
        voiceUi = VoiceUi(this@MainActivity, repository).also {
            it.build(this)
        }
        addView(secondaryButton("Volver") {
            showScreen(voiceReturnScreen)
        })
    }

    private fun openAssistant(fromScreen: String) {
        assistantReturnScreen = fromScreen
        showScreen(SCREEN_ASSISTANT)
        (screens[SCREEN_ASSISTANT] as? ScrollView)?.scrollTo(0, 0)
        assistantUi?.refresh()
    }

    private fun buildAssistantScreen(): ScrollView = scrollScreen {
        addView(header(
            "Asistente",
            "LLM ligero local en el móvil servidor."
        ))
        assistantUi = AssistantUi(this@MainActivity, repository).also {
            it.build(this)
        }
        addView(secondaryButton("Volver") {
            showScreen(assistantReturnScreen)
        })
    }

    /** Navega a un servicio por id (Inicio/catálogo/búsqueda). */
    private fun openService(serviceId: String, fromScreen: String) {
        when (serviceId) {
            "drive" -> showScreen(SCREEN_GALLERY)
            "notas" -> openNotes(fromScreen)
            "voz" -> openVoice(fromScreen)
            "asistente" -> openAssistant(fromScreen)
            "sensores" -> openSensors(fromScreen)
            // Legacy: Música/Documentos son funciones de NestStore,
            // ya no servicios separados del catálogo.
            "musica", "documentos" -> {
                showScreen(SCREEN_SETTINGS)
                settingsScaffolds[
                    SettingsScaffoldLogic.Section.EXPERIENCE
                ]?.setExpanded(true)
                blockDUi?.refresh()
            }
            else -> {
                showScreen(SCREEN_SETTINGS)
                settingsScaffolds[
                    SettingsScaffoldLogic.Section.SERVICES
                ]?.setExpanded(true)
            }
        }
        // Las pantallas dedicadas arrancan su servicio al abrir:
        // refrescar para que aparezca su tab sin reabrir la app.
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) refreshServiceState()
        }, 1_200L)
    }

    /** Franja compacta global: visible solo con subida/espera/error. */
    private fun buildGlobalProgressStrip(): LinearLayout {
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme().surface)
            elevation = dp(UiKit.Tokens.ELEVATION_STRIP).toFloat()
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            // Alto fijo: el texto cambia cada fragmento y nunca
            // debe cambiar la altura ni parpadear (captura v1.52.0).
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(88),
                android.view.Gravity.BOTTOM
            )
            addOnLayoutChangeListener { _, _, top, _, bottom,
                    _, oldTop, _, oldBottom ->
                val height = bottom - top
                if (height > 0 && height != oldBottom - oldTop) {
                    progressStripHeightPx = height
                    applyProgressStripVisibility()
                }
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Ver progreso de subida en Sincronización"
            setOnClickListener { showScreen(SCREEN_SYNC) }
        }
        globalProgressStrip = strip
        globalProgressTitle = label(
            I18n.t("upload.uploading"), 14f,
            bold = true, topMarginDp = 0)
        globalProgressTitle.tag = UiKit.NO_I18N_TAG
        globalProgressTitle.maxLines = 1
        globalProgressTitle.includeFontPadding = false
        globalProgressTitle.gravity = Gravity.CENTER_VERTICAL
        globalProgressTitle.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(22))
        globalProgressTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        strip.addView(globalProgressTitle)
        globalProgressBar = progressBar()
        globalProgressBar.contentDescription = "Progreso de subida a NestStore"
        strip.addView(globalProgressBar)
        globalProgressDetail = caption("")
        globalProgressDetail.tag = UiKit.NO_I18N_TAG
        globalProgressDetail.maxLines = 1
        globalProgressDetail.includeFontPadding = false
        globalProgressDetail.gravity = Gravity.CENTER_VERTICAL
        globalProgressDetail.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(20)).apply {
            topMargin = dp(4)
        }
        globalProgressDetail.ellipsize = android.text.TextUtils.TruncateAt.END
        strip.addView(globalProgressDetail)
        return strip
    }


    /**
     * Franja de subida overlay ligada al chrome de Galería: se
     * retira hacia abajo con la misma fracción oculta que el
     * chrome (translationY + alpha), sin animar altura ni tocar
     * el layout del contenido. Fuera de Galería se ve entera si
     * hay subida/espera/error. La navegación nunca se mueve.
     * Galería reserva su alto para selección/FAB.
     */
    private fun applyProgressStripVisibility() {
        if (!::globalProgressStrip.isInitialized) return
        val strip = globalProgressStrip
        if (!progressStripDesired) {
            strip.visibility = View.GONE
            strip.translationY = 0f
            strip.alpha = 1f
            strip.importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            galleryScreen?.setUploadStripReservePx(0)
            syncScrollRootBottomPadding(0)
            return
        }
        strip.visibility = View.VISIBLE
        val fraction = if (currentScreen == SCREEN_GALLERY) {
            galleryChromeHiddenFraction
        } else {
            0f
        }
        val height = progressStripHeightPx.coerceAtLeast(strip.height)
        strip.translationY = fraction * height
        strip.alpha = 1f - fraction
        strip.importantForAccessibility = if (fraction >= 1f) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        // Reserva fija mientras la franja exista: selección y FAB
        // quedan estables aunque la franja se retire con el chrome.
        galleryScreen?.setUploadStripReservePx(height)
        syncScrollRootBottomPadding(height)
    }

    /** Respiro inferior extra en pantallas con scroll (overlay). */
    private fun syncScrollRootBottomPadding(reservePx: Int) {
        val pad = dp(Responsive.screenPaddingDp(responsiveWindow()))
        scrollRoots.forEach {
            it.setPadding(pad, dp(4), pad, dp(28) + reservePx)
        }
    }

    private var lastProgressTitle: String? = null
    private var lastProgressDetail: String? = null

    private fun renderUploadProgress(snapshot: UploadProgressSnapshot) {
        if (!::syncProgressBar.isInitialized) return
        val percent = snapshot.percent
        val title = snapshot.title() + (percent?.let { " · $it %" } ?: "")
        val detail = snapshot.detailText()
        // v1.47.3: los snapshots llegan por fragmento subido; no
        // retraducir ni reasignar textos idénticos en el hilo
        // principal, y la descripción accesible se compone desde
        // los textos ya traducidos (antes se traducía otra vez el
        // compuesto entero, el texto más caro de la app).
        val titleChanged = title != lastProgressTitle
        val detailChanged = detail != lastProgressDetail
        // title/detail ya vienen localizados como plantilla
        // completa; retraducir el compuesto mezclaba idiomas.
        val titleEn = title
        val detailEn = detail
        if (titleChanged) {
            syncProgressTitle.text = titleEn
            lastProgressTitle = title
        }
        if (detailChanged) {
            syncProgressDetail.text = detailEn
            lastProgressDetail = detail
        }
        syncProgressBar.isIndeterminate = snapshot.indeterminate
        if (!snapshot.indeterminate) {
            syncProgressBar.progress = snapshot.permille
        }
        if (titleChanged || detailChanged) {
            syncProgressBar.contentDescription =
                I18n.t("upload.title") + ": $titleEn. $detailEn"
        }
        val doneRecently = snapshot.phase == UploadProgressPhase.DONE &&
            System.currentTimeMillis() - snapshot.updatedAtMs < 15_000L
        val pausedRecently = snapshot.phase == UploadProgressPhase.PAUSED &&
            System.currentTimeMillis() - snapshot.updatedAtMs < 15_000L
        val showStrip = (snapshot.active &&
            snapshot.phase != UploadProgressPhase.PAUSED) ||
            snapshot.phase == UploadProgressPhase.ERROR ||
            doneRecently || pausedRecently
        progressStripDesired = showStrip
        applyProgressStripVisibility()
        if (showStrip) {
            if (globalProgressTitle.text.toString() != titleEn) {
                globalProgressTitle.text = titleEn
            }
            if (globalProgressDetail.text.toString() != detailEn) {
                globalProgressDetail.text = detailEn
            }
            globalProgressBar.isIndeterminate = snapshot.indeterminate
            if (!snapshot.indeterminate) {
                globalProgressBar.progress = snapshot.permille
            }
            if (titleChanged || detailChanged ||
                globalProgressStrip.contentDescription == null) {
                globalProgressStrip.contentDescription =
                    I18n.t("upload.title") +
                        ": $titleEn. $detailEn. " +
                        I18n.t("upload.retry_hint")
            }
            if (doneRecently || pausedRecently) {
                globalProgressStrip.postDelayed({
                    if (UploadProgressStore.snapshot.updatedAtMs ==
                        snapshot.updatedAtMs
                    ) {
                        progressStripDesired = false
                        applyProgressStripVisibility()
                    }
                }, 15_000L)
            }
        }
    }

    private fun scrollScreen(build: LinearLayout.() -> Unit): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(Responsive.screenPaddingDp(responsiveWindow()))
            setPadding(pad, dp(4), pad, dp(28))
            build()
        }
        scrollRoots += root
        return ScrollView(this).apply { addView(root) }
    }

    private fun buildSyncScreen(): ScrollView = scrollScreen {
        // Mismo tab NestStore: galería y sincronización compactas.
        addView(actionRow(listOf(
            secondaryButton("NestStore",
                R.drawable.ic_service_neststore) {
                showScreen(SCREEN_GALLERY)
            }.apply {
                // Icono a color: sin tinte y tamaño fijo.
                compoundDrawableTintList = null
                compoundDrawables[0]?.setBounds(0, 0, dp(24), dp(24))
            },
            primaryButton("Sincronización", R.drawable.ic_sync) {
                refreshStatus()
            },
            secondaryButton("Copias", R.drawable.ic_backup) {
                openBackups()
            }
        )))
        addView(header(
            "Sincronización",
            "Subida automática a NestStore por la Wi-Fi de casa, sin Tailscale " +
                "en este teléfono. Fuera de casa queda pendiente."
        ))

        val statusCard = card(topMarginDp = 16)
        statusCard.addView(label("Estado", 16f, bold = true, topMarginDp = 0))
        statusView = label("", 14f, topMarginDp = 6)
        statusCard.addView(statusView)
        syncProgressTitle = label(
            I18n.t("upload.title"), 15f,
            bold = true, topMarginDp = 14)
        syncProgressTitle.tag = UiKit.NO_I18N_TAG
        syncProgressTitle.maxLines = 1
        syncProgressTitle.ellipsize =
            android.text.TextUtils.TruncateAt.END
        statusCard.addView(syncProgressTitle)
        syncProgressBar = progressBar()
        syncProgressBar.contentDescription = "Progreso de subida a NestStore"
        statusCard.addView(syncProgressBar)
        syncProgressDetail = caption("Sin subida en curso.")
        syncProgressDetail.tag = UiKit.NO_I18N_TAG
        syncProgressDetail.maxLines = 3
        syncProgressDetail.minHeight = dp(54)
        syncProgressDetail.ellipsize =
            android.text.TextUtils.TruncateAt.END
        statusCard.addView(syncProgressDetail)
        statusCard.addView(primaryButton("Sincronizar ahora", R.drawable.ic_sync) {
            syncNow()
        })
        addView(statusCard)

        addView(sectionTitle("Fechas originales"))
        val datesCard = card()
        datesCard.addView(label(
            "Recupera la fecha de captura de los archivos que ya están " +
                "en el servidor usando las fechas de este teléfono, sin " +
                "volver a subirlos ni activar el histórico. Primero usa " +
                "los ya sincronizados; después calcula el SHA-256 del " +
                "resto detectado para emparejarlo. Puedes cancelarlo.",
            14f, topMarginDp = 0
        ))
        reconcileStatusView = label(
            TakenAtReconcileLogic.displaySummary(
                settings.takenAtReconcileSummary).ifEmpty {
                "Todavía no se ha ejecutado la recuperación de fechas."
            },
            14f, topMarginDp = 8
        )
        datesCard.addView(reconcileStatusView)
        reconcileProgressBar = progressBar().apply {
            contentDescription = "Progreso de recuperación de fechas"
            visibility = View.GONE
        }
        datesCard.addView(reconcileProgressBar)
        reconcileProgressDetail = caption("").apply {
            visibility = View.GONE
        }
        datesCard.addView(reconcileProgressDetail)
        reconcileButton = primaryButton(
            "Recuperar fechas originales", R.drawable.ic_refresh
        ) { recoverOriginalDates() }
        datesCard.addView(reconcileButton)
        reconcileCancelButton = secondaryButton("Cancelar recuperación") {
            reconcileCancel.set(true)
            reconcileProgressDetail?.text = "Cancelando…"
        }.apply { visibility = View.GONE }
        datesCard.addView(reconcileCancelButton)
        addView(datesCard)

        // Liberar espacio (v1.15.0): escaneo manual, previsualización
        // exacta y borrado solo con diálogo del sistema tras revalidar.
        val freeSpace = FreeSpaceSection(
            activity = this@MainActivity,
            settings = settings,
            repository = repository,
            hasPhotoPermission = { hasPhotoPermission() },
            requestMediaPermission = { requestMediaPermission() },
            blocker = {
                when {
                    syncBusy ->
                        "Espera a que termine la sincronización en marcha."
                    reconcileBusy ->
                        "Espera a que termine la recuperación de fechas " +
                            "(o cancélala) antes de liberar espacio."
                    else -> null
                }
            },
            toast = { toast(it) }
        )
        freeSpaceSection = freeSpace
        freeSpace.build(this)

        addView(sectionTitle("Fiabilidad"))
        val reliabilityCard = card()
        reliabilityView = label("", 14f, topMarginDp = 0)
        reliabilityCard.addView(reliabilityView)
        reliabilityCard.addView(secondaryButton(
            "Prueba de redescubrimiento", R.drawable.ic_refresh
        ) { testRediscovery() })
        reliabilityCard.addView(caption(
            "La prueba ignora temporalmente la última URL guardada y busca " +
                "el mismo NestStore por mDNS, broadcast y escaneo LAN. Si lo " +
                "encuentra actualiza la URL; si no, restaura la anterior."
        ))
        reliabilityCard.addView(secondaryButton(
            "Ajustes de batería de la app"
        ) { openBatterySettings() })
        reliabilityCard.addView(caption(
            "Si una foto nueva tarda mucho en subir con la app cerrada, " +
                "la capa del fabricante puede estar restringiéndola: " +
                    "en esos ajustes " +
                "permite actividad en segundo plano / sin restricciones " +
                "para NestStore. No hace falta si sube en minutos."
        ))
        addView(reliabilityCard)

        addView(sectionTitle("Subir un archivo"))
        val uploadCard = card()
        uploadCard.addView(label(
            "Cualquier archivo (PDF, ZIP, vídeo, audio…): eliges archivos " +
                "y después carpeta destino; quedan en cola persistente y se suben " +
                "por Wi-Fi con reanudación. El original nunca se borra.",
            14f, topMarginDp = 0
        ))
        uploadCard.addView(primaryButton("Subir archivo…", R.drawable.ic_upload) {
            chooseUploadDestination()
        })
        addView(uploadCard)

        addView(sectionTitle("Cola de archivos manuales"))
        val queueCard = card()
        queueView = label("", 14f, topMarginDp = 0)
        queueCard.addView(queueView)
        queueCard.addView(secondaryButton("Quitar fallidos de la cola") {
            val removed = runCatching { StateDb(this@MainActivity).clearFailedManual() }
                .getOrDefault(0)
            toast(
                if (removed > 0) "Quitados $removed fallidos de la cola."
                else "No hay fallidos en la cola."
            )
            refreshStatus()
        })
        addView(queueCard)

        addView(sectionTitle("Servidor: espacio y backup"))
        val statsCard = card()
        statsView = label("", 14f, topMarginDp = 0)
        statsCard.addView(statsView)
        statsCard.addView(secondaryButton("Probar conexión") { testConnection() })
        addView(statsCard)

        addView(sectionTitle("Últimos procesados"))
        val recentCard = card()
        recentView = label("", 14f, topMarginDp = 0)
        recentCard.addView(recentView)
        addView(recentCard)

        addView(sectionTitle("Permisos"))
        val permCard = card()
        permCard.addView(label(
            "La subida automática necesita acceso a tus fotos (y vídeos si " +
                "los activas). Las notificaciones avisan del progreso.",
            14f, topMarginDp = 0
        ))
        permCard.addView(secondaryButton("Permiso de fotos y vídeos") {
            requestMediaPermission()
        })
        if (Build.VERSION.SDK_INT >= 33) {
            permCard.addView(secondaryButton("Permiso de notificaciones") {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS
                )
            })
        }
        addView(permCard)

        addView(caption(
            "Subido a NestStore no significa respaldado: hace falta la segunda " +
                "copia externa de la pestaña Copias.",
            topMarginDp = 16
        ))
    }

    /**
     * Ajustes v1.30.0: ocho scaffolds plegables con resumen, en
     * orden de uso y lo destructivo separado al final de
     * Almacenamiento. Una única superficie de scroll (este
     * ScrollView), estado plegado persistente y buscador ligero
     * que filtra sin reescribir lo guardado. Cada tarjeta
     * existente vive en exactamente una sección: sin duplicar
     * controles ni perder funciones.
     */
    private fun buildSettingsScreen(): ScrollView = scrollScreen {
        addView(header(
            "Ajustes",
            "Conexión, subida, apariencia y seguridad de PocketServer. " +
                "Toca una sección para desplegarla."
        ))
        val searchField = input("Buscar en Ajustes…").apply {
            contentDescription = "Buscar en Ajustes"
            addTextChangedListener(object :
                android.text.TextWatcher {
                override fun beforeTextChanged(
                    text: CharSequence?, start: Int, count: Int,
                    after: Int
                ) = Unit
                override fun onTextChanged(
                    text: CharSequence?, start: Int, before: Int,
                    count: Int
                ) {
                    settingsSearchQuery = text?.toString().orEmpty()
                    applySettingsSearch()
                }
                override fun afterTextChanged(
                    text: android.text.Editable?
                ) = Unit
            })
        }
        addView(searchField)
        settingsNoResultsView = caption(
            "Ninguna sección coincide con la búsqueda."
        ).apply { visibility = View.GONE }
        addView(settingsNoResultsView)
        // Scaffolds en orden de uso; el contenido se rellena abajo
        // en el orden de construcción histórico.
        val persisted = settings.settingsSectionsExpanded
        for (section in SettingsScaffoldLogic.sections) {
            val scaffold = SettingsScaffold(
                activity = this@MainActivity,
                section = section,
                summary = settingsSectionSummary(section),
                expanded = section in persisted,
                onToggle = { toggled -> toggleSettingsSection(toggled) }
            )
            settingsScaffolds[section] = scaffold
            addView(scaffold.root)
        }
        fun sectionContent(
            section: SettingsScaffoldLogic.Section
        ): LinearLayout = settingsScaffolds.getValue(section).content

        // ---- Galería y apariencia ----
        val appearanceCard = card()
        appearanceCard.addView(label(
            "Estilo", 15f, bold = true, topMarginDp = 0
        ))
        // Un único estilo por ahora; el selector deja sitio a más sin
        // tocar pantallas (los tokens ya separan estilo y paleta).
        for (style in ThemeStyle.values()) {
            appearanceCard.addView(segmentedOption(
                style.label, style == settings.themeStyle
            ) {
                if (settings.themeStyle != style) {
                    settings.themeStyle = style
                    recreate()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
        }
        appearanceCard.addView(caption(settings.themeStyle.description))
        appearanceCard.addView(label(
            "Paleta", 15f, bold = true, topMarginDp = 16
        ))
        appearanceCard.addView(caption(
            "Muestras: primario y contenedor en claro, primario y " +
                "superficie en oscuro. El cambio es inmediato y conserva " +
                "pestaña, scroll, selección y subidas."
        ))
        for (palette in ThemePalette.values()) {
            appearanceCard.addView(paletteOption(
                palette, palette == settings.themePalette
            ) { changeThemePalette(palette) })
        }
        appearanceCard.addView(label(
            "Modo", 15f, bold = true, topMarginDp = 16
        ))
        val currentTheme = settings.themePreference
        val themeRow = LinearLayout(this@MainActivity).apply {
            orientation = if (ThemeSelectorLogic.stackOptions(
                    responsiveWindow().widthDp - 32,
                    responsiveWindow().fontScale
                )
            ) {
                LinearLayout.VERTICAL
            } else {
                LinearLayout.HORIZONTAL
            }
        }
        for (preference in ThemePreference.values()) {
            val option = segmentedOption(
                preference.label,
                preference == currentTheme
            ) { changeThemePreference(preference) }
            option.layoutParams = if (
                themeRow.orientation == LinearLayout.VERTICAL
            ) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            } else {
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    topMargin = dp(8)
                    if (preference != ThemePreference.values().last()) {
                        marginEnd = dp(8)
                    }
                }
            }
            themeRow.addView(option)
        }
        appearanceCard.addView(themeRow)
        appearanceCard.addView(caption(currentTheme.description))
        appearanceCard.addView(secondaryButton(
            "Exportar tema CSV", R.drawable.ic_share
        ) { exportThemeCsv() })
        val rejected = UiKit.themeDiagnostics
        appearanceCard.addView(caption(
            if (rejected.isEmpty()) {
                "Tokens Aurora v${ThemeTokens.CSV_VERSION} validados " +
                    "(contraste AA) sin filas rechazadas."
            } else {
                "Tokens Aurora v${ThemeTokens.CSV_VERSION}: " +
                    "${rejected.size} fila(s) rechazada(s), usando " +
                    "fallback seguro. Primera: línea " +
                    "${rejected.first().line} · ${rejected.first().reason}"
            }
        ))
        sectionContent(SettingsScaffoldLogic.Section.GALLERY)
            .addView(appearanceCard)

        // ---- Conexión y servidor ----
        val serverCard = card()
        serverCard.addView(label("URL del servidor PocketServer (respaldo manual)", 15f, bold = true, topMarginDp = 0))
        urlField = input(ServerUrl.DEFAULT).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        serverCard.addView(urlField)
        serverCard.addView(caption(
            "La app busca el servidor automáticamente en la Wi-Fi aunque " +
                "cambie su IP. Esta URL es solo la última conocida o un " +
                "respaldo manual."
        ))
        serverCard.addView(label("Frase maestra", 15f, bold = true, topMarginDp = 16))
        passphraseField = input("La misma frase que usas en la web de PocketServer").apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        serverCard.addView(passphraseField)
        serverCard.addView(caption(
            "Solo sirve para emparejar este teléfono: al conectar con el " +
                "el servidor se crea un token propio revocable y la frase maestra " +
                "deja de guardarse. Mientras tanto se guarda cifrada con " +
                "Android Keystore; déjala vacía si ya está guardada o si el " +
                "dispositivo ya está emparejado."
        ))
        serverCard.addView(primaryButton("Guardar configuración", R.drawable.ic_check) {
            saveConfig()
        })
        val row = actionRow(listOf(
            rowButton("Buscar PocketServer") { discoverServer() },
            rowButton("Probar conexión") { testConnection() }
        ))
        discoverRow = row
        serverCard.addView(row)
        serverCard.addView(secondaryButton(
            "Prueba de redescubrimiento sin última URL", R.drawable.ic_refresh
        ) { testRediscovery() })
        serverCard.addView(secondaryButton(
            "Asistente de instalación", R.drawable.ic_check
        ) { showSetupWizard() })
        serverCard.addView(caption(
            "Guía paso a paso para cualquier móvil: encontrar el " +
                "servidor (o pegar su texto neststore://pair), " +
                "emparejar, permisos, carpetas y primera sincronización."))
        sectionContent(SettingsScaffoldLogic.Section.CONNECTION)
            .addView(serverCard)

        // ---- Seguridad y dispositivos ----
        val securityCard = card()
        securityStatusView = label("", 14f, topMarginDp = 0)
        securityCard.addView(securityStatusView)
        securityCard.addView(label("Nombre de este dispositivo", 15f, bold = true, topMarginDp = 16))
        deviceNameField = input("p. ej. Mi teléfono")
        securityCard.addView(deviceNameField)
        securityCard.addView(secondaryButton("Guardar nombre") { renameThisDevice() })
        pairButton = primaryButton("Emparejar este dispositivo", R.drawable.ic_check) {
            startPairing()
        }
        securityCard.addView(pairButton)
        securityCard.addView(secondaryButton("Ver dispositivos emparejados…") {
            askMasterForDeviceList()
        })
        securityCard.addView(caption(
            "Listar o revocar otros dispositivos pide la frase maestra en " +
                "un diálogo y no la guarda. Un token de dispositivo no puede " +
                "gestionar otros (403)."
        ))
        revokeThisButton = dangerButton("Revocar este dispositivo") {
            confirmRevokeThisDevice()
        }
        securityCard.addView(revokeThisButton)
        sectionContent(SettingsScaffoldLogic.Section.SECURITY)
            .addView(securityCard)
        sectionContent(SettingsScaffoldLogic.Section.SECURITY)
            .addView(sectionTitle("Compartidos temporales"))
        val sharesCard = card()
        sharesCard.addView(label(
            "Enlaces temporales en esta Wi-Fi", 15f, bold = true,
            topMarginDp = 0))
        sharesCard.addView(caption(
            "Comparte un archivo, carpeta o álbum desde la galería con " +
                "un enlace y QR de solo descarga que caduca (15 min, " +
                "1 h o 24 h). Solo funciona en la Wi-Fi de casa; no " +
                "abras puertos del router. Aquí puedes ver el estado " +
                "y revocar enlaces activos."))
        sharesCard.addView(secondaryButton(
            "Ver compartidos…", R.drawable.ic_share) {
            SharingUi.showShares(this@MainActivity, repository)
        })
        sectionContent(SettingsScaffoldLogic.Section.SECURITY)
            .addView(sharesCard)

        // ---- Sincronización y subida ----
        val autoCard = card()
        autoSwitch = Switch(this@MainActivity)
        autoCard.addView(switchRow(
            "Subida automática",
            "Al detectar fotos nuevas y cada 6 horas como red de seguridad, " +
                "solo con Wi-Fi (red no medida) y batería no baja.",
            autoSwitch
        ))
        existingSwitch = Switch(this@MainActivity)
        autoCard.addView(switchRow(
            "Incluir fotos ya existentes",
            "Por defecto solo se suben las fotos nuevas desde la activación. " +
                "Actívalo para subir también el carrete anterior; el servidor " +
                "deduplica por SHA-256.",
            existingSwitch
        ))
        videosSwitch = Switch(this@MainActivity)
        autoCard.addView(switchRow(
            "Incluir vídeos nuevos",
            "Desactivado por defecto. Solo vídeos grabados desde que lo " +
                "actives (nunca el histórico), máximo 10 por ejecución y " +
                "solo Wi-Fi. Los vídeos ocupan mucho: vigila cuota y backup.",
            videosSwitch
        ))
        autoCard.addView(caption(
            "Los cambios de esta sección se aplican al pulsar " +
                "«Guardar configuración»."
        ))
        sectionContent(SettingsScaffoldLogic.Section.SYNC)
            .addView(autoCard)

        // Filtros de subida controlada: carpetas locales, formatos y
        // previsualización antes de incluir archivos antiguos.
        val filters = FiltersSection(
            activity = this@MainActivity,
            settings = settings,
            onHistoricalConfirmed = {
                existingSwitch.isChecked = settings.includeExisting
                videosSwitch.isChecked = settings.includeVideos
                if (settings.autoSync) {
                    SyncWorker.schedulePeriodic(this@MainActivity)
                    SyncWorker.scheduleContentWatcher(
                        this@MainActivity, replace = true
                    )
                }
                refreshStatus()
            },
            requestAudioPermission = { requestAudioPermission() },
            hasAudioPermission = { hasAudioPermission() },
            toast = { toast(it) }
        )
        filtersSection = filters
        filters.build(
            sectionContent(SettingsScaffoldLogic.Section.SYNC))

        // ---- Almacenamiento y copias ----
        sectionContent(SettingsScaffoldLogic.Section.STORAGE)
            .addView(sectionTitle("Caché offline (sin conexión)"))
        val offlineCard = card()
        val offlineSwitch = Switch(this@MainActivity).apply {
            isChecked = settings.offlineEnabled
            setOnCheckedChangeListener { _, checked ->
                settings.offlineEnabled = checked
                toast(
                    if (checked) {
                        "Caché offline activada: se descargará por Wi-Fi."
                    } else {
                        "Caché offline pausada; lo guardado se conserva."
                    })
            }
        }
        offlineCard.addView(switchRow(
            "Guardar favoritos y recientes",
            "Miniaturas/previews y originales pequeños (≤25 MiB) " +
                "en almacenamiento privado de la app, solo por " +
                "Wi-Fi, con eviction LRU. No es copia de seguridad " +
                "y vaciarla no borra originales.",
            offlineSwitch
        ))
        val offlineStatus = label("", 14f, topMarginDp = 6)
        fun refreshOfflineStatus() {
            thread {
                val cache = OfflineCache(this@MainActivity)
                val entries = cache.entries()
                val bytes = OfflineLogic.totalBytes(entries)
                val last = settings.offlineLastSyncMs
                ui {
                    offlineStatus.text =
                        "${entries.size} archivos · " +
                            "${formatBytes(bytes)} de " +
                            "${formatBytes(settings.offlineLimitBytes)}" +
                            if (last > 0) {
                                " · última actualización " +
                                    UiKit.formatDate(last / 1000)
                            } else {
                                " · sin actualizar todavía"
                            }
                }
            }
        }
        offlineCard.addView(offlineStatus)
        offlineCard.addView(secondaryButton(
            "Límite: " + (OfflinePolicy.LIMIT_OPTIONS.firstOrNull { it.second == settings.offlineLimitBytes }?.first ?: "500 MB")
        ) {
            val labels = OfflinePolicy.LIMIT_OPTIONS.map { it.first }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Límite de caché offline")
                .setItems(labels.toTypedArray()) { _, which ->
                    settings.offlineLimitBytes =
                        OfflinePolicy.LIMIT_OPTIONS[which].second
                    thread {
                        val evicted = OfflineCache(this@MainActivity)
                            .enforceLimit(settings.offlineLimitBytes)
                        ui {
                            toast(
                                "Límite: ${labels[which]}" +
                                    if (evicted > 0) {
                                        " · $evicted fuera de caché (LRU)"
                                    } else {
                                        ""
                                    })
                            refreshOfflineStatus()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .showTranslated()
        })
        offlineCard.addView(secondaryButton(
            "Actualizar caché ahora (solo Wi-Fi)"
        ) {
            if (!settings.offlineEnabled) {
                toast("Activa primero la caché offline.")
            } else {
                toast("Actualizando caché offline por Wi-Fi…")
                thread {
                    try {
                        val summary = OfflineCache(this@MainActivity)
                            .sync(
                                this@MainActivity, repository,
                                settings.offlineLimitBytes)
                        settings.offlineLastSyncMs =
                            System.currentTimeMillis()
                        ui {
                            toast(
                                "Caché offline: ${summary.entries} " +
                                    "archivos, " +
                                    formatBytes(summary.bytes) + ".")
                            refreshOfflineStatus()
                        }
                    } catch (e: Throwable) {
                        CrashLog.record(
                            this@MainActivity, "caché offline", e)
                        ui { toast(UiLogic.friendlyError(e.message)) }
                    }
                }
            }
        })
        offlineCard.addView(secondaryButton("Vaciar caché offline") {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Vaciar caché offline")
                .setMessage(
                    "Se borrará solo la caché local de este " +
                        "teléfono. Los originales de NestStore no se " +
                        "tocan; la caché no es copia de seguridad.")
                .setPositiveButton("Vaciar") { _, _ ->
                    thread {
                        val removed = OfflineCache(this@MainActivity)
                            .clear()
                        ui {
                            toast("Caché vaciada: $removed archivos.")
                            refreshOfflineStatus()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .showTranslated()
        })
        sectionContent(SettingsScaffoldLogic.Section.STORAGE)
            .addView(offlineCard)
        refreshOfflineStatus()

        // ---- Avanzado y diagnóstico ----
        sectionContent(SettingsScaffoldLogic.Section.ADVANCED)
            .addView(sectionTitle("Actualización de la app"))
        val updateCard = card()
        updateStatusView = label("", 14f, topMarginDp = 0)
        updateCard.addView(updateStatusView)
        updateCard.addView(secondaryButton("Buscar actualización", R.drawable.ic_refresh) {
            checkForUpdate(manual = true)
        })
        sectionContent(SettingsScaffoldLogic.Section.ADVANCED)
            .addView(updateCard)
        sectionContent(SettingsScaffoldLogic.Section.ADVANCED)
            .addView(sectionTitle("Diagnóstico"))
        val diagCard = card()
        diagCard.addView(label("Último fallo registrado", 15f, bold = true, topMarginDp = 0))
        crashLogView = label("", 12f, topMarginDp = 6).apply {
            // El crashlog es dato diagnóstico, no UI: nunca debe
            // pasar por la traducción compuesta (v1.47.4).
            tag = UiKit.NO_I18N_TAG
            setTextIsSelectable(true)
        }
        diagCard.addView(crashLogView)
        diagCard.addView(label(
            "Rendimiento local (servidor y miniaturas, sin telemetría)",
            15f, bold = true, topMarginDp = 14
        ))
        val perfView = label(
            I18n.t("common.loading"), 12f, topMarginDp = 6
        ).apply { setTextIsSelectable(true) }
        diagCard.addView(perfView)
        val diagLoad = SectionLoad()
        fun refreshDiagnostics(force: Boolean = false) {
            if (!diagLoad.begin(force)) return
            perfView.text = I18n.t("common.loading")
            thread {
                val result = runCatching {
                    repository.diagnostics().formatLines()
                }
                ui {
                    diagLoad.finish(result.isSuccess)
                    perfView.text = result.fold(
                        onSuccess = { lines ->
                            (lines + listOfNotNull(
                                imageLoader?.statsLine(),
                                settings.lastSyncSummary
                                    .takeIf { it.isNotBlank() }
                                    ?.let {
                                        "Última sincronización: $it"
                                    }
                            )).joinToString("\n")
                        },
                        onFailure = {
                            I18n.t(
                                "section.load_error", I18n.current,
                                UiLogic.friendlyError(it.message))
                        })
                }
            }
        }
        registerSettingsAutoLoad(
            SettingsScaffoldLogic.Section.ADVANCED) {
            refreshDiagnostics()
        }
        diagCard.addView(secondaryButton(
            "Actualizar", R.drawable.ic_refresh
        ) { refreshDiagnostics(force = true) })
        sectionContent(SettingsScaffoldLogic.Section.ADVANCED)
            .addView(diagCard)

        // Plataforma + servicios compactos (v1.53.0): detalle de
        // cada servicio tras «i», un solo toggle Arrancar/Cerrar y
        // tab inferior propio mientras esté encendido.
        // ---- Servicios ----
        sectionContent(SettingsScaffoldLogic.Section.SERVICES)
            .addView(sectionTitle("Plataforma y servicios"))
        val platformCard = card()
        platformCard.addView(label(
            I18n.t("platform.intro"), 14f, topMarginDp = 0))
        val platformView = label(
            I18n.t("common.loading"), 12f, topMarginDp = 6
        ).apply {
            tag = UiKit.NO_I18N_TAG
            setTextIsSelectable(true)
        }
        platformCard.addView(platformView)
        val serviceRows = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val platformLoad = SectionLoad()
        fun refreshPlatform(force: Boolean = false) {
            if (!platformLoad.begin(force)) return
            if (serviceEntries.isEmpty()) {
                platformView.text = I18n.t("common.loading")
            }
            thread {
                val summary = runCatching {
                    repository.platformServices()
                }
                ui {
                    platformLoad.finish(summary.isSuccess)
                    summary.onSuccess { value ->
                        platformView.text = value
                            .formatPlatformLines()
                            .joinToString("\n")
                        updateServiceEntries(value.services)
                        serviceRows.removeAllViews()
                        value.services.forEach { entry ->
                            serviceRows.addView(buildServiceRow(
                                entry, SCREEN_SETTINGS))
                        }
                    }.onFailure {
                        platformView.text = I18n.t(
                            "section.load_error", I18n.current,
                            UiLogic.friendlyError(it.message))
                    }
                }
            }
        }
        platformRefresh = { refreshPlatform(force = true) }
        registerSettingsAutoLoad(
            SettingsScaffoldLogic.Section.SERVICES) {
            refreshPlatform()
        }
        platformCard.addView(secondaryButton(
            "Actualizar", R.drawable.ic_refresh
        ) { refreshPlatform(force = true) })
        sectionContent(SettingsScaffoldLogic.Section.SERVICES)
            .addView(platformCard)
        sectionContent(SettingsScaffoldLogic.Section.SERVICES)
            .addView(serviceRows)

        // Análisis derivado local (v1.25.0, C1): opt-in por tipo,
        // apagado por defecto. OCR/etiquetas ML Kit on-device en
        // este teléfono; solo el resultado viaja a NestStore por LAN.
        // ---- Análisis local ----
        sectionContent(SettingsScaffoldLogic.Section.ANALYSIS)
            .addView(sectionTitle("Análisis local (opt-in)"))
        val analysisCard = card()
        analysisCard.addView(label(
            "Similares por hash perceptual, texto en imágenes " +
                "(OCR) y etiquetas de objetos/escenas. Todo se " +
                "calcula en este teléfono sin nube; el servidor solo " +
                "guarda el resultado y lo indexa (FTS5) para buscar. " +
                "Nada se borra automáticamente.",
            14f, topMarginDp = 0
        ))
        val analysisStatusView = label(
            settings.analysisLastSummary.ifBlank {
                settings.analysisPrefs.summary()
            }, 12f, topMarginDp = 8
        ).apply { setTextIsSelectable(true) }
        fun saveAnalysisPrefs(update: (AnalysisPrefs) -> AnalysisPrefs) {
            val prefs = update(settings.analysisPrefs)
            settings.analysisPrefs = prefs
            AnalysisWorker.schedulePeriodic(this@MainActivity, prefs)
            analysisStatusView.text = prefs.summary()
            toast(prefs.summary())
        }
        fun analysisSwitch(
            title: String, description: String, checked: Boolean,
            onChange: (Boolean) -> Unit
        ) {
            val switch = Switch(this@MainActivity).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, value -> onChange(value) }
            }
            analysisCard.addView(switchRow(title, description, switch))
        }
        val initialPrefs = settings.analysisPrefs
        analysisSwitch(
            "Similares (ráfagas y casi-duplicados)",
            "Hash perceptual dHash de cada imagen; grupos con " +
                "umbral conservador en Galería → Limpieza, con " +
                "comparación visual antes de papelera lógica. " +
                "Los exactos SHA-256 van aparte.",
            initialPrefs.phashEnabled
        ) { value ->
            saveAnalysisPrefs { it.copy(phashEnabled = value) }
        }
        analysisSwitch(
            "Texto en imágenes (OCR)",
            "Lee texto de capturas/facturas en este teléfono " +
                "(ML Kit latino on-device) y lo indexa en el " +
                "el servidor para buscar por contenido.",
            initialPrefs.ocrEnabled
        ) { value ->
            saveAnalysisPrefs { it.copy(ocrEnabled = value) }
        }
        analysisSwitch(
            "Objetos y escenas (etiquetas sugeridas)",
            "Etiquetas automáticas editables (perro, playa, " +
                "comida…) con confianza; puedes aceptarlas o " +
                "rechazarlas en el detalle de cada foto. No se " +
                "mezclan con tus etiquetas manuales.",
            initialPrefs.labelsEnabled
        ) { value ->
            saveAnalysisPrefs { it.copy(labelsEnabled = value) }
        }
        analysisSwitch(
            "Solo con Wi-Fi",
            "El análisis descarga miniaturas/previews de NestStore: " +
                "con esto activo espera a red no medida.",
            initialPrefs.wifiOnly
        ) { value ->
            saveAnalysisPrefs { it.copy(wifiOnly = value) }
        }
        analysisSwitch(
            "Solo cargando",
            "Recomendado para el histórico: OCR/etiquetado " +
                "consumen CPU y batería de este teléfono.",
            initialPrefs.chargingOnly
        ) { value ->
            saveAnalysisPrefs { it.copy(chargingOnly = value) }
        }
        analysisCard.addView(analysisStatusView)
        analysisCard.addView(secondaryButton(
            "Analizar ahora", R.drawable.ic_refresh
        ) {
            val prefs = settings.analysisPrefs
            if (!prefs.anyEnabled) {
                toast("Activa primero algún tipo de análisis.")
            } else {
                AnalysisWorker.enqueue(this@MainActivity, prefs)
                analysisStatusView.text =
                    "Análisis encolado: se ejecutará con " +
                        listOfNotNull(
                            if (prefs.wifiOnly) "Wi-Fi" else null,
                            if (prefs.chargingOnly) "carga" else null
                        ).joinToString(" y ")
                            .ifEmpty { "red disponible" } +
                        ". Progreso aquí al volver a Ajustes."
                toast("Análisis encolado.")
            }
        })
        analysisCard.addView(secondaryButton(
            "Cancelar análisis en curso"
        ) {
            AnalysisWorker.cancel(this@MainActivity)
            analysisStatusView.text =
                "Cancelación pedida: lo ya enviado queda guardado; " +
                    "el resto queda pendiente."
            toast("Análisis cancelado.")
        })
        analysisCard.addView(secondaryButton(
            "Leer progreso del servidor", R.drawable.ic_refresh
        ) {
            analysisStatusView.text = "Leyendo progreso…"
            thread {
                val lines = runCatching {
                    repository.analysisStatus().formatLines()
                }.getOrElse {
                    listOf("No se pudo leer el progreso: " +
                        (it.message ?: "error de red") +
                        " (¿servidor anterior a 1.19.0?)")
                }
                ui {
                    analysisStatusView.text =
                        (lines + listOfNotNull(
                            settings.analysisLastSummary
                                .takeIf { it.isNotBlank() }
                        )).joinToString("\n")
                }
            }
        })
        analysisCard.addView(secondaryButton(
            "Calcular hashes en el servidor (miniaturas)"
        ) {
            thread {
                val message = runCatching {
                    val (stored, pillow) = repository.phashBackfill()
                    if (pillow) {
                        "Hashes calculados en el servidor: $stored. " +
                            "Revisa Galería → Limpieza → Similares."
                    } else {
                        "El servidor no tiene Pillow: activa " +
                            "«Similares» y pulsa «Analizar ahora»."
                    }
                }.getOrElse {
                    "No se pudo: ${it.message ?: "error de red"}"
                }
                ui { toast(message) }
            }
        })
        sectionContent(SettingsScaffoldLogic.Section.ANALYSIS)
            .addView(analysisCard)

        // Bloque C2 (v1.26.0): lugares opt-in, sync selectiva,
        // invitados LAN, tema CSV, accesibilidad y avisos.
        C2Ui.build(
            this@MainActivity,
            sectionContent(SettingsScaffoldLogic.Section.ANALYSIS),
            settings, repository,
            onImportTheme = { pickThemeCsv() },
            onRecreate = { recreate() },
            placesParent =
                sectionContent(SettingsScaffoldLogic.Section.ANALYSIS),
            selectiveParent =
                sectionContent(SettingsScaffoldLogic.Section.SYNC),
            guestsParent =
                sectionContent(SettingsScaffoldLogic.Section.SECURITY),
            miscParent =
                sectionContent(SettingsScaffoldLogic.Section.GALLERY),
            registerAutoLoad = { section, loader ->
                registerSettingsAutoLoad(section, loader)
            })

        // Bloque C3 (v1.27.0): copia cifrada/programada, restore
        // dry-run, multi-dispositivo y personas desactivadas.
        C3Ui.build(
            this@MainActivity,
            sectionContent(SettingsScaffoldLogic.Section.STORAGE),
            settings, repository,
            backupParent =
                sectionContent(SettingsScaffoldLogic.Section.STORAGE),
            devicesParent =
                sectionContent(SettingsScaffoldLogic.Section.SECURITY),
            registerAutoLoad = { section, loader ->
                registerSettingsAutoLoad(section, loader)
            },
            onOpenBackups = { openBackups() })

        // Zona de riesgo al final de Ajustes, lejos del uso diario:
        // borrado masivo lógico + papelera, con confirmaciones y sin
        // auto-purga. La misma lógica vive en Galería → Papelera.
        sectionContent(SettingsScaffoldLogic.Section.STORAGE)
            .addView(sectionTitle("Zona de riesgo"))
        val riskCard = card()
        riskCard.addView(label(
            "Borrado masivo del Drive", 15f, bold = true, topMarginDp = 0
        ))
        bulkSummaryView = label(
            "«Borrar todo» envía todo el Drive de NestStore a la papelera " +
                "(lógico y recuperable). «Vaciar papelera» borra " +
                "definitivamente solo lo que ya está en la papelera y " +
                "pide escribir VACIAR. Nada afecta a los originales de " +
                "este teléfono y no hay auto-purga.",
            14f, topMarginDp = 6
        )
        riskCard.addView(bulkSummaryView)
        riskCard.addView(secondaryButton(
            "Actualizar recuento", R.drawable.ic_refresh
        ) { refreshBulkAndStats(manual = true) })
        val deleteAll = dangerButton("Borrar todo…") {
            bulkController.confirmTrashAll()
        }
        riskCard.addView(deleteAll)
        val restoreAll = secondaryButton("Restaurar todo…") {
            bulkController.confirmRestoreAll()
        }
        riskCard.addView(restoreAll)
        val purgeTrash = dangerButton("Vaciar papelera…") {
            bulkController.confirmPurgeTrash()
        }
        riskCard.addView(purgeTrash)
        bulkSettingsButtons = listOf(deleteAll, restoreAll, purgeTrash)
        sectionContent(SettingsScaffoldLogic.Section.STORAGE)
            .addView(riskCard)

        // ---- Clúster doméstico (v1.42.0) ----
        val cluster = ClusterUi(
            activity = this@MainActivity,
            repository = repository,
            toast = { toast(it) },
            onScanQr = {
                startActivityForResult(
                    Intent(this@MainActivity, QrScannerActivity::class.java),
                    REQ_CLUSTER_QR)
            }
        )
        clusterUi = cluster
        sectionContent(SettingsScaffoldLogic.Section.CLUSTER)
            .addView(cluster.build())

        // ---- Familia y permisos (v1.44.0) ----
        val family = FamilyUi(
            activity = this@MainActivity,
            repository = repository,
            toast = { toast(it) },
            onAcceptInvite = { acceptFamilyInvite(it) }
        )
        familyUi = family
        sectionContent(SettingsScaffoldLogic.Section.FAMILY)
            .addView(family.build())

        // ---- Experiencia bloque D (v1.45.0) ----
        val blockD = BlockDUi(
            activity = this@MainActivity,
            repository = repository,
            settings = settings,
            toast = { toast(it) }
        )
        blockDUi = blockD
        sectionContent(SettingsScaffoldLogic.Section.EXPERIENCE)
            .addView(blockD.build())
        refreshSettingsSummaries()
    }

    /** Resumen de estado de cada scaffold (sin secretos). */
    private fun settingsSectionSummary(
        section: SettingsScaffoldLogic.Section
    ): String = when (section) {
        SettingsScaffoldLogic.Section.CONNECTION ->
            "PocketServer por Wi-Fi · URL de respaldo y frase de emparejamiento"
        SettingsScaffoldLogic.Section.SYNC ->
            if (settings.autoSync) {
                "Subida automática activada" +
                    if (settings.includeExisting) {
                        " · incluye existentes"
                    } else {
                        " · solo fotos nuevas"
                    }
            } else {
                "Subida automática pausada"
            }
        SettingsScaffoldLogic.Section.GALLERY ->
            "${settings.themePalette.label} · " +
                "${settings.themePreference.label} · fotos " +
                settings.galleryDensity.label.lowercase()
        SettingsScaffoldLogic.Section.ANALYSIS ->
            settings.analysisPrefs.summary()
        SettingsScaffoldLogic.Section.SECURITY ->
            settings.pairingSummary.ifBlank {
                "Emparejamiento, dispositivos y compartidos"
            }
        SettingsScaffoldLogic.Section.FAMILY ->
            "Usuarios, espacios, álbum compartido, permisos y VPN"
        SettingsScaffoldLogic.Section.EXPERIENCE ->
            "Recuerdos, álbumes inteligentes, personas locales, " +
                "música, documentos y mapa de nodos"
        SettingsScaffoldLogic.Section.SERVICES ->
            "Notas y servicios ligeros bajo demanda, solo LAN"
        SettingsScaffoldLogic.Section.CLUSTER ->
            "Nodos, réplicas ×1/×2/×3 y unión por QR"
        SettingsScaffoldLogic.Section.STORAGE ->
            UploadDestinationLogic.storageSummary(
                settings.offlineEnabled)
        SettingsScaffoldLogic.Section.ADVANCED ->
            "Versión " + runCatching {
                packageManager.getPackageInfo(packageName, 0)
                    .versionName
            }.getOrNull().orEmpty() +
                " · actualización y diagnóstico"
    }

    private fun refreshSettingsSummaries() {
        for ((section, scaffold) in settingsScaffolds) {
            scaffold.setSummary(settingsSectionSummary(section))
        }
        screens[SCREEN_SETTINGS]?.post {
            screens[SCREEN_SETTINGS]?.let { UiKit.translateTree(it) }
        }
    }

    /** Alterna una sección y persiste solo ese cambio. */
    private fun toggleSettingsSection(
        section: SettingsScaffoldLogic.Section
    ) {
        if (settingsSearchQuery.isNotBlank()) {
            // Con búsqueda activa el despliegue es temporal: no se
            // reescribe el estado guardado al tocar cabeceras.
            val scaffold = settingsScaffolds[section] ?: return
            scaffold.setExpanded(!scaffold.expanded)
            autoLoadExpandedSettingsSections()
            return
        }
        val updated = SettingsScaffoldLogic.toggle(
            settings.settingsSectionsExpanded, section
        )
        settings.settingsSectionsExpanded = updated
        settingsScaffolds[section]?.setExpanded(section in updated)
        autoLoadExpandedSettingsSections()
    }

    /** Filtra scaffolds por búsqueda sin tocar lo persistido. */
    private fun applySettingsSearch() {
        val persisted = settings.settingsSectionsExpanded
        var anyVisible = false
        for ((section, scaffold) in settingsScaffolds) {
            val visible = SettingsScaffoldLogic.matches(
                section, scaffold.summary, settingsSearchQuery
            )
            scaffold.setVisibleSection(visible)
            if (visible) anyVisible = true
            scaffold.setExpanded(
                SettingsScaffoldLogic.effectiveExpanded(
                    persisted, section, settingsSearchQuery,
                    scaffold.summary
                )
            )
        }
        settingsNoResultsView?.visibility =
            if (anyVisible) View.GONE else View.VISIBLE
        autoLoadExpandedSettingsSections()
    }

    private fun syncBulkSettingsButtons() {
        val summary = lastBulkSummary
        bulkSettingsButtons.forEachIndexed { index, button ->
            button.isEnabled = !bulkSettingsBusy && when (index) {
                0 -> summary?.liveCount != 0L
                else -> summary?.trashedCount != 0L
            }
        }
    }

    /**
     * Recuento bulk + /api/stats tras una acción masiva o a petición:
     * actualiza la zona de riesgo y el resumen de espacio de
     * Sincronización. Un fallo se muestra sin tocar los botones.
     */
    private fun refreshBulkAndStats(manual: Boolean = false) {
        if (manual && bulkSettingsBusy) return
        if (manual) bulkSummaryView?.text = "Contando archivos de NestStore…"
        thread {
            try {
                val summary = repository.bulkSummary()
                val stats = runCatching { repository.stats() }.getOrNull()
                ui {
                    lastBulkSummary = summary
                    bulkSummaryView?.text = buildString {
                        append(
                            "En el Drive: " +
                                BulkLogic.filesText(summary.liveCount) +
                                (summary.liveBytes?.let {
                                    " (${formatBytes(it)})"
                                }.orEmpty()) + ". "
                        )
                        append(
                            "En la papelera: " +
                                BulkLogic.filesText(summary.trashedCount) +
                                (summary.trashedBytes?.let {
                                    " (${formatBytes(it)})"
                                }.orEmpty()) + "."
                        )
                        BulkLogic.trashAgeText(
                            summary.oldestDeletedAtSec,
                            System.currentTimeMillis() / 1000
                        )?.let { append(" $it") }
                        append(
                            "\n«Borrar todo» es lógico y recuperable; " +
                                "«Vaciar papelera» es permanente y pide " +
                                "escribir VACIAR. Sin auto-purga."
                        )
                    }
                    if (stats != null) {
                        val text = formatStats(stats)
                        settings.lastStatsSummary = text
                        if (::statsView.isInitialized) statsView.text = text
                    }
                    syncBulkSettingsButtons()
                }
            } catch (e: Throwable) {
                CrashLog.record(this, "bulk recuento ajustes", e)
                ui {
                    bulkSummaryView?.text =
                        "No se pudo obtener el recuento: " +
                            UiLogic.friendlyError(e.message)
                    syncBulkSettingsButtons()
                }
            }
        }
    }

    private fun loadIntoUi() {
        urlField.setText(settings.serverUrl)
        passphraseField.setText("")
        refreshSecurityUi(forceName = true)
        autoSwitch.isChecked = settings.autoSync
        existingSwitch.isChecked = settings.includeExisting
        videosSwitch.isChecked = settings.includeVideos
        if (::crashLogView.isInitialized) {
            crashLogView.text = CrashLog.summary(this)
        }
        if (::updateStatusView.isInitialized && ::updateManager.isInitialized) {
            updateStatusView.text =
                "Versión instalada: ${updateManager.currentVersionName} " +
                    "(${updateManager.currentVersionCode}). Las nuevas versiones se " +
                    "publican en el servidor PocketServer y se instalan desde aquí."
        }
    }

    /** Guarda la configuración; devuelve true si es válida. */
    private fun saveConfig(showToast: Boolean = true): Boolean {
        val typedUrl = urlField.text.toString().trim()
        if (typedUrl.isNotEmpty()) {
            val urlResult = ServerUrl.validate(typedUrl)
            if (urlResult is ServerUrl.Result.Error) {
                toast(urlResult.message)
                statusView.text = urlResult.message
                return false
            }
            val normalized = (urlResult as ServerUrl.Result.Ok).normalized
            settings.serverUrl = normalized
            urlField.setText(normalized)
        }

        val typed = passphraseField.text.toString()
        if (typed.isNotEmpty()) {
            passphraseField.setText("")
            if (settings.deviceCredential()?.verified == true) {
                // Ya emparejado: la maestra no se guarda; para gestionar
                // dispositivos se pide en el diálogo de Seguridad.
                toast(
                    "Este dispositivo ya está emparejado: la frase maestra " +
                        "no se ha guardado. Úsala en Seguridad → Ver dispositivos."
                )
            } else {
                // Se guarda cifrada solo hasta verificar el emparejamiento.
                settings.saveMasterPassphrase(typed)
                repository.invalidate()
            }
            refreshSecurityUi()
        }
        if (!settings.hasNormalCredential()) {
            toast(
                if (settings.deviceRevoked) {
                    "Dispositivo revocado o no emparejado: introduce la frase " +
                        "maestra para volver a emparejarlo."
                } else {
                    "Introduce la frase maestra para emparejar este teléfono."
                }
            )
            refreshSecurityUi()
            return false
        }

        settings.includeExisting = existingSwitch.isChecked
        val videosWereEnabled = settings.includeVideos
        settings.includeVideos = videosSwitch.isChecked
        if (videosSwitch.isChecked && !videosWereEnabled) {
            // Corte en la activación: solo vídeos nuevos desde ahora.
            settings.videoActivationEpochSec = System.currentTimeMillis() / 1000
            if (!hasVideoPermission()) requestMediaPermission()
        }
        val auto = autoSwitch.isChecked
        settings.autoSync = auto
        if (auto) {
            if (settings.activationEpochSec == 0L) {
                settings.activationEpochSec = System.currentTimeMillis() / 1000
            }
            SyncWorker.schedulePeriodic(this)
            SyncWorker.scheduleContentWatcher(
                this, replace = videosSwitch.isChecked != videosWereEnabled
            )
        } else {
            SyncWorker.cancelAutomatic(this)
        }
        if (showToast) toast("Configuración guardada.")
        if (::repository.isInitialized) repository.invalidate()
        refreshStatus()
        return true
    }

    private fun discoverServer(
        auto: Boolean = false,
        options: ServerDiscovery.Options = ServerDiscovery.Options()
    ) {
        if (!auto && !saveConfig(showToast = false)) return
        if (!settings.hasNormalCredential()) {
            // Primera instalación / revocado: descubrir primero
            // (sin enviar credencial) y pedir la frase después.
            statusView.text = "Buscando NestStore en la Wi-Fi…"
            thread {
                val (found, message) = try {
                    ServerDiscovery.discoverUnpaired(
                        this, settings
                    ) { progress ->
                        ui { statusView.text = progress }
                    }
                } catch (e: Throwable) {
                    CrashLog.record(this, "descubrimiento sin emparejar", e)
                    null to ("Error buscando el servidor: " +
                        (e.message ?: "error de red"))
                }
                ui {
                    statusView.text = message
                    if (found != null &&
                        ::urlField.isInitialized
                    ) {
                        urlField.setText(found.url)
                    }
                    refreshSecurityUi()
                    refreshStatus(keepStatus = true)
                }
            }
            return
        }
        statusView.text = if (options.isTest) {
            "Prueba de redescubrimiento: ignorando la última URL…"
        } else {
            "Buscando NestStore en la Wi-Fi…"
        }
        thread {
            val result = try {
                ServerDiscovery.resolve(this, settings, { progress ->
                    ui { statusView.text = progress }
                }, options)
            } catch (t: Throwable) {
                CrashLog.record(this, "descubrimiento", t)
                ui {
                    statusView.text =
                        "Error buscando el servidor: ${t.message ?: t.javaClass.simpleName}"
                }
                return@thread
            }
            ui {
                when (result) {
                    is ServerDiscovery.Result.Found -> {
                        urlField.setText(result.verified.url)
                        val summary = formatStats(result.verified.stats)
                        settings.lastStatsSummary = summary
                        statusView.text =
                            "NestStore encontrado por ${result.verified.source}: " +
                                "${result.verified.url} (servidor v${result.verified.health.version})." +
                                (result.verified.pairingMessage?.let { " $it" } ?: "")
                        repository.invalidate()
                        if (screens[SCREEN_GALLERY]?.visibility == View.VISIBLE) {
                            galleryScreen?.invalidateAndRefresh()
                        }
                    }
                    is ServerDiscovery.Result.NotFound -> statusView.text = result.message
                    is ServerDiscovery.Result.AuthFailed -> statusView.text = result.message
                }
                refreshSecurityUi()
                refreshStatus(keepStatus = true)
            }
        }
    }

    private fun testConnection() = discoverServer()

    /**
     * Prueba segura de redescubrimiento: no borra la última URL; el
     * descubrimiento la ignora y solo la sustituye si verifica el mismo
     * server_id por mDNS/broadcast/escaneo. Si falla, la restaura.
     */
    private fun testRediscovery() {
        if (rediscoveryBusy) {
            toast("La prueba de redescubrimiento ya está en marcha.")
            return
        }
        if (!saveConfig(showToast = false)) return
        rediscoveryBusy = true
        repository.invalidate()
        statusView.text =
            "Prueba de redescubrimiento: ignorando la última URL guardada…"
        thread {
            val result = try {
                ServerDiscovery.resolve(
                    this, settings,
                    { progress -> ui { statusView.text = progress } },
                    ServerDiscovery.Options(skipLastUrl = true, isTest = true)
                )
            } catch (t: Throwable) {
                CrashLog.record(this, "prueba redescubrimiento", t)
                null
            }
            ui {
                rediscoveryBusy = false
                if (result == null) {
                    statusView.text =
                        "La prueba falló. Revisa el último fallo en " +
                            "Ajustes → Diagnóstico."
                } else {
                    statusView.text = result.diagnostic.summary()
                    urlField.setText(settings.serverUrl)
                    if (result is ServerDiscovery.Result.Found) {
                        settings.lastStatsSummary =
                            formatStats(result.verified.stats)
                        repository.invalidate()
                        galleryScreen?.invalidateAndRefresh()
                    }
                }
                refreshSecurityUi()
                refreshStatus(keepStatus = true)
            }
        }
    }

    private fun openBatterySettings() {
        val intents = listOf(
            Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(
                AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                // Probar el siguiente destino.
            }
        }
        toast(
            "Abre Ajustes → Batería → uso en segundo plano y permite " +
                "NestStore sin restricciones."
        )
    }

    /**
     * Limpia TODO el estado pendiente de subida: álbum, carpeta,
     * nueva versión y archivos ya elegidos esperando destino.
     * Cancelar en cualquier paso (SAF o diálogo, también atrás /
     * tocar fuera) pasa por aquí: nada queda colgado ni contamina
     * la siguiente subida.
     */
    private fun clearPendingUpload() {
        uploadFlowGeneration++
        settings.pendingUploadFolderId = ""
        settings.clearPendingUploadAlbum()
        settings.pendingVersionFileId = ""
        settings.pendingVersionFileName = ""
        pendingPickedFiles = null
    }

    /**
     * «Subir archivo…» / «Subir a este álbum» (v1.47.2): primero
     * SIEMPRE el selector SAF de archivos, sin diálogo de destino
     * antes. Con álbum abierto el destino álbum queda fijado (raíz
     * por defecto) y tras elegir archivos solo se confirma, con la
     * carpeta física como opción secundaria. Genérico: tras SAF se
     * elige carpeta destino (raíz u otra) y álbum opcional. El
     * orden lo fija [UploadFlowLogic]; cancelar limpia el pendiente.
     */
    private fun chooseUploadDestination(album: Album? = null) {
        if (!saveConfig(showToast = false)) return
        // Genérico o con álbum: ningún destino anterior sobrevive.
        clearPendingUpload()
        if (album != null) {
            settings.setPendingUploadAlbum(album.id, album.name)
            settings.pendingUploadFolderId = Settings.ROOT_FOLDER
            settings.pendingUploadFolderLabel = "Raíz"
        }
        if (!openDocumentPicker()) clearPendingUpload()
    }

    /**
     * Carga las carpetas destino DESPUÉS de SAF (genérico, o la
     * opción secundaria «Carpeta…» del flujo álbum). Si la carga
     * falla el diálogo ofrece reintentar sin bloquear la raíz.
     */
    private fun loadFolderDestination(
        album: Album?,
        preselectFolderId: String?,
        positiveLabel: String,
        onFolderChosen: (String?, String) -> Unit
    ) {
        val generation = uploadFlowGeneration
        statusView.text = "Leyendo carpetas de NestStore…"
        thread {
            val foldersResult = runCatching { repository.folders() }
            ui {
                // Si se canceló mientras cargaba, no resucitar diálogo.
                if (pendingPickedFiles == null ||
                    generation != uploadFlowGeneration) {
                    refreshStatus()
                    return@ui
                }
                showFolderDestinationDialog(
                    album = album,
                    folders = foldersResult.getOrDefault(emptyList()),
                    foldersError = foldersResult.exceptionOrNull()
                        ?.message,
                    preselectFolderId = preselectFolderId,
                    positiveLabel = positiveLabel,
                    onFolderChosen = onFolderChosen
                )
                refreshStatus()
            }
        }
    }

    /** Fila seleccionable de un selector custom (marcador fijo). */
    private fun destinationOptionRow(
        text: String,
        depth: Int,
        selected: Boolean,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(8 + depth * 18), dp(6), dp(8), dp(6))
            isClickable = true
            isFocusable = true
            contentDescription =
                text + if (selected) ", seleccionado" else ""
            setOnClickListener { onClick() }
        }
        row.addView(label(
            if (selected) "●" else "○", 16f, topMarginDp = 0
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                dp(28), ViewGroup.LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER
        })
        row.addView(label(text, 15f, bold = selected, topMarginDp = 0)
            .apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                maxLines = 2
            })
        return row
    }

    /**
     * Selector custom de carpeta destino (setView, nunca
     * setMessage+setItems: esa combinación oculta la lista y solo
     * dejaba «Cancelar»). Raíz/Todas, carpetas y subcarpetas
     * indentadas, crear carpeta y confirmar/cancelar.
     */
    private fun showFolderDestinationDialog(
        album: Album?,
        folders: List<DriveFolder>,
        foldersError: String?,
        preselectFolderId: String?,
        positiveLabel: String,
        onFolderChosen: (String?, String) -> Unit
    ) {
        val options = UploadDestinationLogic.folderOptions(folders)
        var selected = options.firstOrNull {
            it.id == preselectFolderId
        } ?: options.first()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        content.addView(caption(
            if (album != null) {
                "Opcional: dónde vivirá el archivo. Sin cambiar " +
                    "nada se sube a la raíz y se añade a " +
                    "«${album.name}»."
            } else {
                "Dónde vivirá el archivo. Después puedes elegir " +
                    "un álbum (colección lógica) si quieres."
            }, topMarginDp = 0))
        lateinit var dialog: AlertDialog
        if (foldersError != null) {
            content.addView(label(
                "No se pudieron cargar las carpetas" +
                    (foldersError.takeIf { it.isNotBlank() }
                        ?.let { ": $it" } ?: "") +
                    ". Puedes subir a la raíz igualmente.",
                14f, topMarginDp = 8))
            content.addView(secondaryButton("Reintentar") {
                dialog.dismiss()
                loadFolderDestination(
                    album, selected.id, positiveLabel,
                    onFolderChosen)
            })
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(list)
        fun renderOptions() {
            list.removeAllViews()
            for (option in options) {
                list.addView(destinationOptionRow(
                    option.label, option.depth,
                    option.id == selected.id
                ) {
                    selected = option
                    renderOptions()
                })
            }
        }
        renderOptions()
        content.addView(secondaryButton("＋ Nueva carpeta…") {
            promptCreateUploadFolder(folders, selected) { created ->
                dialog.dismiss()
                showFolderDestinationDialog(
                    album, folders + created, null, created.id,
                    positiveLabel, onFolderChosen)
            }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(
                if (album != null) {
                    "Carpeta física para «${album.name}»"
                } else {
                    "Carpeta destino en el servidor"
                }
            )
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(positiveLabel) { _, _ ->
                onFolderChosen(selected.id, selected.path)
            }
            .setNegativeButton("Cancelar") { _, _ ->
                clearPendingUpload()
            }
            .showTranslated()
        // Atrás / tocar fuera también cancela y limpia.
        dialog.setOnCancelListener { clearPendingUpload() }
        UiKit.translateDialog(dialog)
    }

    /**
     * Crear carpeta destino: nombre + padre (raíz o cualquier
     * carpeta, preseleccionada la que estaba elegida). Al crearla
     * vuelve al selector con la carpeta nueva ya seleccionada.
     */
    private fun promptCreateUploadFolder(
        folders: List<DriveFolder>,
        preselectedParent: UploadDestinationLogic.FolderOption,
        onCreated: (DriveFolder) -> Unit
    ) {
        val options = UploadDestinationLogic.folderOptions(folders)
        var parent = options.firstOrNull {
            it.id == preselectedParent.id
        } ?: options.first()
        val nameField = EditText(this).apply {
            hint = "Nombre de la carpeta"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val errorView = label("", 14f, topMarginDp = 6)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(nameField)
            addView(errorView)
            addView(caption(
                "Dentro de (carpeta padre):", topMarginDp = 8))
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(list)
        fun renderParents() {
            list.removeAllViews()
            for (option in options) {
                list.addView(destinationOptionRow(
                    option.label, option.depth,
                    option.id == parent.id
                ) {
                    parent = option
                    renderParents()
                })
            }
        }
        renderParents()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Nueva carpeta")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Crear", null)
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val name = nameField.text.toString().trim()
                    val error = UploadDestinationLogic
                        .newFolderError(name, folders, parent.id)
                    if (error != null) {
                        errorView.text = error
                        return@setOnClickListener
                    }
                    errorView.text = "Creando carpeta…"
                    thread {
                        val result = runCatching {
                            repository.createFolder(name, parent.id)
                        }
                        ui {
                            result.onSuccess { created ->
                                dialog.dismiss()
                                toast(
                                    "Carpeta «${created.path}» " +
                                        "creada.")
                                onCreated(created)
                            }.onFailure {
                                errorView.text =
                                    "No se pudo crear: " +
                                        (it.message ?: "error") +
                                        ". Inténtalo de nuevo."
                            }
                        }
                    }
                }
        }
        dialog.showTranslated()
    }

    /** Carga álbumes tras elegir carpeta (solo flujo genérico). */
    private fun loadAlbumDestination(
        folderLabel: String,
        onAlbumChosen: (String?, String?) -> Unit
    ) {
        val generation = uploadFlowGeneration
        statusView.text = "Leyendo álbumes de NestStore…"
        thread {
            val result = runCatching { repository.albums() }
            ui {
                if (pendingPickedFiles == null ||
                    generation != uploadFlowGeneration) {
                    refreshStatus()
                    return@ui
                }
                chooseUploadAlbum(
                    folderLabel = folderLabel,
                    preselected = null,
                    albums = result.getOrDefault(emptyList()),
                    albumsError = result.exceptionOrNull()?.message,
                    onAlbumChosen = onAlbumChosen
                )
                refreshStatus()
            }
        }
    }

    /**
     * Último paso genérico (archivos y carpeta ya elegidos): álbum
     * lógico destino opcional, selector custom. Si los álbumes no
     * cargaron se puede reintentar o seguir sin álbum. Confirmar
     * encola; cancelar limpia archivos y destino pendientes.
     */
    private fun chooseUploadAlbum(
        folderLabel: String,
        preselected: Album?,
        albums: List<Album>,
        albumsError: String? = null,
        onAlbumChosen: (String?, String?) -> Unit
    ) {
        val options = UploadDestinationLogic.albumOptions(
            albums, preselected)
        var selectedId = UploadDestinationLogic
            .defaultAlbumId(preselected)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        content.addView(caption(
            "El archivo vivirá en $folderLabel. Si eliges álbum, " +
                "al terminar de subirse se añadirá también a esa " +
                "colección y se verá dentro del álbum.",
            topMarginDp = 0))
        lateinit var dialog: AlertDialog
        if (albumsError != null) {
            content.addView(label(
                "No se pudieron cargar los álbumes" +
                    (albumsError.takeIf { it.isNotBlank() }
                        ?.let { ": $it" } ?: "") +
                    ". Puedes seguir sin álbum" +
                    if (preselected != null) {
                        " o con «${preselected.name}»."
                    } else {
                        "."
                    },
                14f, topMarginDp = 8))
            content.addView(secondaryButton("Reintentar") {
                dialog.dismiss()
                loadAlbumDestination(
                    folderLabel = folderLabel,
                    onAlbumChosen = onAlbumChosen)
            })
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(list)
        fun renderOptions() {
            list.removeAllViews()
            for (option in options) {
                list.addView(destinationOptionRow(
                    option.label, 0, option.id == selectedId
                ) {
                    selectedId = option.id
                    renderOptions()
                })
            }
        }
        renderOptions()
        dialog = AlertDialog.Builder(this)
            .setTitle("Álbum destino (opcional)")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Subir") { _, _ ->
                val chosen = options.firstOrNull {
                    it.id == selectedId
                }
                onAlbumChosen(chosen?.id, chosen?.name)
            }
            .setNegativeButton("Cancelar") { _, _ ->
                clearPendingUpload()
            }
            .showTranslated()
        dialog.setOnCancelListener { clearPendingUpload() }
    }

    /** «Subir nueva versión…»: SAF único destino archivo concreto. */
    private fun chooseNewVersion(file: DriveFile) {
        clearPendingUpload()
        settings.pendingVersionFileId = file.id
        settings.pendingVersionFileName = file.name
        settings.pendingUploadFolderId = Settings.ROOT_FOLDER
        settings.pendingUploadFolderLabel =
            "Nueva versión de ${file.name}"
        toast("Elige el archivo que será la nueva versión de " +
            "«${file.name}».")
        if (!openDocumentPicker()) clearPendingUpload()
    }

    /** Abre SAF; false si ni siquiera se pudo lanzar. */
    private fun openDocumentPicker(): Boolean {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        return try {
            startActivityForResult(intent, REQ_OPEN_DOCUMENT)
            true
        } catch (e: Exception) {
            toast("No se pudo abrir el selector de archivos: ${e.message}")
            false
        }
    }

    private data class PickedFile(
        val uri: Uri,
        val name: String,
        val size: Long?,
        val mime: String,
        /** Captura desde lastModified del documento SAF, si es fiable. */
        val takenAtSec: Long? = null
    )

    /**
     * Resultado SAF (archivos ya elegidos): según la entrada
     * pendiente, encola directo (nueva versión), confirma el álbum
     * fijado con carpeta secundaria opcional, o pide destino
     * carpeta + álbum opcional (genérico). El permiso persistente
     * se toma ya, antes de cualquier diálogo posterior.
     */
    private fun enqueuePickedFiles(data: Intent?) {
        val uris = linkedSetOf<Uri>()
        data?.data?.let { uris += it }
        val clip = data?.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris += it }
            }
        }
        val versionOfFileId = settings.pendingVersionFileId
            .takeIf { it.isNotEmpty() }
        val versionOfName = settings.pendingVersionFileName
        // Nueva versión nunca lleva álbum.
        val albumId = if (versionOfFileId == null) {
            settings.pendingUploadAlbumId.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val albumLabel = if (albumId != null) {
            settings.pendingUploadAlbumLabel.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        if (uris.isEmpty()) {
            clearPendingUpload()
            toast("No se eligió ningún archivo.")
            return
        }
        for (uri in uris) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        when (UploadFlowLogic.entryForPending(
            versionOfFileId, albumId)) {
            UploadFlowLogic.Entry.NEW_VERSION -> {
                val picked = pickedFiles(listOf(uris.first()))
                clearPendingUpload()
                enqueueWithFilterCheck(
                    picked, folderId = null,
                    folderLabel = "Nueva versión de $versionOfName",
                    versionOfFileId = versionOfFileId,
                    albumId = null, albumLabel = null)
            }
            UploadFlowLogic.Entry.ALBUM -> {
                pendingPickedFiles = pickedFiles(uris.toList())
                showAlbumUploadConfirm(
                    albumId = albumId!!, albumLabel = albumLabel)
            }
            UploadFlowLogic.Entry.GENERIC -> {
                pendingPickedFiles = pickedFiles(uris.toList())
                loadFolderDestination(
                    album = null, preselectFolderId = null,
                    positiveLabel = "Continuar"
                ) { folderId, folderLabel ->
                    loadAlbumDestination(folderLabel) {
                            chosenAlbumId, chosenAlbumLabel ->
                        finishPendingEnqueue(
                            folderId, folderLabel,
                            chosenAlbumId, chosenAlbumLabel)
                    }
                }
            }
        }
    }

    private fun pickedFiles(uris: List<Uri>): List<PickedFile> =
        uris.map { uri ->
            val (name, size) = queryDisplayNameAndSize(uri)
            PickedFile(
                uri = uri,
                name = name,
                size = size,
                mime = contentResolver.getType(uri)
                    ?: "application/octet-stream",
                takenAtSec = queryLastModifiedTakenAt(uri)
            )
        }

    /**
     * Confirmación tras SAF en «Subir a este álbum»: el álbum ya
     * es el destino y la carpeta por defecto es la raíz; la
     * carpeta física solo se elige si Adrian pulsa «Carpeta…»
     * (opción secundaria). Cancelar limpia todo el pendiente.
     */
    private fun showAlbumUploadConfirm(
        albumId: String,
        albumLabel: String?
    ) {
        val count = pendingPickedFiles?.size ?: 0
        val name = albumLabel ?: "este álbum"
        val dialog = AlertDialog.Builder(this)
            .setTitle("Subir a «$name»")
            .setMessage(
                "$count archivo(s) se subirán a la raíz y se " +
                    "añadirán al álbum «$name». La carpeta física " +
                    "es opcional.")
            .setPositiveButton("Subir") { _, _ ->
                finishPendingEnqueue(
                    folderId = UploadFlowLogic.defaultFolderId(
                        UploadFlowLogic.Entry.ALBUM),
                    folderLabel = "Raíz",
                    albumId = albumId, albumLabel = albumLabel)
            }
            .setNeutralButton("Carpeta…") { _, _ ->
                loadFolderDestination(
                    album = Album(id = albumId, name = name),
                    preselectFolderId = null,
                    positiveLabel = "Subir aquí"
                ) { folderId, folderLabel ->
                    finishPendingEnqueue(
                        folderId, folderLabel, albumId, albumLabel)
                }
            }
            .setNegativeButton("Cancelar") { _, _ ->
                clearPendingUpload()
            }
            .showTranslated()
        dialog.setOnCancelListener { clearPendingUpload() }
    }

    /** Encola lo elegido en SAF y limpia el pendiente siempre. */
    private fun finishPendingEnqueue(
        folderId: String?,
        folderLabel: String,
        albumId: String?,
        albumLabel: String?
    ) {
        val picked = pendingPickedFiles
        clearPendingUpload()
        if (picked.isNullOrEmpty()) {
            toast("No se eligió ningún archivo.")
            return
        }
        enqueueWithFilterCheck(
            picked, folderId, folderLabel,
            versionOfFileId = null,
            albumId = albumId, albumLabel = albumLabel)
    }

    /**
     * Encola con aviso de filtros: la elección manual manda; si
     * los filtros bloquearían algún archivo por formato/categoría,
     * Adrian puede confirmar la excepción, subir solo los
     * permitidos o cancelar (sin dejar pendiente: ya se limpió).
     */
    private fun enqueueWithFilterCheck(
        picked: List<PickedFile>,
        folderId: String?,
        folderLabel: String,
        versionOfFileId: String?,
        albumId: String?,
        albumLabel: String?
    ) {
        val config = settings.uploadFilters
        val blocked = picked.filter { file ->
            // Sin carpeta local fiable en SAF: solo formato/categoría.
            !UploadFilterLogic.decide(config, file.name, file.mime, null).allowed
        }
        if (blocked.isEmpty() || versionOfFileId != null) {
            enqueuePicked(
                picked, folderId, folderLabel, versionOfFileId,
                albumId, albumLabel)
            return
        }
        val allowed = picked - blocked.toSet()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Los filtros bloquearían parte de la elección")
            .setMessage(
                blocked.joinToString("\n") { file ->
                    val decision = UploadFilterLogic.decide(
                        config, file.name, file.mime, null
                    )
                    "• ${file.name}: ${decision.reason}"
                } + "\n\nLa subida manual es una elección explícita: " +
                    "puedes subir igualmente como excepción sin cambiar " +
                    "los filtros."
            )
            .setPositiveButton("Subir igualmente") { _, _ ->
                enqueuePicked(
                    picked, folderId, folderLabel,
                    albumId = albumId, albumLabel = albumLabel)
            }
            .setNeutralButton(
                if (allowed.isEmpty()) "No subir nada"
                else "Solo los permitidos (${allowed.size})"
            ) { _, _ ->
                if (allowed.isNotEmpty()) {
                    enqueuePicked(
                        allowed, folderId, folderLabel,
                        albumId = albumId, albumLabel = albumLabel)
                } else {
                    clearPendingUpload()
                    toast("No se ha encolado ningún archivo.")
                }
            }
            .setNegativeButton("Cancelar") { _, _ ->
                clearPendingUpload()
            }
            .showTranslated()
        dialog.setOnCancelListener { clearPendingUpload() }
    }

    private fun enqueuePicked(
        picked: List<PickedFile>,
        folderId: String?,
        folderLabel: String,
        versionOfFileId: String? = null,
        albumId: String? = null,
        albumLabel: String? = null
    ) {
        val db = StateDb(this)
        var queued = 0
        var notPersistent = 0
        for (file in picked) {
            try {
                contentResolver.takePersistableUriPermission(
                    file.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                // Algunos proveedores no dan permiso persistente: se encola
                // igual, pero puede fallar si la app/proceso muere antes.
                notPersistent++
            }
            runCatching {
                db.enqueueManual(
                    uri = file.uri.toString(),
                    name = file.name,
                    mime = file.mime,
                    size = file.size,
                    folderId = folderId,
                    folderLabel = folderLabel,
                    takenAtSec = file.takenAtSec,
                    versionOfFileId = versionOfFileId,
                    albumId = albumId,
                    albumLabel = albumLabel
                )
            }.onSuccess { queued++ }
                .onFailure { CrashLog.record(this, "encolar manual", it) }
        }
        toast(
            buildString {
                append(
                    "$queued archivo(s) en cola → " +
                        AlbumUploadLogic.destinationLabel(
                            folderLabel, albumLabel) + ". ")
                append("Se subirán por Wi-Fi; el original no se borra.")
                if (notPersistent > 0) {
                    append(
                        " Ojo: $notPersistent sin permiso persistente; " +
                            "si la subida se interrumpe, vuelve a elegirlos."
                    )
                }
            }
        )
        SyncWorker.syncNow(this)
        showScreen(SCREEN_SYNC)
        refreshStatus()
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0) name = cursor.getString(nameCol)
                    if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                        size = cursor.getLong(sizeCol).takeIf { it >= 0 }
                    }
                }
            }
        }
        return (name?.takeIf { it.isNotBlank() } ?: "archivo") to size
    }

    /**
     * lastModified del documento SAF (columna DocumentsContract, ms)
     * como fecha de captura si el proveedor la expone y es fiable.
     * Consulta aparte y protegida: un proveedor sin la columna no debe
     * romper la elección del archivo.
     */
    private fun queryLastModifiedTakenAt(uri: Uri): Long? {
        var lastModifiedMs: Long? = null
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(
                    android.provider.DocumentsContract.Document
                        .COLUMN_LAST_MODIFIED
                ),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(
                        android.provider.DocumentsContract.Document
                            .COLUMN_LAST_MODIFIED
                    )
                    if (col >= 0 && !cursor.isNull(col)) {
                        lastModifiedMs = cursor.getLong(col)
                    }
                }
            }
        }
        return TakenAtLogic.fromSafLastModified(
            lastModifiedMs, System.currentTimeMillis() / 1000
        )
    }

    /**
     * Pasada completa manual de reconciliación taken_at: progreso,
     * cancelable, lotes de 200. No sube archivos ni toca los ajustes
     * de histórico/filtros.
     */
    private fun recoverOriginalDates() {
        if (reconcileBusy) {
            toast("Ya hay una recuperación de fechas en marcha.")
            return
        }
        if (syncBusy) {
            toast("Espera a que termine la sincronización en marcha.")
            return
        }
        if (freeSpaceSection?.busy == true) {
            toast("Espera a que termine la operación de liberar espacio.")
            return
        }
        if (!settings.hasNormalCredential()) {
            toast(
                "Primero empareja este teléfono con el servidor " +
                    "(Ajustes → Seguridad)."
            )
            return
        }
        if (!hasPhotoPermission()) {
            requestMediaPermission()
            toast(
                "Concede el permiso de fotos y vuelve a pulsar " +
                    "«Recuperar fechas originales»."
            )
            return
        }
        runReconcileTakenAt(TakenAtReconciler.Mode.FULL, automatic = false)
    }

    /**
     * Pasada ligera automática: una vez por versionCode tras actualizar,
     * al conectar, solo DONE con SHA guardado y sin bloquear la UI. Si
     * falla (sin Wi-Fi, servidor aún sin la ruta) no se marca hecha y
     * se reintenta en el próximo arranque.
     */
    private fun maybeAutoReconcileTakenAt() {
        if (reconcileBusy || syncBusy) return
        if (!settings.hasNormalCredential() || !hasPhotoPermission()) return
        val version = updateManager.currentVersionCode
        if (settings.takenAtReconcileDoneVersion.toLong() >= version) return
        runReconcileTakenAt(TakenAtReconciler.Mode.LIGHT, automatic = true)
    }

    private fun runReconcileTakenAt(
        mode: TakenAtReconciler.Mode,
        automatic: Boolean
    ) {
        if (reconcileBusy) return
        reconcileBusy = true
        reconcileCancel.set(false)
        reconcileButton?.isEnabled = false
        reconcileCancelButton?.visibility = View.VISIBLE
        reconcileProgressBar?.visibility = View.VISIBLE
        reconcileProgressBar?.isIndeterminate = true
        reconcileProgressDetail?.visibility = View.VISIBLE
        reconcileProgressDetail?.text = if (automatic) {
            "Recuperando fechas originales (automático, sin subir nada)…"
        } else {
            "Recuperando fechas originales (sin subir nada)…"
        }
        thread {
            val summary = try {
                TakenAtReconciler(this).run(
                    mode = mode,
                    sendBatch = { items -> repository.reconcileTakenAt(items) },
                    isCancelled = { reconcileCancel.get() },
                    onProgress = { progress ->
                        ui {
                            val bar = reconcileProgressBar
                            if (bar != null && progress.total > 0) {
                                bar.isIndeterminate = false
                                bar.max = progress.total
                                bar.progress = progress.done
                                    .coerceIn(0, progress.total)
                            }
                            reconcileProgressDetail?.text =
                                if (progress.total > 0) {
                                    "${progress.detail} " +
                                        "(${progress.done}/${progress.total})"
                                } else {
                                    progress.detail
                                }
                        }
                    }
                )
            } catch (t: Throwable) {
                CrashLog.record(this, "reconciliación taken_at", t)
                TakenAtReconcileSummary(
                    error = UiLogic.friendlyError(t.message)
                )
            }
            ui {
                reconcileBusy = false
                reconcileButton?.isEnabled = true
                reconcileCancelButton?.visibility = View.GONE
                reconcileProgressBar?.visibility = View.GONE
                reconcileProgressDetail?.visibility = View.GONE
                val text = TakenAtReconcileLogic.summaryText(summary)
                if (summary.error == null && !summary.cancelled) {
                    // Hecha: la ligera no se repite hasta la próxima
                    // actualización; el resumen queda visible.
                    settings.takenAtReconcileDoneVersion =
                        updateManager.currentVersionCode.toInt()
                    settings.takenAtReconcileSummary = text
                    reconcileStatusView?.text =
                        TakenAtReconcileLogic.displaySummary(text)
                    if (summary.counts.updated > 0) {
                        galleryScreen?.invalidateAndRefresh()
                    }
                    if (!automatic) toast(text)
                } else if (!automatic) {
                    reconcileStatusView?.text =
                        TakenAtReconcileLogic.displaySummary(text)
                    toast(TakenAtReconcileLogic.displaySummary(text))
                }
                // Automática fallida/cancelada: silencio y reintento en
                // el próximo arranque; no se marca como hecha.
            }
        }
    }

    private fun syncNow() {
        if (!saveConfig(showToast = false)) return
        val queuePending = runCatching { StateDb(this).manualPendingCount() }
            .getOrDefault(0)
        if (!hasPhotoPermission() && queuePending == 0) {
            requestMediaPermission()
            toast(
                "Concede el permiso de fotos (o encola un archivo con " +
                    "«Subir archivo…») y vuelve a pulsar «Sincronizar ahora»."
            )
            return
        }
        // Manual = ahora, en primer plano con progreso visible. Antes se
        // encolaba en WorkManager con restricciones (red no medida +
        // batería) y política KEEP: si el trabajo quedaba bloqueado o ya
        // existía uno atascado, pulsar no hacía nada visible y parecía
        // que «no se sincroniza». El periódico sigue con WorkManager.
        if (syncBusy) {
            toast("Ya hay una sincronización en marcha.")
            return
        }
        if (reconcileBusy) {
            toast(
                "Espera a que termine la recuperación de fechas " +
                    "(o cancélala) antes de sincronizar."
            )
            return
        }
        if (freeSpaceSection?.busy == true) {
            toast(
                "Espera a que termine la operación de liberar espacio " +
                    "antes de sincronizar."
            )
            return
        }
        syncBusy = true
        statusView.text = "Buscando el servidor y sincronizando…"
        thread {
            val summary = try {
                SyncEngine(this).syncNow { progress ->
                    ui { statusView.text = progress }
                }
            } catch (t: Throwable) {
                CrashLog.record(this, "sincronización manual", t)
                null
            }
            ui {
                syncBusy = false
                if (summary == null) {
                    settings.recordSyncDiagnostic(
                        SyncDiagnostic(
                            System.currentTimeMillis(), SyncTrigger.MANUAL,
                            "error", "La sincronización manual falló."
                        )
                    )
                    statusView.text =
                        "La sincronización falló. Revisa el último fallo " +
                            "en Ajustes → Diagnóstico y reinténtalo."
                } else {
                    val time = SimpleDateFormat(
                        "HH:mm", Locale("es", "ES")
                    ).format(Date())
                    val text = buildString {
                        append("Última sincronización $time: ")
                        append(
                            "${summary.uploaded} subidos, " +
                                "${summary.deduplicated} ya existían, " +
                                "${summary.skipped} sin cambios, " +
                                "${summary.failed} con error"
                        )
                        if (summary.remaining > 0) {
                            append(", quedan ${summary.remaining}")
                        }
                        if (summary.omittedByFilter > 0) {
                            append(
                                ", ${summary.omittedByFilter} omitidos " +
                                    "por filtros"
                            )
                        }
                        append(".")
                        summary.lastError?.let { append(" $it") }
                        if (summary.bottleneck.isNotBlank()) {
                            append(" ${summary.bottleneck}")
                        }
                    }
                    if (summary.continuationNeeded &&
                        summary.failed == 0
                    ) {
                        // Cola larga sin fallos: sigue en segundo
                        // plano sin espera ni backoff.
                        SyncWorker.enqueueContinuation(this)
                    }
                    settings.lastSyncSummary = text
                    settings.recordSyncDiagnostic(
                        SyncDiagnostic(
                            System.currentTimeMillis(), SyncTrigger.MANUAL,
                            when {
                                summary.failed > 0 -> "con errores"
                                summary.lastError != null &&
                                    summary.uploaded == 0 &&
                                    summary.deduplicated == 0 -> "sin conexión"
                                summary.remaining > 0 -> "parcial"
                                else -> "correcta"
                            },
                            "${summary.uploaded} subidos, " +
                                "${summary.deduplicated} ya existían, " +
                                "${summary.skipped} sin cambios, " +
                                "${summary.failed} con error" +
                                if (summary.remaining > 0) {
                                    ", quedan ${summary.remaining}"
                                } else {
                                    ""
                                } + (summary.lastError?.let { ". $it" } ?: ".")
                        )
                    )
                    statusView.text = text
                    if (summary.failed == 0 && summary.lastError == null) {
                        repository.invalidate()
                        galleryScreen?.invalidateAndRefresh()
                    }
                }
                refreshStatus(keepStatus = true)
            }
        }
    }


    /** Diagnóstico de fiabilidad: descubrimiento, triggers y WorkManager. */
    private fun refreshReliability() {
        val view = reliabilityView ?: return
        val snapshot = constraintSnapshot()
        val blockers = ReliabilityLogic.blockers(snapshot)
        val diagnostics = settings.syncDiagnostics()
        val lastAuto = diagnostics.firstOrNull { it.trigger.automatic }
        val lastManual = diagnostics.firstOrNull { !it.trigger.automatic }
        val lastTrigger = settings.lastContentTriggerAtMs
        view.text = buildString {
            append(
                settings.discoveryDiagnostic?.summary()
                    ?: "Todavía no hay diagnóstico de descubrimiento."
            )
            append("\n\nÚltima automática: ")
            append(lastAuto?.line() ?: "sin registro en esta versión.")
            append("\nÚltima manual: ")
            append(lastManual?.line() ?: "sin registro en esta versión.")
            append("\nÚltimo cambio MediaStore detectado: ")
            append(
                if (lastTrigger > 0) formatReliabilityTime(lastTrigger)
                else "todavía ninguno."
            )
            append("\nRestricciones ahora: ")
            append(
                if (blockers.isEmpty()) {
                    "ninguna; puede sincronizar por Wi-Fi."
                } else {
                    blockers.joinToString("; ") + "."
                }
            )
            append("\nWorkManager: consultando…")
        }
        if (reliabilityBusy) return
        reliabilityBusy = true
        thread {
            val lines = try {
                val manager = WorkManager.getInstance(this)
                listOf(
                    "periódica 6 h" to SyncWorker.PERIODIC_WORK,
                    "foto nueva" to SyncWorker.CONTENT_SYNC_WORK,
                    "watcher MediaStore" to SyncWorker.CONTENT_WATCHER_WORK,
                    "cola manual" to SyncWorker.MANUAL_WORK
                ).map { (label, name) ->
                    val infos = manager.getWorkInfosForUniqueWork(name).get()
                    val active = infos.firstOrNull { !it.state.isFinished }
                        ?: infos.firstOrNull()
                    if (active == null) {
                        "• $label: sin trabajo registrado"
                    } else {
                        val next = ReliabilityLogic.nextAttemptText(
                            active.nextScheduleTimeMillis,
                            System.currentTimeMillis()
                        )
                        "• $label: ${ReliabilityLogic.workStateLabel(active.state.name)}" +
                            (if (active.runAttemptCount > 0) {
                                " (intentos: ${active.runAttemptCount})"
                            } else {
                                ""
                            }) +
                            (next?.let { "; $it" } ?: "")
                    }
                }
            } catch (t: Throwable) {
                CrashLog.record(this, "diagnóstico WorkManager", t)
                listOf("• WorkManager: no se pudo consultar (${t.javaClass.simpleName})")
            }
            ui {
                reliabilityBusy = false
                val current = reliabilityView?.text?.toString().orEmpty()
                reliabilityView?.text = current.replace(
                    "WorkManager: consultando…",
                    "WorkManager:\n" + lines.joinToString("\n")
                )
            }
        }
    }

    private fun constraintSnapshot(): ReliabilityLogic.ConstraintSnapshot {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity?.activeNetwork?.let {
            connectivity.getNetworkCapabilities(it)
        }
        val unmetered = capabilities?.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        ) == true && capabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        )
        val battery = getSystemService(BatteryManager::class.java)
        val level = battery?.getIntProperty(
            BatteryManager.BATTERY_PROPERTY_CAPACITY
        ) ?: -1
        val charging = battery?.isCharging == true
        val power = getSystemService(PowerManager::class.java)
        return ReliabilityLogic.ConstraintSnapshot(
            autoSync = settings.autoSync,
            hasCredential = settings.hasNormalCredential(),
            hasPhotoPermission = hasPhotoPermission(),
            unmeteredNetwork = unmetered,
            batteryLow = level in 0..15 && !charging,
            ignoringBatteryOptimization =
                power?.isIgnoringBatteryOptimizations(packageName) == true
        )
    }

    private fun refreshStatus(keepStatus: Boolean = false) {
        if (!keepStatus) {
            statusView.text = buildString {
                append(
                    if (hasPhotoPermission()) {
                        "Permiso de fotos: concedido."
                    } else {
                        "Permiso de fotos: pendiente."
                    }
                )
                if (settings.includeVideos) {
                    append("\n")
                    append(
                        if (hasVideoPermission()) {
                            "Vídeos nuevos: activados, permiso concedido."
                        } else {
                            "Vídeos nuevos: activados, permiso pendiente."
                        }
                    )
                }
                append("\n")
                append(
                    if (settings.autoSync) {
                        "Subida automática: activada."
                    } else {
                        "Subida automática: pausada."
                    }
                )
                append("\nFiltros: ").append(settings.uploadFilters.summary())
                if (settings.filterDiagnostic.isNotEmpty()) {
                    append("\n").append(settings.filterDiagnostic)
                }
                if (settings.discoverySummary.isNotEmpty()) {
                    append("\n").append(settings.discoverySummary)
                }
                if (settings.lastSyncSummary.isNotEmpty()) {
                    append("\n").append(settings.lastSyncSummary)
                }
            }
        }
        statsView.text = settings.lastStatsSummary.ifEmpty {
            "Pulsa «Probar conexión» para leer /api/stats."
        }
        if (::queueView.isInitialized) {
            val queue = runCatching { StateDb(this).manualRecent(10) }
                .onFailure { CrashLog.record(this, "StateDb.manualRecent", it) }
                .getOrDefault(emptyList())
            queueView.text = if (queue.isEmpty()) {
                "Sin archivos manuales. Pulsa «Subir archivo…» para encolar " +
                    "un PDF, ZIP, vídeo o cualquier otro archivo."
            } else {
                queue.joinToString("\n") { item ->
                    val state = when (item.status) {
                        StateDb.Status.DONE -> "subido"
                        StateDb.Status.UPLOADING -> {
                            val total = item.size ?: 0L
                            if (total > 0) {
                                "subiendo ${(item.progressBytes * 100 / total)} %"
                            } else "subiendo"
                        }
                        StateDb.Status.PENDING -> "en cola"
                        StateDb.Status.ERROR ->
                            "error: ${item.error ?: "desconocido"}"
                    }
                    "• ${item.name} → ${item.folderLabel} — $state"
                }
            }
        }
        val recent = runCatching { StateDb(this).recent(10) }
            .onFailure { CrashLog.record(this, "StateDb.recent", it) }
            .getOrDefault(emptyList())
        recentView.text = if (recent.isEmpty()) {
            "Todavía no se ha procesado ninguna foto ni vídeo."
        } else {
            val format = SimpleDateFormat("dd/MM HH:mm", Locale("es", "ES"))
            recent.joinToString("\n") { record ->
                val state = when (record.status) {
                    StateDb.Status.DONE -> "subida"
                    StateDb.Status.UPLOADING -> "subiendo"
                    StateDb.Status.PENDING -> "pendiente"
                    StateDb.Status.ERROR -> "error: ${record.error ?: "desconocido"}"
                }
                val kind = MediaCatalog.kindLabel(record.kind)
                    .removeSuffix("s")
                "• [$kind] ${record.name} — $state " +
                    "(${format.format(Date(record.updatedAtMs))})"
            }
        }
        refreshReliability()
        // Cola manual pendiente sin proceso vivo (p. ej. tras reabrir):
        // mostrar espera real en vez de «sin subida».
        val snapshot = UploadProgressStore.snapshot
        if (snapshot.phase == UploadProgressPhase.IDLE) {
            val pending = runCatching {
                StateDb(this).manualPendingCount()
            }.getOrDefault(0)
            when {
                pending > 0 -> renderUploadProgress(
                    UploadProgressSnapshot(
                        phase = UploadProgressPhase.WAITING,
                        message = "En cola: se subirá con Wi-Fi y " +
                            "batería no baja.",
                        filesTotal = pending,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                settings.includeExisting || settings.includeExistingVideos ||
                    settings.includeExistingAudio ||
                    settings.includeExistingFiles -> renderUploadProgress(
                    UploadProgressSnapshot(
                        phase = UploadProgressPhase.WAITING,
                        message = "Histórico activado: la próxima tanda " +
                            "subirá por Wi-Fi; pulsa «Sincronizar ahora» " +
                            "para adelantarla.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                else -> renderUploadProgress(snapshot)
            }
        }
    }

    private fun formatStats(stats: DriveClient.Stats): String {
        // Avisos inteligentes C2: umbrales + anti-spam, sin nube.
        runCatching {
            SmartNotifications.evaluateAndNotify(
                this, pendingUploads = 0, lastSyncMs = 0,
                serverFreeBytes = stats.diskFreeBytes
                    .takeIf { it > 0 },
                backupReady = stats.backupRecommended,
                shareExpiringSoon = false)
        }
        val percent = (stats.quotaUsedRatio * 100).toInt()
        return buildString {
            append("${stats.files} archivos · ${formatBytes(stats.physicalBytes)} físicos")
            append(" de ${formatBytes(stats.quotaBytes)} de cuota ($percent %)")
            append("\nLibre en disco: ${formatBytes(stats.diskFreeBytes)}")
            append("\nSin backup externo: ${formatBytes(stats.unbackedBytes)}")
            append(" (aviso a partir de ${formatBytes(stats.backupThresholdBytes)})")
            if (stats.trashedFiles != null) {
                append(
                    "\nEn la papelera: ${stats.trashedFiles} archivos" +
                        (stats.trashedBytes?.let {
                            " (${formatBytes(it)})"
                        }.orEmpty())
                )
            }
            append(
                "\nÚltima copia externa confirmada: " +
                    (stats.lastConfirmedBackupAtSec?.let {
                        UiKit.formatDate(it)
                    } ?: "nunca")
            )
            if (stats.backupRecommended) {
                append("\n⚠ Backup recomendado: créalo en la pestaña «Copias»,")
                append(" descárgalo, cópialo fuera de NestStore y confirma.")
            }
        }
    }

    private fun hasPhotoPermission(): Boolean {
        val granted = { permission: String ->
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        return when {
            Build.VERSION.SDK_INT >= 34 ->
                granted(Manifest.permission.READ_MEDIA_IMAGES) ||
                    granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> granted(Manifest.permission.READ_MEDIA_IMAGES)
            else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasVideoPermission(): Boolean {
        val granted = { permission: String ->
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        return when {
            Build.VERSION.SDK_INT >= 34 ->
                granted(Manifest.permission.READ_MEDIA_VIDEO) ||
                    granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> granted(Manifest.permission.READ_MEDIA_VIDEO)
            else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasAudioPermission(): Boolean {
        val granted = { permission: String ->
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        return if (Build.VERSION.SDK_INT >= 33) {
            granted(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun requestAudioPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(
                arrayOf(Manifest.permission.READ_MEDIA_AUDIO), REQ_AUDIO
            )
        } else {
            requestMediaPermission()
        }
    }

    private fun requestMediaPermission() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestPermissions(permissions, REQ_PHOTOS)
    }

    override fun onDestroy() {
        UploadProgressStore.removeListener(uploadProgressListener)
        runCatching { galleryScreen?.release() }
        runCatching { imageLoader?.shutdown() }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentScreen == SCREEN_SYNC ||
            currentScreen == SCREEN_BACKUPS) {
            showScreen(SCREEN_GALLERY)
            return
        }
        if (currentScreen == SCREEN_SENSORS) {
            showScreen(sensorsReturnScreen)
            return
        }
        if (currentScreen == SCREEN_NOTES) {
            showScreen(notesReturnScreen)
            return
        }
        if (currentScreen == SCREEN_VOICE) {
            showScreen(voiceReturnScreen)
            return
        }
        if (currentScreen == SCREEN_ASSISTANT) {
            showScreen(assistantReturnScreen)
            return
        }
        if (screens[SCREEN_GALLERY]?.visibility == View.VISIBLE &&
            galleryScreen?.handleBack() == true
        ) return
        super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // Destino SAF de un paquete de backup: la pantalla puede no existir
        // aún si el proceso murió con el selector abierto; se construye y
        // recupera el paquete pendiente desde Settings.
        if (requestCode == REQ_THEME_CSV &&
            resultCode == Activity.RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                thread {
                    val csv = runCatching {
                        contentResolver.openInputStream(uri)?.use {
                            it.readBytes().toString(Charsets.UTF_8)
                        } ?: ""
                    }.getOrDefault("")
                    ui {
                        C2Ui.previewTheme(
                            this@MainActivity, settings, csv) {
                            recreate()
                        }
                    }
                }
            }
        }
        if (requestCode == REQ_OPEN_DOCUMENT) {
            if (resultCode == Activity.RESULT_OK) {
                runCatching { enqueuePickedFiles(data) }
                    .onFailure { CrashLog.record(this, "encolar archivos", it) }
            } else {
                // Cancelación SAF: ningún pendiente sobrevive.
                clearPendingUpload()
            }
        }
        if (requestCode == GalleryScreen.REQ_CREATE_FILE) {
            ensureGallery()
            runCatching { galleryScreen?.handleActivityResult(requestCode, resultCode, data) }
                .onFailure { CrashLog.record(this, "guardar copia onActivityResult", it) }
        }
        if (requestCode == FreeSpaceSection.REQ_FREE_SPACE) {
            // Diálogo del sistema de papelera/borrado: la sección
            // verifica existencia archivo a archivo. Si el proceso
            // murió con el diálogo abierto, la sección recién construida
            // recupera la petición persistida en Settings.
            runCatching {
                freeSpaceSection?.handleActivityResult(requestCode, resultCode)
            }.onFailure {
                CrashLog.record(this, "liberar espacio onActivityResult", it)
            }
        }
        if (requestCode == C3Ui.REQ_ENCRYPTED_BACKUP) {
            runCatching {
                C3Ui.handleActivityResult(
                    this, requestCode, resultCode, data)
            }.onFailure {
                CrashLog.record(this, "backup cifrado onActivityResult", it)
            }
        }
        if (requestCode == REQ_CLUSTER_QR &&
            resultCode == Activity.RESULT_OK) {
            val qrText = data?.getStringExtra(
                QrScannerActivity.EXTRA_QR_TEXT)
            if (!qrText.isNullOrEmpty()) {
                clusterUi?.handleQrText(qrText)
            }
        }
        if (requestCode == BackupScreen.REQ_CREATE_BACKUP) {
            ensureBackups()
            runCatching { backupScreen?.handleActivityResult(requestCode, resultCode, data) }
                .onFailure { CrashLog.record(this, "backups onActivityResult", it) }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Un permiso recién concedido puede revelar carpetas nuevas;
        // reescanear conserva la selección guardada.
        filtersSection?.reloadCatalog()
        refreshStatus()
    }


    /** Comprueba en el servidor si hay una APK más nueva publicada. */
    private fun checkForUpdate(manual: Boolean) {
        if (updateBusy) return
        if (manual && !saveConfig(showToast = false)) return
        if (!settings.hasNormalCredential()) {
            if (manual) toast("Empareja primero este dispositivo en Ajustes → Seguridad.")
            return
        }
        updateBusy = true
        if (manual) updateStatusView.text = "Buscando actualización en el servidor…"
        thread {
            try {
                val update = updateManager.checkForUpdate()
                ui {
                    updateBusy = false
                    if (update == null) {
                        updateStatusView.text =
                            "Ya tienes la última versión publicada " +
                                "(${updateManager.currentVersionName})."
                        if (manual) toast("Ya tienes la última versión.")
                    } else {
                        updateStatusView.text =
                            "Actualización disponible: v${update.versionName} " +
                                "(${formatBytes(update.size)})."
                        if (manual || !updateDialogShown) {
                            updateDialogShown = true
                            showUpdateDialog(update)
                        }
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(this, "checkForUpdate", e)
                ui {
                    updateBusy = false
                    val message = e.message ?: "No se pudo comprobar la actualización."
                    updateStatusView.text = "Actualización: $message"
                    if (manual) toast(message)
                }
            }
        }
    }

    private fun showUpdateDialog(update: AppUpdate) {
        if (isFinishing || isDestroyed) return
        val notes = update.notes.ifBlank { "Sin notas de la versión." }
        AlertDialog.Builder(this)
            .setTitle("Actualización disponible: v${update.versionName}")
            .setMessage(
                "Tienes la v${updateManager.currentVersionName}.\n" +
                    "Tamaño: ${formatBytes(update.size)}\n\n$notes\n\n" +
                    "Se descargará desde el servidor y se verificará su SHA-256 " +
                    "y firma antes de abrir el instalador."
            )
            .setPositiveButton("Descargar e instalar") { _, _ -> downloadUpdate(update) }
            .setNegativeButton("Ahora no", null)
            .showTranslated()
    }

    private fun downloadUpdate(update: AppUpdate) {
        if (updateBusy) return
        updateBusy = true
        updateStatusView.text = "Descargando actualización v${update.versionName}…"
        thread {
            try {
                var lastPercent = -1
                val apk = updateManager.downloadAndVerify(update) { downloaded, total ->
                    val percent = if (total > 0) (downloaded * 100 / total).toInt() else -1
                    if (percent != lastPercent) {
                        lastPercent = percent
                        ui {
                            updateStatusView.text =
                                "Descargando actualización… " +
                                    if (percent >= 0) "$percent %" else formatBytes(downloaded)
                        }
                    }
                }
                ui {
                    updateBusy = false
                    updateStatusView.text =
                        "Actualización v${update.versionName} descargada y verificada."
                    offerInstall(apk)
                }
            } catch (e: Throwable) {
                CrashLog.record(this, "downloadUpdate", e)
                ui {
                    updateBusy = false
                    val message = e.message ?: "No se pudo descargar la actualización."
                    updateStatusView.text = "Actualización: $message"
                    toast(message)
                }
            }
        }
    }

    private fun offerInstall(apk: java.io.File) {
        if (isFinishing || isDestroyed) return
        if (!updateManager.canInstallPackages()) {
            AlertDialog.Builder(this)
                .setTitle("Permiso de instalación")
                .setMessage(
                    "Android necesita que permitas a PocketServer instalar " +
                        "actualizaciones. Activa «Permitir desde esta fuente» " +
                        "y vuelve a pulsar «Buscar actualización»."
                )
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    startActivity(updateManager.unknownSourcesSettingsIntent())
                }
                .setNegativeButton("Ahora no", null)
                .showTranslated()
            return
        }
        startActivity(updateManager.installIntent(apk))
    }


    // ---- Seguridad / Dispositivos ----

    /** Estado de emparejamiento y botones según el estado guardado. */
    private fun refreshSecurityUi(forceName: Boolean = false) {
        if (!::securityStatusView.isInitialized) return
        val stored = settings.deviceCredential()
        val state = settings.pairingState()
        val displayName = stored?.name?.ifBlank { null }
            ?: settings.preferredDeviceName.ifBlank {
                PairingLogic.defaultDeviceName(Build.MANUFACTURER, Build.MODEL)
            }
        securityStatusView.text = buildString {
            append(PairingLogic.statusText(state, displayName))
            if (settings.pairingSummary.isNotEmpty() &&
                !state.hasVerifiedToken
            ) {
                append("\n").append(settings.pairingSummary)
            }
        }
        if (forceName || !deviceNameField.hasFocus()) {
            deviceNameField.setText(displayName)
        }
        passphraseField.hint = when {
            state.hasVerifiedToken -> "No necesaria: dispositivo emparejado"
            state.hasMaster -> "Frase maestra guardada hasta emparejar (vacío = no cambiar)"
            else -> "La misma frase que usas en la web de PocketServer"
        }
        pairButton.visibility =
            if (state.hasVerifiedToken) View.GONE else View.VISIBLE
        pairButton.text = if (state.hasMaster) {
            "Emparejar este dispositivo"
        } else {
            "Emparejar con la frase maestra…"
        }
        pairButton.isEnabled = !securityBusy
        revokeThisButton.visibility =
            if (stored != null) View.VISIBLE else View.GONE
        revokeThisButton.isEnabled = !securityBusy
    }

    /**
     * Emparejar: con maestra guardada basta descubrir (el emparejamiento
     * es automático); sin ella se pide en diálogo y se guarda cifrada
     * solo hasta verificar el token.
     */
    private fun startPairing() {
        if (securityBusy) return
        if (settings.hasMasterPassphrase()) {
            discoverServer()
            return
        }
        askMaster(
            title = "Emparejar este dispositivo",
            message = "Escribe la frase maestra una sola vez. Al conectar " +
                "con el servidor se creará un token propio para este teléfono " +
                "y la frase dejará de guardarse.",
            positive = "Emparejar"
        ) { master ->
            settings.saveMasterPassphrase(master)
            repository.invalidate()
            refreshSecurityUi()
            discoverServer(auto = true)
        }
    }

    private fun renameThisDevice() {
        if (securityBusy) return
        val name = deviceNameField.text.toString()
        if (PairingLogic.sanitizeDeviceName(name, "").isEmpty()) {
            toast("El nombre del dispositivo no puede estar vacío.")
            return
        }
        securityBusy = true
        refreshSecurityUi()
        thread {
            var error: Throwable? = null
            var finalName: String? = null
            try {
                finalName = repository.renameMyDevice(name)
            } catch (t: Throwable) {
                error = t
                CrashLog.record(this, "renombrar dispositivo", t)
            }
            ui {
                securityBusy = false
                if (error == null) {
                    toast("Nombre guardado: $finalName")
                } else {
                    toast(deviceErrorText(error, masterOperation = false))
                }
                refreshSecurityUi(forceName = error == null)
            }
        }
    }

    private fun confirmRevokeThisDevice() {
        if (securityBusy) return
        AlertDialog.Builder(this)
            .setTitle("Revocar este dispositivo")
            .setMessage(
                "El servidor dejará de aceptar el token de este teléfono: " +
                    "galería, sincronización, copias y actualizaciones " +
                    "quedarán bloqueadas hasta volver a emparejarlo con la " +
                    "frase maestra. Los archivos del Drive no se borran."
            )
            .setPositiveButton("Revocar") { _, _ -> revokeThisDevice() }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun revokeThisDevice() {
        securityBusy = true
        refreshSecurityUi()
        thread {
            var error: Throwable? = null
            try {
                repository.revokeMyDevice()
            } catch (t: Throwable) {
                error = t
                CrashLog.record(this, "revocar este dispositivo", t)
            }
            ui {
                securityBusy = false
                refreshSecurityUi(forceName = true)
                if (error != null) {
                    toast(deviceErrorText(error, masterOperation = false))
                } else {
                    toast("Este dispositivo ha sido revocado.")
                    galleryScreen?.invalidateAndRefresh()
                    // Ofrecer re-emparejar al momento con la frase maestra.
                    askMaster(
                        title = "Volver a emparejar",
                        message = "Introduce la frase maestra para emparejar " +
                            "de nuevo este teléfono, o cancela y hazlo " +
                            "cuando quieras desde Seguridad.",
                        positive = "Re-emparejar"
                    ) { master ->
                        settings.saveMasterPassphrase(master)
                        repository.invalidate()
                        refreshSecurityUi()
                        discoverServer(auto = true)
                    }
                }
            }
        }
    }

    /** Listar dispositivos: maestra en diálogo, nunca guardada. */
    private fun askMasterForDeviceList() {
        if (securityBusy) return
        askMaster(
            title = "Dispositivos emparejados",
            message = "Gestionar dispositivos necesita la frase maestra. " +
                "Se usa solo para esta consulta y no se guarda en el teléfono.",
            positive = "Ver dispositivos"
        ) { master -> loadDeviceList(master) }
    }

    private fun loadDeviceList(master: String) {
        securityBusy = true
        refreshSecurityUi()
        thread {
            var error: Throwable? = null
            var devices: List<DriveDevice> = emptyList()
            try {
                devices = repository.listDevices(master)
            } catch (t: Throwable) {
                error = t
                CrashLog.record(this, "listar dispositivos", t)
            }
            ui {
                securityBusy = false
                refreshSecurityUi()
                if (error != null) {
                    toast(deviceErrorText(error, masterOperation = true))
                } else {
                    showDevicesDialog(master, devices)
                }
            }
        }
    }

    private fun showDevicesDialog(master: String, devices: List<DriveDevice>) {
        if (isFinishing || isDestroyed) return
        devicesDialog?.dismiss()
        val thisId = settings.deviceCredential()?.deviceId
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        if (devices.isEmpty()) {
            content.addView(label(
                "No hay dispositivos emparejados en el servidor.", 14f, topMarginDp = 0
            ))
        }
        for (device in devices) {
            val isThis = device.id == thisId
            content.addView(label(
                buildString {
                    append(device.name)
                    if (isThis) append(" (este dispositivo)")
                    if (device.isRevoked) append(" — revocado")
                },
                15f, bold = true, topMarginDp = 14
            ))
            content.addView(caption(buildString {
                append("Creado: ").append(formatDate(device.createdAtSec))
                append("\nÚltimo uso: ")
                append(device.lastUsedAtSec?.let { formatDate(it) } ?: "nunca")
                device.revokedAtSec?.let {
                    append("\nRevocado: ").append(formatDate(it))
                }
                if (device.scopes.isNotEmpty()) {
                    append("\nPermisos: ").append(device.scopes.joinToString(", "))
                }
            }))
            if (!isThis && !device.isRevoked) {
                content.addView(dangerButton("Revocar «${device.name}»") {
                    confirmRevokeOtherDevice(master, device)
                })
            }
        }
        devicesDialog = AlertDialog.Builder(this)
            .setTitle("Dispositivos emparejados")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Cerrar", null)
            .showTranslated()
    }

    private fun confirmRevokeOtherDevice(master: String, device: DriveDevice) {
        AlertDialog.Builder(this)
            .setTitle("Revocar «${device.name}»")
            .setMessage(
                "Ese dispositivo dejará de poder acceder al Drive de " +
                    "inmediato. Podrá volver a emparejarse con la frase maestra."
            )
            .setPositiveButton("Revocar") { _, _ ->
                securityBusy = true
                thread {
                    var error: Throwable? = null
                    try {
                        repository.revokeDevice(device.id, master)
                    } catch (t: Throwable) {
                        error = t
                        CrashLog.record(this, "revocar otro dispositivo", t)
                    }
                    ui {
                        securityBusy = false
                        if (error != null) {
                            toast(deviceErrorText(error, masterOperation = true))
                        } else {
                            toast("«${device.name}» revocado.")
                            // Refrescar con la misma maestra en memoria.
                            loadDeviceList(master)
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    /**
     * Diálogo de frase maestra. No la guarda: quien llama decide si es
     * gestión (no guardar) o re-emparejamiento (guardar hasta verificar).
     */
    private fun askMaster(
        title: String,
        message: String,
        positive: String,
        onMaster: (String) -> Unit
    ) {
        val field = input("Frase maestra del Drive").apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(dialogField(field))
            .setPositiveButton(positive) { _, _ ->
                val master = field.text.toString()
                field.setText("")
                if (master.isEmpty()) {
                    toast("Escribe la frase maestra.")
                } else {
                    onMaster(master)
                }
            }
            .setNegativeButton("Cancelar") { _, _ -> field.setText("") }
            .showTranslated()
    }

    /** Error de dispositivos accionable, distinguiendo maestra y token. */
    private fun deviceErrorText(error: Throwable, masterOperation: Boolean): String =
        if (error is DriveException) {
            val raw = error.message.orEmpty()
            if (error.httpCode == 401 && "revocado" in raw) raw
            else PairingLogic.actionableError(error.httpCode, raw, masterOperation)
        } else {
            error.message ?: "Algo salió mal. Inténtalo de nuevo."
        }

    private fun toast(message: String) {
        Toast.makeText(this, UiKit.tr(message), Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQ_PHOTOS = 2001
        private const val REQ_NOTIFICATIONS = 2002
        private const val REQ_OPEN_DOCUMENT = 2003
        private const val REQ_THEME_CSV = 2004
        private const val REQ_AUDIO = 2004
        private const val REQ_CLUSTER_QR = 2005
        private const val SCREEN_HOME = "inicio"
        private const val SCREEN_GALLERY = "galeria"
        private const val SCREEN_SYNC = "sincronizacion"
        private const val SCREEN_BACKUPS = "copias"
        private const val SCREEN_SETTINGS = "ajustes"
        private const val SCREEN_SENSORS = "sensores"
        private const val SCREEN_NOTES = "notas"
        private const val SCREEN_VOICE = "voz"
        private const val SCREEN_ASSISTANT = "asistente"
        private const val UPDATE_CHECK_DELAY_MS = 4_000L
        private const val STATE_SCREEN = "state_screen"
        private const val STATE_SYNC_SCROLL = "state_sync_scroll"
        private const val STATE_SETTINGS_SCROLL = "state_settings_scroll"
        private const val STATE_GALLERY_VIEW = "state_gallery_view"
        private const val STATE_GALLERY_QUERY = "state_gallery_query"
        private const val STATE_GALLERY_FOLDER_KIND = "state_gallery_folder_kind"
        private const val STATE_GALLERY_FOLDER_ID = "state_gallery_folder_id"
        private const val STATE_GALLERY_FOLDER_PATH = "state_gallery_folder_path"
        private const val STATE_GALLERY_ALBUM_ID = "state_gallery_album_id"
        private const val STATE_GALLERY_ALBUM_NAME = "state_gallery_album_name"
        private const val STATE_GALLERY_ALBUM_COUNT = "state_gallery_album_count"
        private const val STATE_GALLERY_ALBUM_SIZE = "state_gallery_album_size"
        private const val STATE_GALLERY_ALBUM_TEMPLATE =
            "state_gallery_album_template"
        private const val STATE_GALLERY_ALBUM_DESCRIPTION =
            "state_gallery_album_description"
        private const val STATE_GALLERY_ALBUM_ACCENT =
            "state_gallery_album_accent"
        private const val STATE_GALLERY_ALBUM_COVER_MODE =
            "state_gallery_album_cover_mode"
        private const val STATE_GALLERY_ALBUM_CHOSEN_COVER =
            "state_gallery_album_chosen_cover"
        private const val STATE_GALLERY_ALBUM_COVER =
            "state_gallery_album_cover"
        private const val STATE_GALLERY_ALBUM_SORT =
            "state_gallery_album_sort"
        private const val STATE_GALLERY_ALBUM_LATEST =
            "state_gallery_album_latest"
        private const val STATE_GALLERY_SELECTION = "state_gallery_selection"
        private const val STATE_GALLERY_SHOW_EMPTY = "state_gallery_show_empty"
        private const val STATE_GALLERY_ROW = "state_gallery_row"
        private const val STATE_GALLERY_OFFSET = "state_gallery_offset"
        private const val STATE_AUTO_SWITCH = "state_auto_switch"
        private const val STATE_EXISTING_SWITCH = "state_existing_switch"
        private const val STATE_VIDEOS_SWITCH = "state_videos_switch"
        private const val STATE_URL_FIELD = "state_url_field"
        private const val STATE_DEVICE_NAME_FIELD = "state_device_name_field"
        private const val RECONCILE_AUTO_DELAY_MS = 12_000L
    }
}

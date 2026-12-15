package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.VideoView
import es.redmidrive.app.i18n.I18n
import android.widget.AbsListView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import es.redmidrive.app.UiKit.button
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.chip
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.styleChip
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.UiKit.themeFor
import es.redmidrive.app.UiKit.isDarkMode
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.actionRow
import es.redmidrive.app.UiKit.dialogField
import es.redmidrive.app.UiKit.translatedCaption
import es.redmidrive.app.UiKit.translatedLabel
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import es.redmidrive.app.albums.AlbumEditorUi
import es.redmidrive.app.cleanup.CleanupData
import es.redmidrive.app.cleanup.DuplicateCompareScreen
import es.redmidrive.app.cleanup.DuplicateGroup
import es.redmidrive.app.cleanup.FileVersion
import es.redmidrive.app.cleanup.MoreDriveBUi
import es.redmidrive.app.cleanup.OfflineEntry
import es.redmidrive.app.cleanup.OfflineKind
import es.redmidrive.app.cleanup.OfflineLogic
import es.redmidrive.app.analysis.SimilarGroup
import es.redmidrive.app.gallery.GalleryAdapter
import es.redmidrive.app.gallery.GalleryChromeLogic
import es.redmidrive.app.gallery.GalleryFabLogic
import es.redmidrive.app.gallery.GalleryDensity
import es.redmidrive.app.gallery.GalleryGestureGuard
import es.redmidrive.app.gallery.GalleryGestureTrace
import es.redmidrive.app.gallery.GalleryListView
import es.redmidrive.app.gallery.galleryColumns
import es.redmidrive.app.gallery.GalleryChips
import es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.GalleryStateSnapshot
import es.redmidrive.app.gallery.GalleryView
import es.redmidrive.app.gallery.ImageLoader
import es.redmidrive.app.gallery.SelectionAction
import es.redmidrive.app.gallery.SelectionLogic
import es.redmidrive.app.gallery.SelectionState
import es.redmidrive.app.gallery.SelectionDownloadLogic
import es.redmidrive.app.gallery.DragSelectionLogic
import es.redmidrive.app.gallery.TimelineLogic
import es.redmidrive.app.gallery.GalleryBackNavigation
import es.redmidrive.app.gallery.TimelineScrubberLogic
import es.redmidrive.app.gallery.TimelineScrubberView
import es.redmidrive.app.gallery.PhotoViewerLogic
import es.redmidrive.app.gallery.ZoomableImageView
import es.redmidrive.app.offline.OfflineCache
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sharing.ShareLogic
import es.redmidrive.app.sharing.ShareTargetType
import es.redmidrive.app.sharing.SharingUi
import es.redmidrive.app.sharing.TemporaryShare
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.AlbumThemeLogic
import es.redmidrive.app.theme.ThemePalette

/**
 * Pantalla de galería remota sobre el CRUD 1.2.0: grid paginado por cursor,
 * búsqueda, favoritos, carpetas, papelera y detalle con acciones.
 * Toda la red va por GalleryRepository (descubrimiento + identidad fijada).
 */
class GalleryScreen(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val imageLoader: ImageLoader,
    private val settings: Settings,
    /** Subir archivo; con álbum abierto, subir A ese álbum. */
    private val onUploadClick: (Album?) -> Unit = {},
    private val onNewVersionClick: (DriveFile) -> Unit = {},
    /**
     * Chrome inmersivo: fracción oculta 0..1. MainActivity mueve la
     * franja de subida con la misma fracción, sin cambiar alturas.
     */
    private val onChromeHiddenFractionChanged: (Float) -> Unit = {},
    /** Sincronización vive dentro del tab NestStore (v1.55.0). */
    private val onSyncClick: () -> Unit = {},
    /** Copias también vive dentro de NestStore, sin tab propio. */
    private val onBackupsClick: () -> Unit = {}
) {
    // Raíz que observa (sin consumir) DOWN/UP de todo gesto: la
    // celda hija consume el toque y el listener de la lista puede
    // no ver el UP tras una pulsación larga; sin esto la guarda de
    // gesto quedaría bloqueada y el siguiente scroll no respondería.
    val root: FrameLayout = object : FrameLayout(activity) {
        override fun dispatchTouchEvent(
            event: android.view.MotionEvent
        ): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    gestureGuard = GalleryGestureGuard.onDown(gestureGuard)
                    if (dragSelection == null &&
                        ::galleryList.isInitialized) {
                        galleryList.longPressActive = false
                        galleryList.parent
                            ?.requestDisallowInterceptTouchEvent(false)
                    }
                    dragPointerId = event.getPointerId(0)
                    dragLastRootX = event.x
                    dragLastRootY = event.y
                    traceGesture("down")
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    // Drag-select: la raíz observa sin consumir; la
                    // celda conserva el toque y la lista no intercepta.
                    val pointerIndex =
                        event.findPointerIndex(dragPointerId)
                    if (dragSelection != null && pointerIndex >= 0) {
                        dragLastRootX = event.getX(pointerIndex)
                        dragLastRootY = event.getY(pointerIndex)
                        updateDragSelectionAt(
                            dragLastRootX, dragLastRootY)
                                }
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    // Segundo dedo: termina el arrastre conservando
                    // lo seleccionado; manda la pinza de densidad.
                    endDragSelection()
                    gestureGuard =
                        GalleryGestureGuard.onPointerDown(gestureGuard)
                    traceGesture("pointer-down")
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    traceGesture(
                        if (event.actionMasked ==
                            android.view.MotionEvent.ACTION_UP
                        ) "up" else "cancel"
                    )
                    endDragSelection()
                    gestureGuard =
                        GalleryGestureGuard.onUpOrCancel(gestureGuard)
                    if (::galleryList.isInitialized) {
                        galleryList.longPressActive = false
                    }
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }

    private val adapter = GalleryAdapter(activity, imageLoader)
    private lateinit var searchField: EditText
    private lateinit var statusView: TextView
    private lateinit var folderView: TextView
    private val chipButtons =
        mutableMapOf<GalleryView, android.widget.Button>()
    private lateinit var retryButton: android.widget.Button
    // Barra de selección múltiple overlay inferior (v1.31.0): vive
    // sobre la lista, encima de la navegación, sin reservar espacio
    // en el layout ni desplazar las fotos al aparecer.
    private lateinit var selectionBar: LinearLayout
    private var selectionCountView: TextView? = null
    private var selectionBarSignature: String? = null
    /** Scrubber cronológico + cabecera pegajosa mes/año (v1.39.0). */
    private lateinit var timelineScrubber: TimelineScrubberView
    /**
     * Carril derecho reservado al scrubber (v1.62.0): solo cuando
     * el asa es visible la lista estrecha su padding derecho y las
     * columnas se recalculan sin ese ancho.
     */
    private var scrubberLaneReserved = false
    private lateinit var timelineStickyHeader: TextView
    private var timelineAnchors: List<TimelineScrubberLogic.Anchor> =
        emptyList()
    private var timelineTotalRows = 0
    // Cronología completa (v1.40.0): índice precargado de todo el
    // rango, ventana de archivos cargada (offset global del primero
    // del adaptador) y salto por cursor de sección sin traer todo.
    private var timelineIndex: TimelineIndex? = null
    private var timelineIndexKey: String? = null
    private var timelineIndexLoading = false
    private var timelineIndexFailedKey: String? = null
    private var timelineIndexGeneration = 0
    private var timelineWindowOffset = 0
    private var timelineCursorIsTimeline = false
    private var timelineJumpLoading = false
    private var timelineJumpRetries = 0
    private var timelineJumpGeneration = 0
    private var timelineRowsColumns = 3
    private var timelineFirstRow = 0
    private var timelineFirstRowTopPx = 0
    private val timelineWindowCache =
        LinkedHashMap<Int, Pair<List<DriveFile>, String?>>()
    private val mainHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var scrubLoadRunnable: Runnable? = null
    private var placeholderLoadRunnable: Runnable? = null
    // FAB «Subir» animado (v1.40.0): sigue al chrome y al scrubbing.
    private var fabHiddenFraction = 0f
    private var fabAnimator: android.animation.ValueAnimator? = null
    private var fabAnimatorTarget: Float? = null
    private var fabScrubbing = false
    private var fabAtTop = true
    private lateinit var chipScroll: android.widget.HorizontalScrollView
    private lateinit var chipRow: LinearLayout
    private lateinit var chipMoreIndicator: TextView
    private lateinit var bulkBar: LinearLayout
    // Única superficie desplazable (v1.12.1): cabecera de carpetas,
    // tarjetas y archivos son filas de esta lista virtualizada. Sin
    // ScrollView anidado ni altura máxima: se llega a la última carpeta
    // y después a los archivos con un solo gesto.
    private lateinit var galleryList: GalleryListView
    private lateinit var galleryListAdapter: GalleryListAdapter
    private var folderHeaderView: LinearLayout? = null
    private var visibleFolderChildren: List<DriveFolder> = emptyList()
    private var folderHeaderVisible = false
    private var fileColumns = 3
    private var folderColumns = 2
    private var foldersMode = false
    private var showEmptyFolders = false
    private var bulkButtons: List<android.widget.Button> = emptyList()
    private var bulkBusy = false
    private var bulkSummary: BulkSummary? = null
    private var pendingRefreshAfterLoad = false
    private val bulkController: BulkActionsController by lazy {
        BulkActionsController(
            activity, repository,
            onChanged = { _, _ ->
                // Refresca galería/papelera (y carpetas) con el estado
                // real tras la operación, también si falló a medias.
                if (loading) pendingRefreshAfterLoad = true else refresh()
            },
            onBusyChanged = { busy ->
                bulkBusy = busy
                syncBulkButtons()
            },
            reportStatus = { message -> statusView.text = message }
        )
    }
    /** Escenario overlay: lista a pantalla completa + chrome encima. */
    private lateinit var listContainer: FrameLayout
    /** Cabecera/buscador/tabs/scaffolds/filtros: overlay superior. */
    private lateinit var chromeContainer: LinearLayout
    private var chromeState = GalleryChromeLogic.State()
    private var chromeAnimator: android.animation.ValueAnimator? = null
    /** Chrome previo a entrar en selección, para restaurarlo al salir. */
    private var chromeBeforeSelection: GalleryChromeLogic.State? = null
    private var chromeHeightBeforeSelectionDp = 0f
    /** Alto medido del chrome; solo cambia al recomponer, no al scroll. */
    private var chromeHeightPx = 0
    private var lastScrollFirst = 0
    private var lastScrollTopPx = 0
    private var scrollIdle = true
    // Guarda de gesto: la pulsación larga que entra en selección
    // cancela el scroll accidental de ese toque y congela el chrome
    // tal cual estaba hasta soltar el dedo.
    private var gestureGuard = GalleryGestureGuard.State()
    /** Alto reservado por la franja de subida overlay de MainActivity. */
    private var uploadStripReservePx = 0
    private var pinchScale = 1f
    private var offlineIdsLoaded = false
    private var density: GalleryDensity = settings.galleryDensity
    private lateinit var densityButton: android.widget.Button
    private val detailContainer: ScrollView =
        ScrollView(activity).apply { visibility = View.GONE }
    private val uploadFab: android.widget.Button =
        activity.primaryButton("Subir", R.drawable.ic_upload) {
            onUploadClick(openAlbum)
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM or android.view.Gravity.END
            ).apply {
                marginEnd = activity.dp(16)
                bottomMargin = activity.dp(16)
            }
            contentDescription = UiKit.tr("Subir un archivo a NestStore")
        }
    private lateinit var headerUploadButton: android.widget.Button
    private var lastWindow: Responsive.Window? = null

    private var filter = GalleryFilter()
    /** Vista activa; Galería abre en Inicio (v1.19.0). */
    private var view = GalleryView.HOME
    // Más Drive (v1.19.0): filtros avanzados, orden y lista/cuadrícula
    // persistentes; datos de Inicio/Compartidos/Actividad.
    private var advanced = AdvancedSearch()
    private var layoutMode: GalleryLayout = settings.galleryLayout
    private var homeData: HomeData? = null
    private var sharesCache: List<TemporaryShare> = emptyList()
    private var activityItems: List<ActivityItem> = emptyList()
    private var cleanupData: CleanupData? = null
    /** Grupos similares perceptuales (v1.25.0); vacío si no hay. */
    private var similarGroups: List<SimilarGroup> = emptyList()
    /** Comparación de duplicados abierta (v1.23.0), si la hay. */
    private var duplicateCompare: DuplicateCompareScreen? = null
    private var offlineEntries: List<OfflineEntry> = emptyList()
    private val offlineCache by lazy { OfflineCache(activity) }
    private var activityCategory: String? = null
    private lateinit var filtersButton: android.widget.Button
    private lateinit var layoutButton: android.widget.Button
    private lateinit var sortButton: android.widget.Button
    private lateinit var exploreContent: LinearLayout
    private lateinit var exploreSummaryView: TextView
    private lateinit var exploreChevronView: TextView
    private lateinit var exploreHeaderView: LinearLayout
    private val exploreButtons =
        mutableMapOf<GalleryView, LinearLayout>()
    private val exploreCountViews =
        mutableMapOf<GalleryView, TextView>()
    private lateinit var toolsContent: LinearLayout
    private lateinit var toolsSummaryView: TextView
    private lateinit var toolsChevronView: TextView
    private lateinit var toolsHeaderView: LinearLayout
    private var searchQuery = ""
    /** Álbum abierto dentro de la vista Álbumes, o null = lista. */
    private var openAlbum: Album? = null
    private var albumsCache: List<Album> = emptyList()
    private val selection = SelectionState()
    private var selectionBusy = false
    @Volatile private var selectionDownloadCancelled = false
    // Drag-select en curso (pulsación larga + recorrer sin soltar).
    private var dragSelection: DragSelectionLogic.Session? = null
    private var dragPointerId = MotionEvent.INVALID_POINTER_ID
    private var dragLastRootX = 0f
    private var dragLastRootY = 0f
    private var suppressFileTapUntilMs = 0L
    private var dragAutoScrollVelocity = 0f
    private var dragAutoScrollLastMs = 0L
    private val dragAutoScrollRunnable = object : Runnable {
        override fun run() {
            if (dragSelection == null ||
                !::galleryList.isInitialized) {
                dragAutoScrollVelocity = 0f
                return
            }
            val now = android.os.SystemClock.uptimeMillis()
            val dt = if (dragAutoScrollLastMs == 0L) 16L
                else now - dragAutoScrollLastMs
            dragAutoScrollLastMs = now
            val target = dragAutoScrollPx().toFloat()
            dragAutoScrollVelocity = DragSelectionLogic.rampVelocity(
                dragAutoScrollVelocity, target, dt)
            val dy = dragAutoScrollVelocity.toInt()
            if (dy != 0) {
                galleryList.scrollListBy(dy)
                galleryList.post {
                    if (dragSelection != null) {
                        updateDragSelectionAt(
                            dragLastRootX, dragLastRootY)
                    }
                }
            }
            // Frame pacing del sistema, sin timer fijo que acumule.
            galleryList.postOnAnimation(this)
        }
    }
    /** Id cuyo detalle ya se recargó del servidor (álbumes/fechas). */
    private var detailLoadedForId: String? = null
    private var detailFetchForId: String? = null
    private var nextCursor: String? = null
    private var loading = false
    private var loadedOnce = false
    private var lastLoadFailed = false
    private var refreshGeneration = 0
    private var foldersCache: List<DriveFolder> = emptyList()
    private var detailFile: DriveFile? = null
    /** Posición a restaurar tras la primera carga (cambio de tema). */
    private var pendingRestoreRow: Int? = null
    private var pendingRestoreOffsetPx: Int = 0
    private var playerScreen: MediaPlayerScreen? = null
    // Foto en movimiento en el detalle: VideoView overlay sobre la
    // preview (mantener pulsado reproduce, soltar pausa) + destino de
    // streaming prefetched para que la pulsación larga sea inmediata.
    private var motionVideoView: VideoView? = null
    private var motionHold = MotionLogic.HoldState()
    private var motionTarget: Pair<String, Pair<String, Map<String, String>>>? = null
    private var motionUriForId: String? = null
    private var pdfScreen: PdfViewerScreen? = null
    // Visor de foto entera (v1.63.0): overlay negro sobre el detalle.
    private var viewerOverlay: FrameLayout? = null
    private var viewerImage: ZoomableImageView? = null
    private var viewerVideo: VideoView? = null
    private var viewerTitle: TextView? = null
    private var viewerControls: LinearLayout? = null
    private var viewerFiles: List<DriveFile> = emptyList()
    private var viewerIndex: Int = 0
    private var viewerMotionPlaying = false
    private var suppressViewerOpenUntilMs = 0L
    private val viewerHideControls = Runnable {
        viewerControls?.visibility = View.GONE
    }

    init {
        // detailContainer y uploadFab son propiedades inicializadas antes
        // de este bloque: buildList() puede aplicar el layout responsive
        // sin depender de asignaciones posteriores en init.
        buildList()
        root.addView(listContainer)
        root.addView(detailContainer)
        root.addView(uploadFab)
        applyResponsive()
    }

    /** Estado navegable para sobrevivir a la recreación por tema. */
    fun snapshotState(): GalleryStateSnapshot {
        val folder = filter.folder
        return GalleryStateSnapshot(
            viewName = view.name,
            searchQuery = searchQuery,
            folderKind = when (folder) {
                FolderSelection.All -> "all"
                FolderSelection.Root -> "root"
                is FolderSelection.Specific -> "specific"
            },
            folderId = (folder as? FolderSelection.Specific)?.folder?.id ?: "",
            folderPath = (folder as? FolderSelection.Specific)?.folder?.path ?: "",
            albumId = openAlbum?.id ?: "",
            albumName = openAlbum?.name ?: "",
            albumFileCount = openAlbum?.fileCount ?: 0,
            albumTotalSize = openAlbum?.totalSize ?: 0,
            albumTemplate = openAlbum?.template?.wire
                ?: AlbumTemplate.MINIMAL.wire,
            albumDescription = openAlbum?.description ?: "",
            albumAccent = openAlbum?.accent?.storageValue
                ?: ThemePalette.DEFAULT.storageValue,
            albumCoverMode = openAlbum?.coverMode?.wire
                ?: AlbumCoverMode.AUTO.wire,
            albumChosenCoverFileId = openAlbum?.chosenCoverFileId ?: "",
            albumCoverFileId = openAlbum?.coverFileId ?: "",
            albumSortOrder = openAlbum?.sortOrder?.wire
                ?: AlbumSortOrder.REVERSE_CHRONOLOGICAL.wire,
            albumLatestAtSec = openAlbum?.latestAtSec ?: 0,
            selectedIds = selection.selectedIds,
            showEmptyFolders = showEmptyFolders,
            firstVisibleRow = if (::galleryList.isInitialized) {
                galleryList.firstVisiblePosition
            } else {
                0
            },
            firstVisibleOffsetPx = if (::galleryList.isInitialized) {
                galleryList.getChildAt(0)?.top ?: galleryList.paddingTop
            } else {
                0
            }
        )
    }

    /**
     * Restaura el estado tras recrear por tema. La selección se conserva
     * aunque la primera página aún no traiga todos los ids; el scroll se
     * reaplica cuando la primera carga compone las filas.
     */
    fun restoreState(snapshot: GalleryStateSnapshot) {
        view = snapshot.view
        searchQuery = snapshot.searchQuery
        if (::searchField.isInitialized) {
            searchField.setText(searchQuery)
            searchField.setSelection(searchField.text.length)
        }
        foldersMode = view == GalleryView.FOLDERS
        showEmptyFolders = snapshot.showEmptyFolders
        val folderSelection = when (snapshot.folderKind) {
            "root" -> FolderSelection.Root
            "specific" -> if (snapshot.folderId.isNotBlank()) {
                FolderSelection.Specific(
                    DriveFolder(
                        id = snapshot.folderId,
                        parentId = null,
                        name = snapshot.folderPath.substringAfterLast('/')
                            .ifBlank { snapshot.folderPath },
                        path = snapshot.folderPath,
                        fileCount = 0,
                        childFolderCount = 0
                    )
                )
            } else {
                FolderSelection.All
            }
            else -> FolderSelection.All
        }
        filter = GalleryFilter(
            query = searchQuery,
            favoritesOnly = view == GalleryView.FAVORITES,
            trashed = view == GalleryView.TRASH,
            folder = if (view == GalleryView.FOLDERS) {
                folderSelection
            } else {
                FolderSelection.All
            }
        )
        openAlbum = if (view == GalleryView.ALBUMS &&
            snapshot.albumId.isNotBlank()
        ) {
            Album(
                id = snapshot.albumId,
                name = snapshot.albumName,
                fileCount = snapshot.albumFileCount,
                totalSize = snapshot.albumTotalSize,
                coverFileId = snapshot.albumCoverFileId
                    .ifBlank { null },
                latestAtSec = snapshot.albumLatestAtSec
                    .takeIf { it > 0 },
                template = AlbumTemplate.decode(snapshot.albumTemplate),
                description = snapshot.albumDescription,
                accent = ThemePalette.decode(snapshot.albumAccent),
                coverMode = AlbumCoverMode.decode(
                    snapshot.albumCoverMode),
                chosenCoverFileId = snapshot.albumChosenCoverFileId
                    .ifBlank { null },
                sortOrder = AlbumSortOrder.decode(
                    snapshot.albumSortOrder)
            )
        } else {
            null
        }
        selection.restore(snapshot.selectedIds)
        pendingRestoreRow = snapshot.firstVisibleRow.coerceAtLeast(0)
        pendingRestoreOffsetPx = snapshot.firstVisibleOffsetPx
        syncFilterButtons()
        syncSelectionUi()
        renderFolderSection()
    }

    fun onShown() {
        showChrome()
        if (!offlineIdsLoaded) {
            offlineIdsLoaded = true
            thread {
                val entries = runCatching { offlineCache.entries() }
                    .getOrDefault(emptyList())
                activity.runOnUiThread {
                    if (offlineEntries.isEmpty()) {
                        offlineEntries = entries
                    }
                    adapter.offlineIds =
                        entries.map { it.fileId }.toSet()
                }
            }
        }
        applyResponsive()
        // Al volver a la pestaña se recarga si nunca cargó, si quedó
        // vacía o si el último intento falló: nunca una galería muerta
        // esperando un reinicio de la app.
        if (!loading && (!loadedOnce || adapter.count == 0 || lastLoadFailed)) {
            refresh()
        }
    }

    /** Pausa el reproductor al salir de la galería o de la app. */
    fun onPause() {
        runCatching { playerScreen?.onPause() }
        runCatching { stopInlineMotion() }
    }

    /** Libera reproductor/visor al destruir la actividad. */
    fun release() {
        runCatching { stopInlineMotion(release = true) }
        runCatching { playerScreen?.release() }
        runCatching { pdfScreen?.release() }
    }

    private fun ensurePlayer(): MediaPlayerScreen =
        playerScreen ?: MediaPlayerScreen(activity) { }.also { screen ->
            playerScreen = screen
            // Sobre el decorView: cubre también la navegación inferior.
            (activity.window.decorView as ViewGroup).addView(screen.root)
        }

    private fun ensurePdfViewer(): PdfViewerScreen =
        pdfScreen ?: PdfViewerScreen(
            activity,
            downloadOriginal = { file, out -> repository.downloadOriginal(file, out) },
            onClose = { },
            onError = { file, message ->
                // Fallback claro: abrir con app externa si el visor falla.
                AlertDialog.Builder(activity)
                    .setTitle("No se pudo abrir el PDF")
                    .setMessage("$message\n\n¿Abrirlo con una app externa?")
                    .setPositiveButton("Abrir con app externa") { _, _ ->
                        pdfScreen?.close()
                        openExternal(file)
                    }
                    .setNegativeButton("Cancelar", null)
                    .showSafe()
            }
        ).also { screen ->
            pdfScreen = screen
            (activity.window.decorView as ViewGroup).addView(screen.root)
        }

    /** Tras una acción masiva desde Ajustes: galería/papelera al día. */
    fun onBulkChanged() {
        loadedOnce = false
        if (loading) {
            pendingRefreshAfterLoad = true
        } else if (root.isShown) {
            refresh()
        }
        // Si no se ve, onShown() recargará por loadedOnce=false.
    }

    /** Abre el detalle de un archivo por id (búsqueda Inicio). */
    fun openFileById(fileId: String) {
        if (fileId.isBlank()) return
        thread {
            val result = runCatching { repository.file(fileId) }
            ui {
                result.onSuccess { file -> showDetail(file) }
                    .onFailure { error ->
                        toast(UiLogic.friendlyError(error.message))
                    }
            }
        }
    }

    fun invalidateAndRefresh() {
        repository.invalidate()
        loadedOnce = false
        // Índice timeline caduco tras subir/borrar: se recarga.
        timelineIndex = null
        timelineIndexFailedKey = null
        timelineIndexGeneration++
        timelineIndexLoading = false
        if (loading) {
            pendingRefreshAfterLoad = true
        } else if (root.visibility == View.VISIBLE) {
            refresh()
        }
    }

    private fun buildList() {
        val window = activity.responsiveWindow()
        val pad = activity.dp(Responsive.screenPaddingDp(window))
        // Escenario overlay v1.31.0: la lista ocupa todo el alto y
        // el chrome flota encima. Ocultarlo es solo translationY:
        // ningún cambio de altura/layout desplaza las fotos.
        listContainer = FrameLayout(activity).apply {
            clipChildren = true
            setBackgroundColor(activity.theme().background)
        }
        chromeContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            setBackgroundColor(activity.theme().background)
            elevation = activity.dp(6).toFloat()
            setPadding(pad, activity.dp(4), pad, activity.dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP
            )
            // Alto medido para el offset y el padding fijo de la
            // lista. Recomponer (scaffold/rotación/fuente) lo
            // actualiza; el scroll nunca.
            addOnLayoutChangeListener { _, _, top, _, bottom,
                    _, oldTop, _, oldBottom ->
                val height = bottom - top
                if (height > 0 && height != oldBottom - oldTop) {
                    // Recomponer (scaffold/rotación/fuente) conserva
                    // la fracción oculta: si estaba fuera, sigue
                    // fuera aunque el chrome crezca.
                    val fraction = chromeState.hiddenFraction(
                        chromeHeightDp())
                    chromeHeightPx = height
                    if (fraction > 0f) {
                        chromeState = chromeState.copy(
                            offsetDp = fraction * chromeHeightDp())
                    }
                    applyChromeOffset()
                    syncListTopPadding()
                    syncOverlayMargins()
                }
            }
        }
        // Cabecera + acción de subida (visible en medium/expanded o poco
        // alto, donde el FAB taparía contenido; ver applyResponsive).
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val headerView = activity.label(
            "NestStore", 28f, bold = true, topMarginDp = 0
        ).apply {
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        headerRow.addView(headerView)
        headerRow.addView(activity.chip("☰", false) {
            promptNestStoreMenu()
        }.apply {
            contentDescription = UiKit.tr("Menú de NestStore")
            minWidth = activity.dp(48)
            minimumWidth = activity.dp(48)
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        headerUploadButton = activity.primaryButton(
            "Subir", R.drawable.ic_upload
        ) { onUploadClick(openAlbum) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = activity.dp(12) }
            contentDescription = UiKit.tr("Subir un archivo a NestStore")
            visibility = View.GONE
        }
        headerRow.addView(headerUploadButton)
        chromeContainer.addView(headerRow)
        // Sync y Copias viven en el menú ☰ de la cabecera: la
        // galería queda compacta sin dos botones grandes.

        searchField = activity.input("Buscar por nombre o carpeta").apply {
            setCompoundDrawablesWithIntrinsicBounds(
                R.drawable.ic_search, 0, 0, 0
            )
            compoundDrawablePadding = activity.dp(8)
            compoundDrawableTintList =
                android.content.res.ColorStateList.valueOf(activity.theme().muted)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        searchField.setOnEditorActionListener { _, _, _ -> applySearch(); true }
        chromeContainer.addView(searchField)

        chipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            // Aire tras el último chip: al llegar al final, «Actualizar»
            // queda completo, con su borde y sin nada encima.
            setPadding(0, 0, activity.dp(4), 0)
        }
        // Vistas exclusivas en orden fijo; la fila desplaza en
        // horizontal con indicador fuera del scroll (sin saturar ni
        // tapar chips en ningún ancho/fuente).
        for (galleryView in GalleryChips.order) {
            val button = activity.chip(
                GalleryChips.label(galleryView, window),
                galleryView == view
            ) { selectView(galleryView) }
            button.contentDescription = UiKit.tr(galleryView.title)
            chipButtons[galleryView] = button
            chipRow.addView(button)
        }
        chipScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            // SIN fading edge (v1.10.0): Android dibujaba un rectángulo
            // semitransparente sobre el chip del borde y tapaba texto y
            // borde de «Actualizar» en claro y oscuro. Tampoco edge-glow.
            // El aviso de «hay más» es el indicador de la derecha, fuera
            // del área desplazable: nunca se superpone a un control.
            isHorizontalFadingEdgeEnabled = false
            setFadingEdgeLength(0)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = true
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            addView(chipRow)
            setOnScrollChangeListener { _, _, _, _, _ ->
                updateChipIndicator()
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateChipIndicator()
            }
        }
        chipRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateChipIndicator()
        }
        chipMoreIndicator = TextView(activity).apply {
            text = "›"
            textSize = 22f
            setTextColor(activity.theme().muted)
            gravity = android.view.Gravity.CENTER
            contentDescription = "Hay más filtros: desplaza los chips"
            isClickable = true
            isFocusable = true
            minimumHeight = activity.dp(48)
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(24), ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                chipScroll.smoothScrollBy(
                    (chipScroll.width * 0.7f).toInt().coerceAtLeast(1), 0
                )
            }
        }
        val chipBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(chipScroll)
            addView(chipMoreIndicator)
        }
        chromeContainer.addView(chipBar)
        chromeContainer.addView(buildExploreScaffold())

        // Filtros avanzados + orden + lista/cuadrícula (v1.19.0):
        // fila desplazable, nunca satura ni tapa en estrecho.
        val toolRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, activity.dp(6), activity.dp(4), 0)
        }
        filtersButton = activity.chip("Filtros", false) {
            promptAdvancedFilters()
        }
        layoutButton = activity.chip(layoutMode.label, false) {
            layoutMode = if (layoutMode == GalleryLayout.GRID) {
                GalleryLayout.LIST
            } else {
                GalleryLayout.GRID
            }
            settings.galleryLayout = layoutMode
            syncToolButtons()
            rebuildGalleryRows(preserveScroll = true)
        }
        sortButton = activity.chip("Orden", false) { promptSort() }
        densityButton = activity.chip(
            "Tamaño: ${density.label}", false) { promptDensity() }
        toolRow.addView(filtersButton)
        toolRow.addView(layoutButton)
        toolRow.addView(densityButton)
        toolRow.addView(sortButton)
        toolRow.addView(activity.chip("Limpiar filtros", false) {
            advanced = AdvancedSearch()
            searchQuery = ""
            searchField.setText("")
            filter = filter.copy(query = "")
            syncToolButtons()
            refresh()
        })
        val toolsScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = false
            setFadingEdgeLength(0)
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(toolRow)
        }
        chromeContainer.addView(buildToolsScaffold(toolsScroll))

        folderView = activity.translatedCaption("", topMarginDp = 6).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        chromeContainer.addView(folderView)
        statusView = activity.translatedLabel("", 14f, topMarginDp = 2).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        chromeContainer.addView(statusView)
        retryButton = activity.secondaryButton(
            "Buscar NestStore y reintentar", R.drawable.ic_refresh
        ) {
            // Fuerza redescubrimiento completo (última URL -> mDNS ->
            // broadcast -> escaneo) antes de declarar sin conexión.
            repository.invalidate()
            timelineIndexFailedKey = null
            refresh()
        }.apply { visibility = View.GONE }

        // Papelera: solo al entrar en esa vista se ven restaurar/vaciar.
        // «Borrar todo» vive únicamente en Ajustes (decisión de Adrian).
        bulkBar = activity.card(topMarginDp = 0).apply {
            elevation = activity.dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM
            )
        }
        syncBulkBar()

        selectionBar = activity.card(topMarginDp = 0).apply {
            elevation = activity.dp(10).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM
            )
        }
        syncSelectionBar()

        // Apartado Carpetas + archivos en UNA lista desplazable
        // virtualizada (v1.12.1). Antes las tarjetas vivían en un
        // ScrollView interno con altura máxima dentro de una pantalla
        // sin scroll general, compitiendo con el GridView: en el realme
        // no se podía bajar a ver las carpetas. Ahora cabecera de
        // carpetas, tarjetas y celdas de archivo son filas del mismo
        // ListView, sin alturas fijas que recorten.
        galleryListAdapter = GalleryListAdapter()
        galleryList = GalleryListView(activity).apply {
            adapter = galleryListAdapter
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT
            )
            isVerticalScrollBarEnabled = true
            isVerticalFadingEdgeEnabled = false
            setFadingEdgeLength(0)
            clipToPadding = false
            // Padding fijo: arriba deja sitio al chrome overlay en
            // reposo; al bajar, las fotos pasan por debajo mientras
            // el chrome se retira con translationY. Abajo deja sitio
            // a FAB/barra de selección/franja sin tapar la última fila.
            setPadding(pad, activity.dp(280), pad, activity.dp(96))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(
                    view: AbsListView?, state: Int
                ) {
                    scrollIdle =
                        state == AbsListView.OnScrollListener
                            .SCROLL_STATE_IDLE
                    traceGesture("scroll-state-$state")
                    // Sin snap al parar: el chrome parcial queda
                    // donde lo dejó el dedo o la inercia.
                }
                override fun onScroll(
                    view: AbsListView?, first: Int, visible: Int, total: Int
                ) {
                    if (total > 0 && first + visible >= total - 6) loadNext()
                    onGalleryScroll(first)
                    syncTimelineScrubberPosition(first)
                    onTimelineWindowScroll(first, visible)
                }
            })
            // Tirar para actualizar: gesto simple sin dependencias; no
            // consume el evento, el scroll sigue funcionando igual.
            var pullStartY = -1f
            val pinchDetector = android.view.ScaleGestureDetector(
                activity,
                object : android.view.ScaleGestureDetector
                    .SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(
                        detector: android.view.ScaleGestureDetector
                    ): Boolean {
                        pinchScale = 1f
                        return true
                    }
                    override fun onScale(
                        detector: android.view.ScaleGestureDetector
                    ): Boolean {
                        pinchScale *= detector.scaleFactor
                        return true
                    }
                    override fun onScaleEnd(
                        detector: android.view.ScaleGestureDetector
                    ) {
                        val chosen = density.pinched(pinchScale)
                        if (chosen != density) applyDensity(chosen)
                        pinchScale = 1f
                    }
                })
            setOnTouchListener { view, event ->
                // Pinza con dos dedos: cambia densidad sin competir
                // con scroll ni selección (se consume el gesto).
                if (event.pointerCount >= 2 ||
                    pinchDetector.isInProgress) {
                    if (event.actionMasked ==
                        android.view.MotionEvent.ACTION_POINTER_DOWN
                    ) {
                        gestureGuard =
                            GalleryGestureGuard.onPointerDown(gestureGuard)
                    }
                    pinchDetector.onTouchEvent(event)
                    if (event.actionMasked ==
                        android.view.MotionEvent.ACTION_UP ||
                        event.actionMasked ==
                        android.view.MotionEvent.ACTION_CANCEL
                    ) {
                        gestureGuard =
                            GalleryGestureGuard.onUpOrCancel(gestureGuard)
                    }
                    return@setOnTouchListener true
                }
                // Tras la pulsación larga que entra en selección,
                // el padre no intercepta este toque (celda +
                // GalleryListView); si algún MOVE llega aquí, se
                // consume sin scroll ni movimiento de chrome.
                if (GalleryGestureGuard.consumeMove(gestureGuard) &&
                    event.actionMasked ==
                    android.view.MotionEvent.ACTION_MOVE
                ) {
                    return@setOnTouchListener true
                }
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        pullStartY = event.y
                        gestureGuard =
                            GalleryGestureGuard.onDown(gestureGuard)
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        gestureGuard =
                            GalleryGestureGuard.onUpOrCancel(gestureGuard)
                        val pulled = event.y - pullStartY
                        if (pullStartY >= 0 && pulled > activity.dp(90) &&
                            firstVisiblePosition == 0 &&
                            (getChildAt(0)?.top ?: 0) >= paddingTop
                        ) {
                            statusView.text = "Actualizando…"
                            refresh()
                        }
                        pullStartY = -1f
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        pullStartY = -1f
                        gestureGuard =
                            GalleryGestureGuard.onUpOrCancel(gestureGuard)
                    }
                }
                view.performClick()
                false
            }
        }
        listContainer.addView(galleryList)
        // Overlays encima de la lista, en orden z: chrome, reintento,
        // papelera y selección. Ninguno reserva espacio en el layout.
        listContainer.addView(chromeContainer)
        retryButton.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        )
        listContainer.addView(retryButton)
        listContainer.addView(bulkBar)
        listContainer.addView(selectionBar)
        // Las zonas de drag-select son invisibles: no hay overlays
        // ni textos sobre las fotos; solo límites de auto-scroll.
        // Scrubber de cronología: overlay derecho ancho para la
        // burbuja y de alto completo (v1.41.0); el recorrido
        // interno se ajusta al chrome visible sin tocar layout.
        // Solo el asa captura el toque, dentro de su carril
        // reservado a la derecha de las fotos (v1.62.0).
        timelineScrubber = TimelineScrubberView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                activity.dp(220), ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.Gravity.END
            )
            visibility = View.GONE
            onScrubPreview = { anchor -> previewTimelineAnchor(anchor) }
            onScrubCommit = { anchor -> commitTimelineAnchor(anchor) }
            onDraggingChanged = { dragging ->
                fabScrubbing = dragging
                if (dragging) {
                    gestureGuard =
                        GalleryGestureGuard.onPointerDown(gestureGuard)
                } else {
                    gestureGuard =
                        GalleryGestureGuard.onUpOrCancel(gestureGuard)
                }
                // Tocar el scrubber también retira la interfaz
                // (v1.64.0); al soltar no vuelve de golpe.
                syncScrubberChrome(dragging)
                // Al soltar el recorrido crece al hueco del chrome
                // ya retirado; durante el arrastre queda congelado.
                if (!dragging) syncTimelineScrubberLayout()
                // Scrubbing retira el FAB; al soltar vuelve según
                // la fracción parcial estable del chrome.
                syncUploadFab(animated = true)
            }
        }
        listContainer.addView(timelineScrubber)
        timelineStickyHeader = TextView(activity).apply {
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(activity.theme().onPrimary)
            background = activity.rounded(
                activity.theme().primary, UiKit.Tokens.RADIUS_CHIP)
            setPadding(activity.dp(12), activity.dp(5),
                activity.dp(12), activity.dp(5))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP or android.view.Gravity.START
            ).apply {
                marginStart = pad
                topMargin = activity.dp(8)
            }
            visibility = View.GONE
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        listContainer.addView(timelineStickyHeader)
        syncOverlayMargins()
        syncFilterButtons()
    }

    /** Cabecera scaffold compacta: icono/chevron fijos, texto con peso. */
    private fun scaffoldHeader(
        title: String,
        icon: String,
        summary: TextView,
        chevron: TextView,
        onToggle: () -> Unit
    ): LinearLayout {
        val theme = activity.theme()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(
                GalleryNavigationScaffoldLogic.HEADER_MIN_HEIGHT_DP)
            setPadding(activity.dp(12), activity.dp(6),
                activity.dp(8), activity.dp(6))
            background = activity.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
            addView(TextView(activity).apply {
                text = icon
                textSize = 20f
                gravity = android.view.Gravity.CENTER
                setTextColor(theme.primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(
                        GalleryNavigationScaffoldLogic.ICON_SIZE_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(activity.label(
                    title, 16f, bold = true, topMarginDp = 0).apply {
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                summary.apply {
                    setSingleLine(true)
                    maxLines = GalleryNavigationScaffoldLogic
                        .SUMMARY_MAX_LINES
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                addView(summary)
            })
            chevron.apply {
                textSize = 22f
                gravity = android.view.Gravity.CENTER
                setTextColor(theme.muted)
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(
                        GalleryNavigationScaffoldLogic.CHEVRON_WIDTH_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            addView(chevron)
            setOnClickListener { onToggle() }
        }
    }

    private fun buildExploreScaffold(): LinearLayout {
        exploreSummaryView = activity.translatedCaption("", topMarginDp = 0)
        exploreChevronView = TextView(activity)
        exploreHeaderView = scaffoldHeader(
            "Explorar", "◈", exploreSummaryView, exploreChevronView
        ) {
            settings.galleryExploreExpanded =
                GalleryNavigationScaffoldLogic.toggled(
                    settings.galleryExploreExpanded)
            syncNavigationScaffolds()
        }
        exploreContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(8), activity.dp(4),
                activity.dp(8), activity.dp(4))
        }
        for (target in GalleryNavigationScaffoldLogic.exploreViews) {
            val count = activity.translatedCaption("", topMarginDp = 0).apply {
                setSingleLine(true)
                gravity = android.view.Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            exploreCountViews[target] = count
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = activity.dp(
                    GalleryNavigationScaffoldLogic
                        .EXPLORE_ROW_MIN_HEIGHT_DP)
                setPadding(activity.dp(12), activity.dp(6),
                    activity.dp(12), activity.dp(6))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(activity.label(
                    GalleryNavigationScaffoldLogic.exploreLabel(target),
                    15f, bold = true, topMarginDp = 0).apply {
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(count)
                addView(TextView(activity).apply {
                    text = "›"
                    textSize = 20f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(activity.theme().muted)
                    layoutParams = LinearLayout.LayoutParams(
                        activity.dp(24),
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                setOnClickListener { selectView(target) }
            }
            exploreButtons[target] = row
            exploreContent.addView(row)
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(exploreHeaderView)
            addView(exploreContent)
        }
    }

    private fun buildToolsScaffold(content: View): LinearLayout {
        toolsSummaryView = activity.translatedCaption("", topMarginDp = 0)
        toolsChevronView = TextView(activity)
        toolsHeaderView = scaffoldHeader(
            "Vista y filtros", "☰", toolsSummaryView, toolsChevronView
        ) {
            settings.galleryToolsExpanded =
                GalleryNavigationScaffoldLogic.toggled(
                    settings.galleryToolsExpanded)
            syncNavigationScaffolds()
        }
        toolsContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(content)
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolsHeaderView)
            addView(toolsContent)
        }
    }

    private fun exploreCount(target: GalleryView): String {
        val home = homeData
        return when (target) {
            GalleryView.RECENT -> home?.liveFiles?.toString() ?: "—"
            GalleryView.FAVORITES -> home?.favoriteFiles?.toString() ?: "—"
            GalleryView.SHARED -> home?.activeShareCount?.let {
                "$it activos"
            } ?: sharesCache.count { it.isActive }
                .takeIf { sharesCache.isNotEmpty() }
                ?.let { "$it activos" } ?: "—"
            GalleryView.ACTIVITY -> activityItems.size
                .takeIf { it > 0 }?.toString() ?: "—"
            GalleryView.CLEANUP -> cleanupData?.let {
                "${it.duplicateGroupsCount + similarGroups.size} grupos"
            } ?: "—"
            GalleryView.TRASH -> home?.trashedFiles?.toString() ?: "—"
            GalleryView.OFFLINE -> offlineEntries.size
                .takeIf { it > 0 }?.toString() ?: "—"
            else -> ""
        }
    }

    /** Sincroniza scaffolds sin tocar vista, selección ni filtros. */
    private fun syncNavigationScaffolds() {
        if (!::exploreContent.isInitialized ||
            !::toolsContent.isInitialized) return
        val exploreExpanded = settings.galleryExploreExpanded
        exploreContent.visibility =
            if (exploreExpanded) View.VISIBLE else View.GONE
        exploreChevronView.text =
            GalleryNavigationScaffoldLogic.chevron(exploreExpanded)
        val exploreSummary =
            GalleryNavigationScaffoldLogic.exploreSummary(view)
        exploreSummaryView.text = exploreSummary
        exploreHeaderView.contentDescription = UiKit.tr(
            GalleryNavigationScaffoldLogic.accessibilityLabel(
                "Explorar", exploreSummary, exploreExpanded))
        val theme = activity.theme()
        for ((target, row) in exploreButtons) {
            val selected = target == view
            row.background = activity.rounded(
                if (selected) theme.primaryContainer else theme.surface,
                UiKit.Tokens.RADIUS_CONTROL,
                if (selected) null else theme.outline)
            row.contentDescription = UiKit.tr(
                GalleryNavigationScaffoldLogic.exploreLabel(target) +
                    ", " + exploreCount(target) +
                    if (selected) ", activado" else "")
            exploreCountViews[target]?.text = exploreCount(target)
        }
        val toolsExpanded = settings.galleryToolsExpanded
        toolsContent.visibility =
            if (toolsExpanded) View.VISIBLE else View.GONE
        toolsChevronView.text =
            GalleryNavigationScaffoldLogic.chevron(toolsExpanded)
        val toolsSummary = GalleryNavigationScaffoldLogic.toolsSummary(
            layoutMode, effectiveSort(), advanced, searchQuery, density)
        toolsSummaryView.text = toolsSummary
        toolsHeaderView.contentDescription = UiKit.tr(
            GalleryNavigationScaffoldLogic.accessibilityLabel(
                "Vista y filtros", toolsSummary, toolsExpanded))
    }

    /**
     * Reaplica el layout según el ancho/alto actuales: columnas y celda
     * del grid, padding, FAB frente a acción de cabecera. Se llama al
     * construir, al mostrar y al rotar/redimensionar (MainActivity).
     */
    fun applyResponsive() {
        // Seguro e idempotente durante la construcción: hasta que la
        // lista completa existe no hay nada que reaplicar; init vuelve a
        // llamarlo con todas las vistas creadas y adjuntas.
        if (!::listContainer.isInitialized || !::galleryList.isInitialized ||
            !::headerUploadButton.isInitialized
        ) return
        val window = activity.responsiveWindow()
        val changed = window != lastWindow
        lastWindow = window
        val pad = activity.dp(Responsive.screenPaddingDp(window))
        if (::chromeContainer.isInitialized) {
            chromeContainer.setPadding(
                pad, activity.dp(4), pad, activity.dp(8))
        }
        val previousColumns = fileColumns
        val columns = Responsive.galleryColumns(
            window, density, scrubberLaneReserved)
        fileColumns = columns
        folderColumns = FolderTree.cardColumns(
            window.widthDp, window.fontScale
        )
        // Padding fijo de la lista overlay: lados, hueco del chrome
        // en reposo y respiro inferior para FAB/selección/franja.
        // No cambia durante el scroll ni al ocultar el chrome. A la
        // derecha, con el scrubber visible, manda su carril propio
        // para que el asa no invada las fotos (v1.62.0).
        galleryList.setPadding(
            pad, galleryList.paddingTop,
            activity.dp(Responsive.galleryRightPaddingDp(
                window, scrubberLaneReserved)),
            galleryList.paddingBottom
        )
        // La scrollbar del sistema compartiría borde con el asa:
        // con carril reservado manda el scrubber.
        galleryList.isVerticalScrollBarEnabled = !scrubberLaneReserved
        syncListBottomPadding()
        syncListTopPadding()
        syncOverlayMargins()
        val cellWidth = Responsive.galleryCellWidthDp(
            window, columns, scrubberLaneReserved)
        // Celda solo imagen cuadrada en las tres densidades.
        adapter.setCellMetrics(cellWidth, cellWidth)
        // El carril del scrubber puede cambiar el nº de columnas
        // sin que cambie la ventana: recomponer filas una vez.
        if (!changed && columns != previousColumns &&
            ::galleryListAdapter.isInitialized
        ) {
            galleryListAdapter.refresh()
        }
        val useFab = Responsive.useUploadFab(window)
        headerUploadButton.visibility = if (useFab) View.GONE else View.VISIBLE
        syncUploadFab(animated = false)
        // Chips: el indicador depende del ancho útil actual (cualquier
        // tamaño/orientación); la barra bulk reorienta sus botones.
        if (::chipScroll.isInitialized) chipScroll.post { updateChipIndicator() }
        if (changed) {
            // Etiquetas de chip según ancho/fuente actuales.
            syncFilterButtons()
            if (::selectionBar.isInitialized) syncSelectionBar()
        }
        if (::bulkBar.isInitialized && changed) syncBulkBar()
        if (changed) {
            // Rotar/redimensionar: chrome visible, sin estado heredado.
            showChrome()
            renderFolderSection(preserveScroll = true)
        }
        // Detalle abierto al rotar: se reconstruye con las nuevas medidas.
        val file = detailFile
        if (changed && file != null &&
            detailContainer.visibility == View.VISIBLE
        ) {
            showDetail(file)
        }
        // Comparación de duplicados al rotar/redimensionar: mismo
        // estado (selección/referencia), layout según la ventana.
        if (changed && duplicateCompare != null &&
            detailContainer.visibility == View.VISIBLE
        ) {
            renderDuplicateCompare()
        }
        runCatching { playerScreen?.applyResponsive() }
        runCatching { pdfScreen?.applyResponsive() }
    }

    /**
     * Chips de vista + línea de contexto bajo ellos. Las vistas son
     * exclusivas: favoritos/papelera/carpetas se traducen al filtro
     * clásico; timeline/álbumes usan sus endpoints propios.
     */
    /**
     * FAB y botón de cabecera contextuales: dentro de un álbum suben
     * A ese álbum («Subir a este álbum», SAF directo); fuera, subida
     * genérica SAF primero y carpeta + álbum después. El texto se acorta en estrecho sin
     * partirse (1 línea, minWidth 0 en el FAB vía layout wrap).
     */
    private fun syncUploadButtons() {
        val album = openAlbum
        val label = "Subir"
        val description = if (album != null) {
            "Subir archivos nuevos al álbum ${album.name}"
        } else {
            "Subir un archivo a NestStore"
        }
        uploadFab.text = UiKit.tr(label)
        uploadFab.contentDescription = UiKit.tr(description)
        uploadFab.minWidth = 0
        uploadFab.minimumWidth = 0
        uploadFab.setSingleLine(true)
        if (::headerUploadButton.isInitialized) {
            headerUploadButton.text = UiKit.tr(label)
            headerUploadButton.contentDescription = UiKit.tr(description)
            headerUploadButton.minWidth = 0
            headerUploadButton.minimumWidth = 0
            headerUploadButton.setSingleLine(true)
        }
    }

    /**
     * Ids visibles seleccionables según la vista (v1.22.0): Inicio
     * usa recientes+destacados (su adaptador paginado está vacío),
     * el resto los cargados; deduplicado y sin papelera.
     */
    private fun visibleSelectableIds(): List<String> =
        SelectionLogic.visibleSelectableIds(
            view = view,
            homeRecent = homeData?.recentFiles.orEmpty(),
            homeStarred = if (settings.homeStarredExpanded) {
                homeData?.starredFiles.orEmpty()
            } else {
                emptyList()
            },
            loaded = adapter.currentFiles()
        )

    private fun syncFilterButtons() {
        val window = activity.responsiveWindow()
        for ((galleryView, button) in chipButtons) {
            activity.styleChip(
                button, galleryView == view,
                GalleryChips.label(galleryView, window)
            )
            button.contentDescription = UiKit.tr(galleryView.title +
                if (galleryView == view) ", activado" else "")
        }
        syncUploadButtons()
        syncNavigationScaffolds()
        folderView.visibility =
            if (view == GalleryView.HOME) View.GONE else View.VISIBLE
        folderView.text = when (view) {
            GalleryView.HOME ->
                "Recientes, destacados, álbumes, carpetas y compartidos"
            GalleryView.RECENT ->
                "Por subida y actividad reciente"
            GalleryView.SHARED ->
                "Enlaces temporales de la Wi-Fi (sin token guardado)"
            GalleryView.ACTIVITY ->
                "Subidas, papelera, álbumes y compartidos recientes"
            GalleryView.TIMELINE ->
                "Por fecha de captura, lo más reciente primero"
            GalleryView.ALBUMS -> openAlbum?.let {
                "Álbum «${it.name}» · ${it.fileCount} archivos · " +
                    AlbumThemeLogic.themeLabel(it)
            } ?: "Tus álbumes tematizados en el servidor"
            GalleryView.FOLDERS -> when (val selection = filter.folder) {
                FolderSelection.All -> "Todas las carpetas"
                FolderSelection.Root -> "Raíz del Drive"
                is FolderSelection.Specific ->
                    UiLogic.breadcrumb(selection.folder.path)
            }
            GalleryView.FAVORITES -> "Destacados · tus favoritos"
            GalleryView.CLEANUP ->
                "Duplicados, grandes y papelera antigua · nunca purga"
            GalleryView.OFFLINE ->
                "Caché local de favoritos/recientes · sin servidor"
            GalleryView.TRASH -> "Papelera · se puede restaurar"
        }
        if (::bulkBar.isInitialized) syncBulkBar()
    }

    /** Cambia de vista: sale de selección y recarga con su endpoint. */
    private fun selectView(newView: GalleryView) {
        if (newView == view && openAlbum == null) {
            refresh()
            return
        }
        view = newView
        openAlbum = null
        clearSelection()
        foldersMode = newView == GalleryView.FOLDERS
        filter = filter.copy(
            query = searchQuery,
            favoritesOnly = newView == GalleryView.FAVORITES,
            trashed = newView == GalleryView.TRASH,
            folder = if (newView == GalleryView.FOLDERS) {
                filter.folder
            } else {
                FolderSelection.All
            }
        )
        syncFilterButtons()
        renderFolderSection()
        refresh()
    }

    /**
     * Indicador «›» fuera del scroll de chips: visible solo si queda
     * contenido a la derecha; INVISIBLE al final (sin saltos de layout)
     * y GONE si todos los chips caben en el ancho actual.
     */
    private fun updateChipIndicator() {
        if (!::chipScroll.isInitialized || !::chipMoreIndicator.isInitialized) {
            return
        }
        val viewport = chipScroll.width - chipScroll.paddingLeft -
            chipScroll.paddingRight
        val content = chipRow.width
        chipMoreIndicator.visibility = when {
            content <= viewport -> View.GONE
            UiLogic.chipMoreIndicatorVisible(
                chipScroll.scrollX, viewport, content
            ) -> View.VISIBLE
            else -> View.INVISIBLE
        }
    }

    /** En ventana baja la explicación se recorta a 2 líneas. */
    private fun TextView.compactIfShort() {
        if (activity.responsiveWindow().isShort) {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }


    /**
     * Menú ☰ de NestStore: Sync y Copias salen de la cabecera
     * para compactar la galería; Actualizar sigue accesible.
     */
    private fun promptNestStoreMenu() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                activity.dp(16), activity.dp(4),
                activity.dp(16), activity.dp(8))
        }
        lateinit var dialog: AlertDialog
        fun menuRow(
            label: String, icon: Int, description: String,
            action: () -> Unit
        ) {
            content.addView(activity.secondaryButton(label, icon) {
                dialog.dismiss()
                action()
            }.apply {
                contentDescription = UiKit.tr(description)
                gravity = android.view.Gravity.CENTER_VERTICAL or
                    android.view.Gravity.START
            })
        }
        menuRow(
            "Sincronización", R.drawable.ic_sync,
            "Abrir sincronización de NestStore") { onSyncClick() }
        menuRow(
            "Copias", R.drawable.ic_backup,
            "Abrir copias de NestStore") { onBackupsClick() }
        menuRow(
            "Actualizar", R.drawable.ic_refresh,
            "Actualizar galería") { refresh() }
        dialog = AlertDialog.Builder(activity)
            .setTitle("NestStore")
            .setView(content)
            .setNegativeButton("Cancelar", null)
            .create()
        if (!activity.isFinishing && !activity.isDestroyed) {
            runCatching { dialog.showTranslated() }
                .onFailure {
                    CrashLog.record(activity, "menú NestStore", it)
                }
        }
    }

    /** Selector Pequeña/Mediana/Grande; persiste y recompone. */
    private fun promptDensity() {
        val labels = GalleryDensity.entries.map { it.label }
            .toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Tamaño de fotos")
            .setSingleChoiceItems(
                labels, density.ordinal) { dialog, which ->
                applyDensity(GalleryDensity.entries[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun applyDensity(chosen: GalleryDensity) {
        density = chosen
        settings.galleryDensity = chosen
        layoutMode = GalleryLayout.GRID
        settings.galleryLayout = layoutMode
        applyResponsive()
        syncToolButtons()
        rebuildGalleryRows(preserveScroll = true)
    }

    private fun reduceMotion(): Boolean {
        val scale = android.provider.Settings.Global.getFloat(
            activity.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f)
        return scale == 0f
    }

    /** Razones para forzar chrome visible (nunca la selección). */
    private fun chromeForceVisible(): Boolean {
        val accessibility = activity.getSystemService(
            android.content.Context.ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager
        if (selection.active || dragSelection != null) return false
        return GalleryChromeLogic.forceVisible(
            searchFocused = ::searchField.isInitialized &&
                searchField.hasFocus(),
            detailOpen = detailContainer.visibility == View.VISIBLE,
            touchExploration =
                accessibility?.isTouchExplorationEnabled == true
        )
    }

    private fun chromeHeightDp(): Float =
        chromeHeightPx / activity.resources.displayMetrics.density

    /**
     * Scroll de la única lista: el delta real mueve el offset del
     * chrome overlay. Bajar despeja, subir recupera, arriba del
     * todo siempre visible. Sin tocar alturas ni layout.
     */
    private fun onGalleryScroll(first: Int) {
        if (!::galleryList.isInitialized ||
            !::chromeContainer.isInitialized) return
        val top = galleryList.getChildAt(0)?.top ?: galleryList.paddingTop
        val atTop = first == 0 && top >= galleryList.paddingTop - 1
        fabAtTop = atTop
        val densityPx = activity.resources.displayMetrics.density
        val deltaDp = GalleryChromeLogic.scrollDeltaDpExact(
            previousFirst = lastScrollFirst,
            previousTopPx = lastScrollTopPx,
            first = first,
            topPx = top,
            rowHeightPx = galleryList.getChildAt(0)?.height ?: 0,
            density = densityPx
        )
        lastScrollFirst = first
        lastScrollTopPx = top
        // En selección el chrome permanece oculto aunque se suba
        // hasta arriba; al salir se restaura el estado previo.
        if (selection.active || dragSelection != null) {
            syncSelectionChrome()
            return
        }
        // Durante el scrubbing manda la animación de ocultación:
        // los saltos de sección no la cancelan ni resucitan el
        // chrome (ni siquiera al llegar arriba; eso se resuelve
        // animado al soltar). El delta ya quedó registrado arriba,
        // así el primer scroll tras soltar parte de aquí.
        if (fabScrubbing) return
        if (deltaDp == 0f && !atTop) return
        // Un delta nuevo interrumpe cualquier animación explícita:
        // se sigue desde el offset actual, sin salto.
        chromeAnimator?.cancel()
        chromeAnimator = null
        chromeState = GalleryChromeLogic.onScroll(
            chromeState, deltaDp, chromeHeightDp(), atTop,
            frozen = gestureGuard.freezeChrome,
            forceVisible = chromeForceVisible()
        )
        traceGesture(
            "scroll d=${deltaDp.toInt()} ${chromeState.phase} " +
                "off=${chromeState.offsetDp.toInt()}"
        )
        // Scroll del dedo: padding fijo, velocidad 1:1 sin doble
        // desplazamiento. Solo la vuelta instantánea arriba
        // resincroniza el padding con el chrome visible.
        applyChromeOffset(
            syncTopPadding = atTop || chromeForceVisible())
    }

    /** Muestra el chrome (volver a la pestaña, rotar, detalle). */
    fun showChrome() {
        if (selection.active || dragSelection != null) {
            // Rotar/volver en selección no resucita el chrome; al
            // salir se restaurará visible.
            chromeBeforeSelection = GalleryChromeLogic.State()
            chromeHeightBeforeSelectionDp = chromeHeightDp()
            syncSelectionChrome()
            return
        }
        chromeAnimator?.cancel()
        chromeAnimator = null
        chromeState = GalleryChromeLogic.State()
        if (::chromeContainer.isInitialized) {
            applyChromeOffset(syncTopPadding = true)
        }
    }

    /**
     * Modo selección: misma interfaz oculta que al bajar por las
     * fotos (cabecera, Sync/Copias, buscador, chips, scaffolds y
     * resúmenes viven en el chrome overlay). Al salir se restaura
     * la fracción previa con la misma animación, sin saltos.
     */
    private fun syncSelectionChrome() {
        if (!::chromeContainer.isInitialized) return
        val inSelection = selection.active || dragSelection != null
        if (inSelection) {
            if (chromeBeforeSelection == null) {
                chromeBeforeSelection = chromeState
                chromeHeightBeforeSelectionDp = chromeHeightDp()
                if (::searchField.isInitialized &&
                    searchField.hasFocus()) {
                    searchField.clearFocus()
                }
            }
            val target = GalleryChromeLogic.selectionHidden(
                chromeHeightDp())
            if (chromeState != target) animateChromeTo(target)
        } else {
            val previous = chromeBeforeSelection ?: return
            chromeBeforeSelection = null
            val target = GalleryChromeLogic.restoredAfterSelection(
                previous, chromeHeightBeforeSelectionDp,
                chromeHeightDp())
            chromeHeightBeforeSelectionDp = 0f
            if (chromeState != target) animateChromeTo(target)
        }
    }

    /**
     * Scrubber cronológico (v1.64.0): tocarlo/arrastrarlo retira
     * el chrome animado, sin snap ni hueco (el contenido sigue a
     * su borde vía syncTopPadding), dejando galería, carril y
     * burbuja. Al soltar no reaparece de golpe: queda oculto o
     * parcial y el scroll posterior lo mueve proporcionalmente;
     * solo arriba del todo vuelve, también animado. En selección
     * manda syncSelectionChrome y no se toca el estado previo.
     */
    private fun syncScrubberChrome(dragging: Boolean) {
        if (!::chromeContainer.isInitialized) return
        if (selection.active || dragSelection != null) {
            syncSelectionChrome()
            return
        }
        if (dragging) {
            if (::searchField.isInitialized &&
                searchField.hasFocus()) {
                searchField.clearFocus()
            }
            val target = GalleryChromeLogic.scrubberHidden(
                chromeHeightDp(),
                forceVisible = chromeForceVisible()
            ) ?: return
            if (chromeState != target) animateChromeTo(target)
        } else {
            val target = GalleryChromeLogic.afterScrubberRelease(
                chromeState, chromeHeightDp(),
                atTop = fabAtTop,
                forceVisible = chromeForceVisible()
            )
            // Solo se anima la vuelta arriba/forzado; si no, la
            // ocultación en curso termina sola o el scroll manda.
            if (target.offsetDp == 0f && chromeState != target) {
                animateChromeTo(target)
            }
        }
    }

    /**
     * Animación explícita interrumpible: solo interpola el offset
     * (translationY/alpha). Si llega scroll, onGalleryScroll la
     * cancela y continúa desde el offset alcanzado.
     */
    private fun animateChromeTo(target: GalleryChromeLogic.State) {
        chromeAnimator?.cancel()
        val heightDp = chromeHeightDp()
        val duration = GalleryChromeLogic.animationMs(reduceMotion())
        if (duration == 0L || heightDp <= 0f) {
            chromeState = target
            applyChromeOffset(syncTopPadding = true)
            return
        }
        val startOffset = chromeState.offsetDp
        val hide = target.targetHidden
        chromeAnimator = android.animation.ValueAnimator
            .ofFloat(startOffset, target.offsetDp).apply {
                this.duration = duration
                interpolator = android.view.animation
                    .DecelerateInterpolator()
                addUpdateListener { animator ->
                    chromeState = GalleryChromeLogic.animatingTo(
                        chromeState, animator.animatedValue as Float,
                        heightDp, hide
                    )
                    // El contenido sigue al borde del chrome: sin
                    // hueco heredado al ocultarlo sin scroll.
                    applyChromeOffset(syncTopPadding = true)
                }
                addListener(object : android.animation
                    .AnimatorListenerAdapter() {
                    override fun onAnimationEnd(
                        animation: android.animation.Animator
                    ) {
                        // Solo si nadie interrumpió con scroll.
                        if (chromeAnimator === this@apply) {
                            chromeState = target
                            chromeAnimator = null
                            applyChromeOffset(syncTopPadding = true)
                        }
                    }
                })
                start()
            }
    }

    /**
     * Aplica el offset como translationY del overlay y avisa a
     * MainActivity con la fracción oculta para la franja de subida.
     * Nunca cambia layoutParams ni pide layout.
     */
    private fun applyChromeOffset(syncTopPadding: Boolean = false) {
        if (!::chromeContainer.isInitialized) return
        val densityPx = activity.resources.displayMetrics.density
        val fraction = chromeState.hiddenFraction(chromeHeightDp())
        chromeContainer.translationY = -chromeState.offsetDp * densityPx
        chromeContainer.alpha = 1f - fraction * 0.15f
        val fullyHidden =
            chromeState.phase == GalleryChromeLogic.Phase.HIDDEN
        chromeContainer.visibility =
            if (fullyHidden) View.INVISIBLE else View.VISIBLE
        chromeContainer.importantForAccessibility = if (fullyHidden) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        if (syncTopPadding) syncListTopPadding()
        onChromeHiddenFractionChanged(fraction)
        // La barra de selección baja con la franja de subida que
        // se retira, hasta quedar justo por encima de los tabs.
        if (::selectionBar.isInitialized &&
            selectionBar.visibility == View.VISIBLE) {
            syncOverlayMargins()
        }
        syncTimelineSticky(fraction)
        // El FAB acompaña al chrome 1:1 durante el scroll.
        syncUploadFab(animated = false)
    }

    // ---- FAB «Subir» animado (v1.40.0) ----

    /**
     * Visibilidad base (ventana compacta, sin detalle ni selección)
     * y transformación según chrome/scrubbing. Solo alpha,
     * translationY y escala: nunca layout, así la lista no se mueve
     * y el padding inferior sigue reservando su hueco para que no
     * tape la última fila al reaparecer.
     */
    private fun syncUploadFab(animated: Boolean) {
        val useFab = Responsive.useUploadFab(
            activity.responsiveWindow())
        val baseVisible = useFab &&
            detailContainer.visibility != View.VISIBLE &&
            !selection.active && dragSelection == null
        if (!baseVisible) {
            fabAnimator?.cancel()
            fabAnimator = null
            fabAnimatorTarget = null
            uploadFab.visibility = View.GONE
            return
        }
        val target = GalleryFabLogic.targetHiddenFraction(
            chromeHiddenFraction =
                chromeState.hiddenFraction(chromeHeightDp()),
            scrubbing = fabScrubbing,
            atTop = fabAtTop,
            forceVisible = chromeForceVisible()
        )
        // Una animación ya en curso hacia el mismo destino (volver
        // del scrubbing con el chrome quieto) no se cancela.
        if (!animated && fabAnimator != null &&
            fabAnimatorTarget == target
        ) {
            return
        }
        if (animated && GalleryFabLogic.shouldAnimate(
                fabHiddenFraction, target,
                scrolling = !scrollIdle,
                reduceMotion = reduceMotion())
        ) {
            animateFabTo(target)
        } else {
            fabAnimator?.cancel()
            fabAnimator = null
            fabAnimatorTarget = null
            applyFabFraction(target)
        }
    }

    private fun animateFabTo(target: Float) {
        fabAnimator?.cancel()
        fabAnimatorTarget = target
        fabAnimator = android.animation.ValueAnimator
            .ofFloat(fabHiddenFraction, target).apply {
                duration = GalleryFabLogic.animationMs(reduceMotion())
                interpolator = android.view.animation
                    .DecelerateInterpolator()
                addUpdateListener { animator ->
                    applyFabFraction(animator.animatedValue as Float)
                }
                addListener(object : android.animation
                    .AnimatorListenerAdapter() {
                    override fun onAnimationEnd(
                        animation: android.animation.Animator
                    ) {
                        if (fabAnimator === this@apply) {
                            fabAnimator = null
                            fabAnimatorTarget = null
                            applyFabFraction(target)
                        }
                    }
                })
                start()
            }
    }

    private fun applyFabFraction(fraction: Float) {
        fabHiddenFraction = fraction.coerceIn(0f, 1f)
        val transform = GalleryFabLogic.transform(fabHiddenFraction)
        uploadFab.alpha = transform.alpha
        uploadFab.translationY = transform.translationYDp *
            activity.resources.displayMetrics.density
        uploadFab.scaleX = transform.scale
        uploadFab.scaleY = transform.scale
        uploadFab.isClickable = transform.clickable
        uploadFab.isFocusable = transform.clickable
        uploadFab.importantForAccessibility = if (transform.fullyHidden) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        uploadFab.visibility =
            if (transform.fullyHidden) View.INVISIBLE else View.VISIBLE
    }

    /**
     * Filtros avanzados que la timeline del servidor sí entiende
     * (tipo y favorito, además de la búsqueda). Con otros filtros
     * (carpeta, fechas, tamaño, etiqueta, álbum) la lista sigue por
     * búsqueda avanzada sin secciones ni índice que la contradiga.
     */
    private fun timelineFiltersCompatible(): Boolean =
        advanced.folderId == null && advanced.albumId == null &&
            advanced.takenFromSec == null &&
            advanced.takenToSec == null &&
            advanced.uploadedFromSec == null &&
            advanced.uploadedToSec == null &&
            advanced.minSizeBytes == null &&
            advanced.maxSizeBytes == null &&
            advanced.tag.isNullOrBlank()

    /** Query de timeline con los filtros vigentes de Cronología. */
    private fun currentTimelineQuery(): TimelineQuery = TimelineQuery(
        query = searchQuery,
        type = advanced.type,
        favorite = advanced.favorite
    )

    /** ¿La vista actual se compone por secciones mes/año? */
    private fun timelineGrouped(): Boolean =
        (view == GalleryView.TIMELINE &&
            effectiveSort() == FileSort.TAKEN_DESC &&
            timelineFiltersCompatible()) ||
            (view == GalleryView.ALBUMS && openAlbum != null &&
                openAlbum!!.sortOrder.groupedByMonth)

    /**
     * Índice vigente y utilizable: de Cronología, con los filtros
     * actuales y con secciones. Si no, el scrubber cae a las
     * secciones ya cargadas (álbum o servidor sin índice).
     */
    private fun timelineIndexActive(): Boolean {
        val index = timelineIndex ?: return false
        return view == GalleryView.TIMELINE && timelineGrouped() &&
            !index.isEmpty &&
            timelineIndexKey == currentTimelineQuery().filterKey
    }

    private fun timelineColumns(): Int =
        if (layoutMode == GalleryLayout.LIST) 1 else fileColumns

    /**
     * Precarga el índice completo al entrar en Cronología y al
     * cambiar búsqueda/filtros (clave distinta). Idempotente: se
     * llama desde refresh y desde la recomposición de filas sin
     * repetir la petición; un fallo (servidor viejo sin índice)
     * no se reintenta hasta cambiar filtros o reintentar a mano.
     */
    private fun preloadTimelineIndex() {
        if (view != GalleryView.TIMELINE || !timelineGrouped()) return
        val query = currentTimelineQuery()
        val key = query.filterKey
        if (key != timelineIndexKey) {
            // Filtros nuevos: el índice y la ventana anteriores ya
            // no describen la lista.
            timelineIndexKey = key
            timelineIndex = null
            timelineWindowOffset = 0
            timelineCursorIsTimeline = false
            timelineWindowCache.clear()
            timelineJumpGeneration++
            timelineJumpLoading = false
        }
        if (timelineIndex != null || timelineIndexLoading ||
            timelineIndexFailedKey == key
        ) {
            return
        }
        timelineIndexLoading = true
        val generation = ++timelineIndexGeneration
        if (::timelineScrubber.isInitialized) {
            timelineScrubber.loading = true
        }
        thread {
            try {
                val index = repository.timelineIndex(query)
                ui {
                    if (generation != timelineIndexGeneration ||
                        timelineIndexKey != key
                    ) {
                        return@ui
                    }
                    timelineIndexLoading = false
                    timelineIndex = index
                    // Filas virtuales de todo el rango conservando
                    // scroll, selección, densidad y chrome.
                    rebuildGalleryRows(preserveScroll = true)
                    if (view == GalleryView.TIMELINE && !loading &&
                        !lastLoadFailed && !index.isEmpty
                    ) {
                        statusView.text = "${index.total} archivos · " +
                            "arrastra el deslizador para saltar por mes"
                    }
                }
            } catch (e: Throwable) {
                // Sin índice (404 en servidor viejo o red): scrubber
                // sobre lo cargado, sin romper la galería.
                CrashLog.record(activity, "índice cronología", e)
                ui {
                    if (generation != timelineIndexGeneration) {
                        return@ui
                    }
                    timelineIndexLoading = false
                    timelineIndexFailedKey = key
                    syncTimelineScrubber()
                }
            }
        }
    }

    /**
     * Reserva o libera el carril derecho del scrubber (v1.62.0).
     * Solo cambia al aparecer/desaparecer el asa, nunca durante el
     * scroll: reaplica padding y columnas sin tocar el chrome.
     */
    private fun syncScrubberLane(visible: Boolean) {
        if (scrubberLaneReserved == visible) return
        scrubberLaneReserved = visible
        applyResponsive()
    }

    /**
     * Recompone anclas del scrubber: desde el índice completo si
     * está (todo el rango, también lo no cargado) o desde las
     * secciones cargadas. Densidad/lista/pinza cambian columnas y
     * filas: las anclas se recalculan sin perder la sección.
     */
    private fun syncTimelineScrubber() {
        if (!::timelineScrubber.isInitialized) return
        if (!timelineGrouped() ||
            detailContainer.visibility == View.VISIBLE
        ) {
            timelineAnchors = emptyList()
            timelineTotalRows = 0
            timelineScrubber.visibility = View.GONE
            timelineScrubber.loading = false
            syncScrubberLane(false)
            if (::timelineStickyHeader.isInitialized) {
                timelineStickyHeader.visibility = View.GONE
            }
            return
        }
        preloadTimelineIndex()
        val columns = timelineColumns()
        val index = timelineIndex
        if (index != null && timelineIndexActive()) {
            // Aviso de fecha de subida solo donde la sección
            // cargada está completa y se conoce el fallback real.
            val fallbackByKey = TimelineLogic
                .sections(adapter.currentFiles())
                .mapNotNull { section ->
                    val indexed = index.sections.firstOrNull {
                        it.key == section.key
                    }
                    if (indexed != null &&
                        indexed.count == section.files.size
                    ) {
                        section.key to section.files.count {
                            !it.hasCaptureDate
                        }
                    } else {
                        null
                    }
                }.toMap()
            timelineAnchors = TimelineScrubberLogic.anchorsFromIndex(
                index, columns,
                windowOffset = timelineWindowOffset,
                windowCount = adapter.count,
                fallbackByKey = fallbackByKey
            )
            timelineTotalRows =
                TimelineScrubberLogic.totalRowsFromIndex(index, columns)
        } else {
            val sections = TimelineLogic.sections(adapter.currentFiles())
            val headerRows = if (view == GalleryView.ALBUMS) 1 else 0
            timelineAnchors = TimelineScrubberLogic.anchors(
                sections, columns, headerRows)
            timelineTotalRows = TimelineScrubberLogic.totalRows(
                sections, columns, headerRows)
        }
        timelineScrubber.anchors = timelineAnchors
        timelineScrubber.totalRows = timelineTotalRows
        timelineScrubber.loading =
            timelineJumpLoading || timelineIndexLoading
        timelineScrubber.reduceMotion = reduceMotion()
        timelineScrubber.visibility =
            if (timelineAnchors.size >= 2) View.VISIBLE else View.GONE
        syncScrubberLane(timelineAnchors.size >= 2)
        syncTimelineScrubberPosition(
            if (::galleryList.isInitialized) {
                galleryList.firstVisiblePosition
            } else {
                0
            }
        )
    }

    /** Asa + cabecera pegajosa según la primera fila visible. */
    private fun syncTimelineScrubberPosition(firstRow: Int) {
        timelineFirstRow = firstRow
        timelineFirstRowTopPx = if (::galleryList.isInitialized) {
            galleryList.getChildAt(0)?.top ?: 0
        } else {
            0
        }
        if (!::timelineScrubber.isInitialized ||
            timelineAnchors.isEmpty()
        ) return
        if (!timelineScrubber.dragging) {
            timelineScrubber.fraction =
                TimelineScrubberLogic.fractionForRow(
                    firstRow, timelineTotalRows)
        }
        val anchor = TimelineScrubberLogic.anchorForRow(
            timelineAnchors, firstRow)
        if (::timelineStickyHeader.isInitialized && anchor != null) {
            timelineStickyHeader.text =
                TimelineScrubberLogic.monthName(
                    anchor.month, I18n.current) + " " + anchor.year +
                    if (anchor.allFallback) {
                        if (I18n.current == "en") {
                            " · by upload date"
                        } else {
                            " · por fecha de subida"
                        }
                    } else {
                        ""
                    }
        }
        syncTimelineSticky(
            chromeState.hiddenFraction(chromeHeightDp()))
    }

    /**
     * Cabecera pegajosa mes/año: aparece al retirarse el chrome,
     * pegada arriba sin desplazar la lista (solo alpha/translation).
     */
    private fun syncTimelineSticky(chromeHiddenFraction: Float) {
        if (!::timelineStickyHeader.isInitialized) return
        val anchor = TimelineScrubberLogic.anchorForRow(
            timelineAnchors, timelineFirstRow)
        // Si la cabecera de sección sigue visible arriba, la
        // pegajosa la duplicaría y solaparía su título: se espera
        // a que la sección pase por encima (v1.41.0).
        val show = TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = timelineAnchors.size,
            chromeHiddenFraction = chromeHiddenFraction,
            firstRow = timelineFirstRow,
            anchorRow = anchor?.rowIndex ?: -1,
            firstRowTopPx = timelineFirstRowTopPx,
            detailOpen = detailContainer.visibility == View.VISIBLE
        )
        timelineStickyHeader.visibility =
            if (show) View.VISIBLE else View.GONE
        timelineStickyHeader.alpha =
            ((chromeHiddenFraction - 0.5f) * 2f).coerceIn(0f, 1f)
        syncTimelineScrubberLayout(chromeHiddenFraction)
    }

    /**
     * Recorrido del scrubber a casi toda la altura útil: crece
     * hacia arriba al retirarse el chrome y llega casi al borde
     * inferior (sobre la franja de subida). Solo cambia la
     * geometría interna de la vista overlay, nunca layout.
     */
    private fun syncTimelineScrubberLayout(
        chromeHiddenFraction: Float =
            chromeState.hiddenFraction(chromeHeightDp())
    ) {
        if (!::timelineScrubber.isInitialized) return
        // Mientras el dedo arrastra el scrubber el recorrido no se
        // mueve aunque el chrome se retire (v1.64.0): si el borde
        // superior subiera bajo el dedo, la fracción saltaría de
        // sección sin moverlo. Crece al soltar.
        if (fabScrubbing) return
        val densityPx = activity.resources.displayMetrics.density
        val stickyHeightDp = if (
            ::timelineStickyHeader.isInitialized &&
            timelineStickyHeader.height > 0
        ) {
            timelineStickyHeader.height / densityPx
        } else {
            0f
        }
        timelineScrubber.trackLayout =
            TimelineScrubberLogic.trackLayout(
                chromeHeightDp = chromeHeightDp(),
                chromeHiddenFraction = chromeHiddenFraction,
                stickyHeightDp = stickyHeightDp,
                fontScale = activity.resources.configuration.fontScale
            )
    }

    /** Mueve la lista a la cabecera de la sección (filas virtuales). */
    private fun jumpToTimelineRow(
        anchor: TimelineScrubberLogic.Anchor
    ) {
        if (!::galleryList.isInitialized ||
            galleryListAdapter.count == 0
        ) return
        val visibleChromePx = (chromeHeightPx *
            (1f - chromeState.hiddenFraction(chromeHeightDp()))).toInt()
        galleryList.setSelectionFromTop(
            anchor.rowIndex.coerceAtMost(galleryListAdapter.count - 1),
            visibleChromePx + activity.dp(8)
        )
        syncTimelineScrubberPosition(anchor.rowIndex)
    }

    /**
     * Arrastre del scrubber: la lista salta ya a la sección (con
     * placeholders si aún no está cargada) y, si el dedo se detiene
     * sobre ella, su página se carga sin esperar a soltar.
     */
    private fun previewTimelineAnchor(
        anchor: TimelineScrubberLogic.Anchor
    ) {
        jumpToTimelineRow(anchor)
        scrubLoadRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!anchor.loaded && timelineIndexActive()) {
            val runnable = Runnable { loadTimelineWindow(anchor) }
            scrubLoadRunnable = runnable
            mainHandler.postDelayed(runnable, 400)
        }
    }

    /** Soltar/teclear: salto confirmado, cargar la página destino. */
    private fun commitTimelineAnchor(
        anchor: TimelineScrubberLogic.Anchor
    ) {
        scrubLoadRunnable?.let { mainHandler.removeCallbacks(it) }
        jumpToTimelineRow(anchor)
        if (timelineIndexActive()) {
            loadTimelineWindow(anchor)
        } else if (anchor.rowIndex >= galleryListAdapter.count - 6) {
            // Sin índice (álbum/servidor viejo): seguir paginando.
            loadNext()
        }
    }

    /**
     * Carga la página que empieza en la sección destino con su
     * cursor, sin traerse todo el rango. La ventana sustituye a la
     * anterior conservando scroll (filas virtuales estables),
     * selección (ids), densidad y estado del chrome/FAB.
     */
    private fun loadTimelineWindow(
        anchor: TimelineScrubberLogic.Anchor
    ) {
        val index = timelineIndex ?: return
        if (!timelineIndexActive() || timelineJumpLoading) return
        if (loading) {
            // Refresh en curso: su primera página pisaría la
            // ventana del salto; reintentar al terminar, con tope
            // (antes: bucle de reintentos sin fin si la carga no
            // terminaba o la vista cambiaba).
            if (timelineJumpRetries < 20 &&
                view == GalleryView.TIMELINE
            ) {
                timelineJumpRetries++
                mainHandler.postDelayed(
                    { loadTimelineWindow(anchor) }, 300)
            }
            return
        }
        timelineJumpRetries = 0
        val section = index.sections.getOrNull(anchor.sectionIndex)
            ?: return
        if (!TimelineScrubberLogic.needsWindowLoad(
                section.offset, timelineWindowOffset, adapter.count)
        ) {
            syncTimelineScrubber()
            return
        }
        timelineWindowCache[section.offset]?.let { cached ->
            applyTimelineWindow(section, cached.first, cached.second)
            return
        }
        val generation = ++timelineJumpGeneration
        val query = currentTimelineQuery()
        timelineJumpLoading = true
        if (::timelineScrubber.isInitialized) {
            timelineScrubber.loading = true
        }
        statusView.text = "Cargando ${anchor.label}…"
        thread {
            try {
                val page = repository.timelinePage(
                    query, section.cursor,
                    limit = TimelineScrubberLogic.jumpPageLimit(
                        section.count)
                )
                ui {
                    if (generation != timelineJumpGeneration ||
                        !timelineIndexActive()
                    ) {
                        return@ui
                    }
                    timelineJumpLoading = false
                    applyTimelineWindow(
                        section, page.files, page.nextCursor)
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "salto cronología", e)
                ui {
                    if (generation != timelineJumpGeneration) {
                        return@ui
                    }
                    timelineJumpLoading = false
                    statusView.text = "No se pudo cargar " +
                        "${anchor.label}. " +
                        UiLogic.friendlyError(e.message)
                    retryButton.visibility = View.VISIBLE
                    syncTimelineScrubber()
                }
            }
        }
    }

    /** Aplica una ventana cargada y la cachea (máx. 5 secciones). */
    private fun applyTimelineWindow(
        section: TimelineIndexSection,
        files: List<DriveFile>,
        nextCursor: String?
    ) {
        timelineWindowOffset = section.offset
        timelineCursorIsTimeline = true
        adapter.replace(files)
        this.nextCursor = nextCursor
        timelineWindowCache[section.offset] = files to nextCursor
        while (timelineWindowCache.size > 5) {
            timelineWindowCache.remove(
                timelineWindowCache.keys.first())
        }
        // Mismas filas virtuales: la posición visible se conserva
        // aunque la ventana haya cambiado debajo.
        rebuildGalleryRows(preserveScroll = true)
        val index = timelineIndex
        if (index != null) {
            statusView.text = "${section.offset + files.size} de " +
                "${index.total} archivos · " +
                TimelineLogic.monthLabel(
                    section.year, section.monthZeroBased)
        }
        syncTimelineScrubber()
    }

    /**
     * Scroll con índice: al detenerse sobre placeholders se carga
     * esa ventana; al acercarse al final de la ventana cargada se
     * pagina hacia abajo con su cursor (sin esperar al final total).
     */
    private fun onTimelineWindowScroll(first: Int, visible: Int) {
        if (!timelineIndexActive() || fabScrubbing ||
            timelineJumpLoading
        ) {
            return
        }
        val index = timelineIndex ?: return
        val rows = galleryListAdapter.rowsSnapshot()
        if (rows.isEmpty()) return
        val firstRow = rows.getOrNull(
            first.coerceIn(0, rows.lastIndex)) ?: return
        if (GalleryScrollLogic.isIndexRow(firstRow) &&
            TimelineScrubberLogic.needsWindowLoad(
                firstRow.start, timelineWindowOffset, adapter.count)
        ) {
            placeholderLoadRunnable?.let {
                mainHandler.removeCallbacks(it)
            }
            val offset = firstRow.start
            val runnable = Runnable {
                if (timelineIndexActive() && !fabScrubbing &&
                    !timelineJumpLoading && scrollIdle
                ) {
                    index.sectionForOffset(offset)?.let { section ->
                        timelineAnchors.firstOrNull {
                            it.sectionIndex ==
                                index.sections.indexOf(section)
                        }?.let { loadTimelineWindow(it) }
                    }
                }
            }
            placeholderLoadRunnable = runnable
            mainHandler.postDelayed(runnable, 250)
            return
        }
        // Precarga hacia abajo dentro de la ventana vigente.
        val visibleEndRow = (first + visible)
            .coerceAtMost(rows.lastIndex)
        val visibleEndOffset = TimelineScrubberLogic.offsetForRow(
            index, visibleEndRow, timelineColumns())
        if (nextCursor != null &&
            visibleEndOffset >=
                timelineWindowOffset + adapter.count - 24 &&
            visibleEndOffset < index.total - 1
        ) {
            loadNext()
        }
    }

    /**
     * Padding superior = chrome visible + respiro. Durante el
     * scroll del dedo no se toca (velocidad 1:1, sin feedback);
     * al animar el chrome (selección/restaurar) se
     * sincroniza para que el contenido siga a su borde y no
     * quede el hueco heredado de la captura v1.57.0.
     */
    private fun syncListTopPadding() {
        if (!::galleryList.isInitialized || chromeHeightPx <= 0) return
        val visibleChromePx = (chromeHeightPx +
            chromeContainer.translationY).toInt().coerceAtLeast(0)
        val top = DragSelectionLogic.topPaddingPx(
            visibleChromePx, activity.dp(8))
        if (galleryList.paddingTop != top) {
            galleryList.setPadding(
                galleryList.paddingLeft, top,
                galleryList.paddingRight, galleryList.paddingBottom
            )
        }
    }

    /** Margen inferior de la barra de selección sobre los tabs. */
    private fun selectionBarBottomMarginPx(): Int =
        if (selection.active || dragSelection != null) {
            val fraction = chromeState.hiddenFraction(
                chromeHeightDp())
            activity.dp(8) +
                (uploadStripReservePx * (1f - fraction)).toInt()
        } else {
            activity.dp(12) + uploadStripReservePx
        }

    /**
     * Viewport útil del drag-select: bajo el borde superior y
     * sobre tabs/franja. Marca el inicio de cada zona invisible;
     * la zona se extiende desde ahí hasta el borde físico útil
     * de la pantalla (ver [dragEdgeGeometryPx]).
     */
    private fun dragViewportBoundsPx(): Pair<Float, Float> {
        val top = activity.dp(8).toFloat()
        if (!::galleryList.isInitialized) return top to top
        val selectionHeight = if (
            ::selectionBar.isInitialized &&
            selectionBar.visibility == View.VISIBLE
        ) {
            selectionBar.height.takeIf { it > 0 }
                ?: activity.dp(120)
        } else {
            0
        }
        val bottom = galleryList.height -
            selectionBarBottomMarginPx() - selectionHeight -
            activity.dp(8)
        return top to bottom.toFloat()
            .coerceAtLeast(top + activity.dp(64))
    }

    /**
     * Geometría de zonas invisibles extendidas a pantalla
     * completa, en coordenadas de la lista: arriba hasta el
     * borde superior bajo la status bar/inset seguro y abajo
     * hasta el fondo físico útil, incluyendo el área sobre los
     * tabs y la barra de selección (oculta durante el arrastre).
     * Solo se usa durante el drag-select: no captura toques
     * normales ni bloquea tabs, scrubber o scroll al soltar.
     */
    private fun dragEdgeGeometryPx():
        DragSelectionLogic.EdgeGeometry {
        val (viewportTop, viewportBottom) = dragViewportBoundsPx()
        val baseEdge = activity.dp(
            DragSelectionLogic.EDGE_ZONE_DP).toFloat()
        if (!::galleryList.isInitialized) {
            return DragSelectionLogic.edgeGeometry(
                viewportTop, viewportBottom,
                viewportTop, viewportBottom, baseEdge)
        }
        // Marco visible de la ventana en coordenadas de pantalla:
        // su techo queda bajo la status bar y su fondo es el
        // fondo físico útil (sobre el inset de navegación).
        val frame = android.graphics.Rect()
        root.getWindowVisibleDisplayFrame(frame)
        val listOnScreen = IntArray(2)
        galleryList.getLocationOnScreen(listOnScreen)
        val physicalTop = if (frame.height() > 0) {
            (frame.top - listOnScreen[1]).toFloat()
        } else {
            viewportTop
        }
        val physicalBottom = if (frame.height() > 0) {
            (frame.bottom - listOnScreen[1]).toFloat()
        } else {
            viewportBottom
        }
        return DragSelectionLogic.edgeGeometry(
            viewportTopPx = viewportTop,
            viewportBottomPx = viewportBottom,
            physicalTopPx = physicalTop,
            physicalBottomPx = physicalBottom,
            baseEdgePx = baseEdge
        )
    }

    /**
     * Márgenes de overlays inferiores/superiores: selección y
     * papelera sobre la franja de subida; reintento bajo el chrome;
     * FAB por encima de la franja. Solo márgenes de overlay, la
     * lista no se mueve.
     */
    private fun syncOverlayMargins() {
        val window = activity.responsiveWindow()
        val pad = activity.dp(Responsive.screenPaddingDp(window))
        val bottom = activity.dp(12) + uploadStripReservePx
        if (::selectionBar.isInitialized) {
            // En selección el chrome está oculto y la franja de
            // subida retirada: la barra queda justo sobre los tabs
            // (8 dp), descendiendo con la fracción oculta.
            val selectionBottom = selectionBarBottomMarginPx()
            (selectionBar.layoutParams as? FrameLayout.LayoutParams)
                ?.let { params ->
                    params.leftMargin = pad
                    params.rightMargin = pad
                    params.bottomMargin = selectionBottom
                    selectionBar.layoutParams = params
                }
        }
        if (::bulkBar.isInitialized) {
            val selectionHeight = if (
                ::selectionBar.isInitialized &&
                selectionBar.visibility == View.VISIBLE
            ) {
                selectionBar.height + activity.dp(8)
            } else {
                0
            }
            (bulkBar.layoutParams as? FrameLayout.LayoutParams)
                ?.let { params ->
                    params.leftMargin = pad
                    params.rightMargin = pad
                    params.bottomMargin = bottom + selectionHeight
                    bulkBar.layoutParams = params
                }
        }
        if (::retryButton.isInitialized) {
            (retryButton.layoutParams as? FrameLayout.LayoutParams)
                ?.let { params ->
                    params.topMargin = chromeHeightPx + activity.dp(12)
                    params.leftMargin = pad
                    params.rightMargin = pad
                    retryButton.layoutParams = params
                }
        }
        (uploadFab.layoutParams as? FrameLayout.LayoutParams)
            ?.let { params ->
                params.bottomMargin = activity.dp(16) +
                    uploadStripReservePx
                uploadFab.layoutParams = params
            }
        if (::timelineScrubber.isInitialized) {
            (timelineScrubber.layoutParams as? FrameLayout.LayoutParams)
                ?.let { params ->
                    // Alto completo (v1.41.0): el recorrido interno
                    // ya reserva chrome/cabecera pegajosa arriba y
                    // el asa abajo; aquí solo márgenes seguros. Sin
                    // reserva para el FAB: mirando fotos y al
                    // scrubbing está oculto.
                    params.topMargin = 0
                    params.bottomMargin = uploadStripReservePx
                    timelineScrubber.layoutParams = params
                }
            syncTimelineScrubberLayout()
        }
    }

    /**
     * MainActivity reserva el alto de su franja de subida overlay:
     * selección/FAB se colocan encima sin desplazar la lista.
     */
    fun setUploadStripReservePx(px: Int) {
        if (uploadStripReservePx == px) return
        uploadStripReservePx = px
        // El detalle también reserva la franja: su última acción
        // debe poder salir de debajo del overlay de subida.
        detailContainer.setPadding(0, 0, 0, px)
        detailContainer.clipToPadding = false
        syncListBottomPadding()
        syncOverlayMargins()
    }

    /**
     * Respiro inferior fijo para que la última fila pueda salir de
     * debajo de FAB, selección, papelera y franja. Cambiarlo no
     * desplaza las filas visibles (ancladas arriba).
     */
    private fun syncListBottomPadding() {
        if (!::galleryList.isInitialized) return
        val window = activity.responsiveWindow()
        var bottom = activity.dp(
            Responsive.galleryBottomPaddingDp(window)) +
            uploadStripReservePx
        if (::selectionBar.isInitialized &&
            selectionBar.visibility == View.VISIBLE
        ) {
            bottom += selectionBar.height.takeIf { it > 0 }
                ?: activity.dp(120)
        }
        if (::bulkBar.isInitialized &&
            bulkBar.visibility == View.VISIBLE
        ) {
            bottom += bulkBar.height.takeIf { it > 0 }
                ?: activity.dp(120)
        }
        if (galleryList.paddingBottom != bottom) {
            galleryList.setPadding(
                galleryList.paddingLeft, galleryList.paddingTop,
                galleryList.paddingRight, bottom
            )
        }
    }

    /** Traza local opcional de gestos, sin datos personales. */
    private fun traceGesture(event: String) {
        GalleryGestureTrace.record(event)
        if (gestureTraceEnabled()) {
            android.util.Log.d("NestStoreGesture", event)
        }
    }

    private var gestureTraceChecked = false
    private var gestureTraceOn = false
    private fun gestureTraceEnabled(): Boolean {
        if (!gestureTraceChecked) {
            gestureTraceChecked = true
            gestureTraceOn = runCatching {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod(
                    "get", String::class.java, String::class.java)
                get.invoke(
                    null, "debug.redmidrive.gesture_trace", "0"
                ) == "1"
            }.getOrDefault(false)
        }
        return gestureTraceOn
    }

    private fun syncBulkButtons() {
        val enabled = !bulkBusy && !loading
        bulkButtons.forEach { it.isEnabled = enabled }
    }

    /**
     * Barra de papelera: solo visible en la vista Papelera, con
     * «Restaurar todo…» y «Vaciar papelera…» (permanente, confirmación
     * reforzada). En galería normal no hay acción masiva: «Borrar todo»
     * está solo en Ajustes. El borrado individual sigue en el detalle.
     */
    private fun syncBulkBar() {
        bulkBar.removeAllViews()
        if (!filter.trashed) {
            bulkBar.visibility = View.GONE
            bulkButtons = emptyList()
            syncListBottomPadding()
            return
        }
        bulkBar.visibility = View.VISIBLE
        val summary = bulkSummary
        bulkBar.addView(activity.label(
            "Papelera", 15f, bold = true, topMarginDp = 0
        ))
        val trashed = summary?.trashedCount?.let { count ->
            val bytes = summary.trashedBytes?.let {
                " (${formatBytes(it)})"
            }.orEmpty()
            "En la papelera: ${BulkLogic.filesText(count)}$bytes. "
        }.orEmpty()
        val age = BulkLogic.trashAgeText(
            summary?.oldestDeletedAtSec,
            System.currentTimeMillis() / 1000
        )?.let { "$it " }.orEmpty()
        bulkBar.addView(activity.caption(
            trashed + age +
                "Restaurar devuelve todo a su carpeta. Vaciar es " +
                "permanente y pide confirmación reforzada; no hay " +
                "auto-purga."
        ).apply { compactIfShort() })
        val restoreAll = activity.secondaryButton("Restaurar todo…") {
            bulkController.confirmRestoreAll()
        }
        val purge = activity.dangerButton("Vaciar papelera…") {
            bulkController.confirmPurgeTrash()
        }
        bulkButtons = listOf(restoreAll, purge)
        bulkBar.addView(activity.actionRow(listOf(restoreAll, purge)))
        syncBulkButtons()
        syncOverlayMargins()
        syncListBottomPadding()
        bulkBar.post {
            syncOverlayMargins()
            syncListBottomPadding()
        }
    }

    private fun applySearch() {
        searchQuery = searchField.text.toString().trim()
        filter = filter.copy(query = searchQuery)
        // Buscar desde Inicio/Compartidos/Actividad lleva a Recientes
        // con la búsqueda aplicada (resultados claros).
        if (searchQuery.isNotBlank() && view in setOf(
                GalleryView.HOME, GalleryView.SHARED,
                GalleryView.ACTIVITY, GalleryView.CLEANUP,
                GalleryView.OFFLINE)
        ) {
            view = GalleryView.RECENT
            syncFilterButtons()
        }
        refresh()
    }

    /** Orden efectivo: el elegido, o el defecto natural de la vista. */
    private fun effectiveSort(forView: GalleryView = view): FileSort =
        settings.gallerySortOrNull ?: when (forView) {
            GalleryView.RECENT, GalleryView.HOME, GalleryView.TRASH ->
                FileSort.UPLOADED_DESC
            else -> FileSort.TAKEN_DESC
        }

    private fun syncToolButtons() {
        if (!::filtersButton.isInitialized) return
        activity.styleChip(
            filtersButton, advanced.isActive,
            if (advanced.isActive) {
                "Filtros (${advanced.activeCount})"
            } else {
                "Filtros"
            }
        )
        filtersButton.contentDescription = UiKit.tr(
            if (advanced.isActive) {
                "Filtros avanzados activos: " + advanced.summary()
            } else {
                "Filtros avanzados de búsqueda"
            })
        activity.styleChip(
            layoutButton, layoutMode == GalleryLayout.LIST,
            layoutMode.label
        )
        layoutButton.contentDescription = UiKit.tr(
            "Vista actual ${layoutMode.label}. Tocar para cambiar " +
                "entre lista y cuadrícula.")
        if (::densityButton.isInitialized) {
            activity.styleChip(
                densityButton, false, "Tamaño: ${density.label}")
            densityButton.contentDescription = UiKit.tr(
                "Tamaño de fotos ${density.label}. Tocar para elegir " +
                    "pequeña, mediana o grande. También con pinza.")
            densityButton.visibility =
                if (layoutMode == GalleryLayout.GRID) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }
        activity.styleChip(sortButton, false, "Orden")
        sortButton.contentDescription = UiKit.tr(
            "Orden actual: ${effectiveSort().label}. Tocar para cambiar.")
        syncNavigationScaffolds()
    }

    /**
     * Filtros de búsqueda del servidor para la vista actual: los
     * avanzados más el contexto (destacados/carpeta/papelera).
     */
    private fun searchFiltersFor(
        forView: GalleryView,
        currentFilter: GalleryFilter
    ): AdvancedSearch {
        var result = advanced
        if (forView == GalleryView.FAVORITES) {
            result = result.copy(favorite = true)
        }
        if (forView == GalleryView.FOLDERS &&
            result.folderId == null
        ) {
            result = when (val selection = currentFilter.folder) {
                FolderSelection.All -> result
                FolderSelection.Root -> result.copy(
                    folderId = "root", folderLabel = "Raíz")
                is FolderSelection.Specific -> result.copy(
                    folderId = selection.folder.id,
                    folderLabel = selection.folder.path)
            }
        }
        return result
    }

    fun refresh() {
        if (loading) {
            // No descartar: se ejecuta al terminar la carga actual
            // (antes un refresh durante la carga se perdía y la
            // galería quedaba con datos viejos).
            pendingRefreshAfterLoad = true
            return
        }
        loading = true
        // Refresh manual = reintentar también el índice timeline
        // que hubiera fallado (antes no se reintentaba nunca con
        // los mismos filtros).
        timelineIndexFailedKey = null
        // Recargar vuelve a la primera página: ventana al principio
        // y salto en curso cancelado. El índice se precarga en
        // paralelo si estamos en Cronología (o cambió un filtro).
        timelineWindowOffset = 0
        timelineCursorIsTimeline = false
        timelineWindowCache.clear()
        timelineJumpGeneration++
        timelineJumpLoading = false
        preloadTimelineIndex()
        if (::bulkBar.isInitialized) syncBulkButtons()
        loadedOnce = true
        lastLoadFailed = false
        val generation = ++refreshGeneration
        nextCursor = null
        statusView.text = "Buscando el servidor y cargando la galería…"
        retryButton.visibility = View.GONE
        val currentView = view
        val currentFilter = filter
        val currentAlbum = openAlbum
        val query = TimelineQuery(query = searchQuery)
        val currentSearch = searchFiltersFor(currentView, currentFilter)
        val currentSort = effectiveSort(currentView)
        val currentCategory = activityCategory
        thread {
            try {
                // Cada vista con su endpoint; álbumes lista no pagina.
                var page: FilePage? = null
                var albums: List<Album>? = null
                var home: HomeData? = null
                var shares: List<TemporaryShare>? = null
                var activityPage: ActivityPage? = null
                var cleanup: CleanupData? = null
                var similar: List<SimilarGroup> = emptyList()
                var offline: List<OfflineEntry>? = null
                when {
                    currentView == GalleryView.HOME ->
                        home = repository.home { progress ->
                            ui { statusView.text = progress }
                        }
                    currentView == GalleryView.SHARED ->
                        shares = repository.shares()
                    currentView == GalleryView.ACTIVITY ->
                        activityPage = repository.activityPage(
                            currentCategory, null)
                    currentView == GalleryView.CLEANUP -> {
                        cleanup = repository.cleanup()
                        // Servidor viejo sin similares: lista vacía,
                        // la limpieza exacta sigue funcionando.
                        similar = runCatching {
                            repository.similarGroups()
                        }.getOrDefault(emptyList())
                    }
                    currentView == GalleryView.OFFLINE ->
                        // Sin servidor: solo la caché local privada.
                        offline = offlineCache.entries()
                    currentView == GalleryView.ALBUMS &&
                        currentAlbum != null ->
                        page = repository.albumFilesPage(
                            currentAlbum.id, query, null
                        )
                    currentView == GalleryView.ALBUMS ->
                        albums = repository.albums()
                    else ->
                        // Recientes/Cronología/Carpetas/Destacados/
                        // Papelera: búsqueda avanzada del servidor con
                        // orden y cursor estables (1.14.0).
                        page = repository.searchPage(
                            currentSearch, searchQuery, currentSort,
                            trashed = currentView == GalleryView.TRASH,
                            cursor = null
                        ) { progress ->
                            ui { statusView.text = progress }
                        }
                }
                if (currentView == GalleryView.FOLDERS ||
                    currentView == GalleryView.TRASH
                ) {
                    foldersCache = runCatching { repository.folders() }
                        .getOrDefault(foldersCache)
                }
                // Contadores de la barra bulk si el servidor los declara;
                // un fallo aquí nunca rompe la galería ya cargada.
                val summary = if (currentView == GalleryView.TRASH) {
                    runCatching {
                        repository.bulkSummaryIfSupported()
                    }.getOrNull()
                } else {
                    null
                }
                ui {
                    if (generation != refreshGeneration) return@ui
                    loading = false
                    lastLoadFailed = false
                    if (home != null) {
                        homeData = home
                        sharesCache = home.activeShares
                        replaceFiles(emptyList())
                    } else if (shares != null) {
                        sharesCache = shares
                        replaceFiles(emptyList())
                    } else if (activityPage != null) {
                        activityItems = activityPage.items
                        nextCursor = activityPage.nextCursor
                        replaceFiles(emptyList())
                    } else if (cleanup != null) {
                        cleanupData = cleanup
                        similarGroups = similar
                        replaceFiles(emptyList())
                    } else if (offline != null) {
                        offlineEntries = offline
                        adapter.offlineIds =
                            offline.map { it.fileId }.toSet()
                        replaceFiles(emptyList())
                    } else if (albums != null) {
                        albumsCache = albums
                        replaceFiles(emptyList())
                    } else if (page != null) {
                        page.album?.let { openAlbum = it }
                        replaceFiles(page.files)
                        nextCursor = page.nextCursor
                    }
                    renderFolderSection()
                    syncFilterButtons()
                    if (summary != null) {
                        bulkSummary = summary
                        syncBulkBar()
                    }
                    syncBulkButtons()
                    syncToolButtons()
                    statusView.text = when {
                        home != null -> if (home.activeUploads > 0) {
                            "Subiendo ${home.activeUploads} · " +
                                formatBytes(home.uploadedBytes) + " de " +
                                formatBytes(home.expectedBytes)
                        } else {
                            "Sincronizado · ${home.liveFiles} archivos"
                        }
                        shares != null ->
                            if (shares.isEmpty()) {
                                "Sin enlaces temporales. Crea uno desde " +
                                    "un archivo, carpeta o álbum."
                            } else {
                                "${shares.size} enlaces · " +
                                    "${shares.count { it.isActive }} activos"
                            }
                        activityPage != null ->
                            if (activityItems.isEmpty()) {
                                "Sin actividad todavía."
                            } else {
                                "${activityItems.size} eventos" +
                                    if (nextCursor != null) {
                                        " · desplázate para cargar más"
                                    } else {
                                        ""
                                    }
                            }
                        cleanup != null ->
                            "${cleanup.duplicateGroupsCount} grupos " +
                                "duplicados · " +
                                "${similarGroups.size} grupos " +
                                "similares · " +
                                "${cleanup.redundantCopies} copias " +
                                "redundantes (${formatBytes(cleanup.redundantBytes)})"
                        offline != null ->
                            "Sin conexión · ${offline.size} en caché " +
                                "(${formatBytes(OfflineLogic.totalBytes(offline))} " +
                                "de ${formatBytes(settings.offlineLimitBytes)})"
                        else -> statusTextFor(currentView, page, albums)
                    }
                    val loadedIndex = timelineIndex
                    if (loadedIndex != null && timelineIndexActive() &&
                        !loadedIndex.isEmpty
                    ) {
                        statusView.text = "${loadedIndex.total} " +
                            "archivos · arrastra el deslizador " +
                            "para saltar por mes"
                    }
                    applyPendingRestoreScroll()
                    if (pendingRefreshAfterLoad) {
                        pendingRefreshAfterLoad = false
                        refresh()
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "galería", e)
                ui {
                    if (generation != refreshGeneration) return@ui
                    loading = false
                    lastLoadFailed = true
                    replaceFiles(emptyList())
                    statusView.text = "No se pudo cargar la galería. " +
                        UiLogic.friendlyError(e.message) +
                        " Pulsa «Buscar NestStore y reintentar»."
                    retryButton.visibility = View.VISIBLE
                    syncBulkButtons()
                    if (pendingRefreshAfterLoad) {
                        pendingRefreshAfterLoad = false
                        refresh()
                    }
                }
            }
        }
    }

    private fun applyPendingRestoreScroll() {
        val row = pendingRestoreRow ?: return
        pendingRestoreRow = null
        if (!::galleryList.isInitialized || galleryListAdapter.count == 0) {
            return
        }
        galleryList.post {
            if (galleryListAdapter.count > 0) {
                galleryList.setSelectionFromTop(
                    row.coerceAtMost(galleryListAdapter.count - 1),
                    pendingRestoreOffsetPx
                )
            }
        }
    }

    private fun statusTextFor(
        currentView: GalleryView,
        page: FilePage?,
        albums: List<Album>?
    ): String {
        if (albums != null) {
            val visible = visibleAlbums().size
            return when {
                albums.isEmpty() ->
                    "Todavía no hay álbumes. Crea el primero y añade archivos desde la selección o el detalle."
                searchQuery.isNotBlank() && visible == 0 ->
                    "Sin álbumes para «$searchQuery»."
                visible == 1 -> "1 álbum"
                else -> "$visible álbumes"
            }
        }
        val files = page?.files.orEmpty()
        return when {
            files.isEmpty() && currentView == GalleryView.TRASH ->
                "La papelera está vacía. Lo que envíes aquí podrás restaurarlo."
            files.isEmpty() && searchQuery.isNotBlank() ->
                "Sin resultados para «$searchQuery». Prueba con otro nombre."
            files.isEmpty() && currentView == GalleryView.ALBUMS ->
                "Este álbum está vacío. Sube archivos nuevos con «Subir a este álbum» o añade existentes con «Añadir a álbum»."
            files.isEmpty() && currentView == GalleryView.FAVORITES ->
                "Sin destacados todavía. Marca un favorito desde el detalle o la selección."
            files.isEmpty() ->
                "Todavía no hay archivos aquí. Sube el primero con el botón «Subir archivo»."
            else -> "${files.size} archivos" +
                if (page?.nextCursor != null) {
                    " · desplázate para cargar más"
                } else {
                    ""
                }
        }
    }

    /** Álbumes visibles con la búsqueda aplicada en local. */
    private fun visibleAlbums(): List<Album> =
        if (searchQuery.isBlank()) {
            albumsCache
        } else {
            albumsCache.filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.description.contains(
                        searchQuery, ignoreCase = true) ||
                    it.template.label.contains(
                        searchQuery, ignoreCase = true)
            }
        }

    private fun loadNext() {
        val cursor = nextCursor ?: return
        if (loading || timelineJumpLoading) return
        // Inicio/Compartidos/lista de álbumes no paginan.
        if (view == GalleryView.HOME || view == GalleryView.SHARED ||
            view == GalleryView.CLEANUP ||
            view == GalleryView.OFFLINE
        ) {
            return
        }
        if (view == GalleryView.ALBUMS && openAlbum == null) return
        loading = true
        syncBulkButtons()
        val currentView = view
        val currentFilter = filter
        val currentAlbum = openAlbum
        val query = TimelineQuery(query = searchQuery)
        val currentSearch = searchFiltersFor(currentView, currentFilter)
        val currentSort = effectiveSort(currentView)
        val currentCategory = activityCategory
        val jumpGenerationAtStart = timelineJumpGeneration
        val refreshGenerationAtStart = refreshGeneration
        thread {
            try {
                if (currentView == GalleryView.ACTIVITY) {
                    val activityPage = repository.activityPage(
                        currentCategory, cursor)
                    ui {
                        loading = false
                        syncBulkButtons()
                        if (refreshGenerationAtStart !=
                            refreshGeneration || view != currentView
                        ) {
                            if (pendingRefreshAfterLoad) {
                                pendingRefreshAfterLoad = false
                                refresh()
                            }
                            return@ui
                        }
                        val known = activityItems.map { it.id }.toSet()
                        activityItems = activityItems +
                            activityPage.items.filter { it.id !in known }
                        nextCursor = activityPage.nextCursor
                        rebuildGalleryRows(preserveScroll = true)
                        statusView.text = "${activityItems.size} eventos" +
                            if (nextCursor != null) {
                                " · desplázate para cargar más"
                            } else {
                                ""
                            }
                    }
                    return@thread
                }
                val page = when {
                    currentView == GalleryView.ALBUMS &&
                        currentAlbum != null ->
                        repository.albumFilesPage(currentAlbum.id, query, cursor)
                    // Ventana de un salto: su cursor es de timeline
                    // y se sigue paginando por timeline, no por
                    // búsqueda (formatos de cursor distintos).
                    currentView == GalleryView.TIMELINE &&
                        timelineCursorIsTimeline ->
                        repository.timelinePage(
                            currentTimelineQuery(), cursor, limit = 120)
                    else -> repository.searchPage(
                        currentSearch, searchQuery, currentSort,
                        trashed = currentView == GalleryView.TRASH,
                        cursor = cursor
                    )
                }
                ui {
                    loading = false
                    syncBulkButtons()
                    if (refreshGenerationAtStart !=
                        refreshGeneration || view != currentView
                    ) {
                        if (pendingRefreshAfterLoad) {
                            pendingRefreshAfterLoad = false
                            refresh()
                        }
                        return@ui
                    }
                    if (jumpGenerationAtStart !=
                        timelineJumpGeneration
                    ) {
                        // Un salto sustituyó la ventana mientras
                        // esta página llegaba: no mezclarla.
                        return@ui
                    }
                    page.album?.let { openAlbum = it }
                    appendFiles(page.files)
                    nextCursor = page.nextCursor
                    val index = timelineIndex
                    statusView.text = if (index != null &&
                        timelineIndexActive()
                    ) {
                        "${timelineWindowOffset + adapter.count} de " +
                            "${index.total} archivos"
                    } else {
                        "${adapter.count} archivos" +
                            if (page.nextCursor != null) {
                                " · desplázate para cargar más"
                            } else {
                                ""
                            }
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "galería", e)
                ui {
                    loading = false
                    lastLoadFailed = true
                    statusView.text = "No se pudieron cargar más archivos. " +
                        UiLogic.friendlyError(e.message)
                    retryButton.visibility = View.VISIBLE
                }
            }
        }
    }

    // ---- Carpetas ----

    private fun withFolders(action: (List<DriveFolder>) -> Unit) {
        if (foldersCache.isNotEmpty()) {
            action(foldersCache)
            return
        }
        thread {
            val folders = runCatching { repository.folders() }.getOrDefault(emptyList())
            foldersCache = folders
            ui { action(folders) }
        }
    }

    // ---- Lista única desplazable (carpetas + archivos) ----

    private fun replaceFiles(files: List<DriveFile>) {
        adapter.replace(files)
        rebuildGalleryRows(scrollToTop = true)
    }

    private fun appendFiles(files: List<DriveFile>) {
        adapter.append(files)
        rebuildGalleryRows(preserveScroll = true)
    }

    private fun updateFile(file: DriveFile) {
        // Las ventanas cacheadas pueden contener la versión vieja.
        timelineWindowCache.clear()
        adapter.update(file)
        rebuildGalleryRows(preserveScroll = true)
    }

    private fun removeFile(fileId: String) {
        timelineWindowCache.clear()
        adapter.remove(fileId)
        rebuildGalleryRows(preserveScroll = true)
    }

    /**
     * Recompone las filas de la única lista y restaura una posición
     * razonable: arriba al cambiar de carpeta/búsqueda, o la misma
     * primera fila visible al rotar, paginar o actualizar una celda.
     */
    private fun rebuildGalleryRows(
        scrollToTop: Boolean = false,
        preserveScroll: Boolean = false
    ) {
        if (!::galleryList.isInitialized ||
            !::galleryListAdapter.isInitialized
        ) return
        val first = galleryList.firstVisiblePosition
        val offset = galleryList.getChildAt(0)?.top ?: galleryList.paddingTop
        // Con índice, conservar por offset global de archivo: al
        // cambiar densidad/lista las filas cambian de número pero
        // la foto visible sigue siendo la misma.
        val index = timelineIndex
        val preserveOffset = if (preserveScroll && index != null &&
            timelineIndexActive() && galleryListAdapter.count > 0
        ) {
            TimelineScrubberLogic.offsetForRow(
                index, first, timelineRowsColumns)
        } else {
            null
        }
        galleryListAdapter.refresh()
        when {
            scrollToTop -> galleryList.setSelection(0)
            preserveScroll && galleryListAdapter.count > 0 -> {
                val targetRow = if (preserveOffset != null &&
                    index != null
                ) {
                    TimelineScrubberLogic.rowForOffset(
                        index, preserveOffset, timelineColumns())
                } else {
                    first
                }
                galleryList.setSelectionFromTop(
                    targetRow.coerceAtMost(
                        galleryListAdapter.count - 1), offset
                )
            }
        }
    }

    /**
     * Apartado Carpetas visual: tarjetas del árbol del servidor (reflejo
     * de las rutas locales subidas) como filas de la misma lista que los
     * archivos. Las vacías —sin vivos en sí ni en descendientes,
     * papelera incluida— se ocultan por defecto; «Mostrar vacías» las
     * devuelve para renombrar/borrar. Nunca se borra nada del servidor.
     * Sin ScrollView anidado ni altura máxima (v1.12.1).
     */
    private fun renderFolderSection(preserveScroll: Boolean = false) {
        if (!::galleryList.isInitialized) return
        val specific = (filter.folder as? FolderSelection.Specific)?.folder
        val visible = view == GalleryView.FOLDERS &&
            (foldersMode || specific != null) &&
            filter.query.isBlank()
        folderHeaderVisible = visible
        if (!visible) {
            folderHeaderView = null
            visibleFolderChildren = emptyList()
            rebuildGalleryRows(preserveScroll = preserveScroll)
            return
        }
        val theme = activity.theme()
        val parentId = specific?.id
        val children = FolderTree.visibleChildren(
            foldersCache, parentId, showEmptyFolders
        )
        visibleFolderChildren = children
        val hiddenEmpty = if (showEmptyFolders) 0
            else FolderTree.hiddenEmptyCount(foldersCache, parentId)

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        headerRow.addView(activity.label(
            if (specific == null) "Carpetas" else "Subcarpetas",
            16f, bold = true, topMarginDp = 10
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        // Wrap compacto: el MATCH_PARENT por defecto comprimía el
        // título «Carpetas» en estrecho/fuente grande (v1.22.0).
        headerRow.addView(compactButton("＋ Nueva") {
            promptCreateFolder()
        })
        header.addView(headerRow)
        header.addView(activity.caption(
            "Reflejo en el servidor de las rutas locales subidas." +
                if (hiddenEmpty > 0)
                    " $hiddenEmpty vacía${if (hiddenEmpty == 1) "" else "s"} oculta${if (hiddenEmpty == 1) "" else "s"}."
                else ""
        ))
        // Breadcrumb clicable: Todas › Raíz › Pictures › Camera
        header.addView(breadcrumbRow(specific))
        if (specific != null) {
            header.addView(activity.secondaryButton(
                "Compartir carpeta temporal (Wi-Fi)", R.drawable.ic_share
            ) {
                SharingUi.promptShare(
                    activity, repository, ShareTargetType.FOLDER,
                    specific.id, specific.path)
            })
        }
        header.addView(android.widget.Switch(activity).apply {
            text = "Mostrar vacías"
            textSize = 14f
            setTextColor(theme.onSurface)
            minHeight = activity.dp(48)
            isChecked = showEmptyFolders
            contentDescription =
                "Mostrar también carpetas sin archivos para gestionarlas"
            setOnCheckedChangeListener { _, checked ->
                showEmptyFolders = checked
                renderFolderSection()
            }
        })
        when {
            foldersCache.isEmpty() -> header.addView(activity.caption(
                if (loading) "Cargando carpetas…"
                else "Sin carpetas todavía: aparecerán al subir archivos."
            ))
            children.isEmpty() -> header.addView(activity.caption(
                if (hiddenEmpty > 0)
                    "Aquí solo hay carpetas vacías. Activa «Mostrar vacías» para gestionarlas."
                else "Sin subcarpetas con contenido aquí."
            ))
        }
        folderHeaderView = header
        rebuildGalleryRows(preserveScroll = preserveScroll)
    }

    /**
     * Adaptador compuesto de la única superficie desplazable: fila de
     * cabecera de carpetas, filas de tarjetas y filas de celdas de
     * archivo, con reciclaje por tipo. La composición sin topes vive en
     * [GalleryScrollLogic] y está cubierta por tests.
     */
    private inner class GalleryListAdapter : BaseAdapter() {
        private var rows: List<GalleryScrollLogic.Row> = emptyList()

        /** Repinta checks de selección sin recomponer filas. */
        fun notifySelectionChanged() {
            notifyDataSetChanged()
        }

        /** Filas compuestas vigentes (offsets para la ventana). */
        fun rowsSnapshot(): List<GalleryScrollLogic.Row> = rows

        fun refresh() {
            // Una sola lista virtualizada para todas las vistas:
            // meses de timeline, tarjetas de álbum, carpetas+archivos.
            val listLayout = layoutMode == GalleryLayout.LIST
            rows = when {
                view == GalleryView.HOME -> {
                    val home = homeData
                    GalleryScrollLogic.homeRows(
                        recentCount = home?.recentFiles?.size ?: 0,
                        starredCount = home?.starredFiles?.size ?: 0,
                        albumCount = home?.recentAlbums?.size ?: 0,
                        folderCount = home?.recentFolders?.size ?: 0,
                        shareCount = home?.activeShares?.size ?: 0,
                        activityCount = activityItems.size,
                        fileColumns = fileColumns,
                        cardColumns = folderColumns,
                        listLayout = listLayout,
                        starredExpanded = settings.homeStarredExpanded,
                        sharedExpanded = settings.homeSharedExpanded,
                        activityExpanded = settings.homeActivityExpanded
                    )
                }
                view == GalleryView.SHARED ->
                    GalleryScrollLogic.simpleRows(
                        GalleryScrollLogic.RowType.SHARE_CARDS,
                        sharesCache.size
                    )
                view == GalleryView.ACTIVITY ->
                    GalleryScrollLogic.simpleRows(
                        GalleryScrollLogic.RowType.ACTIVITY_ITEMS,
                        activityItems.size
                    )
                view == GalleryView.CLEANUP ->
                    GalleryScrollLogic.moreBRows(cleanupItemCount())
                view == GalleryView.OFFLINE ->
                    GalleryScrollLogic.moreBRows(offlineEntries.size)
                view == GalleryView.TIMELINE &&
                    effectiveSort() == FileSort.TAKEN_DESC &&
                    timelineFiltersCompatible() -> {
                    timelineRowsColumns = timelineColumns()
                    val index = timelineIndex
                    if (index != null && timelineIndexActive()) {
                        // Todo el rango: placeholders donde la
                        // ventana cargada aún no llega.
                        GalleryScrollLogic.timelineIndexRows(
                            index, fileColumns,
                            listLayout = listLayout
                        )
                    } else {
                        GalleryScrollLogic.timelineRows(
                            TimelineLogic.sections(
                                adapter.currentFiles()),
                            fileColumns,
                            listLayout = listLayout
                        )
                    }
                }
                view == GalleryView.ALBUMS && openAlbum != null &&
                    openAlbum!!.sortOrder.groupedByMonth ->
                    GalleryScrollLogic.timelineRows(
                        TimelineLogic.sections(adapter.currentFiles()),
                        fileColumns,
                        showAlbumHeader = true,
                        listLayout = listLayout
                    )
                view == GalleryView.ALBUMS && openAlbum != null ->
                    GalleryScrollLogic.albumFileRows(
                        adapter.count, fileColumns,
                        listLayout = listLayout)
                view == GalleryView.ALBUMS ->
                    GalleryScrollLogic.albumRows(
                        visibleAlbums().size, folderColumns
                    )
                else -> GalleryScrollLogic.rows(
                    showFolderHeader = folderHeaderVisible,
                    folderCount = visibleFolderChildren.size,
                    fileCount = adapter.count,
                    folderColumns = folderColumns,
                    fileColumns = fileColumns,
                    listLayout = listLayout
                )
            }
            notifyDataSetChanged()
            syncTimelineScrubber()
        }

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): GalleryScrollLogic.Row =
            rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int =
            GalleryScrollLogic.RowType.entries.size
        override fun getItemViewType(position: Int): Int =
            rows[position].type.ordinal
        override fun areAllItemsEnabled(): Boolean = false
        override fun isEnabled(position: Int): Boolean = false

        override fun getView(
            position: Int, convertView: View?, parent: ViewGroup
        ): View {
            val row = rows[position]
            return when (row.type) {
                GalleryScrollLogic.RowType.FOLDER_HEADER ->
                    folderHeaderView ?: View(activity)
                GalleryScrollLogic.RowType.FOLDER_CARDS ->
                    folderCardsRow(row, convertView)
                GalleryScrollLogic.RowType.FILE_CELLS ->
                    fileCellsRow(row, convertView)
                GalleryScrollLogic.RowType.SECTION_HEADER ->
                    sectionHeaderRow(row, convertView)
                GalleryScrollLogic.RowType.ALBUM_HEADER ->
                    albumHeaderRow(convertView)
                GalleryScrollLogic.RowType.ALBUM_CARDS ->
                    albumCardsRow(row, convertView)
                GalleryScrollLogic.RowType.EMPTY_STATE ->
                    emptyAlbumsRow(row, convertView)
                GalleryScrollLogic.RowType.HOME_HEADER ->
                    homeHeaderRow(convertView)
                GalleryScrollLogic.RowType.SHARE_CARDS ->
                    shareCardRow(row, convertView)
                GalleryScrollLogic.RowType.ACTIVITY_ITEMS ->
                    activityRow(row, convertView)
                GalleryScrollLogic.RowType.FILE_LIST ->
                    fileListRow(row, convertView)
                GalleryScrollLogic.RowType.MORE_B_HEADER ->
                    moreBHeaderRow(convertView)
                GalleryScrollLogic.RowType.MORE_B_ITEMS ->
                    moreBItemRow(row, convertView)
            }
        }

        private fun folderCardsRow(
            row: GalleryScrollLogic.Row, convertView: View?
        ): View {
            val source = if (row.key == "folders") {
                homeData?.recentFolders.orEmpty()
            } else {
                visibleFolderChildren
            }
            val folders = source.drop(row.start).take(row.count)
            val signature = folders.joinToString("|") {
                "${it.id}:${it.path}:${it.recursiveFileCount}:" +
                    "${it.recursiveSize}:${it.coverFileId}:" +
                    "${it.latestFileAtSec}"
            } + "#$folderColumns"
            val container = (convertView as? LinearLayout)
                ?.takeIf { it.tag == signature }
            if (container != null) return container
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                tag = signature
                folders.forEach { addView(folderCard(it)) }
                repeat(folderColumns - folders.size) {
                    addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, 1, 1f
                        ).apply {
                            marginStart = activity.dp(4)
                            marginEnd = activity.dp(4)
                        }
                    })
                }
            }
        }

        private fun fileCellsRow(
            row: GalleryScrollLogic.Row, convertView: View?
        ): View {
            val spacing = activity.dp(
                Responsive.gallerySpacingDp(activity.responsiveWindow())
            )
            val container = (convertView as? LinearLayout)
                ?.takeIf { it.childCount == fileColumns }
                ?: LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
            // Gutter vertical fino y consistente, también al
            // reciclar la fila (v1.62.0).
            container.setPadding(0, spacing, 0, 0)
            // Celdas recicladas por posición dentro de la fila; las
            // sobrantes quedan invisibles conservando el ancho. En
            // cronología indexada `start` es offset global y la
            // ventana cargada puede no cubrirlo: placeholder.
            val indexRow = GalleryScrollLogic.isIndexRow(row)
            val sourceFiles = when (row.key) {
                "recent" -> homeData?.recentFiles.orEmpty()
                "starred" -> homeData?.starredFiles.orEmpty()
                else -> adapter.currentFiles()
            }
            for (index in 0 until fileColumns) {
                val globalIndex = row.start + index
                val fileIndex = if (indexRow) {
                    globalIndex - timelineWindowOffset
                } else {
                    globalIndex
                }
                val existing = container.getChildAt(index)
                if (fileIndex in sourceFiles.indices) {
                    val file = sourceFiles[fileIndex]
                    val cell = if (row.key == "recent" ||
                        row.key == "starred"
                    ) {
                        homeFileCell(file)
                    } else {
                        adapter.getView(fileIndex, existing, container)
                    }
                    cell.visibility = View.VISIBLE
                    cell.isClickable = true
                    cell.isFocusable = true
                    cell.setOnClickListener { onFileTap(file) }
                    cell.setOnLongClickListener { pressed ->
                        onFileLongPress(file, pressed)
                    }
                    cell.layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        if (index > 0) marginStart = spacing
                    }
                    if (cell !== existing) {
                        if (existing != null) {
                            container.removeViewAt(index)
                        }
                        container.addView(cell, index)
                    }
                } else if (indexRow && index < row.count) {
                    // Placeholder de sección aún sin cargar: mismo
                    // tamaño de celda, sin foto ni acciones.
                    val cell = timelinePlaceholderCell(row, existing)
                    cell.layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        if (index > 0) marginStart = spacing
                    }
                    if (cell !== existing) {
                        if (existing != null) {
                            container.removeViewAt(index)
                        }
                        container.addView(cell, index)
                    }
                } else if (existing != null) {
                    existing.visibility = View.INVISIBLE
                    existing.setOnClickListener(null)
                    existing.setOnLongClickListener(null)
                    existing.layoutParams = LinearLayout.LayoutParams(
                        0, 1, 1f
                    ).apply {
                        if (index > 0) marginStart = spacing
                    }
                } else {
                    container.addView(View(activity).apply {
                        visibility = View.INVISIBLE
                        layoutParams = LinearLayout.LayoutParams(
                            0, 1, 1f
                        ).apply {
                            if (index > 0) marginStart = spacing
                        }
                    }, index)
                }
            }
            return container
        }
    }

    /** Celda placeholder de una sección indexada aún sin cargar. */
    private fun timelinePlaceholderCell(
        row: GalleryScrollLogic.Row,
        convertView: View?
    ): View {
        val theme = activity.theme()
        val existing = (convertView as? TextView)
            ?.takeIf { it.tag == "timeline-placeholder" }
        val cell = existing ?: TextView(activity).apply {
            tag = "timeline-placeholder"
            text = "…"
            textSize = 20f
            gravity = android.view.Gravity.CENTER
            setTextColor(theme.muted)
            // Mismo rectángulo que la foto: sin tarjeta redondeada.
            setBackgroundColor(theme.surfaceVariant)
            minimumHeight = activity.dp(adapter.thumbHeightDp)
        }
        cell.visibility = View.VISIBLE
        cell.isClickable = false
        cell.isFocusable = false
        cell.setOnClickListener(null)
        cell.setOnLongClickListener(null)
        cell.contentDescription = UiKit.tr("Cargando archivos de ${row.label}")
        cell.minimumHeight = activity.dp(adapter.thumbHeightDp)
        return cell
    }

    /** Cabecera de mes de la línea de tiempo («diciembre de 2026»). */
    private fun sectionHeaderRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val homeScaffold = view == GalleryView.HOME &&
            row.key in setOf("starred", "shares", "activity")
        val expanded = when (row.key) {
            "starred" -> settings.homeStarredExpanded
            "shares" -> settings.homeSharedExpanded
            "activity" -> settings.homeActivityExpanded
            else -> true
        }
        val displayLabel = if (GalleryScrollLogic.isIndexRow(row) &&
            row.count > 0
        ) {
            "${row.label} · ${row.count}"
        } else {
            row.label
        }
        val tag = "section-" + row.key + "-" + displayLabel + "-" + expanded
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == tag }
        if (existing != null) return existing
        if (!homeScaffold) {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                this.tag = tag
                addView(activity.label(
                    displayLabel, 17f, bold = true, topMarginDp = 16
                ).apply {
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(activity.dp(2), activity.dp(6), 0,
                        activity.dp(2))
                    contentDescription = "Archivos de ${row.label}"
                })
            }
        }
        val theme = activity.theme()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            this.tag = tag
            minimumHeight = activity.dp(
                GalleryNavigationScaffoldLogic.HEADER_MIN_HEIGHT_DP)
            setPadding(activity.dp(12), activity.dp(6),
                activity.dp(8), activity.dp(6))
            background = activity.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(10) }
            contentDescription =
                GalleryNavigationScaffoldLogic.accessibilityLabel(
                    row.label.substringBefore(" ·"),
                    row.label.substringAfter(" ·", "sin elementos"),
                    expanded)
            addView(activity.label(
                row.label, 16f, bold = true, topMarginDp = 0).apply {
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(activity).apply {
                text = GalleryNavigationScaffoldLogic.chevron(expanded)
                textSize = 22f
                gravity = android.view.Gravity.CENTER
                setTextColor(theme.muted)
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(
                        GalleryNavigationScaffoldLogic.CHEVRON_WIDTH_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            setOnClickListener { toggleHomeSection(row.key) }
        }
    }

    private fun toggleHomeSection(key: String) {
        when (key) {
            "starred" -> settings.homeStarredExpanded =
                GalleryNavigationScaffoldLogic.toggled(
                    settings.homeStarredExpanded)
            "shares" -> settings.homeSharedExpanded =
                GalleryNavigationScaffoldLogic.toggled(
                    settings.homeSharedExpanded)
            "activity" -> {
                settings.homeActivityExpanded =
                    GalleryNavigationScaffoldLogic.toggled(
                        settings.homeActivityExpanded)
                if (settings.homeActivityExpanded &&
                    activityItems.isEmpty()) {
                    thread {
                        val page = runCatching {
                            repository.activityPage(null, null)
                        }.getOrNull()
                        ui {
                            if (page != null) {
                                activityItems = page.items
                                rebuildGalleryRows(preserveScroll = true)
                            }
                        }
                    }
                }
            }
            else -> return
        }
        rebuildGalleryRows(preserveScroll = true)
    }

    /**
     * Cabecera de álbumes: en lista, crear; en álbum abierto, cabecera
     * tematizada (plantilla/acento/portada/descripción/orden) sin
     * cambiar el resto de la app. Se reconstruye por firma para no
     * arrastrar estado al reciclar.
     */
    private fun albumHeaderRow(convertView: View?): View {
        val album = openAlbum
        val signature = if (album == null) {
            "albums-list"
        } else {
            "album:" + AlbumThemeLogic.signature(album) + ":" +
                album.tags.joinToString(",") { it.name } + ":" + album.commentCount
        }
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = signature
        }
        if (album == null) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(activity.label(
                "Álbumes", 16f, bold = true, topMarginDp = 10
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            row.addView(compactButton("＋ Nuevo álbum") {
                promptCreateAlbum()
            })
            header.addView(row)
            header.addView(activity.caption(
                "Colecciones lógicas con plantilla, acento, portada " +
                    "y orden propios: borrar un álbum no borra sus " +
                    "archivos. Al crear uno se abre para subirle " +
                    "archivos; dentro, «Subir a este álbum» sube " +
                    "archivos nuevos y «Añadir a álbum» añade los " +
                    "que ya están en el Drive. Pulsación larga para " +
                    "editar, compartir o borrar."
            ))
            return header
        }

        header.addView(activity.secondaryButton(
            "Volver a álbumes", R.drawable.ic_back
        ) { closeAlbum() })
        header.addView(albumThemedHeader(album))
        // Subir archivos NUEVOS a este álbum: SAF directo (v1.47.2),
        // carpeta opcional después; al subir se añaden aquí.
        // «Añadir a álbum» (selección/detalle) es para archivos que
        // ya están en el Drive.
        header.addView(activity.primaryButton(
            "Subir a este álbum", R.drawable.ic_upload
        ) { onUploadClick(album) }.apply {
            contentDescription =
                "Subir archivos nuevos al álbum ${album.name}"
        })
        header.addView(activity.caption(
            "«Subir a este álbum» sube archivos nuevos desde el " +
                "teléfono. Para archivos que ya están en el Drive " +
                "usa «Añadir a álbum» desde la selección múltiple " +
                "o el detalle."
        ))
        val share = activity.secondaryButton(
            "Compartir temporal", R.drawable.ic_share) {
            SharingUi.promptShare(
                activity, repository, ShareTargetType.ALBUM,
                album.id, album.name)
        }
        val edit = activity.secondaryButton("Editar álbum") {
            promptEditAlbum(album)
        }
        val delete = activity.dangerButton("Borrar álbum") {
            confirmDeleteAlbum(album)
        }
        header.addView(activity.actionRow(listOf(share, edit, delete)))
        if (album.tags.isNotEmpty()) {
            header.addView(activity.caption(
                "Etiquetas: " +
                    album.tags.joinToString(", ") { "#${it.name}" }))
        }
        header.addView(activity.actionRow(listOf(
            activity.secondaryButton("Etiquetas del álbum") {
                MoreDriveBUi.promptAddTags(
                    activity, "Etiquetas de «${album.name}»"
                ) { tags ->
                    thread {
                        runCatching {
                            repository.addTags("album", album.id, tags)
                        }.onSuccess { updated ->
                            ui {
                                openAlbum = album.copy(tags = updated)
                                toast("Etiquetas guardadas.")
                                refresh()
                            }
                        }.onFailure {
                            ui { toast(UiLogic.friendlyError(it.message)) }
                        }
                    }
                }
            },
            activity.secondaryButton(
                "Comentarios (${album.commentCount})"
            ) {
                MoreDriveBUi.showComments(
                    activity, repository, "album", album.id,
                    album.name, ::toast) { refresh() }
            }
        )))
        return header
    }

    /**
     * Cabecera visual del álbum según plantilla: Viaje/Familia con
     * portada alta sobre contenedor de acento, Trabajo compacta sin
     * foto y Minimal neutra. Colores de la paleta de acento en el
     * modo actual (AA en claro/oscuro), no de la paleta global.
     */
    private fun albumThemedHeader(album: Album): LinearLayout {
        val accent = AlbumEditorUi.accentTheme(activity, album)
        val filled = album.template == AlbumTemplate.VIAJE ||
            album.template == AlbumTemplate.FAMILIA
        val fill = if (filled) accent.primaryContainer else accent.surface
        val onFill = if (filled) accent.onPrimaryContainer
            else accent.onSurface
        val mutedOnFill = if (filled) accent.onPrimaryContainer
            else accent.muted
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.rounded(
                fill, UiKit.Tokens.RADIUS_CARD,
                if (filled) null else accent.outline)
            elevation = activity.dp(UiKit.Tokens.ELEVATION_CARD).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(10) }
            contentDescription = "Álbum ${album.name}. " +
                AlbumThemeLogic.themeLabel(album) + ". " +
                if (album.description.isNotBlank()) {
                    album.description + " "
                } else {
                    ""
                } + "${album.fileCount} archivos."
        }
        // Franja de acento: identifica el álbum sin teñir toda la app.
        card.addView(View(activity).apply {
            setBackgroundColor(accent.primary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(6))
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val coverHeight = when (album.template) {
            AlbumTemplate.VIAJE -> 144
            AlbumTemplate.FAMILIA -> 112
            AlbumTemplate.TRABAJO -> 0
            AlbumTemplate.MINIMAL -> 72
        }
        if (coverHeight > 0) {
            card.addView(albumCoverView(album, accent, coverHeight))
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(12),
                activity.dp(16), activity.dp(16))
        }
        texts.addView(activity.label(
            AlbumThemeLogic.themeLabel(album), 13f, bold = true,
            topMarginDp = 0
        ).apply { setTextColor(accent.primaryText) })
        texts.addView(activity.label(
            album.name, 22f, bold = true, topMarginDp = 4
        ).apply {
            setTextColor(onFill)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (album.description.isNotBlank()) {
            texts.addView(activity.caption(
                album.description, topMarginDp = 6
            ).apply {
                setTextColor(onFill)
                textSize = 15f
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        texts.addView(activity.caption(
            "${album.fileCount} archivos · " +
                formatBytes(album.totalSize) +
                (album.latestAtSec?.let {
                    " · último ${formatDate(it)}"
                } ?: "") +
                " · portada " +
                if (album.coverIsChosen) "elegida" else "automática",
            topMarginDp = 6
        ).apply { setTextColor(mutedOnFill) })
        if (album.fileCount == 0L) {
            texts.addView(activity.caption(
                "Este álbum está vacío. Pulsa «Subir a este álbum» " +
                    "para subir archivos nuevos, o añade archivos " +
                    "que ya están en el Drive desde la selección " +
                    "múltiple («Añadir a álbum»); después podrás " +
                    "elegir su portada al editarlo.",
                topMarginDp = 8
            ).apply { setTextColor(onFill) })
        }
        card.addView(texts)
        return card
    }

    /** Portada autenticada del álbum o marcador con su acento. */
    private fun albumCoverView(
        album: Album,
        accent: UiKit.Theme,
        heightDp: Int
    ): ImageView {
        val cover = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.dp(heightDp))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(accent.surfaceVariant)
            setImageResource(R.drawable.ic_gallery)
            imageTintList =
                android.content.res.ColorStateList.valueOf(
                    accent.primaryText)
            contentDescription = null
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val coverId = album.coverFileId
        if (coverId != null && album.fileCount > 0) {
            val coverFile = DriveFile(
                id = coverId, name = album.name, folder = "",
                folderId = null, mime = "image/*", size = 0,
                sha256 = "", status = "stored", favorite = false,
                hasThumbnail = true, hasPreview = false,
                createdAtSec = album.latestAtSec ?: 0,
                updatedAtSec = album.latestAtSec ?: 0,
                backedUpAtSec = null, deletedAtSec = null
            )
            imageLoader.load(
                cover, coverFile, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = R.drawable.ic_gallery
            ) {
                cover.imageTintList =
                    android.content.res.ColorStateList.valueOf(
                        accent.primaryText)
            }
            cover.imageTintList = null
        }
        return cover
    }

    private fun albumCardsRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val source = if (row.key == "albums") {
            homeData?.recentAlbums.orEmpty()
        } else {
            visibleAlbums()
        }
        val albums = source.drop(row.start).take(row.count)
        val signature = albums.joinToString("|") {
            AlbumThemeLogic.signature(it)
        } + "#$folderColumns"
        val container = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (container != null) return container
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = signature
            albums.forEach { addView(albumCard(it)) }
            repeat(folderColumns - albums.size) {
                addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                        marginStart = activity.dp(4)
                        marginEnd = activity.dp(4)
                    }
                })
            }
        }
    }

    /** Estado vacío según vista (álbumes/compartidos/actividad). */
    private fun emptyAlbumsRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val tag = "empty-" + view.name + "-" + row.key
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == tag }
        if (existing != null) return existing
        val card = activity.card(topMarginDp = 12)
        card.tag = tag
        when (view) {
            GalleryView.SHARED -> {
                card.addView(activity.label(
                    "Sin enlaces temporales", 16f, bold = true,
                    topMarginDp = 0
                ))
                card.addView(activity.caption(
                    "Crea uno desde el detalle de un archivo, una " +
                        "carpeta o un álbum. Solo funciona en la " +
                        "misma Wi-Fi y caduca solo."
                ))
            }
            GalleryView.ACTIVITY -> {
                card.addView(activity.label(
                    "Sin actividad todavía", 16f, bold = true,
                    topMarginDp = 0
                ))
                card.addView(activity.caption(
                    "Aquí verás subidas, papelera, álbumes y " +
                        "compartidos recientes."
                ))
            }
            GalleryView.HOME -> {
                val text = when (row.key) {
                    "recent" -> "Sin archivos recientes todavía."
                    "starred" -> "Sin destacados todavía."
                    "shares" -> "Sin enlaces compartidos activos."
                    "activity" -> "Sin actividad reciente."
                    else -> "Sin elementos."
                }
                card.addView(activity.caption(text))
            }
            else -> {
                card.addView(activity.label(
                    "Sin álbumes todavía", 16f, bold = true,
                    topMarginDp = 0
                ))
                card.addView(activity.caption(
                    "Crea un álbum Viaje, Familia, Trabajo o " +
                        "Minimal, con su acento y orden, y añade " +
                        "archivos desde la línea de tiempo " +
                        "(pulsación larga para seleccionar) o desde " +
                        "el detalle de cada archivo."
                ))
                card.addView(activity.primaryButton("Crear álbum") {
                    promptCreateAlbum()
                })
            }
        }
        return card
    }

    /** Celda de Inicio (recientes/destacados) reutilizando el adaptador. */
    private val homeCellAdapter by lazy {
        GalleryAdapter(activity, imageLoader)
    }

    private fun homeFileCell(file: DriveFile): View {
        // La vista creada queda ligada a este archivo; reutilizar el
        // adaptador de una celda evita crear uno por tarjeta.
        homeCellAdapter.replace(listOf(file))
        homeCellAdapter.selectedIds = selection.selectedIds.toSet()
        homeCellAdapter.setCellMetrics(
            adapter.cellWidthDp, adapter.thumbHeightDp)
        homeCellAdapter.offlineIds =
            offlineEntries.map { it.fileId }.toSet()
        return homeCellAdapter.getView(0, null, galleryList)
    }

    // ---- Más Drive 3B: Limpieza y Sin conexión (v1.20.0) ----

    private fun cleanupItemCount(): Int {
        val data = cleanupData ?: return 0
        // 4 cabeceras: exactos, similares, grandes, papelera antigua.
        return 4 + data.groups.size + similarGroups.size +
            data.largeFiles.size + data.oldTrash.size
    }

    private fun moreBHeaderRow(convertView: View?): View {
        val signature = "moreb-header-" + view.name + "-" +
            (cleanupData?.duplicateGroupsCount ?: -1) + "-" +
            offlineEntries.size + "-" + settings.offlineEnabled +
            "-" + settings.offlineLimitBytes
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val card = activity.card(topMarginDp = 12)
        card.tag = signature
        if (view == GalleryView.CLEANUP) {
            val data = cleanupData
            card.addView(activity.label(
                "Limpieza segura", 17f, bold = true, topMarginDp = 0))
            card.addView(activity.caption(
                "Duplicados por contenido (SHA-256), archivos grandes " +
                    "y papelera antigua. Solo papelera lógica o " +
                    "restaurar, con previsualización exacta: aquí " +
                    "nunca se purga ni hay auto-purga."))
            if (data != null) {
                card.addView(activity.label(
                    "${data.duplicateGroupsCount} grupos duplicados · " +
                        "${data.redundantCopies} copias redundantes " +
                        "(${formatBytes(data.redundantBytes)} lógicos)\n" +
                        "Papelera de más de " +
                        "${data.trashOlderThanDays} días: " +
                        "${data.oldTrashFiles} archivos " +
                        "(${formatBytes(data.oldTrashBytes)})",
                    14f, topMarginDp = 8))
            }
        } else {
            val bytes = OfflineLogic.totalBytes(offlineEntries)
            card.addView(activity.label(
                "Sin conexión", 17f, bold = true, topMarginDp = 0))
            card.addView(activity.caption(
                "Indicador offline: esto es la caché local privada " +
                    "de favoritos/recientes, disponible sin el " +
                    "servidor. No es copia de seguridad y vaciarla " +
                    "no borra originales."))
            card.addView(activity.label(
                if (settings.offlineEnabled) {
                    "${offlineEntries.size} archivos · " +
                        "${formatBytes(bytes)} de " +
                        formatBytes(settings.offlineLimitBytes) +
                        " · solo Wi-Fi"
                } else {
                    "Caché desactivada. Actívala en Ajustes → " +
                        "Caché offline."
                },
                14f, topMarginDp = 8))
            if (settings.offlineEnabled) {
                card.addView(activity.secondaryButton(
                    "Actualizar caché ahora (Wi-Fi)"
                ) { syncOfflineCache() })
                card.addView(activity.secondaryButton("Vaciar caché") {
                    confirm(
                        "Vaciar caché offline",
                        "Se borrará solo la caché local de este " +
                            "teléfono (${formatBytes(bytes)}). " +
                            "Los originales de NestStore no se tocan."
                    ) {
                        thread {
                            val removed = offlineCache.clear()
                            ui {
                                toast("Caché vaciada: $removed archivos.")
                                refresh()
                            }
                        }
                    }
                })
            }
        }
        return card
    }

    private fun syncOfflineCache() {
        toast("Actualizando caché offline por Wi-Fi…")
        thread {
            try {
                val summary = offlineCache.sync(
                    activity, repository, settings.offlineLimitBytes
                ) { message -> ui { statusView.text = message } }
                settings.offlineLastSyncMs = System.currentTimeMillis()
                ui {
                    toast(
                        "Caché offline: ${summary.entries} archivos, " +
                            formatBytes(summary.bytes) + ".")
                    refresh()
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "caché offline", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
            }
        }
    }

    private fun moreBItemRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        // Sin reciclaje por firma: las filas llevan botones con
        // acciones concretas; se reconstruyen (listas acotadas).
        return if (view == GalleryView.OFFLINE) {
            offlineEntryCard(offlineEntries[row.start])
        } else {
            cleanupItemCard(row.start)
        }
    }

    private fun cleanupItemCard(index: Int): View {
        val data = cleanupData ?: return View(activity)
        val groupEnd = 1 + data.groups.size
        val similarHeader = groupEnd
        val similarEnd = similarHeader + 1 + similarGroups.size
        val largeHeader = similarEnd
        val largeEnd = largeHeader + 1 + data.largeFiles.size
        return when {
            index == 0 -> sectionCard(
                "Duplicados (mismo contenido)",
                if (data.groups.isEmpty()) {
                    "Sin duplicados vivos."
                } else {
                    "Abre «Comparar copias» para ver cada foto " +
                        "lado a lado, elegir cuál conservar " +
                        "(favorito, álbumes, carpeta principal, " +
                        "más antigua) y mover las repetidas a la " +
                        "papelera lógica con confirmación exacta."
                })
            index in 1 until groupEnd ->
                duplicateGroupCard(data.groups[index - 1])
            index == similarHeader -> sectionCard(
                "Similares (ráfagas y casi-duplicados)",
                if (similarGroups.isEmpty()) {
                    "Sin grupos similares. Activa «Similares» en " +
                        "Ajustes → Análisis local (opt-in) o calcula " +
                        "los hashes en el servidor desde ahí."
                } else {
                    "Fotos parecidas con contenido distinto " +
                        "(hash perceptual, umbral conservador). " +
                        "Compara antes de decidir: la papelera es " +
                        "lógica y siempre queda la que conserves."
                })
            index in similarHeader + 1 until similarEnd ->
                similarGroupCard(
                    similarGroups[index - similarHeader - 1])
            index == largeHeader -> sectionCard(
                "Archivos grandes",
                "Los mayores del Drive. Enviar a la papelera es " +
                    "lógico y reversible.")
            index in largeHeader + 1 until largeEnd ->
                largeFileCard(data.largeFiles[index - largeHeader - 1])
            index == largeEnd -> sectionCard(
                "Papelera antigua (>${data.trashOlderThanDays} días)",
                "Restaurar devuelve el archivo a su carpeta. " +
                    "Vaciar definitivamente sigue en Papelera, " +
                    "con su confirmación reforzada.")
            else -> oldTrashCard(
                data.oldTrash[index - largeEnd - 1])
        }
    }

    private fun sectionCard(title: String, body: String): View {
        val card = activity.card(topMarginDp = 12)
        card.addView(activity.label(title, 16f, bold = true,
            topMarginDp = 0))
        card.addView(activity.caption(body))
        return card
    }

    /**
     * Tarjeta de grupo duplicado exacto (v1.23.0): miniaturas de
     * cada copia y entrada a la comparación visual. Ya no hay
     * envío directo a papelera desde aquí: primero se compara
     * foto a foto y se elige qué conservar.
     */
    private fun duplicateGroupCard(group: DuplicateGroup): View {
        val card = activity.card(topMarginDp = 10)
        card.addView(activity.label(
            "${group.copies} copias · ${formatBytes(group.size)} " +
                "cada una",
            15f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(
            "Mismo contenido exacto · SHA-256: " +
                "${DetailLogic.shortHash(group.sha256)} · " +
                "redundante lógico: " +
                formatBytes(group.redundantBytes)))
        val thumbs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (file in group.files.take(6)) {
            val image = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(72), activity.dp(72)
                ).apply {
                    topMargin = activity.dp(8)
                    marginEnd = activity.dp(8)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = activity.rounded(
                    activity.theme().surfaceVariant, 12,
                    activity.theme().outline)
                contentDescription =
                    "Copia ${file.name} en " +
                        UiLogic.breadcrumb(file.folder)
            }
            when {
                file.isImage || file.hasPreview ->
                    imageLoader.load(
                        image, file,
                        DriveClient.ImageKind.THUMBNAIL,
                        placeholderRes =
                            android.R.drawable.ic_menu_gallery)
                file.hasThumbnail ->
                    imageLoader.load(
                        image, file,
                        DriveClient.ImageKind.THUMBNAIL,
                        placeholderRes =
                            android.R.drawable.ic_menu_gallery)
                else -> image.setImageResource(
                    android.R.drawable.ic_menu_save)
            }
            thumbs.addView(image)
        }
        card.addView(android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(thumbs)
        })
        for (file in group.files) {
            card.addView(activity.label(
                "${file.name} · " +
                    UiLogic.breadcrumb(file.folder) +
                    if (file.favorite) " · favorito ★" else "",
                14f, topMarginDp = 6))
        }
        card.addView(activity.primaryButton(
            "Comparar copias") {
            showDuplicateCompare(group)
        }.apply {
            contentDescription =
                "Comparar las ${group.copies} copias foto a foto " +
                    "antes de mover repetidas a la papelera"
        })
        return card
    }

    /** Tarjeta de grupo similar: reutiliza miniaturas/comparación. */
    private fun similarGroupCard(group: SimilarGroup): View {
        val card = activity.card(topMarginDp = 10)
        card.addView(activity.label(
            "${group.files.size} fotos similares · distancia " +
                "máx. a la recomendada ${group.maxDistance}/64",
            15f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(
            "Contenidos distintos parecidos (no exactos) · " +
                "redundante lógico si conservas una: " +
                formatBytes(group.redundantBytes)))
        val thumbs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (file in group.files.take(6)) {
            val image = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(72), activity.dp(72)
                ).apply {
                    topMargin = activity.dp(8)
                    marginEnd = activity.dp(8)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = activity.rounded(
                    activity.theme().surfaceVariant, 12,
                    activity.theme().outline)
                contentDescription =
                    "Foto similar ${file.name} en " +
                        UiLogic.breadcrumb(file.folder)
            }
            imageLoader.load(
                image, file, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = android.R.drawable.ic_menu_gallery)
            thumbs.addView(image)
        }
        card.addView(android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(thumbs)
        })
        for (file in group.files) {
            val distance = group.distances[file.id] ?: 0
            val exact = group.exactCopies[file.id] ?: 1
            card.addView(activity.label(
                "${file.name} · ${formatBytes(file.size)} · " +
                    UiLogic.breadcrumb(file.folder) +
                    if (file.id == group.keeperFileId) {
                        " · recomendada conservar"
                    } else {
                        " · distancia $distance"
                    } +
                    if (exact > 1) " · $exact copias exactas" else "",
                14f, topMarginDp = 6))
        }
        card.addView(activity.primaryButton(
            "Comparar similares") {
            showDuplicateCompare(
                group.toDuplicateGroup(), similar = true,
                similarMaxDistance = group.maxDistance)
        }.apply {
            contentDescription =
                "Comparar las ${group.files.size} fotos similares " +
                    "antes de mover ninguna a la papelera"
        })
        return card
    }

    /** Abre la comparación visual en el contenedor de detalle. */
    private fun showDuplicateCompare(
        group: DuplicateGroup, similar: Boolean = false,
        similarMaxDistance: Long = 0
    ) {
        val screen = DuplicateCompareScreen(
            activity, repository, imageLoader, group,
            onBack = { hideDetail() },
            onTrashed = {
                hideDetail()
                refresh()
            },
            toast = { toast(it) },
            similar = similar,
            similarMaxDistance = similarMaxDistance)
        duplicateCompare = screen
        detailFile = null
        renderDuplicateCompare()
        detailContainer.visibility = View.VISIBLE
        listContainer.visibility = View.GONE
        syncUploadFab(animated = false)
        detailContainer.scrollTo(0, 0)
        screen.start { renderDuplicateCompare() }
    }

    /** Reconstruye la comparación conservando selección/referencia. */
    private fun renderDuplicateCompare() {
        val screen = duplicateCompare ?: return
        detailContainer.removeAllViews()
        detailContainer.addView(
            screen.build { renderDuplicateCompare() })
    }

    private fun largeFileCard(file: DriveFile): View {
        val card = activity.card(topMarginDp = 10)
        card.addView(activity.label(
            "${file.name} · ${formatBytes(file.size)}",
            15f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(
            "${file.typeLabel} · ${UiLogic.breadcrumb(file.folder)}" +
                if (file.favorite) " · favorito" else ""))
        card.addView(activity.secondaryButton("Ver detalle") {
            showDetail(file)
        })
        card.addView(activity.secondaryButton(
            "Enviar a la papelera…"
        ) {
            confirm(
                "Enviar a la papelera",
                "«${file.name}» (${formatBytes(file.size)}) irá a " +
                    "la papelera lógica. Podrás restaurarlo."
            ) {
                runCleanupAction(
                    "trash_files", listOf(file.id),
                    "Enviado a la papelera")
            }
        })
        return card
    }

    private fun oldTrashCard(file: DriveFile): View {
        val card = activity.card(topMarginDp = 10)
        card.addView(activity.label(
            "${file.name} · ${formatBytes(file.size)}",
            15f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(
            "En papelera desde " +
                formatDate(file.deletedAtSec ?: 0) + " · " +
                UiLogic.breadcrumb(file.folder)))
        card.addView(activity.secondaryButton("Restaurar") {
            runCleanupAction(
                "restore_files", listOf(file.id), "Restaurado")
        })
        return card
    }

    private fun runCleanupAction(
        action: String, ids: List<String>, success: String
    ) {
        thread {
            try {
                val result = repository.cleanupAction(action, ids)
                ui {
                    toast("$success: ${result.affected}")
                    refresh()
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "limpieza", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
            }
        }
    }

    private fun offlineEntryCard(entry: OfflineEntry): View {
        val card = activity.card(topMarginDp = 10)
        card.addView(activity.label(
            entry.name + if (entry.favorite) " · favorito" else "",
            15f, bold = true, topMarginDp = 0))
        val kinds = entry.blobs.keys.mapNotNull { wire ->
            OfflineKind.entries.firstOrNull { it.wire == wire }?.label
        }.joinToString(", ")
        card.addView(activity.caption(
            "Sin conexión · ${formatBytes(entry.cachedBytes)} en " +
                "caché ($kinds) · original " +
                formatBytes(entry.size)))
        val best = runCatching { offlineCache.bestBlob(entry) }
            .getOrNull()
        if (best != null && entry.mime.startsWith("image/")) {
            val image = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    activity.dp(180)
                ).apply { topMargin = activity.dp(8) }
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = entry.name
            }
            runCatching {
                image.setImageBitmap(
                    android.graphics.BitmapFactory.decodeFile(
                        best.second.absolutePath))
            }
            card.addView(image)
        }
        if (best != null) {
            card.addView(activity.secondaryButton(
                "Abrir desde caché (offline)"
            ) { openOfflineEntry(entry, best.second) })
        } else {
            card.addView(activity.caption(
                "Blob no verificado o ausente: actualiza la caché " +
                    "por Wi-Fi."))
        }
        return card
    }

    private fun openOfflineEntry(entry: OfflineEntry, blob: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.fileprovider", blob)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, entry.mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(
                Intent.createChooser(intent, "Abrir ${entry.name}"))
        }.onFailure {
            toast("No se pudo abrir desde la caché: ${it.message}")
        }
    }

    private fun promptSort() {
        MoreDriveUi.promptSort(activity, effectiveSort()) { chosen ->
            settings.gallerySortOrNull = chosen
            syncToolButtons()
            if (view != GalleryView.ALBUMS || openAlbum == null) {
                refresh()
            } else {
                toast("El álbum conserva su orden guardado.")
            }
        }
    }

    private fun promptAdvancedFilters() {
        thread {
            val folders = runCatching { repository.folders() }
                .getOrDefault(foldersCache)
            val albums = runCatching { repository.albums() }
                .getOrDefault(albumsCache)
            val tags = runCatching { repository.allTags() }
                .getOrDefault(emptyList())
            foldersCache = folders
            albumsCache = albums
            ui {
                MoreDriveUi.promptFilters(
                    activity, advanced, folders, albums, tags
                ) { chosen ->
                    advanced = chosen
                    if (chosen.isActive && view in setOf(
                            GalleryView.HOME, GalleryView.SHARED,
                            GalleryView.ACTIVITY, GalleryView.CLEANUP,
                            GalleryView.OFFLINE)
                    ) {
                        view = GalleryView.RECENT
                        syncFilterButtons()
                    }
                    syncToolButtons()
                    refresh()
                }
            }
        }
    }

    /** Cabecera de Inicio/Compartidos/Actividad con estado y accesos. */
    private fun homeHeaderRow(convertView: View?): View {
        val signature = "home-header-" + view.name + "-" +
            (homeData?.liveFiles ?: -1) + "-" +
            (homeData?.favoriteFiles ?: -1) + "-" +
            (homeData?.trashedFiles ?: -1) + "-" +
            (homeData?.activeUploads ?: -1) + "-" +
            (homeData?.uploadedBytes ?: -1) + "-" +
            (homeData?.expectedBytes ?: -1) + "-" +
            (activityCategory ?: "all") + "-" + sharesCache.size
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val card = activity.card(topMarginDp = 12)
        card.tag = signature
        when (view) {
            GalleryView.SHARED -> {
                card.addView(activity.label(
                    "Compartidos", 17f, bold = true, topMarginDp = 0))
                card.addView(activity.caption(
                    "Enlaces temporales solo para la misma Wi-Fi. " +
                        "El enlace y el QR solo se muestran al " +
                        "crearlo: aquí puedes ver su estado y " +
                        "revocarlo."
                ))
            }
            GalleryView.ACTIVITY -> {
                card.addView(activity.label(
                    "Actividad", 17f, bold = true, topMarginDp = 0))
                card.addView(activity.caption(
                    "Historial reciente sin secretos: subidas, " +
                        "papelera, álbumes, compartidos y cambios."
                ))
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, activity.dp(6), activity.dp(4), 0)
                }
                for ((category, label) in ActivityLogic.CATEGORIES) {
                    row.addView(activity.chip(
                        label, activityCategory == category
                    ) {
                        activityCategory = category
                        refresh()
                    })
                }
                card.addView(
                    android.widget.HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        isHorizontalFadingEdgeEnabled = false
                        setFadingEdgeLength(0)
                        overScrollMode = View.OVER_SCROLL_NEVER
                        addView(row)
                    }
                )
            }
            else -> {
                val home = homeData
                if (home == null) {
                    card.addView(activity.caption("Cargando…"))
                } else {
                    val uploadText = when {
                        home.activeUploads > 0 ->
                            "Subiendo ${home.activeUploads} · " +
                                formatBytes(home.uploadedBytes) +
                                "/" + formatBytes(home.expectedBytes)
                        home.lastUploadAtSec != null ->
                            "Última subida " +
                                formatDate(home.lastUploadAtSec)
                        else -> "Sin subidas todavía"
                    }
                    card.addView(activity.label(
                        "${home.liveFiles} archivos · $uploadText",
                        14f, bold = true, topMarginDp = 0
                    ).apply {
                        setSingleLine(true)
                        ellipsize =
                            android.text.TextUtils.TruncateAt.END
                    })
                }
            }
        }
        return card
    }

    private fun shareCardRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val share = sharesCache.getOrNull(row.start)
            ?: return View(activity)
        val signature = "share-" + share.id + "-" + share.status +
            "-" + share.downloadCount
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val card = activity.card(topMarginDp = 10)
        card.tag = signature
        card.addView(activity.label(
            share.targetName, 16f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(
            share.targetType.label + " · " +
                ShareLogic.statusLabel(share.status) + " · " +
                ShareLogic.expiryText(
                    share, System.currentTimeMillis() / 1000) +
                " · " + ShareLogic.downloadsText(share)
        ))
        if (share.isActive) {
            card.addView(activity.dangerButton("Revocar enlace") {
                confirm(
                    "Revocar enlace",
                    "«${share.targetName}» dejará de poder " +
                        "descargarse con este enlace."
                ) {
                    runAction("Enlace revocado.") {
                        repository.revokeShare(share)
                        ui { refresh() }
                    }
                }
            })
        }
        return card
    }

    private fun activityRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val item = activityItems.getOrNull(row.start)
            ?: return View(activity)
        val signature = "activity-" + item.id
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val card = activity.card(topMarginDp = 8)
        card.tag = signature
        card.addView(activity.label(
            item.label, 15f, bold = true, topMarginDp = 0))
        card.addView(activity.caption(formatDate(item.createdAtSec)))
        return card
    }

    /** Fila de vista lista: miniatura + nombre + metadatos. */
    private fun fileListRow(
        row: GalleryScrollLogic.Row, convertView: View?
    ): View {
        val sourceFiles = when (row.key) {
            "recent" -> homeData?.recentFiles.orEmpty()
            "starred" -> homeData?.starredFiles.orEmpty()
            else -> adapter.currentFiles()
        }
        val localIndex = if (GalleryScrollLogic.isIndexRow(row)) {
            row.start - timelineWindowOffset
        } else {
            row.start
        }
        val file = sourceFiles.getOrNull(localIndex)
        if (file == null) {
            if (!GalleryScrollLogic.isIndexRow(row)) {
                return View(activity)
            }
            // Fila placeholder en vista lista, misma altura útil.
            val theme = activity.theme()
            return TextView(activity).apply {
                tag = "timeline-placeholder-list"
                text = "Cargando… ${row.label}"
                textSize = 14f
                setTextColor(theme.muted)
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = activity.rounded(
                    theme.surfaceVariant, UiKit.Tokens.RADIUS_CARD)
                setPadding(activity.dp(12), activity.dp(8),
                    activity.dp(12), activity.dp(8))
                minimumHeight = activity.dp(72)
                layoutParams = android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                contentDescription =
                    "Cargando archivos de ${row.label}"
            }
        }
        val selected = selection.isSelected(file.id)
        val signature = "list-" + file.id + "-" + selected + "-" +
            file.favorite + "-" + file.name
        val existing = (convertView as? LinearLayout)
            ?.takeIf { it.tag == signature }
        if (existing != null) return existing
        val theme = activity.theme()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            tag = signature
            background = activity.rounded(
                if (selected) theme.primaryContainer else theme.surface,
                UiKit.Tokens.RADIUS_CARD,
                if (selected) theme.primaryText else theme.outline
            )
            setPadding(activity.dp(10), activity.dp(8),
                activity.dp(10), activity.dp(8))
            layoutParams = android.widget.AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isFocusable = true
            contentDescription = "${file.name}, ${file.typeLabel}" +
                if (selected) ", seleccionado" else ""
            setOnClickListener { onFileTap(file) }
            setOnLongClickListener { pressed ->
                onFileLongPress(file, pressed)
            }
        }
        val thumb = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(56), activity.dp(56))
            scaleType = ImageView.ScaleType.CENTER_CROP
            // Miniatura recta también en lista (v1.62.0).
            setBackgroundColor(theme.surfaceVariant)
            contentDescription = null
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val placeholder = when {
            file.isVideo -> android.R.drawable.ic_media_play
            file.isAudio -> android.R.drawable.ic_lock_silent_mode_off
            file.trashed -> android.R.drawable.ic_menu_delete
            else -> android.R.drawable.ic_menu_save
        }
        if (!file.trashed && (file.isImage || file.hasThumbnail)) {
            imageLoader.load(
                thumb, file, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = placeholder)
        } else {
            thumb.setImageResource(placeholder)
            thumb.imageTintList =
                android.content.res.ColorStateList.valueOf(theme.muted)
        }
        container.addView(thumb)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = activity.dp(12) }
        }
        texts.addView(activity.label(
            (if (selected) "✓ " else "") + file.name,
            15f, bold = true, topMarginDp = 0
        ).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(activity.caption(
            "${file.typeLabel} · ${formatBytes(file.size)} · " +
                formatDate(TimelineLogic.detailDateSec(file)) +
                if (file.favorite) " · ★ destacado" else ""
        ))
        container.addView(texts)
        return container
    }

    private fun breadcrumbRow(specific: DriveFolder?): LinearLayout {
        val theme = activity.theme()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fun crumb(text: String, bold: Boolean, action: () -> Unit) {
            row.addView(TextView(activity).apply {
                this.text = text
                textSize = 14f
                setTextColor(if (bold) theme.onSurface else theme.primaryText)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                minHeight = activity.dp(48)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(activity.dp(4), 0, activity.dp(4), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            })
        }
        fun separator() {
            row.addView(TextView(activity).apply {
                text = "›"
                textSize = 14f
                setTextColor(theme.muted)
            })
        }
        crumb("Todas", specific == null && filter.folder == FolderSelection.All) {
            selectFolder(FolderSelection.All)
        }
        separator()
        crumb("Raíz", filter.folder == FolderSelection.Root) {
            selectFolder(FolderSelection.Root)
        }
        if (specific != null) {
            val segments = FolderTree.breadcrumbSegments(specific.path)
            segments.forEachIndexed { index, segment ->
                separator()
                val prefix = segments.take(index + 1).joinToString("/")
                val ancestor = FolderTree.ancestorByPath(foldersCache, prefix)
                crumb(segment, index == segments.lastIndex) {
                    if (ancestor != null) {
                        selectFolder(FolderSelection.Specific(ancestor))
                    }
                }
            }
        }
        return row
    }

    private fun folderCard(folder: DriveFolder): LinearLayout {
        val theme = activity.theme()
        val empty = FolderTree.isEmpty(folder)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.rounded(
                theme.surface, 16, theme.outline
            )
            elevation = activity.dp(UiKit.Tokens.ELEVATION_CARD).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                marginStart = activity.dp(4)
                marginEnd = activity.dp(4)
                topMargin = activity.dp(8)
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Carpeta ${folder.path}, " +
                FolderTree.statsParts(folder).joinToString(", ")
            setOnClickListener {
                selectFolder(FolderSelection.Specific(folder))
            }
            setOnLongClickListener { pressed ->
                pressed.parent?.requestDisallowInterceptTouchEvent(true)
                folderMenu(folder)
                true
            }
        }
        // Portada: miniatura reciente autenticada o icono de carpeta.
        val cover = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(84)
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(theme.surfaceVariant)
            setImageResource(R.drawable.ic_folder)
            imageTintList =
                android.content.res.ColorStateList.valueOf(theme.primaryText)
            contentDescription = null
        }
        card.addView(cover)
        val coverId = folder.coverFileId
        if (coverId != null && !empty) {
            val coverFile = DriveFile(
                id = coverId, name = folder.name, folder = folder.path,
                folderId = folder.id, mime = "image/*", size = 0,
                sha256 = "", status = "stored", favorite = false,
                hasThumbnail = true, hasPreview = false,
                createdAtSec = folder.latestFileAtSec ?: 0,
                updatedAtSec = folder.latestFileAtSec ?: 0,
                backedUpAtSec = null, deletedAtSec = null
            )
            imageLoader.load(
                cover, coverFile, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = R.drawable.ic_folder
            ) {
                cover.imageTintList =
                    android.content.res.ColorStateList.valueOf(theme.primaryText)
            }
            cover.imageTintList = null
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                activity.dp(10), activity.dp(8),
                activity.dp(10), activity.dp(10)
            )
        }
        texts.addView(activity.label(
            folder.name, 15f, bold = true, topMarginDp = 0
        ).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(activity.caption(folder.path, topMarginDp = 1).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        val stats = FolderTree.statsParts(folder).toMutableList()
        if (folder.recursiveSize > 0) stats += formatBytes(folder.recursiveSize)
        folder.latestFileAtSec?.let { stats += formatDate(it) }
        if (empty) {
            stats += if (FolderTree.isTrashOnly(folder)) "solo papelera"
                else "vacía"
        }
        texts.addView(activity.caption(
            stats.joinToString(" · "), topMarginDp = 2
        ).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(texts)
        return card
    }

    private fun folderMenu(folder: DriveFolder) {
        val labels = arrayOf(
            "Abrir «${folder.path}»",
            "Compartir temporal (Wi-Fi)",
            "Renombrar",
            "Borrar carpeta (solo si está vacía)"
        )
        AlertDialog.Builder(activity)
            .setTitle(folder.path)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> selectFolder(FolderSelection.Specific(folder))
                    1 -> SharingUi.promptShare(
                        activity, repository, ShareTargetType.FOLDER,
                        folder.id, folder.path)
                    2 -> promptRenameFolder(folder)
                    3 -> confirmDeleteFolder(folder)
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun selectFolder(selection: FolderSelection) {
        view = GalleryView.FOLDERS
        foldersMode = true
        clearSelection()
        filter = filter.copy(folder = selection)
        syncFilterButtons()
        renderFolderSection()
        refresh()
    }

    private fun promptCreateFolder(onCreated: ((DriveFolder) -> Unit)? = null) {
        val parent = (filter.folder as? FolderSelection.Specific)?.folder
        val field = activity.input("Nombre de la carpeta")
        AlertDialog.Builder(activity)
            .setTitle(if (parent == null) "Nueva carpeta" else "Nueva carpeta en ${parent.path}")
            .setView(activity.dialogField(field))
            .setPositiveButton("Crear") { _, _ ->
                val name = field.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                runAction("Carpeta creada.") {
                    val created = repository.createFolder(name, parent?.id)
                    foldersCache = repository.folders()
                    ui {
                        if (onCreated != null) onCreated(created)
                        else selectFolder(FolderSelection.Specific(created))
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun promptRenameFolder(folder: DriveFolder) {
        val field = activity.input("Nombre", folder.name)
        AlertDialog.Builder(activity)
            .setTitle("Renombrar carpeta")
            .setView(activity.dialogField(field))
            .setPositiveButton("Renombrar") { _, _ ->
                val name = field.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                runAction("Carpeta renombrada.") {
                    val renamed = repository.renameFolder(folder, name)
                    foldersCache = repository.folders()
                    ui {
                        selectFolder(FolderSelection.Specific(renamed))
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun confirmDeleteFolder(folder: DriveFolder) {
        AlertDialog.Builder(activity)
            .setTitle("Borrar carpeta")
            .setMessage("Se borrará «${folder.path}» solo si está vacía.")
            .setPositiveButton("Borrar") { _, _ ->
                runAction("Carpeta borrada.") {
                    repository.deleteFolder(folder)
                    foldersCache = repository.folders()
                    ui { selectFolder(FolderSelection.All) }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    // ---- Álbumes ----

    private fun albumCard(album: Album): LinearLayout {
        val accent = AlbumEditorUi.accentTheme(activity, album)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.rounded(
                accent.surface, UiKit.Tokens.RADIUS_CARD, accent.outline
            )
            elevation = activity.dp(UiKit.Tokens.ELEVATION_CARD).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                marginStart = activity.dp(4)
                marginEnd = activity.dp(4)
                topMargin = activity.dp(8)
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Álbum ${album.name}, " +
                AlbumThemeLogic.themeLabel(album) + ", " +
                "${album.fileCount} archivos" +
                if (album.description.isNotBlank()) {
                    ". ${album.description}"
                } else {
                    ""
                } + ". Pulsación larga para opciones."
            setOnClickListener { openAlbum(album) }
            setOnLongClickListener { pressed ->
                pressed.parent?.requestDisallowInterceptTouchEvent(true)
                albumMenu(album)
                true
            }
        }
        card.addView(View(activity).apply {
            setBackgroundColor(accent.primary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(6))
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val coverHeight = when (album.template) {
            AlbumTemplate.VIAJE, AlbumTemplate.FAMILIA -> 96
            AlbumTemplate.TRABAJO -> 56
            AlbumTemplate.MINIMAL -> 84
        }
        card.addView(albumCoverView(album, accent, coverHeight))
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                activity.dp(10), activity.dp(8),
                activity.dp(10), activity.dp(10)
            )
        }
        texts.addView(activity.label(
            album.template.label.uppercase() + " · " +
                album.sortOrder.label,
            11f, bold = true, topMarginDp = 0
        ).apply {
            setTextColor(accent.primaryText)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(activity.label(
            album.name, 15f, bold = true, topMarginDp = 2
        ).apply {
            setTextColor(accent.onSurface)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (album.description.isNotBlank()) {
            texts.addView(activity.caption(
                album.description, topMarginDp = 2
            ).apply {
                setTextColor(accent.muted)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        val stats = mutableListOf(
            if (album.fileCount == 1L) "1 archivo"
            else "${album.fileCount} archivos"
        )
        if (album.totalSize > 0) stats += formatBytes(album.totalSize)
        album.latestAtSec?.let { stats += formatDate(it) }
        if (album.fileCount == 0L) stats += "vacío"
        texts.addView(activity.caption(
            stats.joinToString(" · "), topMarginDp = 2
        ).apply {
            setTextColor(accent.muted)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(texts)
        return card
    }

    private fun openAlbum(album: Album) {
        view = GalleryView.ALBUMS
        openAlbum = album
        clearSelection()
        syncFilterButtons()
        refresh()
    }

    private fun closeAlbum() {
        openAlbum = null
        clearSelection()
        syncFilterButtons()
        refresh()
    }

    private fun albumMenu(album: Album) {
        AlertDialog.Builder(activity)
            .setTitle(album.name)
            .setItems(
                arrayOf("Abrir álbum", "Compartir temporal (Wi-Fi)",
                    "Editar álbum", "Borrar álbum")
            ) { _, which ->
                when (which) {
                    0 -> openAlbum(album)
                    1 -> SharingUi.promptShare(
                        activity, repository, ShareTargetType.ALBUM,
                        album.id, album.name)
                    2 -> promptEditAlbum(album)
                    3 -> confirmDeleteAlbum(album)
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun promptCreateAlbum(onCreated: ((Album) -> Unit)? = null) {
        AlbumEditorUi.promptCreate(
            activity, repository, imageLoader) { created ->
            toast("Álbum «${created.name}» creado.")
            thread {
                albumsCache = runCatching { repository.albums() }
                    .getOrDefault(albumsCache + created)
                ui {
                    if (onCreated != null) {
                        onCreated(created)
                    } else {
                        // Crear un álbum lo abre (v1.22.0): listo
                        // para «Subir a este álbum» sin buscarlo.
                        openAlbum(created)
                    }
                }
            }
        }
    }

    private fun promptEditAlbum(album: Album) {
        AlbumEditorUi.promptEdit(
            activity, repository, imageLoader, album) { updated ->
            toast("Álbum «${updated.name}» actualizado.")
            thread {
                albumsCache = runCatching { repository.albums() }
                    .getOrDefault(
                        albumsCache.map {
                            if (it.id == updated.id) updated else it
                        })
                ui {
                    if (openAlbum?.id == album.id) {
                        openAlbum = albumsCache.firstOrNull {
                            it.id == album.id
                        } ?: updated
                        syncFilterButtons()
                        // El orden/portada pueden haber cambiado:
                        // recargar archivos en el orden guardado.
                        refresh()
                    } else {
                        rebuildGalleryRows(preserveScroll = true)
                    }
                }
            }
        }
    }

    private fun confirmDeleteAlbum(album: Album) {
        AlertDialog.Builder(activity)
            .setTitle("Borrar álbum")
            .setMessage(
                "Se borrará el álbum «${album.name}». Sus archivos se " +
                    "conservan en el Drive: solo desaparece la colección."
            )
            .setPositiveButton("Borrar álbum") { _, _ ->
                runAction("Álbum borrado; los archivos se conservan.") {
                    repository.deleteAlbum(album)
                    albumsCache = runCatching { repository.albums() }
                        .getOrDefault(
                            albumsCache.filter { it.id != album.id }
                        )
                    ui {
                        if (openAlbum?.id == album.id) {
                            openAlbum = null
                            clearSelection()
                            syncFilterButtons()
                            refresh()
                        } else {
                            rebuildGalleryRows(preserveScroll = true)
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    /**
     * Selector de álbum destino (existentes + crear nuevo) compartido
     * por selección múltiple y detalle. [onDone] recibe el mensaje de
     * éxito ya en el hilo de UI.
     */
    private fun promptAddToAlbum(
        fileIds: List<String>,
        onDone: (String) -> Unit
    ) {
        if (fileIds.isEmpty()) return
        thread {
            val albums = try {
                repository.albums().also { albumsCache = it }
            } catch (e: Throwable) {
                CrashLog.record(activity, "álbumes", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
                return@thread
            }
            ui {
                // Vista propia: setMessage+setItems a la vez hace
                // que Android oculte la lista (solo mensaje y
                // Cancelar). Mensaje arriba y opciones tocables.
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        activity.dp(20), activity.dp(8),
                        activity.dp(20), activity.dp(8))
                }
                container.addView(activity.caption(
                    "Añade archivos que ya están en el Drive. " +
                        "Para subir archivos nuevos entra en el " +
                        "álbum y pulsa «Subir a este álbum».",
                    topMarginDp = 0))
                lateinit var dialog: AlertDialog
                albums.forEach { album ->
                    container.addView(activity.secondaryButton(
                        "${album.name} · ${album.fileCount}"
                    ) {
                        dialog.dismiss()
                        addFilesToAlbum(album, fileIds, onDone)
                    })
                }
                container.addView(activity.secondaryButton(
                    "＋ Nuevo álbum"
                ) {
                    dialog.dismiss()
                    promptCreateAlbum { created ->
                        addFilesToAlbum(created, fileIds, onDone)
                    }
                })
                val scroll = android.widget.ScrollView(activity)
                    .apply { addView(container) }
                dialog = AlertDialog.Builder(activity)
                    .setTitle(
                        if (fileIds.size == 1) {
                            "Añadir a álbum (ya en el Drive)"
                        } else {
                            "Añadir ${fileIds.size} archivos a álbum"
                        }
                    )
                    .setView(scroll)
                    .setNegativeButton("Cancelar", null)
                    .create()
                dialog.showTranslated()
            }
        }
    }

    private fun addFilesToAlbum(
        album: Album,
        fileIds: List<String>,
        onDone: (String) -> Unit
    ) {
        thread {
            try {
                val result = repository.addFilesToAlbum(album.id, fileIds)
                albumsCache = runCatching { repository.albums() }
                    .getOrDefault(albumsCache)
                ui {
                    onDone(
                        when {
                            result.changed > 0 ->
                                "Añadidos a «${album.name}»: ${result.changed}" +
                                    if (result.unchanged > 0) {
                                        " (${result.unchanged} ya estaban)"
                                    } else {
                                        ""
                                    }
                            result.unchanged > 0 ->
                                "Ya estaban en «${album.name}»."
                            else -> "Sin cambios en «${album.name}»."
                        }
                    )
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "álbumes", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
            }
        }
    }

    // ---- Selección múltiple ----

    private fun onFileTap(file: DriveFile) {
        // El click que pudiera llegar tras soltar un drag-select no
        // debe alternar otra vez el elemento inicial.
        if (dragSelection != null ||
            System.currentTimeMillis() < suppressFileTapUntilMs) {
            suppressFileTapUntilMs = 0L
            return
        }
        if (selection.active) {
            selection.toggle(file.id)
            syncSelectionUi()
        } else {
            showDetail(file)
        }
    }

    /**
     * Pulsación larga entra en drag-select; devuelve true si la
     * consume. El modo lo decide el elemento inicial: no
     * seleccionado selecciona el rango recorrido y seleccionado lo
     * deselecciona. El padre no intercepta el resto de este toque:
     * la celda pide disallow-intercept a todos sus ancestros y la
     * lista marca longPressActive. Mover el dedo sin soltar no hace
     * scroll accidental ni mueve el chrome, que se congela tal cual
     * estaba (los filtros pueden seguir ocultos); solo el
     * auto-scroll de bordes desplaza la lista, despacio.
     */
    private fun onFileLongPress(
        file: DriveFile, pressed: View? = null
    ): Boolean {
        if (!SelectionLogic.selectionAllowed(view) || file.trashed ||
            selectionBusy) {
            return false
        }
        val session = DragSelectionLogic.start(
            sequence = visibleSelectableIds(),
            baseline = selection.selectedIds,
            anchorId = file.id
        ) ?: return false
        gestureGuard = GalleryGestureGuard.onLongPress(gestureGuard)
        pressed?.parent?.requestDisallowInterceptTouchEvent(true)
        if (::galleryList.isInitialized) {
            galleryList.parent
                ?.requestDisallowInterceptTouchEvent(true)
        }
        chromeAnimator?.cancel()
        chromeAnimator = null
        if (::galleryList.isInitialized) {
            galleryList.longPressActive = true
            // Frena un posible fling heredado sin saltar de posición.
            galleryList.smoothScrollBy(0, 0)
        }
        traceGesture("long-press drag-selection")
        dragSelection = session
        selection.replace(session.selectedIds)
        syncSelectionUi()
        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        dragAutoScrollVelocity = 0f
        dragAutoScrollLastMs = 0L
        galleryList.postOnAnimation(dragAutoScrollRunnable)
        return true
    }

    /** Archivo bajo un punto de la lista, o null si no hay celda. */
    private fun fileAtListPoint(xPx: Float, yPx: Float): DriveFile? {
        if (!::galleryList.isInitialized ||
            !::galleryListAdapter.isInitialized ||
            detailContainer.visibility == View.VISIBLE) return null
        val rows = galleryListAdapter.rowsSnapshot()
        for (childIndex in 0 until galleryList.childCount) {
            val rowView = galleryList.getChildAt(childIndex)
                ?: continue
            if (yPx < rowView.top || yPx >= rowView.bottom) continue
            val row = rows.getOrNull(
                galleryList.firstVisiblePosition + childIndex)
                ?: return null
            return when (row.type) {
                GalleryScrollLogic.RowType.FILE_LIST ->
                    fileForGalleryRow(row, 0)
                GalleryScrollLogic.RowType.FILE_CELLS -> {
                    val group = rowView as? ViewGroup ?: return null
                    val centers = mutableListOf<Float>()
                    val columns = mutableListOf<Int>()
                    for (column in 0 until group.childCount) {
                        val cell = group.getChildAt(column)
                            ?: continue
                        if (cell.visibility != View.VISIBLE ||
                            cell.width <= 0 || cell.height <= 0) {
                            continue
                        }
                        centers += rowView.left + cell.left +
                            cell.width / 2f
                        columns += column
                    }
                    val nearest = DragSelectionLogic.nearestColumn(
                        xPx, centers)
                    if (nearest < 0) {
                        null
                    } else {
                        fileForGalleryRow(row, columns[nearest])
                    }
                }
                else -> null
            }
        }
        return null
    }

    /** Archivo de una fila compuesta, misma fuente que el adaptador. */
    private fun fileForGalleryRow(
        row: GalleryScrollLogic.Row, column: Int
    ): DriveFile? {
        val sourceFiles = when (row.key) {
            "recent" -> homeData?.recentFiles.orEmpty()
            "starred" -> homeData?.starredFiles.orEmpty()
            else -> adapter.currentFiles()
        }
        val globalIndex = row.start + column
        val fileIndex = if (GalleryScrollLogic.isIndexRow(row)) {
            globalIndex - timelineWindowOffset
        } else {
            globalIndex
        }
        return sourceFiles.getOrNull(fileIndex)
            ?.takeUnless { it.trashed }
    }

    /**
     * Primera/última fila con archivo visible, para cuando el
     * dedo está en el extremo físico y el punto acotado cae en
     * una cabecera de sección u otra fila sin archivo.
     */
    private fun extremeFileAtListPoint(
        xPx: Float, rawListY: Float
    ): DriveFile? {
        if (!::galleryList.isInitialized) return null
        val indices = if (rawListY < galleryList.height / 2f) {
            0 until galleryList.childCount
        } else {
            (galleryList.childCount - 1) downTo 0
        }
        for (childIndex in indices) {
            val rowView = galleryList.getChildAt(childIndex)
                ?: continue
            val centerY = (rowView.top + rowView.bottom) / 2f
            fileAtListPoint(xPx, centerY)?.let { return it }
        }
        return null
    }

    /** Actualiza el rango según el archivo bajo el dedo. */
    private fun updateDragSelectionAt(rootX: Float, rootY: Float) {
        val session = dragSelection ?: return
        if (!::galleryList.isInitialized) return
        val rootLocation = IntArray(2)
        val listLocation = IntArray(2)
        root.getLocationInWindow(rootLocation)
        galleryList.getLocationInWindow(listLocation)
        val rawListX = rootX + rootLocation[0] - listLocation[0]
        val rawListY = rootY + rootLocation[1] - listLocation[1]
        // El hit-test se acota a la lista visible aunque el dedo
        // llegue al fondo de la pantalla sobre los tabs o a lo
        // más alto bajo la status bar: se selecciona la fila del
        // extremo visible en esa dirección.
        val listX = rawListX.coerceIn(
            0f, (galleryList.width - 1).coerceAtLeast(0).toFloat())
        val listY = rawListY.coerceIn(
            1f, (galleryList.height - 1).coerceAtLeast(1).toFloat())
        val file = fileAtListPoint(listX, listY)
            ?: extremeFileAtListPoint(listX, rawListY)
            ?: return
        val updated = DragSelectionLogic.moveToId(session, file.id)
        if (updated.currentIndex == session.currentIndex) return
        dragSelection = updated
        val selected = updated.selectedIds
        if (selected != selection.selectedIds.toSet()) {
            selection.replace(selected)
            syncSelectionUi()
        }
    }

    /** Auto-scroll acelerado dentro de las zonas invisibles. */
    private fun dragAutoScrollPx(): Int {
        if (!::galleryList.isInitialized) return 0
        val rootLocation = IntArray(2)
        val listLocation = IntArray(2)
        root.getLocationInWindow(rootLocation)
        galleryList.getLocationInWindow(listLocation)
        val listY = dragLastRootY + rootLocation[1] - listLocation[1]
        // Zonas hasta los extremos físicos útiles: sobre los
        // tabs o pegado arriba sigue desplazando y seleccionando,
        // con la aceleración recalculada sobre la zona completa.
        val geometry = dragEdgeGeometryPx()
        if (DragSelectionLogic.edgeZone(listY, geometry) ==
            DragSelectionLogic.EdgeZone.NONE) return 0
        return DragSelectionLogic.autoScrollPxPerFrame(
            yPx = listY,
            geometry = geometry,
            maxPxPerFrame = activity.dp(
                DragSelectionLogic.MAX_AUTO_SCROLL_DP_PER_FRAME).toFloat()
        )
    }

    /** Soltar mantiene la selección; solo termina la sesión. */
    private fun endDragSelection() {
        if (dragSelection == null) return
        dragSelection = null
        dragAutoScrollVelocity = 0f
        dragAutoScrollLastMs = 0L
        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        suppressFileTapUntilMs =
            System.currentTimeMillis() + 700L
        if (::galleryList.isInitialized) {
            galleryList.longPressActive = false
        }
        syncSelectionUi()
    }

    private fun clearSelection() {
        if (!selection.active && dragSelection == null) return
        dragSelection = null
        dragAutoScrollVelocity = 0f
        dragAutoScrollLastMs = 0L
        mainHandler.removeCallbacks(dragAutoScrollRunnable)
        selection.clear()
        syncSelectionUi()
    }

    private fun syncSelectionUi() {
        adapter.selectedIds = selection.selectedIds.toSet()
        // La lista visible es galleryListAdapter (filas compuestas e
        // Inicio con celdas propias): sin este notify los checks no
        // aparecían hasta hacer scroll (v1.22.0).
        if (::galleryListAdapter.isInitialized) {
            galleryListAdapter.notifySelectionChanged()
        }
        if (::selectionBar.isInitialized) syncSelectionBar()
        syncSelectionChrome()
        syncOverlayMargins()
        syncListBottomPadding()
        if (::selectionBar.isInitialized) {
            selectionBar.post {
                syncOverlayMargins()
                syncListBottomPadding()
            }
        }
        // El FAB no compite con la barra de selección inferior. El
        // chrome no se fuerza: en selección la galería puede seguir
        // despejada y la barra inferior es la estable. Al salir de
        // selección reaparece animado según el chrome.
        syncUploadFab(animated = !selection.active)
    }

    /**
     * Botón compacto de 1 línea para filas estrechas (v1.22.0):
     * wrap, minWidth 0 y padding horizontal reducido. El botón
     * estándar nace MATCH_PARENT con padding 16 y, en una fila con
     * un texto con peso, lo dejaba a 0 dp (texto vertical).
     */
    private fun compactButton(
        text: String,
        danger: Boolean = false,
        respectSelectionBusy: Boolean = false,
        action: () -> Unit
    ): android.widget.Button {
        val button = if (danger) {
            activity.dangerButton(text) { action() }
        } else {
            activity.secondaryButton(text) { action() }
        }
        return button.apply {
            isEnabled = !respectSelectionBusy || !selectionBusy
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            setPadding(
                activity.dp(10), activity.dp(8),
                activity.dp(10), activity.dp(8)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /**
     * Barra de selección overlay inferior, 2 filas
     * compactas (v1.22.0): contador de 1 línea con peso + Cancelar
     * compacto, y scroll horizontal de acciones de 1 línea
     * (Seleccionar visibles/Favorito/Mover/Álbum/Etiquetar/Papelera).
     * En 320 dp y con fuente grande el contador conserva su ancho y
     * ninguna etiqueta se parte ni se comprime a vertical.
     */
    private fun syncSelectionBar() {
        // Durante el arrastre no hay barra ni contador sobre las
        // fotos. Al soltar aparece si queda selección; si el
        // rango deseleccionó hasta cero, no aparece.
        if (!DragSelectionLogic.selectionBarVisible(
                selection.active, dragSelection != null)) {
            selectionBar.removeAllViews()
            selectionCountView = null
            selectionBarSignature = null
            selectionBar.visibility = View.GONE
            return
        }
        selectionBar.visibility = View.VISIBLE
        val signature = view.name + "|" + (openAlbum != null) +
            "|" + selectionBusy + "|" + I18n.current
        if (selectionBarSignature == signature &&
            selectionBar.childCount > 0 &&
            selectionCountView != null) {
            // Drag-select: solo cambia el contador, sin reconstruir
            // botones ni hacer parpadear la barra.
            selectionCountView?.apply {
                text = SelectionLogic.countText(selection.count)
                contentDescription =
                    SelectionLogic.countText(selection.count) + ". " +
                        UiKit.tr("Pulsa archivos para añadir o quitar")
            }
            return
        }
        selectionBarSignature = signature
        selectionBar.removeAllViews()
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val countView = activity.label(
            SelectionLogic.countText(selection.count),
            15f, bold = true, topMarginDp = 0
        ).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            minWidth = activity.dp(
                SelectionLogic.BarLayout.COUNTER_MIN_DP)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            contentDescription =
                SelectionLogic.countText(selection.count) + ". " +
                    UiKit.tr("Pulsa archivos para añadir o quitar")
        }
        selectionCountView = countView
        header.addView(countView)
        header.addView(compactButton(
            "Cancelar", respectSelectionBusy = true) {
            clearSelection()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart =
                activity.dp(8)
            contentDescription = "Cancelar selección"
        })
        selectionBar.addView(header)

        // Principales en orden exacto y a igual ancho, sin scroll
        // ni recortes: Descargar, Mover, Borrar, Más opciones.
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, activity.dp(8), 0, 0)
        }
        val primary = SelectionLogic.primaryActions(
            view, inAlbum = openAlbum != null
        )
        primary.forEachIndexed { index, action ->
            val button = compactButton(
                action.label,
                danger = action == SelectionAction.TRASH,
                respectSelectionBusy = true
            ) {
                onSelectionAction(action)
            }.apply {
                setPadding(
                    activity.dp(2), activity.dp(8),
                    activity.dp(2), activity.dp(8)
                )
                // Texto completo sin truncar: tamaño adaptativo y
                // hasta 2 líneas en estrecho/fuente grande.
                val window = activity.responsiveWindow()
                textSize = when {
                    window.widthDp < 380 ||
                        window.fontScale > 1.15f -> 12.5f
                    window.widthDp < 430 -> 13.5f
                    else -> 15f
                }
                setSingleLine(false)
                maxLines = 2
                gravity = android.view.Gravity.CENTER
                ellipsize = null
                minHeight = activity.dp(56)
                minimumHeight = activity.dp(56)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    if (index < primary.lastIndex) {
                        marginEnd = activity.dp(8)
                    }
                }
                contentDescription = when (action) {
                    SelectionAction.DOWNLOAD -> UiKit.tr(
                        "Descargar la selección")
                    SelectionAction.MOVE -> UiKit.tr(
                        "Mover la selección a una carpeta")
                    SelectionAction.TRASH -> UiKit.tr(
                        "Enviar la selección a la papelera")
                    SelectionAction.MORE -> UiKit.tr(
                        "Más opciones para la selección")
                    else -> UiKit.tr(action.label)
                }
            }
            actionRow.addView(button)
        }
        selectionBar.addView(actionRow)
    }

    /** «Más opciones»: resto de acciones existentes, lista tocable. */
    private fun promptMoreSelectionOptions() {
        val more = SelectionLogic.moreActions(
            view, inAlbum = openAlbum != null
        )
        if (more.isEmpty() || selectionBusy) return
        AlertDialog.Builder(activity)
            .setTitle("Más opciones")
            .setItems(more.map { it.label }.toTypedArray()) { _, which ->
                onSelectionAction(more[which])
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun onSelectionAction(action: SelectionAction) {
        val ids = selection.selectedIds
        if (ids.isEmpty() || selectionBusy) return
        when (action) {
            SelectionAction.DOWNLOAD -> downloadSelection(ids)
            SelectionAction.MORE -> promptMoreSelectionOptions()
            SelectionAction.SELECT_VISIBLE -> {
                selection.selectVisible(visibleSelectableIds())
                syncSelectionUi()
            }
            SelectionAction.SHARE -> shareSelection(ids)
            SelectionAction.DETAILS -> showSelectionDetails(ids)
            SelectionAction.FAVORITE -> runBulkSelection(
                BulkFileAction.FAVORITE, ids
            ) { "Marcados favoritos: ${it.affected}" }
            SelectionAction.UNFAVORITE -> runBulkSelection(
                BulkFileAction.UNFAVORITE, ids
            ) { "Quitado de favoritos: ${it.affected}" }
            SelectionAction.MOVE -> promptMoveSelection(ids)
            SelectionAction.ADD_TAGS -> MoreDriveBUi.promptAddTags(
                activity, "Etiquetar ${ids.size} archivo(s)"
            ) { tags ->
                runSelectionMutation {
                    val result = repository.bulkFileAction(
                        BulkFileAction.ADD_TAGS, ids, tags = tags)
                    "Etiquetados: ${result.affected}"
                }
            }
            SelectionAction.ADD_TO_ALBUM -> promptAddToAlbum(ids) { message ->
                toast(message)
                clearSelection()
                refresh()
            }
            SelectionAction.REMOVE_FROM_ALBUM -> {
                val album = openAlbum ?: return
                confirm(
                    "Quitar del álbum",
                    "Se quitarán ${ids.size} archivo(s) de " +
                        "«${album.name}». Los archivos se conservan en " +
                        "el Drive."
                ) {
                    runSelectionMutation {
                        val result = repository.removeFilesFromAlbum(
                            album.id, ids
                        )
                        "Quitados del álbum: ${result.changed}"
                    }
                }
            }
            SelectionAction.TRASH -> confirm(
                "Enviar a la papelera",
                "Se enviarán ${ids.size} archivo(s) a la papelera. " +
                    "Podrás restaurarlos desde la vista Papelera."
            ) {
                runBulkSelection(
                    BulkFileAction.TRASH, ids, confirm = true
                ) { "Enviados a la papelera: ${it.affected}" }
            }
        }
    }

    /** Archivos de la selección: cargados primero, resto del servidor. */
    private fun resolveSelectionFiles(ids: List<String>): List<DriveFile> {
        val known = mutableMapOf<String, DriveFile>()
        adapter.currentFiles().forEach { known[it.id] = it }
        homeData?.recentFiles?.forEach { known[it.id] = it }
        homeData?.starredFiles?.forEach { known[it.id] = it }
        detailFile?.let { known[it.id] = it }
        return ids.map { id -> known[id] ?: repository.file(id) }
    }

    /** Diálogo de progreso cancelable para descargar/compartir. */
    private fun selectionProgressDialog(
        title: String
    ): Pair<AlertDialog, TextView> {
        val text = activity.label(title, 15f, topMarginDp = 0)
        val bar = android.widget.ProgressBar(
            activity, null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            // El % exacto va en el texto; la barra solo indica
            // actividad sin fingir un progreso que no medimos.
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(12) }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(16),
                activity.dp(20), activity.dp(8))
            addView(text)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ ->
                selectionDownloadCancelled = true
            }
            .create()
        if (!activity.isFinishing && !activity.isDestroyed) {
            runCatching { dialog.showTranslated() }
        }
        // El texto lleva el detalle (n/total · nombre · %).
        return dialog to text
    }

    /**
     * Descargar selección: 1 archivo = original vía SAF existente;
     * varios = ZIP en streaming al destino SAF elegido, nombres
     * únicos seguros y SHA-256 verificado por archivo. Nada se
     * carga entero en RAM; error/cancelación descarta el ZIP.
     */
    private fun downloadSelection(ids: List<String>) {
        if (ids.isEmpty() || selectionBusy) return
        if (!SelectionDownloadLogic.isZip(ids.size)) {
            selectionBusy = true
            syncSelectionBar()
            thread {
                try {
                    val file = resolveSelectionFiles(ids).single()
                    ui {
                        selectionBusy = false
                        syncSelectionUi()
                        saveCopy(file)
                    }
                } catch (e: Throwable) {
                    CrashLog.record(activity, "descargar selección", e)
                    ui {
                        selectionBusy = false
                        toast(UiLogic.friendlyError(e.message))
                        syncSelectionUi()
                    }
                }
            }
            return
        }
        settings.pendingSaveSelectionIds = ids
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE,
                SelectionDownloadLogic.zipFileName(ids.size))
        }
        try {
            activity.startActivityForResult(intent, REQ_CREATE_FILE)
        } catch (e: Exception) {
            settings.pendingSaveSelectionIds = emptyList()
            toast("No se pudo abrir el selector de destino: ${e.message}")
        }
    }

    /** Escribe el ZIP de la selección al destino SAF ya elegido. */
    private fun writeSelectionZip(uri: Uri, ids: List<String>) {
        selectionBusy = true
        selectionDownloadCancelled = false
        syncSelectionBar()
        val (dialog, progressText) = selectionProgressDialog(
            "Preparando ZIP de la selección…")
        thread {
            var failure: Throwable? = null
            try {
                val files = resolveSelectionFiles(ids)
                val entryNames = SelectionDownloadLogic.uniqueEntryNames(
                    files.map { it.name to it.id })
                val totalBytes = files.sumOf { it.size }
                    .coerceAtLeast(1L)
                var doneBytes = 0L
                var lastPercent = -1
                val raw = activity.contentResolver
                    .openOutputStream(uri, "wt")
                    ?: throw DriveException(
                        0, "Android no permitió escribir en el destino.")
                raw.use { stream ->
                    ZipOutputStream(stream).use { zip ->
                        zip.setLevel(Deflater.BEST_SPEED)
                        files.forEachIndexed { index, file ->
                            if (selectionDownloadCancelled) {
                                throw java.util.concurrent
                                    .CancellationException()
                            }
                            zip.putNextEntry(ZipEntry(entryNames[index]))
                            val digest =
                                MessageDigest.getInstance("SHA-256")
                            var written = 0L
                            // Sin .use: cerrar el digest cerraría
                            // el ZIP tras el primer archivo.
                            val out = DigestOutputStream(zip, digest)
                            run {
                                repository.downloadOriginal(
                                    file, out) { done, _ ->
                                    if (selectionDownloadCancelled) {
                                        throw java.util.concurrent
                                            .CancellationException()
                                    }
                                    written = done
                                    val percent = ((doneBytes + done) *
                                        100 / totalBytes).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        ui {
                                            progressText.text =
                                                "${index + 1}/${files.size}" +
                                                    " · ${file.name}" +
                                                    " · $percent %"
                                        }
                                    }
                                }
                            }
                            val sha = digest.digest()
                                .joinToString("") { "%02x".format(it) }
                            if (written != file.size ||
                                (file.sha256.isNotEmpty() &&
                                    sha != file.sha256.lowercase())) {
                                throw DriveException(
                                    0, "La descarga de ${file.name} no " +
                                        "coincide con el original " +
                                        "(tamaño/SHA-256); se ha " +
                                        "descartado el ZIP.")
                            }
                            zip.closeEntry()
                            doneBytes += written
                        }
                    }
                }
            } catch (e: Throwable) {
                failure = e
                runCatching {
                    DocumentsContract.deleteDocument(
                        activity.contentResolver, uri)
                }
            }
            ui {
                dialog.dismiss()
                selectionBusy = false
                when {
                    failure == null -> toast(
                        "ZIP guardado y verificado: " +
                            SelectionDownloadLogic.zipFileName(ids.size))
                    failure is java.util.concurrent.CancellationException ->
                        toast("Descarga de la selección cancelada")
                    else -> {
                        CrashLog.record(
                            activity, "descargar selección ZIP", failure)
                        toast("No se pudo descargar la selección: " +
                            UiLogic.friendlyError(failure.message))
                    }
                }
                syncSelectionUi()
            }
        }
    }

    /** Compartir selección: originales verificados a caché + chooser. */
    private fun shareSelection(ids: List<String>) {
        if (ids.isEmpty() || selectionBusy) return
        selectionBusy = true
        selectionDownloadCancelled = false
        syncSelectionBar()
        val (dialog, progressText) = selectionProgressDialog(
            "Descargando selección…")
        thread {
            try {
                val files = resolveSelectionFiles(ids)
                val uris = ArrayList<Uri>()
                files.forEachIndexed { index, file ->
                    if (selectionDownloadCancelled) {
                        throw java.util.concurrent.CancellationException()
                    }
                    ui {
                        progressText.text =
                            "${index + 1}/${files.size} · ${file.name}"
                    }
                    val target = downloadToCache(file)
                    uris += FileProvider.getUriForFile(
                        activity,
                        "${activity.packageName}.fileprovider", target)
                }
                val mime = files.map { it.mime }.distinct()
                    .singleOrNull()?.ifBlank { "*/*" } ?: "*/*"
                val intent = if (uris.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uris.single())
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = mime
                        putParcelableArrayListExtra(
                            Intent.EXTRA_STREAM, uris)
                    }
                }.apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ui {
                    dialog.dismiss()
                    selectionBusy = false
                    syncSelectionUi()
                    activity.startActivity(Intent.createChooser(
                        intent, UiKit.tr("Compartir selección")))
                }
            } catch (e: Throwable) {
                ui {
                    dialog.dismiss()
                    selectionBusy = false
                    if (e is java.util.concurrent.CancellationException) {
                        toast("Descarga de la selección cancelada")
                    } else {
                        CrashLog.record(
                            activity, "compartir selección", e)
                        toast("No se pudo compartir la selección: " +
                            UiLogic.friendlyError(e.message))
                    }
                    syncSelectionUi()
                }
            }
        }
    }

    /** Detalles de la selección: conteo, tamaño, tipos y fechas. */
    private fun showSelectionDetails(ids: List<String>) {
        if (ids.isEmpty() || selectionBusy) return
        selectionBusy = true
        syncSelectionBar()
        thread {
            try {
                val files = resolveSelectionFiles(ids)
                val total = files.sumOf { it.size }
                val types = files.groupingBy { it.typeLabel }
                    .eachCount().entries
                    .sortedByDescending { it.value }
                    .joinToString(" · ") { "${it.key}: ${it.value}" }
                val dates = files.map { TimelineLogic.detailDateSec(it) }
                val range = if (dates.isEmpty()) "" else
                    formatDate(dates.min()) + " — " +
                        formatDate(dates.max())
                val favorites = files.count { it.favorite }
                ui {
                    selectionBusy = false
                    syncSelectionUi()
                    AlertDialog.Builder(activity)
                        .setTitle("Detalles de la selección")
                        .setMessage(
                            SelectionLogic.countText(files.size) +
                                "\n" + formatBytes(total) +
                                "\n" + types +
                                "\n" + range +
                                "\n" + UiKit.tr("Favoritos") +
                                ": " + favorites)
                        .setPositiveButton("Entendido", null)
                        .showSafe()
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "detalles selección", e)
                ui {
                    selectionBusy = false
                    toast(UiLogic.friendlyError(e.message))
                    syncSelectionUi()
                }
            }
        }
    }

    private fun promptMoveSelection(ids: List<String>) {
        withFolders { folders ->
            // Selector existente, incluidas las vacías (destino válido).
            val destinations = FolderTree.destinationFolders(folders)
            val labels = mutableListOf("Raíz")
            labels += destinations.map { FolderTree.destinationLabel(it) }
            labels += "＋ Nueva carpeta"
            AlertDialog.Builder(activity)
                .setTitle("Mover ${ids.size} archivo(s) a carpeta")
                .setItems(labels.toTypedArray()) { _, which ->
                    when {
                        which == 0 -> runBulkSelection(
                            BulkFileAction.MOVE, ids, folderId = null
                        ) { "Movidos a Raíz: ${it.affected}" }
                        which in 1..destinations.size -> {
                            val folder = destinations[which - 1]
                            runBulkSelection(
                                BulkFileAction.MOVE, ids,
                                folderId = folder.id
                            ) { "Movidos a ${folder.path}: ${it.affected}" }
                        }
                        else -> promptCreateFolder { created ->
                            runBulkSelection(
                                BulkFileAction.MOVE, ids,
                                folderId = created.id
                            ) { "Movidos a ${created.path}: ${it.affected}" }
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .showSafe()
        }
    }

    private fun runBulkSelection(
        action: BulkFileAction,
        ids: List<String>,
        folderId: String? = null,
        confirm: Boolean = false,
        successMessage: (BulkFilesResult) -> String
    ) {
        runSelectionMutation {
            val result = repository.bulkFileAction(
                action, ids, folderId = folderId, confirm = confirm
            )
            successMessage(result) +
                if (result.skipped > 0) {
                    " (${result.skipped} omitidos)"
                } else {
                    ""
                }
        }
    }

    /**
     * Mutación de selección: éxito -> sale de selección y refresca;
     * error -> conserva la selección y muestra friendlyError.
     */
    private fun runSelectionMutation(block: () -> String) {
        if (selectionBusy) return
        selectionBusy = true
        syncSelectionBar()
        thread {
            try {
                val message = block()
                ui {
                    selectionBusy = false
                    toast(message)
                    if (!SelectionLogic.keepSelectionAfter(success = true)) {
                        selection.clear()
                    }
                    syncSelectionUi()
                    refresh()
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "selección", e)
                ui {
                    selectionBusy = false
                    toast(UiLogic.friendlyError(e.message))
                    syncSelectionUi()
                }
            }
        }
    }

    // ---- Detalle ----

    private fun showDetail(file: DriveFile) {
        stopInlineMotion(release = true)
        duplicateCompare = null
        detailFile = file
        val window = activity.responsiveWindow()
        val pad = activity.dp(Responsive.screenPaddingDp(window))
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, activity.dp(8), pad, activity.dp(24))
        }
        content.addView(activity.secondaryButton("Volver a la galería", R.drawable.ic_back) {
            hideDetail()
        })
        content.addView(activity.label(file.name, 22f, bold = true, topMarginDp = 14).apply {
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        content.addView(activity.caption(
            UiKit.tr(file.typeLabel) + " · " +
                formatBytes(file.size) + " · " +
                UiKit.tr(
                    TimelineLogic.detailDateLabel(file).lowercase()
                ) + " " +
                formatDate(TimelineLogic.detailDateSec(file)),
            topMarginDp = 2
        ))

        val preview = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = activity.rounded(
                activity.theme().surfaceVariant, 16, activity.theme().outline
            )
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: View, outline: android.graphics.Outline
                ) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height,
                        activity.dp(16).toFloat()
                    )
                }
            }
            contentDescription = file.name +
                if (file.isMotion) {
                    ", " + I18n.t("motion.badge") + ". " +
                        I18n.t("motion.hold_hint")
                } else {
                    ""
                }
        }
        // Rectángulo exacto del medio (v1.39.0): el contenedor adopta
        // el aspecto real de la foto/vídeo. Antes tenía alto fijo y una
        // foto 16:9 dejaba franja vacía con el badge fuera de la imagen.
        val initialMediaSize = Responsive.detailMediaSizeDp(
            window, file.width, file.height
        )
        val mediaFrame = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                activity.dp(initialMediaSize.first),
                activity.dp(initialMediaSize.second),
                android.view.Gravity.CENTER
            )
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: View, outline: android.graphics.Outline
                ) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height,
                        activity.dp(16).toFloat()
                    )
                }
            }
            addView(preview)
        }
        val previewFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.dp(initialMediaSize.second)
            ).apply { topMargin = activity.dp(10) }
            addView(mediaFrame)
        }
        fun resizeDetailMedia(mediaWidth: Long, mediaHeight: Long) {
            val size = Responsive.detailMediaSizeDp(
                window, mediaWidth, mediaHeight
            )
            mediaFrame.layoutParams = FrameLayout.LayoutParams(
                activity.dp(size.first),
                activity.dp(size.second),
                android.view.Gravity.CENTER
            )
            previewFrame.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.dp(size.second)
            ).apply { topMargin = activity.dp(10) }
            previewFrame.requestLayout()
        }
        if (MotionLogic.isPlayable(file)) {
            val motionVideo = VideoView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = View.GONE
            }
            motionVideoView = motionVideo
            mediaFrame.addView(motionVideo)
            val theme = activity.theme()
            mediaFrame.addView(TextView(activity).apply {
                text = MotionLogic.badgeText(file.motionDurationMs)
                textSize = 12f
                setTextColor(theme.onOverlay)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = activity.rounded(
                    theme.overlay, UiKit.Tokens.RADIUS_CHIP)
                setPadding(activity.dp(8), activity.dp(3),
                    activity.dp(8), activity.dp(3))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM or
                        android.view.Gravity.START
                ).apply {
                    marginStart = activity.dp(8)
                    bottomMargin = activity.dp(8)
                }
                contentDescription = I18n.t("motion.badge")
            })
            // Mantener pulsado reproduce el movimiento; soltar (o que
            // el scroll cancele el toque) pausa y vuelve a la foto.
            previewFrame.isLongClickable = true
            previewFrame.setOnLongClickListener {
                startInlineMotion(file)
                true
            }
            previewFrame.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        motionHold = MotionLogic.onDown(motionHold)
                        false
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasPlaying = motionHold.playing
                        motionHold = MotionLogic.onUpOrCancel(motionHold)
                        if (wasPlaying) {
                            stopInlineMotion()
                            suppressViewerOpenUntilMs =
                                android.os.SystemClock.uptimeMillis() + 600
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            // Destino de streaming listo antes de la pulsación larga.
            if (motionTarget?.first != file.id) {
                thread {
                    runCatching { repository.motionStreamTarget(file) }
                        .onSuccess { target ->
                            ui {
                                if (detailFile?.id == file.id) {
                                    motionTarget = file.id to target
                                }
                            }
                        }
                }
            }
        }
        if (file.isImage && !file.trashed) {
            previewFrame.isClickable = true
            previewFrame.contentDescription =
                file.name + ". " + I18n.t("viewer.hint")
            previewFrame.setOnClickListener {
                if (android.os.SystemClock.uptimeMillis() >=
                    suppressViewerOpenUntilMs) {
                    openPhotoViewer(file)
                }
            }
        }
        content.addView(previewFrame)
        if (MotionLogic.isPlayable(file)) {
            content.addView(activity.caption(
                I18n.t("motion.hold_hint"), topMarginDp = 6))
        }
        val placeholder = when {
            file.isVideo -> android.R.drawable.ic_media_play
            file.isAudio -> android.R.drawable.ic_lock_silent_mode_off
            file.trashed -> android.R.drawable.ic_menu_delete
            else -> android.R.drawable.ic_menu_save
        }
        when {
            // Preview si existe (también vídeo/PDF); si no, la miniatura.
            !file.trashed && (file.isImage || file.hasPreview) ->
                imageLoader.load(
                    preview, file, DriveClient.ImageKind.PREVIEW,
                    placeholderRes = placeholder,
                    onBitmap = { bitmap ->
                        if (detailFile?.id == file.id) {
                            resizeDetailMedia(
                                bitmap.width.toLong(),
                                bitmap.height.toLong()
                            )
                        }
                    }
                )
            !file.trashed && file.hasThumbnail ->
                imageLoader.load(
                    preview, file, DriveClient.ImageKind.THUMBNAIL,
                    placeholderRes = placeholder,
                    onBitmap = { bitmap ->
                        if (detailFile?.id == file.id) {
                            resizeDetailMedia(
                                bitmap.width.toLong(),
                                bitmap.height.toLong()
                            )
                        }
                    }
                )
            else -> {
                preview.setImageResource(placeholder)
                preview.imageTintList =
                    android.content.res.ColorStateList.valueOf(
                        activity.theme().muted
                    )
            }
        }
        if (!file.isImage) {
            content.addView(
                activity.label(
                    UiKit.tr(file.typeLabel) + " · " +
                        formatBytes(file.size),
                    15f, bold = true, topMarginDp = 8
                )
            )
        }

        val metaCard = activity.card(topMarginDp = 14)
        metaCard.addView(activity.label("Detalles", 16f, bold = true, topMarginDp = 0))
        metaCard.addView(activity.label(
            buildString {
                append(UiKit.tr("Tamaño: ${formatBytes(file.size)} · ${file.mime}") + "\n")
                DetailLogic.dimensions(file.width, file.height)
                    ?.let { append(UiKit.tr("Dimensiones: $it") + "\n") }
                DetailLogic.duration(file.durationMs)
                    ?.let { append(UiKit.tr("Duración: $it") + "\n") }
                if (file.isMotion) {
                    append(
                        I18n.t(
                            "motion.detail",
                            DetailLogic.duration(file.motionDurationMs)
                                ?: "—",
                            file.motionLength?.let { formatBytes(it) }
                                ?: "—"
                        ) + "\n"
                    )
                }
                file.codec?.takeIf { it.isNotBlank() }
                    ?.let { append(UiKit.tr("Códec/formato: $it") + "\n") }
                if (file.sha256.isNotBlank()) {
                    append(
                        "SHA-256: ${DetailLogic.shortHash(file.sha256)}\n")
                }
                if (file.hasCaptureDate) {
                    append(UiKit.tr(
                        "Fecha de captura: " +
                            formatDate(file.takenAtSec!!)) + "\n")
                    append(UiKit.tr(
                        "Subido: ${formatDate(file.createdAtSec)}") +
                        "\n")
                } else {
                    // Sin captura conocida no se disfraza la subida.
                    append(UiKit.tr(
                        "Fecha de subida: " +
                            formatDate(file.createdAtSec)) + "\n")
                }
                // Fuente de la fecha de la línea de tiempo, en español:
                // EXIF/MediaStore/vídeo/PDF/nombre/modificación local/subida.
                append(UiKit.tr(
                    "Fuente de la fecha: " +
                        TakenSourceLabels.label(file.takenSource)) +
                    "\n")
                append(UiKit.tr(
                    "Origen/carpeta: " +
                        UiLogic.breadcrumb(file.folder)) + "\n")
                append(UiKit.tr(
                    "Actualizado: ${formatDate(file.updatedAtSec)}") +
                    "\n")
                append(UiKit.tr(
                    "Favorito: " +
                        if (file.favorite) "sí" else "no") + "\n")
                append(UiKit.tr(
                    if (file.versionCount > 0) {
                        "Versión: ${file.versionNo} de " +
                            "${file.versionCount} en el historial"
                    } else {
                        "Versión: ${file.versionNo}"
                    }) + "\n")
                append(UiKit.tr(
                    if (file.backedUpAtSec != null) {
                        "Copia externa: confirmada el " +
                            formatDate(file.backedUpAtSec)
                    } else {
                        "Copia externa: pendiente"
                    }))
                if (file.trashed) {
                    append("\n" + UiKit.tr(
                        "En la papelera desde " +
                            formatDate(file.deletedAtSec ?: 0)))
                }
            },
            14f, topMarginDp = 6
        ))
        content.addView(metaCard)
        if (file.sha256.isNotBlank()) {
            content.addView(activity.secondaryButton(
                "Copiar SHA-256 completo"
            ) {
                val clipboard = activity.getSystemService(
                    android.content.Context.CLIPBOARD_SERVICE
                ) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "SHA-256", file.sha256))
                toast("SHA-256 copiado.")
            })
        }
        if (file.isImage && !file.trashed) {
            val lat = file.locationLat
            val lon = file.locationLon
            if (lat != null && lon != null) {
                content.addView(activity.label(
                    "Ubicación EXIF: " +
                        DetailLogic.locationText(lat, lon),
                    14f, topMarginDp = 10
                ))
                content.addView(activity.secondaryButton(
                    "Copiar coordenadas"
                ) {
                    val clipboard = activity.getSystemService(
                        android.content.Context.CLIPBOARD_SERVICE
                    ) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText(
                            "Ubicación EXIF",
                            DetailLogic.locationText(lat, lon)))
                    toast("Coordenadas copiadas.")
                })
            } else {
                content.addView(activity.secondaryButton(
                    "Ver ubicación EXIF (opcional)"
                ) {
                    confirm(
                        "Ubicación EXIF",
                        "Se leerá la ubicación guardada en la foto " +
                            "solo ahora, en tu red local. No se " +
                            "guarda en el servidor ni se incluye en " +
                            "enlaces compartidos."
                    ) {
                        runAction("Ubicación consultada.") {
                            val fresh = repository
                                .fileWithLocation(file.id)
                            ui {
                                if (fresh.locationLat == null) {
                                    toast(
                                        "Esta foto no guarda " +
                                            "ubicación EXIF.")
                                }
                                detailLoadedForId = file.id
                                showDetail(fresh)
                            }
                        }
                    }
                })
            }
        }
        if (!file.trashed) content.addView(albumsSection(file))
        if (!file.trashed) content.addView(annotationsSection(file))

        if (!file.trashed) {
            content.addView(activity.label("Acciones", 16f, bold = true, topMarginDp = 18))
            content.addView(activity.secondaryButton(
                if (file.favorite) "Quitar de favoritos" else "Marcar favorito",
                R.drawable.ic_star
            ) {
                runAction(if (file.favorite) "Quitado de favoritos." else "Marcado favorito.") {
                    val updated = repository.setFavorite(file, !file.favorite)
                    ui {
                        updateFile(updated)
                        detailLoadedForId = null
                        showDetail(updated)
                    }
                }
            })
            content.addView(activity.secondaryButton("Renombrar") { promptRenameFile(file) })
            content.addView(activity.secondaryButton("Mover a carpeta", R.drawable.ic_folder) { promptMoveFile(file) })
            if (PlayerLogic.isPlayable(file.name, file.mime)) {
                content.addView(activity.primaryButton("Reproducir", R.drawable.ic_play) { playInternal(file) })
            }
            if (MotionLogic.isPlayable(file)) {
                content.addView(activity.primaryButton(
                    I18n.t("motion.play"), R.drawable.ic_play
                ) { playMotion(file) })
            }
            if (file.isPdf) {
                content.addView(activity.primaryButton("Ver PDF") { viewPdfInternal(file) })
            }
            if ((file.isVideo || file.isPdf) &&
                (!file.hasThumbnail || !file.hasPreview)
            ) {
                content.addView(
                    activity.secondaryButton("Generar miniatura") { generateThumbnail(file) }
                )
            }
            content.addView(activity.secondaryButton(
                if (file.isMotion) I18n.t("motion.save_original")
                else "Guardar copia…",
                R.drawable.ic_download) { saveCopy(file) })
            if (MotionLogic.isPlayable(file)) {
                content.addView(activity.secondaryButton(
                    I18n.t("motion.save_video"), R.drawable.ic_download
                ) { saveCopy(file, motion = true) })
            }
            if (file.isImage) {
                content.addView(activity.secondaryButton(
                    "Editar (no destructivo)") {
                    es.redmidrive.app.c2.ImageEditor.open(
                        activity, repository, file) {
                        detailLoadedForId = null
                        refresh()
                    }
                }.apply {
                    contentDescription =
                        "Editar imagen sin tocar el original: " +
                        "recorte, rotación y ajustes; guarda " +
                        "versión o copia"
                })
            }
            if (!file.isImage) {
                content.addView(
                    activity.secondaryButton("Abrir con app externa") { openExternal(file) }
                )
            }
            content.addView(activity.primaryButton(
                "Compartir temporal (Wi-Fi)", R.drawable.ic_share) {
                SharingUi.promptShare(
                    activity, repository, ShareTargetType.FILE,
                    file.id, file.name)
            })
            content.addView(activity.secondaryButton(
                I18n.t("motion.share_original"), R.drawable.ic_share
            ) { shareOriginal(file) })
            if (MotionLogic.isPlayable(file)) {
                content.addView(activity.secondaryButton(
                    I18n.t("motion.share_video"), R.drawable.ic_share
                ) { shareMotion(file) })
            }
            content.addView(activity.label("Zona de riesgo", 16f, bold = true, topMarginDp = 22))
            content.addView(activity.caption(
                "Enviar a la papelera no borra el archivo: podrás restaurarlo."
            ))
            content.addView(activity.dangerButton("Enviar a la papelera") {
                confirm(
                    "Enviar a la papelera",
                    "«${file.name}» dejará de verse en la galería. Podrás restaurarlo desde la papelera."
                ) {
                    runAction("Enviado a la papelera.") {
                        repository.trash(file)
                        ui {
                            removeFile(file.id)
                            hideDetail()
                        }
                    }
                }
            })
        } else {
            content.addView(activity.label("Acciones", 16f, bold = true, topMarginDp = 18))
            content.addView(activity.primaryButton("Restaurar") {
                runAction("Archivo restaurado.") {
                    val restored = repository.restore(file)
                    ui {
                        removeFile(file.id)
                        hideDetail()
                        toast("Restaurado: ${restored.name}")
                    }
                }
            })
            content.addView(activity.label("Zona de riesgo", 16f, bold = true, topMarginDp = 22))
            content.addView(activity.caption(
                "El borrado definitivo no se puede deshacer."
            ))
            content.addView(activity.dangerButton("Borrar definitivamente") {
                confirm(
                    "Borrar definitivamente",
                    "«${file.name}» se purgará de NestStore y no podrá restaurarse. " +
                        "Si otro archivo comparte el mismo contenido, el objeto físico se conserva."
                ) {
                    runAction("Archivo purgado.") {
                        repository.purge(file)
                        ui {
                            removeFile(file.id)
                            hideDetail()
                        }
                    }
                }
            })
        }

        detailContainer.removeAllViews()
        detailContainer.addView(content)
        detailContainer.visibility = View.VISIBLE
        listContainer.visibility = View.GONE
        syncUploadFab(animated = false)
        // El listado no trae álbumes: el detalle se recarga una vez
        // por archivo para mostrarlos (y la fecha de captura real).
        if (detailLoadedForId != file.id && detailFetchForId != file.id) {
            detailFetchForId = file.id
            thread {
                val fresh = runCatching { repository.file(file.id) }
                    .getOrNull()
                ui {
                    if (detailFetchForId == file.id) {
                        detailFetchForId = null
                    }
                    if (fresh != null && detailFile?.id == file.id &&
                        detailContainer.visibility == View.VISIBLE
                    ) {
                        detailLoadedForId = file.id
                        updateFile(fresh)
                        showDetail(fresh)
                    }
                }
            }
        }
    }

    /**
     * Sección Álbumes del detalle: chips de los álbumes actuales
     * (tocar = abrir o quitar), añadir con selector + crear nuevo.
     */
    private fun albumsSection(file: DriveFile): LinearLayout {
        val card = activity.card(topMarginDp = 14)
        card.addView(activity.label(
            "Álbumes", 16f, bold = true, topMarginDp = 0
        ))
        if (file.albums.isEmpty()) {
            card.addView(activity.caption(
                if (detailLoadedForId == file.id) {
                    "Este archivo no está en ningún álbum."
                } else {
                    "Cargando álbumes…"
                }
            ))
        } else {
            val chipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, activity.dp(4), 0)
            }
            for (album in file.albums) {
                chipRow.addView(
                    activity.chip(album.name, true) {
                        albumRefMenu(file, album)
                    }.apply {
                        contentDescription =
                            "Álbum ${album.name}. Tocar para abrir o quitar."
                    }
                )
            }
            card.addView(
                android.widget.HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    isHorizontalFadingEdgeEnabled = false
                    setFadingEdgeLength(0)
                    overScrollMode = View.OVER_SCROLL_NEVER
                    addView(chipRow)
                }
            )
        }
        card.addView(activity.secondaryButton(
                "Añadir a álbum (ya en el Drive)") {
            promptAddToAlbum(listOf(file.id)) { message ->
                toast(message)
                detailLoadedForId = null
                showDetail(file)
            }
        })
        return card
    }

    /**
     * Etiquetas, comentarios y versiones del detalle (v1.20.0).
     * Tocar una etiqueta la quita con confirmación; restaurar una
     * versión no pierde la actual; la nueva versión explícita va
     * por el selector de MainActivity.
     */
    private fun annotationsSection(file: DriveFile): LinearLayout {
        val card = activity.card(topMarginDp = 14)
        card.addView(activity.label(
            "Etiquetas", 16f, bold = true, topMarginDp = 0))
        if (file.tags.isEmpty()) {
            card.addView(activity.caption(
                "Sin etiquetas. Se puede buscar y filtrar por ellas."))
        } else {
            val chipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (tag in file.tags) {
                chipRow.addView(
                    activity.chip("#${tag.name}", true) {
                        confirm(
                            "Quitar etiqueta",
                            "Se quitará «#${tag.name}» de «${file.name}»."
                        ) {
                            thread {
                                runCatching {
                                    repository.removeTags(
                                        "file", file.id, listOf(tag.name))
                                }.onSuccess { updated ->
                                    ui {
                                        val fresh =
                                            file.copy(tags = updated)
                                        updateFile(fresh)
                                        detailLoadedForId = file.id
                                        showDetail(fresh)
                                        toast("Etiqueta quitada.")
                                    }
                                }.onFailure {
                                    ui {
                                        toast(UiLogic.friendlyError(
                                            it.message))
                                    }
                                }
                            }
                        }
                    }.apply {
                        contentDescription =
                            "Etiqueta ${tag.name}. Tocar para quitar."
                    })
            }
            card.addView(
                android.widget.HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow)
                })
        }
        card.addView(activity.secondaryButton("Añadir etiquetas") {
            MoreDriveBUi.promptAddTags(
                activity, "Etiquetas de «${file.name}»"
            ) { tags ->
                thread {
                    runCatching {
                        repository.addTags("file", file.id, tags)
                    }.onSuccess { updated ->
                        ui {
                            val fresh = file.copy(tags = updated)
                            updateFile(fresh)
                            detailLoadedForId = file.id
                            showDetail(fresh)
                            toast("Etiquetas guardadas.")
                        }
                    }.onFailure {
                        ui { toast(UiLogic.friendlyError(it.message)) }
                    }
                }
            }
        })
        card.addView(activity.secondaryButton(
            "Comentarios (${file.commentCount})"
        ) {
            MoreDriveBUi.showComments(
                activity, repository, "file", file.id, file.name,
                ::toast) {
                detailLoadedForId = null
                showDetail(file)
            }
        })
        // Análisis local (v1.25.0): OCR + etiquetas sugeridas
        // editables, separadas de las manuales de arriba.
        card.addView(activity.label(
            "Análisis local", 16f, bold = true, topMarginDp = 16))
        card.addView(activity.caption(
            "Texto OCR y etiquetas automáticas calculados en " +
                "este teléfono (opt-in en Ajustes). Las sugeridas " +
                "puedes aceptarlas o rechazarlas; no se mezclan " +
                "con tus etiquetas."))
        if (!file.ocrSnippet.isNullOrBlank()) {
            card.addView(activity.caption(
                "Coincidencia de búsqueda: «${file.ocrSnippet}»"))
        }
        card.addView(activity.secondaryButton(
            "Ver texto y etiquetas automáticas"
        ) { showFileAnalysis(file) })
        card.addView(activity.label(
            "Versiones", 16f, bold = true, topMarginDp = 16))
        card.addView(activity.caption(
            "Actual: versión ${file.versionNo}. La subida manual " +
                "con el mismo nombre en la misma carpeta crea " +
                "versión; la automática de fotos no."))
        card.addView(activity.secondaryButton("Ver historial") {
            MoreDriveBUi.showVersions(
                activity, repository, file, ::toast,
                onRestored = { updated ->
                    updateFile(updated)
                    detailLoadedForId = null
                    showDetail(updated)
                },
                onDownload = { version ->
                    downloadVersionCopy(file, version)
                })
        })
        card.addView(activity.secondaryButton(
            "Subir nueva versión…"
        ) { onNewVersionClick(file) })
        val cached = runCatching {
            offlineCache.entries().firstOrNull { it.fileId == file.id }
        }.getOrNull()
        if (cached != null) {
            card.addView(activity.caption(
                "Sin conexión: en caché offline (" +
                    formatBytes(cached.cachedBytes) +
                    "). No es copia de seguridad."))
        }
        return card
    }

    /** Diálogo OCR + etiquetas sugeridas con aceptar/rechazar. */
    private fun showFileAnalysis(file: DriveFile) {
        toast("Leyendo análisis local…")
        thread {
            val analysis = runCatching {
                repository.fileAnalysis(file.id)
            }.getOrElse {
                ui {
                    toast("Sin análisis: " +
                        UiLogic.friendlyError(it.message) +
                        " (¿servidor anterior a 1.19.0?)")
                }
                return@thread
            }
            ui {
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        activity.dp(20), activity.dp(8),
                        activity.dp(20), activity.dp(8))
                }
                container.addView(activity.label(
                    "Texto en la imagen (OCR)", 15f, bold = true,
                    topMarginDp = 0))
                container.addView(activity.caption(
                    when {
                        analysis.ocrText.isNotBlank() ->
                            analysis.ocrText.take(2000)
                        analysis.ocrStatus == "error" ->
                            "El OCR falló en esta imagen; se " +
                                "reintentará en el próximo pase."
                        else ->
                            "Pendiente: activa OCR en Ajustes → " +
                                "Análisis local y pulsa «Analizar " +
                                "ahora» (Wi-Fi/cargando)."
                    }).apply { setTextIsSelectable(true) })
                container.addView(activity.label(
                    "Etiquetas automáticas", 15f, bold = true,
                    topMarginDp = 14))
                if (analysis.autoLabels.isEmpty()) {
                    container.addView(activity.caption(
                        "Sin sugerencias todavía (opt-in en " +
                            "Ajustes → Análisis local)."))
                }
                lateinit var dialog: AlertDialog
                for (label in analysis.autoLabels) {
                    container.addView(activity.label(
                        "${label.label} · " +
                            "${(label.confidence * 100).toInt()} % · " +
                            label.statusLabel,
                        14f, topMarginDp = 8))
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    fun decide(decision: String, doneText: String) {
                        thread {
                            runCatching {
                                repository.decideAutoLabel(
                                    file.id, label.label, decision)
                            }.onSuccess {
                                ui {
                                    toast(doneText)
                                    dialog.dismiss()
                                    showFileAnalysis(file)
                                }
                            }.onFailure {
                                ui {
                                    toast(UiLogic.friendlyError(
                                        it.message))
                                }
                            }
                        }
                    }
                    if (label.status != "accepted") {
                        row.addView(activity.secondaryButton(
                            "Aceptar «${label.label}»"
                        ) {
                            decide("accepted",
                                "Etiqueta «${label.label}» aceptada.")
                        })
                    }
                    if (label.status != "rejected") {
                        row.addView(activity.secondaryButton(
                            "Rechazar «${label.label}»"
                        ) {
                            decide("rejected",
                                "Etiqueta «${label.label}» rechazada: " +
                                    "no volverá a sugerirse.")
                        })
                    }
                    container.addView(row)
                }
                val scroll = android.widget.ScrollView(activity).apply {
                    addView(container)
                }
                dialog = AlertDialog.Builder(activity)
                    .setTitle("Análisis local de «${file.name}»")
                    .setView(scroll)
                    .setPositiveButton("Cerrar", null)
                    .create()
                dialog.showTranslated()
            }
        }
    }

    /** Descarga una versión a caché verificada y la comparte/abre. */
    private fun downloadVersionCopy(file: DriveFile, version: FileVersion) {
        toast("Descargando versión ${version.versionNo}…")
        thread {
            try {
                val dir = File(
                    activity.cacheDir, "shared/${file.id}-v" +
                        version.versionNo).apply { mkdirs() }
                val safeName = file.name
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .ifEmpty { "archivo" }
                val target = File(dir, safeName)
                target.outputStream().use { out ->
                    repository.downloadVersion(
                        file.id, version.id, out)
                }
                val sha = OfflineCache.sha256(target)
                if (target.length() != version.size ||
                    sha != version.sha256.lowercase()
                ) {
                    target.delete()
                    throw DriveException(
                        0, "La versión descargada no coincide con " +
                            "su SHA-256; no se comparte.")
                }
                val uri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider", target)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = file.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ui {
                    activity.startActivity(Intent.createChooser(
                        intent,
                        "Compartir versión ${version.versionNo} " +
                            "de ${file.name}"))
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "versiones", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
            }
        }
    }

    private fun albumRefMenu(file: DriveFile, album: AlbumRef) {
        AlertDialog.Builder(activity)
            .setTitle(album.name)
            .setItems(arrayOf("Abrir álbum", "Quitar de este álbum")) {
                    _, which ->
                when (which) {
                    0 -> {
                        hideDetail()
                        openAlbum(
                            albumsCache.firstOrNull { it.id == album.id }
                                ?: Album(id = album.id, name = album.name)
                        )
                    }
                    1 -> confirm(
                        "Quitar del álbum",
                        "«${file.name}» saldrá de «${album.name}». " +
                            "El archivo se conserva en el Drive."
                    ) {
                        runAction("Quitado de «${album.name}».") {
                            repository.removeFilesFromAlbum(
                                album.id, listOf(file.id)
                            )
                            ui {
                                detailLoadedForId = file.id
                                showDetail(
                                    file.copy(
                                        albums = file.albums.filter {
                                            it.id != album.id
                                        }
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }


    // ---- Visor de foto entera (v1.63.0) ----

    private fun openPhotoViewer(file: DriveFile) {
        stopInlineMotion(release = true)
        val context = PhotoViewerLogic.contextPhotos(
            adapter.currentFiles(), { it.isImage }, { it.trashed })
        viewerFiles = if (context.any { it.id == file.id }) {
            context
        } else {
            listOf(file)
        }
        viewerIndex = viewerFiles.indexOfFirst { it.id == file.id }
            .coerceAtLeast(0)
        val overlay = viewerOverlay ?: buildPhotoViewer()
        overlay.visibility = View.VISIBLE
        root.bringChildToFront(overlay)
        showViewerFile()
    }

    private fun buildPhotoViewer(): FrameLayout {
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
        }
        val image = ZoomableImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            onSingleTap = { closePhotoViewer() }
            onSwipe = { direction -> viewerSwipe(direction) }
            onLongPressStart = { startViewerMotion() }
            onLongPressEnd = { stopViewerMotion() }
        }
        viewerImage = image
        overlay.addView(image)
        val video = VideoView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
        }
        viewerVideo = video
        overlay.addView(video)
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(0x66000000)
            setPadding(activity.dp(8), activity.dp(6),
                activity.dp(12), activity.dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP)
        }
        val close = TextView(activity).apply {
            text = "✕"
            textSize = 20f
            setTextColor(android.graphics.Color.WHITE)
            setPadding(activity.dp(12), activity.dp(6),
                activity.dp(12), activity.dp(6))
            contentDescription = I18n.t("viewer.close")
            isClickable = true
            setOnClickListener { closePhotoViewer() }
        }
        controls.addView(close)
        val title = TextView(activity).apply {
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        viewerTitle = title
        controls.addView(title)
        viewerControls = controls
        overlay.addView(controls)
        viewerOverlay = overlay
        root.addView(overlay)
        return overlay
    }

    private fun showViewerFile() {
        val file = viewerFiles.getOrNull(viewerIndex) ?: return
        stopViewerMotion()
        viewerImage?.resetZoom()
        viewerImage?.contentDescription =
            file.name + ". " + I18n.t("viewer.hint") +
                if (MotionLogic.isPlayable(file)) {
                    " " + I18n.t("motion.hold_hint")
                } else {
                    ""
                }
        viewerTitle?.text = file.name + " · " + I18n.t(
            "viewer.counter",
            (viewerIndex + 1).toString(),
            viewerFiles.size.toString())
        viewerControls?.visibility = View.VISIBLE
        viewerControls?.removeCallbacks(viewerHideControls)
        viewerControls?.postDelayed(viewerHideControls, 2500)
        viewerImage?.let { image ->
            imageLoader.load(
                image, file, DriveClient.ImageKind.PREVIEW,
                placeholderRes = android.R.drawable.ic_menu_gallery,
                targetPx = 2048)
        }
    }

    private fun viewerSwipe(direction: Int) {
        val next = PhotoViewerLogic.neighborIndex(
            viewerIndex, direction, viewerFiles.size)
        if (next == viewerIndex) return
        viewerIndex = next
        showViewerFile()
    }

    private fun closePhotoViewer(syncDetail: Boolean = true) {
        val overlay = viewerOverlay ?: return
        if (overlay.visibility != View.VISIBLE) return
        stopViewerMotion()
        viewerControls?.removeCallbacks(viewerHideControls)
        overlay.visibility = View.GONE
        // El detalle de detrás sigue a la foto que estabas viendo.
        val current = viewerFiles.getOrNull(viewerIndex)
        if (syncDetail && current != null && detailFile?.id != current.id &&
            detailContainer.visibility == View.VISIBLE) {
            showDetail(current)
        }
    }

    private fun startViewerMotion() {
        val file = viewerFiles.getOrNull(viewerIndex) ?: return
        if (!MotionLogic.isPlayable(file)) return
        viewerMotionPlaying = true
        val cached = motionTarget?.takeIf { it.first == file.id }
            ?.second
        if (cached != null) {
            playViewerMotion(file, cached.first, cached.second)
            return
        }
        thread {
            try {
                val target = repository.motionStreamTarget(file)
                ui {
                    motionTarget = file.id to target
                    if (viewerMotionPlaying &&
                        viewerFiles.getOrNull(viewerIndex)?.id ==
                        file.id) {
                        playViewerMotion(
                            file, target.first, target.second)
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "motion", e)
                ui {
                    viewerMotionPlaying = false
                    toast(I18n.t(
                        "motion.play_failed", e.message ?: ""))
                }
            }
        }
    }

    private fun playViewerMotion(
        file: DriveFile, url: String, headers: Map<String, String>
    ) {
        val video = viewerVideo ?: return
        video.setOnPreparedListener {
            if (viewerMotionPlaying) {
                video.visibility = View.VISIBLE
                video.start()
            }
        }
        video.setOnCompletionListener {
            if (viewerMotionPlaying) {
                runCatching { video.seekTo(0); video.start() }
            }
        }
        video.setOnErrorListener { _, what, extra ->
            stopViewerMotion()
            toast(I18n.t("motion.play_failed", "$what/$extra"))
            true
        }
        video.setVideoURI(Uri.parse(url), headers)
    }

    private fun stopViewerMotion() {
        viewerMotionPlaying = false
        val video = viewerVideo ?: return
        runCatching {
            if (video.isPlaying) video.pause()
            video.stopPlayback()
        }
        video.visibility = View.GONE
    }

    private fun hideDetail() {
        runCatching { closePhotoViewer(syncDetail = false) }
        runCatching { stopInlineMotion(release = true) }
        runCatching { playerScreen?.release() }
        runCatching { pdfScreen?.release() }
        duplicateCompare = null
        detailFile = null
        detailLoadedForId = null
        detailContainer.visibility = View.GONE
        listContainer.visibility = View.VISIBLE
        showChrome()
        applyResponsive()
    }

    /**
     * Retroceder un paso en la pila de Galería (v1.39.0). Lo usan el
     * atrás del sistema y pulsar el icono inferior Galería estando ya
     * en Galería: detalle -> cuadrícula, carpeta -> padre (`cd ..`),
     * álbum -> lista, vista -> Inicio. En Inicio se consume el paso
     * subiendo arriba: nunca se sale de la app por accidente.
     */
    fun handleBack(): Boolean {
        if (viewerOverlay?.visibility == View.VISIBLE) {
            closePhotoViewer()
            return true
        }
        val folderLevel = when (filter.folder) {
            FolderSelection.All ->
                GalleryBackNavigation.FolderLevel.ALL
            FolderSelection.Root ->
                GalleryBackNavigation.FolderLevel.ROOT
            is FolderSelection.Specific ->
                GalleryBackNavigation.FolderLevel.SPECIFIC
        }
        val action = GalleryBackNavigation.backAction(
            GalleryBackNavigation.State(
                view = view,
                detailOpen =
                    detailContainer.visibility == View.VISIBLE,
                playerOpen = playerScreen?.isShowing == true,
                pdfOpen = pdfScreen?.isShowing == true,
                selectionActive = selection.active,
                albumOpen = openAlbum != null,
                folderLevel = folderLevel,
                folderPath = (filter.folder as?
                    FolderSelection.Specific)?.folder?.path ?: "",
                searchActive = searchQuery.isNotBlank(),
                advancedFiltersActive = advanced.isActive
            )
        )
        when (action) {
            GalleryBackNavigation.Action.CLOSE_PDF ->
                pdfScreen?.close()
            GalleryBackNavigation.Action.CLOSE_PLAYER ->
                playerScreen?.close()
            GalleryBackNavigation.Action.CLOSE_DETAIL -> hideDetail()
            GalleryBackNavigation.Action.CLEAR_SELECTION ->
                clearSelection()
            GalleryBackNavigation.Action.CLEAR_SEARCH -> {
                searchQuery = ""
                if (::searchField.isInitialized) searchField.setText("")
                filter = filter.copy(query = "")
                syncToolButtons()
                refresh()
            }
            GalleryBackNavigation.Action.CLEAR_ADVANCED_FILTERS -> {
                advanced = AdvancedSearch()
                syncToolButtons()
                refresh()
            }
            GalleryBackNavigation.Action.FOLDER_PARENT -> {
                val specific = (filter.folder as?
                    FolderSelection.Specific)?.folder
                val parentPath = specific?.let {
                    GalleryBackNavigation.parentFolderPath(it.path)
                }
                val parent = parentPath?.let {
                    FolderTree.ancestorByPath(foldersCache, it)
                }
                selectFolder(
                    if (parent != null) {
                        FolderSelection.Specific(parent)
                    } else {
                        FolderSelection.All
                    }
                )
            }
            GalleryBackNavigation.Action.FOLDER_ALL ->
                selectFolder(FolderSelection.All)
            GalleryBackNavigation.Action.CLOSE_ALBUM -> closeAlbum()
            GalleryBackNavigation.Action.GO_HOME ->
                selectView(GalleryView.HOME)
            GalleryBackNavigation.Action.AT_HOME -> {
                showChrome()
                if (::galleryList.isInitialized &&
                    galleryListAdapter.count > 0
                ) {
                    galleryList.smoothScrollToPosition(0)
                }
            }
        }
        return true
    }

    /** Pulsar Galería estando ya en Galería = retroceder una vez. */
    fun onGalleryReselected() {
        handleBack()
    }

    private fun promptRenameFile(file: DriveFile) {
        val field = activity.input("Nombre", file.name)
        AlertDialog.Builder(activity)
            .setTitle("Renombrar")
            .setView(activity.dialogField(field))
            .setPositiveButton("Renombrar") { _, _ ->
                val name = field.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                runAction("Renombrado.") {
                    val updated = repository.rename(file, name)
                    ui {
                        updateFile(updated)
                        detailLoadedForId = null
                        showDetail(updated)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun promptMoveFile(file: DriveFile) {
        withFolders { folders ->
            val destinations = FolderTree.destinationFolders(folders)
            val labels = mutableListOf("Raíz")
            labels += destinations.map { FolderTree.destinationLabel(it) }
            labels += "＋ Nueva carpeta"
            AlertDialog.Builder(activity)
                .setTitle("Mover a carpeta")
                .setItems(labels.toTypedArray()) { _, which ->
                    when {
                        which == 0 -> moveFile(file, null)
                        which in 1..destinations.size ->
                            moveFile(file, destinations[which - 1])
                        else -> promptCreateFolder { created -> moveFile(file, created) }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .showSafe()
        }
    }

    private fun moveFile(file: DriveFile, folder: DriveFolder?) {
        runAction("Movido a ${folder?.path ?: "Raíz"}.") {
            val updated = repository.move(file, folder)
            ui {
                updateFile(updated)
                detailLoadedForId = null
                showDetail(updated)
            }
        }
    }

/** Descarga el original a caché (compartir/abrir) verificando el hash. */
    private fun downloadToCache(file: DriveFile): File {
        val dir = File(activity.cacheDir, "shared/${file.id}").apply { mkdirs() }
        val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifEmpty { "archivo" }
        val target = File(dir, safeName)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        target.outputStream().use { raw ->
            DigestOutputStream(raw, digest).use { out ->
                repository.downloadOriginal(file, out) { done, _ -> written = done }
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (written != file.size ||
            (file.sha256.isNotEmpty() && sha != file.sha256.lowercase())
        ) {
            target.delete()
            throw DriveException(
                0, "La descarga no coincide con el SHA-256 del servidor; " +
                    "no se comparte ni se abre."
            )
        }
        return target
    }

    /** Streaming Range autenticado; la frase va en cabecera, no en la URL. */
    private fun playInternal(file: DriveFile) {
        toast("Conectando con el servidor…")
        thread {
            try {
                val (url, headers) = repository.streamTarget(file)
                ui { ensurePlayer().show(file, url, headers) }
            } catch (e: Throwable) {
                CrashLog.record(activity, "reproductor", e)
                ui { toast("No se pudo reproducir: ${e.message}") }
            }
        }
    }

    /** Botón «Reproducir movimiento»: reproductor completo, Range autenticado. */
    private fun playMotion(file: DriveFile) {
        toast("Conectando con el servidor…")
        thread {
            try {
                val (url, headers) = repository.motionStreamTarget(file)
                ui {
                    ensurePlayer().show(
                        file, url, headers,
                        title = I18n.t("motion.badge") + " · " + file.name,
                        streamKey = file.id + ":motion"
                    )
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "motion", e)
                ui { toast(I18n.t("motion.play_failed", e.message ?: "")) }
            }
        }
    }

    /**
     * Pulsación larga sobre la foto: reproduce el MP4 incrustado en
     * streaming Range sobre la preview, en bucle mientras se mantiene.
     * Al soltar, [stopInlineMotion] pausa y vuelve la foto.
     */
    private fun startInlineMotion(file: DriveFile) {
        motionHold = MotionLogic.onLongPress(motionHold)
        if (!motionHold.playing) return
        val cached = motionTarget?.takeIf { it.first == file.id }?.second
        if (cached != null) {
            playInlineMotion(file, cached.first, cached.second)
            return
        }
        thread {
            try {
                val target = repository.motionStreamTarget(file)
                ui {
                    motionTarget = file.id to target
                    // Solo si el dedo sigue apoyado y el detalle es este.
                    if (motionHold.playing && detailFile?.id == file.id) {
                        playInlineMotion(file, target.first, target.second)
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "motion", e)
                ui {
                    motionHold = MotionLogic.onUpOrCancel(motionHold)
                    toast(I18n.t("motion.play_failed", e.message ?: ""))
                }
            }
        }
    }

    private fun playInlineMotion(
        file: DriveFile,
        url: String,
        headers: Map<String, String>
    ) {
        val video = motionVideoView ?: return
        (video.parent as? ViewGroup)
            ?.requestDisallowInterceptTouchEvent(true)
        if (motionUriForId == file.id) {
            video.visibility = View.VISIBLE
            runCatching { video.seekTo(0); video.start() }
            return
        }
        motionUriForId = file.id
        video.setOnPreparedListener {
            if (motionHold.playing && detailFile?.id == file.id) {
                video.visibility = View.VISIBLE
                video.start()
            }
        }
        video.setOnCompletionListener {
            // Bucle mientras se mantiene pulsado.
            if (motionHold.playing) {
                runCatching { video.seekTo(0); video.start() }
            }
        }
        video.setOnErrorListener { _, what, extra ->
            motionUriForId = null
            stopInlineMotion()
            toast(I18n.t("motion.play_failed", "$what/$extra"))
            true
        }
        // La credencial va en cabecera, nunca en la URL.
        video.setVideoURI(Uri.parse(url), headers)
    }

    /** Pausa el movimiento inline y restaura la foto; [release] libera. */
    private fun stopInlineMotion(release: Boolean = false) {
        motionHold = MotionLogic.onUpOrCancel(motionHold)
        val video = motionVideoView ?: return
        (video.parent as? ViewGroup)
            ?.requestDisallowInterceptTouchEvent(false)
        runCatching {
            if (video.isPlaying) video.pause()
            if (release) video.stopPlayback() else video.seekTo(0)
        }
        video.visibility = View.GONE
        if (release) {
            motionVideoView = null
            motionUriForId = null
        }
    }

    /** Descarga el vídeo extraído a caché verificando el tamaño declarado. */
    private fun downloadMotionToCache(file: DriveFile): File {
        val dir = File(activity.cacheDir, "shared/${file.id}").apply { mkdirs() }
        val safeName = MotionLogic.videoFileName(file.name)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, safeName)
        var written = 0L
        target.outputStream().use { out ->
            repository.downloadMotion(file, out) { done, _ -> written = done }
        }
        if (!MotionLogic.lengthMatches(file, written)) {
            target.delete()
            throw DriveException(0, I18n.t("motion.mismatch"))
        }
        return target
    }

    private fun shareMotion(file: DriveFile) {
        toast(I18n.t("motion.downloading"))
        thread {
            try {
                val target = downloadMotionToCache(file)
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", target
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = MotionLogic.VIDEO_MIME
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ui {
                    activity.startActivity(
                        Intent.createChooser(
                            intent,
                            I18n.t("motion.share_title", file.name)
                        )
                    )
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "motion", e)
                ui { toast(I18n.t("motion.share_failed", e.message ?: "")) }
            }
        }
    }

    private fun viewPdfInternal(file: DriveFile) {
        ui { ensurePdfViewer().show(file) }
    }

    /**
     * Backfill de miniatura para archivos antiguos: descarga el original
     * a caché verificada solo si pesa <=50 MiB, genera y sube los
     * derivados que falten y borra la caché. Si pesa más, se explica que
     * se generará al resubir el archivo desde el teléfono (dedup).
     */
    private fun generateThumbnail(file: DriveFile) {
        when (ThumbnailLogic.backfillDecision(
            file.name, file.mime, file.size, file.hasThumbnail, file.hasPreview
        )) {
            ThumbnailLogic.BackfillDecision.TOO_LARGE -> {
                AlertDialog.Builder(activity)
                    .setTitle("Generar miniatura")
                    .setMessage(
                        "«${file.name}» pesa ${formatBytes(file.size)} y supera " +
                            "el límite de descarga para generar la miniatura " +
                            "(${formatBytes(ThumbnailLogic.BACKFILL_MAX_BYTES)}). " +
                            "La miniatura se generará automáticamente si vuelves " +
                            "a subir este archivo desde el teléfono (se detecta " +
                            "como duplicado y no se resube el original)."
                    )
                    .setPositiveButton("Entendido", null)
                    .showSafe()
                return
            }
            ThumbnailLogic.BackfillDecision.ALREADY_HAS -> {
                toast("Este archivo ya tiene miniatura y preview.")
                return
            }
            ThumbnailLogic.BackfillDecision.UNSUPPORTED -> {
                toast("Este tipo de archivo no tiene miniatura.")
                return
            }
            ThumbnailLogic.BackfillDecision.GENERATE -> Unit
        }
        toast("Descargando original para generar la miniatura…")
        thread {
            var cached: File? = null
            try {
                cached = downloadToCache(file)
                val result = DerivativeSync.uploadMissing(
                    activity, file.id, file,
                    ThumbnailGenerator.Source.FromFile(cached), file.name, file.mime,
                    getFile = { repository.file(it) },
                    uploadDerivative = { _, kind, bytes ->
                        repository.uploadDerivative(file, kind, bytes)
                    }
                )
                val updated = result.updatedFile
                ui {
                    if (result.error != null) {
                        toast("No se pudo generar la miniatura: ${result.error}")
                    } else if (updated != null) {
                        updateFile(updated)
                        detailLoadedForId = null
                        showDetail(updated)
                        toast("Miniatura generada y subida a NestStore.")
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "generar miniatura", e)
                ui { toast("No se pudo generar la miniatura: ${e.message}") }
            } finally {
                cached?.delete()
            }
        }
    }

    private fun shareOriginal(file: DriveFile) {
        toast("Descargando original…")
        thread {
            try {
                val target = downloadToCache(file)
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", target
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = file.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ui {
                    activity.startActivity(
                        Intent.createChooser(intent, "Compartir ${file.name}")
                    )
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "galería", e)
                ui { toast("No se pudo compartir: ${e.message}") }
            }
        }
    }

    /** Vídeo/PDF/etc.: descarga verificada a caché y ACTION_VIEW externo. */
    private fun openExternal(file: DriveFile) {
        toast("Descargando ${file.name} para abrirlo…")
        thread {
            try {
                val target = downloadToCache(file)
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", target
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, file.mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ui {
                    try {
                        activity.startActivity(
                            Intent.createChooser(intent, "Abrir ${file.name}")
                        )
                    } catch (e: Exception) {
                        toast(
                            "Ninguna app puede abrir ${file.typeLabel}. " +
                                "Usa «Guardar copia»."
                        )
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "galería", e)
                ui { toast("No se pudo abrir: ${e.message}") }
            }
        }
    }

    /**
     * «Guardar copia…»: destino SAF elegido por Adrian. Original con
     * hash verificado; con [motion], el vídeo extraído como MP4
     * verificado por tamaño declarado.
     */
    private fun saveCopy(file: DriveFile, motion: Boolean = false) {
        settings.pendingSaveFileId = file.id
        settings.pendingSaveMotion = motion
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (motion) {
                MotionLogic.VIDEO_MIME
            } else {
                file.mime.ifBlank { "application/octet-stream" }
            }
            putExtra(
                Intent.EXTRA_TITLE,
                if (motion) MotionLogic.videoFileName(file.name)
                else file.name
            )
        }
        try {
            activity.startActivityForResult(intent, REQ_CREATE_FILE)
        } catch (e: Exception) {
            settings.pendingSaveFileId = ""
            settings.pendingSaveMotion = false
            toast("No se pudo abrir el selector de destino: ${e.message}")
        }
    }

    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_CREATE_FILE) return
        val selectionIds = settings.pendingSaveSelectionIds
        if (selectionIds.isNotEmpty()) {
            settings.pendingSaveSelectionIds = emptyList()
            val zipUri: Uri? = data?.data
            if (resultCode != Activity.RESULT_OK || zipUri == null) {
                if (resultCode == Activity.RESULT_OK) {
                    toast("Guardado cancelado: no se recibió destino.")
                }
                return
            }
            writeSelectionZip(zipUri, selectionIds)
            return
        }
        val fileId = settings.pendingSaveFileId
        val motion = settings.pendingSaveMotion
        settings.pendingSaveFileId = ""
        settings.pendingSaveMotion = false
        val uri: Uri? = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null || fileId.isEmpty()) {
            if (resultCode == Activity.RESULT_OK) {
                toast("Guardado cancelado: no se recibió destino.")
            }
            return
        }
        toast("Descargando copia…")
        thread {
            try {
                val file = detailFile?.takeIf { it.id == fileId }
                    ?: repository.file(fileId)
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                val raw = activity.contentResolver.openOutputStream(uri, "wt")
                    ?: throw DriveException(0, "Android no permitió escribir en el destino.")
                raw.use { stream ->
                    DigestOutputStream(stream, digest).use { out ->
                        if (motion) {
                            repository.downloadMotion(file, out) { done, _ ->
                                written = done
                            }
                        } else {
                            repository.downloadOriginal(file, out) { done, _ ->
                                written = done
                            }
                        }
                    }
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                val verified = if (motion) {
                    MotionLogic.lengthMatches(file, written)
                } else {
                    written == file.size &&
                        (file.sha256.isEmpty() ||
                            sha == file.sha256.lowercase())
                }
                if (!verified) {
                    runCatching {
                        DocumentsContract.deleteDocument(
                            activity.contentResolver, uri
                        )
                    }
                    throw DriveException(
                        0, if (motion) {
                            I18n.t("motion.mismatch")
                        } else {
                            "La copia no coincide con el original " +
                                "(tamaño/SHA-256); se ha descartado."
                        }
                    )
                }
                ui {
                    toast(
                        if (motion) {
                            I18n.t(
                                "motion.saved",
                                MotionLogic.videoFileName(file.name)
                            )
                        } else {
                            "Copia guardada y verificada: ${file.name}"
                        }
                    )
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "guardar copia", e)
                ui { toast("No se pudo guardar la copia: ${e.message}") }
            }
        }
    }

    companion object {
        const val REQ_CREATE_FILE = 4101
    }

    private fun AlertDialog.Builder.showSafe() {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { showTranslated() }
            .onFailure { CrashLog.record(activity, "diálogo galería", it) }
    }

    private fun confirm(title: String, message: String, action: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Confirmar") { _, _ -> action() }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    /** Ejecuta una mutación en segundo plano con toast de éxito/error. */
    private fun runAction(successMessage: String, block: () -> Unit) {
        thread {
            try {
                block()
                ui { toast(successMessage) }
            } catch (e: Throwable) {
                CrashLog.record(activity, "galería", e)
                ui { toast(UiLogic.friendlyError(e.message)) }
            }
        }
    }

    /** Callbacks UI protegidos: un fallo de galería nunca cierra la app. */
    private fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                if (!activity.isDestroyed) block()
            } catch (t: Throwable) {
                CrashLog.record(activity, "galería UI", t)
                statusView.text = "Error en la galería: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    private fun toast(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            Toast.makeText(activity, UiKit.tr(message), Toast.LENGTH_LONG).show()
        }
    }
}

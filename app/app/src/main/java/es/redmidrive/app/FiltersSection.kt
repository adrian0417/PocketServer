package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.switchRow
import kotlin.concurrent.thread
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sync.UploadProgressPhase
import es.redmidrive.app.sync.UploadProgressSnapshot
import es.redmidrive.app.sync.UploadProgressStore

/**
 * Sección «Filtros de subida» (Ajustes): carpetas locales y formatos que
 * entran en la subida automática, con previsualización controlada antes
 * de incluir archivos antiguos.
 *
 * Nada se sube por tocar un interruptor: los filtros solo deciden los
 * candidatos del próximo escaneo. El histórico solo se activa tras
 * «Calcular» + confirmación con el resumen (pendientes/tamaño/desglose),
 * y se puede pausar sin borrar lo ya subido.
 */
class FiltersSection(
    private val activity: Activity,
    private val settings: Settings,
    private val onHistoricalConfirmed: () -> Unit,
    private val requestAudioPermission: () -> Unit,
    private val hasAudioPermission: () -> Boolean,
    private val toast: (String) -> Unit
) {
    private lateinit var summaryView: TextView
    private lateinit var folderHeaderSummary: TextView
    private lateinit var folderChevron: TextView
    private lateinit var folderHeader: LinearLayout
    private lateinit var folderBody: LinearLayout
    private lateinit var modeAllButton: Button
    private lateinit var modeOnlyButton: Button
    private lateinit var folderSearch: EditText
    private lateinit var folderList: LinearLayout
    private lateinit var formatList: LinearLayout
    private lateinit var previewView: TextView
    private lateinit var confirmButton: Button
    private lateinit var pauseButton: Button

    private var catalog: MediaCatalog.ScanResult? = null
    private var lastPreview: FilterPreview? = null
    private var catalogBusy = false
    private var previewBusy = false
    private var scanGeneration = 0
    /** Interruptores de carpeta vivos, para refrescar sin reconstruir. */
    private var folderSwitches: List<Pair<LocalFolderStat, Switch>> = emptyList()
    private var updatingFolderSwitches = false
    private var folderRowLimit = MAX_FOLDER_ROWS
    private lateinit var diagnosticView: TextView

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle("Filtros de subida"))
            val card = card()
            summaryView = label("", 14f, topMarginDp = 0)
            card.addView(summaryView)
            card.addView(caption(
                "Elige qué carpetas de este teléfono y qué formatos entran " +
                    "en la subida automática. Una exclusión siempre gana. " +
                    "Excluir algo ya subido no lo borra de NestStore, y permitir " +
                    "algo antes excluido lo deja entrar en el próximo escaneo."
            ))

            // Scaffold plegable (v1.12.2): cabecera compacta siempre
            // visible; modo/búsqueda/toggles solo al desplegar, para no
            // mostrar tanto contenido. Plegar no toca reglas ni escanea.
            // Medidas explícitas en cada hijo (v1.12.3): UiKit.label()
            // nace MATCH_PARENT y, usado como chevron en una fila
            // horizontal, dejaba los textos con ancho 0 envueltos en
            // miles de líneas (tarjeta vacía de pantalla completa).
            folderHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(
                    FolderFilterScaffoldLogic.HEADER_MIN_HEIGHT_DP
                )
                isClickable = true
                isFocusable = true
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                setOnClickListener { toggleFolderScaffold() }
            }
            folderHeader.addView(
                android.widget.ImageView(this).apply {
                    setImageResource(R.drawable.ic_folder)
                    contentDescription = null
                    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        dp(FolderFilterScaffoldLogic.ICON_SIZE_DP),
                        dp(FolderFilterScaffoldLogic.ICON_SIZE_DP)
                    ).apply {
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                }
            )
            val headerTexts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            }
            headerTexts.addView(
                label("Carpetas locales", 15f, bold = true, topMarginDp = 0)
                    .apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
            )
            folderHeaderSummary = caption("").apply {
                maxLines = FolderFilterScaffoldLogic.SUMMARY_MAX_LINES
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            headerTexts.addView(folderHeaderSummary)
            folderHeader.addView(headerTexts)
            folderChevron = label("", 20f, bold = true, topMarginDp = 0).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    dp(FolderFilterScaffoldLogic.CHEVRON_WIDTH_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            }
            folderHeader.addView(folderChevron)
            card.addView(folderHeader)
            folderBody = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            card.addView(folderBody)
            val modeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            modeAllButton = rowButton("Todas excepto…") {
                changeMode(FolderMode.ALL_EXCEPT)
            }
            modeOnlyButton = rowButton("Solo elegidas") {
                changeMode(FolderMode.ONLY_SELECTED)
            }
            modeRow.addView(modeAllButton)
            modeRow.addView(modeOnlyButton)
            folderBody.addView(modeRow)
            folderBody.addView(caption(
                "«Todas excepto…»: sube todo salvo las carpetas que apagues. " +
                    "«Solo elegidas»: solo sube las carpetas que enciendas. " +
                    "Apagar una carpeta apaga también sus subcarpetas."
            ))
            folderSearch = input("Buscar carpeta…")
            folderSearch.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    folderRowLimit = MAX_FOLDER_ROWS
                    renderFolders()
                }
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) = Unit
                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) = Unit
            })
            folderBody.addView(folderSearch)
            folderList = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            folderBody.addView(folderList)
            folderBody.addView(secondaryButton(
                "Actualizar carpetas y formatos", R.drawable.ic_refresh
            ) { loadCatalog(manual = true) })

            card.addView(label("Formatos", 15f, bold = true, topMarginDp = 16))
            card.addView(caption(
                "Enciende o apaga categorías completas y formatos concretos " +
                    "(p. ej. fuera HEIC o MKV). Audio, documentos, " +
                    "comprimidos y otros vienen desactivados. Los vídeos " +
                    "además necesitan su interruptor en «Subida automática»."
            ))
            formatList = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(formatList)

            card.addView(label(
                "Archivos antiguos (histórico)", 15f, bold = true, topMarginDp = 16
            ))
            card.addView(caption(
                "Calcula primero cuántos archivos antiguos cumplen los " +
                    "filtros, cuánto ocupan y cuántos ya están subidos. " +
                    "Solo tras confirmar se activa el histórico, por tandas " +
                    "con reanudación y deduplicación por SHA-256."
            ))
            previewView = label(
                "Pulsa «Calcular» para ver el resumen antes de subir nada.",
                14f, topMarginDp = 6
            )
            card.addView(previewView)
            card.addView(secondaryButton("Calcular previsualización") {
                calculatePreview()
            })
            confirmButton = primaryButton("Incluir antiguos según filtros…") {
                confirmHistorical()
            }
            confirmButton.isEnabled = false
            card.addView(confirmButton)
            pauseButton = secondaryButton("Pausar histórico") {
                pauseHistorical()
            }
            card.addView(pauseButton)
            card.addView(caption(
                "Pausar detiene las tandas históricas futuras; lo ya subido " +
                    "se queda y los archivos nuevos siguen su curso. " +
                    "Documentos/comprimidos solo se detectan si Android los " +
                    "expone en MediaStore; para un archivo concreto usa " +
                    "«Subir archivo…» en Sincronización."
            ))
            card.addView(label(
                "Diagnóstico de filtros", 15f, bold = true, topMarginDp = 16
            ))
            diagnosticView = label("", 12f, topMarginDp = 6).apply {
                setTextIsSelectable(true)
            }
            card.addView(diagnosticView)
            card.addView(secondaryButton("Copiar diagnóstico de filtros") {
                copyDiagnostic()
            })
            parent.addView(card)
        }
        applyFolderScaffold(animate = false)
        refreshSummary()
        renderFormats()
        renderFolders()
    }

    /**
     * Pliega/despliega el scaffold de carpetas. Solo presentación:
     * no guarda filtros, no escanea MediaStore y no toca reglas; al
     * desplegar se pinta desde el catálogo ya cargado.
     */
    private fun toggleFolderScaffold() {
        settings.filterFoldersExpanded =
            FolderFilterScaffoldLogic.toggled(settings.filterFoldersExpanded)
        applyFolderScaffold(animate = true)
        if (settings.filterFoldersExpanded) renderFolders()
    }

    private fun applyFolderScaffold(animate: Boolean) {
        if (!::folderBody.isInitialized) return
        val expanded = settings.filterFoldersExpanded
        folderChevron.text = FolderFilterScaffoldLogic.chevron(expanded)
        folderHeaderSummary.text =
            FolderFilterScaffoldLogic.headerSummary(settings.uploadFilters)
        folderHeader.contentDescription =
            FolderFilterScaffoldLogic.accessibilityLabel(
                settings.uploadFilters, expanded
            )
        if (expanded) {
            folderBody.visibility = View.VISIBLE
            if (animate) {
                folderBody.alpha = 0f
                folderBody.animate().alpha(1f).setDuration(150).start()
            } else {
                folderBody.alpha = 1f
            }
        } else {
            folderBody.animate().cancel()
            folderBody.visibility = View.GONE
        }
    }

    fun refreshSummary() {
        if (!::summaryView.isInitialized) return
        val config = settings.uploadFilters
        val historical = historicalStateText()
        summaryView.text = config.summary() + "\n" + historical +
            if (settings.filterDiagnostic.isNotEmpty()) {
                "\n" + settings.filterDiagnostic
            } else {
                ""
            }
        if (::pauseButton.isInitialized) {
            pauseButton.isEnabled = settings.includeExisting ||
                settings.includeExistingVideos ||
                settings.includeExistingAudio ||
                settings.includeExistingFiles
        }
        styleModeButtons()
        // Cabecera del scaffold al día tras cualquier cambio de reglas.
        if (::folderHeaderSummary.isInitialized) {
            applyFolderScaffold(animate = false)
        }
        refreshDiagnostic()
    }

    private fun refreshDiagnostic() {
        if (!::diagnosticView.isInitialized) return
        diagnosticView.text = UploadFilterLogic.diagnosticText(
            settings.uploadFilters,
            catalog?.folderStats().orEmpty().map { it.path },
            settings.filterLastAction.ifEmpty { "(sin acciones registradas)" }
        )
    }

    private fun copyDiagnostic() {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText(
                "Diagnóstico de filtros",
                diagnosticView.text.toString()
            )
        )
        toast("Diagnóstico de filtros copiado.")
    }

    /** Al entrar en Ajustes: resumen al día y catálogo si aún no hay. */
    fun onShown() {
        refreshSummary()
        if (catalog == null) loadCatalog()
    }

    /** Tras conceder un permiso: reescanear sin perder la selección. */
    fun reloadCatalog() {
        if (catalog != null) loadCatalog()
    }

    private fun historicalStateText(): String {
        val active = mutableListOf<String>()
        if (settings.includeExisting) active += "fotos"
        if (settings.includeExistingVideos) active += "vídeos"
        if (settings.includeExistingAudio) active += "audio"
        if (settings.includeExistingFiles) active += "documentos/otros"
        return if (active.isEmpty()) {
            "Histórico: no incluido (solo archivos nuevos)."
        } else {
            "Histórico incluido: ${active.joinToString(", ")} " +
                "(por tandas; puedes pausarlo abajo)."
        }
    }

    private fun styleModeButtons() {
        if (!::modeAllButton.isInitialized) return
        val mode = settings.uploadFilters.folderMode
        modeAllButton.text = if (mode == FolderMode.ALL_EXCEPT) {
            "✓ Todas excepto…"
        } else {
            "Todas excepto…"
        }
        modeOnlyButton.text = if (mode == FolderMode.ONLY_SELECTED) {
            "✓ Solo elegidas"
        } else {
            "Solo elegidas"
        }
    }

    private fun updateConfig(
        config: UploadFilterConfig,
        action: String = "cambio de filtros"
    ): Boolean {
        val saved = settings.saveUploadFilters(config)
        val stamp = java.text.SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT
        ).format(java.util.Date())
        settings.filterLastAction =
            "$stamp · $action · guardado " +
                if (saved) "verificado" else "FALLÓ (revertido)"
        if (!saved) {
            toast(
                "No se pudieron guardar los filtros; " +
                    "se restaura la selección anterior."
            )
            refreshFolderSwitchStates()
            renderFormats()
            refreshSummary()
            return false
        }
        // La previsualización anterior ya no representa estos
        // filtros, y una en vuelo no debe resucitarla al aterrizar.
        scanGeneration++
        lastPreview = null
        if (::confirmButton.isInitialized) confirmButton.isEnabled = false
        if (::previewView.isInitialized) {
            previewView.text =
                "Filtros cambiados: pulsa «Calcular» para actualizar " +
                    "la previsualización."
        }
        refreshSummary()
        return true
    }

    private fun changeMode(newMode: FolderMode) {
        val config = settings.uploadFilters
        if (config.folderMode == newMode) return
        val currentCatalog = catalog
        if (currentCatalog == null || currentCatalog.folderStats().isEmpty()) {
            // Convertir sin catálogo conocido desactivaba la selección:
            // «solo elegidas» nacía vacío. Primero escanear, luego convertir.
            toast(
                "Actualizando carpetas antes de cambiar el modo, " +
                    "para no perder tu selección."
            )
            loadCatalog(manual = true)
            return
        }
        val known = UploadFilterLogic.mergeSavedFolders(
            currentCatalog.folderStats(), config
        ).map { it.path }
        updateConfig(
            UploadFilterLogic.convertMode(config, newMode, known),
            "cambiar modo a ${newMode.name}"
        )
        renderFolders()
        toast(
            "Modo de carpetas: ${newMode.label}. " +
                "Se conserva lo que subía según el catálogo conocido."
        )
    }

    /** Carga carpetas/formatos reales de MediaStore en segundo plano. */
    fun loadCatalog(manual: Boolean = false) {
        if (catalogBusy) return
        catalogBusy = true
        val generation = ++scanGeneration
        if (manual) toast("Leyendo carpetas de este teléfono…")
        thread {
            val result = runCatching { SyncEngine(activity).fullCatalog() }
            activity.runOnUiThread {
                catalogBusy = false
                result.onSuccess { scanned ->
                    // Un escaneo viejo no pisa uno más reciente; la
                    // selección se lee de Settings al pintar, así que
                    // toggles hechos durante el escaneo se conservan.
                    if (generation != scanGeneration) return@onSuccess
                    catalog = scanned
                    renderFolders()
                    renderFormats()
                    refreshSummary()
                    if (manual) {
                        toast(
                            "${scanned.folderStats().size} carpeta(s), " +
                                "${scanned.items.size} archivo(s) visibles."
                        )
                    }
                }.onFailure { error ->
                    CrashLog.record(activity, "catálogo filtros", error)
                    if (manual) {
                        toast("No se pudo leer MediaStore: ${error.message}")
                    }
                }
            }
        }
    }

    private fun renderFolders() {
        if (!::folderList.isInitialized) return
        folderList.removeAllViews()
        folderSwitches = emptyList()
        with(activity) {
            val config = settings.uploadFilters
            val detected = catalog?.folderStats().orEmpty()
            // Las reglas guardadas se pintan aunque el escaneo aún no
            // haya terminado o no devuelva esa carpeta: nunca parecen
            // desactivadas por un refresco/permisos.
            val stats = UploadFilterLogic.mergeSavedFolders(detected, config)
            if (catalog == null) {
                folderList.addView(caption(
                    "Leyendo carpetas de este teléfono… Tu selección " +
                        "guardada se muestra igualmente."
                ))
            } else if (detected.isEmpty()) {
                folderList.addView(caption(
                    "MediaStore no devuelve carpetas: revisa el permiso " +
                        "de fotos/vídeos en Sincronización → Permisos. " +
                        "Tu selección guardada se conserva."
                ))
            }
            if (stats.isEmpty()) return
            val query = if (::folderSearch.isInitialized) {
                folderSearch.text.toString().trim().lowercase()
            } else {
                ""
            }
            val savedRules = (config.includedFolders + config.excludedFolders)
                .map(UploadFilterLogic::normalizeFolder).toSet()
            val visible = stats.filter {
                query.isEmpty() || it.path.lowercase().contains(query) ||
                    it.displayName.lowercase().contains(query)
            }.sortedWith(
                compareByDescending<LocalFolderStat> {
                    UploadFilterLogic.normalizeFolder(it.path) in savedRules
                }.thenByDescending { it.detected }
                    .thenByDescending { it.count }
                    .thenBy { it.path.lowercase() }
            )
            if (visible.isEmpty()) {
                folderList.addView(caption("Ninguna carpeta coincide con la búsqueda."))
                return
            }
            val known = stats.map { it.path }
            val switches = mutableListOf<Pair<LocalFolderStat, Switch>>()
            // Tope de filas renderizadas: con búsqueda se llega a todas;
            // las reglas guardadas van primero para no quedar ocultas.
            visible.take(folderRowLimit).forEach { stat ->
                val switch = Switch(this)
                switch.isChecked = UploadFilterLogic.folderAllowed(
                    config, stat.path
                )
                switch.setOnCheckedChangeListener { _, checked ->
                    if (updatingFolderSwitches) return@setOnCheckedChangeListener
                    val current = settings.uploadFilters
                    updateConfig(
                        UploadFilterLogic.toggleFolder(
                            current, stat.path, checked, known
                        ),
                        "carpeta ${stat.path.ifEmpty { "(raíz)" }} " +
                            if (checked) "activada" else "desactivada"
                    )
                    // Refresco en sitio: reconstruir la lista durante el
                    // toque reseteaba el scroll y la carpeta elegida
                    // desaparecía de la vista (parecía desactivada).
                    refreshFolderSwitchStates()
                }
                switches += stat to switch
                val partial = UploadFilterLogic.hasDescendantRules(
                    config, stat.path
                )
                folderList.addView(switchRow(
                    stat.displayName,
                    stat.detailLine() + if (partial) {
                        " · parcial: subcarpetas con regla propia"
                    } else {
                        ""
                    },
                    switch
                ))
            }
            folderSwitches = switches
            if (visible.size > folderRowLimit) {
                folderList.addView(caption(
                    "Mostrando $folderRowLimit de ${visible.size} carpetas; " +
                        "las reglas guardadas van primero."
                ))
                folderList.addView(secondaryButton(
                    "Mostrar más carpetas"
                ) {
                    folderRowLimit += MAX_FOLDER_ROWS
                    renderFolders()
                })
            }
            catalog?.notes?.forEach { folderList.addView(caption(it)) }
        }
    }

    /** Reaplica el estado guardado a los interruptores ya creados. */
    private fun refreshFolderSwitchStates() {
        val config = settings.uploadFilters
        updatingFolderSwitches = true
        try {
            folderSwitches.forEach { (stat, switch) ->
                switch.isChecked = UploadFilterLogic.folderAllowed(
                    config, stat.path
                )
            }
        } finally {
            updatingFolderSwitches = false
        }
    }

    private fun renderFormats() {
        if (!::formatList.isInitialized) return
        formatList.removeAllViews()
        with(activity) {
            val config = settings.uploadFilters
            val discovered = catalog?.discoveredFormats().orEmpty()
            for (category in FormatCategory.entries) {
                val categorySwitch = Switch(this)
                categorySwitch.isChecked = config.categoryEnabled(category)
                categorySwitch.setOnCheckedChangeListener { _, checked ->
                    val current = settings.uploadFilters
                    if (checked && category == FormatCategory.AUDIO &&
                        !hasAudioPermission()
                    ) {
                        requestAudioPermission()
                    }
                    if (checked) {
                        // Corte en la activación: solo nuevos desde ahora,
                        // salvo confirmación histórica explícita.
                        val now = System.currentTimeMillis() / 1000
                        when (category) {
                            FormatCategory.AUDIO ->
                                if (settings.audioActivationEpochSec == 0L) {
                                    settings.audioActivationEpochSec = now
                                }
                            FormatCategory.DOCUMENT,
                            FormatCategory.ARCHIVE,
                            FormatCategory.OTHER ->
                                if (settings.fileActivationEpochSec == 0L) {
                                    settings.fileActivationEpochSec = now
                                }
                            else -> Unit
                        }
                    }
                    updateConfig(
                        current.withCategory(category, checked),
                        "categoría ${category.name} " +
                            if (checked) "activada" else "desactivada"
                    )
                    renderFormats()
                }
                formatList.addView(switchRow(
                    category.label,
                    categoryHint(category),
                    categorySwitch
                ))
                if (!config.categoryEnabled(category)) continue
                val formats = (
                    UploadFilterLogic.KNOWN_FORMATS[category].orEmpty() +
                        discovered[category].orEmpty()
                    ).distinct().sorted()
                if (formats.isEmpty()) {
                    formatList.addView(caption(
                        "  Cualquier otro formato visible en MediaStore."
                    ))
                    continue
                }
                val excluded = formats.count { it in config.excludedFormats }
                formatList.addView(secondaryButton(
                    "Formatos de ${category.label.lowercase()}" +
                        if (excluded > 0) " ($excluded excluidos)…" else "…"
                ) {
                    chooseFormats(category, formats)
                })
            }
        }
    }

    /** Diálogo de formatos permitidos de una categoría (marcado = sube). */
    private fun chooseFormats(
        category: FormatCategory,
        formats: List<String>
    ) {
        val config = settings.uploadFilters
        val checked = formats.map { it !in config.excludedFormats }
            .toBooleanArray()
        AlertDialog.Builder(activity)
            .setTitle(UiKit.tr("Formatos permitidos: ${category.label}"))
            .setMultiChoiceItems(
                formats.map { it.uppercase() }.toTypedArray(),
                checked
            ) { _, which, isChecked ->
                updateConfig(
                    settings.uploadFilters
                        .withFormatAllowed(formats[which], isChecked),
                    "formato ${formats[which]} " +
                        if (isChecked) "permitido" else "excluido"
                )
            }
            .setPositiveButton(UiKit.tr("Hecho")) { _, _ -> renderFormats() }
            .setOnDismissListener { renderFormats() }
            .showTranslated()
    }

    private fun categoryHint(category: FormatCategory): String = when (category) {
        FormatCategory.IMAGE -> "Fotos de MediaStore."
        FormatCategory.VIDEO ->
            "Vídeos de MediaStore; además manda su interruptor de subida."
        FormatCategory.AUDIO ->
            "Audio de MediaStore; pide permiso de audio al activarlo."
        FormatCategory.DOCUMENT ->
            "PDF y documentos visibles en MediaStore (alcance limitado)."
        FormatCategory.ARCHIVE ->
            "ZIP/RAR/7z… visibles en MediaStore (alcance limitado)."
        FormatCategory.OTHER ->
            "Resto de archivos visibles en MediaStore (alcance limitado)."
    }

    private fun calculatePreview() {
        if (previewBusy) return
        previewBusy = true
        val generation = ++scanGeneration
        previewView.text = "Escaneando este teléfono y calculando…"
        confirmButton.isEnabled = false
        val config = settings.uploadFilters
        thread {
            val result = runCatching {
                SyncEngine(activity).previewHistorical(config)
            }
            activity.runOnUiThread {
                previewBusy = false
                if (generation != scanGeneration) {
                    // Filtros cambiados durante el cálculo: este
                    // resultado ya no describe la selección.
                    return@runOnUiThread
                }
                result.onSuccess { (preview, scanned) ->
                    catalog = scanned
                    lastPreview = preview
                    previewView.text = buildString {
                        append(preview.summaryLines().joinToString("\n"))
                        scanned.notes.forEach { append("\n$it") }
                        if (preview.pendingCount > 0) {
                            append(
                                "\n\nAl confirmar se subirá por tandas " +
                                    "(fotos 50, vídeos 10, resto 20 por " +
                                    "ejecución), con reanudación. Puedes " +
                                    "pausar el histórico cuando quieras."
                            )
                        }
                    }
                    confirmButton.isEnabled = preview.pendingCount > 0
                    renderFolders()
                    renderFormats()
                }.onFailure { error ->
                    CrashLog.record(activity, "previsualización filtros", error)
                    previewView.text =
                        "No se pudo calcular: ${error.message ?: "error"}"
                }
            }
        }
    }

    private fun confirmHistorical() {
        val preview = lastPreview ?: run {
            toast("Calcula primero la previsualización.")
            return
        }
        if (preview.pendingCount == 0) {
            toast("No hay archivos pendientes según estos filtros.")
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(UiKit.tr("Incluir archivos antiguos"))
            .setMessage(UiKit.tr(
                "Se activará el histórico según los filtros actuales:\n\n" +
                    preview.summaryLines().joinToString("\n") +
                    "\n\nSubirá por tandas solo con Wi-Fi y batería no " +
                    "baja si la automática está activada; también puedes " +
                    "pulsar «Sincronizar ahora». No se borra ningún " +
                    "original de este teléfono."))

            .setPositiveButton(UiKit.tr("Incluir y sincronizar")) { _, _ ->
                activateHistorical()
            }
            .setNegativeButton(UiKit.tr("Cancelar"), null)
            .showTranslated()
    }

    private fun activateHistorical() {
        val preview = lastPreview ?: return
        // Activar SOLO los tipos con pendientes reales en la
        // previsualización confirmada (v1.49.0). Antes se miraba
        // todo el catálogo permitido: un solo vídeo ya subido
        // activaba el histórico de vídeos y la subida de vídeos
        // nuevos sin que Adrian lo hubiera pedido.
        val kinds = preview.pendingKinds
        if (StateDb.MediaKind.IMAGE.name in kinds) {
            settings.includeExisting = true
        }
        if (StateDb.MediaKind.VIDEO.name in kinds) {
            settings.includeExistingVideos = true
            if (!settings.includeVideos) {
                settings.includeVideos = true
                if (settings.videoActivationEpochSec == 0L) {
                    settings.videoActivationEpochSec =
                        System.currentTimeMillis() / 1000
                }
            }
        }
        if (StateDb.MediaKind.AUDIO.name in kinds) {
            settings.includeExistingAudio = true
        }
        if (StateDb.MediaKind.FILE.name in kinds) {
            settings.includeExistingFiles = true
        }
        toast(
            "Histórico activado: ${preview.pendingCount} pendiente(s), " +
                FilterPreview.formatPreviewBytes(preview.pendingBytes) + "."
        )
        UploadProgressStore.waiting(
            "Histórico activado: esperando Wi-Fi/batería para la tanda.",
            filesTotal = preview.pendingCount
        )
        refreshSummary()
        onHistoricalConfirmed()
    }

    private fun pauseHistorical() {
        settings.includeExisting = false
        settings.includeExistingVideos = false
        settings.includeExistingAudio = false
        settings.includeExistingFiles = false
        toast(
            "Histórico pausado. Lo ya subido se queda; los archivos " +
                "nuevos siguen según tus interruptores y filtros."
        )
        if (!UploadProgressStore.snapshot.active ||
            UploadProgressStore.snapshot.phase ==
            UploadProgressPhase.WAITING
        ) {
            UploadProgressStore.publish(
                UploadProgressSnapshot(
                    phase = UploadProgressPhase.PAUSED,
                    message = "Histórico pausado; los archivos nuevos " +
                        "siguen según tus interruptores y filtros.",
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
        refreshSummary()
        onHistoricalConfirmed()
    }

    companion object {
        private const val MAX_FOLDER_ROWS = 60
    }
}

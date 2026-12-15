package es.redmidrive.app.experience

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.header
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.showTranslated
import es.redmidrive.app.settings.ServiceControlLogic
import es.redmidrive.app.settings.ServiceEntry
import es.redmidrive.app.i18n.I18n

/**
 * Experiencia por servicios (v1.37.0, bloque 5): Inicio con
 * catálogo de servicios, acciones rápidas y búsqueda global
 * (archivos/servicios/notas/documentos/música) contra
 * /api/experience/ del servidor 1.26.0. Con servidor anterior o
 * sin conexión degrada a acciones locales + aviso, sin romper.
 * Lógica pura en [ExperienceLogic]; textos vía [I18n].
 */
object ExperienceLogic {
    data class ServiceCard(
        val id: String, val name: String, val description: String,
        val stateLabel: String, val installed: Boolean,
        val updateAvailable: Boolean,
        val enabled: Boolean = true,
        val status: String = "stopped",
        val version: String = "",
        val dataLabel: String = ""
    )

    data class QuickAction(val id: String, val target: String,
                           val label: String)

    data class SearchItem(
        val id: String, val line: String, val target: String)

    data class SearchGroup(val id: String, val label: String,
                           val items: List<SearchItem>) {
        val lines: List<String> get() = items.map { it.line }
    }

    val GROUP_ORDER = listOf(
        "services", "files", "documents", "music", "notes")

    /** Acciones locales de reserva (servidor viejo / offline). */
    fun localQuickActions(locale: String = I18n.current):
            List<QuickAction> = listOf(
        // Sin Search: la búsqueda global ya está justo encima.
        QuickAction("upload", "sync",
            I18n.t("action.upload", locale)),
        QuickAction("gallery", "gallery",
            I18n.t("action.gallery", locale)),
        QuickAction("notes", "service:notas",
            I18n.t("action.notes", locale)),
        QuickAction("backups", "backups",
            I18n.t("action.backups", locale)),
        QuickAction("settings", "settings",
            I18n.t("action.settings", locale))
    )

    @Suppress("UNCHECKED_CAST")
    fun parseHome(map: Map<String, Any?>): Pair<List<ServiceCard>,
            List<QuickAction>> {
        val services = (map["services"] as? List<*>
            ?: emptyList<Any?>()).mapNotNull { raw ->
            val s = raw as? Map<String, Any?> ?: return@mapNotNull null
            ServiceCard(
                id = s["id"]?.toString() ?: return@mapNotNull null,
                name = s["name"]?.toString() ?: "",
                description = s["description"]?.toString() ?: "",
                // Nunca el estado crudo del servidor en pantalla.
                stateLabel = humanStateLabel(
                    s["state_label"]?.toString()),
                installed = s["installed"] == true,
                updateAvailable = s["update_available"] == true,
                enabled = s["enabled"] == true,
                status = s["status"]?.toString() ?: "stopped",
                version = s["version"]?.toString() ?: "",
                dataLabel = s["data_label"]?.toString() ?: ""
            )
        }
        val actions = (map["quick_actions"] as? List<*>
            ?: emptyList<Any?>()).mapNotNull { raw ->
            val a = raw as? Map<String, Any?> ?: return@mapNotNull null
            QuickAction(
                id = a["id"]?.toString() ?: return@mapNotNull null,
                target = a["target"]?.toString() ?: "",
                label = a["label"]?.toString() ?: ""
            )
        }
        // Servidores anteriores aún mandan Search: se filtra para
        // no duplicar la búsqueda global visible encima.
        val visibleActions = actions.filter {
            it.id != "search" && it.target != "search"
        }
        return services to visibleActions.ifEmpty {
            localQuickActions()
        }
    }

    /** Estado del servidor -> texto legible localizado. */
    fun humanStateLabel(raw: String?): String =
        when (raw?.trim()?.lowercase()) {
            null, "" -> ""
            "running", "en marcha", "activo" ->
                I18n.t("service.state.installed_on")
            "stopped", "parado" ->
                I18n.t("service.state.installed_stopped")
            "residente", "resident" ->
                I18n.t("service.state.resident")
            "disponible", "available" ->
                I18n.t("service.state.available")
            "instalado", "installed" ->
                I18n.t("service.state.installed_stopped")
            "desactivado", "disabled" ->
                I18n.t("service.state.installed_off")
            // Texto humano ya localizado por el servidor (lang=):
            // se conserva solo si no parece un código crudo.
            else -> if (raw.any { it == '_' || it == ':' }) {
                ""
            } else {
                raw
            }
        }

    @Suppress("UNCHECKED_CAST")
    fun parseSearch(map: Map<String, Any?>): List<SearchGroup> {
        val groups = (map["groups"] as? List<*> ?: emptyList<Any?>())
            .mapNotNull { raw ->
                val g = raw as? Map<String, Any?>
                    ?: return@mapNotNull null
                val id = g["id"]?.toString() ?: return@mapNotNull null
                val items = (g["items"] as? List<*>
                    ?: emptyList<Any?>()).mapNotNull { item ->
                    val it = item as? Map<String, Any?>
                        ?: return@mapNotNull null
                    val itemId = it["id"]?.toString().orEmpty()
                    SearchItem(
                        id = itemId,
                        line = resultLine(it),
                        target = when (id) {
                            "services" -> "service:$itemId"
                            "notes" -> "service:notas"
                            else -> "file:$itemId"
                        }
                    )
                }
                SearchGroup(id, g["label"]?.toString() ?: id, items)
            }
        return groups.sortedBy {
            GROUP_ORDER.indexOf(it.id).let { i ->
                if (i < 0) GROUP_ORDER.size else i
            }
        }
    }

    fun resultLine(item: Map<String, Any?>): String {
        val title = (item["name"] ?: item["text"] ?: item["id"] ?: "")
            .toString().take(300)
        val detail = listOf(
            item["size_label"], item["state_label"], item["folder"],
            item["snippet"]
        ).mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }
            .joinToString(" · ").take(300)
        return if (detail.isBlank()) title else "$title\n$detail"
    }

    fun asEntry(card: ServiceCard): ServiceEntry = ServiceEntry(
        id = card.id, name = card.name,
        description = card.description, status = card.status,
        healthy = card.status == "running", onDemand = card.id != "drive",
        autostart = card.id == "drive", idleStopSeconds = 0,
        memoryMb = 0, maxConcurrency = 0, proxyPath = "",
        lastError = "", installed = card.installed,
        enabled = card.enabled, version = card.version,
        updateAvailable = card.updateAvailable)

    fun serviceLine(card: ServiceCard): String = buildString {
        append(card.name)
        if (card.description.isNotBlank()) {
            append("\n").append(card.description)
        }
        if (card.stateLabel.isNotBlank()) {
            append("\n").append(card.stateLabel)
        }
        if (card.updateAvailable) append(" · ↑")
    }
}

object ExperienceUi {
    // Buscador global de Inicio, para enfocarlo desde el atajo
    // «Buscar» y desde la acción rápida Buscar.
    private var searchField: EditText? = null
    private var searchScroll: ScrollView? = null
    private var refreshHome: (() -> Unit)? = null
    private val busyServices = mutableMapOf<String, String>()

    fun refresh() { refreshHome?.invoke() }

    fun setBusy(serviceId: String, action: String?) {
        if (action == null) busyServices.remove(serviceId)
        else busyServices[serviceId] = action
        refresh()
    }

    /** Enfoca el buscador, sube arriba y abre el teclado. */
    fun focusSearch(activity: Activity) {
        val field = searchField ?: return
        field.post {
            searchScroll?.smoothScrollTo(0, 0)
            field.requestFocus()
            field.setSelection(field.text.length)
            val imm = activity.getSystemService(
                InputMethodManager::class.java)
            imm?.showSoftInput(
                field, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * [onNavigate] recibe targets: gallery/sync/backups/settings/
     * search/service:<id>. La búsqueda global vive aquí mismo.
     */
    fun build(
        activity: Activity,
        repository: GalleryRepository,
        onServiceToggle: (String) -> Unit = {},
        onNavigate: (String) -> Unit
    ): ScrollView {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 8),
                dp(activity, 16), dp(activity, 24))
        }
        root.addView(activity.header(
            I18n.t("home.title"), I18n.t("home.subtitle")))

        // Búsqueda global primero: es la acción principal de Inicio.
        root.addView(activity.sectionTitle(I18n.t("search.global")))
        val searchCard = activity.card()
        searchCard.addView(activity.caption(I18n.t("search.hint")))
        val query = activity.input(I18n.t("search.placeholder"))
        searchField = query
        query.contentDescription = I18n.t("search.global")
        query.inputType = InputType.TYPE_CLASS_TEXT
        query.imeOptions = EditorInfo.IME_ACTION_SEARCH
        searchCard.addView(query)
        val results = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun doSearch() {
            val q = query.text.toString().trim()
            results.removeAllViews()
            results.addView(activity.caption(I18n.t("home.loading")))
            thread {
                val groups = runCatching {
                    ExperienceLogic.parseSearch(
                        repository.globalSearch(q, I18n.current))
                }.getOrElse { emptyList() }
                activity.runOnUiThread {
                    results.removeAllViews()
                    if (groups.isEmpty()) {
                        results.addView(activity.caption(
                            I18n.t("search.none")))
                    }
                    for (group in groups) {
                        results.addView(activity.sectionTitle(
                            "${group.label} (${group.lines.size})"))
                        for (item in group.items) {
                            val card = activity.card()
                            card.addView(activity.label(
                                item.line, 15f, topMarginDp = 0))
                            card.contentDescription = item.line
                            // Resultado tocable: abre el archivo,
                            // servicio o Notas (antes: texto muerto).
                            card.isClickable = true
                            card.isFocusable = true
                            card.setOnClickListener {
                                onNavigate(item.target)
                            }
                            results.addView(card)
                        }
                    }
                }
            }
        }
        query.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch(); true
            } else false
        }
        searchCard.addView(activity.primaryButton(
            I18n.t("action.search"), R.drawable.ic_search) { doSearch() })
        searchCard.addView(results)
        root.addView(searchCard)

        // Servicios primero; acciones rápidas debajo (v1.55.0).
        root.addView(activity.sectionTitle(I18n.t("home.services")))
        val servicesBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val status = activity.caption(I18n.t("home.loading"))
        servicesBox.addView(status)
        root.addView(servicesBox)

        root.addView(activity.sectionTitle(
            I18n.t("home.quick_actions")))
        val actionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(actionsBox)

        fun renderActions(actions: List<ExperienceLogic.QuickAction>) {
            actionsBox.removeAllViews()
            for (action in actions) {
                val button = activity.secondaryButton(action.label) {
                    if (action.target == "search") {
                        focusSearch(activity)
                    } else {
                        onNavigate(action.target)
                    }
                }
                button.contentDescription =
                    I18n.a11yLabel(action.label)
                button.minHeight =
                    dp(activity, I18n.minTouchDp(
                        activity.resources.configuration.fontScale))
                actionsBox.addView(button)
            }
        }
        renderActions(ExperienceLogic.localQuickActions())

        fun refresh() {
            thread {
                val parsed = runCatching {
                    ExperienceLogic.parseHome(
                        repository.experienceHome(I18n.current))
                }.getOrNull()
                activity.runOnUiThread {
                    if (parsed == null) {
                        status.text = I18n.t("home.offline")
                        return@runOnUiThread
                    }
                    val (services, actions) = parsed
                    renderActions(actions)
                    servicesBox.removeAllViews()
                    servicesBox.addView(activity.caption(
                        I18n.plural("services",
                            services.size.toLong())))
                    for (service in services) {
                        val entry = ExperienceLogic.asEntry(service)
                        val card = activity.card()
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                        }
                        row.addView(ImageView(activity).apply {
                            setImageResource(
                                ServiceControlLogic.iconRes(service.id))
                            contentDescription = entry.displayName
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            adjustViewBounds = false
                            setPadding(dp(activity, 2), dp(activity, 2),
                                dp(activity, 2), dp(activity, 2))
                            layoutParams = LinearLayout.LayoutParams(
                                dp(activity, 48), dp(activity, 48))
                        })
                        row.addView(activity.label(
                            entry.displayName + "\n" +
                                entry.stateLabel,
                            15f, topMarginDp = 0).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            setPadding(dp(activity, 12), 0, dp(activity, 8), 0)
                            maxLines = 2
                            ellipsize =
                                android.text.TextUtils.TruncateAt.END
                        })
                        val info = activity.secondaryButton("i") {
                            val detail = listOf(
                                entry.displayName,
                                service.description,
                                entry.stateLabel,
                                service.version.takeIf {
                                    it.isNotBlank()
                                }?.let {
                                    I18n.t("service.version",
                                        I18n.current, it)
                                },
                                service.dataLabel.takeIf {
                                    it.isNotBlank()
                                }
                            ).filterNotNull()
                                .filter { it.isNotBlank() }
                                .joinToString("\n\n")
                            AlertDialog.Builder(activity)
                                .setTitle(I18n.t(
                                    "service.info", I18n.current,
                                    entry.displayName))
                                .setMessage(detail)
                                .setPositiveButton(
                                    I18n.t("action.open")) { _, _ ->
                                    onNavigate(
                                        if (service.id == "drive") {
                                            "gallery"
                                        } else {
                                            "service:${service.id}"
                                        })
                                }
                                .setNegativeButton(
                                    I18n.t("action.cancel"), null)
                                .showTranslated()
                        }
                        info.contentDescription = I18n.t(
                            "service.info", I18n.current,
                            entry.displayName)
                        info.layoutParams = LinearLayout.LayoutParams(
                            dp(activity, 48),
                            ViewGroup.LayoutParams.WRAP_CONTENT)
                        row.addView(info)
                        if (service.id != "drive") {
                            val busy = busyServices[service.id]
                            val toggle = activity.secondaryButton(
                                ServiceControlLogic.primaryLabel(
                                    entry, busy)) {
                                onServiceToggle(service.id)
                            }
                            toggle.isEnabled =
                                ServiceControlLogic.primaryEnabled(
                                    entry, busy)
                            toggle.contentDescription =
                                ServiceControlLogic.primaryLabel(
                                    entry, busy) + " " +
                                    entry.displayName
                            toggle.layoutParams =
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT)
                            row.addView(toggle)
                        }
                        card.addView(row)
                        card.isClickable = true
                        card.isFocusable = true
                        card.contentDescription = I18n.a11yLabel(
                            entry.displayName, entry.stateLabel)
                        card.minimumHeight = dp(activity,
                            I18n.minTouchDp(activity.resources
                                .configuration.fontScale))
                        card.setOnClickListener {
                            onNavigate(
                                if (service.id == "drive") "gallery"
                                else "service:${service.id}")
                        }
                        servicesBox.addView(card)
                    }
                }
            }
        }
        root.addView(activity.secondaryButton(
            I18n.t("action.refresh"), R.drawable.ic_refresh) {
            refresh()
        })
        refreshHome = { refresh() }
        refresh()

        return ScrollView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            addView(root)
            searchScroll = this
        }
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}

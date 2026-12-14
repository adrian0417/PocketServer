package es.redmidrive.app.albums

import es.redmidrive.app.showTranslated
import es.redmidrive.app.R

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.paletteOption
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.segmentedOption
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.UiKit.themeFor
import es.redmidrive.app.UiKit.isDarkMode
import kotlin.concurrent.thread
import es.redmidrive.app.Album
import es.redmidrive.app.CrashLog
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.Responsive
import es.redmidrive.app.TimelineQuery
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiLogic
import es.redmidrive.app.gallery.ImageLoader
import es.redmidrive.app.responsiveWindow
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumDraft
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.AlbumThemeLogic
import es.redmidrive.app.theme.ThemePalette

/**
 * Diálogo crear/editar álbum tematizado (v1.18.0): nombre,
 * plantilla, descripción, acento con muestras Aurora claro/oscuro,
 * portada automática o elegida entre los archivos del álbum y
 * orden (manual con subir/bajar sobre los archivos cargados).
 * Responsive: opciones apiladas en ancho estrecho/fuente grande,
 * objetivos ≥48 dp y estado accesible en cada selector. El tema
 * solo afecta a tarjeta/cabecera del álbum, no a toda la app.
 */
object AlbumEditorUi {

    /** Archivos que se cargan para portada/orden manual al editar. */
    private const val EDIT_FILES_LIMIT = 200

    fun promptCreate(
        activity: Activity,
        repository: GalleryRepository,
        imageLoader: ImageLoader,
        onSaved: (Album) -> Unit
    ) = prompt(activity, repository, imageLoader, album = null, onSaved)

    fun promptEdit(
        activity: Activity,
        repository: GalleryRepository,
        imageLoader: ImageLoader,
        album: Album,
        onSaved: (Album) -> Unit
    ) = prompt(activity, repository, imageLoader, album, onSaved)

    private fun prompt(
        activity: Activity,
        repository: GalleryRepository,
        imageLoader: ImageLoader,
        album: Album?,
        onSaved: (Album) -> Unit
    ) {
        val creating = album == null
        var draft = album?.let(AlbumDraft::fromAlbum)
            ?: AlbumDraft.forTemplate(AlbumTemplate.VIAJE)
        var busy = false
        var albumFiles: List<DriveFile> = emptyList()
        var filesLoaded = creating
        var filesError: String? = null
        var manualIds: List<String> = emptyList()
        var initialManualIds: List<String> = emptyList()

        val nameField = activity.input("Nombre del álbum", draft.name)
        val descriptionField = activity.input(
            "Descripción (opcional)", draft.description
        ).apply {
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val errorView = activity.caption("", topMarginDp = 8).apply {
            visibility = View.GONE
        }
        val templateContainer = vertical(activity)
        val accentContainer = vertical(activity)
        val sortContainer = vertical(activity)
        val coverContainer = vertical(activity)
        val manualContainer = vertical(activity)
        lateinit var saveButton: android.widget.Button
        lateinit var dialog: AlertDialog

        fun currentDraft(): AlbumDraft = draft.copy(
            name = nameField.text.toString(),
            description = descriptionField.text.toString()
        )

        fun showError(message: String?) {
            errorView.text = message.orEmpty()
            errorView.visibility =
                if (message.isNullOrBlank()) View.GONE else View.VISIBLE
            if (!message.isNullOrBlank()) {
                errorView.contentDescription = message
            }
        }

        fun optionRow(
            container: LinearLayout,
            options: List<Pair<String, Boolean>>,
            descriptions: List<String>,
            onPick: (Int) -> Unit
        ) {
            container.removeAllViews()
            val stack = Responsive.stackButtonRow(
                activity.responsiveWindow(), options.size)
            val row = LinearLayout(activity).apply {
                orientation = if (stack) LinearLayout.VERTICAL
                else LinearLayout.HORIZONTAL
            }
            options.forEachIndexed { index, (text, selected) ->
                val option = activity.segmentedOption(text, selected) {
                    if (!busy) onPick(index)
                }
                option.isEnabled = !busy
                option.contentDescription = text + ". " +
                    descriptions[index] +
                    if (selected) " Activado." else ""
                option.layoutParams = if (stack) {
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = activity.dp(8) }
                } else {
                    LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        topMargin = activity.dp(8)
                        if (index < options.lastIndex) {
                            marginEnd = activity.dp(8)
                        }
                    }
                }
                row.addView(option)
            }
            container.addView(row)
        }

        fun refreshManual() {
            manualContainer.removeAllViews()
            if (creating || draft.sortOrder != AlbumSortOrder.MANUAL) {
                return
            }
            manualContainer.addView(activity.label(
                "Orden manual", 15f, bold = true, topMarginDp = 16))
            when {
                !filesLoaded -> manualContainer.addView(
                    activity.caption("Cargando archivos del álbum…"))
                filesError != null -> manualContainer.addView(
                    activity.caption(
                        "No se pudo cargar el orden: $filesError"))
                manualIds.isEmpty() -> manualContainer.addView(
                    activity.caption(
                        "Sin archivos todavía: se ordenarán al " +
                            "añadirlos, al final en orden de llegada."))
                else -> {
                    manualContainer.addView(activity.caption(
                        "Sube o baja cada archivo; el resto del " +
                            "álbum conserva su orden tras estos" +
                            if ((album?.fileCount ?: 0) > manualIds.size
                            ) {
                                " (${manualIds.size} de " +
                                    "${album.fileCount} cargados)."
                            } else {
                                "."
                            }))
                    val byId = albumFiles.associateBy { it.id }
                    manualIds.forEachIndexed { index, fileId ->
                        val file = byId[fileId] ?: return@forEachIndexed
                        manualContainer.addView(manualRow(
                            activity, file, index, manualIds.size,
                            enabled = !busy
                        ) { delta ->
                            manualIds = AlbumThemeLogic.moveManual(
                                manualIds, index, delta)
                            refreshManual()
                        })
                    }
                }
            }
        }

        fun refreshCover() {
            coverContainer.removeAllViews()
            if (creating) {
                coverContainer.addView(activity.caption(
                    "Automática al crear. Cuando el álbum tenga " +
                        "archivos podrás elegir la portada al editarlo."))
                return
            }
            optionRow(
                coverContainer,
                listOf(
                    "Automática" to
                        (draft.coverMode == AlbumCoverMode.AUTO),
                    "Elegida" to
                        (draft.coverMode == AlbumCoverMode.CHOSEN)
                ),
                listOf(
                    "La foto reciente con miniatura.",
                    "Un archivo concreto de este álbum."
                )
            ) { index ->
                draft = draft.copy(
                    coverMode = if (index == 0) AlbumCoverMode.AUTO
                    else AlbumCoverMode.CHOSEN
                )
                refreshCover()
            }
            when {
                !filesLoaded -> coverContainer.addView(
                    activity.caption("Cargando archivos del álbum…"))
                filesError != null -> coverContainer.addView(
                    activity.caption(
                        "No se pudieron cargar los archivos: " +
                            filesError))
                albumFiles.isEmpty() -> coverContainer.addView(
                    activity.caption(
                        "Este álbum aún no tiene archivos: la " +
                            "portada será automática hasta que añadas."))
                draft.coverMode == AlbumCoverMode.CHOSEN -> {
                    if (draft.chosenCoverFileId != null &&
                        albumFiles.none {
                            it.id == draft.chosenCoverFileId
                        }
                    ) {
                        coverContainer.addView(activity.caption(
                            "La portada elegida actual no está entre " +
                                "los archivos cargados; se conserva " +
                                "si no eliges otra."))
                    }
                    coverContainer.addView(activity.caption(
                        "Toca un archivo para usarlo de portada" +
                            if ((album?.fileCount ?: 0) > albumFiles.size
                            ) {
                                " (primeros ${albumFiles.size} de " +
                                    "${album.fileCount})."
                            } else {
                                "."
                            }))
                    for (file in albumFiles) {
                        coverContainer.addView(coverOption(
                            activity, imageLoader, file,
                            selected = file.id ==
                                draft.chosenCoverFileId,
                            enabled = !busy
                        ) {
                            draft = draft.copy(
                                coverMode = AlbumCoverMode.CHOSEN,
                                chosenCoverFileId = file.id
                            )
                            refreshCover()
                        })
                    }
                }
                else -> coverContainer.addView(activity.caption(
                    "Se usará la automática" +
                        (album?.autoCoverFileId?.let { autoId ->
                            albumFiles.firstOrNull { it.id == autoId }
                                ?.let { " («${it.name}»)" }
                        } ?: "") + "."))
            }
        }

        fun refreshSorts() {
            optionRow(
                sortContainer,
                AlbumSortOrder.entries.map {
                    it.label to (it == draft.sortOrder)
                },
                AlbumSortOrder.entries.map { it.description }
            ) { index ->
                draft = draft.copy(
                    sortOrder = AlbumSortOrder.entries[index])
                refreshSorts(); refreshManual()
            }
            sortContainer.addView(activity.caption(
                draft.sortOrder.description))
        }

        fun refreshAccents() {
            accentContainer.removeAllViews()
            accentContainer.addView(activity.caption(
                "Muestras Aurora claro/oscuro; el acento solo tiñe " +
                    "este álbum."))
            for (palette in ThemePalette.entries) {
                val option = activity.paletteOption(
                    palette, palette == draft.accent) {
                    if (!busy) {
                        draft = draft.copy(accent = palette)
                        refreshAccents()
                    }
                }
                option.isEnabled = !busy
                accentContainer.addView(option)
            }
        }

        fun refreshTemplates() {
            optionRow(
                templateContainer,
                AlbumTemplate.entries.map {
                    it.label to (it == draft.template)
                },
                AlbumTemplate.entries.map { it.description }
            ) { index ->
                val template = AlbumTemplate.entries[index]
                // Al crear, la plantilla sugiere acento/orden; al
                // editar no pisa lo ya elegido por Adrian.
                draft = if (creating) {
                    draft.copy(
                        template = template,
                        accent = template.defaultAccent,
                        sortOrder = template.defaultSort
                    )
                } else {
                    draft.copy(template = template)
                }
                refreshTemplates(); refreshAccents(); refreshSorts()
                refreshManual()
            }
            templateContainer.addView(activity.caption(
                draft.template.description))
        }

        fun refreshSave() {
            saveButton.text = when {
                busy && creating -> "Creando…"
                busy -> "Guardando…"
                creating -> "Crear álbum"
                else -> "Guardar cambios"
            }
            saveButton.isEnabled = !busy
            nameField.isEnabled = !busy
            descriptionField.isEnabled = !busy
        }

        fun refreshAll() {
            refreshTemplates(); refreshAccents(); refreshSorts()
            refreshCover(); refreshManual(); refreshSave()
        }

        saveButton = activity.primaryButton(
            if (creating) "Crear álbum" else "Guardar cambios") {
            if (busy) return@primaryButton
            val toSave = currentDraft()
            val errors = toSave.validationErrors(creating)
            if (errors.isNotEmpty()) {
                showError(errors.joinToString(" "))
                return@primaryButton
            }
            showError(null)
            busy = true
            refreshAll()
            val manualOrder = AlbumThemeLogic.manualOrderToSend(
                toSave.sortOrder, initialManualIds, manualIds)
            thread {
                try {
                    val saved = if (creating) {
                        repository.createAlbum(toSave)
                    } else {
                        repository.updateAlbum(album!!, toSave, manualOrder)
                    }
                    ui(activity) {
                        dialog.dismiss()
                        onSaved(saved)
                    }
                } catch (e: Throwable) {
                    CrashLog.record(activity, "álbum tematizado", e)
                    ui(activity) {
                        busy = false
                        showError(UiLogic.friendlyError(e.message))
                        refreshAll()
                    }
                }
            }
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4),
                activity.dp(20), activity.dp(8))
        }
        content.addView(activity.caption(
            if (creating) {
                "Plantilla, acento y orden propios; la portada se " +
                    "elige al editar cuando tenga archivos."
            } else {
                "El tema solo afecta a la tarjeta y cabecera de " +
                    "este álbum, no a toda la app."
            }, topMarginDp = 0))
        content.addView(activity.label(
            "Nombre", 15f, bold = true, topMarginDp = 16))
        content.addView(nameField)
        content.addView(activity.label(
            "Plantilla", 15f, bold = true, topMarginDp = 16))
        content.addView(templateContainer)
        content.addView(activity.label(
            "Descripción", 15f, bold = true, topMarginDp = 16))
        content.addView(descriptionField)
        content.addView(activity.label(
            "Acento", 15f, bold = true, topMarginDp = 16))
        content.addView(accentContainer)
        content.addView(activity.label(
            "Portada", 15f, bold = true, topMarginDp = 16))
        content.addView(coverContainer)
        content.addView(activity.label(
            "Orden", 15f, bold = true, topMarginDp = 16))
        content.addView(sortContainer)
        content.addView(manualContainer)
        content.addView(errorView)
        content.addView(saveButton)
        refreshAll()

        dialog = AlertDialog.Builder(activity)
            .setTitle(if (creating) "Nuevo álbum" else "Editar álbum")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.showSafe(activity)
        nameField.requestFocus()

        if (!creating && album != null) {
            thread {
                try {
                    // Orden manual real guardado, no el orden
                    // visible: así subir/bajar parte de la verdad.
                    val page = repository.albumFilesPage(
                        album.id, TimelineQuery(), null,
                        limit = EDIT_FILES_LIMIT,
                        sort = AlbumSortOrder.MANUAL)
                    ui(activity) {
                        albumFiles = page.files
                        manualIds = page.files.map { it.id }
                        initialManualIds = manualIds
                        filesLoaded = true
                        // Si la portada elegida ya no está entre los
                        // vivos cargados, se avisa al guardar vía
                        // validación del servidor; aquí se conserva.
                        refreshCover(); refreshManual()
                    }
                } catch (e: Throwable) {
                    CrashLog.record(activity, "álbum tematizado", e)
                    ui(activity) {
                        filesLoaded = true
                        filesError = UiLogic.friendlyError(e.message)
                        refreshCover(); refreshManual()
                    }
                }
            }
        }
    }

    private fun vertical(activity: Activity): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

    /** Fila de portada: miniatura autenticada + nombre + estado. */
    private fun coverOption(
        activity: Activity,
        imageLoader: ImageLoader,
        file: DriveFile,
        selected: Boolean,
        enabled: Boolean,
        onPick: () -> Unit
    ): LinearLayout {
        val theme = activity.theme()
        val thumb = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(56), activity.dp(56))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(theme.surfaceVariant)
            setImageResource(R.drawable.ic_gallery)
            imageTintList =
                android.content.res.ColorStateList.valueOf(
                    theme.primaryText)
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (file.hasThumbnail || file.hasPreview) {
            imageLoader.load(
                thumb, file, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = R.drawable.ic_gallery
            ) {
                thumb.imageTintList =
                    android.content.res.ColorStateList.valueOf(
                        theme.primaryText)
            }
            thumb.imageTintList = null
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = activity.dp(12) }
            addView(activity.label(
                file.name, 15f, bold = selected, topMarginDp = 0
            ).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(activity.caption(
                if (selected) "Portada elegida" else file.typeLabel,
                topMarginDp = 2))
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isSelected = selected
            isEnabled = enabled
            contentDescription = "Portada ${file.name}" +
                if (selected) ", elegida" else ""
            background = activity.rounded(
                if (selected) theme.primaryContainer else theme.surface,
                UiKit.Tokens.RADIUS_CARD,
                if (selected) theme.primaryText else theme.outline
            )
            setPadding(activity.dp(10), activity.dp(8),
                activity.dp(10), activity.dp(8))
            minimumHeight = activity.dp(UiKit.Tokens.MIN_TOUCH)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
            addView(thumb)
            addView(texts)
            setOnClickListener { if (enabled) onPick() }
        }
    }

    /** Fila de orden manual con subir/bajar (≥48 dp, accesible). */
    private fun manualRow(
        activity: Activity,
        file: DriveFile,
        index: Int,
        count: Int,
        enabled: Boolean,
        onMove: (Int) -> Unit
    ): LinearLayout {
        val theme = activity.theme()
        val name = activity.label(
            "${index + 1}. ${file.name}", 15f, topMarginDp = 0
        ).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun moveButton(text: String, delta: Int, canMove: Boolean) =
            activity.secondaryButton(text) { onMove(delta) }.apply {
                isEnabled = enabled && canMove
                contentDescription = when {
                    delta < 0 -> "Subir ${file.name}"
                    else -> "Bajar ${file.name}"
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = activity.dp(8) }
            }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = activity.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline)
            setPadding(activity.dp(12), activity.dp(6),
                activity.dp(12), activity.dp(6))
            minimumHeight = activity.dp(UiKit.Tokens.MIN_TOUCH)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
            addView(name)
            addView(moveButton("↑", -1, index > 0))
            addView(moveButton("↓", 1, index < count - 1))
        }
    }

    /** Muestra de acento de un álbum (cabecera/tarjeta). */
    fun accentTheme(activity: Activity, album: Album): UiKit.Theme =
        activity.themeFor(album.accent, activity.isDarkMode())

    private fun ui(activity: Activity, block: () -> Unit) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    private fun AlertDialog.showSafe(activity: Activity) {
        if (!activity.isFinishing && !activity.isDestroyed) showTranslated()
    }
}

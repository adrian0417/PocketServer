package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.cleanup.TagInfo

/**
 * Diálogos de búsqueda avanzada y ordenación (v1.19.0): opciones
 * comprensibles, una por fila, con limpiar/aplicar. Responsive: el
 * contenido desplaza y cada objetivo mide al menos 48 dp.
 */
object MoreDriveUi {

    fun promptSort(
        activity: Activity,
        current: FileSort,
        onChosen: (FileSort) -> Unit
    ) {
        val options = FileSort.entries
        AlertDialog.Builder(activity)
            .setTitle("Ordenar por")
            .setSingleChoiceItems(
                options.map { it.label }.toTypedArray(),
                options.indexOf(current)
            ) { dialog, which ->
                dialog.dismiss()
                onChosen(options[which])
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    fun promptFilters(
        activity: Activity,
        current: AdvancedSearch,
        folders: List<DriveFolder>,
        albums: List<Album>,
        tags: List<TagInfo> = emptyList(),
        onApply: (AdvancedSearch) -> Unit
    ) {
        var draft = current
        val nowSec = System.currentTimeMillis() / 1000
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4),
                activity.dp(20), activity.dp(8))
        }
        content.addView(activity.caption(
            "Combina los filtros que quieras; se aplican a la vez " +
                "sobre el servidor.", topMarginDp = 0))

        fun rowButton(text: () -> String, action: () -> Unit) =
            activity.secondaryButton(text()) { action() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = activity.dp(8) }
                minHeight = activity.dp(48)
            }

        fun choose(
            title: String,
            labels: List<String>,
            selected: Int,
            onPick: (Int) -> Unit
        ) {
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setSingleChoiceItems(
                    labels.toTypedArray(), selected
                ) { dialog, which ->
                    dialog.dismiss()
                    onPick(which)
                }
                .setNegativeButton("Cancelar", null)
                .showTranslated()
        }

        lateinit var typeButton: android.widget.Button
        lateinit var favoriteButton: android.widget.Button
        lateinit var folderButton: android.widget.Button
        lateinit var albumButton: android.widget.Button
        lateinit var takenButton: android.widget.Button
        lateinit var uploadedButton: android.widget.Button
        lateinit var sizeButton: android.widget.Button
        lateinit var tagButton: android.widget.Button

        fun refreshLabels() {
            typeButton.text = "Tipo: " + (draft.type?.let {
                AdvancedSearch.TYPE_LABELS[it] ?: it
            } ?: "Todos")
            favoriteButton.text = "Favoritos: " + when (draft.favorite) {
                true -> "Solo favoritos"
                false -> "Sin favoritos"
                null -> "Todos"
            }
            folderButton.text = "Carpeta: " + when {
                draft.folderId == null -> "Todas"
                draft.folderId == "root" -> "Raíz"
                else -> draft.folderLabel.ifBlank { draft.folderId }
            }
            albumButton.text = "Álbum: " + when {
                draft.albumId == null -> "Todos"
                else -> draft.albumLabel.ifBlank { draft.albumId }
            }
            takenButton.text = "Fecha original: " +
                dateLabel(draft.takenFromSec, nowSec)
            uploadedButton.text = "Fecha de subida: " +
                dateLabel(draft.uploadedFromSec, nowSec)
            sizeButton.text = "Tamaño: " + sizeLabel(draft)
            tagButton.text = "Etiqueta: " + (draft.tag ?: "Todas")
        }

        typeButton = rowButton({ "Tipo" }) {
            val keys = listOf<String?>(null) +
                AdvancedSearch.TYPE_LABELS.keys
            choose(
                "Tipo de archivo",
                listOf("Todos") + AdvancedSearch.TYPE_LABELS.values,
                keys.indexOf(draft.type).coerceAtLeast(0)
            ) { which ->
                draft = draft.copy(type = keys[which])
                refreshLabels()
            }
        }
        favoriteButton = rowButton({ "Favoritos" }) {
            val values = listOf<Boolean?>(null, true, false)
            choose(
                "Favoritos",
                listOf("Todos", "Solo favoritos", "Sin favoritos"),
                values.indexOf(draft.favorite).coerceAtLeast(0)
            ) { which ->
                draft = draft.copy(favorite = values[which])
                refreshLabels()
            }
        }
        folderButton = rowButton({ "Carpeta" }) {
            val labels = listOf("Todas", "Raíz") +
                folders.map { it.path }
            val selected = when {
                draft.folderId == null -> 0
                draft.folderId == "root" -> 1
                else -> folders.indexOfFirst {
                    it.id == draft.folderId
                }.let { if (it < 0) 0 else it + 2 }
            }
            choose("Carpeta", labels, selected) { which ->
                draft = when (which) {
                    0 -> draft.copy(folderId = null, folderLabel = "")
                    1 -> draft.copy(
                        folderId = "root", folderLabel = "Raíz")
                    else -> folders[which - 2].let {
                        draft.copy(folderId = it.id,
                            folderLabel = it.path)
                    }
                }
                refreshLabels()
            }
        }
        albumButton = rowButton({ "Álbum" }) {
            val labels = listOf("Todos") + albums.map { it.name }
            val selected = if (draft.albumId == null) {
                0
            } else {
                albums.indexOfFirst { it.id == draft.albumId }
                    .let { if (it < 0) 0 else it + 1 }
            }
            choose("Álbum", labels, selected) { which ->
                draft = if (which == 0) {
                    draft.copy(albumId = null, albumLabel = "")
                } else {
                    albums[which - 1].let {
                        draft.copy(albumId = it.id,
                            albumLabel = it.name)
                    }
                }
                refreshLabels()
            }
        }
        takenButton = rowButton({ "Fecha original" }) {
            choose(
                "Fecha original",
                AdvancedSearch.DATE_RANGES.map { it.first },
                dateIndex(draft.takenFromSec, nowSec)
            ) { which ->
                draft = draft.copy(
                    takenFromSec = AdvancedSearch.sinceSec(
                        AdvancedSearch.DATE_RANGES[which].second, nowSec),
                    takenToSec = null
                )
                refreshLabels()
            }
        }
        uploadedButton = rowButton({ "Fecha de subida" }) {
            choose(
                "Fecha de subida",
                AdvancedSearch.DATE_RANGES.map { it.first },
                dateIndex(draft.uploadedFromSec, nowSec)
            ) { which ->
                draft = draft.copy(
                    uploadedFromSec = AdvancedSearch.sinceSec(
                        AdvancedSearch.DATE_RANGES[which].second, nowSec),
                    uploadedToSec = null
                )
                refreshLabels()
            }
        }
        sizeButton = rowButton({ "Tamaño" }) {
            choose(
                "Tamaño",
                AdvancedSearch.SIZE_RANGES.map { it.first },
                sizeIndex(draft)
            ) { which ->
                val range = AdvancedSearch.SIZE_RANGES[which].second
                draft = draft.copy(
                    minSizeBytes = range.first,
                    maxSizeBytes = range.second
                )
                refreshLabels()
            }
        }
        tagButton = rowButton({ "Etiqueta" }) {
            val labels = listOf("Todas") + tags.map { it.name }
            val selected = if (draft.tag == null) 0 else
                tags.indexOfFirst {
                    it.name.equals(draft.tag, ignoreCase = true)
                }.let { if (it < 0) 0 else it + 1 }
            choose("Etiqueta", labels, selected) { which ->
                draft = draft.copy(
                    tag = if (which == 0) null else tags[which - 1].name)
                refreshLabels()
            }
        }
        listOf(
            typeButton, favoriteButton, folderButton, albumButton,
            takenButton, uploadedButton, sizeButton, tagButton
        ).forEach { content.addView(it) }
        refreshLabels()

        AlertDialog.Builder(activity)
            .setTitle("Filtros de búsqueda")
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton("Aplicar") { _, _ -> onApply(draft) }
            .setNeutralButton("Limpiar") { _, _ ->
                onApply(AdvancedSearch())
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun dateIndex(fromSec: Long?, nowSec: Long): Int {
        if (fromSec == null) return 0
        val days = (nowSec - fromSec) / 86_400L
        return AdvancedSearch.DATE_RANGES.indexOfFirst {
            it.second == days
        }.coerceAtLeast(0)
    }

    private fun dateLabel(fromSec: Long?, nowSec: Long): String {
        if (fromSec == null) return "Cualquier fecha"
        val index = dateIndex(fromSec, nowSec)
        return if (index > 0) {
            AdvancedSearch.DATE_RANGES[index].first
        } else {
            "Desde una fecha"
        }
    }

    private fun sizeIndex(draft: AdvancedSearch): Int =
        AdvancedSearch.SIZE_RANGES.indexOfFirst {
            it.second.first == draft.minSizeBytes &&
                it.second.second == draft.maxSizeBytes
        }.coerceAtLeast(0)

    private fun sizeLabel(draft: AdvancedSearch): String {
        val index = sizeIndex(draft)
        return if (index > 0 ||
            (draft.minSizeBytes == null && draft.maxSizeBytes == null)
        ) {
            AdvancedSearch.SIZE_RANGES[index].first
        } else {
            "Rango personalizado"
        }
    }
}

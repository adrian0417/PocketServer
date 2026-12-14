package es.redmidrive.app.cleanup

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dialogField
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.secondaryButton
import kotlin.concurrent.thread
import es.redmidrive.app.DetailLogic
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiLogic

/**
 * Diálogos Más Drive 3B (v1.20.0): etiquetas, comentarios y
 * versiones. La red va por GalleryRepository en hilo; la UI solo
 * recoge texto y muestra resultados. Objetivos ≥48 dp, contenido
 * desplazable en estrecho/fuente grande.
 */
object MoreDriveBUi {

    /** Añadir etiquetas separadas por comas. */
    fun promptAddTags(
        activity: Activity,
        title: String,
        onSubmit: (List<String>) -> Unit
    ) {
        val field = activity.input("Etiquetas separadas por comas")
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(
                "Máximo ${TagLogic.MAX_TAGS} por elemento, " +
                    "${TagLogic.MAX_TAG_LENGTH} caracteres cada una. " +
                    "Ejemplo: Viaje, familia")
            .setView(activity.dialogField(field))
            .setPositiveButton("Añadir") { _, _ ->
                val tags = TagLogic.parse(field.text.toString())
                if (tags.isNotEmpty()) onSubmit(tags)
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    fun promptComment(
        activity: Activity,
        title: String,
        initial: String = "",
        onSubmit: (String) -> Unit
    ) {
        val field = activity.input("Comentario", initial).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(
                "Máximo ${TagLogic.MAX_COMMENT_LENGTH} caracteres. " +
                    "Viaja en los backups; la actividad no guarda " +
                    "el texto.")
            .setView(activity.dialogField(field))
            .setPositiveButton("Guardar") { _, _ ->
                val body = field.text.toString().trim()
                if (TagLogic.commentError(body) == null) onSubmit(body)
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    /** Lista de comentarios con añadir/editar/borrar. */
    fun showComments(
        activity: Activity,
        repository: GalleryRepository,
        targetType: String,
        targetId: String,
        targetName: String,
        toast: (String) -> Unit,
        onChanged: () -> Unit
    ) {
        toast("Cargando comentarios…")
        thread {
            val comments = runCatching {
                repository.comments(targetType, targetId)
            }.getOrElse {
                activity.runOnUiThread {
                    toast(UiLogic.friendlyError(it.message))
                }
                return@thread
            }
            activity.runOnUiThread {
                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(activity.dp(20), activity.dp(4),
                        activity.dp(20), activity.dp(8))
                }
                if (comments.isEmpty()) {
                    content.addView(activity.caption(
                        "Sin comentarios todavía.", topMarginDp = 0))
                }
                for (comment in comments) {
                    content.addView(activity.label(
                        comment.body, 15f, topMarginDp = 12))
                    content.addView(activity.caption(
                        formatDate(comment.createdAtSec) +
                            if (comment.updatedAtSec >
                                comment.createdAtSec
                            ) {
                                " · editado"
                            } else {
                                ""
                            }))
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    row.addView(activity.secondaryButton("Editar") {
                        promptComment(
                            activity, "Editar comentario",
                            comment.body) { body ->
                            mutate(activity, toast, onChanged) {
                                repository.updateComment(
                                    comment.id, body)
                                "Comentario editado."
                            }
                        }
                    })
                    row.addView(activity.secondaryButton("Borrar") {
                        AlertDialog.Builder(activity)
                            .setTitle("Borrar comentario")
                            .setMessage(
                                "Se borrará este comentario de " +
                                    "«$targetName».")
                            .setPositiveButton("Borrar") { _, _ ->
                                mutate(activity, toast, onChanged) {
                                    repository.deleteComment(comment.id)
                                    "Comentario borrado."
                                }
                            }
                            .setNegativeButton("Cancelar", null)
                            .showTranslated()
                    })
                    content.addView(row)
                }
                AlertDialog.Builder(activity)
                    .setTitle("Comentarios · $targetName")
                    .setView(ScrollView(activity).apply {
                        addView(content)
                    })
                    .setPositiveButton("Añadir comentario") { _, _ ->
                        promptComment(
                            activity, "Nuevo comentario") { body ->
                            mutate(activity, toast, onChanged) {
                                repository.addComment(
                                    targetType, targetId, body)
                                "Comentario añadido."
                            }
                        }
                    }
                    .setNegativeButton("Cerrar", null)
                    .showTranslated()
            }
        }
    }

    /** Historial de versiones: descargar/restaurar sin perder nada. */
    fun showVersions(
        activity: Activity,
        repository: GalleryRepository,
        file: DriveFile,
        toast: (String) -> Unit,
        onRestored: (DriveFile) -> Unit,
        onDownload: (FileVersion) -> Unit
    ) {
        toast("Cargando versiones…")
        thread {
            val versions = runCatching {
                repository.versions(file.id)
            }.getOrElse {
                activity.runOnUiThread {
                    toast(UiLogic.friendlyError(it.message))
                }
                return@thread
            }
            activity.runOnUiThread {
                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(activity.dp(20), activity.dp(4),
                        activity.dp(20), activity.dp(8))
                }
                content.addView(activity.caption(
                    "Restaurar una versión antigua crea una versión " +
                        "nueva con ese contenido: la actual no se " +
                        "pierde. La subida automática nunca crea " +
                        "versiones; sí la manual con el mismo nombre " +
                        "en la misma carpeta.",
                    topMarginDp = 0))
                for (version in versions) {
                    content.addView(activity.label(
                        "Versión ${version.versionNo}" +
                            if (version.isCurrent) " · actual" else "",
                        15f, bold = true, topMarginDp = 14))
                    content.addView(activity.caption(
                        "${formatBytes(version.size)} · " +
                            "${formatDate(version.createdAtSec)} · " +
                            "${version.sourceLabel}\nSHA-256: " +
                            DetailLogic.shortHash(version.sha256)))
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    row.addView(activity.secondaryButton("Descargar") {
                        onDownload(version)
                    })
                    if (!version.isCurrent) {
                        row.addView(
                            activity.secondaryButton("Restaurar") {
                                AlertDialog.Builder(activity)
                                    .setTitle(
                                        "Restaurar versión " +
                                            version.versionNo)
                                    .setMessage(
                                        "Pasará a ser el contenido " +
                                            "actual como una versión " +
                                            "nueva; la de ahora queda " +
                                            "en el historial.")
                                    .setPositiveButton(
                                        "Restaurar") { _, _ ->
                                        thread {
                                            runCatching {
                                                repository
                                                    .restoreVersion(
                                                        file.id,
                                                        version.id)
                                            }.onSuccess { updated ->
                                                activity.runOnUiThread {
                                                    toast(
                                                        "Versión " +
                                                            "restaurada.")
                                                    onRestored(updated)
                                                }
                                            }.onFailure {
                                                activity.runOnUiThread {
                                                    toast(
                                                        UiLogic
                                                            .friendlyError(
                                                                it.message))
                                                }
                                            }
                                        }
                                    }
                                    .setNegativeButton(
                                        "Cancelar", null)
                                    .showTranslated()
                            })
                    }
                    content.addView(row)
                }
                AlertDialog.Builder(activity)
                    .setTitle("Versiones · ${file.name}")
                    .setView(ScrollView(activity).apply {
                        addView(content)
                    })
                    .setNegativeButton("Cerrar", null)
                    .showTranslated()
            }
        }
    }

    private fun mutate(
        activity: Activity,
        toast: (String) -> Unit,
        onChanged: () -> Unit,
        block: () -> String
    ) {
        thread {
            runCatching { block() }
                .onSuccess { message ->
                    activity.runOnUiThread {
                        toast(message)
                        onChanged()
                    }
                }
                .onFailure {
                    activity.runOnUiThread {
                        toast(UiLogic.friendlyError(it.message))
                    }
                }
        }
    }
}

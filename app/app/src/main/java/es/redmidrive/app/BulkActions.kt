package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dialogField
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.theme
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Controlador UI reutilizable del borrado masivo (v1.10.0), compartido por
 * la galería (papelera + zona de riesgo) y Ajustes (zona de riesgo) para
 * no duplicar diálogos ni reglas:
 *
 * 1. Recuento previo (`/api/trash` + `/api/stats`, o paginación) con
 *    nº de archivos, tamaño y antigüedad de la papelera si hay datos.
 * 2. Confirmación explícita: doble diálogo para «Borrar todo», simple
 *    para restaurar y reforzada (escribir VACIAR) para vaciar. Cancelar
 *    es siempre la opción segura y ningún botón destructivo es el de
 *    «atrás»/defecto.
 * 3. Ejecución con progreso no cancelable (el servidor puede completar
 *    aunque se cierre la app), error accionable y refresco al terminar
 *    (también tras error: el estado pudo cambiar parcialmente).
 *
 * Sin auto-purga: nada se borra definitivamente sin esta confirmación.
 */
class BulkActionsController(
    private val activity: Activity,
    private val repository: GalleryRepository,
    /** Refresca galería/papelera/stats tras éxito o error de ejecución. */
    private val onChanged: (BulkAction, BulkResult?) -> Unit,
    /** Deshabilita los botones bulk de la pantalla mientras dura. */
    private val onBusyChanged: (Boolean) -> Unit = {},
    /** Mensaje de estado en la pantalla (además del toast). */
    private val reportStatus: (String) -> Unit = {}
) {
    fun confirmTrashAll() = start(BulkAction.TRASH_ALL)
    fun confirmRestoreAll() = start(BulkAction.RESTORE_ALL)
    fun confirmPurgeTrash() = start(BulkAction.PURGE_TRASH)

    private fun start(action: BulkAction) {
        // Un solo flujo bulk en todo el proceso (galería y ajustes).
        if (!busy.compareAndSet(false, true)) {
            toast("Ya hay una operación masiva en curso.")
            return
        }
        onBusyChanged(true)
        var cancelled = false
        val progress = progressDialog(
            when (action) {
                BulkAction.TRASH_ALL -> "Contando archivos del Drive…"
                BulkAction.RESTORE_ALL, BulkAction.PURGE_TRASH ->
                    "Contando archivos de la papelera…"
            },
            cancelable = true
        ) { cancelled = true }
        thread {
            try {
                val summary = repository.bulkSummary()
                ui {
                    progress.dismiss()
                    if (cancelled) {
                        finish()
                    } else {
                        showConfirm(action, summary)
                    }
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "bulk resumen", e)
                ui {
                    progress.dismiss()
                    finish()
                    if (!cancelled) {
                        showError(
                            "No se pudo obtener el recuento",
                            UiLogic.friendlyError(e.message) +
                                "\n\nNo se ha hecho ningún cambio."
                        )
                    }
                }
            }
        }
    }

    private fun showConfirm(action: BulkAction, summary: BulkSummary) {
        if (BulkLogic.isEmpty(action, summary)) {
            finish()
            val message = when (action) {
                BulkAction.TRASH_ALL ->
                    "No hay archivos en el Drive: no hay nada que enviar " +
                        "a la papelera."
                BulkAction.RESTORE_ALL ->
                    "La papelera está vacía: no hay nada que restaurar."
                BulkAction.PURGE_TRASH ->
                    "La papelera está vacía: no hay nada que vaciar."
            }
            reportStatus(message)
            AlertDialog.Builder(activity)
                .setTitle(titleFor(action))
                .setMessage(message)
                .setPositiveButton("Entendido", null)
                .showSafe()
            return
        }
        when (action) {
            BulkAction.TRASH_ALL -> AlertDialog.Builder(activity)
                .setTitle("Borrar todo el Drive")
                .setMessage(trashMessage(summary))
                .setPositiveButton("Continuar…") { _, _ ->
                    // Segunda confirmación: un toque accidental no basta.
                    AlertDialog.Builder(activity)
                        .setTitle("¿Enviar todo a la papelera?")
                        .setMessage(
                            "${countAndSize(summary, action)} pasarán a la " +
                                "papelera de NestStore. Es un borrado lógico y " +
                                "recuperable desde Galería → Papelera → " +
                                "«Restaurar todo». Los originales de este " +
                                "teléfono no se tocan."
                        )
                        .setPositiveButton("Enviar todo a la papelera") { _, _ ->
                            execute(action)
                        }
                        .setNegativeButton("Cancelar") { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .showSafe()
                }
                .setNegativeButton("Cancelar") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .showSafe()

            BulkAction.RESTORE_ALL -> AlertDialog.Builder(activity)
                .setTitle("Restaurar todo")
                .setMessage(restoreMessage(summary))
                .setPositiveButton("Restaurar todo") { _, _ -> execute(action) }
                .setNegativeButton("Cancelar") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .showSafe()

            BulkAction.PURGE_TRASH -> showPurgeConfirm(summary)
        }
    }

    /** Confirmación reforzada: el botón solo se activa escribiendo VACIAR. */
    private fun showPurgeConfirm(summary: BulkSummary) {
        val field = activity.input("Escribe ${BulkLogic.PURGE_CONFIRM_WORD}").apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            contentDescription =
                "Escribe ${BulkLogic.PURGE_CONFIRM_WORD} para confirmar " +
                    "el vaciado permanente de la papelera"
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(activity.label(purgeMessage(summary), 15f, topMarginDp = 4).apply {
                setPadding(activity.dp(20), 0, activity.dp(20), 0)
            })
            addView(activity.dialogField(field))
            addView(activity.caption(
                "Escribe ${BulkLogic.PURGE_CONFIRM_WORD} para activar el botón."
            ).apply { setPadding(activity.dp(20), 0, activity.dp(20), activity.dp(4)) })
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Vaciar la papelera")
            .setView(container)
            .setPositiveButton("Vaciar permanentemente") { _, _ ->
                execute(BulkAction.PURGE_TRASH)
            }
            .setNegativeButton("Cancelar") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.isEnabled = false
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) = Unit
                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) = Unit
                override fun afterTextChanged(s: Editable?) {
                    positive.isEnabled =
                        BulkLogic.purgeConfirmed(s?.toString().orEmpty())
                }
            })
        }
        if (!activity.isFinishing && !activity.isDestroyed) {
            runCatching { dialog.showTranslated() }
                .onFailure {
                    CrashLog.record(activity, "diálogo bulk", it)
                    finish()
                }
        } else {
            finish()
        }
    }

    private fun execute(action: BulkAction) {
        val progress = progressDialog(
            when (action) {
                BulkAction.TRASH_ALL -> "Enviando todo a la papelera…"
                BulkAction.RESTORE_ALL -> "Restaurando la papelera…"
                BulkAction.PURGE_TRASH -> "Vaciando la papelera…"
            },
            cancelable = false
        ) { }
        reportStatus(
            when (action) {
                BulkAction.TRASH_ALL -> "Enviando todo a la papelera…"
                BulkAction.RESTORE_ALL -> "Restaurando la papelera…"
                BulkAction.PURGE_TRASH -> "Vaciando la papelera…"
            }
        )
        thread {
            try {
                val result = repository.bulkAction(action)
                ui {
                    progress.dismiss()
                    finish()
                    val message = successMessage(action, result)
                    reportStatus(message)
                    toast(message)
                    onChanged(action, result)
                }
            } catch (e: Throwable) {
                CrashLog.record(activity, "bulk ${action.segment}", e)
                ui {
                    progress.dismiss()
                    finish()
                    val message = UiLogic.friendlyError(e.message)
                    reportStatus("Operación masiva fallida: $message")
                    // Refrescar igualmente: el estado pudo cambiar.
                    onChanged(action, null)
                    showError(
                        "No se pudo completar",
                        "$message\n\nLa galería se ha actualizado para " +
                            "mostrar el estado actual de NestStore."
                    )
                }
            }
        }
    }

    // ---- Textos de los diálogos ----

    private fun titleFor(action: BulkAction): String = when (action) {
        BulkAction.TRASH_ALL -> "Borrar todo el Drive"
        BulkAction.RESTORE_ALL -> "Restaurar todo"
        BulkAction.PURGE_TRASH -> "Vaciar la papelera"
    }

    private fun countAndSize(summary: BulkSummary, action: BulkAction): String {
        val count = BulkLogic.filesText(summary.countFor(action))
        val bytes = summary.bytesFor(action)
        val size = if (bytes != null) " (${formatBytes(bytes)})" else ""
        val partial = if (summary.truncated) " (recuento parcial)" else ""
        return "$count$size$partial"
    }

    private fun trashAgeLine(summary: BulkSummary): String {
        val age = BulkLogic.trashAgeText(
            summary.oldestDeletedAtSec, System.currentTimeMillis() / 1000
        ) ?: return ""
        val since = summary.oldestDeletedAtSec?.let {
            " (desde el ${formatDate(it)})"
        }.orEmpty()
        return "\n$age$since"
    }

    private fun trashMessage(summary: BulkSummary): String =
        "Se enviarán a la papelera ${countAndSize(summary, BulkAction.TRASH_ALL)} " +
            "del Drive de NestStore: todos, también los que no se ven con la " +
            "búsqueda, carpeta o filtro actuales.\n\n" +
            "Es un borrado lógico: no se libera espacio y podrás " +
            "restaurarlo todo desde Galería → Papelera. No afecta a los " +
            "originales de este teléfono ni a las copias externas ya " +
            "confirmadas. Las carpetas se conservan."

    private fun restoreMessage(summary: BulkSummary): String =
        "Se restaurarán ${countAndSize(summary, BulkAction.RESTORE_ALL)} " +
            "de la papelera a su carpeta original." +
            trashAgeLine(summary) +
            "\n\nNo se toca ningún original de este teléfono."

    private fun purgeMessage(summary: BulkSummary): String =
        "Se borrarán definitivamente " +
            "${countAndSize(summary, BulkAction.PURGE_TRASH)} de la " +
            "papelera de NestStore. Solo afecta a la papelera: los archivos " +
            "vivos no se tocan." +
            trashAgeLine(summary) +
            "\n\nEsta acción no se puede deshacer y no hay auto-purga: " +
            "solo ocurre ahora, porque lo confirmas. Si otro archivo " +
            "comparte el mismo contenido, el objeto físico se conserva. " +
            "Los originales de este teléfono no se tocan."

    private fun successMessage(action: BulkAction, result: BulkResult): String {
        val affected = result.affectedFiles?.let { count ->
            val bytes = result.logicalBytes?.let { " (${formatBytes(it)})" }
                .orEmpty()
            "${BulkLogic.filesText(count)}$bytes"
        }
        return when (action) {
            BulkAction.TRASH_ALL ->
                if (affected != null) {
                    "Enviados a la papelera: $affected. Puedes restaurarlos " +
                        "desde Galería → Papelera."
                } else {
                    "Todo el Drive está ahora en la papelera. Puedes " +
                        "restaurarlo desde Galería → Papelera."
                }
            BulkAction.RESTORE_ALL ->
                if (affected != null) "Restaurados: $affected."
                else "Papelera restaurada."
            BulkAction.PURGE_TRASH ->
                if (affected != null) "Papelera vaciada: $affected."
                else "Papelera vaciada permanentemente."
        }
    }

    // ---- Infraestructura de diálogo/estado ----

    private fun progressDialog(
        message: String,
        cancelable: Boolean,
        onCancel: () -> Unit
    ): AlertDialog {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(activity.dp(20), activity.dp(16), activity.dp(20), activity.dp(8))
            addView(ProgressBar(activity).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(activity.dp(36), activity.dp(36))
            })
            addView(TextView(activity).apply {
                text = message
                textSize = 15f
                setTextColor(activity.theme().onSurface)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = activity.dp(16) }
            })
        }
        val builder = AlertDialog.Builder(activity)
            .setView(row)
            .setCancelable(cancelable)
        if (cancelable) {
            builder.setNegativeButton("Cancelar") { _, _ -> onCancel() }
            builder.setOnCancelListener { onCancel() }
        }
        val dialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        if (!activity.isFinishing && !activity.isDestroyed) {
            runCatching { dialog.showTranslated() }
                .onFailure { CrashLog.record(activity, "diálogo bulk", it) }
        }
        return dialog
    }

    private fun showError(title: String, message: String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Entendido", null)
            .showSafe()
    }

    /** Libera el bloqueo global y rehabilita los botones de la pantalla. */
    private fun finish() {
        busy.set(false)
        onBusyChanged(false)
    }

    private fun AlertDialog.Builder.showSafe() {
        if (activity.isFinishing || activity.isDestroyed) {
            finish()
            return
        }
        runCatching { showTranslated() }
            .onFailure {
                CrashLog.record(activity, "diálogo bulk", it)
                finish()
            }
    }

    private fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                // Si la actividad murió, liberar el bloqueo igualmente:
                // si no, el flujo bulk quedaría ocupado para siempre.
                if (!activity.isDestroyed) block() else finish()
            } catch (t: Throwable) {
                CrashLog.record(activity, "bulk UI", t)
                finish()
            }
        }
    }

    private fun toast(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            Toast.makeText(activity, UiKit.tr(message), Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Evita flujos bulk simultáneos desde galería y ajustes. */
        private val busy = AtomicBoolean(false)
    }
}

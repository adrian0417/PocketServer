package es.redmidrive.app.settings

import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiLogic
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.showTranslated

/**
 * Notas: pantalla dedicada listar/crear/editar/borrar contra el
 * servicio ligero `notas` tras el proxy autenticado.
 *
 * API del servidor (confirmada por coordinación):
 * - GET    notes           -> {"notes":[{id,text,created_at,
 *                              updated_at?}]}
 * - POST   notes           {"text": …}
 * - PUT    notes/{id}      {"text": …}  (PATCH si PUT no existe)
 * - DELETE notes/{id}
 * La app nunca trunca el texto en silencio: envía la nota entera
 * y, si el servidor impone un límite, muestra su error y conserva
 * el borrador. El texto de las notas es dato del usuario: no se
 * traduce (NO_I18N_TAG). Resto de textos vía [I18n] ES/EN.
 */
object NotesLogic {
    const val SERVICE_ID = "notas"
    const val SCREEN_ID = "notas"

    data class Note(
        val id: String, val text: String,
        val createdAtSec: Long, val updatedAtSec: Long = 0L
    ) {
        val edited: Boolean
            get() = updatedAtSec > createdAtSec && createdAtSec > 0
    }

    /** Epoch en segundos o milisegundos -> segundos (0 si no hay). */
    fun epochSec(value: Any?): Long {
        val raw = (value as? Number)?.toLong() ?: return 0L
        return if (raw > 10_000_000_000L) raw / 1000 else raw
    }

    fun parseNotes(data: Map<String, Any?>): List<Note> {
        val raw = data["notes"] as? List<*> ?: return emptyList()
        val notes = raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val text = map["text"]?.toString().orEmpty()
            if (text.isBlank()) return@mapNotNull null
            Note(
                id = map["id"]?.toString().orEmpty(),
                // Sin truncar: la nota se muestra entera.
                text = text,
                createdAtSec = epochSec(
                    map["created_at"] ?: map["createdAt"]),
                updatedAtSec = epochSec(
                    map["updated_at"] ?: map["updatedAt"])
            )
        }
        // Más recientes primero si hay fechas; si no, el orden
        // inverso al del servidor (histórico: ascendente).
        return if (notes.any { it.createdAtSec > 0 }) {
            notes.sortedByDescending {
                maxOf(it.createdAtSec, it.updatedAtSec)
            }
        } else {
            notes.reversed()
        }
    }

    fun dateLabel(note: Note): String = when {
        note.edited -> I18n.t(
            "notes.edited", I18n.current,
            I18n.formatDate(note.updatedAtSec))
        note.createdAtSec > 0 -> I18n.t(
            "notes.created", I18n.current,
            I18n.formatDate(note.createdAtSec))
        else -> I18n.t("notes.no_date")
    }

    /** 413/409 del servidor con texto propio, sin códigos crudos. */
    fun friendly(raw: String?): String {
        val text = raw.orEmpty()
        return when {
            "413" in text || "texto_demasiado_largo" in text ->
                I18n.t("notes.too_long")
            "409" in text || "limite_notas" in text ->
                I18n.t("notes.limit")
            else -> UiLogic.friendlyError(raw)
        }
    }

    fun errorText(raw: String?): String = I18n.t(
        "notes.error", I18n.current, friendly(raw))
}

class NotesUi(
    private val activity: Activity,
    private val repository: GalleryRepository
) {
    private lateinit var statusView: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var newNoteField: EditText
    private var busy = false

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle(I18n.t("notes.title")))
            val card = card()
            card.addView(caption(
                I18n.t("notes.desc"), topMarginDp = 0))
            statusView = label(
                I18n.t("notes.loading"), 14f, topMarginDp = 8)
            card.addView(statusView)
            listBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(listBox)
            newNoteField = input(I18n.t("notes.hint"))
            newNoteField.isSingleLine = false
            newNoteField.minLines = 2
            card.addView(newNoteField)
            card.addView(primaryButton(I18n.t("notes.save")) {
                create()
            })
            card.addView(secondaryButton(I18n.t("notes.refresh")) {
                refresh()
            })
            parent.addView(card)
        }
    }

    private fun ensureService() {
        val entry = repository.platformServices().services
            .firstOrNull { it.id == NotesLogic.SERVICE_ID }
            ?: error(I18n.t("notes.no_service"))
        var current = entry
        if (!current.installed) {
            current = repository.serviceAction(
                NotesLogic.SERVICE_ID, "install")
        }
        if (!current.enabled) {
            current = repository.serviceAction(
                NotesLogic.SERVICE_ID, "enable")
        }
        if (!current.isRunning) {
            runCatching {
                repository.serviceAction(
                    NotesLogic.SERVICE_ID, "start")
            }
        }
    }

    private fun fetchNotes(): List<NotesLogic.Note> {
        ensureService()
        return NotesLogic.parseNotes(repository.serviceInvokeMap(
            NotesLogic.SERVICE_ID, "notes"))
    }

    fun refresh() {
        if (busy || !::statusView.isInitialized) return
        busy = true
        statusView.text = I18n.t("notes.reading")
        thread {
            val result = runCatching { fetchNotes() }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { notes -> render(notes) }
                    .onFailure { error ->
                        statusView.text =
                            NotesLogic.errorText(error.message)
                    }
            }
        }
    }

    private fun render(notes: List<NotesLogic.Note>) {
        statusView.text = if (notes.isEmpty()) {
            I18n.t("notes.empty")
        } else {
            I18n.t(
                "notes.count", I18n.current,
                I18n.formatNumber(notes.size.toLong()))
        }
        listBox.removeAllViews()
        with(activity) {
            notes.forEach { note ->
                val card = card()
                card.addView(caption(
                    NotesLogic.dateLabel(note), topMarginDp = 0))
                card.addView(label("", 15f, topMarginDp = 4)
                    .apply {
                        // Dato del usuario: nunca traducir.
                        tag = UiKit.NO_I18N_TAG
                        text = note.text
                        setTextIsSelectable(true)
                    })
                if (note.id.isNotBlank()) {
                    card.addView(secondaryButton(
                        I18n.t("notes.edit")) {
                        edit(note)
                    })
                    card.addView(dangerButton(
                        I18n.t("notes.delete")) {
                        confirmDelete(note)
                    })
                }
                listBox.addView(card)
            }
        }
    }

    private fun create() {
        if (busy) return
        val text = newNoteField.text.toString().trim()
        if (text.isEmpty()) {
            statusView.text = I18n.t("notes.write_first")
            return
        }
        busy = true
        statusView.text = I18n.t("notes.saving")
        thread {
            val result = runCatching {
                ensureService()
                // Entera, sin truncar en silencio.
                repository.serviceInvokePostMap(
                    NotesLogic.SERVICE_ID, "notes",
                    mapOf("text" to text))
                fetchNotes()
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { notes ->
                    newNoteField.setText("")
                    render(notes)
                }.onFailure { error ->
                    // El borrador se conserva en el campo.
                    statusView.text =
                        NotesLogic.errorText(error.message)
                }
            }
        }
    }

    private fun edit(note: NotesLogic.Note) {
        if (busy) return
        val field = EditText(activity).apply {
            tag = UiKit.NO_I18N_TAG
            setText(note.text)
            setSelection(text.length)
            isSingleLine = false
            minLines = 3
        }
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("notes.edit_title"))
            .setView(field)
            .setPositiveButton(I18n.t("notes.save")) { _, _ ->
                val text = field.text.toString().trim()
                if (text.isEmpty()) {
                    statusView.text = I18n.t("notes.write_first")
                } else {
                    saveEdit(note, text)
                }
            }
            .setNegativeButton(
                I18n.t("action.cancel"), null)
            .showTranslated()
    }

    private fun saveEdit(note: NotesLogic.Note, text: String) {
        if (busy) return
        busy = true
        statusView.text = I18n.t("notes.saving")
        thread {
            val result = runCatching {
                ensureService()
                // PUT del servidor; PATCH como alternativa.
                runCatching {
                    repository.serviceInvokeMethodMap(
                        "PUT", NotesLogic.SERVICE_ID,
                        "notes/${note.id}", mapOf("text" to text))
                }.getOrElse {
                    repository.serviceInvokeMethodMap(
                        "PATCH", NotesLogic.SERVICE_ID,
                        "notes/${note.id}", mapOf("text" to text))
                }
                fetchNotes()
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { notes ->
                    render(notes)
                    statusView.text = I18n.t("notes.updated")
                }.onFailure { error ->
                    statusView.text = I18n.t(
                        "notes.edit_failed", I18n.current,
                        NotesLogic.friendly(error.message))
                }
            }
        }
    }

    private fun confirmDelete(note: NotesLogic.Note) {
        if (busy) return
        AlertDialog.Builder(activity)
            .setTitle(I18n.t("notes.delete_title"))
            .setMessage(I18n.t("notes.delete_msg"))
            .setPositiveButton(I18n.t("notes.delete")) { _, _ ->
                delete(note)
            }
            .setNegativeButton(I18n.t("action.cancel"), null)
            .showTranslated()
    }

    private fun delete(note: NotesLogic.Note) {
        if (busy) return
        busy = true
        statusView.text = I18n.t("common.working")
        thread {
            val result = runCatching {
                ensureService()
                repository.serviceInvokeMethodMap(
                    "DELETE", NotesLogic.SERVICE_ID,
                    "notes/${note.id}")
                fetchNotes()
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { notes ->
                    render(notes)
                    statusView.text = I18n.t("notes.deleted")
                }.onFailure { error ->
                    statusView.text = I18n.t(
                        "notes.delete_failed", I18n.current,
                        NotesLogic.friendly(error.message))
                }
            }
        }
    }
}

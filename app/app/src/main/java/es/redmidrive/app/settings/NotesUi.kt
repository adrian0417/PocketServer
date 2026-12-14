package es.redmidrive.app.settings

import android.app.Activity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiLogic
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle

/**
 * Notas (v1.49.0): pantalla dedicada listar/crear contra el
 * servicio ligero `notas` tras el proxy autenticado
 * (/svc/notas/notes). Antes «Abrir Notas» solo mostraba un
 * resumen con el conteo y no había UI para leer ni crear notas
 * desde la app. Instala/activa/arranca bajo demanda como
 * Sensores; nunca muestra JSON crudo. El texto de las notas es
 * dato del usuario: no se traduce (NO_I18N_TAG).
 */
object NotesLogic {
    const val SERVICE_ID = "notas"
    const val SCREEN_ID = "notas"

    data class Note(val id: String, val text: String,
                    val createdAtSec: Long)

    fun parseNotes(data: Map<String, Any?>): List<Note> {
        val raw = data["notes"] as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val text = map["text"]?.toString().orEmpty()
            if (text.isBlank()) return@mapNotNull null
            Note(
                id = map["id"]?.toString().orEmpty(),
                text = text.take(2000),
                createdAtSec = (map["created_at"] as? Number)
                    ?.toLong() ?: 0L
            )
        }.reversed()
    }

    fun errorText(raw: String?): String =
        "No se pudieron leer las notas. " +
            UiLogic.friendlyError(raw)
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
            parent.addView(sectionTitle("Notas"))
            val card = card()
            card.addView(caption(
                "Notas de texto en tu servidor doméstico, bajo " +
                    "demanda y solo en tu Wi-Fi. Se guardan en el " +
                    "móvil servidor, no en la nube.",
                topMarginDp = 0
            ))
            statusView = label(
                "Cargando notas…", 14f, topMarginDp = 8)
            card.addView(statusView)
            listBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(listBox)
            newNoteField = input("Escribe una nota…")
            newNoteField.isSingleLine = false
            newNoteField.minLines = 2
            card.addView(newNoteField)
            card.addView(primaryButton("Guardar nota") { create() })
            card.addView(secondaryButton("Actualizar notas") {
                refresh()
            })
            parent.addView(card)
        }
    }

    private fun ensureService() {
        val entry = repository.platformServices().services
            .firstOrNull { it.id == NotesLogic.SERVICE_ID }
            ?: error("el servidor no ofrece el servicio Notas")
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

    fun refresh() {
        if (busy || !::statusView.isInitialized) return
        busy = true
        statusView.text = "Leyendo notas del servidor…"
        thread {
            val result = runCatching {
                ensureService()
                NotesLogic.parseNotes(repository.serviceInvokeMap(
                    NotesLogic.SERVICE_ID, "notes"))
            }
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
            "Sin notas todavía. Escribe la primera abajo."
        } else {
            "${notes.size} nota(s)"
        }
        listBox.removeAllViews()
        with(activity) {
            notes.forEach { note ->
                val card = card()
                card.addView(label("", 15f, topMarginDp = 0)
                    .apply {
                        // Dato del usuario: nunca traducir.
                        tag = UiKit.NO_I18N_TAG
                        text = note.text
                        setTextIsSelectable(true)
                    })
                listBox.addView(card)
            }
        }
    }

    private fun create() {
        if (busy) return
        val text = newNoteField.text.toString().trim()
        if (text.isEmpty()) {
            statusView.text = "Escribe algo primero."
            return
        }
        busy = true
        statusView.text = "Guardando nota…"
        thread {
            val result = runCatching {
                ensureService()
                repository.serviceInvokePostMap(
                    NotesLogic.SERVICE_ID, "notes",
                    mapOf("text" to text.take(2000)))
                NotesLogic.parseNotes(repository.serviceInvokeMap(
                    NotesLogic.SERVICE_ID, "notes"))
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { notes ->
                    newNoteField.setText("")
                    render(notes)
                }.onFailure { error ->
                    statusView.text =
                        NotesLogic.errorText(error.message)
                }
            }
        }
    }
}

package es.redmidrive.app.settings

import android.app.Activity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiLogic
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.chip
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.styleChip
import es.redmidrive.app.i18n.I18n

/** Instala/activa/arranca un servicio del catálogo si hace falta. */
fun GalleryRepository.ensureService(serviceId: String, name: String) {
    var current = platformServices().services
        .firstOrNull { it.id == serviceId }
        ?: error("el servidor no ofrece el servicio $name")
    if (!current.installed) {
        current = serviceAction(serviceId, "install")
    }
    if (!current.enabled) {
        current = serviceAction(serviceId, "enable")
    }
    if (!current.isRunning) {
        runCatching { serviceAction(serviceId, "start") }
    }
}

object VoiceLogic {
    data class Preset(val id: String, val label: String,
                      val lang: String, val rate: Int, val pitch: Int)

    val PRESETS = listOf(
        Preset("loquendo-es", "España (tipo Loquendo)", "es", 170, 45),
        Preset("es-clara", "España clara", "es", 165, 50),
        Preset("es-femenina", "España femenina", "es", 165, 55),
        Preset("es-grave", "España grave", "es", 155, 35),
        Preset("en", "English", "en", 165, 50)
    )

    const val SERVICE_ID = "voz"
    val EFFECTS = listOf(
        "ding" to "🔔", "applause" to "👏", "drum" to "🥁",
        "fanfare" to "🎺", "alarm" to "⏰", "boom" to "💥",
        "rain" to "🌧️", "success" to "✅", "error" to "❌",
        "pause" to "⏸️"
    )

    fun statusLine(status: Map<String, Any?>): String {
        val ready = status["ready"] == true
        val speaking = status["speaking"] == true
        val queued = (status["queued"] as? Number)?.toInt() ?: 0
        val volume = (status["volume"] as? Number)?.toInt()
        val error = status["last_error"]?.toString().orEmpty()
        return when {
            !ready -> "Motor de voz no disponible en el servidor. " +
                "Instala espeak y pulseaudio en Termux."
            speaking -> "Hablando en el móvil servidor · " +
                "$queued en cola"
            queued > 0 -> "$queued mensaje(s) en cola"
            error.isNotBlank() -> "Último aviso: $error"
            else -> "Listo para hablar por el altavoz del servidor" +
                (volume?.let { " · volumen $it de 100" } ?: "")
        }
    }
}

class VoiceUi(
    private val activity: Activity,
    private val repository: GalleryRepository
) {
    private lateinit var statusView: TextView
    private lateinit var textField: EditText
    private lateinit var rateLabel: TextView
    private lateinit var pitchLabel: TextView
    private var preset = "loquendo-es"
    private var lang = "es"
    private var rate = 170
    private var pitch = 45
    private var busy = false
    private var volume = 80
    private lateinit var volumeLabel: TextView
    private val langChips = mutableMapOf<String, android.widget.Button>()

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle("Voz"))
            val card = card()
            card.addView(caption(
                "Escribe un texto y sonará en el altavoz del móvil " +
                    "servidor. Inserta efectos con botones, como " +
                    "[ding] o 🔔; son sintetizados y libres.",
                topMarginDp = 0
            ))
            statusView = label("Leyendo estado de Voz…", 14f,
                topMarginDp = 8)
            card.addView(statusView)
            textField = input("Escribe lo que debe decir el servidor…")
            textField.isSingleLine = false
            textField.minLines = 3
            textField.tag = UiKit.NO_I18N_TAG
            card.addView(textField)
            val effectsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            VoiceLogic.EFFECTS.forEach { (id, symbol) ->
                effectsRow.addView(chip("$symbol [$id]", false) {
                    insert("[$id] ")
                })
            }
            val effectsScroll = android.widget.HorizontalScrollView(
                activity).apply { addView(effectsRow) }
            card.addView(effectsScroll)
            card.addView(caption(
                "Voz libre eSpeak NG con acento de España; " +
                    "«tipo Loquendo» imita el estilo, no es Loquendo.",
                topMarginDp = 8))
            val langRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            VoiceLogic.PRESETS.forEach { (code, labelText, presetLang,
                                           presetRate, presetPitch) ->
                val button = chip(labelText, preset == code) {
                    preset = code
                    lang = presetLang
                    rate = presetRate
                    pitch = presetPitch
                    refreshLangChips()
                    refreshSliders()
                }
                langChips[code] = button
                langRow.addView(button)
            }
            card.addView(android.widget.HorizontalScrollView(activity)
                .apply { addView(langRow) })
            rateLabel = label("", 13f, topMarginDp = 8)
            card.addView(rateLabel)
            card.addView(seek(80, 320, rate) {
                rate = it; refreshSliders()
            })
            pitchLabel = label("", 13f, topMarginDp = 4)
            card.addView(pitchLabel)
            card.addView(seek(0, 99, pitch) {
                pitch = it; refreshSliders()
            })
            refreshSliders()
            volumeLabel = label("", 13f, topMarginDp = 8)
            card.addView(volumeLabel)
            card.addView(seek(0, 100, volume) {
                volume = it; refreshVolume()
            })
            refreshVolume()
            card.addView(caption(
                "El volumen es solo de este servicio en el servidor; " +
                    "no cambia el volumen general del móvil.",
                topMarginDp = 4))
            card.addView(secondaryButton("Aplicar volumen") {
                applyVolume(test = false)
            })
            card.addView(secondaryButton("Probar volumen") {
                applyVolume(test = true)
            })
            card.addView(secondaryButton("Silencio") {
                volume = 0; refreshVolume(); applyVolume(test = false)
            })
            card.addView(primaryButton("Hablar en el servidor") {
                speak()
            })
            card.addView(secondaryButton("Parar y vaciar cola") {
                stop()
            })
            card.addView(secondaryButton("Actualizar estado de Voz") {
                refresh()
            })
            parent.addView(card)
        }
    }

    private fun seek(min: Int, max: Int, value: Int,
                     onChange: (Int) -> Unit): SeekBar =
        SeekBar(activity).apply {
            this.max = max - min
            progress = value - min
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        bar: SeekBar?, progress: Int, fromUser: Boolean
                    ) = onChange(min + progress)
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
        }

    private fun refreshSliders() {
        if (::rateLabel.isInitialized) {
            rateLabel.text = "Velocidad: $rate palabras por minuto"
        }
        if (::pitchLabel.isInitialized) {
            pitchLabel.text = "Tono: $pitch de 99"
        }
    }

    private fun refreshVolume() {
        if (::volumeLabel.isInitialized) {
            volumeLabel.text = if (volume == 0) {
                "Volumen del servicio: silencio"
            } else {
                "Volumen del servicio: $volume de 100"
            }
        }
    }

    private fun applyVolume(test: Boolean) {
        if (busy) return
        busy = true
        thread {
            val result = runCatching {
                repository.ensureService(VoiceLogic.SERVICE_ID, "Voz")
                repository.serviceInvokePostMap(
                    VoiceLogic.SERVICE_ID, "volume",
                    mapOf("volume" to volume))
                if (test) {
                    repository.serviceInvokePostMap(
                        VoiceLogic.SERVICE_ID, "speak",
                        mapOf("text" to "[ding] Prueba de volumen",
                            "voice_preset" to preset,
                        "volume" to volume,
                            "volume" to volume))
                }
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { if (volume == 0) "Servicio en silencio"
                      else "Volumen del servicio: $volume de 100" },
                    { "No se pudo ajustar el volumen. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }

    private fun refreshLangChips() {
        langChips.forEach { (code, button) ->
            val labelText = VoiceLogic.PRESETS
                .firstOrNull { it.id == code }?.label ?: code
            activity.styleChip(button, preset == code, labelText)
        }
    }

    private fun insert(marker: String) {
        val start = textField.selectionStart.coerceAtLeast(0)
        textField.text.insert(start, marker)
        textField.setSelection(start + marker.length)
        textField.requestFocus()
    }

    fun refresh() {
        if (busy || !::statusView.isInitialized) return
        busy = true
        thread {
            val result = runCatching {
                repository.ensureService(VoiceLogic.SERVICE_ID, "Voz")
                repository.serviceInvokeMap(
                    VoiceLogic.SERVICE_ID, "status")
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { VoiceLogic.statusLine(it) },
                    { "No se pudo leer Voz. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }

    private fun speak() {
        if (busy) return
        val text = textField.text.toString().trim()
        if (text.isEmpty()) {
            statusView.text = "Escribe algo primero."
            return
        }
        busy = true
        statusView.text = "Enviando al altavoz del servidor…"
        thread {
            val result = runCatching {
                repository.ensureService(VoiceLogic.SERVICE_ID, "Voz")
                repository.serviceInvokePostMap(
                    VoiceLogic.SERVICE_ID, "speak",
                    mapOf("text" to text.take(2000), "lang" to lang,
                        "voice_preset" to preset,
                        "volume" to volume,
                        "rate" to rate, "pitch" to pitch))
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { "En cola para sonar en el móvil servidor" },
                    { "No se pudo hablar. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }

    private fun stop() {
        if (busy) return
        busy = true
        thread {
            val result = runCatching {
                repository.ensureService(VoiceLogic.SERVICE_ID, "Voz")
                repository.serviceInvokePostMap(
                    VoiceLogic.SERVICE_ID, "stop", emptyMap())
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { "Voz parada y cola vacía" },
                    { "No se pudo parar. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }
}

object AssistantLogic {
    const val SERVICE_ID = "asistente"

    fun statusLine(status: Map<String, Any?>): String {
        val downloading = status["downloading"] == true
        val installed = status["model_installed"] == true
        val runtime = status["runtime"]?.toString().orEmpty()
        val error = status["download_error"]?.toString().orEmpty()
            .ifBlank { status["last_error"]?.toString().orEmpty() }
        return when {
            downloading -> "Descargando modelo Qwen3-0.6B…"
            runtime.isBlank() ->
                "Falta llama.cpp en Termux: pkg install llama-cpp"
            !installed ->
                "Modelo no instalado. Descarga 462 MiB una vez; " +
                    "después funciona sin nube."
            error.isNotBlank() -> "Último aviso: $error"
            else -> "Listo: Qwen3-0.6B local · medido en Redmi 10C " +
                "a 20,8 tokens por segundo"
        }
    }
}

class AssistantUi(
    private val activity: Activity,
    private val repository: GalleryRepository
) {
    private lateinit var statusView: TextView
    private lateinit var chatBox: LinearLayout
    private lateinit var messageField: EditText
    private var busy = false
    private var lastAnswer = ""
    private val history = mutableListOf<Map<String, Any?>>()

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle("Asistente"))
            val card = card()
            card.addView(caption(
                "LLM ligero Qwen3-0.6B en el móvil servidor, sin " +
                    "nube. Útil para respuestas cortas; no es un " +
                    "modelo grande.",
                topMarginDp = 0
            ))
            statusView = label("Leyendo estado del Asistente…", 14f,
                topMarginDp = 8)
            card.addView(statusView)
            chatBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(chatBox)
            messageField = input("Pregunta algo al asistente…")
            messageField.isSingleLine = false
            messageField.minLines = 2
            messageField.tag = UiKit.NO_I18N_TAG
            card.addView(messageField)
            card.addView(primaryButton("Preguntar al asistente") {
                ask()
            })
            card.addView(secondaryButton(
                "Leer la respuesta en el servidor") { speakAnswer() })
            card.addView(secondaryButton(
                "Descargar modelo del asistente") { download() })
            card.addView(secondaryButton(
                "Actualizar estado del Asistente") { refresh() })
            parent.addView(card)
        }
    }

    fun refresh() {
        if (busy || !::statusView.isInitialized) return
        busy = true
        thread {
            val result = runCatching {
                repository.ensureService(
                    AssistantLogic.SERVICE_ID, "Asistente")
                repository.serviceInvokeMap(
                    AssistantLogic.SERVICE_ID, "status")
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { AssistantLogic.statusLine(it) },
                    { "No se pudo leer el Asistente. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }

    private fun addMessage(who: String, text: String) {
        with(activity) {
            val card = card()
            card.addView(label(who, 12f, topMarginDp = 0))
            card.addView(label("", 15f, topMarginDp = 2).apply {
                tag = UiKit.NO_I18N_TAG
                this.text = text
                setTextIsSelectable(true)
            })
            chatBox.addView(card)
        }
    }

    private fun ask() {
        if (busy) return
        val message = messageField.text.toString().trim()
        if (message.isEmpty()) {
            statusView.text = "Escribe una pregunta primero."
            return
        }
        busy = true
        addMessage("Tú", message)
        messageField.setText("")
        statusView.text = "Pensando en el móvil servidor…"
        val sentHistory = history.toList()
        thread {
            val result = runCatching {
                repository.ensureService(
                    AssistantLogic.SERVICE_ID, "Asistente")
                repository.serviceInvokePostMap(
                    AssistantLogic.SERVICE_ID, "chat",
                    mapOf("message" to message.take(4000),
                        "lang" to if (I18n.current == "en") "en"
                                  else "es",
                        "history" to sentHistory))
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { payload ->
                    val answer = payload["answer"]?.toString()
                        .orEmpty()
                    lastAnswer = answer
                    history += mapOf("role" to "user",
                        "content" to message)
                    history += mapOf("role" to "assistant",
                        "content" to answer)
                    while (history.size > 6) history.removeAt(0)
                    addMessage("Asistente", answer)
                    val seconds = (payload["elapsed_seconds"]
                        as? Number)?.toDouble()
                    statusView.text = if (seconds != null) {
                        "Respuesta en $seconds segundos"
                    } else "Respuesta lista"
                }.onFailure {
                    statusView.text = "El asistente no respondió. " +
                        UiLogic.friendlyError(it.message)
                }
            }
        }
    }

    private fun speakAnswer() {
        if (busy || lastAnswer.isBlank()) {
            if (lastAnswer.isBlank()) {
                statusView.text = "Todavía no hay respuesta que leer."
            }
            return
        }
        busy = true
        thread {
            val result = runCatching {
                repository.ensureService(VoiceLogic.SERVICE_ID, "Voz")
                repository.serviceInvokePostMap(
                    VoiceLogic.SERVICE_ID, "speak",
                    mapOf("text" to lastAnswer.take(2000),
                        "lang" to if (I18n.current == "en") "en"
                                  else "es"))
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { "Leyendo la respuesta en el móvil servidor" },
                    { "No se pudo leer la respuesta. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }

    private fun download() {
        if (busy) return
        busy = true
        statusView.text = "Descargando modelo Qwen3-0.6B…"
        thread {
            val result = runCatching {
                repository.ensureService(
                    AssistantLogic.SERVICE_ID, "Asistente")
                repository.serviceInvokePostMap(
                    AssistantLogic.SERVICE_ID, "model/download",
                    emptyMap())
            }
            activity.runOnUiThread {
                busy = false
                statusView.text = result.fold(
                    { AssistantLogic.statusLine(it) },
                    { "No se pudo descargar el modelo. " +
                        UiLogic.friendlyError(it.message) })
            }
        }
    }
}

package es.redmidrive.app.settings

import android.app.Activity
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle

/**
 * Sensores del móvil servidor (v1.47.7): pantalla dedicada propia,
 * visible nada más abrirla desde Inicio → Servicios, desde el
 * catálogo de Ajustes → Servicios o desde el botón Sensores de esa
 * sección. En v1.47.6 era una tarjeta al final del scaffold
 * Servicios, tras la tarjeta de plataforma: el endpoint respondía
 * 200 y los datos cargaban, pero fuera de pantalla, así que Adrian
 * no veía nada. Lee el servicio ligero
 * `sensores` tras el proxy autenticado (/svc/sensores/status);
 * si no está instalado/activado, lo instala/activa y arranca bajo
 * demanda al pulsar. Solo muestra lo que el servidor expone:
 * batería/temperatura/RAM/disco/uptime/carga; Wi-Fi no lo expone
 * el servicio y se dice tal cual, sin inventar datos. Los null
 * del servicio (Termux sin root) se muestran como «no consta».
 */
object SensorsLogic {
    const val SERVICE_ID = "sensores"
    /** Clave de la pantalla dedicada en el mapa de pantallas. */
    const val SCREEN_ID = "sensores"
    const val ANCHOR_ID = "ajustes-sensores"
    const val ANCHOR_LABEL =
        "Sensores. Ajustes, Servicios, Sensores. Batería, " +
            "temperatura, almacenamiento, Wi-Fi y tiempo encendido " +
            "del móvil servidor."

    private fun num(value: Any?): Double? =
        (value as? Number)?.toDouble()

    private fun map(value: Any?): Map<*, *> =
        value as? Map<*, *> ?: emptyMap<Any, Any>()

    private fun bytes(value: Any?): String {
        val raw = num(value) ?: return "no consta"
        val gib = raw / 1073741824.0
        return if (gib >= 1) "%.1f GiB".format(gib)
        else "%.0f MiB".format(raw / 1048576.0)
    }

    fun uptimeLabel(seconds: Double?): String {
        if (seconds == null) return "no consta"
        val total = seconds.toLong()
        val days = total / 86400
        val hours = (total % 86400) / 3600
        val minutes = (total % 3600) / 60
        return when {
            days > 0 -> "$days d $hours h"
            hours > 0 -> "$hours h $minutes min"
            else -> "$minutes min"
        }
    }

    /** Líneas ES (UiKit traduce al asignar); null = no consta. */
    fun formatLines(status: Map<String, Any?>): List<String> {
        val battery = map(status["battery"])
        val percent = num(battery["percent"])?.toInt()
        // sysfs devuelve el estado en inglés; se normaliza a ES
        // y UiKit lo traduce al asignar según el idioma activo.
        val batteryStatus = when (
            battery["status"]?.toString()?.trim()?.lowercase()) {
            "charging" -> "cargando"
            "discharging" -> "descargando"
            "full" -> "carga completa"
            "not charging" -> "sin cargar"
            "unknown", "", null -> null
            else -> battery["status"]?.toString()
        }
        val batteryTemp = num(battery["temperature_c"])
        val thermal = (status["thermal"] as? List<*>).orEmpty()
            .mapNotNull { num(map(it)["temperature_c"]) }
        val memory = map(status["memory"])
        val disk = map(status["disk"])
        val load = (status["load_average"] as? List<*>).orEmpty()
            .mapNotNull { num(it) }
        return buildList {
            add("Batería: " + if (percent == null) {
                "no consta (el sistema no lo expone sin root)"
            } else {
                "$percent %" + (batteryStatus?.let { " · $it" } ?: "")
            })
            val temp = batteryTemp ?: thermal.maxOrNull()
            add("Temperatura: " + if (temp == null) {
                "no consta (el sistema no lo expone sin root)"
            } else {
                "%.1f °C".format(temp)
            })
            add("Almacenamiento: " +
                if (num(disk["free_bytes"]) == null) "no consta"
                else "${bytes(disk["free_bytes"])} libres de " +
                    bytes(disk["total_bytes"]))
            add("Memoria RAM: " +
                if (num(memory["available_bytes"]) == null) "no consta"
                else "${bytes(memory["available_bytes"])} libres de " +
                    bytes(memory["total_bytes"]))
            add("Wi-Fi: no lo expone el servidor")
            add("Tiempo encendido: " +
                uptimeLabel(num(status["uptime_seconds"])))
            if (load.isNotEmpty()) {
                add("Carga del sistema: " +
                    load.joinToString(" · ") { "%.2f".format(it) } +
                    (num(status["cpu_count"])?.toInt()
                        ?.let { " · $it núcleos" } ?: ""))
            }
        }
    }
    /**
     * Error legible ES (UiKit traduce al asignar), nunca JSON crudo:
     * un mensaje de excepción con llaves o muy largo se sustituye
     * por un genérico.
     */
    fun errorText(message: String?): String {
        val clean = message?.trim().orEmpty()
        val safe = if (clean.isEmpty() || clean.length > 120 ||
            clean.contains('{') || clean.contains('}')
        ) "error de red" else clean
        return "No se pudieron leer los sensores: $safe. " +
            "Comprueba que estás en casa (Wi-Fi) y pulsa " +
            "«Ver sensores» para reintentar."
    }
}

class SensorsUi(
    private val activity: Activity,
    private val repository: GalleryRepository
) {
    private lateinit var statusView: TextView
    private var actionButton: android.widget.Button? = null
    private var busy = false

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle("Sensores"))
            val card = card().apply {
                tag = SensorsLogic.ANCHOR_ID
                contentDescription = UiKit.tr(SensorsLogic.ANCHOR_LABEL)
            }
            card.addView(caption(
                "Estado del móvil servidor: batería, temperatura, " +
                    "almacenamiento, RAM, tiempo encendido y carga. " +
                    "Lo que el sistema no expone sin root se muestra " +
                    "como «no consta», sin inventar valores.",
                topMarginDp = 0
            ))
            statusView = label(
                "Pulsa «Ver sensores» para leer el estado del servidor.",
                14f, topMarginDp = 8
            ).apply { setTextIsSelectable(true) }
            card.addView(statusView)
            actionButton = secondaryButton(
                "Ver sensores", R.drawable.ic_refresh
            ) { refresh() }
            card.addView(actionButton)
            parent.addView(card)
        }
    }

    /** Lee sensores instalando/activando el servicio si hace falta. */
    fun refresh() {
        if (busy || !::statusView.isInitialized) return
        busy = true
        statusView.text = "Leyendo sensores del servidor…"
        thread {
            val result = runCatching {
                val entry = repository.platformServices().services
                    .firstOrNull { it.id == SensorsLogic.SERVICE_ID }
                    ?: error("el servidor no ofrece el servicio Sensores")
                var current = entry
                if (!current.installed) {
                    current = repository.serviceAction(
                        SensorsLogic.SERVICE_ID, "install")
                }
                if (!current.enabled) {
                    current = repository.serviceAction(
                        SensorsLogic.SERVICE_ID, "enable")
                }
                if (!current.isRunning) {
                    runCatching {
                        repository.serviceAction(
                            SensorsLogic.SERVICE_ID, "start")
                    }
                }
                repository.serviceInvokeMap(
                    SensorsLogic.SERVICE_ID, "status")
            }
            activity.runOnUiThread {
                busy = false
                result.onSuccess { status ->
                    statusView.text =
                        SensorsLogic.formatLines(status)
                            .joinToString("\n")
                    actionButton?.text = "Actualizar sensores"
                }.onFailure { error ->
                    statusView.text =
                        SensorsLogic.errorText(error.message)
                    actionButton?.text = "Ver sensores"
                }
            }
        }
    }
}

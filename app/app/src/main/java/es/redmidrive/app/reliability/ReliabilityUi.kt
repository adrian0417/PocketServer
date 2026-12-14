package es.redmidrive.app.reliability

import android.app.Activity
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.settings.SettingsScaffoldLogic

/**
 * Ajustes → Almacenamiento, copias y fiabilidad → Fiabilidad
 * (v1.36.0). Localizable por el título de la sección, por el
 * buscador de Ajustes (fiabilidad/integridad/copia externa/
 * restauración/migración/expansión, ES/EN) y por el ancla
 * accesible del título. Estado/recomendaciones del servidor,
 * integridad manual (muestra/completa), aplazar recordatorio de
 * primera copia, ensayo de restauración solo temporal,
 * manifiesto de migración sin secretos y plan de expansión
 * SD/USB en seco. Contra un servidor anterior cada acción
 * muestra el error sin romper Ajustes.
 */
object ReliabilityUi {
    fun build(
        activity: Activity, parent: LinearLayout,
        repository: GalleryRepository
    ) {
        fun run(status: TextView, work: () -> String) {
            status.text = "Trabajando…"
            thread {
                val msg = runCatching(work).getOrElse {
                    "Error: ${it.message ?: it.javaClass.simpleName}"
                }
                activity.runOnUiThread { status.text = msg }
            }
        }
        fun client() = repository.analysisClient()
        var readyBackupId: String? = null

        // Título con ancla: ruta y temas en la etiqueta accesible.
        parent.addView(activity.sectionTitle(
            "Fiabilidad: integridad y copia externa"
        ).apply {
            tag = SettingsScaffoldLogic.RELIABILITY_ANCHOR_ID
            contentDescription =
                SettingsScaffoldLogic.RELIABILITY_ANCHOR_LABEL
        })
        val card = activity.card()
        // Resumen de estado visible sin pulsar nada: honesto (sin
        // consultar) y con los temas que viven aquí; cada acción
        // lo sustituye por su resultado, como hasta ahora.
        val status = activity.caption(
            "Estado sin consultar todavía: pulsa «Estado de " +
                "fiabilidad y recomendaciones» para ver copia " +
                "externa, integridad y salud del servidor. La " +
                "copia externa guiada no fuerza la primera " +
                "(confirmar exige evidencia SHA-256/tamaño); el " +
                "ensayo de restauración es solo temporal, la " +
                "migración no incluye secretos y la expansión " +
                "SD/USB es un plan: nada se mueve ni se borra solo.")
        card.addView(status)

        card.addView(activity.secondaryButton(
            "Estado de fiabilidad y recomendaciones",
            R.drawable.ic_check) {
            run(status) {
                val d = client().c2Get("reliability")
                @Suppress("UNCHECKED_CAST")
                val ext = d["external_copy"] as? Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                val ready = ext?.get("ready_backup")
                    as? Map<String, Any?>
                readyBackupId = ready?.get("id") as? String
                ReliabilityLogic.statusText(d)
            }
        })
        card.addView(activity.secondaryButton(
            "Integridad ahora (muestra acotada)") {
            run(status) {
                ReliabilityLogic.integrityText(client().c2Post(
                    mapOf("mode" to "sample"),
                    "reliability", "integrity", "run"))
            }
        })
        card.addView(activity.secondaryButton(
            "Integridad completa (puede tardar)") {
            run(status) {
                ReliabilityLogic.integrityText(client().c2Post(
                    mapOf("mode" to "full"),
                    "reliability", "integrity", "run"))
            }
        })
        card.addView(activity.secondaryButton(
            "Aplazar recordatorio de copia 14 días") {
            run(status) {
                val d = client().c2Post(
                    mapOf("days" to 14),
                    "reliability", "external-copy", "snooze")
                "${d["note"]}"
            }
        })
        card.addView(activity.secondaryButton(
            "Ensayar restauración del paquete listo (temporal)") {
            val id = readyBackupId
            if (id == null) {
                status.text = "Primero pulsa «Estado de fiabilidad» " +
                    "(y prepara un paquete en Copias si no hay ninguno)."
            } else run(status) {
                ReliabilityLogic.rehearsalText(client().c2Post(
                    emptyMap(), "backups", id, "restore-rehearsal"))
            }
        })
        card.addView(activity.secondaryButton(
            "Manifiesto de migración (sin secretos)") {
            run(status) {
                val d = client().c2Get(
                    "reliability", "migration", "export")
                "Migración: ${d["objects"]} objetos · digest " +
                    "${d["objects_digest"]} · cadena de paquetes: " +
                    "${(d["backup_chain"] as? List<*>)?.size ?: 0}. " +
                    "Sin secretos: identidad y frase se crean en el " +
                    "servidor nuevo y se re-empareja. El origen no " +
                    "se borra en ningún paso automático."
            }
        })
        card.addView(activity.secondaryButton(
            "Plan de expansión SD/USB (en seco, no mueve datos)") {
            run(status) {
                val d = client().c2Post(
                    emptyMap(), "reliability", "expansion", "plan")
                val steps = (d["steps"] as? List<*>)
                    ?.joinToString("\n") { "$it" } ?: ""
                "Plan en seco, cuota ${d["quota_bytes"]} bytes:\n" +
                    steps + "\n${d["note"]}"
            }
        })
        parent.addView(card)
    }
}

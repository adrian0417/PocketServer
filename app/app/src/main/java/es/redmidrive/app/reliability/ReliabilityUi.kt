package es.redmidrive.app.reliability

import android.app.Activity
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiLogic
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.SectionLoad
import es.redmidrive.app.settings.SettingsScaffoldLogic

/**
 * Ajustes → Almacenamiento, copias y fiabilidad → Fiabilidad.
 * El estado se carga solo al abrir Ajustes/desplegar la sección
 * (loading/error/reintento con «Actualizar», un solo scroll, sin
 * exigir «Ver estado»). Integridad manual (muestra/completa),
 * aplazar recordatorio de primera copia, ensayo de restauración
 * solo temporal, manifiesto de migración sin secretos y plan de
 * expansión SD/USB en seco. Sin texto técnico crudo: ni bytes, ni
 * digest, ni notas del servidor sin localizar.
 */
object ReliabilityUi {
    fun build(
        activity: Activity, parent: LinearLayout,
        repository: GalleryRepository,
        registerAutoLoad: (
            SettingsScaffoldLogic.Section, () -> Unit
        ) -> Unit = { _, _ -> },
        onOpenBackups: () -> Unit = {}
    ) {
        val load = SectionLoad()
        fun run(status: TextView, work: () -> String) {
            status.text = I18n.t("common.working")
            thread {
                val result = runCatching(work)
                activity.runOnUiThread {
                    status.text = result.getOrElse {
                        I18n.t(
                            "section.load_error", I18n.current,
                            UiLogic.friendlyError(it.message))
                    }
                    if (result.isSuccess) load.markLoaded()
                }
            }
        }
        fun client() = repository.analysisClient()
        var readyBackupId: String? = null

        parent.addView(activity.sectionTitle(
            "Fiabilidad: integridad y copia externa"
        ).apply {
            tag = SettingsScaffoldLogic.RELIABILITY_ANCHOR_ID
            // Etiqueta accesible localizada (no pasa por la vista).
            contentDescription = UiKit.tr(
                SettingsScaffoldLogic.RELIABILITY_ANCHOR_LABEL)
        })
        val card = activity.card()
        card.addView(activity.caption(
            "Copia externa guiada sin forzar la primera, ensayo de " +
                "restauración solo temporal, migración sin secretos " +
                "y expansión SD/USB en plan: nada se mueve ni se " +
                "borra solo."))
        val status = activity.caption(I18n.t("common.loading"))
        card.addView(status)

        fun refresh(force: Boolean = false) {
            if (!load.begin(force)) return
            status.text = I18n.t("common.loading")
            thread {
                val result = runCatching {
                    val d = client().c2Get("reliability")
                    @Suppress("UNCHECKED_CAST")
                    val ext = d["external_copy"] as? Map<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val ready = ext?.get("ready_backup")
                        as? Map<String, Any?>
                    readyBackupId = ready?.get("id") as? String
                    ReliabilityLogic.statusText(d)
                }
                activity.runOnUiThread {
                    load.finish(result.isSuccess)
                    status.text = result.getOrElse {
                        I18n.t(
                            "section.load_error", I18n.current,
                            UiLogic.friendlyError(it.message))
                    }
                }
            }
        }
        registerAutoLoad(SettingsScaffoldLogic.Section.STORAGE) {
            refresh()
        }
        card.addView(activity.secondaryButton(
            "Actualizar", R.drawable.ic_refresh) {
            refresh(force = true)
        })
        card.addView(activity.secondaryButton(
            I18n.t("backup.open"), R.drawable.ic_backup) {
            onOpenBackups()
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
                client().c2Post(
                    mapOf("days" to 14),
                    "reliability", "external-copy", "snooze")
                I18n.t("rel.snooze_done")
            }
        })
        card.addView(activity.secondaryButton(
            "Ensayar restauración del paquete listo (temporal)") {
            val id = readyBackupId
            if (id == null) {
                status.text = "No hay paquete listo para ensayar: " +
                    "prepáralo en Copias y pulsa «Actualizar»."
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
                I18n.t(
                    "rel.migration", I18n.current,
                    I18n.formatNumber(
                        (d["objects"] as? Number)?.toLong() ?: 0L),
                    I18n.formatNumber(
                        ((d["backup_chain"] as? List<*>)?.size ?: 0)
                            .toLong()))
            }
        })
        card.addView(activity.secondaryButton(
            "Plan de expansión SD/USB (en seco, no mueve datos)") {
            run(status) {
                val d = client().c2Post(
                    emptyMap(), "reliability", "expansion", "plan")
                I18n.t(
                    "rel.expansion_plan", I18n.current,
                    I18n.formatBytes(
                        (d["quota_bytes"] as? Number)?.toLong()
                            ?: 0L))
            }
        })
        parent.addView(card)
    }
}

package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton

/**
 * Asistente de instalación cliente (fase 3, bloque 2).
 *
 * Diálogo por pasos que reutiliza las acciones existentes de
 * MainActivity (descubrimiento, emparejamiento, permisos, filtros,
 * primera sincronización): no duplica lógica de red ni de guardado.
 * Un solo scroll, botones ≥48dp y texto que envuelve con fuente
 * grande; cerrar el asistente nunca borra ni des-empareja nada.
 */
object SetupWizardUi {

    interface Actions {
        fun state(): SetupLogic.State
        /** Texto QR pegado y válido: fijar URL/server_id. */
        fun onPairingLink(link: SetupLogic.PairingLink)
        fun discover()
        fun goPair()
        fun requestPermissions()
        fun goFolders()
        fun firstSync()
        fun onFinished()
    }

    fun show(activity: Activity, actions: Actions) {
        var step = SetupLogic.Step.WELCOME
        lateinit var dialog: AlertDialog
        lateinit var container: LinearLayout

        fun render(): Unit = with(activity) {
            container.removeAllViews()
            val steps = SetupLogic.Step.values()
            container.addView(caption(
                "Paso ${step.ordinal + 1} de ${steps.size} · " +
                    Brand.NAME, topMarginDp = 0))
            container.addView(label(step.title, 20f, bold = true))
            container.addView(label(SetupLogic.stepBody(step), 15f))
            when (step) {
                SetupLogic.Step.SERVER -> {
                    val field = input(
                        "Pega neststore://pair?… (opcional)")
                    field.inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_URI
                    container.addView(field)
                    val feedback = caption("")
                    container.addView(secondaryButton(
                        "Usar texto de emparejamiento") {
                        when (val result =
                            SetupLogic.parsePairingText(
                                field.text.toString())) {
                            is SetupLogic.ParseResult.Ok -> {
                                actions.onPairingLink(result.link)
                                feedback.text =
                                    "Servidor fijado: ${result.link.url}" +
                                        if (result.link.legacyScheme) {
                                            " (texto legacy aceptado)"
                                        } else ""
                            }
                            is SetupLogic.ParseResult.Error ->
                                feedback.text = result.message
                        }
                    })
                    container.addView(feedback)
                    container.addView(secondaryButton(
                        "Buscar en mi Wi-Fi") { actions.discover() })
                }
                SetupLogic.Step.PAIR -> container.addView(
                    primaryButton("Ir a emparejar") {
                        dialog.dismiss(); actions.goPair()
                    })
                SetupLogic.Step.PERMISSIONS -> container.addView(
                    primaryButton("Conceder permisos") {
                        actions.requestPermissions()
                    })
                SetupLogic.Step.FOLDERS -> {
                    container.addView(secondaryButton(
                        "Elegir carpetas y filtros") {
                        dialog.dismiss(); actions.goFolders()
                    })
                    container.addView(primaryButton(
                        "Primera sincronización (solo fotos nuevas)") {
                        dialog.dismiss(); actions.firstSync()
                    })
                }
                else -> Unit
            }
            // Vertical: botones a ancho completo, sin recortes con
            // fuente grande ni en pantallas estrechas.
            val nav = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            if (step.ordinal > 0) {
                nav.addView(secondaryButton("Atrás") {
                    step = steps[step.ordinal - 1]; render()
                })
            }
            if (step != SetupLogic.Step.DONE) {
                nav.addView(primaryButton("Siguiente") {
                    step = steps[step.ordinal + 1]; render()
                })
            } else {
                nav.addView(primaryButton("Terminar") {
                    actions.onFinished(); dialog.dismiss()
                })
            }
            container.addView(nav)
            container.addView(caption(
                "Puedes cerrar y retomarlo en Ajustes → Conexión → " +
                    "Asistente de instalación."))
        }

        container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            with(activity) { setPadding(dp(20), dp(12), dp(20), dp(12)) }
        }
        val scroll = ScrollView(activity).apply { addView(container) }
        dialog = AlertDialog.Builder(activity)
            .setView(scroll)
            .setNegativeButton("Cerrar", null)
            .create()
        render()
        dialog.showTranslated()
    }
}

package es.redmidrive.app.cluster

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.segmentedOption
import kotlin.concurrent.thread

/**
 * Sección Clúster en Ajustes (v1.42.0; cómputo v1.43.0): nodos con salud/batería/
 * temperatura/espacio, factor de réplica 1/2/3, añadir nodo por QR
 * de cámara o texto pegado, sincronizar/reparar, conflictos
 * resolubles y evacuación segura. Las acciones admin piden la
 * frase maestra en diálogo y no la guardan.
 */
class ClusterUi(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val toast: (String) -> Unit,
    private val onScanQr: () -> Unit
) {
    private lateinit var statusView: TextView
    private lateinit var nodesContainer: LinearLayout
    private lateinit var conflictsContainer: LinearLayout
    private lateinit var factorContainer: LinearLayout
    private lateinit var computeContainer: LinearLayout
    @Volatile private var lastCompute: ComputeStatus? = null
    @Volatile private var busy = false
    @Volatile private var lastStatus: ClusterStatus? = null

    fun build(): View = with(activity) {
        val card = card()
        card.addView(label(
            "Clúster doméstico", 15f, bold = true, topMarginDp = 0))
        statusView = label(
            "Cargando estado del clúster…", 14f, topMarginDp = 6)
        card.addView(statusView)
        card.addView(caption(
            "Varios móviles antiguos como un solo NestStore: una " +
                "biblioteca transparente, subida al nodo menos " +
                "cargado y lectura del más rápido. Con un nodo ya " +
                "hay funcionalidad completa."))
        nodesContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(nodesContainer)
        card.addView(label(
            "Copias de cada objeto", 15f, bold = true, topMarginDp = 16))
        factorContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(factorContainer)
        card.addView(caption(
            "×1 = solo en un nodo (como hoy). ×2/×3 = réplicas en " +
                "otros nodos: si uno se apaga, la biblioteca " +
                "replicada se sigue viendo. Cambiarlo pide la " +
                "frase maestra."))
        conflictsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(conflictsContainer)
        card.addView(primaryButton(
            "Añadir nodo escaneando su QR", R.drawable.ic_check
        ) { onScanQr() })
        card.addView(caption(
            "En el móvil nuevo instala NestStore servidor, abre su " +
                "web → Clúster doméstico y escanea el QR que " +
                "muestra. Es de un solo uso (10 min)."))
        card.addView(secondaryButton("Pegar texto del QR…") {
            askJoinText()
        })
        card.addView(secondaryButton(
            "Sincronizar nodos ahora", R.drawable.ic_refresh
        ) { runAction("Sincronizando nodos…") { repository.clusterSyncNow() } })
        card.addView(secondaryButton("Reparar / rebalancear réplicas") {
            runAction("Reparando réplicas…") { repository.clusterRepair() }
        })
        card.addView(label(
            "Cómputo distribuido", 15f, bold = true, topMarginDp = 16))
        card.addView(caption(
            "Miniaturas, duplicados, OCR, objetos, integridad y " +
                "vídeo 720p se reparten entre nodos según capacidad, " +
                "batería, temperatura, Wi-Fi y horario. OCR solo " +
                "donde tesseract está instalado; objetos solo con " +
                "comando de etiquetado. Sin capacidad, el trabajo " +
                "espera visible en la cola."))
        computeContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(computeContainer)
        card.addView(secondaryButton("Actualizar estado") { refresh() })
        card
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            try {
                val status = repository.clusterStatus()
                lastStatus = status
                val compute = try {
                    repository.clusterCompute()
                } catch (e: Exception) {
                    null
                }
                lastCompute = compute
                activity.runOnUiThread {
                    render(status)
                    renderCompute(compute, status)
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    statusView.text = "Clúster no disponible: " +
                        (e.message ?: "error") +
                        " (¿servidor anterior a 1.29.0?)"
                }
            } finally {
                busy = false
            }
        }
    }

    private fun render(status: ClusterStatus) = with(activity) {
        statusView.text = ClusterLogic.statusSummary(status)
        nodesContainer.removeAllViews()
        for (node in status.nodes) {
            nodesContainer.addView(label(
                "• ${node.name}", 14f, bold = true, topMarginDp = 10))
            nodesContainer.addView(caption(ClusterLogic.nodeSummary(node)))
            if (!node.isSelf && !node.removed) {
                if (node.evacuating) {
                    nodesContainer.addView(secondaryButton(
                        "Retirar «${node.name}» (ya evacuado)"
                    ) { confirmRemove(node) })
                } else {
                    nodesContainer.addView(secondaryButton(
                        "Evacuar «${node.name}»…"
                    ) { confirmEvacuate(node) })
                }
            }
        }
        factorContainer.removeAllViews()
        for (factor in 1..3) {
            factorContainer.addView(segmentedOption(
                "×$factor" + if (factor == 1) " (un nodo)" else "",
                factor == status.replicaFactor
            ) {
                if (factor != status.replicaFactor) {
                    askMaster(
                        "Cambiar réplicas a ×$factor"
                    ) { master ->
                        runAction("Aplicando factor ×$factor…") {
                            repository.clusterSetReplicaFactor(master, factor)
                            repository.clusterRepair()
                        }
                    }
                }
            })
        }
        conflictsContainer.removeAllViews()
        if (status.conflicts.isNotEmpty()) {
            conflictsContainer.addView(label(
                "Conflictos de metadatos", 15f, bold = true,
                topMarginDp = 16))
            conflictsContainer.addView(caption(
                "Dos nodos editaron lo mismo sin verse. Elige qué " +
                    "versión queda; la otra no borra archivos."))
            for (conflict in status.conflicts) {
                conflictsContainer.addView(label(
                    "${conflict.entityType}: aquí " +
                        "${conflict.localSummary} · en otro nodo " +
                        conflict.remoteSummary,
                    14f, topMarginDp = 10))
                conflictsContainer.addView(secondaryButton(
                    "Quedarme con la de aquí"
                ) {
                    runAction("Resolviendo conflicto…") {
                        repository.clusterResolveConflict(
                            conflict.entityType, conflict.entityId,
                            "local")
                    }
                })
                conflictsContainer.addView(secondaryButton(
                    "Quedarme con la del otro nodo"
                ) {
                    runAction("Resolviendo conflicto…") {
                        repository.clusterResolveConflict(
                            conflict.entityType, conflict.entityId,
                            "remote")
                    }
                })
            }
        }
    }


    private fun renderCompute(
        compute: ComputeStatus?, status: ClusterStatus
    ) = with(activity) {
        computeContainer.removeAllViews()
        if (compute == null) {
            computeContainer.addView(caption(
                "Cómputo no disponible (¿servidor anterior a 1.30.0?)"))
            return@with
        }
        val nodeNames = status.nodes.associate { it.nodeId to it.name }
        computeContainer.addView(label(
            ComputeLogic.summary(compute), 14f, topMarginDp = 6))
        computeContainer.addView(caption(
            "Política: batería mínima ${compute.minBatteryPercent}%" +
                (if (compute.requireCharging) " · solo cargando" else "") +
                (if (compute.wifiOnly) " · solo Wi-Fi" else "") +
                " · ${ComputeLogic.scheduleLabel(compute)}" +
                (if (compute.autoEnqueue) " · auto-encolado al subir"
                 else "")))
        for (node in compute.nodes) {
            computeContainer.addView(caption(
                "• ${node.name}: ${ComputeLogic.nodeSummary(node)}"))
        }
        computeContainer.addView(label(
            "Encolar trabajo", 14f, bold = true, topMarginDp = 12))
        for ((kind, labelText) in ComputeLogic.enqueueKinds) {
            computeContainer.addView(secondaryButton(labelText) {
                runAction("Encolando $labelText…") {
                    repository.clusterEnqueue(kind)
                }
            })
        }
        computeContainer.addView(primaryButton(
            "Ejecutar trabajos ahora", R.drawable.ic_refresh
        ) {
            runAction("Ejecutando trabajos en este servidor…") {
                repository.clusterRunJobs()
            }
        })
        if (compute.recentJobs.isNotEmpty()) {
            computeContainer.addView(label(
                "Trabajos recientes", 14f, bold = true,
                topMarginDp = 12))
            for (job in compute.recentJobs.take(15)) {
                computeContainer.addView(caption(
                    "• ${ComputeLogic.jobSummary(job, nodeNames)}"))
                if (job.status == "queued") {
                    computeContainer.addView(secondaryButton(
                        "Cancelar ${ComputeLogic.kindLabel(job.kind)}"
                    ) {
                        runAction("Cancelando trabajo…") {
                            repository.clusterJobCancel(job.id)
                        }
                    })
                }
                if (job.status == "failed" ||
                    job.status == "cancelled"
                ) {
                    computeContainer.addView(secondaryButton(
                        "Reintentar ${ComputeLogic.kindLabel(job.kind)}"
                    ) {
                        runAction("Reencolando trabajo…") {
                            repository.clusterJobRetry(job.id)
                        }
                    })
                }
            }
        }
        if (compute.services.isNotEmpty()) {
            computeContainer.addView(label(
                "Servicios en cualquier nodo", 14f, bold = true,
                topMarginDp = 12))
            computeContainer.addView(caption(
                "Se arrancan bajo demanda donde estén colocados, " +
                    "con sus datos migrados y copia standby: si ese " +
                    "nodo cae, otro lo levanta."))
            for (service in compute.services) {
                computeContainer.addView(label(
                    service.name, 14f, bold = true, topMarginDp = 8))
                computeContainer.addView(caption(
                    ComputeLogic.serviceSummary(service, nodeNames)))
                computeContainer.addView(secondaryButton(
                    "Mover «${service.name}» al mejor nodo"
                ) {
                    askMaster("Colocar ${service.name}") { master ->
                        runAction("Colocando ${service.name}…") {
                            repository.clusterPlaceService(
                                master, service.id, "auto")
                        }
                    }
                })
                if (service.actualNodeId != status.nodeId) {
                    computeContainer.addView(secondaryButton(
                        "Traer «${service.name}» a este servidor"
                    ) {
                        askMaster("Traer ${service.name}") { master ->
                            runAction("Migrando ${service.name}…") {
                                repository.clusterPlaceService(
                                    master, service.id, status.nodeId)
                            }
                        }
                    })
                }
            }
        }
        computeContainer.addView(label(
            "Política del planificador", 14f, bold = true,
            topMarginDp = 12))
        computeContainer.addView(segmentedOption(
            "Cómputo activado", compute.enabled
        ) {
            askMaster("Cambiar política de cómputo") { master ->
                runAction("Aplicando política…") {
                    repository.clusterComputeSettings(master,
                        mapOf("enabled" to !compute.enabled))
                }
            }
        })
        computeContainer.addView(segmentedOption(
            "Solo cuando esté cargando", compute.requireCharging
        ) {
            askMaster("Cambiar política de cómputo") { master ->
                runAction("Aplicando política…") {
                    repository.clusterComputeSettings(master,
                        mapOf("require_charging" to
                            !compute.requireCharging))
                }
            }
        })
        computeContainer.addView(segmentedOption(
            "Solo con Wi-Fi (no red medida)", compute.wifiOnly
        ) {
            askMaster("Cambiar política de cómputo") { master ->
                runAction("Aplicando política…") {
                    repository.clusterComputeSettings(master,
                        mapOf("wifi_only" to !compute.wifiOnly))
                }
            }
        })
        val nightOnly = compute.scheduleStartHour == 0 &&
            compute.scheduleEndHour == 7
        computeContainer.addView(segmentedOption(
            "Solo de noche (00:00–07:00)", nightOnly
        ) {
            askMaster("Cambiar horario de cómputo") { master ->
                runAction("Aplicando horario…") {
                    repository.clusterComputeSettings(master,
                        if (nightOnly) {
                            mapOf("schedule_start_hour" to 0,
                                "schedule_end_hour" to 24)
                        } else {
                            mapOf("schedule_start_hour" to 0,
                                "schedule_end_hour" to 7)
                        })
                }
            }
        })
    }

    /** QR escaneado con la cámara: validar, pedir maestra y unir. */
    fun handleQrText(text: String) {
        val parsed = ClusterLogic.parseJoinQr(text)
        if (parsed == null) {
            toast("Ese QR no es de unión de nodo NestStore")
            return
        }
        askMaster("Unir el nodo ${parsed.nodeId.take(8)}… al clúster") {
            master ->
            runAction("Uniendo nodo y sincronizando…") {
                repository.clusterAddNode(master, text.trim())
            }
        }
    }

    private fun askJoinText() {
        val field = with(activity) {
            input("neststore://join?…")
        }
        AlertDialog.Builder(activity)
            .setTitle("Pegar texto del QR del nodo nuevo")
            .setMessage(
                "Lo muestra la web del servidor nuevo en " +
                    "Clúster doméstico. Caduca en 10 minutos.")
            .setView(field)
            .setPositiveButton("Continuar") { _, _ ->
                handleQrText(field.text.toString())
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun confirmEvacuate(node: ClusterNode) {
        AlertDialog.Builder(activity)
            .setTitle("Evacuar «${node.name}»")
            .setMessage(
                "Se copiarán sus objetos a los demás nodos hasta " +
                    "completar las réplicas deseadas. No se borra " +
                    "nada de ese móvil; después podrás retirarlo.")
            .setPositiveButton("Evacuar") { _, _ ->
                askMaster("Evacuar «${node.name}»") { master ->
                    runAction("Evacuando ${node.name}…") {
                        repository.clusterEvacuate(master, node.nodeId)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun confirmRemove(node: ClusterNode) {
        AlertDialog.Builder(activity)
            .setTitle("Retirar «${node.name}» del clúster")
            .setMessage(
                "Solo se retira si la evacuación está completa. " +
                    "Los bytes seguirán en ese móvil hasta que lo " +
                    "borres tú.")
            .setPositiveButton("Retirar") { _, _ ->
                askMaster("Retirar «${node.name}»") { master ->
                    runAction("Retirando ${node.name}…") {
                        repository.clusterRemove(master, node.nodeId)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun askMaster(title: String, action: (String) -> Unit) {
        val field = EditText(activity).apply {
            hint = "Frase maestra (no se guarda)"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(
                "Esta acción de clúster pide la frase maestra del " +
                    "servidor actual. No se guarda.")
            .setView(field)
            .setPositiveButton("Continuar") { _, _ ->
                val master = field.text.toString()
                if (master.isEmpty()) {
                    toast("Frase maestra vacía")
                } else {
                    action(master)
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun runAction(message: String, block: () -> Any?) {
        if (busy) {
            toast("Espera a que termine la acción de clúster en curso")
            return
        }
        busy = true
        statusView.text = message
        thread {
            try {
                block()
                val status = repository.clusterStatus()
                lastStatus = status
                val compute = try {
                    repository.clusterCompute()
                } catch (e: Exception) {
                    null
                }
                lastCompute = compute
                activity.runOnUiThread {
                    render(status)
                    renderCompute(compute, status)
                    toast("Clúster actualizado")
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    statusView.text = "Error de clúster: " +
                        (e.message ?: "error")
                    toast("Error de clúster: ${e.message}")
                }
            } finally {
                busy = false
            }
        }
    }
}

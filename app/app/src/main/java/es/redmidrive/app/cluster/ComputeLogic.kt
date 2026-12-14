package es.redmidrive.app.cluster

/**
 * Cómputo distribuido (v1.43.0, servidor 1.30.0): lógica pura.
 *
 * Cola de trabajos del clúster (miniaturas, duplicados, OCR,
 * objetos, integridad, transcodificación ligera) con planificador
 * por capacidad/batería/temperatura/Wi-Fi/horario y servicios bajo
 * demanda colocables en cualquier nodo con migración y failover.
 */
data class ComputeJob(
    val id: String,
    val kind: String,
    val status: String,
    val attempts: Int,
    val maxAttempts: Int,
    val leaseOwner: String?,
    val affinityNodeId: String?,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ComputeJob = ComputeJob(
            id = map["id"] as? String ?: "",
            kind = map["kind"] as? String ?: "",
            status = map["status"] as? String ?: "",
            attempts = (map["attempts"] as? Number)?.toInt() ?: 0,
            maxAttempts = (map["max_attempts"] as? Number)?.toInt() ?: 5,
            leaseOwner = map["lease_owner"] as? String,
            affinityNodeId = map["affinity_node_id"] as? String,
            error = map["error"] as? String,
            createdAt = (map["created_at"] as? Number)?.toLong() ?: 0,
            updatedAt = (map["updated_at"] as? Number)?.toLong() ?: 0
        )
    }
}

data class ComputeNodeInfo(
    val nodeId: String,
    val name: String,
    val online: Boolean,
    val isSelf: Boolean,
    val kinds: List<String>,
    val running: Int,
    val maxParallel: Int,
    val policyOk: Boolean,
    val policyReasons: List<String>,
    val networkType: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ComputeNodeInfo {
            @Suppress("UNCHECKED_CAST")
            val compute = map["compute"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val caps = compute["capabilities"] as? Map<String, Any?>
                ?: emptyMap()
            return ComputeNodeInfo(
                nodeId = map["node_id"] as? String ?: "",
                name = map["name"] as? String ?: "",
                online = map["online"] as? Boolean ?: false,
                isSelf = map["is_self"] as? Boolean ?: false,
                kinds = (caps["kinds"] as? List<*>)
                    ?.filterIsInstance<String>() ?: emptyList(),
                running = (compute["running"] as? Number)?.toInt() ?: 0,
                maxParallel =
                    (compute["max_parallel"] as? Number)?.toInt() ?: 1,
                policyOk = compute["policy_ok"] as? Boolean ?: true,
                policyReasons = (compute["policy_reasons"] as? List<*>)
                    ?.filterIsInstance<String>() ?: emptyList(),
                networkType = compute["network_type"] as? String
                    ?: "unknown"
            )
        }
    }
}

data class ServicePlacement(
    val id: String,
    val name: String,
    val actualNodeId: String?,
    val desiredNodeId: String?,
    val standbyNodeId: String?,
    val placementStatus: String,
    val dataBytes: Long,
    val lastError: String?
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ServicePlacement =
            ServicePlacement(
                id = map["id"] as? String ?: "",
                name = map["name"] as? String ?: "",
                actualNodeId = map["actual_node_id"] as? String,
                desiredNodeId = map["desired_node_id"] as? String,
                standbyNodeId = map["standby_node_id"] as? String,
                placementStatus = map["placement_status"] as? String
                    ?: "unplaced",
                dataBytes = (map["data_bytes"] as? Number)?.toLong()
                    ?: 0,
                lastError = map["last_error"] as? String
            )
    }
}

data class ComputeStatus(
    val enabled: Boolean,
    val autoEnqueue: Boolean,
    val minBatteryPercent: Int,
    val requireCharging: Boolean,
    val wifiOnly: Boolean,
    val scheduleStartHour: Int,
    val scheduleEndHour: Int,
    val counts: Map<String, Long>,
    val nodes: List<ComputeNodeInfo>,
    val recentJobs: List<ComputeJob>,
    val services: List<ServicePlacement>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ComputeStatus {
            @Suppress("UNCHECKED_CAST")
            val settings = map["settings"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val countsRaw = map["counts"] as? Map<String, Any?>
                ?: emptyMap()
            val counts = countsRaw.mapNotNull { (key, value) ->
                (value as? Number)?.let { key to it.toLong() }
            }.toMap()
            @Suppress("UNCHECKED_CAST")
            val nodes = (map["nodes"] as? List<*>)?.mapNotNull {
                (it as? Map<String, Any?>)?.let(ComputeNodeInfo::fromMap)
            } ?: emptyList()
            @Suppress("UNCHECKED_CAST")
            val jobs = (map["recent_jobs"] as? List<*>)?.mapNotNull {
                (it as? Map<String, Any?>)?.let(ComputeJob::fromMap)
            } ?: emptyList()
            @Suppress("UNCHECKED_CAST")
            val services = (map["services"] as? List<*>)?.mapNotNull {
                (it as? Map<String, Any?>)?.let(ServicePlacement::fromMap)
            } ?: emptyList()
            return ComputeStatus(
                enabled = settings["enabled"] as? Boolean ?: true,
                autoEnqueue = settings["auto_enqueue"] as? Boolean
                    ?: true,
                minBatteryPercent =
                    (settings["min_battery_percent"] as? Number)
                        ?.toInt() ?: 20,
                requireCharging =
                    settings["require_charging"] as? Boolean ?: false,
                wifiOnly = settings["wifi_only"] as? Boolean ?: false,
                scheduleStartHour =
                    (settings["schedule_start_hour"] as? Number)
                        ?.toInt() ?: 0,
                scheduleEndHour =
                    (settings["schedule_end_hour"] as? Number)
                        ?.toInt() ?: 24,
                counts = counts,
                nodes = nodes,
                recentJobs = jobs,
                services = services
            )
        }
    }
}

object ComputeLogic {

    val enqueueKinds = listOf(
        "thumbnail" to "Miniaturas pendientes",
        "duplicates" to "Duplicados (hash perceptual)",
        "ocr" to "OCR pendiente",
        "labels" to "Objetos/etiquetas pendientes",
        "integrity" to "Integridad de objetos",
        "transcode" to "Transcodificar vídeos a 720p"
    )

    fun kindLabel(kind: String): String = when (kind) {
        "thumbnail" -> "miniatura"
        "duplicates" -> "duplicados"
        "ocr" -> "OCR"
        "labels" -> "objetos"
        "integrity" -> "integridad"
        "transcode" -> "720p"
        else -> kind
    }

    fun statusLabel(status: String): String = when (status) {
        "queued" -> "en cola"
        "leased", "running" -> "ejecutándose"
        "done" -> "hecho"
        "failed" -> "fallido"
        "cancelled" -> "cancelado"
        else -> status
    }

    fun summary(status: ComputeStatus): String {
        if (!status.enabled) {
            return "Cómputo desactivado: la cola espera sin ejecutar."
        }
        val queued = status.counts["queued"] ?: 0
        val running = (status.counts["running"] ?: 0) +
            (status.counts["leased"] ?: 0)
        val done = status.counts["done"] ?: 0
        val failed = status.counts["failed"] ?: 0
        val capable = status.nodes.count { it.online && it.policyOk }
        return "$queued en cola · $running ejecutándose · $done " +
            "hechos · $failed fallidos · $capable nodo(s) pueden " +
            "trabajar ahora"
    }

    fun nodeSummary(node: ComputeNodeInfo): String {
        val parts = mutableListOf<String>()
        parts += if (node.online) "en línea" else "sin conexión"
        if (node.kinds.isNotEmpty()) {
            parts += "puede: " + node.kinds.joinToString(", ") {
                kindLabel(it)
            }
        }
        parts += "${node.running}/${node.maxParallel} trabajos"
        if (!node.policyOk && node.policyReasons.isNotEmpty()) {
            parts += "en pausa: " + node.policyReasons.joinToString("; ")
        }
        if (node.networkType != "unknown") {
            parts += "red ${node.networkType}"
        }
        return parts.joinToString(" · ")
    }

    fun jobSummary(job: ComputeJob, nodeNames: Map<String, String>):
            String {
        val parts = mutableListOf(
            kindLabel(job.kind), statusLabel(job.status))
        job.leaseOwner?.let {
            parts += "en ${nodeNames[it] ?: it.take(8)}"
        }
        if (job.attempts > 1) {
            parts += "intento ${job.attempts}/${job.maxAttempts}"
        }
        job.error?.takeIf { it.isNotEmpty() }?.let {
            parts += it.take(80)
        }
        return parts.joinToString(" · ")
    }

    fun serviceSummary(
        service: ServicePlacement, nodeNames: Map<String, String>
    ): String {
        val where = service.actualNodeId?.let {
            "en ${nodeNames[it] ?: it.take(8)}"
        } ?: "sin colocar (bajo demanda en este servidor)"
        val standby = service.standbyNodeId?.let {
            " · standby en ${nodeNames[it] ?: it.take(8)}"
        } ?: ""
        val error = service.lastError?.takeIf { it.isNotEmpty() }
            ?.let { " · error: ${it.take(80)}" } ?: ""
        return "$where$standby$error"
    }

    fun scheduleLabel(status: ComputeStatus): String =
        if (status.scheduleStartHour == 0 &&
            status.scheduleEndHour == 24
        ) {
            "horario: siempre"
        } else {
            "horario: ${status.scheduleStartHour}:00–" +
                "${status.scheduleEndHour}:00"
        }
}

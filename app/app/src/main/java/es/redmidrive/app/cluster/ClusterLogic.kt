package es.redmidrive.app.cluster

import java.net.URI
import java.net.URLDecoder

/**
 * Clúster doméstico (v1.42.0, servidor 1.29.0): lógica pura.
 *
 * Una sola biblioteca transparente: la app elige el nodo menos
 * cargado para subir y el más rápido (latencia medida) para leer;
 * el catálogo y los dispositivos emparejados se replican entre
 * nodos, así que la misma credencial vale en todos. Con un nodo
 * todo funciona igual que antes.
 */
data class ClusterNode(
    val nodeId: String,
    val name: String,
    val baseUrl: String,
    val role: String,
    val effectiveRole: String,
    val isSelf: Boolean,
    val isCoordinator: Boolean,
    val status: String,
    val online: Boolean,
    val version: String,
    val freeBytes: Long?,
    val totalBytes: Long?,
    val objectsBytes: Long?,
    val filesCount: Long?,
    val batteryPercent: Int?,
    val batteryCharging: Boolean?,
    val temperatureC: Double?,
    val loadScore: Double,
    val reliability: Double,
    val lastLatencyMs: Long?,
    val evacuating: Boolean,
    val removed: Boolean
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ClusterNode = ClusterNode(
            nodeId = map["node_id"] as? String ?: "",
            name = map["name"] as? String ?: "",
            baseUrl = (map["base_url"] as? String ?: "").trimEnd('/'),
            role = map["role"] as? String ?: "member",
            effectiveRole = map["effective_role"] as? String
                ?: (map["role"] as? String ?: "member"),
            isSelf = map["is_self"] as? Boolean ?: false,
            isCoordinator = map["is_coordinator"] as? Boolean ?: false,
            status = map["status"] as? String ?: "offline",
            online = map["online"] as? Boolean ?: false,
            version = map["version"] as? String ?: "",
            freeBytes = (map["free_bytes"] as? Number)?.toLong(),
            totalBytes = (map["total_bytes"] as? Number)?.toLong(),
            objectsBytes = (map["objects_bytes"] as? Number)?.toLong(),
            filesCount = (map["files_count"] as? Number)?.toLong(),
            batteryPercent = (map["battery_percent"] as? Number)?.toInt(),
            batteryCharging = map["battery_charging"] as? Boolean,
            temperatureC = (map["temperature_c"] as? Number)?.toDouble(),
            loadScore = (map["load_score"] as? Number)?.toDouble() ?: 0.5,
            reliability = (map["reliability"] as? Number)?.toDouble() ?: 1.0,
            lastLatencyMs = (map["last_latency_ms"] as? Number)?.toLong(),
            evacuating = map["evacuating"] as? Boolean ?: false,
            removed = map["removed_at"] != null
        )
    }
}

data class ClusterConflict(
    val entityType: String,
    val entityId: String,
    val localSummary: String,
    val remoteSummary: String,
    val remoteNode: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ClusterConflict {
            @Suppress("UNCHECKED_CAST")
            val local = map["local"] as? Map<String, Any?> ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val remote = map["remote"] as? Map<String, Any?> ?: emptyMap()
            return ClusterConflict(
                entityType = map["entity_type"] as? String ?: "",
                entityId = map["entity_id"] as? String ?: "",
                localSummary = ClusterLogic.payloadSummary(local),
                remoteSummary = ClusterLogic.payloadSummary(remote),
                remoteNode = map["remote_node"] as? String ?: ""
            )
        }
    }
}

data class ClusterStatus(
    val clusterId: String,
    val clusterName: String,
    val replicaFactor: Int,
    val nodeId: String,
    val coordinatorId: String,
    val singleNode: Boolean,
    val nodes: List<ClusterNode>,
    val distinctObjects: Long,
    val underReplicated: Long,
    val presentCopies: Long,
    val desiredCopies: Long,
    val libraryFiles: Long,
    val conflicts: List<ClusterConflict>,
    val uploadTargetNodeId: String?,
    val readOrderNodeIds: List<String>
) {
    val onlineNodes: List<ClusterNode>
        get() = nodes.filter { it.online && !it.evacuating && !it.removed }

    companion object {
        fun fromMap(map: Map<String, Any?>): ClusterStatus {
            @Suppress("UNCHECKED_CAST")
            val nodes = (map["nodes"] as? List<*>)?.mapNotNull {
                (it as? Map<String, Any?>)?.let(ClusterNode::fromMap)
            } ?: emptyList()
            @Suppress("UNCHECKED_CAST")
            val objects = map["objects"] as? Map<String, Any?> ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val library = map["library"] as? Map<String, Any?> ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val conflicts = (map["conflicts"] as? List<*>)?.mapNotNull {
                (it as? Map<String, Any?>)?.let(ClusterConflict::fromMap)
            } ?: emptyList()
            return ClusterStatus(
                clusterId = map["cluster_id"] as? String ?: "",
                clusterName = map["cluster_name"] as? String ?: "Casa",
                replicaFactor =
                    (map["replica_factor"] as? Number)?.toInt() ?: 1,
                nodeId = map["node_id"] as? String ?: "",
                coordinatorId = map["coordinator_id"] as? String ?: "",
                singleNode = map["single_node"] as? Boolean ?: true,
                nodes = nodes,
                distinctObjects =
                    (objects["distinct_objects"] as? Number)?.toLong() ?: 0,
                underReplicated =
                    (objects["under_replicated"] as? Number)?.toLong() ?: 0,
                presentCopies =
                    (objects["present_copies_online"] as? Number)
                        ?.toLong() ?: 0,
                desiredCopies =
                    (objects["desired_copies"] as? Number)?.toLong() ?: 0,
                libraryFiles =
                    (library["files"] as? Number)?.toLong() ?: 0,
                conflicts = conflicts,
                uploadTargetNodeId = map["upload_target_node_id"] as? String,
                readOrderNodeIds = (map["read_order_node_ids"] as? List<*>)
                    ?.filterIsInstance<String>() ?: emptyList()
            )
        }
    }
}

data class JoinQr(val nodeId: String, val url: String, val code: String)

object ClusterLogic {

    /** Parsea el QR de unión escaneado (o pegado); null si no es válido. */
    fun parseJoinQr(text: String): JoinQr? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return null
        }
        if (uri.scheme !in setOf("neststore", "redmidrive") ||
            uri.host != "join"
        ) {
            return null
        }
        val query = (uri.rawQuery ?: "").split('&').mapNotNull { part ->
            val pieces = part.split('=', limit = 2)
            if (pieces.size != 2) {
                null
            } else {
                URLDecoder.decode(pieces[0], "UTF-8") to
                    URLDecoder.decode(pieces[1], "UTF-8")
            }
        }.toMap()
        val nodeId = query["node"].orEmpty()
        val url = query["url"].orEmpty().trimEnd('/')
        val code = query["code"].orEmpty()
        if (nodeId.isEmpty() || code.isEmpty() ||
            !(url.startsWith("http://") || url.startsWith("https://"))
        ) {
            return null
        }
        return JoinQr(nodeId, url, code)
    }

    fun isJoinQr(text: String): Boolean = parseJoinQr(text) != null

    /**
     * Nodo de subida: el online menos cargado (load_score del
     * servidor: cuota/disco/batería/temperatura). Empates por id
     * para que la elección sea estable.
     */
    fun uploadTarget(status: ClusterStatus): ClusterNode? =
        status.onlineNodes
            .filter { it.baseUrl.isNotEmpty() }
            .minWithOrNull(compareBy({ it.loadScore }, { it.nodeId }))

    /**
     * Nodo de lectura: menor latencia medida por la app; sin
     * medición, el orden que sugiere el servidor y luego carga.
     */
    fun readTarget(
        status: ClusterStatus,
        measuredLatencyMs: Map<String, Long>
    ): ClusterNode? {
        val candidates = status.onlineNodes
            .filter { it.baseUrl.isNotEmpty() }
        if (candidates.isEmpty()) return null
        val measured = candidates.filter {
            measuredLatencyMs.containsKey(it.nodeId)
        }
        if (measured.isNotEmpty()) {
            return measured.minWithOrNull(
                compareBy(
                    { measuredLatencyMs[it.nodeId] ?: Long.MAX_VALUE },
                    { it.loadScore }, { it.nodeId }
                )
            )
        }
        val order = status.readOrderNodeIds.withIndex()
            .associate { it.value to it.index }
        return candidates.minWithOrNull(
            compareBy(
                { order[it.nodeId] ?: Int.MAX_VALUE },
                { it.loadScore }, { it.nodeId }
            )
        )
    }

    fun validReplicaFactor(factor: Int): Boolean = factor in 1..3

    /** Resumen humano de un payload en conflicto (sin secretos). */
    fun payloadSummary(payload: Map<String, Any?>): String {
        val name = payload["name"] as? String
        val favorite = payload["favorite"] as? Number
        val deleted = payload["deleted_at"] != null
        val parts = mutableListOf<String>()
        if (!name.isNullOrEmpty()) parts += "«$name»"
        if (favorite != null) {
            parts += if (favorite.toInt() == 1) "favorito" else "no favorito"
        }
        if (deleted) parts += "en papelera"
        val factor = payload["replica_factor"] as? Number
        if (factor != null) parts += "réplicas ×${factor.toInt()}"
        return parts.joinToString(", ").ifEmpty { "metadatos" }
    }

    fun nodeSummary(node: ClusterNode): String {
        val parts = mutableListOf<String>()
        parts += when (node.status) {
            "online" -> "en línea"
            "offline" -> "sin conexión"
            "evacuating" -> "evacuando"
            "removed" -> "retirado"
            else -> node.status
        }
        parts += when {
            node.isCoordinator -> "coordinador"
            node.role == "founder" -> "fundador"
            else -> "miembro"
        }
        if (node.isSelf) parts += "este servidor"
        node.freeBytes?.let { parts += "libres ${formatGb(it)}" }
        node.batteryPercent?.let {
            parts += "batería $it%" +
                if (node.batteryCharging == true) " (cargando)" else ""
        }
        node.temperatureC?.let {
            parts += "${"%.0f".format(it)} °C"
        }
        if (node.version.isNotEmpty()) parts += "v${node.version}"
        return parts.joinToString(" · ")
    }

    fun statusSummary(status: ClusterStatus): String {
        if (status.singleNode) {
            return "Un solo nodo: funcionalidad completa. Añade otro " +
                "móvil antiguo escaneando su QR para ganar espacio " +
                "y réplicas."
        }
        val online = status.onlineNodes.size
        val replicas = if (status.underReplicated > 0) {
            "faltan réplicas de ${status.underReplicated} objetos"
        } else {
            "réplicas completas (×${status.replicaFactor})"
        }
        return "Clúster «${status.clusterName}»: $online/" +
            "${status.nodes.count { !it.removed }} nodos en línea · " +
            "${status.libraryFiles} archivos · " +
            "${status.distinctObjects} objetos · $replicas" +
            if (status.conflicts.isNotEmpty()) {
                " · ${status.conflicts.size} conflicto(s) por resolver"
            } else {
                ""
            }
    }

    private fun formatGb(bytes: Long): String {
        val gb = bytes / 1_000_000_000.0
        return if (gb >= 10) {
            "${"%.0f".format(gb)} GB"
        } else {
            "${"%.1f".format(gb)} GB"
        }
    }
}

package es.redmidrive.app.settings

/**
 * Plataforma portable + catálogo de servicios ligeros (v1.24.0,
 * servidor 1.18.0): parseo puro de GET /api/v1/platform y
 * /api/v1/services y formato para Ajustes. Sin secretos: el servidor
 * nunca devuelve tokens de servicio ni comandos/rutas locales.
 */
data class PlatformSummary(
    val serverVersion: String,
    val adapter: String,
    val profile: String,
    val profileSource: String,
    val maxConcurrentRequests: Long,
    val maxParallelUploads: Long,
    val idleStopSeconds: Long,
    val serviceMemoryMb: Long,
    val budgetRamMb: Long,
    val budgetBattery: String,
    val configuredQuotaBytes: Long,
    val recommendedQuotaBytes: Long,
    val apiVersion: String,
    val services: List<ServiceEntry>,
    val isolation: String,
    val network: String
) {
    fun formatLines(): List<String> = buildList {
        add("Servidor $serverVersion · adaptador $adapter · API $apiVersion")
        add("Perfil $profile ($profileSource): concurrencia " +
            "$maxConcurrentRequests · subidas en paralelo " +
            "$maxParallelUploads · parada idle ${idleStopSeconds / 60} min")
        add("Presupuesto orientativo: RAM Drive ~$budgetRamMb MiB · " +
            "servicio ~$serviceMemoryMb MiB")
        if (budgetBattery.isNotBlank()) add("Batería: $budgetBattery")
        add("Cuota configurada ${configuredQuotaBytes / 1073741824} GiB · " +
            "recomendada por perfil ${recommendedQuotaBytes / 1073741824} GiB")
        if (services.isEmpty()) {
            add("Sin catálogo de servicios (servidor anterior a 1.18.0).")
        } else {
            add("Servicios ligeros sin root:")
            services.forEach { add("• " + it.formatLine()) }
        }
        if (isolation.isNotBlank()) add(isolation)
        if (network.isNotBlank()) add(network)
    }

    /** Solo servicios no residentes se pueden arrancar/parar desde la app. */
    fun actionableServices(): List<ServiceEntry> =
        services.filter { it.id != "drive" }

    companion object {
        fun fromMaps(
            platform: Map<String, Any?>,
            catalog: Map<String, Any?>
        ): PlatformSummary {
            fun num(value: Any?): Long = (value as? Number)?.toLong() ?: 0L
            fun str(value: Any?): String = value?.toString().orEmpty()
            val profile = platform["profile"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val contracts = platform["contracts"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val rawServices = (catalog["services"] as? List<*>)
                ?.filterIsInstance<Map<*, *>>() ?: emptyList()
            return PlatformSummary(
                serverVersion = str(platform["server_version"]).ifBlank { "?" },
                adapter = str(platform["adapter"]).ifBlank { "generic" },
                profile = str(profile["name"]).ifBlank { "auto" },
                profileSource = str(platform["profile_source"]),
                maxConcurrentRequests = num(profile["max_concurrent_requests"]),
                maxParallelUploads = num(profile["max_parallel_uploads"]),
                idleStopSeconds = num(profile["idle_stop_seconds"]),
                serviceMemoryMb = num(profile["service_memory_mb"]),
                budgetRamMb = num(profile["budget_ram_mb"]),
                budgetBattery = str(profile["budget_battery"]),
                configuredQuotaBytes = num(platform["configured_quota_bytes"]),
                recommendedQuotaBytes = num(platform["recommended_quota_bytes"]),
                apiVersion = str(contracts["api_version"]).ifBlank { "v1" },
                services = rawServices.map { ServiceEntry.fromMap(it) },
                isolation = str(catalog["isolation"]),
                network = str(catalog["network"])
            )
        }
    }
}

data class ServiceEntry(
    val id: String,
    val name: String,
    val description: String,
    val status: String,
    val healthy: Boolean,
    val onDemand: Boolean,
    val autostart: Boolean,
    val idleStopSeconds: Long,
    val memoryMb: Long,
    val maxConcurrency: Long,
    val proxyPath: String,
    val lastError: String,
    // Catálogo instalable (v1.35.0 / servidor 1.24.0). Servidores
    // anteriores no mandan estos campos: degradan a no instalado.
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val version: String = "",
    val category: String = "",
    val permissions: List<String> = emptyList(),
    val quotaMb: Long = 0,
    val dataBytes: Long = 0,
    val hashVerified: Boolean = false,
    val updateAvailable: Boolean = false
) {
    val isRunning: Boolean get() = status == "running"

    val stateLabel: String get() = when {
        id == "drive" -> "residente"
        !installed -> "disponible"
        !enabled -> "instalado · desactivado"
        else -> "instalado · $status"
    }

    /** Acciones del catálogo según estado (sin Drive residente). */
    fun catalogActions(): List<Pair<String, String>> = when {
        id == "drive" -> emptyList()
        !installed -> listOf("install" to "Instalar $name")
        else -> buildList {
            if (enabled && !isRunning) add("start" to "Arrancar $name")
            if (isRunning) add("stop" to "Parar $name")
            if (enabled) add("open" to "Abrir $name")
            add(if (enabled) "disable" to "Desactivar $name"
                else "enable" to "Activar $name")
            if (updateAvailable) add("update" to "Actualizar $name")
            add("uninstall" to "Desinstalar $name (conserva datos)")
        }
    }

    /** Ruta raíz del servicio tras el proxy autenticado. */
    fun openPath(): String = when (id) {
        "notas" -> "notes"
        "musica" -> "tracks"
        "documentos" -> "docs"
        "sensores", "copias" -> "status"
        else -> ""
    }

    fun formatLine(): String = buildString {
        append(name).append(" — ").append(stateLabel)
        if (healthy) append(" · sano")
        if (onDemand) append(" · bajo demanda")
        if (autostart && id != "drive") append(" · residente")
        append(" · idle ${idleStopSeconds / 60} min")
        append(" · ~$memoryMb MiB · conc. $maxConcurrency")
        if (version.isNotBlank()) append(" · v").append(version)
        if (category.isNotBlank()) append(" · ").append(category)
        if (permissions.isNotEmpty()) {
            append("\n  Permisos: ").append(permissions.joinToString(", "))
        }
        if (quotaMb > 0) {
            append("\n  Cuota ").append(quotaMb).append(" MiB · datos ")
                .append(dataBytes / 1024).append(" KiB")
            if (installed) {
                append(if (hashVerified) " · hash verificado"
                       else " · HASH NO VERIFICADO")
            }
        }
        if (description.isNotBlank()) append("\n  ").append(description)
        if (lastError.isNotBlank()) append("\n  Último aviso: ").append(lastError)
    }

    companion object {
        fun fromMap(map: Map<*, *>): ServiceEntry {
            fun num(value: Any?): Long = (value as? Number)?.toLong() ?: 0L
            fun str(value: Any?): String = value?.toString().orEmpty()
            return ServiceEntry(
                id = str(map["id"]),
                name = str(map["name"]).ifBlank { str(map["id"]) },
                description = str(map["description"]),
                status = str(map["status"]).ifBlank { "stopped" },
                healthy = map["healthy"] == true,
                onDemand = map["on_demand"] == true,
                autostart = map["autostart"] == true,
                idleStopSeconds = num(map["effective_idle_stop_seconds"]),
                memoryMb = num(map["effective_memory_mb"]),
                maxConcurrency = num(map["effective_max_concurrency"]),
                proxyPath = str(map["proxy_path"]),
                lastError = str(map["last_error"]),
                installed = map["installed"] == true,
                enabled = map["enabled"] == true,
                version = str(map["available_version"]),
                category = str(map["category"]),
                permissions = (map["permissions"] as? List<*>)
                    ?.map { it.toString() } ?: emptyList(),
                quotaMb = num(map["quota_mb"]),
                dataBytes = num(map["data_bytes"]),
                hashVerified = map["hash_verified"] == true,
                updateAvailable = map["update_available"] == true
            )
        }
    }
}

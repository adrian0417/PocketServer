package es.redmidrive.app.settings

import es.redmidrive.app.i18n.I18n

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
    /**
     * Texto para Ajustes, localizado vía [I18n]: sin rutas, sin
     * estados crudos del servidor (running/stopped), sin bytes y
     * sin frases del servidor que quedarían en un solo idioma.
     */
    fun formatPlatformLines(): List<String> = buildList {
        add(I18n.t("platform.server", I18n.current, serverVersion))
        val profileName = I18n.t(
            when (profile.lowercase()) {
                "low", "ligero", "light" -> "platform.profile.low"
                "balanced", "medium", "equilibrado" ->
                    "platform.profile.balanced"
                "high", "potente" -> "platform.profile.high"
                "auto" -> "platform.profile.auto"
                else -> "platform.profile.other"
            })
        val source = when (profileSource.lowercase()) {
            "auto", "automatic" -> I18n.t("platform.source.auto")
            "manual", "configured", "user" ->
                I18n.t("platform.source.manual")
            else -> null
        }
        add(
            if (source == null) {
                I18n.t("platform.profile_plain", I18n.current,
                    profileName)
            } else {
                I18n.t("platform.profile", I18n.current,
                    profileName, source)
            })
        add(I18n.t(
            "platform.concurrency", I18n.current,
            I18n.formatNumber(maxConcurrentRequests),
            I18n.formatNumber(maxParallelUploads),
            if (idleStopSeconds > 0) {
                I18n.t("platform.idle_stop", I18n.current,
                    I18n.formatNumber(idleStopSeconds / 60))
            } else {
                I18n.t("platform.idle_never")
            }))
        add(I18n.t(
            "platform.budget", I18n.current,
            I18n.formatBytes(budgetRamMb * 1048576),
            I18n.formatBytes(serviceMemoryMb * 1048576)))
        add(I18n.t(
            "platform.quota", I18n.current,
            I18n.formatBytes(configuredQuotaBytes),
            I18n.formatBytes(recommendedQuotaBytes)))
        if (services.isEmpty()) {
            add(I18n.t("platform.no_catalog"))
        }
        if (isolation.isNotBlank() || network.isNotBlank()) {
            add(I18n.t("platform.isolation"))
        }
    }

    /** Compatibilidad/tests: plataforma + detalle completo. */
    fun formatLines(): List<String> = buildList {
        addAll(formatPlatformLines())
        if (services.isNotEmpty()) {
            add(I18n.t("platform.services_title"))
            services.forEach { add("• " + it.formatLine()) }
        }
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
    // Catálogo instalable (v1.35.2 / servidor 1.24.0). Servidores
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

    /** Nombre visible localizado para los servicios conocidos. */
    val displayName: String get() = when (id) {
        "drive", "notas", "voz", "asistente", "sensores" ->
            I18n.t("service.$id")
        else -> name
    }

    val stateLabel: String get() = I18n.t(when {
        id == "drive" -> "service.state.resident"
        !installed -> "service.state.available"
        !enabled -> "service.state.installed_off"
        isRunning -> "service.state.installed_on"
        else -> "service.state.installed_stopped"
    })

    /** Acciones del catálogo según estado (sin Drive residente). */
    fun catalogActions(): List<Pair<String, String>> = when {
        id == "drive" -> emptyList()
        !installed -> listOf(
            "install" to I18n.t(
                "service.action.install", I18n.current, displayName))
        else -> buildList {
            if (enabled && !isRunning) add(
                "start" to I18n.t(
                    "service.action.start", I18n.current, displayName))
            if (isRunning) add(
                "stop" to I18n.t(
                    "service.action.stop", I18n.current, displayName))
            if (enabled) add(
                "open" to I18n.t(
                    "service.action.open", I18n.current, displayName))
            add(
                if (enabled) {
                    "disable" to I18n.t(
                        "service.action.disable", I18n.current,
                        displayName)
                } else {
                    "enable" to I18n.t(
                        "service.action.enable", I18n.current,
                        displayName)
                })
            if (updateAvailable) add(
                "update" to I18n.t(
                    "service.action.update", I18n.current, displayName))
            add(
                "uninstall" to I18n.t(
                    "service.action.uninstall", I18n.current,
                    displayName))
        }
    }

    /** Ruta raíz del servicio tras el proxy autenticado. */
    fun openPath(): String = when (id) {
        "notas" -> "notes"
        "voz", "asistente", "sensores" -> "status"
        else -> ""
    }

    fun formatLine(): String = buildString {
        append(displayName).append(" — ").append(stateLabel)
        if (healthy) append(" · ").append(I18n.t("service.healthy"))
        if (onDemand && id != "drive") {
            append(" · ").append(I18n.t("service.on_demand"))
        }
        if (idleStopSeconds > 0 && id != "drive") {
            append(" · ").append(I18n.t(
                "platform.idle_stop", I18n.current,
                I18n.formatNumber(idleStopSeconds / 60)))
        }
        if (memoryMb > 0) {
            append(" · ").append(I18n.t(
                "service.memory", I18n.current,
                I18n.formatBytes(memoryMb * 1048576)))
        }
        if (maxConcurrency > 0) {
            append(" · ").append(I18n.t(
                "service.concurrency", I18n.current,
                I18n.formatNumber(maxConcurrency)))
        }
        if (version.isNotBlank()) {
            append(" · ").append(I18n.t(
                "service.version", I18n.current, version))
        }
        if (permissions.isNotEmpty()) {
            val labels = permissions.map { permission ->
                I18n.t(when (permission) {
                    "data:own" -> "service.perm.data_own"
                    "audio:play-server" -> "service.perm.audio_play"
                    else -> "service.perm.other"
                })
            }.distinct()
            append("\n  ").append(I18n.t(
                "service.permissions", I18n.current,
                labels.joinToString(", ")))
        }
        if (quotaMb > 0) {
            append("\n  ").append(I18n.t(
                "service.space", I18n.current,
                I18n.formatBytes(dataBytes),
                I18n.formatBytes(quotaMb * 1048576)))
            if (installed) {
                append(" · ").append(I18n.t(
                    if (hashVerified) "service.checked"
                    else "service.unchecked"))
            }
        }
        val knownDescription = when (id) {
            "drive", "notas", "voz", "asistente", "sensores" ->
                I18n.t("service.desc.$id")
            else -> null
        }
        if (knownDescription != null) {
            append("\n  ").append(knownDescription)
        }
        if (lastError.isNotBlank()) {
            append("\n  ").append(I18n.t("service.last_problem"))
        }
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

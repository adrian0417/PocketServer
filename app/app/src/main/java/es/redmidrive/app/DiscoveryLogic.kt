package es.redmidrive.app

/** Lógica pura de descubrimiento (testeable sin Android). */
object DiscoveryLogic {
    const val SERVICE = Brand.SERVICE
    const val LEGACY_SERVICE = Brand.LEGACY_SERVICE
    const val SERVICE_TYPE = Brand.SERVICE_TYPE
    const val LEGACY_SERVICE_TYPE = Brand.LEGACY_SERVICE_TYPE
    val SERVICE_TYPES = Brand.SERVICE_TYPES
    const val BROADCAST_PORT = 45847

    data class Health(
        val service: String,
        val serverId: String,
        val version: String,
        /** Nombre actual (servidor >=1.22.1); vacío en servidores viejos. */
        val serviceName: String = "",
        /** Alias legacy declarado; vacío en servidores muy viejos. */
        val legacyService: String = ""
    ) {
        /** Nombres de servicio declarados (wire legacy y/o actual). */
        val declaredServices: List<String>
            get() = listOf(service, serviceName, legacyService)
                .filter { it.isNotBlank() }.distinct()

        val isRecognizedService: Boolean
            get() = declaredServices.any { it in Brand.ACCEPTED_SERVICES }
    }

    enum class IdentityDecision { ACCEPT, REJECT_SERVICE, REJECT_IDENTITY }

    fun identityDecision(health: Health, pinnedServerId: String): IdentityDecision = when {
        !health.isRecognizedService || health.serverId.isBlank() ->
            IdentityDecision.REJECT_SERVICE
        pinnedServerId.isNotBlank() && pinnedServerId != health.serverId ->
            IdentityDecision.REJECT_IDENTITY
        else -> IdentityDecision.ACCEPT
    }

    // Timeouts de descubrimiento (v1.33.0): la última URL conocida se
    // reintenta una vez con timeout holgado (el servidor puede estar
    // despertando); el resto de candidatos usa el timeout corto.
    const val LAST_URL_TIMEOUT_MS = 2_500L
    const val LAST_URL_RETRY_TIMEOUT_MS = 8_000L
    const val CANDIDATE_TIMEOUT_MS = 1_800L

    /** Solo timeout/red merecen reintento; rechazo de servicio o
     *  identidad es determinista y no se reintenta. */
    fun shouldRetryLastUrl(failureKind: String): Boolean =
        failureKind == "timeout" || failureKind == "unreachable"

    // --- Textos de diagnóstico (sin secretos; sin comas para que el
    // diagnóstico persistido siga siendo parseable) ---
    fun serviceRejectedText(url: String, health: Health): String {
        val declared = health.declaredServices.joinToString("/")
            .ifEmpty { "(ninguno)" }
        val idText = if (health.serverId.isBlank()) " sin server_id" else ""
        return "servicio rechazado en $url: declara '$declared'$idText" +
            " (esperado neststore o redmi-drive)"
    }

    fun identityRejectedText(url: String): String =
        "identidad distinta a la fijada en $url; no se envió credencial"

    fun healthTimeoutText(url: String, timeoutMs: Long, attempts: Int): String =
        "timeout /health en $url tras $timeoutMs ms" +
            if (attempts > 1) " ($attempts intentos)" else ""

    fun healthUnreachableText(url: String, detail: String): String =
        "sin respuesta /health en $url: $detail"

    fun healthHttpText(url: String, httpCode: Int): String =
        "/health HTTP $httpCode en $url"

    fun authRejectedText(url: String, credentialKindLabel: String): String =
        "autenticación rechazada (401) en $url con $credentialKindLabel"

    /** Candidatos únicos, conservando prioridad: última URL, mDNS, broadcast, escaneo. */
    fun orderedCandidates(vararg groups: List<String>): List<String> {
        val seen = linkedSetOf<String>()
        for (group in groups) {
            for (candidate in group) {
                val validated = ServerUrl.validate(candidate)
                if (validated is ServerUrl.Result.Ok) seen += validated.normalized
            }
        }
        return seen.toList()
    }

    fun urlFor(host: String, port: Int): String? {
        val cleanHost = host.trim().trim('[', ']')
        if (cleanHost.isEmpty() || port !in 1..65535) return null
        val hostPart = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
        val validated = ServerUrl.validate("http://$hostPart:$port")
        return (validated as? ServerUrl.Result.Ok)?.normalized
    }

    /** Hosts .1-.254 de la /24 local, excluyendo este teléfono. */
    fun subnetHosts(localIpv4: String): List<String> {
        val parts = localIpv4.split('.')
        if (parts.size != 4) return emptyList()
        val octets = parts.map { it.toIntOrNull() ?: return emptyList() }
        if (octets.any { it !in 0..255 } || !ServerUrl.isPrivateHost(localIpv4)) {
            return emptyList()
        }
        val prefix = octets.take(3).joinToString(".")
        return (1..254).filter { it != octets[3] }.map { "$prefix.$it" }
    }

    fun broadcastAddress(localIpv4: String): String? {
        val parts = localIpv4.split('.')
        if (parts.size != 4 || !ServerUrl.isPrivateHost(localIpv4)) return null
        return parts.take(3).joinToString(".") + ".255"
    }
}

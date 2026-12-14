package es.redmidrive.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sync.DiscoveryAttempt
import es.redmidrive.app.sync.DiscoveryDiagnostic
import es.redmidrive.app.sync.DiscoveryMethod

/**
 * Descubrimiento LAN sin Tailscale en este teléfono.
 *
 * Orden: última URL conocida/manual -> mDNS/NSD (_neststore._tcp, alias legacy _redmidrive._tcp) ->
 * broadcast UDP -> escaneo de la /24 local como último recurso.
 * En todos los casos: /health sin credencial, comprobación de identidad
 * fijada y solo después /api/stats con la credencial normal (token de
 * dispositivo verificado o, en transición, frase maestra). Ninguna
 * credencial se envía a un server_id distinto del fijado.
 *
 * Tras verificar identidad y credencial, [PairingManager] empareja
 * automáticamente si hay maestra y no hay token verificado; si el
 * emparejamiento falla, la sesión sigue con la maestra. Si el token
 * verificado recibe 401 en la identidad correcta, se descarta: con
 * maestra se re-empareja en la misma sesión; sin maestra se devuelve
 * AuthFailed «revocado» sin seguir probando candidatos (sin bucles).
 */
object ServerDiscovery {

    data class Verified(
        val url: String,
        val health: DiscoveryLogic.Health,
        val stats: DriveClient.Stats,
        val source: String,
        /** Credencial de sesión tras el emparejamiento (nunca loguear). */
        val credential: String,
        val credentialKind: CredentialKind,
        val pairingMessage: String? = null
    ) {
        // La credencial no debe aparecer si esto se loguea por accidente.
        override fun toString(): String =
            "Verified(url=$url, source=$source, kind=$credentialKind)"
    }

    sealed class Result {
        abstract val diagnostic: DiscoveryDiagnostic
        data class Found(
            val verified: Verified,
            override val diagnostic: DiscoveryDiagnostic
        ) : Result()
        data class NotFound(
            val message: String,
            override val diagnostic: DiscoveryDiagnostic
        ) : Result()
        data class AuthFailed(
            val message: String,
            override val diagnostic: DiscoveryDiagnostic
        ) : Result()
    }

    data class Options(
        /** Prueba segura: ignora la última URL sin borrarla hasta verificar. */
        val skipLastUrl: Boolean = false,
        val isTest: Boolean = false
    )

    // Un único descubrimiento en todo el proceso: galería, sync manual,
    // WorkManager y actualización no deben competir por NSD/broadcast ni
    // por settings. El lock es reentrante para el hilo que ya resuelve.
    private val resolveLock = Any()

    private sealed class VerifyOutcome {
        data class Found(val verified: Verified) : VerifyOutcome()
        data class Failed(val reason: String) : VerifyOutcome()
        data class Terminal(
            val message: String,
            val reason: String = message
        ) : VerifyOutcome()
    }

    fun resolve(
        context: Context,
        settings: Settings,
        onStatus: (String) -> Unit = {},
        options: Options = Options()
    ): Result = synchronized(resolveLock) {
        resolveLocked(context, settings, onStatus, options)
    }

    private fun resolveLocked(
        context: Context,
        settings: Settings,
        onStatus: (String) -> Unit,
        options: Options
    ): Result {
        val startedAtMs = System.currentTimeMillis()
        val startedNanos = System.nanoTime()
        val originalUrl = settings.serverUrl
        val attempts = mutableListOf<DiscoveryAttempt>()
        var sawIdentityMismatch = false

        fun elapsedMs(): Long =
            (System.nanoTime() - startedNanos) / 1_000_000L

        fun finish(
            found: Boolean,
            method: DiscoveryMethod?,
            url: String?,
            message: String
        ): DiscoveryDiagnostic {
            // En la prueba, si no se verifica el mismo servidor se restaura
            // la URL anterior intacta; si se encuentra, verify() ya guardó
            // la nueva URL verificada.
            if (options.skipLastUrl && !found) settings.serverUrl = originalUrl
            val diagnostic = DiscoveryDiagnostic(
                atMs = startedAtMs,
                isTest = options.isTest,
                found = found,
                method = method,
                url = url,
                durationMs = elapsedMs(),
                attempts = attempts.toList(),
                message = message
            )
            settings.discoveryDiagnostic = diagnostic
            settings.discoverySummary = message
            return diagnostic
        }

        // Sin credencial normal no hay nada que verificar ni emparejar:
        // estado claro y sin bucle de descubrimiento.
        if (settings.normalCredential() == null) {
            val message = if (settings.deviceRevoked) {
                "Dispositivo revocado o no emparejado. Introduce la frase " +
                    "maestra en Ajustes → Seguridad para volver a emparejarlo."
            } else {
                "Sin emparejar. Introduce la frase maestra en Ajustes → " +
                    "Seguridad para emparejar este teléfono."
            }
            return Result.AuthFailed(
                message, finish(false, null, null, message)
            )
        }

        fun verify(url: String, method: DiscoveryMethod): VerifyOutcome {
            // Última URL: primer intento normal y, si hay timeout o
            // no responde, un reintento con timeout holgado (servidor
            // despertando). Rechazo de servicio/identidad no reintenta.
            val timeouts = if (method == DiscoveryMethod.LAST_URL) {
                listOf(
                    DiscoveryLogic.LAST_URL_TIMEOUT_MS,
                    DiscoveryLogic.LAST_URL_RETRY_TIMEOUT_MS
                )
            } else {
                listOf(DiscoveryLogic.CANDIDATE_TIMEOUT_MS)
            }
            var probe = DriveClient(url, "").healthProbe(timeouts[0])
            var attemptCount = 1
            if (probe.health == null && timeouts.size > 1 &&
                DiscoveryLogic.shouldRetryLastUrl(probe.failureKind)
            ) {
                onStatus("Reintentando la última dirección conocida…")
                probe = DriveClient(url, "").healthProbe(timeouts[1])
                attemptCount = 2
            }
            val health = probe.health ?: return VerifyOutcome.Failed(
                when (probe.failureKind) {
                    "timeout" -> DiscoveryLogic.healthTimeoutText(
                        url, timeouts[attemptCount - 1], attemptCount)
                    "http" -> DiscoveryLogic.healthHttpText(
                        url, probe.httpCode)
                    "invalid" -> DiscoveryLogic.healthUnreachableText(
                        url, "payload /health inválido (${probe.detail})")
                    else -> DiscoveryLogic.healthUnreachableText(
                        url, probe.detail.ifEmpty { "error de red" })
                }
            )
            when (DiscoveryLogic.identityDecision(health, settings.pinnedServerId)) {
                DiscoveryLogic.IdentityDecision.ACCEPT -> Unit
                DiscoveryLogic.IdentityDecision.REJECT_IDENTITY -> {
                    sawIdentityMismatch = true
                    return VerifyOutcome.Failed(
                        DiscoveryLogic.identityRejectedText(url))
                }
                DiscoveryLogic.IdentityDecision.REJECT_SERVICE ->
                    return VerifyOutcome.Failed(
                        DiscoveryLogic.serviceRejectedText(url, health))
            }
            // Identidad correcta: ahora sí puede viajar la credencial.
            var normal = settings.normalCredential()
                ?: return VerifyOutcome.Terminal(
                    "Dispositivo revocado o no emparejado. Introduce la frase " +
                        "maestra en Ajustes → Seguridad para volver a emparejarlo."
                )
            var stats: DriveClient.Stats
            try {
                stats = DriveClient(url, normal.value).stats()
            } catch (e: DriveException) {
                if (e.httpCode != 401) {
                    return VerifyOutcome.Failed(
                        "stats HTTP ${e.httpCode} en $url"
                    )
                }
                if (normal.kind == CredentialKind.DEVICE_TOKEN) {
                    // Token revocado/inválido en el servidor fijado.
                    if (!PairingManager.onVerifiedTokenRejected(settings)) {
                        return VerifyOutcome.Terminal(
                            settings.pairingSummary,
                            DiscoveryLogic.authRejectedText(
                                url, "token de dispositivo"))
                    }
                    // Queda maestra: verificarla aquí mismo y re-emparejar.
                    normal = settings.normalCredential()
                        ?: return VerifyOutcome.Terminal(settings.pairingSummary)
                    stats = try {
                        DriveClient(url, normal.value).stats()
                    } catch (masterError: DriveException) {
                        if (masterError.httpCode == 401) {
                            return VerifyOutcome.Terminal(
                                "NestStore encontrado en $url, pero la frase " +
                                    "maestra no es válida. Revísala en Ajustes.",
                                DiscoveryLogic.authRejectedText(
                                    url, "frase maestra"))
                        }
                        return VerifyOutcome.Failed(
                            "stats HTTP ${masterError.httpCode} en $url"
                        )
                    } catch (masterError: Exception) {
                        return VerifyOutcome.Failed(
                            "error de red en stats en $url")
                    }
                } else {
                    return VerifyOutcome.Terminal(
                        "NestStore encontrado en $url, pero la frase maestra " +
                            "no es válida. Revísala en Ajustes.",
                        DiscoveryLogic.authRejectedText(
                            url, "frase maestra"))
                }
            } catch (e: Exception) {
                return VerifyOutcome.Failed("error de red en stats en $url")
            }
            settings.pinnedServerId = health.serverId
            settings.serverUrl = url
            // Emparejamiento automático serializado; si falla, la sesión
            // sigue con la maestra (Outcome lo refleja).
            val outcome = PairingManager.ensurePaired(
                settings, url, normal.value, normal.kind, onStatus
            )
            return VerifyOutcome.Found(
                Verified(
                    url, health, stats, method.label,
                    outcome.credential, outcome.kind, outcome.message
                )
            )
        }

        fun tryMethod(
            method: DiscoveryMethod,
            status: String,
            candidatesProvider: () -> List<String>
        ): Result? {
            onStatus(status)
            val methodStarted = System.nanoTime()
            val candidates = DiscoveryLogic.orderedCandidates(
                runCatching(candidatesProvider).getOrDefault(emptyList())
            )
            var failures = 0
            val reasons = linkedSetOf<String>()
            var lastReason = "sin candidatos"
            for (url in candidates) {
                when (val outcome = verify(url, method)) {
                    is VerifyOutcome.Found -> {
                        attempts += DiscoveryAttempt(
                            method, candidates.size, failures,
                            (System.nanoTime() - methodStarted) / 1_000_000L,
                            "encontrado"
                        )
                        val verified = outcome.verified
                        val message =
                            "NestStore encontrado por ${method.label} en ${verified.url} " +
                                "(servidor v${verified.health.version})." +
                                (verified.pairingMessage?.let { " $it" } ?: "")
                        return Result.Found(
                            verified,
                            finish(true, method, verified.url, message)
                        )
                    }
                    is VerifyOutcome.Terminal -> {
                        failures++
                        attempts += DiscoveryAttempt(
                            method, candidates.size, failures,
                            (System.nanoTime() - methodStarted) / 1_000_000L,
                            outcome.reason
                        )
                        return Result.AuthFailed(
                            outcome.message,
                            finish(false, method, url, outcome.message)
                        )
                    }
                    is VerifyOutcome.Failed -> {
                        failures++
                        reasons += outcome.reason
                        lastReason = reasons.joinToString(" ; ")
                            .take(400)
                    }
                }
            }
            if (candidates.isEmpty()) failures = 1
            attempts += DiscoveryAttempt(
                method, candidates.size, failures,
                (System.nanoTime() - methodStarted) / 1_000_000L,
                lastReason
            )
            return null
        }

        if (!options.skipLastUrl) {
            tryMethod(
                DiscoveryMethod.LAST_URL,
                "Probando la última dirección conocida…"
            ) { listOf(originalUrl) }?.let { return it }
        }

        tryMethod(
            DiscoveryMethod.MDNS,
            "Buscando NestStore por mDNS en la Wi-Fi…"
        ) { discoverNsd(context) }?.let { return it }

        tryMethod(
            DiscoveryMethod.BROADCAST,
            "Buscando NestStore por broadcast LAN…"
        ) { discoverBroadcast() }?.let { return it }

        tryMethod(
            DiscoveryMethod.SCAN,
            "Buscando NestStore en la red local…"
        ) { scanLocalSubnet(settings) }?.let { return it }

        val failedMethods = attempts.joinToString(", ") {
            "${it.method.label} (${it.outcome})"
        }
        val message = if (sawIdentityMismatch) {
            "Se encontró un NestStore distinto al fijado; no se envió " +
                "ninguna credencial. Revisa que sea tu servidor. " +
                "Métodos: $failedMethods."
        } else {
            "No se encontró NestStore en esta Wi-Fi. Las fotos quedan pendientes " +
                "y se subirán al volver a casa. Métodos: $failedMethods."
        }
        return Result.NotFound(message, finish(false, null, null, message))
    }

    data class UnpairedFound(
        val url: String, val serverId: String,
        val version: String, val source: String
    )

    /**
     * Descubrimiento SIN credencial (primera instalación,
     * v1.51.2): localiza el servidor por última URL/mDNS/
     * broadcast/escaneo y verifica identidad por /health, sin
     * enviar ninguna credencial. Antes la app pedía la frase
     * maestra antes de buscar, así que un usuario nuevo no podía
     * ni comprobar que el servidor existía. Si no hay identidad
     * fijada, fija la encontrada; si hay otra fijada, no la pisa
     * y lo dice. La frase se pide después, para emparejar.
     */
    fun discoverUnpaired(
        context: Context,
        settings: Settings,
        onStatus: (String) -> Unit = {}
    ): Pair<UnpairedFound?, String> = synchronized(resolveLock) {
        val methods: List<Pair<DiscoveryMethod, () -> List<String>>> =
            listOf(
                DiscoveryMethod.LAST_URL to
                    { listOf(settings.serverUrl) },
                DiscoveryMethod.MDNS to { discoverNsd(context) },
                DiscoveryMethod.BROADCAST to { discoverBroadcast() },
                DiscoveryMethod.SCAN to { scanLocalSubnet(settings) }
            )
        var sawMismatch = false
        for ((method, provider) in methods) {
            onStatus("Buscando NestStore en la Wi-Fi (${method.label})…")
            val candidates = DiscoveryLogic.orderedCandidates(
                runCatching(provider).getOrDefault(emptyList()))
            for (url in candidates) {
                val health = DriveClient(url, "")
                    .healthProbe(
                        DiscoveryLogic.CANDIDATE_TIMEOUT_MS).health
                    ?: continue
                when (DiscoveryLogic.identityDecision(
                    health, settings.pinnedServerId)) {
                    DiscoveryLogic.IdentityDecision.ACCEPT -> {
                        settings.pinnedServerId = health.serverId
                        settings.serverUrl = url
                        val message = "NestStore encontrado por " +
                            "${method.label} en $url (servidor " +
                            "v${health.version}). Introduce la frase " +
                            "maestra en Ajustes → Seguridad para " +
                            "emparejar este teléfono."
                        settings.discoverySummary = message
                        return@synchronized UnpairedFound(
                            url, health.serverId, health.version,
                            method.label) to message
                    }
                    DiscoveryLogic.IdentityDecision
                        .REJECT_IDENTITY -> sawMismatch = true
                    DiscoveryLogic.IdentityDecision
                        .REJECT_SERVICE -> Unit
                }
            }
        }
        val message = if (sawMismatch) {
            "Se encontró un NestStore distinto al fijado; no se " +
                "ha cambiado nada. Revisa que sea tu servidor."
        } else {
            "No se encontró NestStore en esta Wi-Fi. Comprueba " +
                "que el móvil servidor está encendido y en la " +
                "misma red."
        }
        settings.discoverySummary = message
        null to message
    }

    private fun discoverNsd(context: Context): List<String> {
        val nsd = runCatching {
            context.getSystemService(NsdManager::class.java)
        }.getOrNull() ?: return emptyList()
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("neststore-discovery")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val candidates = ConcurrentLinkedQueue<String>()
        val resolving = ConcurrentHashMap.newKeySet<String>()
        fun newListener() = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!resolving.add(serviceInfo.serviceType + serviceInfo.serviceName)) return
                // Callback en hilo binder: ninguna excepción debe escapar.
                runCatching {
                @Suppress("DEPRECATION")
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        resolving.remove(info.serviceType + info.serviceName)
                    }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = info.host?.hostAddress ?: return
                        DiscoveryLogic.urlFor(host, info.port)?.let(candidates::add)
                    }
                })
                }
            }
        }
        val listeners = DiscoveryLogic.SERVICE_TYPES.map { newListener() }
        return try {
            DiscoveryLogic.SERVICE_TYPES.zip(listeners).forEach { (type, listener) ->
                runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            }
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline) {
                if (candidates.isNotEmpty()) {
                    Thread.sleep(300) // margen por si hay más de un anuncio
                    break
                }
                Thread.sleep(100)
            }
            candidates.toList()
        } catch (e: Exception) {
            candidates.toList()
        } finally {
            listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
            if (lock?.isHeld == true) runCatching { lock.release() }
        }
    }

    private fun discoverBroadcast(): List<String> {
        val nonce = UUID.randomUUID().toString()
        val payload = JSONObject()
            .put("service", DiscoveryLogic.SERVICE)
            .put("nonce", nonce)
            .toString().toByteArray(Charsets.UTF_8)
        val targets = linkedSetOf("255.255.255.255")
        localIpv4Addresses().forEach { ip ->
            DiscoveryLogic.broadcastAddress(ip)?.let(targets::add)
        }
        val candidates = linkedSetOf<String>()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 400
                for (target in targets) {
                    runCatching {
                        socket.send(
                            DatagramPacket(
                                payload, payload.size,
                                InetAddress.getByName(target),
                                DiscoveryLogic.BROADCAST_PORT
                            )
                        )
                    }
                }
                val deadline = System.currentTimeMillis() + 2_500
                var graceDeadline = Long.MAX_VALUE
                val buffer = ByteArray(2048)
                while (System.currentTimeMillis() < minOf(deadline, graceDeadline)) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: Exception) {
                        continue
                    }
                    runCatching {
                        val json = JSONObject(String(packet.data, 0, packet.length))
                        val declared = listOf(
                            json.optString("service"),
                            json.optString("service_name"),
                            json.optString("legacy_service")
                        )
                        if (declared.any { it in Brand.ACCEPTED_SERVICES } &&
                            json.optString("nonce") == nonce
                        ) {
                            DiscoveryLogic.urlFor(
                                packet.address.hostAddress ?: "",
                                json.optInt("port", 8080)
                            )?.let {
                                if (candidates.add(it) && graceDeadline == Long.MAX_VALUE) {
                                    // No esperar los 2,5 s completos si ya
                                    // respondió: 300 ms de gracia por si hay
                                    // otro anuncio y a verificar identidad.
                                    graceDeadline = System.currentTimeMillis() + 300
                                    socket.soTimeout = 100
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Sin broadcast: queda el escaneo LAN.
        }
        return candidates.toList()
    }

    private fun scanLocalSubnet(settings: Settings): List<String> {
        val hosts = localIpv4Addresses()
            .flatMap { DiscoveryLogic.subnetHosts(it) }
            .distinct()
        if (hosts.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(32)
        return try {
            val tasks = hosts.map { host ->
                Callable {
                    val url = DiscoveryLogic.urlFor(host, 8080) ?: return@Callable null
                    val health = DriveClient(url, "").healthInfo(timeoutMs = 700)
                        ?: return@Callable null
                    if (DiscoveryLogic.identityDecision(
                            health, settings.pinnedServerId
                        ) == DiscoveryLogic.IdentityDecision.ACCEPT
                    ) url else null
                }
            }
            pool.invokeAll(tasks, 12, TimeUnit.SECONDS)
                .mapNotNull { runCatching { it.get() }.getOrNull() }
        } catch (e: Exception) {
            emptyList()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun localIpv4Addresses(): List<String> {
        val result = linkedSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        address.hostAddress?.let { ip ->
                            if (ServerUrl.isPrivateHost(ip)) result += ip
                        }
                    }
                }
            }
        }
        return result.toList()
    }
}

package es.redmidrive.app

import android.os.Build
import es.redmidrive.app.settings.Settings

/**
 * Emparejamiento automático y serializado de este dispositivo.
 *
 * Se invoca tras descubrir el servidor con identidad fijada y verificar la
 * credencial de la sesión (token o maestra) contra /api/stats; nunca se
 * envía la maestra a un server_id distinto porque el descubrimiento ya
 * rechazó esa identidad antes de cualquier petición autenticada.
 *
 * Reglas (ver [PairingLogic]):
 * - Token verificado presente: se usa; si aún quedaba maestra guardada
 *   (cierre justo tras verificar), se borra.
 * - Token pendiente + maestra: se verifica el pendiente, sin duplicar.
 * - Maestra sin token: pair -> guardar pendiente cifrado -> verificar
 *   /api/devices/me (o /api/stats) con el token -> marcar verificado ->
 *   solo entonces borrar la maestra guardada.
 * - Fallo de red: se conservan maestra y pendiente para reintentar la
 *   verificación; la sesión sigue con la maestra, sin romper sync/galería.
 * - Token 401: se descarta y se conserva la maestra.
 *
 * Un único lock global serializa galería/sincronización/apertura: dos
 * resoluciones concurrentes no crean dos dispositivos.
 */
object PairingManager {

    private val lock = Any()

    class Outcome(
        /** Credencial que debe usar el cliente de esta sesión. */
        val credential: String,
        val kind: CredentialKind,
        /** Mensaje no secreto para estado/UI, o null si no hay novedad. */
        val message: String? = null
    ) {
        override fun toString(): String =
            "Outcome(kind=$kind, credential=<redactado>)"
    }

    /**
     * Garantiza el emparejamiento si procede y devuelve la credencial de
     * sesión. [sessionCredential]/[sessionKind] es la ya verificada por el
     * descubrimiento contra este [baseUrl] de identidad fijada.
     */
    fun ensurePaired(
        settings: Settings,
        baseUrl: String,
        sessionCredential: String,
        sessionKind: CredentialKind,
        onStatus: (String) -> Unit = {}
    ): Outcome = synchronized(lock) {
        val stored = settings.deviceCredential()
        val master = settings.masterPassphrase()

        // Ya emparejado (quizá por otra resolución concurrente): token manda.
        if (stored != null && stored.verified) {
            if (master != null) settings.clearMasterPassphrase()
            return@synchronized Outcome(
                stored.token, CredentialKind.DEVICE_TOKEN,
                if (sessionKind == CredentialKind.MASTER) {
                    "Dispositivo emparejado como «${stored.name}»."
                } else null
            )
        }

        // Sin maestra no se puede emparejar; la sesión sigue como estaba.
        if (master.isNullOrBlank()) {
            return@synchronized Outcome(sessionCredential, sessionKind)
        }

        val client = DriveClient(baseUrl, master)

        // Token pendiente de una sesión anterior: verificar, no duplicar.
        if (stored != null) {
            onStatus("Verificando el emparejamiento de este dispositivo…")
            return@synchronized when (verifyToken(client, stored)) {
                PairingLogic.VerifyOutcome.SUCCESS -> {
                    finishVerified(settings, stored)
                    Outcome(
                        stored.token, CredentialKind.DEVICE_TOKEN,
                        "Dispositivo emparejado como «${stored.name}»; " +
                            "la frase maestra ya no se guarda en el teléfono."
                    )
                }
                PairingLogic.VerifyOutcome.UNAUTHORIZED -> {
                    // Pendiente inválido/revocado: descartar y emparejar de
                    // nuevo en la misma sesión con la maestra ya verificada.
                    settings.clearDeviceCredential()
                    pairFresh(settings, client, master, onStatus)
                }
                PairingLogic.VerifyOutcome.TRANSIENT -> {
                    val message = "No se pudo verificar el emparejamiento; " +
                        "se reintentará al conectar. Esta sesión usa la frase maestra."
                    settings.pairingSummary = message
                    Outcome(master, CredentialKind.MASTER, message)
                }
            }
        }

        pairFresh(settings, client, master, onStatus)
    }

    /** Pair + guardar pendiente + verificar. Nunca lanza: degrada a maestra. */
    private fun pairFresh(
        settings: Settings,
        client: DriveClient,
        master: String,
        onStatus: (String) -> Unit
    ): Outcome {
        onStatus("Emparejando este dispositivo con el servidor…")
        val name = PairingLogic.sanitizeDeviceName(
            settings.preferredDeviceName.ifBlank {
                PairingLogic.defaultDeviceName(Build.MANUFACTURER, Build.MODEL)
            },
            "Android"
        )
        val result = try {
            client.pairDevice(name, master)
        } catch (e: DriveException) {
            // Red, servidor viejo (404) o maestra rechazada: se conserva la
            // maestra y la sesión sigue con ella; se reintentará al conectar.
            val message = "Emparejamiento no completado: " +
                PairingLogic.actionableError(e.httpCode, e.message, masterOperation = true) +
                " Esta sesión sigue con la frase maestra."
            settings.pairingSummary = message
            return Outcome(master, CredentialKind.MASTER, message)
        } catch (e: Exception) {
            val message = "Emparejamiento no completado (${e.message ?: "error"}). " +
                "Esta sesión sigue con la frase maestra."
            settings.pairingSummary = message
            return Outcome(master, CredentialKind.MASTER, message)
        }

        val pending = StoredDeviceCredential(
            token = result.token,
            deviceId = result.device.id,
            name = PairingLogic.sanitizeDeviceName(result.device.name, name),
            verified = false
        )
        // Pendiente cifrado ANTES de verificar: si la red o el proceso cae
        // aquí, la próxima sesión verifica este token en vez de duplicar.
        settings.saveDeviceCredential(pending)

        return when (verifyToken(client, pending)) {
            PairingLogic.VerifyOutcome.SUCCESS -> {
                finishVerified(settings, pending)
                Outcome(
                    pending.token, CredentialKind.DEVICE_TOKEN,
                    "Dispositivo emparejado como «${pending.name}»; " +
                        "la frase maestra ya no se guarda en el teléfono."
                )
            }
            PairingLogic.VerifyOutcome.UNAUTHORIZED -> {
                settings.clearDeviceCredential()
                val message = "El token recién creado fue rechazado (401); " +
                    "se ha descartado y se conserva la frase maestra para reintentar."
                settings.pairingSummary = message
                Outcome(master, CredentialKind.MASTER, message)
            }
            PairingLogic.VerifyOutcome.TRANSIENT -> {
                val message = "Dispositivo creado pero sin verificar por un " +
                    "fallo de conexión; se verificará al volver a conectar, " +
                    "sin crear un duplicado. Esta sesión usa la frase maestra."
                settings.pairingSummary = message
                Outcome(master, CredentialKind.MASTER, message)
            }
        }
    }

    /**
     * Verifica el token contra /api/devices/me; si el servidor no declara
     * el dispositivo ahí (o responde 403/404), cae a /api/stats con el
     * token. Un device_id distinto o revocado cuenta como 401.
     */
    private fun verifyToken(
        client: DriveClient,
        stored: StoredDeviceCredential
    ): PairingLogic.VerifyOutcome {
        try {
            val me = client.deviceMe(stored.token)
            val device = me.device
            return when {
                device == null -> verifyViaStats(client, stored)
                device.id != stored.deviceId || device.isRevoked ->
                    PairingLogic.VerifyOutcome.UNAUTHORIZED
                else -> PairingLogic.VerifyOutcome.SUCCESS
            }
        } catch (e: DriveException) {
            return when (e.httpCode) {
                401 -> PairingLogic.VerifyOutcome.UNAUTHORIZED
                403, 404 -> verifyViaStats(client, stored)
                else -> PairingLogic.VerifyOutcome.TRANSIENT
            }
        } catch (e: Exception) {
            return PairingLogic.VerifyOutcome.TRANSIENT
        }
    }

    private fun verifyViaStats(
        client: DriveClient,
        stored: StoredDeviceCredential
    ): PairingLogic.VerifyOutcome = try {
        client.withCredential(stored.token).stats()
        PairingLogic.VerifyOutcome.SUCCESS
    } catch (e: DriveException) {
        if (e.httpCode == 401) PairingLogic.VerifyOutcome.UNAUTHORIZED
        else PairingLogic.VerifyOutcome.TRANSIENT
    } catch (e: Exception) {
        PairingLogic.VerifyOutcome.TRANSIENT
    }

    /** Marca verificado (commit) y solo después borra la maestra guardada. */
    private fun finishVerified(settings: Settings, stored: StoredDeviceCredential) {
        settings.saveDeviceCredential(stored.copy(verified = true))
        settings.deviceRevoked = false
        settings.clearMasterPassphrase()
        settings.pairingSummary =
            "Dispositivo emparejado como «${stored.name}»."
    }

    /**
     * El token verificado recibió 401 en el servidor fijado correcto:
     * se descarta. Devuelve true si queda maestra para re-emparejar en la
     * misma sesión; si no, marca el estado «revocado/no emparejado».
     */
    fun onVerifiedTokenRejected(settings: Settings): Boolean = synchronized(lock) {
        val hasMaster = settings.hasMasterPassphrase()
        val transition = PairingLogic.afterVerifiedTokenRejected(hasMaster)
        if (transition.discardToken) settings.clearDeviceCredential()
        settings.deviceRevoked = transition.markRevoked
        settings.pairingSummary = if (hasMaster) {
            "El token anterior ya no era válido; se re-emparejará con la frase maestra."
        } else {
            "Dispositivo revocado o no emparejado. Introduce la frase " +
                "maestra en Ajustes → Seguridad para volver a emparejarlo."
        }
        hasMaster
    }
}

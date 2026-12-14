package es.redmidrive.app

import org.json.JSONObject
import java.time.Instant
import es.redmidrive.app.settings.Settings

/**
 * Modelos y lógica pura del emparejamiento de dispositivos (servidor 1.7.0).
 *
 * Sin Android ni red: parseo de respuestas, decisión de credencial normal,
 * máquina de estados del emparejamiento, nombre por defecto y mensajes de
 * error accionables. El token nunca aparece en toString ni en mensajes.
 */

/** Dispositivo emparejado tal como lo declara el servidor. */
data class DriveDevice(
    val id: String,
    val name: String,
    val scopes: List<String>,
    val createdAtSec: Long,
    val lastUsedAtSec: Long?,
    val revokedAtSec: Long?
) {
    val isRevoked: Boolean get() = revokedAtSec != null

    companion object {
        fun fromMap(map: Map<String, Any?>): DriveDevice = DriveDevice(
            id = map.idString("id"),
            name = map.text("name", "Dispositivo"),
            scopes = parseScopes(map["scopes"]),
            createdAtSec = map.epochSec("created_at") ?: 0L,
            lastUsedAtSec = map.epochSec("last_used_at"),
            revokedAtSec = map.epochSec("revoked_at")
        )

        fun fromJson(json: JSONObject): DriveDevice = fromMap(json.toMap())

        /**
         * Acepta el dispositivo directo o envuelto en {"device": {...}}.
         * Devuelve null si la respuesta no declara ningún dispositivo
         * (p. ej. /api/devices/me autenticado con la frase maestra).
         */
        fun fromEnvelopeMap(map: Map<String, Any?>): DriveDevice? {
            @Suppress("UNCHECKED_CAST")
            val nested = map["device"] as? Map<String, Any?>
            if (nested != null) return fromMap(nested)
            return if (map.idString("id").isNotEmpty()) fromMap(map) else null
        }

        fun fromEnvelopeJson(json: JSONObject): DriveDevice? =
            fromEnvelopeMap(json.toMap())

        /** Lista de `GET /api/devices` -> {"devices":[...]}. */
        fun listFromMap(map: Map<String, Any?>): List<DriveDevice> {
            val raw = map["devices"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(DriveDevice::fromMap)
            }.filter { it.id.isNotEmpty() }
        }

        fun listFromJson(json: JSONObject): List<DriveDevice> =
            listFromMap(json.toMap())

        private fun parseScopes(raw: Any?): List<String> = when (raw) {
            is List<*> -> raw.mapNotNull { (it as? String)?.trim() }
                .filter { it.isNotEmpty() }
            is String -> raw.split(',', ' ').map { it.trim() }
                .filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }
}

/**
 * Respuesta de `POST /api/devices/pair`: dispositivo + token en claro.
 * Es la única vez que el servidor muestra el token; se guarda cifrado y
 * jamás se loguea (toString redactado a propósito).
 */
class PairResult(val device: DriveDevice, val token: String) {
    override fun toString(): String =
        "PairResult(device=${device.id}, token=<redactado>)"

    companion object {
        fun fromMap(map: Map<String, Any?>): PairResult {
            val device = DriveDevice.fromEnvelopeMap(map)
                ?: throw DriveException(
                    0, "El servidor no declaró el dispositivo emparejado."
                )
            val token = map.text("token")
            if (device.id.isEmpty() || token.isBlank()) {
                throw DriveException(
                    0, "El servidor devolvió un emparejamiento incompleto."
                )
            }
            return PairResult(device, token)
        }

        fun fromJson(json: JSONObject): PairResult = fromMap(json.toMap())
    }
}

/** Respuesta de `GET /api/devices/me` (token de dispositivo o maestra). */
data class DeviceMe(
    val device: DriveDevice?,
    /** true si el servidor declara autenticación maestra; null si no lo dice. */
    val isMaster: Boolean?
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): DeviceMe {
            val auth = listOf("auth_type", "auth", "kind", "credential_type", "type")
                .firstNotNullOfOrNull { key ->
                    map.text(key).takeIf { it.isNotEmpty() }
                }?.lowercase()
            return DeviceMe(
                device = DriveDevice.fromEnvelopeMap(map),
                isMaster = when (auth) {
                    "master", "passphrase", "owner" -> true
                    "device", "token", "device_token" -> false
                    else -> null
                }
            )
        }

        fun fromJson(json: JSONObject): DeviceMe = fromMap(json.toMap())
    }
}

/**
 * Credencial de dispositivo persistida (cifrada con Keystore en Settings):
 * token + device_id + nombre + verificado, en un único registro.
 * [verified] solo es true tras comprobar el token contra el servidor;
 * un token pendiente nunca se usa como credencial normal.
 */
class StoredDeviceCredential(
    val token: String,
    val deviceId: String,
    val name: String,
    val verified: Boolean
) {
    override fun toString(): String =
        "StoredDeviceCredential(device=$deviceId, verified=$verified, token=<redactado>)"

    fun copy(
        token: String = this.token,
        deviceId: String = this.deviceId,
        name: String = this.name,
        verified: Boolean = this.verified
    ): StoredDeviceCredential = StoredDeviceCredential(token, deviceId, name, verified)

    /** Codificación pura (tab-separado, escapado) previa al cifrado. */
    fun encode(): String = listOf(
        token, deviceId, name, if (verified) "1" else "0"
    ).joinToString("\t") { escape(it) }

    companion object {
        fun decode(text: String): StoredDeviceCredential? {
            val fields = text.split("\t").map { unescape(it) }
            if (fields.size != 4) return null
            if (fields[0].isBlank() || fields[1].isBlank()) return null
            return StoredDeviceCredential(
                token = fields[0],
                deviceId = fields[1],
                name = fields[2],
                verified = fields[3] == "1"
            )
        }

        private fun escape(value: String): String = value
            .replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private fun unescape(value: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < value.length) {
                if (value[i] == '\\' && i + 1 < value.length) {
                    when (value[i + 1]) {
                        't' -> { out.append('\t'); i += 2 }
                        'n' -> { out.append('\n'); i += 2 }
                        '\\' -> { out.append('\\'); i += 2 }
                        else -> { out.append(value[i]); i++ }
                    }
                } else {
                    out.append(value[i]); i++
                }
            }
            return out.toString()
        }
    }
}

/** Qué credencial se usa para el uso normal del Drive. */
enum class CredentialKind { DEVICE_TOKEN, MASTER, NONE }

class NormalCredential(val value: String, val kind: CredentialKind) {
    override fun toString(): String = "NormalCredential(kind=$kind, value=<redactado>)"
}

/** Foto del estado de emparejamiento para decidir sin tocar red ni disco. */
data class PairingState(
    val hasVerifiedToken: Boolean,
    val hasPendingToken: Boolean,
    val hasMaster: Boolean,
    val revokedKnown: Boolean
)

enum class PairingAction {
    /** Ya emparejado: usar el token; si queda maestra guardada, borrarla. */
    ALREADY_PAIRED,

    /** Hay token pendiente de verificar y maestra: verificar, no duplicar. */
    VERIFY_PENDING,

    /** Hay maestra y ningún token: emparejar automáticamente. */
    PAIR_WITH_MASTER,

    /** Sin credenciales: pedir la frase maestra en Ajustes. */
    NEED_MASTER,

    /** Token revocado y sin maestra: pedir la frase para re-emparejar. */
    REVOKED_NEED_MASTER
}

object PairingLogic {

    /**
     * Credencial normal: token verificado si existe; si no, la frase
     * maestra (transición). Un token pendiente nunca cuenta como normal.
     */
    fun normalCredential(
        stored: StoredDeviceCredential?,
        master: String?
    ): NormalCredential? = when {
        stored != null && stored.verified && stored.token.isNotBlank() ->
            NormalCredential(stored.token, CredentialKind.DEVICE_TOKEN)
        !master.isNullOrBlank() -> NormalCredential(master, CredentialKind.MASTER)
        else -> null
    }

    fun state(
        stored: StoredDeviceCredential?,
        hasMaster: Boolean,
        revokedKnown: Boolean
    ): PairingState = PairingState(
        hasVerifiedToken = stored?.verified == true,
        hasPendingToken = stored != null && !stored.verified,
        hasMaster = hasMaster,
        revokedKnown = revokedKnown
    )

    fun nextAction(state: PairingState): PairingAction = when {
        state.hasVerifiedToken -> PairingAction.ALREADY_PAIRED
        state.hasPendingToken && state.hasMaster -> PairingAction.VERIFY_PENDING
        state.hasMaster -> PairingAction.PAIR_WITH_MASTER
        state.revokedKnown -> PairingAction.REVOKED_NEED_MASTER
        else -> PairingAction.NEED_MASTER
    }

    /** Resultado de verificar un token recién creado o pendiente. */
    enum class VerifyOutcome { SUCCESS, UNAUTHORIZED, TRANSIENT }

    data class Transition(
        val markVerified: Boolean,
        val discardToken: Boolean,
        val keepMaster: Boolean,
        val clearMaster: Boolean,
        val markRevoked: Boolean
    )

    /**
     * Tras verificar el token: éxito -> marcar verificado y borrar la
     * maestra guardada; 401 -> descartar token y conservar maestra;
     * fallo de red/servidor -> conservar ambos para reintentar la
     * verificación sin crear un duplicado.
     */
    fun afterTokenVerification(outcome: VerifyOutcome): Transition = when (outcome) {
        VerifyOutcome.SUCCESS -> Transition(
            markVerified = true, discardToken = false,
            keepMaster = false, clearMaster = true, markRevoked = false
        )
        VerifyOutcome.UNAUTHORIZED -> Transition(
            markVerified = false, discardToken = true,
            keepMaster = true, clearMaster = false, markRevoked = false
        )
        VerifyOutcome.TRANSIENT -> Transition(
            markVerified = false, discardToken = false,
            keepMaster = true, clearMaster = false, markRevoked = false
        )
    }

    /**
     * 401 con el token verificado en el servidor fijado correcto: el token
     * se descarta siempre. Con maestra guardada se re-empareja solo; sin
     * ella el estado es «dispositivo revocado/no emparejado».
     */
    fun afterVerifiedTokenRejected(hasMaster: Boolean): Transition = Transition(
        markVerified = false, discardToken = true,
        keepMaster = hasMaster, clearMaster = false,
        markRevoked = !hasMaster
    )

    /** Texto de estado para Ajustes → Seguridad. */
    fun statusText(state: PairingState, deviceName: String): String = when {
        state.hasVerifiedToken ->
            "Este dispositivo está emparejado como «${deviceName.ifBlank { "Android" }}». " +
                "Usa su propio token revocable; la frase maestra no se guarda en el teléfono."
        state.hasPendingToken && state.hasMaster ->
            "Emparejamiento pendiente de verificar. Se reintentará al conectar " +
                "con el servidor; mientras tanto se usa la frase maestra guardada."
        state.hasMaster ->
            "Aún sin emparejar. Al conectar con el servidor se emparejará " +
                "automáticamente y la frase maestra dejará de guardarse."
        state.revokedKnown ->
            "Dispositivo revocado o no emparejado. Introduce la frase maestra " +
                "para volver a emparejar este teléfono."
        else ->
            "Sin emparejar. Introduce la frase maestra una sola vez para " +
                "emparejar este teléfono automáticamente."
    }

    /**
     * Nombre por defecto derivado de Build.MANUFACTURER/MODEL, p. ej.
     * ("Marca", "Modelo X") -> "Marca Modelo X"; si el modelo ya incluye
     * el fabricante no se duplica. Editable después en Ajustes.
     */
    fun defaultDeviceName(manufacturer: String?, model: String?): String {
        val maker = cleanNamePart(manufacturer)
        val deviceModel = cleanNamePart(model)
        val combined = when {
            maker.isEmpty() && deviceModel.isEmpty() -> "Android"
            maker.isEmpty() -> deviceModel
            deviceModel.isEmpty() -> maker
            deviceModel.lowercase().startsWith(maker.lowercase()) -> deviceModel
            else -> "$maker $deviceModel"
        }
        return sanitizeDeviceName(combined, "Android")
    }

    private fun cleanNamePart(raw: String?): String = raw.orEmpty()
        .filter { !it.isISOControl() }
        .replace(Regex("\\s+"), " ")
        .trim()
        .takeIf { !it.equals("unknown", ignoreCase = true) }
        ?: ""

    /** Nombre válido para el servidor: sin controles, acotado, nunca vacío. */
    fun sanitizeDeviceName(raw: String?, fallback: String): String {
        val clean = raw.orEmpty()
            .filter { !it.isISOControl() }
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_NAME_LENGTH)
            .trim()
        return clean.ifEmpty { fallback }
    }

    const val MAX_NAME_LENGTH = 64

    /**
     * Error accionable para operaciones de dispositivos. [masterOperation]
     * distingue «frase maestra rechazada» de «token revocado» en un 401.
     */
    fun actionableError(
        httpCode: Int,
        serverMessage: String? = null,
        masterOperation: Boolean = false
    ): String = when (httpCode) {
        0 -> "Sin conexión con el servidor. Comprueba la Wi-Fi de casa y " +
            "que el servidor está encendido; se reintentará sin perder el estado."
        401 -> if (masterOperation) {
            "La frase maestra no es válida (401). Revisa que sea la misma " +
                "que usas en la web del Drive."
        } else {
            "Este dispositivo ya no está autorizado (401): puede haber sido " +
                "revocado. Vuelve a emparejarlo con la frase maestra en Ajustes."
        }
        403 -> "Esta operación necesita la frase maestra (403): un token de " +
            "dispositivo no puede gestionar otros dispositivos."
        404 -> "El servidor NestStore aún no soporta dispositivos (404). " +
            "Actualiza el servidor a la v1.7.0; mientras tanto se sigue " +
            "con la frase maestra."
        409 -> serverMessage?.takeIf { it.isNotBlank() }
            ?: "Conflicto en el servidor (409). Actualiza la lista y reinténtalo."
        else -> "El servidor respondió $httpCode" +
            (serverMessage?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".") +
            " Reinténtalo; si persiste, revisa el servidor."
    }
}

private fun Map<String, Any?>.text(key: String, fallback: String = ""): String =
    (this[key] as? String)?.takeIf { it.isNotEmpty() } ?: fallback

private fun Map<String, Any?>.idString(key: String): String = when (val raw = this[key]) {
    is String -> raw
    is Number -> raw.toLong().toString()
    else -> ""
}

/** Epoch en segundos desde número, cadena numérica o ISO-8601; null si ausente. */
private fun Map<String, Any?>.epochSec(key: String): Long? = when (val raw = this[key]) {
    is Number -> raw.toLong().takeIf { it > 0 }
    is String -> raw.toLongOrNull()?.takeIf { it > 0 }
        ?: runCatching { Instant.parse(raw).epochSecond }.getOrNull()
            ?.takeIf { it > 0 }
    else -> null
}

package es.redmidrive.app

import java.net.URLDecoder

/**
 * Asistente de instalación cliente (fase 3, bloque 2): lógica pura.
 *
 * El QR/texto de emparejamiento identifica al servidor (URL +
 * server_id) pero NUNCA lleva la frase maestra: si un texto pegado
 * trae un parámetro con pinta de secreto se rechaza entero, para que
 * nadie «comparta» acceso permanente con una foto del QR.
 */
object SetupLogic {

    data class PairingLink(
        val serverId: String,
        val url: String,
        val version: String,
        val profile: String,
        val legacyScheme: Boolean
    )

    sealed interface ParseResult {
        data class Ok(val link: PairingLink) : ParseResult
        data class Error(val message: String) : ParseResult
    }

    private val SECRET_HINTS = listOf(
        "token", "secret", "password", "passphrase", "clave",
        "credential", "api_key", "apikey"
    )

    /** Acepta neststore://pair?... y el alias legacy redmidrive://. */
    fun parsePairingText(raw: String): ParseResult {
        val text = raw.trim()
        val scheme = Brand.ACCEPTED_PAIRING_SCHEMES.firstOrNull {
            text.startsWith("$it://pair", ignoreCase = true)
        } ?: return ParseResult.Error(
            "No es un texto de emparejamiento NestStore " +
                "(debe empezar por neststore://pair).")
        val query = text.substringAfter('?', "")
        if (query.isBlank()) {
            return ParseResult.Error("Texto de emparejamiento vacío.")
        }
        val params = linkedMapOf<String, String>()
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=').trim().lowercase()
            val value = runCatching {
                URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            }.getOrDefault("")
            if (SECRET_HINTS.any { key.contains(it) }) {
                return ParseResult.Error(
                    "Ese texto contiene un secreto («$key»): el QR de " +
                        "NestStore nunca lleva la frase. No lo uses ni " +
                        "lo compartas; genera uno nuevo en /setup.")
            }
            if (key.isNotEmpty()) params[key] = value
        }
        val serverId = params["server_id"].orEmpty().trim()
        val url = params["url"].orEmpty().trim().trimEnd('/')
        if (serverId.isBlank() || url.isBlank()) {
            return ParseResult.Error(
                "Faltan server_id o url en el texto de emparejamiento.")
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ParseResult.Error("La URL del servidor no es válida.")
        }
        return ParseResult.Ok(
            PairingLink(
                serverId = serverId, url = url,
                version = params["version"].orEmpty(),
                profile = params["profile"].orEmpty(),
                legacyScheme = scheme == Brand.LEGACY_PAIRING_SCHEME
            )
        )
    }

    /** Pasos del asistente cliente, en orden, con estado derivado. */
    enum class Step(val title: String) {
        WELCOME("Bienvenido a NestStore"),
        SERVER("Encuentra tu servidor"),
        PAIR("Empareja este teléfono"),
        PERMISSIONS("Permisos"),
        FOLDERS("Carpetas y primera sincronización"),
        DONE("Listo")
    }

    data class State(
        val hasCredential: Boolean,
        val hasPinnedServer: Boolean,
        val hasPhotoPermission: Boolean,
        val wizardDone: Boolean
    ) {
        /** Primera vez: sin credencial y asistente no completado. */
        val shouldAutoShow: Boolean get() = !hasCredential && !wizardDone

        val firstIncompleteStep: Step get() = when {
            !hasPinnedServer && !hasCredential -> Step.SERVER
            !hasCredential -> Step.PAIR
            !hasPhotoPermission -> Step.PERMISSIONS
            else -> Step.FOLDERS
        }
    }

    fun stepBody(step: Step): String = when (step) {
        Step.WELCOME ->
            "NestStore convierte un móvil antiguo en tu servidor " +
                "doméstico: tus fotos viven en casa, en tu Wi-Fi, sin " +
                "cuentas ni nube. Este asistente deja este teléfono " +
                "emparejado y sincronizando solo las fotos nuevas."
        Step.SERVER ->
            "Con el móvil servidor encendido y en la misma Wi-Fi, la " +
                "app lo descubre sola (mDNS, broadcast y escaneo LAN). " +
                "Si tienes el texto/QR de emparejamiento de su página " +
                "/setup, pégalo aquí: identifica al servidor, pero no " +
                "lleva la frase maestra."
        Step.PAIR ->
            "Introduce la frase maestra una sola vez: se crea un " +
                "token propio de este teléfono, revocable, y la frase " +
                "deja de guardarse. Sin frase no hay emparejamiento."
        Step.PERMISSIONS ->
            "La subida automática necesita acceso a tus fotos. Las " +
                "notificaciones avisan del progreso y de copias listas. " +
                "Puedes concederlos ahora o luego en Ajustes."
        Step.FOLDERS ->
            "Por defecto solo suben las fotos nuevas desde ahora; el " +
                "histórico y las carpetas se eligen en Ajustes → " +
                "Filtros de subida, con previsualización por tamaño. " +
                "Los originales nunca se borran del teléfono."
        Step.DONE ->
            "Ya puedes sincronizar. Recuerda: subido a NestStore no " +
                "es copia externa; prepara la segunda copia en la " +
                "pestaña Copias cuando puedas."
    }
}

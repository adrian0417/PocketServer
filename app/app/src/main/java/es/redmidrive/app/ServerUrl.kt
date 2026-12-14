package es.redmidrive.app

import java.net.URI

/**
 * Validación de la URL del servidor.
 *
 * El servidor NestStore habla HTTP plano: solo debe alcanzarse por la LAN
 * doméstica, sin Tailscale en este teléfono y sin abrir puertos en el
 * router. Por eso `http://` solo se acepta hacia loopback, IPs privadas
 * RFC1918, link-local o nombres `.local` / sin dominio (LAN). Cualquier otro
 * destino exige `https://`. Nunca se aceptan credenciales, query ni fragmento
 * en la URL: la frase de paso viaja solo en la cabecera Authorization.
 */
object ServerUrl {

    const val DEFAULT = "http://192.168.1.84:8080"

    sealed class Result {
        data class Ok(val normalized: String) : Result()
        data class Error(val message: String) : Result()
    }

    fun validate(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.Error("Escribe la URL del servidor.")
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return Result.Error("La URL no es válida.")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.Error("La URL debe empezar por http:// o https://.")
        }
        if (uri.userInfo != null) {
            return Result.Error("La URL no debe contener usuario ni contraseña.")
        }
        if (uri.query != null || uri.fragment != null) {
            return Result.Error("La URL no debe contener parámetros ni fragmento.")
        }
        val host = uri.host?.lowercase()
            ?: return Result.Error("La URL no contiene un servidor válido.")
        val path = uri.path ?: ""
        if (path.isNotEmpty() && path != "/") {
            return Result.Error("Escribe solo la base del servidor, sin rutas (ej.: $DEFAULT).")
        }
        if (scheme == "http" && !isPrivateHost(host)) {
            return Result.Error(
                "HTTP sin cifrar solo se permite hacia la LAN doméstica " +
                    "(IP privada o nombre .local). " +
                    "Para un servidor público usa https:// y no abras puertos en el router."
            )
        }
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val hostPart = if (host.contains(':')) "[$host]" else host
        return Result.Ok("$scheme://$hostPart$portPart")
    }

    fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h.endsWith(".local")) return true
        if (!h.contains('.') && !h.contains(':')) return true // nombre LAN sin dominio
        if (h.contains(':')) {
            // IPv6: loopback, link-local fe80::/10 y ULA fc00::/7.
            return h == "::1" || h.startsWith("fe8") || h.startsWith("fe9") ||
                h.startsWith("fea") || h.startsWith("feb") ||
                h.startsWith("fc") || h.startsWith("fd")
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 127 || // loopback
            a == 10 || // RFC1918
            (a == 172 && b in 16..31) || // RFC1918
            (a == 192 && b == 168) || // RFC1918
            (a == 169 && b == 254) // link-local
    }
}

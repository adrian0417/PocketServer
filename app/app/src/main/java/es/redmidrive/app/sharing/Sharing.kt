package es.redmidrive.app.sharing

import org.json.JSONObject
import java.net.URI
import es.redmidrive.app.ServerUrl
import es.redmidrive.app.toMap

/**
 * Compartir temporal solo LAN (servidor 1.12.0): modelos y lógica pura.
 *
 * El token del enlace solo llega en la respuesta de creación; la lista
 * de compartidos nunca lo trae (el servidor guarda solo su SHA-256).
 * La URL se construye sobre la dirección LAN descubierta y verificada
 * del cliente ya emparejado, nunca sobre Tailscale ni una URL pública.
 */
enum class ShareTargetType(val wire: String, val label: String) {
    FILE("file", "Archivo"),
    FOLDER("folder", "Carpeta"),
    ALBUM("album", "Álbum");

    companion object {
        fun fromWire(value: String?): ShareTargetType =
            values().firstOrNull { it.wire == value } ?: FILE
    }
}

data class TemporaryShare(
    val id: String,
    val targetType: ShareTargetType,
    val targetId: String,
    val targetName: String,
    val targetExists: Boolean,
    val status: String,
    val createdAtSec: Long,
    val expiresAtSec: Long,
    val maxDownloads: Long?,
    val downloadCount: Long,
    val downloadsRemaining: Long?,
    val revokedAtSec: Long?,
    val fileCount: Long?,
    val totalSize: Long?
) {
    val isActive: Boolean get() = status == "active"

    companion object {
        fun fromMap(map: Map<String, Any?>): TemporaryShare {
            fun long(key: String): Long =
                (map[key] as? Number)?.toLong() ?: 0
            fun nullableLong(key: String): Long? =
                (map[key] as? Number)?.toLong()
            return TemporaryShare(
                id = map["id"] as? String ?: "",
                targetType = ShareTargetType.fromWire(
                    map["target_type"] as? String),
                targetId = map["target_id"] as? String ?: "",
                targetName = map["target_name"] as? String ?: "",
                targetExists = map["target_exists"] as? Boolean ?: true,
                status = map["status"] as? String ?: "active",
                createdAtSec = long("created_at"),
                expiresAtSec = long("expires_at"),
                maxDownloads = nullableLong("max_downloads"),
                downloadCount = long("download_count"),
                downloadsRemaining = nullableLong("downloads_remaining"),
                revokedAtSec = nullableLong("revoked_at"),
                fileCount = nullableLong("file_count"),
                totalSize = nullableLong("total_size")
            )
        }

        fun fromJson(json: JSONObject): TemporaryShare =
            fromMap(json.toMap())

        fun listFromJson(json: JSONObject): List<TemporaryShare> {
            val raw = json.toMap()["shares"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(::fromMap)
                    ?.takeIf { it.id.isNotEmpty() }
            }
        }

        fun fromEnvelopeJson(json: JSONObject): TemporaryShare {
            @Suppress("UNCHECKED_CAST")
            val nested = json.toMap()["share"] as? Map<String, Any?>
            return fromMap(nested ?: json.toMap())
        }
    }
}

/** Enlace recién creado: único momento con token/ruta en claro. */
data class CreatedShare(
    val share: TemporaryShare,
    val path: String
) {
    companion object {
        fun fromJson(json: JSONObject): CreatedShare {
            val share = TemporaryShare.fromEnvelopeJson(json)
            @Suppress("UNCHECKED_CAST")
            val nested = json.toMap()["share"] as? Map<String, Any?>
            val path = nested?.get("path") as? String ?: ""
            return CreatedShare(share, path)
        }
    }
}

object ShareLogic {
    /** Caducidades cerradas que acepta el servidor. */
    val EXPIRY_OPTIONS = listOf(
        900L to "15 minutos",
        3600L to "1 hora",
        86400L to "24 horas"
    )

    /** Límite de descargas: null = sin límite hasta caducar. */
    val DOWNLOAD_LIMIT_OPTIONS = listOf<Long?>(
        null, 1L, 3L, 5L, 10L
    )

    fun downloadLimitLabel(limit: Long?): String = when (limit) {
        null -> "Sin límite"
        1L -> "1 descarga"
        else -> "$limit descargas"
    }

    fun payload(
        targetType: ShareTargetType,
        targetId: String,
        expiresInSeconds: Long,
        maxDownloads: Long?
    ): Map<String, Any?> {
        require(EXPIRY_OPTIONS.any { it.first == expiresInSeconds }) {
            "Caducidad no válida"
        }
        require(maxDownloads == null || maxDownloads in 1..100) {
            "Límite de descargas no válido"
        }
        return mapOf(
            "target_type" to targetType.wire,
            "target_id" to targetId,
            "expires_in_seconds" to expiresInSeconds,
            "max_downloads" to maxDownloads
        )
    }

    private val SHARE_PATH =
        Regex("^/s/[A-Za-z0-9_-]{43,64}$")

    /**
     * URL compartible sobre la base LAN verificada. Rechaza loopback,
     * Tailscale/CGNAT (100.64/10), IPs públicas y https: el enlace es
     * solo para la misma Wi-Fi y no debe abrirse el router.
     */
    fun shareUrl(baseUrl: String, path: String): String? {
        if (!SHARE_PATH.matches(path)) return null
        val normalized = when (val result = ServerUrl.validate(baseUrl)) {
            is ServerUrl.Result.Ok -> result.normalized
            is ServerUrl.Result.Error -> return null
        }
        val uri = try {
            URI(normalized)
        } catch (e: Exception) {
            return null
        }
        if (uri.scheme?.lowercase() != "http") return null
        val host = uri.host?.lowercase() ?: return null
        if (host == "localhost" || host == "::1" || host.startsWith("127.")) {
            return null
        }
        if (!isLanHost(host)) return null
        return normalized + path
    }

    fun isLanHost(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h.endsWith(".local")) return true
        if (!h.contains('.') && !h.contains(':')) return true
        if (h.contains(':')) {
            // ULA fc00::/7 (link-local fe80::/10 necesita zone id: no).
            return h.startsWith("fc") || h.startsWith("fd")
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    fun statusLabel(status: String): String = when (status) {
        "active" -> "Activo"
        "expired" -> "Caducado"
        "revoked" -> "Revocado"
        "exhausted" -> "Descargas agotadas"
        "target_missing" -> "Objetivo borrado"
        else -> status
    }

    /** «caduca en 14 min» / «caducó» según el reloj del teléfono. */
    fun expiryText(share: TemporaryShare, nowSec: Long): String {
        val remaining = share.expiresAtSec - nowSec
        if (remaining <= 0) return "caducado"
        return when {
            remaining >= 3600 -> {
                val hours = remaining / 3600
                if (hours == 1L) "caduca en 1 h" else "caduca en $hours h"
            }
            remaining >= 60 -> "caduca en ${remaining / 60} min"
            else -> "caduca en menos de 1 min"
        }
    }

    fun downloadsText(share: TemporaryShare): String {
        val max = share.maxDownloads ?: return "${share.downloadCount} descarga(s)"
        return "${share.downloadCount}/$max descargas"
    }
}

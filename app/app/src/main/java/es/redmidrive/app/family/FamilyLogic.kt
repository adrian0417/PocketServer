package es.redmidrive.app.family

/**
 * Familia y permisos (v1.44.0, servidor 1.31.0): lógica pura.
 *
 * Usuarios con espacios personales/familiares, álbum compartido,
 * permisos por carpeta/álbum/servicio, invitaciones QR de un solo
 * uso, revocación por usuario/dispositivo, auditoría y cuotas.
 * Fuera de casa: VPN propia (Tailscale/WireGuard) sin abrir el
 * router; no hay relay público y la UI lo dice tal cual.
 */
data class FamilyUser(
    val id: String,
    val name: String,
    val role: String,
    val quotaBytes: Long?,
    val usedBytes: Long,
    val files: Long,
    val disabled: Boolean,
    val activeDevices: Int
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): FamilyUser = FamilyUser(
            id = map["id"] as? String ?: "",
            name = map["name"] as? String ?: "",
            role = map["role"] as? String ?: "member",
            quotaBytes = (map["quota_bytes"] as? Number)?.toLong(),
            usedBytes = (map["quota_used_bytes"] as? Number)?.toLong()
                ?: 0,
            files = (map["files"] as? Number)?.toLong() ?: 0,
            disabled = map["disabled"] as? Boolean ?: false,
            activeDevices =
                (map["active_devices"] as? Number)?.toInt() ?: 0
        )
    }
}

data class FamilySpace(
    val id: String,
    val kind: String,
    val name: String,
    val myPermission: String?,
    val files: Long,
    val members: List<String>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): FamilySpace {
            @Suppress("UNCHECKED_CAST")
            val members = (map["members"] as? List<*>)
                ?.filterIsInstance<Map<String, Any?>>()
                ?.map {
                    "${it["name"] as? String ?: "?"} " +
                        "(${FamilyLogic.permissionLabel(
                            it["permission"] as? String)})"
                } ?: emptyList()
            return FamilySpace(
                id = map["id"] as? String ?: "",
                kind = map["kind"] as? String ?: "family",
                name = map["name"] as? String ?: "",
                myPermission = map["my_permission"] as? String,
                files = (map["files"] as? Number)?.toLong() ?: 0,
                members = members
            )
        }
    }
}

data class FamilyOverview(
    val isAdmin: Boolean,
    val myName: String,
    val myRole: String,
    val users: List<FamilyUser>,
    val spaces: List<FamilySpace>,
    val services: List<Pair<String, String>>,
    val remoteMode: String,
    val remoteEndpoint: String,
    val relayAvailable: Boolean,
    val auditEvents: List<String>,
    val catalogFolders: List<Pair<String, String>>,
    val catalogAlbums: List<Pair<String, String>>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): FamilyOverview {
            @Suppress("UNCHECKED_CAST")
            val principal = map["principal"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val remote = map["remote"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val catalog = map["catalog"] as? Map<String, Any?>
                ?: emptyMap()
            fun pairs(key: String): List<Pair<String, String>> {
                @Suppress("UNCHECKED_CAST")
                return (catalog[key] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map {
                        (it["id"] as? String ?: "") to
                            (it["name"] as? String ?: "")
                    }?.filter { it.first.isNotEmpty() } ?: emptyList()
            }
            @Suppress("UNCHECKED_CAST")
            val users = (map["users"] as? List<*>)
                ?.filterIsInstance<Map<String, Any?>>()
                ?.map { FamilyUser.fromMap(it) }
                ?: listOfNotNull(
                    (map["user"] as? Map<String, Any?>)
                        ?.let { FamilyUser.fromMap(it) })
            @Suppress("UNCHECKED_CAST")
            return FamilyOverview(
                isAdmin = map["admin"] as? Boolean
                    ?: (principal["is_admin"] as? Boolean ?: false),
                myName = principal["name"] as? String ?: "",
                myRole = principal["role"] as? String ?: "member",
                users = users,
                spaces = (map["spaces"] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map { FamilySpace.fromMap(it) } ?: emptyList(),
                services = (map["services"] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map {
                        (it["id"] as? String ?: "") to
                            (it["permission"] as? String ?: "none")
                    } ?: emptyList(),
                remoteMode = remote["mode"] as? String ?: "off",
                remoteEndpoint =
                    remote["endpoint_label"] as? String ?: "",
                relayAvailable =
                    remote["relay_available"] as? Boolean ?: false,
                auditEvents = (map["audit"] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map { it["event"] as? String ?: "" }
                    ?.filter { it.isNotEmpty() } ?: emptyList(),
                catalogFolders = pairs("folders"),
                catalogAlbums = pairs("albums")
            )
        }
    }
}

object FamilyLogic {
    val permissions = listOf("view", "upload", "edit", "admin", "none")
    val remoteModes = listOf("off", "tailscale", "wireguard")

    fun permissionLabel(permission: String?): String = when (permission) {
        "view" -> "ver"
        "upload" -> "subir"
        "edit" -> "editar"
        "admin" -> "admin"
        "none", null -> "sin acceso"
        else -> permission
    }

    fun remoteLabel(mode: String): String = when (mode) {
        "tailscale" -> "Tailscale propio"
        "wireguard" -> "WireGuard propio"
        "relay" -> "Relay (no disponible)"
        else -> "Solo en casa (LAN)"
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
        bytes >= 1_000 -> "%.1f KB".format(bytes / 1e3)
        else -> "$bytes B"
    }

    fun userSummary(user: FamilyUser): String {
        val quota = user.quotaBytes?.let {
            " · ${formatBytes(user.usedBytes)} de ${formatBytes(it)}"
        } ?: " · ${formatBytes(user.usedBytes)} (sin cuota)"
        val state = if (user.disabled) " · DESHABILITADO" else ""
        return "${user.name} · ${user.role} · ${user.files} archivos" +
            quota + " · ${user.activeDevices} dispositivo(s)" + state
    }

    fun summary(overview: FamilyOverview): String =
        "Eres ${overview.myName} (${overview.myRole}) · " +
            "${overview.users.size} usuario(s) · " +
            "${overview.spaces.size} espacio(s) · fuera de casa: " +
            remoteLabel(overview.remoteMode) +
            if (overview.remoteEndpoint.isNotEmpty()) {
                " (${overview.remoteEndpoint})"
            } else {
                ""
            }

    /** Siguiente valor al tocar un selector cíclico. */
    fun next(current: String, options: List<String>): String {
        val index = options.indexOf(current)
        return options[(index + 1).mod(options.size)]
    }

    /** neststore://invite?url=..&code=.. -> (url, code). */
    fun parseInvite(text: String): Pair<String, String>? {
        val clean = text.trim()
        if (!clean.startsWith("neststore://invite") &&
            !clean.startsWith("redmidrive://invite")) {
            return null
        }
        val query = clean.substringAfter('?', "")
        val params = query.split('&').mapNotNull { pair ->
            val key = pair.substringBefore('=')
            val value = runCatching {
                java.net.URLDecoder.decode(
                    pair.substringAfter('=', ""), "UTF-8")
            }.getOrDefault("")
            if (key.isEmpty()) null else key to value
        }.toMap()
        val url = params["url"].orEmpty().trimEnd('/')
        val code = params["code"].orEmpty()
        if (url.isEmpty() || code.isEmpty()) return null
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null
        }
        return url to code
    }

    fun parseQuotaGb(text: String): Long? {
        val clean = text.trim().replace(",", ".")
        if (clean.isEmpty()) return null
        val gb = clean.toDoubleOrNull() ?: return null
        if (gb <= 0) return null
        return (gb * 1_000_000_000).toLong()
    }
}

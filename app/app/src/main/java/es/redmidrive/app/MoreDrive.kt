package es.redmidrive.app
import es.redmidrive.app.sharing.TemporaryShare

/**
 * Más Drive (v1.19.0 / servidor 1.14.0): lógica pura de Inicio,
 * búsqueda avanzada, ordenación, vista lista/cuadrícula, actividad y
 * detalles ricos. Sin Android: todo se prueba en unit tests.
 */

/** Ordenación de archivos donde encaja (álbum conserva su orden). */
enum class FileSort(val wire: String, val label: String) {
    TAKEN_DESC("taken:desc", "Fecha original, reciente primero"),
    TAKEN_ASC("taken:asc", "Fecha original, antigua primero"),
    UPLOADED_DESC("uploaded:desc", "Subida, reciente primero"),
    UPLOADED_ASC("uploaded:asc", "Subida, antigua primero"),
    NAME_ASC("name:asc", "Nombre A–Z"),
    NAME_DESC("name:desc", "Nombre Z–A"),
    SIZE_DESC("size:desc", "Tamaño, mayor primero"),
    SIZE_ASC("size:asc", "Tamaño, menor primero");

    val sort: String get() = wire.substringBefore(':')
    val direction: String get() = wire.substringAfter(':')

    companion object {
        fun decode(value: String?): FileSort =
            entries.firstOrNull { it.wire == value } ?: TAKEN_DESC
    }
}

enum class GalleryLayout(val wire: String, val label: String) {
    GRID("grid", "Cuadrícula"),
    LIST("list", "Lista");

    companion object {
        fun decode(value: String?): GalleryLayout =
            entries.firstOrNull { it.wire == value } ?: GRID
    }
}

/** Filtros avanzados comprensibles; null = sin filtrar. */
data class AdvancedSearch(
    val type: String? = null, // image|video|audio|document|other
    val favorite: Boolean? = null,
    val folderId: String? = null, // "root" o id
    val folderLabel: String = "",
    val albumId: String? = null,
    val albumLabel: String = "",
    val takenFromSec: Long? = null,
    val takenToSec: Long? = null,
    val uploadedFromSec: Long? = null,
    val uploadedToSec: Long? = null,
    val minSizeBytes: Long? = null,
    val maxSizeBytes: Long? = null,
    val tag: String? = null
) {
    val activeCount: Int
        get() = listOf(
            type, favorite, folderId, albumId, takenFromSec,
            takenToSec, uploadedFromSec, uploadedToSec, minSizeBytes,
            maxSizeBytes, tag
        ).count { it != null }

    val isActive: Boolean get() = activeCount > 0

    fun queryParams(
        query: String,
        sort: FileSort,
        trashed: Boolean = false,
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE
    ): Map<String, String> {
        val params = linkedMapOf<String, String>()
        params["limit"] = limit.coerceIn(1, 200).toString()
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        if (query.isNotBlank()) params["q"] = query.trim()
        params["sort"] = sort.sort
        params["direction"] = sort.direction
        if (trashed) params["trashed"] = "true"
        type?.let { params["type"] = it }
        favorite?.let { params["favorite"] = it.toString() }
        folderId?.let { params["folder_id"] = it }
        albumId?.let { params["album_id"] = it }
        takenFromSec?.let { params["taken_from"] = it.toString() }
        takenToSec?.let { params["taken_to"] = it.toString() }
        uploadedFromSec?.let { params["uploaded_from"] = it.toString() }
        uploadedToSec?.let { params["uploaded_to"] = it.toString() }
        minSizeBytes?.let { params["min_size"] = it.toString() }
        maxSizeBytes?.let { params["max_size"] = it.toString() }
        tag?.takeIf { it.isNotBlank() }?.let { params["tag"] = it }
        return params
    }

    /** Resumen legible para la barra de filtros. */
    fun summary(): String {
        val parts = mutableListOf<String>()
        type?.let {
            parts += if (it == "motion") {
                es.redmidrive.app.i18n.I18n.t("motion.filter")
            } else {
                TYPE_LABELS[it] ?: it
            }
        }
        favorite?.let {
            parts += if (it) "Solo favoritos" else "Sin favoritos"
        }
        if (folderId != null) {
            parts += "Carpeta: " + folderLabel.ifBlank {
                if (folderId == "root") "Raíz" else folderId
            }
        }
        if (albumId != null) {
            parts += "Álbum: " + albumLabel.ifBlank { albumId }
        }
        if (takenFromSec != null || takenToSec != null) {
            parts += "Fecha original filtrada"
        }
        if (uploadedFromSec != null || uploadedToSec != null) {
            parts += "Fecha de subida filtrada"
        }
        if (minSizeBytes != null || maxSizeBytes != null) {
            parts += "Tamaño filtrado"
        }
        tag?.takeIf { it.isNotBlank() }?.let {
            parts += "Etiqueta: $it"
        }
        return parts.joinToString(" · ")
    }

    companion object {
        val TYPE_LABELS = linkedMapOf(
            "image" to "Imágenes",
            "video" to "Vídeos",
            "audio" to "Audio",
            "document" to "Documentos",
            "other" to "Otros",
            "motion" to "Fotos en movimiento"
        )
        /** Rangos de tamaño ofrecidos (bytes), comprensibles. */
        val SIZE_RANGES: List<Pair<String, Pair<Long?, Long?>>> = listOf(
            "Cualquier tamaño" to (null to null),
            "Menos de 1 MB" to (null to 1_000_000L),
            "1–10 MB" to (1_000_000L to 10_000_000L),
            "10–100 MB" to (10_000_000L to 100_000_000L),
            "Más de 100 MB" to (100_000_000L to null)
        )
        /** Rangos de fecha relativos (días hacia atrás). */
        val DATE_RANGES: List<Pair<String, Long?>> = listOf(
            "Cualquier fecha" to null,
            "Últimos 7 días" to 7L,
            "Últimos 30 días" to 30L,
            "Últimos 12 meses" to 365L
        )

        fun sinceSec(days: Long?, nowSec: Long): Long? =
            days?.let { (nowSec - it * 86_400L).coerceAtLeast(0) }
    }
}

/** Evento de actividad del servidor 1.14.0. */
data class ActivityItem(
    val id: Long,
    val event: String,
    val targetType: String?,
    val targetId: String?,
    val targetName: String?,
    val itemCount: Long?,
    val createdAtSec: Long
) {
    val label: String get() = ActivityLogic.label(this)

    companion object {
        fun fromMap(map: Map<String, Any?>): ActivityItem = ActivityItem(
            id = map.long("id"),
            event = map.string("event"),
            targetType = map.nullableString("target_type"),
            targetId = map.nullableString("target_id"),
            targetName = map.nullableString("target_name"),
            itemCount = map.nullableLong("item_count"),
            createdAtSec = map.long("created_at")
        )

        fun listFromMap(map: Map<String, Any?>): List<ActivityItem> {
            val raw = map["activity"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(ActivityItem::fromMap)
            }
        }
    }
}

data class ActivityPage(
    val items: List<ActivityItem>,
    val nextCursor: String?
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): ActivityPage = ActivityPage(
            ActivityItem.listFromMap(map),
            map.nullableString("next_cursor")
        )
    }
}

object ActivityLogic {
    private val VERBS = mapOf(
        "upload" to "Subido",
        "trash" to "Enviado a la papelera",
        "restore" to "Restaurado",
        "purge" to "Borrado definitivamente",
        "favorite" to "Marcado favorito",
        "unfavorite" to "Quitado de favoritos",
        "rename" to "Renombrado",
        "move" to "Movido de carpeta",
        "album_create" to "Álbum creado",
        "album_update" to "Álbum actualizado",
        "album_delete" to "Álbum borrado",
        "album_add" to "Añadido a álbum",
        "album_remove" to "Quitado del álbum",
        "share_create" to "Enlace temporal creado",
        "share_revoke" to "Enlace revocado",
        "share_download" to "Descarga por enlace temporal",
        "folder_create" to "Carpeta creada",
        "folder_rename" to "Carpeta renombrada",
        "folder_delete" to "Carpeta borrada",
        "bulk_trash" to "Todo a la papelera",
        "bulk_restore" to "Papelera restaurada",
        "bulk_purge" to "Papelera vaciada",
        "version_create" to "Nueva versión",
        "version_restore" to "Versión restaurada",
        "tag_add" to "Etiquetas añadidas",
        "tag_remove" to "Etiquetas quitadas",
        "comment_add" to "Comentario añadido",
        "comment_update" to "Comentario editado",
        "comment_delete" to "Comentario borrado",
        "cleanup_trash" to "Limpieza a papelera",
        "cleanup_restore" to "Restaurado en limpieza"
    )

    fun label(item: ActivityItem): String {
        val verb = VERBS[item.event] ?: item.event
        val count = item.itemCount?.takeIf { it > 1 }
            ?.let { " ($it archivos)" } ?: ""
        val name = item.targetName?.takeIf { it.isNotBlank() }
            ?.let { ": $it" } ?: ""
        return verb + name + count
    }

    val CATEGORIES: List<Pair<String?, String>> = listOf(
        null to "Toda la actividad",
        "uploads" to "Subidas",
        "trash" to "Papelera",
        "albums" to "Álbumes",
        "shares" to "Compartidos",
        "files" to "Archivos y carpetas"
    )
}

/** Resumen de Inicio (GET /api/home). */
data class HomeData(
    val recentFiles: List<DriveFile> = emptyList(),
    val starredFiles: List<DriveFile> = emptyList(),
    val recentAlbums: List<Album> = emptyList(),
    val recentFolders: List<DriveFolder> = emptyList(),
    val activeShares: List<TemporaryShare> = emptyList(),
    val activeShareCount: Long = 0,
    val activeUploads: Long = 0,
    val uploadedBytes: Long = 0,
    val expectedBytes: Long = 0,
    val lastUploadAtSec: Long? = null,
    val liveFiles: Long = 0,
    val favoriteFiles: Long = 0,
    val trashedFiles: Long = 0
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): HomeData {
            fun files(key: String): List<DriveFile> {
                val raw = map[key] as? List<*> ?: return emptyList()
                return raw.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)?.let(DriveFile::fromMap)
                }
            }
            fun albums(key: String): List<Album> {
                val raw = map[key] as? List<*> ?: return emptyList()
                return raw.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)?.let(Album::fromMap)
                }
            }
            fun folders(key: String): List<DriveFolder> {
                val raw = map[key] as? List<*> ?: return emptyList()
                return raw.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)
                        ?.let(DriveFolder::fromMap)
                }
            }
            fun shares(key: String): List<TemporaryShare> {
                val raw = map[key] as? List<*> ?: return emptyList()
                return raw.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)
                        ?.let(TemporaryShare::fromMap)
                }
            }
            @Suppress("UNCHECKED_CAST")
            val upload = map["upload_status"] as? Map<String, Any?>
                ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
            val counts = map["counts"] as? Map<String, Any?>
                ?: emptyMap()
            return HomeData(
                recentFiles = files("recent_files"),
                starredFiles = files("starred_files"),
                recentAlbums = albums("recent_albums"),
                recentFolders = folders("recent_folders"),
                activeShares = shares("active_shares"),
                activeShareCount = map.long("active_share_count"),
                activeUploads = upload.long("active_uploads"),
                uploadedBytes = upload.long("uploaded_bytes"),
                expectedBytes = upload.long("expected_bytes"),
                lastUploadAtSec = upload.nullableLong("last_upload_at")
                    ?.takeIf { it > 0 },
                liveFiles = counts.long("live_files"),
                favoriteFiles = counts.long("favorite_files"),
                trashedFiles = counts.long("trashed_files")
            )
        }
    }
}

/** Formato de detalles ricos, honesto si falta el metadato. */
object DetailLogic {
    fun dimensions(width: Long?, height: Long?): String? =
        if (width != null && height != null && width > 0 && height > 0) {
            "$width × $height px"
        } else {
            null
        }

    fun duration(durationMs: Long?): String? {
        if (durationMs == null || durationMs <= 0) return null
        val totalSec = durationMs / 1000
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    fun shortHash(sha256: String): String =
        if (sha256.length > 16) {
            sha256.take(8) + "…" + sha256.takeLast(8)
        } else {
            sha256
        }

    fun locationText(latitude: Double, longitude: Double): String =
        "%.6f, %.6f".format(
            java.util.Locale.US, latitude, longitude)
}

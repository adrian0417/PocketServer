package es.redmidrive.app.cleanup
import es.redmidrive.app.DriveFile
import es.redmidrive.app.offline.OfflineCache
import es.redmidrive.app.boolean
import es.redmidrive.app.long
import es.redmidrive.app.nullableLong
import es.redmidrive.app.nullableString
import es.redmidrive.app.string

/**
 * Más Drive 3B (v1.20.0 / servidor 1.15.0): lógica pura de caché
 * offline, duplicados/limpieza, versiones y etiquetas/comentarios.
 * Sin Android: todo se prueba en unit tests.
 */

data class TagInfo(
    val id: String,
    val name: String,
    val fileCount: Long? = null,
    val albumCount: Long? = null
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): TagInfo = TagInfo(
            id = map.string("id"), name = map.string("name"),
            fileCount = map.nullableLong("file_count"),
            albumCount = map.nullableLong("album_count")
        )

        fun listFromMap(map: Map<String, Any?>): List<TagInfo> {
            val raw = map["tags"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(TagInfo::fromMap)
                    ?.takeIf { it.name.isNotBlank() }
            }
        }
    }
}

object TagLogic {
    const val MAX_TAG_LENGTH = 40
    const val MAX_TAGS = 20
    const val MAX_COMMENT_LENGTH = 1000

    /** Normaliza como el servidor; null si no es válida. */
    fun normalize(raw: String): String? {
        val text = raw.map { if (it < ' ' || it == '\u007f') ' ' else it }
            .joinToString("").trim().trimStart('#')
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString(" ")
        if (text.isEmpty() || text.length > MAX_TAG_LENGTH ||
            '/' in text || '\\' in text
        ) {
            return null
        }
        return text
    }

    /** «Viaje, familia» -> [Viaje, familia], dedup sin mayúsculas. */
    fun parse(raw: String): List<String> {
        val seen = mutableSetOf<String>()
        return raw.split(',').mapNotNull { normalize(it) }
            .filter { seen.add(it.lowercase()) }
            .take(MAX_TAGS)
    }

    fun commentError(raw: String): String? = when {
        raw.isBlank() -> "El comentario no puede estar vacío."
        raw.trim().length > MAX_COMMENT_LENGTH ->
            "El comentario supera $MAX_COMMENT_LENGTH caracteres."
        else -> null
    }
}

data class DriveComment(
    val id: String,
    val targetType: String,
    val targetId: String,
    val body: String,
    val createdAtSec: Long,
    val updatedAtSec: Long
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): DriveComment = DriveComment(
            id = map.string("id"),
            targetType = map.string("target_type"),
            targetId = map.string("target_id"),
            body = map.string("body"),
            createdAtSec = map.long("created_at"),
            updatedAtSec = map.long("updated_at", map.long("created_at"))
        )

        fun listFromMap(map: Map<String, Any?>): List<DriveComment> {
            val raw = map["comments"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(DriveComment::fromMap)
                    ?.takeIf { it.id.isNotEmpty() }
            }
        }
    }
}

data class FileVersion(
    val id: String,
    val fileId: String,
    val versionNo: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: String,
    val source: String,
    val createdAtSec: Long,
    val isCurrent: Boolean
) {
    val sourceLabel: String
        get() = when (source) {
            "initial" -> "original"
            "manual" -> "subida manual mismo nombre"
            "version" -> "nueva versión explícita"
            "restore" -> "restaurada de una anterior"
            else -> source
        }

    companion object {
        fun fromMap(map: Map<String, Any?>): FileVersion = FileVersion(
            id = map.string("id"), fileId = map.string("file_id"),
            versionNo = map.long("version_no"),
            name = map.string("name", "archivo"),
            mime = map.string("mime", "application/octet-stream"),
            size = map.long("size"), sha256 = map.string("sha256"),
            source = map.string("source", "upload"),
            createdAtSec = map.long("created_at"),
            isCurrent = map.boolean("is_current")
        )

        fun listFromMap(map: Map<String, Any?>): List<FileVersion> {
            val raw = map["versions"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(FileVersion::fromMap)
                    ?.takeIf { it.id.isNotEmpty() }
            }
        }
    }
}

data class DuplicateGroup(
    val sha256: String,
    val size: Long,
    val copies: Long,
    val redundantBytes: Long,
    val keeperFileId: String?,
    val suggestedTrashIds: List<String>,
    val files: List<DriveFile>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): DuplicateGroup {
            val rawFiles = map["files"] as? List<*> ?: emptyList<Any?>()
            val rawIds = map["suggested_trash_ids"] as? List<*>
                ?: emptyList<Any?>()
            return DuplicateGroup(
                sha256 = map.string("sha256"), size = map.long("size"),
                copies = map.long("copies"),
                redundantBytes = map.long("redundant_logical_bytes"),
                keeperFileId = map.nullableString("keeper_file_id"),
                suggestedTrashIds = rawIds.filterIsInstance<String>(),
                files = rawFiles.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)?.let(DriveFile::fromMap)
                }
            )
        }
    }
}

data class CleanupData(
    val duplicateGroupsCount: Long = 0,
    val redundantCopies: Long = 0,
    val redundantBytes: Long = 0,
    val oldTrashFiles: Long = 0,
    val oldTrashBytes: Long = 0,
    val trashOlderThanDays: Long = 30,
    val groups: List<DuplicateGroup> = emptyList(),
    val largeFiles: List<DriveFile> = emptyList(),
    val oldTrash: List<DriveFile> = emptyList()
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): CleanupData {
            @Suppress("UNCHECKED_CAST")
            val summary = map["summary"] as? Map<String, Any?> ?: emptyMap()
            fun files(key: String): List<DriveFile> {
                val raw = map[key] as? List<*> ?: return emptyList()
                return raw.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)?.let(DriveFile::fromMap)
                }
            }
            val rawGroups = map["duplicate_groups"] as? List<*>
                ?: emptyList<Any?>()
            return CleanupData(
                duplicateGroupsCount = summary.long("duplicate_groups"),
                redundantCopies = summary.long("redundant_copies"),
                redundantBytes = summary.long("redundant_logical_bytes"),
                oldTrashFiles = summary.long("old_trash_files"),
                oldTrashBytes = summary.long("old_trash_bytes"),
                trashOlderThanDays =
                    summary.long("trash_older_than_days", 30),
                groups = rawGroups.mapNotNull { item ->
                    @Suppress("UNCHECKED_CAST")
                    (item as? Map<String, Any?>)
                        ?.let(DuplicateGroup::fromMap)
                },
                largeFiles = files("large_files"),
                oldTrash = files("old_trash")
            )
        }
    }
}

/** Qué se guarda de un archivo en la caché offline. */
enum class OfflineKind(val wire: String, val label: String) {
    THUMBNAIL("thumbnail", "miniatura"),
    PREVIEW("preview", "vista previa"),
    ORIGINAL("original", "original pequeño")
}

/**
 * Política offline clara y acotada: favoritos primero, después
 * recientes; miniatura y preview si existen; original solo si es
 * pequeño (≤25 MiB y ≤ mitad del límite) — un vídeo grande nunca
 * entra entero. Descarga solo por Wi-Fi (lo exige OfflineCache).
 * Es caché local privada de la app, NO copia de seguridad: vaciarla
 * no borra nada de NestStore ni del teléfono fuera de la caché.
 */
object OfflinePolicy {
    const val ORIGINAL_MAX_BYTES = 25L * 1024 * 1024
    val LIMIT_OPTIONS: List<Pair<String, Long>> = listOf(
        "100 MB" to 100L * 1024 * 1024,
        "250 MB" to 250L * 1024 * 1024,
        "500 MB" to 500L * 1024 * 1024,
        "1 GB" to 1024L * 1024 * 1024,
        "2 GB" to 2L * 1024 * 1024 * 1024
    )
    const val DEFAULT_LIMIT_BYTES = 500L * 1024 * 1024

    fun decodeLimit(value: Long): Long =
        LIMIT_OPTIONS.map { it.second }.firstOrNull { it == value }
            ?: DEFAULT_LIMIT_BYTES

    fun kindsFor(file: DriveFile, limitBytes: Long): List<OfflineKind> {
        val kinds = mutableListOf<OfflineKind>()
        if (file.hasThumbnail || file.isImage) {
            kinds += OfflineKind.THUMBNAIL
        }
        if (file.hasPreview) kinds += OfflineKind.PREVIEW
        if (file.size in 1..ORIGINAL_MAX_BYTES &&
            file.size <= limitBytes / 2
        ) {
            kinds += OfflineKind.ORIGINAL
        }
        return kinds
    }

    /** Orden de prioridad: favoritos, luego recientes por subida. */
    fun prioritize(
        files: List<DriveFile>,
        reasons: Map<String, List<String>>
    ): List<DriveFile> = files.sortedWith(
        compareBy<DriveFile> {
            if ("favorite" in (reasons[it.id] ?: emptyList())) 0 else 1
        }.thenByDescending { it.createdAtSec }
    )
}

/** Entrada del índice offline (metadatos + blobs guardados). */
data class OfflineEntry(
    val fileId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: String,
    val favorite: Boolean,
    val createdAtSec: Long,
    val cachedAtMs: Long,
    val lastAccessMs: Long,
    /** kind wire -> bytes guardados verificados. */
    val blobs: Map<String, Long> = emptyMap(),
    /** kind wire -> SHA-256 del blob (verificación al leer). */
    val blobHashes: Map<String, String> = emptyMap(),
    /**
     * Fijado explícitamente por el usuario (carpeta/álbum/música):
     * la sync de favoritos/recientes y la eviction LRU no lo
     * expulsan; solo sale al vaciar la caché o bajar el límite
     * por debajo de lo que cabe sin tocar explícitos.
     */
    val explicit: Boolean = false
) {
    val cachedBytes: Long get() = blobs.values.sum()
    val hasOriginal: Boolean get() = OfflineKind.ORIGINAL.wire in blobs
    val hasPreview: Boolean
        get() = OfflineKind.PREVIEW.wire in blobs ||
            OfflineKind.THUMBNAIL.wire in blobs || hasOriginal

    fun toDriveFile(): DriveFile = DriveFile(
        id = fileId, name = name, folder = "", folderId = null,
        mime = mime, size = size, sha256 = sha256, status = "offline",
        favorite = favorite,
        hasThumbnail = OfflineKind.THUMBNAIL.wire in blobs,
        hasPreview = OfflineKind.PREVIEW.wire in blobs,
        createdAtSec = createdAtSec, updatedAtSec = createdAtSec,
        backedUpAtSec = null, deletedAtSec = null
    )
}

object OfflineLogic {
    /**
     * Eviction LRU: qué entradas salen para caber en [limitBytes],
     * menos recientes primero; los favoritos salen los últimos.
     * Nunca devuelve ids fuera de [entries].
     */
    fun evictions(
        entries: List<OfflineEntry>,
        limitBytes: Long,
        protectedIds: Set<String> = emptySet()
    ): List<String> {
        var total = entries.sumOf { it.cachedBytes }
        if (total <= limitBytes) return emptyList()
        val candidates = entries
            .filter { it.fileId !in protectedIds }
            .sortedWith(
                compareBy<OfflineEntry> {
                    when {
                        it.explicit -> 2
                        it.favorite -> 1
                        else -> 0
                    }
                }.thenBy { it.lastAccessMs }
            )
        val out = mutableListOf<String>()
        for (entry in candidates) {
            if (total <= limitBytes) break
            out += entry.fileId
            total -= entry.cachedBytes
        }
        return out
    }

    fun totalBytes(entries: List<OfflineEntry>): Long =
        entries.sumOf { it.cachedBytes }

    /** ¿Cabe este blob sin expulsar favoritos? (planificación). */
    fun fits(
        entries: List<OfflineEntry>,
        limitBytes: Long,
        extraBytes: Long
    ): Boolean = totalBytes(entries) + extraBytes <= limitBytes
}

package es.redmidrive.app

import org.json.JSONArray
import java.security.MessageDigest
import org.json.JSONObject
import es.redmidrive.app.cleanup.TagInfo
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumDraft
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.ThemePalette

/** Modelos/DTO del CRUD del servidor 1.2.0, separados de la UI. */
data class DriveFile(
    val id: String,
    val name: String,
    val folder: String,
    val folderId: String?,
    val mime: String,
    val size: Long,
    val sha256: String,
    val status: String,
    val favorite: Boolean,
    val hasThumbnail: Boolean,
    val hasPreview: Boolean,
    val createdAtSec: Long,
    val updatedAtSec: Long,
    val backedUpAtSec: Long?,
    val deletedAtSec: Long?,
    // Servidor 1.10.0: fecha de captura declarada al subir (null si no
    // se conoce), fecha efectiva de la línea de tiempo y su origen.
    // Servidores viejos no los mandan: timeline cae a la subida.
    val takenAtSec: Long? = null,
    val timelineAtSec: Long = 0,
    val takenSource: String = "upload",
    /** Álbumes del archivo; solo el detalle GET /api/files/{id} los manda. */
    val albums: List<AlbumRef> = emptyList(),
    // Detalles ricos (servidor 1.14.0); nulos si se desconocen.
    val width: Long? = null,
    val height: Long? = null,
    val durationMs: Long? = null,
    val codec: String? = null,
    /** Ubicación EXIF solo si se pidió opt-in en el detalle. */
    val locationLat: Double? = null,
    val locationLon: Double? = null,
    // Más Drive 3B (servidor 1.15.0); detalle trae etiquetas/conteos.
    val versionNo: Long = 1,
    val tags: List<TagInfo> = emptyList(),
    val commentCount: Long = 0,
    val versionCount: Long = 1,
    // Análisis local (servidor 1.19.0): solo en resultados de
    // búsqueda que casaron por texto OCR/etiqueta automática.
    val ocrSnippet: String? = null,
    val autoLabels: List<String> = emptyList(),
    // Foto en movimiento (motion photo): el servidor detecta el MP4
    // incrustado tras la imagen y lo sirve en /api/files/{id}/motion.
    // Servidores viejos no mandan estos campos: isMotion=false.
    val isMotion: Boolean = false,
    val motionOffset: Long? = null,
    val motionLength: Long? = null,
    val motionDurationMs: Long? = null
) {
    /** Fecha de ordenación/agrupación: captura si existe, si no subida. */
    val timelineAt: Long
        get() = when {
            timelineAtSec > 0 -> timelineAtSec
            takenAtSec != null && takenAtSec > 0 -> takenAtSec
            else -> createdAtSec
        }
    val hasCaptureDate: Boolean get() = takenAtSec != null && takenAtSec > 0
    val trashed: Boolean get() = deletedAtSec != null
    val isImage: Boolean get() = mime.startsWith("image/")
    // La extensión también cuenta: SAF a veces declara octet-stream.
    val isVideo: Boolean get() = FileType.category(name, mime) == "Vídeo"
    val isAudio: Boolean get() = FileType.category(name, mime) == "Audio"
    val isPdf: Boolean get() = FileType.category(name, mime) == "PDF"
    val typeLabel: String get() = FileType.label(name, mime)

    companion object {
        fun fromMap(map: Map<String, Any?>): DriveFile = DriveFile(
            id = map.string("id"),
            name = map.string("name", "archivo"),
            folder = map.string("folder"),
            folderId = map.nullableString("folder_id"),
            mime = map.string("mime", "application/octet-stream"),
            size = map.long("size"),
            sha256 = map.string("sha256"),
            status = map.string("status", "stored"),
            favorite = map.boolean("favorite"),
            hasThumbnail = map.boolean("has_thumbnail"),
            hasPreview = map.boolean("has_preview"),
            createdAtSec = map.long("created_at"),
            updatedAtSec = map.long("updated_at", map.long("created_at")),
            backedUpAtSec = map.nullableLong("backed_up_at"),
            deletedAtSec = map.nullableLong("deleted_at"),
            takenAtSec = map.nullableLong("taken_at")?.takeIf { it > 0 },
            timelineAtSec = map.long("timeline_at"),
            takenSource = map.string("taken_source", "upload"),
            albums = AlbumRef.listFromMap(map),
            width = map.nullableLong("width")?.takeIf { it > 0 },
            height = map.nullableLong("height")?.takeIf { it > 0 },
            durationMs = map.nullableLong("duration_ms")
                ?.takeIf { it > 0 },
            codec = map.nullableString("codec"),
            locationLat = (map["location"] as? Map<*, *>)
                ?.get("latitude")?.let { (it as? Number)?.toDouble() },
            locationLon = (map["location"] as? Map<*, *>)
                ?.get("longitude")?.let { (it as? Number)?.toDouble() },
            versionNo = map.long("version_no", 1).coerceAtLeast(1),
            tags = TagInfo.listFromMap(map),
            commentCount = map.long("comment_count"),
            versionCount = map.long("version_count", 1).coerceAtLeast(1),
            ocrSnippet = map.nullableString("ocr_snippet"),
            autoLabels = (map["auto_labels"] as? List<*>)
                ?.filterIsInstance<String>() ?: emptyList(),
            isMotion = map.boolean("is_motion"),
            motionOffset = map.nullableLong("motion_offset")
                ?.takeIf { it >= 0 },
            motionLength = map.nullableLong("motion_length")
                ?.takeIf { it > 0 },
            motionDurationMs = map.nullableLong("motion_duration_ms")
                ?.takeIf { it > 0 }
        )

        fun fromJson(json: JSONObject): DriveFile = fromMap(json.toMap())
    }
}

/**
 * Clasificación pura de archivos no imagen para placeholder/etiquetas.
 * La extensión manda cuando el MIME es genérico (SAF a veces da
 * application/octet-stream); el MIME manda en el resto.
 */
object FileType {
    fun extension(name: String): String =
        name.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 1..10 && it.all { c -> c.isLetterOrDigit() } }
            ?: ""

    fun category(name: String, mime: String): String {
        val ext = extension(name)
        return when {
            mime.startsWith("image/") -> "Imagen"
            mime.startsWith("video/") || ext in VIDEO_EXT -> "Vídeo"
            mime.startsWith("audio/") || ext in AUDIO_EXT -> "Audio"
            mime == "application/pdf" || ext == "pdf" -> "PDF"
            ext in ARCHIVE_EXT || mime in ARCHIVE_MIME -> "Comprimido"
            ext in SHEET_EXT || mime.contains("spreadsheet") -> "Hoja de cálculo"
            ext in SLIDES_EXT || mime.contains("presentation") -> "Presentación"
            ext in DOC_EXT || mime.contains("wordprocessing") ||
                mime == "application/msword" -> "Documento"
            mime.startsWith("text/") || ext in TEXT_EXT -> "Texto"
            else -> "Archivo"
        }
    }

    /** Etiqueta corta para grid/detalle, p. ej. «Vídeo MP4», «PDF», «Archivo BIN». */
    fun label(name: String, mime: String): String {
        val category = category(name, mime)
        val ext = extension(name).uppercase()
        return if (ext.isEmpty() || category == ext) category else "$category $ext"
    }

    private val VIDEO_EXT = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
    private val AUDIO_EXT = setOf("mp3", "wav", "ogg", "flac", "m4a", "aac", "opus")
    private val ARCHIVE_EXT = setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2")
    private val ARCHIVE_MIME = setOf(
        "application/zip", "application/x-rar-compressed", "application/x-7z-compressed",
        "application/x-tar", "application/gzip", "application/x-gzip"
    )
    private val SHEET_EXT = setOf("xls", "xlsx", "ods", "csv")
    private val SLIDES_EXT = setOf("ppt", "pptx", "odp")
    private val DOC_EXT = setOf("doc", "docx", "odt", "rtf")
    private val TEXT_EXT = setOf("txt", "md", "log", "json", "xml")
}

data class DriveFolder(
    val id: String,
    val parentId: String?,
    val name: String,
    val path: String,
    val fileCount: Long,
    val childFolderCount: Long,
    // Agregados recursivos (servidor 1.9.0). recursiveFileCount = -1
    // cuando un servidor viejo no los declara y hay subcarpetas: en ese
    // caso no se oculta nada por sospecha (ver FolderTree.isEmpty).
    val recursiveFileCount: Long = -1,
    val recursiveSize: Long = 0,
    val recursiveTrashedCount: Long = 0,
    val nonemptyChildFolderCount: Long = 0,
    val latestFileAtSec: Long? = null,
    val coverFileId: String? = null
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): DriveFolder {
            val fileCount = map.long("file_count")
            val childCount = map.long("child_folder_count")
            return DriveFolder(
                id = map.string("id"),
                parentId = map.nullableString("parent_id"),
                name = map.string("name"),
                path = map.string("path", map.string("name")),
                fileCount = fileCount,
                childFolderCount = childCount,
                recursiveFileCount = map.nullableLong("recursive_file_count")
                    ?: if (childCount > 0) -1 else fileCount,
                recursiveSize = map.long("recursive_size"),
                recursiveTrashedCount = map.long("recursive_trashed_count"),
                nonemptyChildFolderCount =
                    map.long("nonempty_child_folder_count"),
                latestFileAtSec = map.nullableLong("latest_file_at")
                    ?.takeIf { it > 0 },
                coverFileId = map.nullableString("cover_file_id")
            )
        }

        fun fromJson(json: JSONObject): DriveFolder = fromMap(json.toMap())
    }
}

/** Referencia mínima a un álbum dentro del detalle de un archivo. */
data class AlbumRef(val id: String, val name: String) {
    companion object {
        fun fromMap(map: Map<String, Any?>): AlbumRef =
            AlbumRef(map.string("id"), map.string("name"))

        /** Lista `albums:[{id,name}]` de un mapa mayor (detalle). */
        fun listFromMap(map: Map<String, Any?>): List<AlbumRef> {
            val raw = map["albums"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(AlbumRef::fromMap)
                    ?.takeIf { it.id.isNotEmpty() }
            }
        }
    }
}

/**
 * Álbum del servidor 1.10.0, tematizado en 1.13.0: colección lógica,
 * borrarlo no borra archivos. Los agregados (conteo/tamaño/portada)
 * vienen en el listado. Tema con defectos legacy: un servidor viejo
 * que no manda plantilla/acento/orden se ve Minimal/Predeterminada/
 * más reciente, como siempre. [coverFileId] es la portada efectiva
 * (elegida si sigue viva, si no automática); [autoCoverFileId] y
 * [chosenCoverFileId] permiten explicar el fallback en la UI.
 */
data class Album(
    val id: String,
    val name: String,
    val createdAtSec: Long = 0,
    val updatedAtSec: Long = 0,
    val fileCount: Long = 0,
    val totalSize: Long = 0,
    val coverFileId: String? = null,
    val latestAtSec: Long? = null,
    val template: AlbumTemplate = AlbumTemplate.MINIMAL,
    val description: String = "",
    val accent: ThemePalette = ThemePalette.DEFAULT,
    val coverMode: AlbumCoverMode = AlbumCoverMode.AUTO,
    val chosenCoverFileId: String? = null,
    val autoCoverFileId: String? = null,
    val coverIsChosen: Boolean = false,
    val sortOrder: AlbumSortOrder = AlbumSortOrder.REVERSE_CHRONOLOGICAL,
    val tags: List<TagInfo> = emptyList(),
    val commentCount: Long = 0
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): Album = Album(
            id = map.string("id"),
            name = map.string("name"),
            createdAtSec = map.long("created_at"),
            updatedAtSec = map.long("updated_at", map.long("created_at")),
            fileCount = map.long("file_count"),
            totalSize = map.long("total_size"),
            coverFileId = map.nullableString("cover_file_id"),
            latestAtSec = map.nullableLong("latest_at")?.takeIf { it > 0 },
            template = AlbumTemplate.decode(map.nullableString("template")),
            description = map.string("description"),
            accent = ThemePalette.decode(map.nullableString("accent")),
            coverMode = AlbumCoverMode.decode(
                map.nullableString("cover_mode")),
            chosenCoverFileId = map.nullableString("chosen_cover_file_id"),
            autoCoverFileId = map.nullableString("auto_cover_file_id")
                ?: map.nullableString("cover_file_id"),
            coverIsChosen = map.boolean("cover_is_chosen"),
            sortOrder = AlbumSortOrder.decode(
                map.nullableString("sort_order")),
            tags = TagInfo.listFromMap(map),
            commentCount = map.long("comment_count")
        )

        fun fromJson(json: JSONObject): Album = fromMap(json.toMap())

        /** `GET /api/albums` -> {"albums":[...]}. */
        fun listFromMap(map: Map<String, Any?>): List<Album> {
            val raw = map["albums"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(Album::fromMap)
                    ?.takeIf { it.id.isNotEmpty() }
            }
        }

        fun listFromJson(json: JSONObject): List<Album> =
            listFromMap(json.toMap())

        /** Envoltura {"album":{...}} de crear/obtener/renombrar. */
        fun fromEnvelopeMap(map: Map<String, Any?>): Album {
            @Suppress("UNCHECKED_CAST")
            val nested = map["album"] as? Map<String, Any?>
            return fromMap(nested ?: map)
        }

        fun fromEnvelopeJson(json: JSONObject): Album =
            fromEnvelopeMap(json.toMap())
    }
}

data class FilePage(
    val files: List<DriveFile>,
    val nextCursor: String?,
    /** Álbum dueño de la página (GET /api/albums/{id}/files). */
    val album: Album? = null
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): FilePage {
            val raw = map["files"] as? List<*> ?: emptyList<Any?>()
            val files = raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(DriveFile::fromMap)
            }
            @Suppress("UNCHECKED_CAST")
            val album = (map["album"] as? Map<String, Any?>)
                ?.let(Album::fromMap)?.takeIf { it.id.isNotEmpty() }
            return FilePage(files, map.nullableString("next_cursor"), album)
        }

        fun fromJson(json: JSONObject): FilePage = fromMap(json.toMap())
    }
}

/**
 * Query de línea de tiempo / archivos de álbum (servidor 1.10.0):
 * vivos ordenados por fecha de captura descendente, cursor opaco.
 * Su traducción a parámetros es lógica pura y testeable.
 */
data class TimelineQuery(
    val query: String = "",
    val favoritesOnly: Boolean = false,
    /** image|video|audio|document|other|motion, o null = todos. */
    val type: String? = null,
    /**
     * Favorito explícito (true=solo favoritos, false=solo no
     * favoritos); null = manda [favoritesOnly] (compatibilidad).
     */
    val favorite: Boolean? = null
) {
    /** Favorito efectivo que viaja al servidor, o null sin filtro. */
    val effectiveFavorite: Boolean?
        get() = favorite ?: if (favoritesOnly) true else null

    /** Filtros sin paginación: los mismos para timeline e índice. */
    fun filterParams(): Map<String, String> {
        val params = linkedMapOf<String, String>()
        if (query.isNotBlank()) params["q"] = query.trim()
        effectiveFavorite?.let { params["favorite"] = it.toString() }
        if (type in TYPES) params["type"] = type!!
        return params
    }

    fun queryParams(
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE
    ): Map<String, String> {
        val params = linkedMapOf<String, String>()
        params["limit"] = limit.coerceIn(1, 200).toString()
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        params += filterParams()
        return params
    }

    /** GET /api/timeline/index: mismos filtros, sin limit/cursor. */
    fun indexParams(): Map<String, String> = filterParams()

    /**
     * Clave estable de filtros: si cambia, el índice precargado ya no
     * describe la lista y hay que pedirlo de nuevo.
     */
    val filterKey: String
        get() = listOf(
            query.trim().lowercase(),
            effectiveFavorite?.toString() ?: "",
            type?.takeIf { it in TYPES } ?: ""
        ).joinToString("|")

    companion object {
        val TYPES = setOf("image", "video", "audio", "document", "other", "motion")
    }
}

/**
 * Índice completo de cronología (v1.40.0, GET /api/timeline/index):
 * secciones mes/año descendentes con su offset global y el cursor
 * que carga la página que empieza en esa sección. Permite recorrer
 * con el scrubber hasta lo más antiguo sin paginar todo.
 */
data class TimelineIndexSection(
    val year: Int,
    /** Mes 1-12 tal como lo manda el servidor. */
    val month: Int,
    val count: Int,
    val minAtSec: Long,
    val maxAtSec: Long,
    /** Archivos anteriores a esta sección en el orden descendente. */
    val offset: Int,
    /** Cursor opaco para GET /api/timeline desde esta sección. */
    val cursor: String?
) {
    /** Mes 0-11 para etiquetas y Calendar. */
    val monthZeroBased: Int get() = (month - 1).coerceIn(0, 11)
    val key: String get() = "%04d-%02d".format(year, month)
    /** Primer offset posterior a la sección. */
    val endOffset: Int get() = offset + count
}

data class TimelineIndex(
    val total: Int,
    val minAtSec: Long,
    val maxAtSec: Long,
    val sections: List<TimelineIndexSection>
) {
    val isEmpty: Boolean get() = sections.isEmpty() || total <= 0

    /** Sección que contiene un offset global, o la última si se pasa. */
    fun sectionForOffset(offset: Int): TimelineIndexSection? =
        sections.lastOrNull { it.offset <= offset }
            ?: sections.firstOrNull()

    companion object {
        /**
         * Parseo defensivo: descarta secciones imposibles (mes fuera
         * de 1-12, count<=0) y recompone offsets acumulados si el
         * servidor no los manda coherentes, para que las filas
         * virtuales nunca se solapen ni dejen huecos inventados.
         */
        fun fromMap(map: Map<String, Any?>): TimelineIndex {
            val raw = map["sections"] as? List<*> ?: emptyList<Any?>()
            val parsed = raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                val section = item as? Map<String, Any?>
                    ?: return@mapNotNull null
                val year = section.long("year").toInt()
                val month = section.long("month").toInt()
                val count = section.long("count").toInt()
                if (year <= 0 || month !in 1..12 || count <= 0) {
                    return@mapNotNull null
                }
                TimelineIndexSection(
                    year = year,
                    month = month,
                    count = count,
                    minAtSec = section.long("min_at"),
                    maxAtSec = section.long("max_at"),
                    offset = section.long("offset", -1).toInt(),
                    cursor = section.nullableString("cursor")
                )
            }
            var accumulated = 0
            val sections = parsed.map { section ->
                val offset = if (section.offset == accumulated) {
                    section.offset
                } else {
                    accumulated
                }
                accumulated += section.count
                if (offset == section.offset) section
                else section.copy(offset = offset)
            }
            val total = map.long("total").toInt()
                .takeIf { it > 0 } ?: accumulated
            return TimelineIndex(
                total = total,
                minAtSec = map.long("min_at"),
                maxAtSec = map.long("max_at"),
                sections = sections
            )
        }

        fun fromJson(json: JSONObject): TimelineIndex =
            fromMap(json.toMap())
    }
}

/** Acción sobre una selección (POST /api/files/bulk-actions, 1.10.0). */
enum class BulkFileAction(val wire: String) {
    FAVORITE("favorite"),
    UNFAVORITE("unfavorite"),
    MOVE("move"),
    TRASH("trash"),
    ADD_TO_ALBUM("add_to_album"),
    ADD_TAGS("add_tags"),
    REMOVE_TAGS("remove_tags");

    companion object {
        fun fromWire(value: String?): BulkFileAction? =
            entries.firstOrNull { it.wire == value }
    }
}

/** Resultado de bulk-actions: {action, affected, skipped, total}. */
data class BulkFilesResult(
    val action: BulkFileAction?,
    val affected: Long,
    val skipped: Long,
    val total: Long
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): BulkFilesResult =
            BulkFilesResult(
                action = BulkFileAction.fromWire(map.nullableString("action")),
                affected = map.long("affected"),
                skipped = map.long("skipped"),
                total = map.long("total")
            )

        fun fromJson(json: JSONObject): BulkFilesResult =
            fromMap(json.toMap())
    }
}

/**
 * Resultado de añadir/quitar archivos de un álbum:
 * añadir -> {added, already_present, skipped, total};
 * quitar -> {removed, not_present, total}.
 */
data class AlbumMembershipResult(
    val changed: Long,
    val unchanged: Long,
    val skipped: Long,
    val total: Long
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): AlbumMembershipResult =
            AlbumMembershipResult(
                changed = map.firstLong("added", "removed") ?: 0,
                unchanged = map.firstLong("already_present", "not_present") ?: 0,
                skipped = map.long("skipped"),
                total = map.long("total")
            )

        fun fromJson(json: JSONObject): AlbumMembershipResult =
            fromMap(json.toMap())
    }
}

/**
 * Cuerpos JSON de las mutaciones nuevas como mapas puros (testeables
 * sin org.json): el cliente los convierte tal cual a JSONObject.
 * En move, folder_id viaja siempre (null = raíz); trash exige
 * confirm=true explícito del diálogo de la UI.
 */
object AlbumPayloads {
    fun albumName(name: String): Map<String, Any?> =
        mapOf("name" to name.trim())

    /** Crear álbum tematizado (sin portada: aún no hay archivos). */
    fun createAlbum(draft: AlbumDraft): Map<String, Any?> =
        draft.payload(creating = true)

    /** Editar álbum: tema completo + orden manual si cambió. */
    fun updateAlbum(
        draft: AlbumDraft,
        manualOrder: List<String>? = null
    ): Map<String, Any?> = draft.payload(
        creating = false, manualOrder = manualOrder)

    fun fileIds(ids: List<String>): Map<String, Any?> =
        mapOf("file_ids" to ids.distinct())

    fun bulkAction(
        action: BulkFileAction,
        fileIds: List<String>,
        folderId: String? = null,
        albumId: String? = null,
        confirm: Boolean = false,
        tags: List<String> = emptyList()
    ): Map<String, Any?> {
        val payload = linkedMapOf<String, Any?>(
            "action" to action.wire,
            "file_ids" to fileIds.distinct()
        )
        when (action) {
            BulkFileAction.MOVE -> payload["folder_id"] = folderId
            BulkFileAction.ADD_TO_ALBUM -> payload["album_id"] = albumId
            BulkFileAction.TRASH -> payload["confirm"] = confirm
            BulkFileAction.ADD_TAGS, BulkFileAction.REMOVE_TAGS ->
                payload["tags"] = tags
            else -> Unit
        }
        return payload
    }
}

/** Selección de carpeta: todas, raíz o una carpeta concreta. */
sealed class FolderSelection {
    object All : FolderSelection()
    object Root : FolderSelection()
    data class Specific(val folder: DriveFolder) : FolderSelection()

    val label: String
        get() = when (this) {
            All -> "Todas las carpetas"
            Root -> "Raíz"
            is Specific -> folder.path
        }
}

/** Filtro de galería; su traducción a query es lógica pura y testeable. */
data class GalleryFilter(
    val query: String = "",
    val favoritesOnly: Boolean = false,
    val trashed: Boolean = false,
    val folder: FolderSelection = FolderSelection.All
) {
    fun queryParams(cursor: String? = null, limit: Int = PAGE_SIZE): Map<String, String> {
        val params = linkedMapOf<String, String>()
        params["limit"] = limit.coerceIn(1, 200).toString()
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        if (query.isNotBlank()) params["q"] = query.trim()
        if (favoritesOnly) params["favorite"] = "true"
        params["trashed"] = trashed.toString()
        when (val selection = folder) {
            FolderSelection.All -> Unit
            FolderSelection.Root -> params["folder_id"] = "root"
            is FolderSelection.Specific -> params["folder_id"] = selection.folder.id
        }
        return params
    }

    companion object { const val PAGE_SIZE = 60 }
}

/** Padding seguro: máximo entre barras del sistema y recorte de cámara. */
data class SafeAreaPadding(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    companion object {
        fun compute(
            systemLeft: Int, systemTop: Int, systemRight: Int, systemBottom: Int,
            cutoutLeft: Int = 0, cutoutTop: Int = 0, cutoutRight: Int = 0, cutoutBottom: Int = 0
        ): SafeAreaPadding = SafeAreaPadding(
            left = maxOf(systemLeft, cutoutLeft, 0),
            top = maxOf(systemTop, cutoutTop, 0),
            right = maxOf(systemRight, cutoutRight, 0),
            bottom = maxOf(systemBottom, cutoutBottom, 0)
        )
    }
}

internal fun JSONObject.toMap(): Map<String, Any?> {
    val result = linkedMapOf<String, Any?>()
    val keys = keys()
    while (keys.hasNext()) {
        val key = keys.next()
        result[key] = jsonValue(opt(key))
    }
    return result
}

/** Array JSON raíz -> lista de mapas (p. ej. GET /api/devices sin envolver). */
internal fun JSONArray.toMapList(): List<Any?> =
    (0 until length()).map { jsonValue(opt(it)) }

private fun jsonValue(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> value.toMap()
    is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
    else -> value
}

internal fun Map<String, Any?>.string(key: String, fallback: String = ""): String =
    (this[key] as? String)?.takeIf { it.isNotEmpty() } ?: fallback

internal fun Map<String, Any?>.nullableString(key: String): String? =
    (this[key] as? String)?.takeIf { it.isNotEmpty() }

internal fun Map<String, Any?>.long(key: String, fallback: Long = 0L): Long =
    (this[key] as? Number)?.toLong() ?: fallback

internal fun Map<String, Any?>.nullableLong(key: String): Long? =
    (this[key] as? Number)?.toLong()

internal fun Map<String, Any?>.boolean(key: String): Boolean =
    this[key] as? Boolean ?: ((this[key] as? Number)?.toInt() != 0 && this[key] != null)

/** Clave de caché de imagen: lógica pura compartida por loader y tests. */
object ImageCacheKey {
    fun of(file: DriveFile, kind: String): String {
        val raw = "${file.id}|$kind|${file.updatedAtSec}|${file.sha256}"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

/** Manifiesto de actualización publicado por el servidor NestStore. */
data class AppUpdate(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val size: Long,
    val notes: String,
    val minServerVersion: String,
    val publishedAtSec: Long,
    val filename: String
) {
    fun isNewerThan(currentVersionCode: Long): Boolean = versionCode > currentVersionCode

    /** Validación pura previa a descargar: paquete esperado y campos sanos. */
    fun validationError(expectedPackage: String): String? = when {
        packageName != expectedPackage ->
            "La actualización es para otro paquete ($packageName)."
        versionCode <= 0 -> "La actualización no declara un versionCode válido."
        versionName.isBlank() -> "La actualización no declara versión."
        !SHA256_REGEX.matches(sha256) -> "La actualización no declara un SHA-256 válido."
        size <= 0 || size > MAX_APK_BYTES -> "La actualización declara un tamaño no válido."
        !FILENAME_REGEX.matches(filename) -> "La actualización declara un nombre no válido."
        else -> null
    }

    companion object {
        const val MAX_APK_BYTES = 500L * 1024 * 1024
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val FILENAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.apk$")

        fun fromMap(map: Map<String, Any?>): AppUpdate = AppUpdate(
            packageName = map.string("package"),
            versionCode = map.long("version_code"),
            versionName = map.string("version_name"),
            sha256 = map.string("sha256").lowercase(),
            size = map.long("size"),
            notes = map.string("notes"),
            minServerVersion = map.string("min_server_version"),
            publishedAtSec = map.long("published_at"),
            filename = map.string("filename")
        )

        fun fromJson(json: JSONObject): AppUpdate = fromMap(json.toMap())
    }
}

/** Comparación pura de firmantes: conjuntos de huellas SHA-256 en hex. */
object SignerCheck {
    fun sameSigners(installed: Set<String>, candidate: Set<String>): Boolean =
        installed.isNotEmpty() && candidate.isNotEmpty() &&
            installed.map { it.lowercase() }.toSet() ==
            candidate.map { it.lowercase() }.toSet()
}

/** Estado derivado de un paquete de backup, compatible con servidor viejo. */
enum class BackupStatus { READY, CONFIRMED, UNAVAILABLE }

/** Vía permitida para confirmar la copia externa de un paquete. */
enum class BackupConfirmGate {
    ALREADY_CONFIRMED,
    VERIFIED_ON_THIS_PHONE,
    MANUAL_ONLY,
    UNAVAILABLE
}

/**
 * Paquete incremental de backup (`/api/backups`).
 *
 * El servidor actual no manda `status` ni `package_available`: el estado se
 * deriva de `confirmed_at` (confirmado) o, en su defecto, listo para
 * descargar. Si un servidor futuro manda esos campos, se respetan.
 */
data class BackupPackage(
    val id: String,
    val filename: String,
    val size: Long,
    val sha256: String,
    val fileCount: Long,
    val createdAtSec: Long,
    val confirmedAtSec: Long?,
    val serverStatus: String?,
    val packageAvailable: Boolean?
) {
    val status: BackupStatus
        get() = when {
            confirmedAtSec != null ||
                serverStatus?.lowercase() in CONFIRMED_STATUSES -> BackupStatus.CONFIRMED
            packageAvailable == false ||
                serverStatus?.lowercase() in UNAVAILABLE_STATUSES -> BackupStatus.UNAVAILABLE
            else -> BackupStatus.READY
        }

    val isConfirmed: Boolean get() = status == BackupStatus.CONFIRMED

    /** Descargable si el paquete sigue en el servidor y sus datos son sanos. */
    val isDownloadable: Boolean
        get() = status != BackupStatus.UNAVAILABLE &&
            packageAvailable != false && validationError() == null

    val shortSha256: String get() = sha256.take(12)

    /** Nombre sugerido para SAF: el del servidor si es seguro; si no, derivado. */
    val suggestedFilename: String
        get() = if (FILENAME_REGEX.matches(filename)) filename
        else "neststore-backup-${id.filter { it.isLetterOrDigit() || it == '-' }.take(36)}.tar.gz"

    /** Validación pura previa a descargar/confirmar. */
    fun validationError(): String? = when {
        id.isBlank() -> "El paquete no declara un id válido."
        !FILENAME_REGEX.matches(filename) || filename.contains("..") ->
            "El paquete declara un nombre no válido ($filename)."
        !SHA256_REGEX.matches(sha256) -> "El paquete no declara un SHA-256 válido."
        size <= 0 || size > MAX_PACKAGE_BYTES ->
            "El paquete declara un tamaño no válido ($size bytes)."
        fileCount < 0 -> "El paquete declara un número de archivos no válido."
        createdAtSec < 0 -> "El paquete declara una fecha no válida."
        else -> null
    }

    /**
     * ¿Hay en este teléfono una descarga verificada de ESTE paquete exacto
     * (mismo id, tamaño y SHA-256)? Un registro de otro paquete no vale.
     */
    fun isVerifiedOnThisPhone(records: Collection<VerifiedBackupDownload>): Boolean =
        records.any { it.backupId == id && it.size == size && it.sha256.equals(sha256, true) }

    fun verifiedRecord(
        records: Collection<VerifiedBackupDownload>
    ): VerifiedBackupDownload? = records.firstOrNull {
        it.backupId == id && it.size == size && it.sha256.equals(sha256, true)
    }

    /**
     * Lógica pura de confirmación: nunca automática; o hay descarga
     * verificada registrada en este teléfono, o confirmación manual
     * explícita reforzada. Confirmado/no disponible no se reconfirma.
     */
    fun confirmGate(records: Collection<VerifiedBackupDownload>): BackupConfirmGate = when {
        isConfirmed -> BackupConfirmGate.ALREADY_CONFIRMED
        status == BackupStatus.UNAVAILABLE -> BackupConfirmGate.UNAVAILABLE
        isVerifiedOnThisPhone(records) -> BackupConfirmGate.VERIFIED_ON_THIS_PHONE
        else -> BackupConfirmGate.MANUAL_ONLY
    }

    companion object {
        const val MAX_PACKAGE_BYTES = 2L * 1024 * 1024 * 1024 * 1024 // 2 TiB, cordura
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val FILENAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,191}\\.tar\\.gz$")
        private val CONFIRMED_STATUSES = setOf("confirmed", "done", "completed")
        private val UNAVAILABLE_STATUSES =
            setOf("missing", "unavailable", "expired", "deleted", "purged")

        fun fromMap(map: Map<String, Any?>): BackupPackage = BackupPackage(
            id = map.string("id"),
            filename = map.string("filename"),
            size = map.long("size"),
            // El serializer actual usa "sha256"; se acepta también el nombre interno.
            sha256 = map.string("sha256", map.string("package_sha256")).lowercase(),
            fileCount = map.long("file_count"),
            createdAtSec = map.long("created_at"),
            confirmedAtSec = map.nullableLong("confirmed_at"),
            serverStatus = map.nullableString("status"),
            packageAvailable = when (val raw = map["package_available"]) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                else -> null // ausente o nulo (servidor viejo): desconocido
            }
        )

        fun fromJson(json: JSONObject): BackupPackage = fromMap(json.toMap())

        /** Lista de `GET /api/backups` -> {"backups":[...]}. */
        fun listFromMap(map: Map<String, Any?>): List<BackupPackage> {
            val raw = map["backups"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { item ->
                @Suppress("UNCHECKED_CAST")
                (item as? Map<String, Any?>)?.let(BackupPackage::fromMap)
            }
        }

        fun listFromJson(json: JSONObject): List<BackupPackage> = listFromMap(json.toMap())
    }
}

/** Resultado de una descarga en streaming: bytes escritos y su SHA-256. */
data class BackupDownloadResult(val bytes: Long, val sha256: String) {
    /** Null si la descarga coincide en tamaño y hash con el paquete. */
    fun verificationError(pkg: BackupPackage): String? = when {
        bytes != pkg.size ->
            "tamaño descargado $bytes bytes, esperado ${pkg.size} bytes"
        !sha256.equals(pkg.sha256, ignoreCase = true) ->
            "SHA-256 descargado ${sha256.take(12)}…, esperado ${pkg.shortSha256}…"
        else -> null
    }
}

/**
 * Registro local (no secreto) de una descarga verificada en este teléfono.
 * Permite confirmar después de copiar el paquete fuera, aunque se cierre la
 * app. Solo guarda id/tamaño/hash y el nombre visible del destino SAF,
 * nunca la URI completa ni la frase de paso.
 */
data class VerifiedBackupDownload(
    val backupId: String,
    val sha256: String,
    val size: Long,
    val destinationName: String,
    val verifiedAtSec: Long
) {
    companion object {
        const val MAX_RECORDS = 50

        /** Inserta/actualiza por id, más recientes primero, con tope. */
        fun upsert(
            records: List<VerifiedBackupDownload>,
            record: VerifiedBackupDownload
        ): List<VerifiedBackupDownload> =
            (listOf(record) + records.filter { it.backupId != record.backupId })
                .take(MAX_RECORDS)

        /** Codificación pura para SharedPreferences (tab-separado, escapado). */
        fun encodeAll(records: List<VerifiedBackupDownload>): String =
            records.joinToString("\n") { record ->
                listOf(
                    record.backupId, record.sha256.lowercase(), record.size.toString(),
                    record.destinationName, record.verifiedAtSec.toString()
                ).joinToString("\t") { escape(it) }
            }

        fun decodeAll(text: String): List<VerifiedBackupDownload> =
            text.lineSequence().mapNotNull { line ->
                val fields = line.split("\t").map { unescape(it) }
                if (fields.size != 5) return@mapNotNull null
                val size = fields[2].toLongOrNull() ?: return@mapNotNull null
                val verifiedAt = fields[4].toLongOrNull() ?: return@mapNotNull null
                if (fields[0].isBlank()) return@mapNotNull null
                VerifiedBackupDownload(fields[0], fields[1], size, fields[3], verifiedAt)
            }.toList()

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

/**
 * Borrado masivo (v1.10.0) contra el contrato real del servidor 1.8.0:
 *
 * - `GET  /api/trash` -> {trashed_files, logical_bytes,
 *   trash_only_physical_bytes, oldest_deleted_at, newest_deleted_at,
 *   oldest_age_seconds, generated_at,
 *   retention:{auto_purge:false, mode:"manual"}}
 * - `GET  /api/stats` -> vivos en {files, logical_bytes} y papelera en
 *   {trashed_files, trashed_logical_bytes, trashed_only_physical_bytes,
 *   trashed_oldest_deleted_at, trashed_newest_deleted_at,
 *   trash_auto_purge:false}
 * - `POST /api/files/bulk/trash|restore|purge` con cuerpo
 *   `{"confirm":true}` (el servidor rechaza con 400 cualquier
 *   scope/filtro). Respuesta: {action, affected_files, logical_bytes,
 *   live_files, live_logical_bytes, trashed_files,
 *   trashed_logical_bytes, ...}; purga añade physical_bytes_freed /
 *   total_bytes_freed. Scope drive, idempotente (0 afectados = 200).
 *
 * Auth: Bearer (token de dispositivo). Sin auto-purga. El cliente
 * NUNCA degrada a un bucle de operaciones individuales.
 */
enum class BulkAction(val segment: String) {
    TRASH_ALL("trash"),
    RESTORE_ALL("restore"),
    PURGE_TRASH("purge")
}

/** Recuentos previos a una acción masiva; null = servidor no lo declara. */
data class BulkSummary(
    val liveCount: Long? = null,
    val liveBytes: Long? = null,
    val trashedCount: Long? = null,
    val trashedBytes: Long? = null,
    /** Bytes de objetos presentes solo en la papelera (lo que libera vaciar). */
    val trashOnlyPhysicalBytes: Long? = null,
    val oldestDeletedAtSec: Long? = null,
    val newestDeletedAtSec: Long? = null,
    /** Retención declarada por el servidor; false = manual, sin auto-purga. */
    val autoPurge: Boolean? = null,
    /** True si el recuento local por paginación se cortó por seguridad. */
    val truncated: Boolean = false
) {
    fun countFor(action: BulkAction): Long? = when (action) {
        BulkAction.TRASH_ALL -> liveCount
        BulkAction.RESTORE_ALL, BulkAction.PURGE_TRASH -> trashedCount
    }

    fun bytesFor(action: BulkAction): Long? = when (action) {
        BulkAction.TRASH_ALL -> liveBytes
        BulkAction.RESTORE_ALL, BulkAction.PURGE_TRASH -> trashedBytes
    }

    /** Combina /api/trash (papelera) con /api/stats (vivos); manda trash. */
    fun mergedWithStats(stats: BulkSummary): BulkSummary = copy(
        liveCount = liveCount ?: stats.liveCount,
        liveBytes = liveBytes ?: stats.liveBytes,
        trashedCount = trashedCount ?: stats.trashedCount,
        trashedBytes = trashedBytes ?: stats.trashedBytes,
        trashOnlyPhysicalBytes =
            trashOnlyPhysicalBytes ?: stats.trashOnlyPhysicalBytes,
        oldestDeletedAtSec = oldestDeletedAtSec ?: stats.oldestDeletedAtSec,
        newestDeletedAtSec = newestDeletedAtSec ?: stats.newestDeletedAtSec,
        autoPurge = autoPurge ?: stats.autoPurge
    )

    companion object {
        /** GET /api/trash: logical_bytes es de la papelera, no de vivos. */
        fun fromTrashMap(map: Map<String, Any?>): BulkSummary {
            @Suppress("UNCHECKED_CAST")
            val retention = map["retention"] as? Map<String, Any?>
            return BulkSummary(
                trashedCount = map.firstLong("trashed_files"),
                trashedBytes = map.firstLong("logical_bytes"),
                trashOnlyPhysicalBytes =
                    map.firstLong("trash_only_physical_bytes"),
                oldestDeletedAtSec = map.firstLong("oldest_deleted_at")
                    ?.takeIf { it > 0 },
                newestDeletedAtSec = map.firstLong("newest_deleted_at")
                    ?.takeIf { it > 0 },
                autoPurge = retention?.get("auto_purge") as? Boolean
            )
        }

        /** GET /api/stats: files/logical_bytes son los vivos. */
        fun fromStatsMap(map: Map<String, Any?>): BulkSummary = BulkSummary(
            liveCount = map.firstLong("files"),
            liveBytes = map.firstLong("logical_bytes"),
            trashedCount = map.firstLong("trashed_files"),
            trashedBytes = map.firstLong("trashed_logical_bytes"),
            trashOnlyPhysicalBytes =
                map.firstLong("trashed_only_physical_bytes"),
            oldestDeletedAtSec = map.firstLong("trashed_oldest_deleted_at")
                ?.takeIf { it > 0 },
            newestDeletedAtSec = map.firstLong("trashed_newest_deleted_at")
                ?.takeIf { it > 0 },
            autoPurge = map["trash_auto_purge"] as? Boolean
        )

        fun fromTrashJson(json: JSONObject): BulkSummary =
            fromTrashMap(json.toMap())

        fun fromStatsJson(json: JSONObject): BulkSummary =
            fromStatsMap(json.toMap())
    }
}

/** Resultado de una acción masiva; campos ausentes = desconocidos. */
data class BulkResult(
    val action: BulkAction,
    val affectedFiles: Long? = null,
    val logicalBytes: Long? = null,
    val liveFiles: Long? = null,
    val liveLogicalBytes: Long? = null,
    val trashedFiles: Long? = null,
    val trashedLogicalBytes: Long? = null,
    /** Solo purga: bytes físicos liberados (objetos / total con derivados). */
    val physicalBytesFreed: Long? = null,
    val totalBytesFreed: Long? = null
) {
    companion object {
        fun fromMap(action: BulkAction, map: Map<String, Any?>): BulkResult =
            BulkResult(
                action = action,
                affectedFiles = map.firstLong("affected_files"),
                logicalBytes = map.firstLong("logical_bytes"),
                liveFiles = map.firstLong("live_files"),
                liveLogicalBytes = map.firstLong("live_logical_bytes"),
                trashedFiles = map.firstLong("trashed_files"),
                trashedLogicalBytes = map.firstLong("trashed_logical_bytes"),
                physicalBytesFreed = map.firstLong("physical_bytes_freed"),
                totalBytesFreed = map.firstLong("total_bytes_freed")
            )

        fun fromJson(action: BulkAction, json: JSONObject): BulkResult =
            fromMap(action, json.toMap())
    }
}

private fun Map<String, Any?>.firstLong(vararg keys: String): Long? {
    for (key in keys) {
        val value = (this[key] as? Number)?.toLong()
        if (value != null) return value
    }
    return null
}

/** Textos y reglas puras del borrado masivo (testeables sin Android). */
object BulkLogic {
    /** Palabra que hay que escribir para vaciar la papelera. */
    const val PURGE_CONFIRM_WORD = "VACIAR"

    fun purgeConfirmed(input: String): Boolean =
        input.trim().uppercase() == PURGE_CONFIRM_WORD

    fun filesText(count: Long?): String = when (count) {
        null -> "un número desconocido de archivos"
        1L -> "1 archivo"
        else -> "$count archivos"
    }

    /** Antigüedad legible del elemento más viejo de la papelera. */
    fun trashAgeText(oldestDeletedAtSec: Long?, nowSec: Long): String? {
        val oldest = oldestDeletedAtSec?.takeIf { it > 0 } ?: return null
        val elapsed = (nowSec - oldest).coerceAtLeast(0)
        val days = elapsed / 86_400
        val hours = (elapsed % 86_400) / 3_600
        val minutes = (elapsed % 3_600) / 60
        val age = when {
            days >= 2 -> "hace $days días"
            days == 1L -> "hace 1 día"
            hours >= 2 -> "hace $hours horas"
            hours == 1L -> "hace 1 hora"
            minutes >= 2 -> "hace $minutes minutos"
            minutes == 1L -> "hace 1 minuto"
            else -> "hace menos de un minuto"
        }
        return "El más antiguo entró en la papelera $age."
    }

    /** ¿La acción no tiene nada que hacer según el recuento conocido? */
    fun isEmpty(action: BulkAction, summary: BulkSummary): Boolean =
        summary.countFor(action) == 0L
}

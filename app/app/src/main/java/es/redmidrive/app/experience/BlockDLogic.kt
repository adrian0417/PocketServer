package es.redmidrive.app.experience

import es.redmidrive.app.DriveFile
import kotlin.random.Random

/**
 * Lógica pura del bloque D (v1.45.0): recuerdos y álbumes
 * inteligentes editables, personas opt-in solo locales, música
 * (cola/carátulas/offline), documentos y mapa de nodos simple.
 * Sin Android: parseo de mapas del servidor y reglas de cola
 * testeables en JVM.
 */

private fun Map<String, Any?>.s(key: String): String =
    this[key]?.toString() ?: ""

private fun Map<String, Any?>.l(key: String): Long =
    (this[key] as? Number)?.toLong() ?: 0L

private fun Map<String, Any?>.b(key: String): Boolean =
    this[key] == true

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.mapOf(key: String):
    Map<String, Any?> =
    (this[key] as? Map<String, Any?>) ?: emptyMap()

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.maps(key: String): List<Map<String, Any?>> =
    (this[key] as? List<*>)?.filterIsInstance<Map<String, Any?>>()
        ?: emptyList()

data class MemoryCard(
    val key: String, val title: String, val subtitle: String,
    val fileCount: Long, val coverFileId: String?,
    val state: String, val rule: Map<String, Any?>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): MemoryCard = MemoryCard(
            key = map.s("key"), title = map.s("title"),
            subtitle = map.s("subtitle"),
            fileCount = map.l("file_count"),
            coverFileId = map["cover_file_id"]?.toString(),
            state = map.s("state").ifEmpty { "visible" },
            rule = map.mapOf("rule")
        )
    }
}

data class SmartAlbumCard(
    val id: String, val name: String, val description: String,
    val fileCount: Long, val coverFileId: String?,
    val enabled: Boolean, val permission: String,
    val rule: Map<String, Any?>, val spaceId: String
) {
    val ruleLabel: String get() = BlockDLogic.ruleLabel(rule)

    companion object {
        fun fromMap(map: Map<String, Any?>): SmartAlbumCard =
            SmartAlbumCard(
                id = map.s("id"), name = map.s("name"),
                description = map.s("description"),
                fileCount = map.l("file_count"),
                coverFileId = map["cover_file_id"]?.toString(),
                enabled = map.b("enabled"),
                permission = map.s("my_permission"),
                rule = map.mapOf("rule"),
                spaceId = map.s("space_id")
            )
    }
}

data class PersonCard(
    val id: String, val name: String, val fileCount: Long,
    val coverFileId: String?, val permission: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): PersonCard = PersonCard(
            id = map.s("id"), name = map.s("name"),
            fileCount = map.l("file_count"),
            coverFileId = map["cover_file_id"]?.toString(),
            permission = map.s("my_permission")
        )
    }
}

data class PeopleStatus(
    val enabled: Boolean, val peopleCount: Long,
    val taggedFiles: Long, val reason: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): PeopleStatus =
            PeopleStatus(
                enabled = map.b("enabled"),
                peopleCount = map.l("people_count"),
                taggedFiles = map.l("tagged_files"),
                reason = map.s("reason")
            )
    }
}

data class Track(
    val file: DriveFile, val title: String, val artist: String,
    val album: String, val trackNo: Long?, val year: Long?,
    val genre: String, val durationMs: Long?,
    val hasCover: Boolean, val playCount: Long,
    val lastPositionMs: Long
) {
    val subtitle: String
        get() = listOf(artist, album).filter { it.isNotBlank() }
            .joinToString(" · ").ifEmpty { "Sin clasificar" }

    companion object {
        fun fromMap(map: Map<String, Any?>): Track = Track(
            file = DriveFile.fromMap(map),
            title = map.s("title").ifEmpty {
                map.s("name").substringBeforeLast('.')
            },
            artist = map.s("artist"), album = map.s("album"),
            trackNo = (map["track_no"] as? Number)?.toLong(),
            year = (map["year"] as? Number)?.toLong(),
            genre = map.s("genre"),
            durationMs = (map["duration_ms"] as? Number)?.toLong(),
            hasCover = map.b("has_cover"),
            playCount = map.l("play_count"),
            lastPositionMs = map.l("last_position_ms")
        )

        fun listFrom(map: Map<String, Any?>, key: String = "tracks"):
            List<Track> = map.maps(key).map(::fromMap)
                .filter { it.file.id.isNotEmpty() }
    }
}

data class PlaylistCard(
    val id: String, val name: String, val trackCount: Long,
    val totalBytes: Long, val permission: String,
    val tracks: List<Track> = emptyList()
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): PlaylistCard =
            PlaylistCard(
                id = map.s("id"), name = map.s("name"),
                trackCount = map.l("track_count"),
                totalBytes = map.l("total_bytes"),
                permission = map.s("my_permission"),
                tracks = Track.listFrom(map)
            )
    }
}

data class DocumentCard(
    val file: DriveFile, val editable: Boolean, val kind: String,
    val bookmarks: List<Pair<Long, String>>
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): DocumentCard =
            DocumentCard(
                file = DriveFile.fromMap(map),
                editable = map.b("editable"),
                kind = map.s("kind"),
                bookmarks = map.maps("bookmarks").map {
                    it.l("page") to it.s("note")
                }
            )
    }
}

data class NodeCard(
    val name: String, val isSelf: Boolean, val online: Boolean,
    val healthLabel: String, val freeBytes: Long?,
    val totalBytes: Long?, val usedRatio: Double?,
    val batteryPercent: Long?, val temperatureC: Double?,
    val version: String
) {
    companion object {
        fun fromMap(map: Map<String, Any?>): NodeCard = NodeCard(
            name = map.s("name").ifEmpty { "Nodo" },
            isSelf = map.b("is_self"), online = map.b("online"),
            healthLabel = map.s("health_label"),
            freeBytes = (map["free_bytes"] as? Number)?.toLong(),
            totalBytes = (map["total_bytes"] as? Number)?.toLong(),
            usedRatio = (map["used_ratio"] as? Number)?.toDouble(),
            batteryPercent =
                (map["battery_percent"] as? Number)?.toLong(),
            temperatureC =
                (map["temperature_c"] as? Number)?.toDouble(),
            version = map.s("version")
        )
    }
}

enum class RepeatMode(val wire: String, val label: String) {
    OFF("off", "Sin repetir"), ALL("all", "Repetir cola"),
    ONE("one", "Repetir pista");

    fun next(): RepeatMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromWire(wire: String): RepeatMode =
            entries.firstOrNull { it.wire == wire } ?: OFF
    }
}

/** Cola de reproducción pura: siguiente/anterior/aleatorio/repetir. */
data class PlayQueue(
    val tracks: List<Track> = emptyList(),
    val index: Int = 0,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF
) {
    val current: Track? get() = tracks.getOrNull(index)
    val isEmpty: Boolean get() = tracks.isEmpty()

    /** Índice al terminar una pista, o null si la cola se acaba. */
    fun onCompletion(random: Random = Random.Default): Int? = when {
        tracks.isEmpty() -> null
        repeat == RepeatMode.ONE -> index
        shuffle && tracks.size > 1 -> {
            var next = random.nextInt(tracks.size)
            if (next == index) next = (next + 1) % tracks.size
            next
        }
        index + 1 < tracks.size -> index + 1
        repeat == RepeatMode.ALL -> 0
        else -> null
    }

    fun nextIndex(random: Random = Random.Default): Int? = when {
        tracks.isEmpty() -> null
        shuffle && tracks.size > 1 -> onCompletion(random)
        index + 1 < tracks.size -> index + 1
        repeat == RepeatMode.ALL -> 0
        else -> null
    }

    fun previousIndex(positionMs: Long): Int? = when {
        tracks.isEmpty() -> null
        // Como los reproductores de siempre: si ya suena un rato,
        // «anterior» reinicia la pista actual.
        positionMs > 3_000 -> index
        index > 0 -> index - 1
        repeat == RepeatMode.ALL -> tracks.lastIndex
        else -> index
    }

    fun moved(from: Int, to: Int): PlayQueue {
        if (from !in tracks.indices || to !in tracks.indices) {
            return this
        }
        val list = tracks.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        val newIndex = when (index) {
            from -> to
            in minOf(from, to)..maxOf(from, to) ->
                if (from < to) index - 1 else index + 1
            else -> index
        }
        return copy(tracks = list, index = newIndex)
    }

    fun removed(at: Int): PlayQueue {
        if (at !in tracks.indices) return this
        val list = tracks.filterIndexed { i, _ -> i != at }
        return copy(
            tracks = list,
            index = index.coerceAtMost(maxOf(0, list.lastIndex))
        )
    }

    fun payload(positionMs: Long): Map<String, Any?> = mapOf(
        "file_ids" to tracks.map { it.file.id },
        "current_index" to index,
        "position_ms" to positionMs,
        "shuffle" to shuffle,
        "repeat_mode" to repeat.wire
    )
}

object BlockDLogic {
    const val PEOPLE_EXPLANATION =
        "Personas es opt-in y solo local: desactivado por defecto, " +
            "sin reconocimiento facial y sin plantillas " +
            "biométricas. Solo guardas nombres que escribes tú y " +
            "fotos que marcas a mano en este nodo; nada se sube, " +
            "se replica ni entra en copias. Borrarlo todo es un " +
            "toque."

    /** Presets de regla para crear álbumes inteligentes sin teclear. */
    val RULE_PRESETS: List<Pair<String, Map<String, Any?>>> = listOf(
        "Favoritas" to mapOf(
            "kind" to "favorites", "media_type" to "image"),
        "Últimos 30 días" to mapOf(
            "kind" to "recent", "days" to 30, "media_type" to "image"),
        "Fotos en movimiento" to mapOf("kind" to "motion"),
        "Vídeos" to mapOf(
            "kind" to "media_type", "media_type" to "video"),
        "Este año" to mapOf(
            "kind" to "year",
            "year" to java.util.Calendar.getInstance()
                .get(java.util.Calendar.YEAR),
            "media_type" to "image")
    )

    fun ruleLabel(rule: Map<String, Any?>): String {
        val kind = rule["kind"]?.toString() ?: "all"
        val media = when (rule["media_type"]?.toString()) {
            "image" -> "fotos"; "video" -> "vídeos"
            "audio" -> "audio"; "document" -> "documentos"
            "motion" -> "fotos en movimiento"; else -> "archivos"
        }
        return when (kind) {
            "favorites" -> "$media favoritos"
            "recent" -> "$media de los últimos ${rule["days"]} días"
            "on_this_day" -> "$media de un día como hoy"
            "month" -> "$media de ${rule["month"]}/${rule["year"]}"
            "year" -> "$media de ${rule["year"]}"
            "folder" -> "$media de una carpeta"
            "album" -> "$media de un álbum"
            "tag" -> "$media con etiqueta «${rule["label"]}»"
            "auto_label" -> "$media: ${rule["label"]}"
            "motion" -> "fotos en movimiento"
            "person" -> "$media de una persona"
            "media_type" -> media
            else -> "toda la biblioteca visible"
        }
    }

    fun nodeSummary(map: Map<String, Any?>): String {
        @Suppress("UNCHECKED_CAST")
        val summary = (map["summary"] as? Map<String, Any?>)
            ?: return "Sin datos de nodos"
        val headline = summary.s("headline")
        val detail = summary.s("detail")
        return listOf(headline, detail).filter { it.isNotBlank() }
            .joinToString("\n")
    }

    fun replicasLabel(map: Map<String, Any?>): String {
        @Suppress("UNCHECKED_CAST")
        val replicas = (map["replicas"] as? Map<String, Any?>)
            ?: return ""
        return replicas.s("plain")
    }

    fun nodes(map: Map<String, Any?>): List<NodeCard> =
        map.maps("nodes").map(NodeCard::fromMap)

    fun memories(map: Map<String, Any?>): List<MemoryCard> =
        map.maps("memories").map(MemoryCard::fromMap)

    fun smartAlbums(map: Map<String, Any?>): List<SmartAlbumCard> =
        map.maps("smart_albums").map(SmartAlbumCard::fromMap)

    fun people(map: Map<String, Any?>): List<PersonCard> =
        map.maps("people").map(PersonCard::fromMap)

    fun playlists(map: Map<String, Any?>): List<PlaylistCard> =
        map.maps("playlists").map(PlaylistCard::fromMap)

    fun documents(map: Map<String, Any?>): List<DocumentCard> =
        map.maps("documents").map(DocumentCard::fromMap)

    /** Agrupa pistas por artista para la biblioteca. */
    fun byArtist(tracks: List<Track>): Map<String, List<Track>> =
        tracks.groupBy { it.artist.ifBlank { "Sin clasificar" } }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)

    fun isEditableDocument(name: String, mime: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("txt", "md", "markdown", "csv", "json",
            "log") || (mime.startsWith("text/") &&
            ext !in setOf("html", "htm", "xml"))
    }
}

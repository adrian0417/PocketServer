package es.redmidrive.app

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import es.redmidrive.app.gallery.TakenAtLogic

/**
 * Catálogo local MediaStore compartido por sincronización, filtros y
 * previsualización de históricos. Una sola pasada por colección; la
 * decisión de qué entra la toman las reglas puras de [UploadFilters].
 *
 * Alcance realista de permisos Android:
 * - Imágenes/vídeos/audio: permisos granulares READ_MEDIA_* (13+) o
 *   READ_EXTERNAL_STORAGE (10-12). Sin permiso, la colección se omite y
 *   se anota en [ScanResult.notes], sin tumbar el resto.
 * - Documentos/comprimidos/otros: colección Files de MediaStore, que en
 *   Android moderno solo devuelve lo que el sistema deja ver a la app
 *   (medios con permiso y archivos propios/descargas visibles). No es un
 *   escaneo de todo el almacenamiento: para cualquier archivo concreto
 *   sigue «Subir archivo…» (SAF), con excepción confirmable si el filtro
 *   lo bloquearía.
 */
object MediaCatalog {

    data class Item(
        val kind: StateDb.MediaKind,
        val mediaId: Long,
        val uri: Uri,
        val name: String,
        val size: Long,
        val modifiedSec: Long,
        val dateAddedSec: Long,
        val mime: String,
        /** Ruta relativa MediaStore (p. ej. DCIM/Camera); "" = raíz. */
        val folder: String,
        /** Fecha de captura elegida (epoch s) o null si no es fiable. */
        val takenAtSec: Long? = null,
        /**
         * Fuente de [takenAtSec]: `mediastore` si vino de DATE_TAKEN
         * (fiable) o `date_modified` si es el fallback DATE_MODIFIED.
         * Nunca se mezclan: la reconciliación decide por esta etiqueta.
         */
        val takenSource: String? = null
    ) {
        fun candidate(alreadyUploaded: Boolean): FilterCandidate =
            FilterCandidate(name, mime, folder, size, alreadyUploaded, kind.name)
    }

    data class ScanResult(
        val items: List<Item>,
        /** Colecciones no leídas y por qué (permiso, error). */
        val notes: List<String>,
        /** Colecciones omitidas por permiso/error en este escaneo. */
        val missingKinds: Set<StateDb.MediaKind> = emptySet()
    ) {
        fun folderStats(): List<LocalFolderStat> {
            // Agrupar por ruta normalizada: MediaStore puede devolver la
            // misma carpeta con distinta capitalización/barra final según
            // la colección, y eso creaba filas duplicadas con estados
            // aparentemente contradictorios.
            val agg = linkedMapOf<String, FolderAgg>()
            for (item in items) {
                val key = UploadFilterLogic.normalizeFolder(item.folder)
                val row = agg.getOrPut(key) {
                    FolderAgg(item.folder.trim('/'))
                }
                row.count++
                row.bytes += item.size
                row.kinds += kindLabel(item.kind)
            }
            return agg.values.map { row ->
                LocalFolderStat(row.path, row.count, row.bytes, row.kinds)
            }.sortedWith(
                compareByDescending<LocalFolderStat> { it.count }
                    .thenBy { it.path.lowercase() }
            )
        }

        /** Formatos descubiertos por categoría, además de los conocidos. */
        fun discoveredFormats(): Map<FormatCategory, Set<String>> {
            val out = mutableMapOf<FormatCategory, MutableSet<String>>()
            for (item in items) {
                val category = UploadFilterLogic.categoryOf(item.name, item.mime)
                val format = UploadFilterLogic.formatOf(item.name, item.mime)
                if (format.isNotEmpty()) {
                    out.getOrPut(category) { mutableSetOf() } += format
                }
            }
            return out
        }
    }

    private class FolderAgg(val path: String) {
        var count = 0
        var bytes = 0L
        val kinds = linkedSetOf<String>()
    }

    fun kindLabel(kind: StateDb.MediaKind): String = when (kind) {
        StateDb.MediaKind.IMAGE -> "fotos"
        StateDb.MediaKind.VIDEO -> "vídeos"
        StateDb.MediaKind.AUDIO -> "audio"
        StateDb.MediaKind.FILE -> "archivos"
    }

    /**
     * Escanea las colecciones pedidas. [sinceSecByKind] acota por
     * DATE_ADDED cuando el histórico de ese tipo no está incluido; un
     * valor 0 o ausente significa sin corte (todo el histórico visible).
     */
    fun scan(
        context: Context,
        kinds: Set<StateDb.MediaKind>,
        sinceSecByKind: Map<StateDb.MediaKind, Long> = emptyMap()
    ): ScanResult {
        val items = mutableListOf<Item>()
        val notes = mutableListOf<String>()
        val missingKinds = linkedSetOf<StateDb.MediaKind>()
        for (kind in kinds) {
            val collection = collectionFor(kind)
            val since = sinceSecByKind[kind] ?: 0L
            val scanned = scanCollection(
                context, kind, collection, since,
                defaultMime = defaultMime(kind)
            )
            if (scanned == null) {
                missingKinds += kind
                notes += "Sin acceso a ${kindLabel(kind)}: " +
                    "revisa el permiso en Sincronización → Permisos."
            } else {
                items += scanned
            }
        }
        return ScanResult(
            items.sortedBy { it.dateAddedSec },
            notes,
            missingKinds
        )
    }

    /** Columna DATE_TAKEN (ms desde epoch); fiable en imágenes/vídeos. */
    private const val DATE_TAKEN_COLUMN = "datetaken"

    /** URI MediaStore de un ítem conocido por tipo+id (verificación). */
    fun uriFor(kind: StateDb.MediaKind, mediaId: Long): Uri =
        ContentUris.withAppendedId(collectionFor(kind), mediaId)

    private fun collectionFor(kind: StateDb.MediaKind): Uri = when (kind) {
        StateDb.MediaKind.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        StateDb.MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        StateDb.MediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        StateDb.MediaKind.FILE -> MediaStore.Files.getContentUri("external")
    }

    private fun defaultMime(kind: StateDb.MediaKind): String = when (kind) {
        StateDb.MediaKind.IMAGE -> "image/jpeg"
        StateDb.MediaKind.VIDEO -> "video/mp4"
        StateDb.MediaKind.AUDIO -> "audio/mpeg"
        StateDb.MediaKind.FILE -> "application/octet-stream"
    }

    fun defaultFolder(kind: StateDb.MediaKind): String = when (kind) {
        StateDb.MediaKind.IMAGE -> "Fotos"
        StateDb.MediaKind.VIDEO -> "Vídeos"
        StateDb.MediaKind.AUDIO -> "Audio"
        StateDb.MediaKind.FILE -> "Archivos"
    }

    /**
     * Una colección; null si no hay permiso/acceso. En Files se excluyen
     * los tipos media (ya van por su colección) para no duplicar.
     */
    private fun scanCollection(
        context: Context,
        kind: StateDb.MediaKind,
        collection: Uri,
        sinceSec: Long,
        defaultMime: String
    ): List<Item>? {
        val baseProjection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        // DATE_TAKEN (ms) es fiable en imágenes/vídeos; en audio/archivos
        // se intenta también (la tabla subyacente puede exponerla) y solo
        // entonces su fecha cuenta como captura. Algunas ROM no exponen
        // la columna: si la consulta la rechaza se reintenta sin ella y
        // la fecha cae a DATE_MODIFIED etiquetado (TakenAtLogic).
        val projection = baseProjection + DATE_TAKEN_COLUMN
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (sinceSec > 0) {
            clauses += "${MediaStore.MediaColumns.DATE_ADDED} >= ?"
            args += sinceSec.toString()
        }
        if (kind == StateDb.MediaKind.FILE) {
            // Solo no-media: documentos, comprimidos y resto visible.
            clauses += "${MediaStore.Files.FileColumns.MEDIA_TYPE} NOT IN (?, ?, ?)"
            args += MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString()
            args += MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
            args += MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO.toString()
        }
        val selection = clauses.takeIf { it.isNotEmpty() }
            ?.joinToString(" AND ")
        fun query(columns: Array<String>) = context.contentResolver.query(
            collection, columns, selection,
            args.takeIf { it.isNotEmpty() }?.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )
        val cursor = try {
            query(projection)
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            // ROM sin DATE_TAKEN (o sin alguna columna en Files): un
            // reintento sin la columna opcional; si también falla, sin
            // datos fiables se omite la colección y se anota. La
            // excepción exacta varía por ROM (IllegalArgument/SQLite).
            try {
                query(baseProjection)
            } catch (retry: Exception) {
                null
            }
        }
        cursor ?: return null
        val items = mutableListOf<Item>()
        cursor.use {
            val idCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val addedCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val pathCol = it.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            // getColumnIndex (no OrThrow): -1 si la ROM no la expone.
            val takenCol = it.getColumnIndex(DATE_TAKEN_COLUMN)
            val nowSec = System.currentTimeMillis() / 1000
            while (it.moveToNext()) {
                val id = it.getLong(idCol)
                val size = it.getLong(sizeCol)
                if (size <= 0) continue
                val relativePath = if (pathCol >= 0) {
                    it.getString(pathCol)?.trim('/') ?: ""
                } else {
                    ""
                }
                val dated = TakenAtLogic.fromMediaStoreDated(
                    dateTakenMs = if (takenCol >= 0 && !it.isNull(takenCol)) {
                        it.getLong(takenCol)
                    } else {
                        null
                    },
                    dateModifiedSec = it.getLong(modifiedCol),
                    nowSec = nowSec
                )
                items += Item(
                    kind = kind,
                    mediaId = id,
                    uri = ContentUris.withAppendedId(collection, id),
                    name = it.getString(nameCol) ?: "archivo-$id",
                    size = size,
                    modifiedSec = it.getLong(modifiedCol),
                    dateAddedSec = it.getLong(addedCol),
                    mime = it.getString(mimeCol) ?: defaultMime,
                    folder = relativePath,
                    takenAtSec = dated?.takenAtSec,
                    takenSource = dated?.source
                )
            }
        }
        return items
    }
}

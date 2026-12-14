package es.redmidrive.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Estado local de subidas, para no resubir y para reanudar una subida
 * interrumpida (se guarda el upload_id del servidor).
 *
 * - `media_state`: fotos y vídeos de MediaStore. Identidad = tipo +
 *   MediaStore._ID + tamaño + fecha de modificación (los _ID de imágenes
 *   y vídeos pueden coincidir entre colecciones).
 * - `manual_queue`: archivos elegidos con SAF («Subir archivo»), con su
 *   URI persistente, carpeta destino y progreso; sobrevive a reinicios.
 * - `hash_cache` (v1.15.0): SHA-256 por tipo+id+tamaño+mtime para el
 *   escaneo de «Liberar espacio», sin marcar nada como subido.
 * - `media_state.freed_at_ms` (v1.15.0): cuándo salió el original del
 *   teléfono tras verificarlo en el servidor; el registro queda DONE para
 *   que, si se restaura de la papelera del sistema, la sincronización
 *   no lo resuba (y el servidor deduplicaría por hash en todo caso).
 */
class StateDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    enum class Status { PENDING, UPLOADING, DONE, ERROR }

    enum class MediaKind { IMAGE, VIDEO, AUDIO, FILE }

    data class Record(
        val mediaId: Long,
        val size: Long,
        val modifiedSec: Long,
        val status: Status,
        val sha256: String?,
        val uploadId: String?,
        val name: String,
        val error: String?,
        val updatedAtMs: Long,
        val kind: MediaKind = MediaKind.IMAGE,
        /** Cuándo se liberó el original local (v1.15.0); null = presente. */
        val freedAtMs: Long? = null
    )

    data class ManualItem(
        val id: Long,
        val uri: String,
        val name: String,
        val mime: String,
        val size: Long?,
        /** Carpeta destino existente; null = raíz del Drive. */
        val folderId: String?,
        val folderLabel: String,
        val status: Status,
        val sha256: String?,
        val uploadId: String?,
        val progressBytes: Long,
        val error: String?,
        val createdAtMs: Long,
        val updatedAtMs: Long,
        /** Fecha de captura SAF (epoch s) o null; viaja en la subida. */
        val takenAtSec: Long? = null,
        /** Nueva versión explícita de este archivo (v1.20.0). */
        val versionOfFileId: String? = null,
        /** Álbum destino lógico (v1.22.0); null = sin álbum. */
        val albumId: String? = null,
        val albumLabel: String? = null
    )

    override fun onCreate(db: SQLiteDatabase) {
        createMediaTable(db)
        createManualTable(db)
        createHashCacheTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // v1 -> v2: media_state gana `kind` (clave compuesta) y aparece
            // la cola manual. Los registros de fotos se conservan como IMAGE.
            db.execSQL("ALTER TABLE media_state RENAME TO media_state_v1")
            createMediaTable(db)
            db.execSQL(
                """
                INSERT INTO media_state(kind, media_id, size, modified_sec, status,
                    sha256, upload_id, name, error, updated_at_ms)
                SELECT 'IMAGE', media_id, size, modified_sec, status,
                    sha256, upload_id, name, error, updated_at_ms
                FROM media_state_v1
                """.trimIndent()
            )
            db.execSQL("DROP TABLE media_state_v1")
            createManualTable(db)
        }
        if (oldVersion == 2) {
            // v2 -> v3: la cola manual guarda taken_at (captura SAF).
            // Los registros DONE/pendientes se conservan tal cual.
            db.execSQL(
                "ALTER TABLE manual_queue ADD COLUMN taken_at_sec INTEGER"
            )
        }
        if (oldVersion in 2..3) {
            // v3 -> v4: marca de original liberado. Desde v1 la tabla
            // recreada arriba ya nace con la columna, sin ALTER.
            db.execSQL(
                "ALTER TABLE media_state ADD COLUMN freed_at_ms INTEGER"
            )
        }
        if (oldVersion < 4) {
            createHashCacheTable(db)
        }
        if (oldVersion in 2..4) {
            // v5: cola manual con destino de nueva versión.
            db.execSQL(
                "ALTER TABLE manual_queue " +
                    "ADD COLUMN version_of_file_id TEXT")
        }
        if (oldVersion in 2..5) {
            // v6 (v1.22.0): álbum destino en la cola manual. Se
            // reconstruye la tabla para que la identidad única pase a
            // uri+carpeta+álbum+versión; las filas existentes se
            // conservan tal cual con album_id NULL (sin álbum), con
            // su sha/upload_id/progreso para reanudar subidas en
            // curso. Desde v1 la tabla ya nace con el esquema nuevo.
            db.execSQL(
                "ALTER TABLE manual_queue RENAME TO manual_queue_v5")
            createManualTable(db)
            db.execSQL(
                """
                INSERT INTO manual_queue(id, uri, name, mime, size,
                    folder_id, folder_label, status, sha256, upload_id,
                    progress_bytes, error, created_at_ms, updated_at_ms,
                    taken_at_sec, version_of_file_id, album_id,
                    album_label)
                SELECT id, uri, name, mime, size, folder_id,
                    folder_label, status, sha256, upload_id,
                    progress_bytes, error, created_at_ms, updated_at_ms,
                    taken_at_sec, version_of_file_id, NULL, NULL
                FROM manual_queue_v5
                """.trimIndent()
            )
            db.execSQL("DROP TABLE manual_queue_v5")
        }
    }

    private fun createMediaTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE media_state (
                kind TEXT NOT NULL DEFAULT 'IMAGE',
                media_id INTEGER NOT NULL,
                size INTEGER NOT NULL,
                modified_sec INTEGER NOT NULL,
                status TEXT NOT NULL,
                sha256 TEXT,
                upload_id TEXT,
                name TEXT NOT NULL DEFAULT '',
                error TEXT,
                updated_at_ms INTEGER NOT NULL,
                freed_at_ms INTEGER,
                PRIMARY KEY (kind, media_id)
            )
            """.trimIndent()
        )
    }

    private fun createManualTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS manual_queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uri TEXT NOT NULL,
                name TEXT NOT NULL,
                mime TEXT NOT NULL,
                size INTEGER,
                folder_id TEXT,
                folder_label TEXT NOT NULL DEFAULT 'Raíz',
                status TEXT NOT NULL,
                sha256 TEXT,
                upload_id TEXT,
                progress_bytes INTEGER NOT NULL DEFAULT 0,
                error TEXT,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                taken_at_sec INTEGER,
                version_of_file_id TEXT,
                album_id TEXT,
                album_label TEXT,
                UNIQUE(uri, folder_id, album_id, version_of_file_id)
            )
            """.trimIndent()
        )
    }

    private fun createHashCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS hash_cache (
                kind TEXT NOT NULL,
                media_id INTEGER NOT NULL,
                size INTEGER NOT NULL,
                modified_sec INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (kind, media_id)
            )
            """.trimIndent()
        )
    }

    // ---- MediaStore (fotos/vídeos) ----

    fun get(mediaId: Long, kind: MediaKind = MediaKind.IMAGE): Record? {
        readableDatabase.query(
            TABLE, null, "kind = ? AND media_id = ?",
            arrayOf(kind.name, mediaId.toString()), null, null, null
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toRecord() else null
        }
    }

    fun upsert(record: Record) {
        writableDatabase.insertWithOnConflict(
            TABLE, null, record.toValues(), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun recent(limit: Int = 10): List<Record> {
        val out = mutableListOf<Record>()
        readableDatabase.query(
            TABLE, null, null, null, null, null, "updated_at_ms DESC", limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toRecord()
        }
        return out
    }

    /** Todos los registros MediaStore (reconciliación taken_at por SHA). */
    fun allRecords(): List<Record> {
        val out = mutableListOf<Record>()
        readableDatabase.query(
            TABLE, null, null, null, null, null, null
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toRecord()
        }
        return out
    }

    fun countByStatus(status: Status): Int =
        countWhere(TABLE, "status = ?", arrayOf(status.name))

    private fun Record.toValues(): ContentValues = ContentValues().apply {
        put("kind", kind.name)
        put("media_id", mediaId)
        put("size", size)
        put("modified_sec", modifiedSec)
        put("status", status.name)
        put("sha256", sha256)
        put("upload_id", uploadId)
        put("name", name)
        put("error", error)
        put("updated_at_ms", System.currentTimeMillis())
        if (freedAtMs != null) put("freed_at_ms", freedAtMs)
        else putNull("freed_at_ms")
    }

    private fun Cursor.toRecord(): Record = Record(
        mediaId = getLong(getColumnIndexOrThrow("media_id")),
        size = getLong(getColumnIndexOrThrow("size")),
        modifiedSec = getLong(getColumnIndexOrThrow("modified_sec")),
        status = statusOf(getString(getColumnIndexOrThrow("status"))),
        sha256 = getString(getColumnIndexOrThrow("sha256")),
        uploadId = getString(getColumnIndexOrThrow("upload_id")),
        name = getString(getColumnIndexOrThrow("name")) ?: "",
        error = getString(getColumnIndexOrThrow("error")),
        updatedAtMs = getLong(getColumnIndexOrThrow("updated_at_ms")),
        kind = runCatching {
            MediaKind.valueOf(getString(getColumnIndexOrThrow("kind")))
        }.getOrDefault(MediaKind.IMAGE),
        freedAtMs = getColumnIndex("freed_at_ms")
            .takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) }
    )

    // ---- Caché de hashes y originales liberados (v1.15.0) ----

    /**
     * SHA-256 cacheado solo si describe este mismo archivo
     * (tipo+id+tamaño+mtime); cualquier cambio invalida la entrada.
     */
    fun cachedHash(
        kind: MediaKind,
        mediaId: Long,
        size: Long,
        modifiedSec: Long
    ): String? {
        readableDatabase.query(
            HASH_TABLE, arrayOf("sha256"),
            "kind = ? AND media_id = ? AND size = ? AND modified_sec = ?",
            arrayOf(
                kind.name, mediaId.toString(),
                size.toString(), modifiedSec.toString()
            ),
            null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return cursor.getString(0)
                ?.takeIf { TakenAtReconcileLogic.isSha256(it) }
        }
    }

    /** Guarda el hash calculado; no marca el archivo como subido. */
    fun putCachedHash(
        kind: MediaKind,
        mediaId: Long,
        size: Long,
        modifiedSec: Long,
        sha256: String
    ) {
        if (!TakenAtReconcileLogic.isSha256(sha256)) return
        val values = ContentValues().apply {
            put("kind", kind.name)
            put("media_id", mediaId)
            put("size", size)
            put("modified_sec", modifiedSec)
            put("sha256", sha256.lowercase())
            put("updated_at_ms", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            HASH_TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    /**
     * Original liberado del teléfono tras verificar existencia: queda
     * DONE con su hash y la marca [Record.freedAtMs]. Si Adrian lo
     * restaura de la papelera del sistema con el mismo id/tamaño/mtime,
     * la sincronización lo ve DONE y no lo resube; si lo edita (cambia
     * tamaño/mtime) vuelve a entrar como contenido nuevo.
     */
    fun markFreed(
        kind: MediaKind,
        mediaId: Long,
        size: Long,
        modifiedSec: Long,
        name: String,
        sha256: String,
        freedAtMs: Long = System.currentTimeMillis()
    ) {
        val previous = get(mediaId, kind)
        upsert(
            Record(
                mediaId = mediaId,
                size = size,
                modifiedSec = modifiedSec,
                status = Status.DONE,
                sha256 = sha256.lowercase(),
                uploadId = previous?.uploadId,
                name = name.ifEmpty { previous?.name ?: "" },
                error = null,
                updatedAtMs = freedAtMs,
                kind = kind,
                freedAtMs = freedAtMs
            )
        )
    }

    // ---- Cola manual SAF ----

    /**
     * Encola un archivo elegido. Si ya estaba en cola para la misma carpeta
     * se reactiva (PENDING) conservando sha/upload_id para reanudar; si ya
     * se subió, vuelve a PENDING y el servidor deduplicará por hash.
     */
    fun enqueueManual(
        uri: String,
        name: String,
        mime: String,
        size: Long?,
        folderId: String?,
        folderLabel: String,
        takenAtSec: Long? = null,
        versionOfFileId: String? = null,
        albumId: String? = null,
        albumLabel: String? = null
    ): ManualItem {
        // Identidad v6: uri+carpeta+álbum+versión. El mismo archivo a
        // otro álbum/carpeta/versión es otro elemento de cola.
        val existing = manualByIdentity(
            uri, folderId, albumId, versionOfFileId)
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("uri", uri)
            put("name", name)
            put("mime", mime)
            if (size != null) put("size", size) else putNull("size")
            if (folderId != null) put("folder_id", folderId) else putNull("folder_id")
            put("folder_label", folderLabel)
            put("status", Status.PENDING.name)
            put("sha256", existing?.sha256)
            put("upload_id", existing?.uploadId)
            put("progress_bytes", existing?.progressBytes ?: 0L)
            putNull("error")
            put("created_at_ms", existing?.createdAtMs ?: now)
            put("updated_at_ms", now)
            val taken = takenAtSec ?: existing?.takenAtSec
            if (taken != null) put("taken_at_sec", taken)
            else putNull("taken_at_sec")
            if (versionOfFileId != null) {
                put("version_of_file_id", versionOfFileId)
            } else {
                putNull("version_of_file_id")
            }
            if (albumId != null) put("album_id", albumId)
            else putNull("album_id")
            val label = albumLabel ?: existing?.albumLabel
            if (label != null) put("album_label", label)
            else putNull("album_label")
        }
        val db = writableDatabase
        if (existing != null) {
            db.update(MANUAL_TABLE, values, "id = ?", arrayOf(existing.id.toString()))
            return manualById(existing.id)!!
        }
        // UNIQUE con NULL no cubre raíz/sin álbum en SQLite: la
        // comprobación previa de manualByIdentity cubre esos casos.
        val id = db.insertWithOnConflict(
            MANUAL_TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
        return manualById(id)!!
    }

    fun manualById(id: Long): ManualItem? {
        readableDatabase.query(
            MANUAL_TABLE, null, "id = ?", arrayOf(id.toString()), null, null, null
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toManualItem() else null
        }
    }

    private fun manualByIdentity(
        uri: String,
        folderId: String?,
        albumId: String?,
        versionOfFileId: String?
    ): ManualItem? {
        val clauses = mutableListOf("uri = ?")
        val args = mutableListOf(uri)
        fun add(column: String, value: String?) {
            if (value == null) {
                clauses += "$column IS NULL"
            } else {
                clauses += "$column = ?"
                args += value
            }
        }
        add("folder_id", folderId)
        add("album_id", albumId)
        add("version_of_file_id", versionOfFileId)
        readableDatabase.query(
            MANUAL_TABLE, null, clauses.joinToString(" AND "),
            args.toTypedArray(), null, null, null
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toManualItem() else null
        }
    }

    /** Pendientes + fallidos (se reintentan) en orden de encolado. */
    fun manualPending(limit: Int): List<ManualItem> {
        val out = mutableListOf<ManualItem>()
        readableDatabase.query(
            MANUAL_TABLE, null, "status != ?", arrayOf(Status.DONE.name),
            null, null, "created_at_ms ASC", limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toManualItem()
        }
        return out
    }

    fun manualRecent(limit: Int = 10): List<ManualItem> {
        val out = mutableListOf<ManualItem>()
        readableDatabase.query(
            MANUAL_TABLE, null, null, null, null, null,
            "updated_at_ms DESC", limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toManualItem()
        }
        return out
    }

    fun manualPendingCount(): Int =
        countWhere(MANUAL_TABLE, "status != ?", arrayOf(Status.DONE.name))

    /** Pendientes de la cola manual: nº y bytes declarados (progreso). */
    fun manualPendingStats(): Pair<Int, Long> {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(COALESCE(size, 0)), 0) " +
                "FROM $MANUAL_TABLE WHERE status != ?",
            arrayOf(Status.DONE.name)
        ).use { cursor ->
            return if (cursor.moveToFirst()) {
                cursor.getInt(0) to cursor.getLong(1)
            } else {
                0 to 0L
            }
        }
    }

    fun updateManual(item: ManualItem) {
        val values = ContentValues().apply {
            put("name", item.name)
            put("mime", item.mime)
            if (item.size != null) put("size", item.size) else putNull("size")
            put("status", item.status.name)
            put("sha256", item.sha256)
            put("upload_id", item.uploadId)
            put("progress_bytes", item.progressBytes)
            put("error", item.error)
            if (item.takenAtSec != null) {
                put("taken_at_sec", item.takenAtSec)
            } else {
                putNull("taken_at_sec")
            }
            if (item.albumId != null) put("album_id", item.albumId)
            else putNull("album_id")
            if (item.albumLabel != null) {
                put("album_label", item.albumLabel)
            } else {
                putNull("album_label")
            }
            put("updated_at_ms", System.currentTimeMillis())
        }
        writableDatabase.update(
            MANUAL_TABLE, values, "id = ?", arrayOf(item.id.toString())
        )
    }

    /** Quita de la cola los fallidos (p. ej. permiso revocado); no toca el Drive. */
    fun clearFailedManual(): Int = writableDatabase.delete(
        MANUAL_TABLE, "status = ?", arrayOf(Status.ERROR.name)
    )

    private fun Cursor.toManualItem(): ManualItem {
        val sizeCol = getColumnIndexOrThrow("size")
        return ManualItem(
            id = getLong(getColumnIndexOrThrow("id")),
            uri = getString(getColumnIndexOrThrow("uri")),
            name = getString(getColumnIndexOrThrow("name")) ?: "archivo",
            mime = getString(getColumnIndexOrThrow("mime"))
                ?: "application/octet-stream",
            size = if (isNull(sizeCol)) null else getLong(sizeCol),
            folderId = getString(getColumnIndexOrThrow("folder_id")),
            folderLabel = getString(getColumnIndexOrThrow("folder_label")) ?: "Raíz",
            status = statusOf(getString(getColumnIndexOrThrow("status"))),
            sha256 = getString(getColumnIndexOrThrow("sha256")),
            uploadId = getString(getColumnIndexOrThrow("upload_id")),
            progressBytes = getLong(getColumnIndexOrThrow("progress_bytes")),
            error = getString(getColumnIndexOrThrow("error")),
            createdAtMs = getLong(getColumnIndexOrThrow("created_at_ms")),
            updatedAtMs = getLong(getColumnIndexOrThrow("updated_at_ms")),
            takenAtSec = getColumnIndex("taken_at_sec")
                .takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) },
            versionOfFileId = getColumnIndex("version_of_file_id")
                .takeIf { it >= 0 && !isNull(it) }
                ?.let { getString(it) },
            albumId = getColumnIndex("album_id")
                .takeIf { it >= 0 && !isNull(it) }
                ?.let { getString(it) },
            albumLabel = getColumnIndex("album_label")
                .takeIf { it >= 0 && !isNull(it) }
                ?.let { getString(it) }
        )
    }

    private fun countWhere(table: String, where: String, args: Array<String>): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $table WHERE $where", args
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun statusOf(value: String?): Status =
        runCatching { Status.valueOf(value ?: "") }.getOrDefault(Status.PENDING)

    companion object {
        private const val DB_NAME = "redmi_drive_state.db"
        private const val DB_VERSION = 6
        private const val TABLE = "media_state"
        private const val MANUAL_TABLE = "manual_queue"
        private const val HASH_TABLE = "hash_cache"
    }
}

package es.redmidrive.app

import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import es.redmidrive.app.cleanup.CleanupData
import es.redmidrive.app.cleanup.DriveComment
import es.redmidrive.app.cleanup.FileVersion
import es.redmidrive.app.cleanup.TagInfo
import es.redmidrive.app.sharing.CreatedShare
import es.redmidrive.app.sharing.ShareLogic
import es.redmidrive.app.sharing.ShareTargetType
import es.redmidrive.app.sharing.TemporaryShare
import es.redmidrive.app.theme.AlbumDraft
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.settings.DiagnosticsSummary
import es.redmidrive.app.settings.PlatformSummary
import es.redmidrive.app.settings.ServiceEntry
import es.redmidrive.app.analysis.AnalysisKind
import es.redmidrive.app.analysis.AnalysisStatus
import es.redmidrive.app.analysis.FileAnalysis
import es.redmidrive.app.analysis.SimilarGroup
import es.redmidrive.app.cluster.ClusterStatus
import es.redmidrive.app.cluster.ComputeStatus

/** Error de la API con código HTTP (0 si fue un fallo de red). */
class DriveException(
    val httpCode: Int,
    message: String,
    val serverOffset: Long? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Cliente único de la API del servidor NestStore (subidas + CRUD 1.2.0 +
 * dispositivos 1.7.0).
 *
 * La credencial (token de dispositivo verificado o, en transición, frase
 * maestra) viaja solo en la cabecera `Authorization: Bearer …`, nunca en
 * la URL ni en logs. Las operaciones de gestión aceptan la credencial
 * explícita que les corresponde (maestra para gestionar otros).
 */
class DriveClient(
    val baseUrl: String,
    private val credential: String
) {
    // Cliente HTTP compartido por todo el proceso (v1.22.0): pool de
    // conexiones keep-alive reutilizado entre DriveClient efímeros
    // (galería, sync, descubrimiento) en vez de recrear OkHttp y
    // abrir TCP nuevo por petición. Con HTTP/1.1 del servidor 1.17.0
    // hash/init/PATCH/complete de archivos consecutivos reutilizan
    // la misma conexión.
    private val http: OkHttpClient = sharedHttp

    /** Mismo servidor con otra credencial explícita (p. ej. la maestra). */
    fun withCredential(other: String): DriveClient = DriveClient(baseUrl, other)

    /** Otro nodo del clúster con la misma credencial (replicada). */
    fun withBaseUrl(other: String): DriveClient =
        DriveClient(other.trimEnd('/'), credential)

    data class Stats(
        val files: Long,
        val physicalBytes: Long,
        val unbackedBytes: Long,
        val quotaBytes: Long,
        val quotaUsedRatio: Double,
        val backupThresholdBytes: Long,
        val backupRecommended: Boolean,
        val diskFreeBytes: Long,
        /** Última copia externa confirmada (epoch s) o null si nunca/servidor viejo. */
        val lastConfirmedBackupAtSec: Long? = null,
        /** Desglose papelera si el servidor lo declara en /api/stats. */
        val liveFiles: Long? = null,
        val trashedFiles: Long? = null,
        val trashedBytes: Long? = null
    )

    sealed class InitResult {
        data class Deduplicated(val fileId: String?, val file: DriveFile? = null, val versionCreated: Boolean = false) : InitResult()
        data class Started(val uploadId: String, val offset: Long) : InitResult()
    }

    data class UploadStatus(
        val uploadId: String,
        val offset: Long,
        val size: Long,
        val status: String,
        val fileId: String?
    )

    fun health(): Boolean = healthInfo() != null

    /**
     * Resultado detallado de la sonda /health (v1.33.0): distingue
     * timeout, inalcanzable, HTTP y payload inválido para el
     * diagnóstico de descubrimiento. Sin credencial nunca.
     * [failureKind]: "" | timeout | unreachable | http | invalid.
     */
    data class HealthProbe(
        val health: DiscoveryLogic.Health?,
        val failureKind: String = "",
        val httpCode: Int = 0,
        val detail: String = ""
    )

    fun healthProbe(timeoutMs: Long = 2_500): HealthProbe {
        val probe = http.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder().url("$baseUrl/health").get().build()
        return try {
            probe.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return HealthProbe(null, "http", response.code)
                }
                val json = try {
                    JSONObject(response.body?.string().orEmpty())
                } catch (e: Exception) {
                    return HealthProbe(null, "invalid", response.code,
                        "respuesta no JSON")
                }
                if (!json.optBoolean("ok")) {
                    return HealthProbe(null, "invalid", response.code,
                        "ok=false o ausente")
                }
                HealthProbe(
                    DiscoveryLogic.Health(
                        service = json.optString("service"),
                        serverId = json.optString("server_id"),
                        version = json.optString("version"),
                        serviceName = json.optString("service_name"),
                        legacyService = json.optString("legacy_service")
                    )
                )
            }
        } catch (e: java.net.SocketTimeoutException) {
            HealthProbe(null, "timeout", detail = "timeout")
        } catch (e: java.io.InterruptedIOException) {
            // callTimeout de OkHttp llega como InterruptedIOException.
            HealthProbe(null, "timeout", detail = "timeout")
        } catch (e: Exception) {
            HealthProbe(null, "unreachable",
                detail = e.javaClass.simpleName)
        }
    }

    /**
     * /health sin autenticación. Nunca envía la credencial: sirve para comprobar
     * servicio e identidad antes de cualquier petición autenticada.
     */
    fun healthInfo(timeoutMs: Long = 2_500): DiscoveryLogic.Health? =
        healthProbe(timeoutMs).health

    fun diagnostics(): DiagnosticsSummary =
        DiagnosticsSummary.fromMap(
            executeJson(get(apiUrl("diagnostics"))).toMap())

    /** Plataforma portable + catálogo de servicios (servidor 1.18.0). */
    fun platformServices(): PlatformSummary = PlatformSummary.fromMaps(
        executeJson(get(apiUrl("v1", "platform"))).toMap(),
        executeJson(get(apiUrl("v1", "services"))).toMap()
    )

    /**
     * Acciones del catálogo de servicios (scope drive: el dispositivo
     * emparejado es el dueño). Desinstalar nunca borra datos desde la
     * app: delete_data no se envía.
     */
    fun serviceAction(serviceId: String, action: String): ServiceEntry {
        require(action in setOf(
            "start", "stop", "restart", "install", "uninstall",
            "update", "enable", "disable")) {
            "acción de servicio no válida"
        }
        return ServiceEntry.fromMap(
            executeJson(
                postJson(apiUrl("v1", "services", serviceId, action),
                    emptyMap())
            ).toMap()
        )
    }

    /** Abrir un servicio instalado tras el proxy autenticado /svc. */
    fun serviceInvoke(serviceId: String, path: String): String {
        val clean = path.trim('/')
        val url = baseUrl.trimEnd('/') + "/svc/" + serviceId +
            if (clean.isEmpty()) "" else "/$clean"
        return executeJson(get(url)).toString()
    }

    /** POST JSON a un servicio tras el proxy (Notas: crear). */
    fun serviceInvokePostMap(
        serviceId: String, path: String,
        payload: Map<String, Any?>
    ): Map<String, Any?> {
        val clean = path.trim('/')
        val url = baseUrl.trimEnd('/') + "/svc/" + serviceId +
            if (clean.isEmpty()) "" else "/$clean"
        return executeJson(postJson(url, payload)).toMap()
    }

    /** Igual que [serviceInvoke] pero como mapa (Sensores). */
    fun serviceInvokeMap(serviceId: String, path: String):
            Map<String, Any?> {
        val clean = path.trim('/')
        val url = baseUrl.trimEnd('/') + "/svc/" + serviceId +
            if (clean.isEmpty()) "" else "/$clean"
        return executeJson(get(url)).toMap()
    }

    /**
     * PUT/PATCH/DELETE JSON a un servicio tras el proxy.
     * Coordinación Notas (API confirmada por el servidor):
     * editar = PUT /svc/notas/notes/{id} {"text": …} (con PATCH
     * como alternativa si PUT no existe) y borrar =
     * DELETE /svc/notas/notes/{id}. Sin truncar el texto en la
     * app: si el servidor impone un límite, su error se muestra
     * y el borrador se conserva.
     */
    fun serviceInvokeMethodMap(
        method: String, serviceId: String, path: String,
        payload: Map<String, Any?>? = null
    ): Map<String, Any?> {
        require(method in setOf("PUT", "PATCH", "DELETE")) {
            "método de servicio no válido"
        }
        val clean = path.trim('/')
        val url = baseUrl.trimEnd('/') + "/svc/" + serviceId +
            if (clean.isEmpty()) "" else "/$clean"
        val builder = Request.Builder().url(url).authorized()
        val request = when (method) {
            "PUT" -> builder.put(jsonBody(payload ?: emptyMap()))
            "PATCH" -> builder.patch(jsonBody(payload ?: emptyMap()))
            else -> builder.delete()
        }.build()
        return executeJson(request).toMap()
    }

    fun stats(): Stats {
        val json = executeJson(
            Request.Builder().url("$baseUrl/api/stats").get().authorized().build()
        )
        return Stats(
            files = json.optLong("files"),
            physicalBytes = json.optLong("physical_bytes"),
            unbackedBytes = json.optLong("unbacked_bytes"),
            quotaBytes = json.optLong("quota_bytes"),
            quotaUsedRatio = json.optDouble("quota_used_ratio"),
            backupThresholdBytes = json.optLong("backup_threshold_bytes"),
            backupRecommended = json.optBoolean("backup_recommended"),
            diskFreeBytes = json.optLong("disk_free_bytes"),
            lastConfirmedBackupAtSec =
                if (json.isNull("last_confirmed_backup_at")) null
                else json.optLong("last_confirmed_backup_at").takeIf { it > 0 },
            // /api/stats (1.8.0): files/logical_bytes = vivos;
            // papelera en trashed_files/trashed_logical_bytes.
            liveFiles = json.optNullableLong("files"),
            trashedFiles = json.optNullableLong("trashed_files"),
            trashedBytes = json.optNullableLong("trashed_logical_bytes")
        )
    }

    /**
     * Inicia una subida. Destino: por ruta [folder] (MediaStore, se crea si
     * no existe) o por [folderId] cuando [useFolderId] es true (subida
     * manual: carpeta existente elegida, o raíz si folderId es null).
     */
    fun initUpload(
        name: String,
        folder: String,
        mime: String,
        size: Long,
        sha256: String,
        folderId: String? = null,
        useFolderId: Boolean = false,
        /** Fecha de captura (epoch s) si se conoce; servidor 1.10.0. */
        takenAtSec: Long? = null,
        /** auto|manual|version (1.15.0); null = legacy, no versiona. */
        source: String? = null,
        versionOfFileId: String? = null
    ): InitResult {
        val payload = JSONObject()
            .put("name", name)
            .put("mime", mime)
            .put("size", size)
            .put("sha256", sha256)
        if (takenAtSec != null && takenAtSec > 0) {
            payload.put("taken_at", takenAtSec)
        }
        if (!source.isNullOrBlank()) payload.put("source", source)
        if (!versionOfFileId.isNullOrBlank()) {
            payload.put("version_of_file_id", versionOfFileId)
        }
        if (useFolderId) {
            payload.put("folder_id", folderId ?: JSONObject.NULL)
        } else {
            payload.put("folder", folder)
        }
        val json = executeJson(
            Request.Builder()
                .url("$baseUrl/api/uploads")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .authorized()
                .build()
        )
        return if (json.optBoolean("deduplicated")) {
            val fileJson = json.optJSONObject("file")
            InitResult.Deduplicated(
                fileId = fileJson?.optString("id")?.ifEmpty { null }
                    ?: json.optString("file_id").ifEmpty { null },
                file = fileJson?.let { runCatching { DriveFile.fromJson(it) }.getOrNull() },
                versionCreated = json.optBoolean("version_created")
            )
        } else {
            InitResult.Started(
                uploadId = json.getString("upload_id"),
                offset = json.optLong("offset", 0)
            )
        }
    }

    fun uploadStatus(uploadId: String): UploadStatus {
        val json = executeJson(
            Request.Builder()
                .url("$baseUrl/api/uploads/$uploadId")
                .get().authorized().build()
        )
        return UploadStatus(
            uploadId = json.optString("upload_id", uploadId),
            offset = json.optLong("offset"),
            size = json.optLong("size"),
            status = json.optString("status"),
            fileId = json.optString("file_id").ifEmpty { null }
        )
    }

    /** Envía un fragmento; devuelve el nuevo offset confirmado por el servidor. */
    fun patchChunk(uploadId: String, offset: Long, bytes: ByteArray, length: Int): Long {
        // Sin copia extra cuando el buffer ya es exacto (caso normal).
        val exact = if (length == bytes.size) bytes else bytes.copyOf(length)
        val body = exact
            .toRequestBody("application/octet-stream".toMediaType())
        val json = executeJson(
            Request.Builder()
                .url("$baseUrl/api/uploads/$uploadId")
                .patch(body)
                .header("Upload-Offset", offset.toString())
                .authorized()
                .build()
        )
        return json.optLong("offset", offset + length)
    }

    /**
     * Completa la subida; es idempotente si la respuesta se perdió.
     * Devuelve el fileId si el servidor lo manda (en `file.id` o
     * `file_id`); null si no, y el llamante puede pedir uploadStatus.
     */
    data class CompleteResult(
        val fileId: String?,
        val versionCreated: Boolean = false
    )

    fun complete(uploadId: String): CompleteResult {
        val json = executeJson(
            Request.Builder()
                .url("$baseUrl/api/uploads/$uploadId/complete")
                .post(ByteArray(0).toRequestBody(null))
                .authorized()
                .build()
        )
        return CompleteResult(
            fileId = json.optJSONObject("file")?.optString("id")
                ?.ifEmpty { null }
                ?: json.optString("file_id").ifEmpty { null },
            versionCreated = json.optBoolean("version_created"))
    }


    // ---- Liberar espacio (v1.15.0; contrato servidor live-hashes) ----
    // GET /api/files/live-hashes?cursor=&limit= autenticado, solo vivos:
    // {items:[{sha256,size,favorite,taken_at,backup_confirmed,
    // object_verified}], next_cursor}. Sin fallback a paginar el
    // listado: sin object_verified no hay borrado seguro que ofrecer.

    /** Una página de hashes vivos; cursor opaco del servidor. */
    fun liveHashes(
        cursor: String? = null,
        limit: Int = FreeSpaceLogic.LIVE_HASH_PAGE_SIZE
    ): LiveHashPage {
        val query = linkedMapOf("limit" to limit.coerceIn(1, 500).toString())
        if (!cursor.isNullOrBlank()) query["cursor"] = cursor
        return LiveHashPage.fromJson(
            executeJson(get(apiUrl("files", "live-hashes", query = query)))
        )
    }

    /**
     * Todos los hashes vivos paginando por cursor. Un cursor repetido o
     * una paginación sin fin es error del servidor: se corta y se
     * informa, nunca se decide un borrado con una lista a medias.
     */
    fun allLiveHashes(
        isCancelled: () -> Boolean = { false },
        onPage: (fetched: Int) -> Unit = {}
    ): List<ServerLiveHash> {
        val out = mutableListOf<ServerLiveHash>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            if (isCancelled()) {
                throw java.util.concurrent.CancellationException(
                    "Consulta de hashes cancelada."
                )
            }
            val page = liveHashes(cursor)
            out += page.items
            onPage(out.size)
            val next = page.nextCursor ?: break
            pages++
            if (!seenCursors.add(next) || pages > MAX_LIVE_HASH_PAGES) {
                throw DriveException(
                    0,
                    "El servidor devolvió una paginación de hashes " +
                        "inválida; no se ha borrado nada."
                )
            }
            cursor = next
        }
        return out
    }

    // ---- CRUD de archivos y carpetas (servidor 1.2.0) ----

    fun listFiles(
        filter: GalleryFilter,
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE
    ): FilePage {
        val url = apiUrl("files", query = filter.queryParams(cursor, limit))
        return FilePage.fromJson(executeJson(get(url)))
    }

    fun getFile(fileId: String): DriveFile =
        DriveFile.fromJson(executeJson(get(apiUrl("files", fileId))).getJSONObject("file"))

    /** Detalle con ubicación EXIF opt-in (servidor 1.14.0). */
    fun getFileWithLocation(fileId: String): DriveFile =
        DriveFile.fromJson(executeJson(get(apiUrl(
            "files", fileId,
            query = mapOf("include_location" to "true"))))
            .getJSONObject("file"))

    // ---- Más Drive (servidor 1.14.0) ----

    /** GET /api/home — resumen de Inicio. */
    fun home(): HomeData =
        HomeData.fromMap(executeJson(get(apiUrl("home"))).toMap())

    /** GET /api/search — búsqueda avanzada con orden y cursor. */
    fun search(
        filters: AdvancedSearch,
        query: String,
        sort: FileSort,
        trashed: Boolean = false,
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE
    ): FilePage {
        val url = apiUrl("search", query = filters.queryParams(
            query, sort, trashed, cursor, limit))
        return FilePage.fromJson(executeJson(get(url)))
    }

    /** GET /api/activity — actividad paginada, sin secretos. */
    fun activity(
        category: String? = null,
        cursor: String? = null,
        limit: Int = 50
    ): ActivityPage {
        val params = linkedMapOf("limit" to limit.toString())
        if (!category.isNullOrBlank()) params["category"] = category
        if (!cursor.isNullOrBlank()) params["cursor"] = cursor
        return ActivityPage.fromMap(
            executeJson(get(apiUrl("activity", query = params))).toMap())
    }

    fun updateFile(
        fileId: String,
        name: String? = null,
        favorite: Boolean? = null,
        folderId: String? = null,
        moveToRoot: Boolean = false
    ): DriveFile {
        val payload = JSONObject()
        if (name != null) payload.put("name", name)
        if (favorite != null) payload.put("favorite", favorite)
        if (moveToRoot) payload.put("folder_id", JSONObject.NULL)
        else if (folderId != null) payload.put("folder_id", folderId)
        val json = executeJson(
            Request.Builder().url(apiUrl("files", fileId))
                .patch(payload.toString().toRequestBody(JSON_MEDIA))
                .authorized().build()
        )
        return DriveFile.fromJson(json.getJSONObject("file"))
    }

    fun trashFile(fileId: String) {
        executeJson(delete(apiUrl("files", fileId)))
    }

    fun restoreFile(fileId: String): DriveFile {
        val json = executeJson(postEmpty(apiUrl("files", fileId, "restore")))
        return DriveFile.fromJson(json.getJSONObject("file"))
    }

    fun purgeFile(fileId: String) {
        executeJson(delete(apiUrl("files", fileId, "purge")))
    }

    // ---- Borrado masivo (v1.10.0; contrato servidor 1.8.0 en
    // DriveModels.BulkAction) ----
    // POST {"confirm":true} en las tres acciones: el servidor rechaza
    // con 400 cualquier scope/filtro. La UI exige doble confirmación
    // (borrar todo) o escribir VACIAR (vaciar) antes de llamar. Sin
    // fallback individual: un 404 significa servidor sin bulk.

    /** GET /api/trash — recuento/tamaño/antigüedad de la papelera. */
    fun trashSummary(): BulkSummary =
        BulkSummary.fromTrashJson(executeJson(get(apiUrl("trash"))))

    /**
     * Recuento completo: papelera desde /api/trash y vivos desde
     * /api/stats (files/logical_bytes), combinados en un BulkSummary.
     */
    fun bulkSummary(): BulkSummary {
        val trash = trashSummary()
        val statsJson = executeJson(
            Request.Builder().url("$baseUrl/api/stats").get().authorized().build()
        )
        return trash.mergedWithStats(BulkSummary.fromStatsJson(statsJson))
    }

    /** POST /api/files/bulk/trash {"confirm":true} — lógico, recuperable. */
    fun bulkTrashAll(): BulkResult = bulkAction(BulkAction.TRASH_ALL)

    /** POST /api/files/bulk/restore {"confirm":true}. */
    fun bulkRestoreAll(): BulkResult = bulkAction(BulkAction.RESTORE_ALL)

    /** POST /api/files/bulk/purge {"confirm":true} — solo papelera. */
    fun bulkPurgeTrash(): BulkResult = bulkAction(BulkAction.PURGE_TRASH)

    private fun bulkAction(action: BulkAction): BulkResult {
        val payload = JSONObject().put("confirm", true)
        val json = executeJson(
            Request.Builder()
                .url(apiUrl("files", "bulk", action.segment))
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .authorized().build()
        )
        return BulkResult.fromJson(action, json)
    }

    fun listFolders(): List<DriveFolder> {
        val array = executeJson(get(apiUrl("folders"))).optJSONArray("folders")
            ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let(DriveFolder::fromJson)
        }
    }

    fun createFolder(name: String, parentId: String? = null): DriveFolder {
        val payload = JSONObject().put("name", name)
        if (parentId != null) payload.put("parent_id", parentId)
        val json = executeJson(
            Request.Builder().url(apiUrl("folders"))
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .authorized().build()
        )
        return DriveFolder.fromJson(json.getJSONObject("folder"))
    }

    fun renameFolder(folderId: String, name: String): DriveFolder {
        val payload = JSONObject().put("name", name)
        val json = executeJson(
            Request.Builder().url(apiUrl("folders", folderId))
                .patch(payload.toString().toRequestBody(JSON_MEDIA))
                .authorized().build()
        )
        return DriveFolder.fromJson(json.getJSONObject("folder"))
    }

    fun deleteFolder(folderId: String) {
        executeJson(delete(apiUrl("folders", folderId)))
    }

    // ---- Línea de tiempo y álbumes (servidor 1.10.0) ----
    // Misma identidad fijada y Bearer que el resto del CRUD; los
    // cuerpos salen de AlbumPayloads (mapas puros testeables).

    /** GET /api/timeline — vivos por fecha de captura descendente. */
    fun timeline(
        query: TimelineQuery,
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE
    ): FilePage {
        val url = apiUrl("timeline", query = query.queryParams(cursor, limit))
        return FilePage.fromJson(executeJson(get(url)))
    }

    /**
     * GET /api/timeline/index (v1.40.0) — secciones mes/año de todo
     * el rango con offset y cursor por sección, mismos filtros que
     * la timeline. Un servidor viejo responde 404 y el scrubber cae
     * a las secciones ya cargadas.
     */
    fun timelineIndex(query: TimelineQuery): TimelineIndex {
        val url = apiUrl(
            "timeline", "index", query = query.indexParams())
        return TimelineIndex.fromJson(executeJson(get(url)))
    }

    fun listAlbums(): List<Album> =
        Album.listFromJson(executeJson(get(apiUrl("albums"))))

    /** POST /api/albums — nombre duplicado = 409 con mensaje del servidor. */
    fun createAlbum(name: String): Album =
        createAlbum(AlbumDraft(name = name))

    /** Crear álbum tematizado (servidor 1.13.0). */
    fun createAlbum(draft: AlbumDraft): Album = Album.fromEnvelopeJson(
        executeJson(
            postJson(apiUrl("albums"), AlbumPayloads.createAlbum(draft)))
    )

    fun getAlbum(albumId: String): Album = Album.fromEnvelopeJson(
        executeJson(get(apiUrl("albums", albumId)))
    )

    fun renameAlbum(albumId: String, name: String): Album =
        Album.fromEnvelopeJson(
            executeJson(
                Request.Builder().url(apiUrl("albums", albumId))
                    .patch(
                        jsonBody(AlbumPayloads.albumName(name))
                    )
                    .authorized().build()
            )
        )

    /** PATCH parcial de tema (+ orden manual si cambió). */
    fun updateAlbum(
        albumId: String,
        draft: AlbumDraft,
        manualOrder: List<String>? = null
    ): Album = Album.fromEnvelopeJson(
        executeJson(
            Request.Builder().url(apiUrl("albums", albumId))
                .patch(
                    jsonBody(AlbumPayloads.updateAlbum(draft, manualOrder))
                )
                .authorized().build()
        )
    )

    /** Borrar un álbum no borra sus archivos (solo la colección). */
    fun deleteAlbum(albumId: String) {
        executeJson(delete(apiUrl("albums", albumId)))
    }

    /**
     * GET /api/albums/{id}/files — orden guardado del álbum (o el
     * [sort] pedido, p. ej. manual al editar) con cursor por orden.
     */
    fun albumFiles(
        albumId: String,
        query: TimelineQuery,
        cursor: String? = null,
        limit: Int = GalleryFilter.PAGE_SIZE,
        sort: AlbumSortOrder? = null
    ): FilePage {
        val params = query.queryParams(cursor, limit).toMutableMap()
        if (sort != null) params["sort"] = sort.wire
        val url = apiUrl("albums", albumId, "files", query = params)
        return FilePage.fromJson(executeJson(get(url)))
    }

    fun addFilesToAlbum(
        albumId: String, fileIds: List<String>
    ): AlbumMembershipResult = AlbumMembershipResult.fromJson(
        executeJson(
            postJson(
                apiUrl("albums", albumId, "files"),
                AlbumPayloads.fileIds(fileIds)
            )
        )
    )

    fun removeFilesFromAlbum(
        albumId: String, fileIds: List<String>
    ): AlbumMembershipResult = AlbumMembershipResult.fromJson(
        executeJson(
            postJson(
                apiUrl("albums", albumId, "files", "remove"),
                AlbumPayloads.fileIds(fileIds)
            )
        )
    )

    /**
     * POST /api/files/bulk-actions sobre una selección. Trash exige
     * [confirm] true (lo pone el diálogo de confirmación de la UI);
     * move con folderId null mueve a la raíz.
     */
    fun bulkFileAction(
        action: BulkFileAction,
        fileIds: List<String>,
        folderId: String? = null,
        albumId: String? = null,
        confirm: Boolean = false,
        tags: List<String> = emptyList()
    ): BulkFilesResult = BulkFilesResult.fromJson(
        executeJson(
            postJson(
                apiUrl("files", "bulk-actions"),
                AlbumPayloads.bulkAction(
                    action, fileIds, folderId, albumId, confirm, tags
                )
            )
        )
    )

    // ---- Más Drive 3B (servidor 1.15.0) ----

    fun cleanup(): CleanupData = CleanupData.fromMap(
        executeJson(get(apiUrl("cleanup"))).toMap())

    /** Limpieza segura: papelera lógica/restaurar, nunca purga. */
    fun cleanupAction(
        action: String,
        fileIds: List<String>,
        keepFileId: String? = null
    ): BulkFilesResult {
        val payload = mutableMapOf<String, Any?>(
            "action" to action, "confirm" to true,
            "file_ids" to fileIds.distinct())
        // Similares (1.19.0): el servidor exige el keeper vivo fuera
        // de la selección; sin él rechaza trash_similar.
        if (!keepFileId.isNullOrBlank()) {
            payload["keep_file_id"] = keepFileId
        }
        val json = executeJson(postJson(
            apiUrl("cleanup", "actions"), payload))
        return BulkFilesResult(
            action = null, affected = json.optLong("affected"),
            skipped = json.optLong("skipped"),
            total = json.optLong("total"))
    }

    // ---- Análisis derivado local (servidor 1.19.0, bloque C1) ----

    fun analysisStatus(): AnalysisStatus = AnalysisStatus.fromMap(
        executeJson(get(apiUrl("analysis", "status"))).toMap())

    /** Trabajo pendiente para este teléfono (jobs por cursor). */
    fun analysisPending(
        kind: AnalysisKind, cursor: String? = null, limit: Int = 25
    ): Pair<List<DriveFile>, String?> {
        val query = mutableMapOf(
            "kind" to kind.wire, "limit" to limit.toString())
        if (!cursor.isNullOrBlank()) query["cursor"] = cursor
        val map = executeJson(
            get(apiUrl("analysis", "pending", query = query))).toMap()
        val raw = map["files"] as? List<*> ?: emptyList<Any?>()
        val files = raw.mapNotNull { item ->
            @Suppress("UNCHECKED_CAST")
            (item as? Map<String, Any?>)?.let(DriveFile::fromMap)
                ?.takeIf { it.id.isNotEmpty() && it.sha256.isNotEmpty() }
        }
        return files to (map["next_cursor"] as? String)
    }

    /** Lote idempotente de resultados (clave sha+tipo+versión). */
    fun submitAnalysisResults(
        results: List<Map<String, Any?>>
    ): Pair<Long, Long> {
        val json = executeJson(postJson(
            apiUrl("analysis", "results"),
            mapOf("results" to results)))
        return json.optLong("accepted") to json.optLong("rejected")
    }

    /** Grupos similares perceptuales (exactos aparte, umbral 6). */
    fun similarGroups(limit: Int = 20): List<SimilarGroup> =
        SimilarGroup.listFromMap(executeJson(get(apiUrl(
            "cleanup", "similar",
            query = mapOf("limit" to limit.toString())))).toMap())

    fun fileAnalysis(fileId: String): FileAnalysis =
        FileAnalysis.fromMap(executeJson(
            get(apiUrl("files", fileId, "analysis"))).toMap())

    /** Aceptar/rechazar una etiqueta sugerida (editable). */
    fun decideAutoLabel(
        fileId: String, label: String, decision: String
    ): FileAnalysis = FileAnalysis.fromMap(executeJson(postJson(
        apiUrl("files", fileId, "auto-labels"),
        mapOf("label" to label, "decision" to decision))).toMap())

    /** pHash en el servidor desde miniaturas (lote acotado). */
    fun phashBackfill(limit: Int = 200): Pair<Long, Boolean> {
        val json = executeJson(postJson(
            apiUrl("analysis", "phash", "backfill"),
            mapOf("limit" to limit)))
        return json.optLong("stored") to
            json.optBoolean("pillow_available", true)
    }

    /** Manifiesto offline: archivos + motivos (favorito/reciente). */
    fun offlineManifest(): Pair<List<DriveFile>, Map<String, List<String>>> {
        val map = executeJson(get(apiUrl("offline", "manifest"))).toMap()
        val raw = map["files"] as? List<*> ?: emptyList<Any?>()
        val files = mutableListOf<DriveFile>()
        val reasons = mutableMapOf<String, List<String>>()
        for (item in raw) {
            @Suppress("UNCHECKED_CAST")
            val entry = item as? Map<String, Any?> ?: continue
            val file = DriveFile.fromMap(entry)
            if (file.id.isEmpty()) continue
            files += file
            val rawReasons = entry["offline_reasons"] as? List<*>
            reasons[file.id] =
                rawReasons?.filterIsInstance<String>() ?: emptyList()
        }
        return files to reasons
    }


    // ---- Clúster doméstico (servidor 1.29.0) ----
    fun clusterStatus(): ClusterStatus = ClusterStatus.fromMap(
        executeJson(get(apiUrl("cluster"))).toMap())

    fun clusterSyncNow(): Map<String, Any?> = executeJson(
        postJson(apiUrl("cluster", "sync-now"), emptyMap())).toMap()

    fun clusterRepair(): Map<String, Any?> = executeJson(
        postJson(apiUrl("cluster", "repair"), emptyMap())).toMap()

    fun clusterRebalance(): Map<String, Any?> = executeJson(
        postJson(apiUrl("cluster", "rebalance"), emptyMap())).toMap()

    private fun postJsonAs(
        credential: String, url: String, payload: Map<String, Any?>
    ): Request = Request.Builder().url(url).post(jsonBody(payload))
        .authorizedWith(credential).build()

    /** Admin: factor de réplica 1/2/3 (frase maestra explícita). */
    fun clusterSetReplicaFactor(master: String, factor: Int): ClusterStatus =
        ClusterStatus.fromMap(executeJson(
            postJsonAs(master, apiUrl("cluster", "settings"),
                mapOf("replica_factor" to factor))).toMap())

    /** Admin: une el nodo del QR escaneado a este clúster. */
    fun clusterAddNode(master: String, qrText: String): Map<String, Any?> =
        executeJson(
            postJsonAs(master, apiUrl("cluster", "nodes", "add"),
                mapOf("qr_text" to qrText))).toMap()

    fun clusterEvacuate(master: String, nodeId: String): Map<String, Any?> =
        executeJson(
            postJsonAs(master, apiUrl("cluster", "nodes", nodeId, "evacuate"),
                emptyMap())).toMap()

    fun clusterRemove(master: String, nodeId: String): Map<String, Any?> =
        executeJson(
            postJsonAs(master, apiUrl("cluster", "nodes", nodeId, "remove"),
                emptyMap())).toMap()

    // ---- Cómputo distribuido (servidor 1.30.0) ----
    fun clusterCompute(): ComputeStatus = ComputeStatus.fromMap(
        executeJson(get(apiUrl("cluster", "compute"))).toMap())

    fun clusterEnqueue(kind: String, limit: Int = 100):
            Map<String, Any?> = executeJson(
        postJson(apiUrl("cluster", "jobs"),
            mapOf("kind" to kind, "limit" to limit))).toMap()

    fun clusterRunJobs(maxJobs: Int = 10): Map<String, Any?> =
        executeJson(postJson(apiUrl("cluster", "jobs", "run-once"),
            mapOf("max_jobs" to maxJobs))).toMap()

    fun clusterJobCancel(jobId: String): Map<String, Any?> =
        executeJson(postJson(
            apiUrl("cluster", "jobs", jobId, "cancel"),
            emptyMap())).toMap()

    fun clusterJobRetry(jobId: String): Map<String, Any?> =
        executeJson(postJson(
            apiUrl("cluster", "jobs", jobId, "retry"),
            emptyMap())).toMap()

    /** Admin: política del planificador (frase maestra explícita). */
    fun clusterComputeSettings(
        master: String, settings: Map<String, Any?>
    ): Map<String, Any?> = executeJson(
        postJsonAs(master, apiUrl("cluster", "compute", "settings"),
            settings)).toMap()

    /** Admin: coloca/migra un servicio a un nodo (o "auto"). */
    fun clusterPlaceService(
        master: String, serviceId: String, nodeId: String = "auto"
    ): Map<String, Any?> = executeJson(
        postJsonAs(master,
            apiUrl("cluster", "services", serviceId, "place"),
            mapOf("node_id" to nodeId))).toMap()

    fun clusterResolveConflict(
        entityType: String, entityId: String, choice: String
    ): Map<String, Any?> = executeJson(
        postJson(apiUrl("cluster", "conflicts", "resolve"), mapOf(
            "entity_type" to entityType,
            "entity_id" to entityId,
            "choice" to choice))).toMap()


    // ---- Familia y permisos (servidor 1.31.0) ----
    fun familyOverview(): Map<String, Any?> =
        executeJson(get(apiUrl("family"))).toMap()

    fun familyFiles(): Map<String, Any?> =
        executeJson(get(apiUrl("family", "files"))).toMap()

    fun familyCreateUser(name: String, quotaBytes: Long?):
            Map<String, Any?> = executeJson(postJson(
                apiUrl("family", "users"),
                mapOf("name" to name, "quota_bytes" to quotaBytes)))
            .toMap()

    fun familyUpdateUser(userId: String, payload: Map<String, Any?>):
            Map<String, Any?> = executeJson(
                Request.Builder().url(apiUrl("family", "users", userId))
                    .patch(jsonBody(payload)).authorized().build())
            .toMap()

    fun familyRevokeDevices(userId: String): Map<String, Any?> =
        executeJson(postJson(
            apiUrl("family", "users", userId, "revoke-devices"),
            emptyMap())).toMap()

    fun familyInvite(userId: String): Map<String, Any?> =
        executeJson(postJson(
            apiUrl("family", "invitations"),
            mapOf("user_id" to userId, "ttl_hours" to 72))).toMap()

    fun familySharedAlbum(name: String, userIds: List<String>):
            Map<String, Any?> = executeJson(postJson(
                apiUrl("family", "shared-album"),
                mapOf("name" to name, "user_ids" to userIds,
                    "permission" to "edit"))).toMap()

    fun familySetPermission(
        userId: String, targetType: String, targetId: String,
        permission: String
    ): Map<String, Any?> = executeJson(postJson(
        apiUrl("family", "permissions"),
        mapOf("user_id" to userId, "target_type" to targetType,
            "target_id" to targetId,
            "permission" to permission))).toMap()

    fun familySetSpaceMember(
        spaceId: String, userId: String, permission: String
    ): Map<String, Any?> = executeJson(postJson(
        apiUrl("family", "spaces", spaceId, "members"),
        mapOf("user_id" to userId,
            "permission" to permission))).toMap()

    /** Acepta invitación familiar (sin credencial previa). */
    fun familyAcceptInvite(qrText: String, deviceName: String):
            Map<String, Any?> = executeJson(
                Request.Builder()
                    .url(apiUrl("family", "invite", "accept"))
                    .post(jsonBody(mapOf(
                        "qr_text" to qrText,
                        "device_name" to deviceName)))
                    .build()).toMap()

    fun familySetRemote(mode: String, endpoint: String):
            Map<String, Any?> = executeJson(postJson(
                apiUrl("family", "remote"),
                mapOf("mode" to mode,
                    "endpoint_label" to endpoint))).toMap()

    // ---- Experiencia bloque D (servidor 1.32.0) ----
    // Todo bajo /api/family/experience: la puerta central de
    // familia aplica permisos también a miembros no-admin.
    fun blockDGet(
        vararg segments: String, query: Map<String, String> = emptyMap()
    ): Map<String, Any?> = executeJson(
        get(apiUrl("family", "experience", *segments, query = query))
    ).toMap()

    fun blockDPost(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = executeJson(
        postJson(apiUrl("family", "experience", *segments), payload)
    ).toMap()

    fun blockDPut(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = executeJson(
        Request.Builder()
            .url(apiUrl("family", "experience", *segments))
            .put(jsonBody(payload)).authorized().build()
    ).toMap()

    fun blockDPatch(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = executeJson(
        Request.Builder()
            .url(apiUrl("family", "experience", *segments))
            .patch(jsonBody(payload)).authorized().build()
    ).toMap()

    fun blockDDelete(vararg segments: String): Map<String, Any?> =
        executeJson(delete(
            apiUrl("family", "experience", *segments))).toMap()

    /** Carátula incrustada de una pista (404 si no tiene). */
    fun musicCoverBytes(fileId: String): ByteArray = executeBytes(
        get(apiUrl("family", "experience", "music", "tracks",
            fileId, "cover")))

    /** Descarga familiar acotada por permisos (miembros incluidos). */
    fun familyDownloadUrl(fileId: String): String =
        apiUrl("family", "files", fileId, "download")

    fun familyThumbnailBytes(fileId: String): ByteArray =
        executeBytes(get(apiUrl("family", "files", fileId,
            "thumbnail")))

    // ---- Bloque C2 (servidor 1.20.0) ----
    fun c2Get(vararg segments: String): Map<String, Any?> =
        executeJson(get(apiUrl(*segments))).toMap()

    /** Experiencia por servicios (servidor 1.26.0, bloque 5). */
    fun experienceHome(locale: String): Map<String, Any?> =
        executeJson(get(apiUrl("experience", "home",
            query = mapOf("lang" to locale)))).toMap()

    fun globalSearch(query: String, locale: String):
            Map<String, Any?> = executeJson(get(apiUrl(
        "experience", "search",
        query = mapOf("q" to query, "lang" to locale)))).toMap()

    fun c2Post(payload: Map<String, Any?>, vararg segments: String):
        Map<String, Any?> = executeJson(
            postJson(apiUrl(*segments), payload)).toMap()

    fun c2Put(payload: Map<String, Any?>, vararg segments: String):
        Map<String, Any?> {
        val request = Request.Builder().url(apiUrl(*segments))
            .put(jsonBody(payload)).authorized().build()
        return executeJson(request).toMap()
    }

    fun c2Delete(vararg segments: String): Map<String, Any?> =
        executeJson(delete(apiUrl(*segments))).toMap()

    /** C3: descarga el paquete cifrado .rdbk en streaming y
     *  devuelve (bytes, sha256) para verificar contra el servidor. */
    fun downloadEncryptedBackup(
        backupId: String, destination: java.io.OutputStream
    ): Pair<Long, String> {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var written = 0L
        executeStreaming(
            get(apiUrl("backups", backupId, "encrypted", "download"))
        ) { input, _ ->
            written = copyStream(input, destination, 0, { _, _ -> }, digest)
        }
        return written to digest.digest()
            .joinToString("") { "%02x".format(it) }
    }

    fun allTags(): List<TagInfo> =
        TagInfo.listFromMap(executeJson(get(apiUrl("tags"))).toMap())

    private fun targetSegment(targetType: String): String =
        if (targetType == "album") "albums" else "files"

    fun tags(targetType: String, targetId: String): List<TagInfo> =
        TagInfo.listFromMap(executeJson(
            get(apiUrl(targetSegment(targetType), targetId, "tags")))
            .toMap())

    fun addTags(
        targetType: String, targetId: String, tags: List<String>
    ): List<TagInfo> = TagInfo.listFromMap(executeJson(postJson(
        apiUrl(targetSegment(targetType), targetId, "tags"),
        mapOf("tags" to tags))).toMap())

    fun removeTags(
        targetType: String, targetId: String, tags: List<String>
    ): List<TagInfo> = TagInfo.listFromMap(executeJson(postJson(
        apiUrl(targetSegment(targetType), targetId, "tags", "remove"),
        mapOf("tags" to tags))).toMap())

    fun comments(
        targetType: String, targetId: String
    ): List<DriveComment> = DriveComment.listFromMap(executeJson(
        get(apiUrl(targetSegment(targetType), targetId, "comments")))
        .toMap())

    fun addComment(
        targetType: String, targetId: String, body: String
    ): DriveComment = DriveComment.fromMap(
        executeJson(postJson(
            apiUrl(targetSegment(targetType), targetId, "comments"),
            mapOf("body" to body))).toMap().let {
            @Suppress("UNCHECKED_CAST")
            it["comment"] as? Map<String, Any?> ?: it
        })

    fun updateComment(commentId: String, body: String): DriveComment {
        val json = executeJson(Request.Builder()
            .url(apiUrl("comments", commentId))
            .patch(jsonBody(mapOf("body" to body)))
            .authorized().build())
        val map = json.toMap()
        @Suppress("UNCHECKED_CAST")
        return DriveComment.fromMap(
            map["comment"] as? Map<String, Any?> ?: map)
    }

    fun deleteComment(commentId: String) {
        executeJson(delete(apiUrl("comments", commentId)))
    }

    fun versions(fileId: String): List<FileVersion> =
        FileVersion.listFromMap(executeJson(
            get(apiUrl("files", fileId, "versions"))).toMap())

    fun restoreVersion(fileId: String, versionId: String): DriveFile {
        val json = executeJson(postEmpty(
            apiUrl("files", fileId, "versions", versionId, "restore")))
        return DriveFile.fromJson(json.getJSONObject("file"))
    }

    fun downloadVersion(
        fileId: String, versionId: String, destination: OutputStream
    ) {
        executeStreaming(get(apiUrl(
            "files", fileId, "versions", versionId, "download"))) {
            input, total -> copyStream(input, destination, total)
        }
    }

    /**
     * POST /api/files/taken-at/reconcile — aporta fechas locales
     * emparejadas por SHA-256 sin resubir; el servidor decide por
     * prioridad de fuente y devuelve {matched,updated,skipped,unknown}.
     * Lote vacío = no se llama. Un 404 es servidor sin la ruta: se
     * propaga, sin degradar a actualizaciones individuales.
     */
    fun reconcileTakenAt(
        items: List<TakenAtReconcileItem>
    ): TakenAtReconcileCounts {
        if (items.isEmpty()) return TakenAtReconcileCounts()
        val json = executeJson(
            postJson(
                apiUrl("files", "taken-at", "reconcile"),
                TakenAtReconcileLogic.payload(items)
            )
        )
        return TakenAtReconcileCounts.fromMap(json.toMap())
    }

    /**
     * Mapa puro -> JSON explícito: null viaja como null JSON (mover a
     * raíz) y las listas como arrays, sin depender del constructor
     * JSONObject(Map) de cada ROM.
     */
    // ---- Compartir temporal LAN (servidor 1.12.0) ----
    // Gestión autenticada con scope drive; el token del enlace solo
    // viene en la respuesta de creación. Un servidor viejo responde
    // 404 «Ruta no encontrada»: se traduce sin degradar a otra cosa.

    fun createShare(
        targetType: ShareTargetType,
        targetId: String,
        expiresInSeconds: Long,
        maxDownloads: Long?
    ): CreatedShare = shareCall {
        CreatedShare.fromJson(
            executeJson(
                postJson(
                    apiUrl("shares"),
                    ShareLogic.payload(
                        targetType, targetId, expiresInSeconds, maxDownloads)
                )
            )
        )
    }

    fun listShares(): List<TemporaryShare> = shareCall {
        TemporaryShare.listFromJson(executeJson(get(apiUrl("shares"))))
    }

    fun revokeShare(shareId: String): TemporaryShare = shareCall {
        TemporaryShare.fromEnvelopeJson(
            executeJson(postEmpty(apiUrl("shares", shareId, "revoke")))
        )
    }

    private fun <T> shareCall(block: () -> T): T = try {
        block()
    } catch (e: DriveException) {
        if (e.httpCode == 404 &&
            e.message?.contains("Ruta no encontrada") == true
        ) {
            throw DriveException(
                404,
                "El servidor NestStore aún no soporta compartir " +
                    "temporal (hace falta servidor 1.12.0).",
                cause = e
            )
        }
        throw e
    }

    private fun jsonBody(payload: Map<String, Any?>) =
        jsonObject(payload).toString().toRequestBody(JSON_MEDIA)

    /** Conversión recursiva mapa/lista -> JSONObject/JSONArray. */
    private fun jsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> jsonObject(
            value.entries.associate { it.key.toString() to it.value }
        )
        is List<*> -> org.json.JSONArray().apply {
            value.forEach { put(jsonValue(it)) }
        }
        else -> value
    }

    private fun jsonObject(payload: Map<String, Any?>): JSONObject =
        JSONObject().apply {
            for ((key, value) in payload) put(key, jsonValue(value))
        }

    private fun postJson(url: String, payload: Map<String, Any?>): Request =
        Request.Builder().url(url).post(jsonBody(payload))
            .authorized().build()

    enum class ImageKind(val action: String) { THUMBNAIL("thumbnail"), PREVIEW("preview") }

    /** Bytes de miniatura/preview autenticados; la credencial nunca va en la URL. */
    fun imageBytes(fileId: String, kind: ImageKind): ByteArray =
        executeBytes(get(apiUrl("files", fileId, kind.action)))

    /**
     * Sube un derivado generado en el realme (vídeo/PDF):
     * PUT /api/files/{id}/derivatives/thumbnail|preview con los bytes
     * JPEG y su SHA-256 en cabecera. La credencial va solo en Authorization.
     * Devuelve el archivo actualizado que manda el servidor.
     */
    fun uploadDerivative(fileId: String, kind: DerivativeKind, bytes: ByteArray): DriveFile {
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val json = executeJson(
            Request.Builder()
                .url(apiUrl("files", fileId, "derivatives", kind.segment))
                .put(bytes.toRequestBody("image/jpeg".toMediaType()))
                .header("X-Derivative-Sha256", sha256)
                .authorized()
                .build()
        )
        val fileJson = json.optJSONObject("file")
        return if (fileJson != null) DriveFile.fromJson(fileJson) else getFile(fileId)
    }

    /**
     * URL del original para streaming Range (reproductor interno). Sin
     * frase en la URL: va en [authHeaders], que el reproductor manda
     * como cabecera en cada petición (también en los Range de seek).
     */
    fun downloadUrl(fileId: String): String = apiUrl("files", fileId, "download")

    /**
     * URL del vídeo de una foto en movimiento para streaming Range
     * (GET /api/files/{id}/motion, MP4). Sin frase en la URL: va en
     * [authHeaders], igual que el original. Con [download] pide la
     * copia (?download=1) para exportar/compartir.
     */
    fun motionUrl(fileId: String, download: Boolean = false): String =
        apiUrl(
            "files", fileId, "motion",
            query = if (download) mapOf("download" to "1") else emptyMap()
        )

    /** Descarga por la ruta familiar (permisos aplicados). */
    fun downloadFamilyFile(fileId: String, destination: OutputStream) {
        executeStreaming(get(familyDownloadUrl(fileId))) { input, total ->
            copyStream(input, destination, total, { _, _ -> })
        }
    }

    /** Cabeceras de autenticación para streaming; nunca loguear su valor. */
    fun authHeaders(): Map<String, String> = mapOf("Authorization" to "Bearer $credential")

    /** Descarga el original en streaming al destino (p. ej. caché para compartir). */
    fun downloadOriginal(
        fileId: String,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        executeStreaming(get(apiUrl("files", fileId, "download"))) { input, total ->
            copyStream(input, destination, total, onProgress)
        }
    }

    /** Descarga el vídeo extraído de una foto en movimiento (?download=1). */
    fun downloadMotion(
        fileId: String,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        executeStreaming(get(motionUrl(fileId, download = true))) { input, total ->
            copyStream(input, destination, total, onProgress)
        }
    }

    // ---- Copias de seguridad externas (paquetes incrementales) ----

    fun listBackups(): List<BackupPackage> =
        BackupPackage.listFromJson(executeJson(get(apiUrl("backups"))))

    fun getBackup(backupId: String): BackupPackage =
        backupFromJson(executeJson(get(apiUrl("backups", backupId))))

    /**
     * Crea el paquete incremental con todo lo aún sin copia externa.
     * Puede responder 409 (sin pendientes o paquete ya listo): el mensaje
     * del servidor llega en DriveException y lo muestra la UI tal cual.
     * Crear el paquete NO confirma nada: sigue solo en el servidor.
     */
    fun createBackup(): BackupPackage =
        backupFromJson(executeJson(postEmpty(apiUrl("backups"))))

    /** POST devuelve el objeto directo; GET /{id} lo envuelve en {"backup":…}. */
    private fun backupFromJson(json: JSONObject): BackupPackage =
        BackupPackage.fromJson(json.optJSONObject("backup") ?: json)

    /**
     * Descarga el paquete en streaming calculando su SHA-256 mientras
     * escribe, y solo lo da por bueno si tamaño y hash coinciden con los
     * declarados por el servidor. Si no coinciden, lanza DriveException y
     * el archivo destino queda como no válido (la UI avisa de borrarlo);
     * nunca se marca verificado ni se confirma automáticamente.
     */
    fun downloadBackup(
        pkg: BackupPackage,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): BackupDownloadResult {
        pkg.validationError()?.let { throw DriveException(0, it) }
        if (pkg.status == BackupStatus.UNAVAILABLE) {
            throw DriveException(0, "El paquete ya no está disponible en el servidor.")
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = try {
            var written = 0L
            executeStreaming(get(apiUrl("backups", pkg.id, "download"))) { input, _ ->
                written = copyStream(input, destination, pkg.size, onProgress, digest)
            }
            written
        } catch (e: DriveException) {
            throw e
        } catch (e: IOException) {
            throw DriveException(
                0,
                "La descarga se interrumpió (${e.message ?: "error de escritura/red"}). " +
                    "El archivo destino no es válido: bórralo y reinténtalo.",
                cause = e
            )
        }
        val result = BackupDownloadResult(
            bytes = bytes,
            sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        )
        result.verificationError(pkg)?.let { problem ->
            throw DriveException(
                0,
                "Descarga no válida: $problem. El archivo destino no es válido: " +
                    "bórralo y reinténtalo. No se ha marcado como verificado " +
                    "ni confirmado."
            )
        }
        return result
    }

    /**
     * Confirma con evidencia que el paquete ya está copiado fuera.
     * Solo tras la confirmación explícita del usuario en la UI.
     * Devuelve el instante de confirmación (epoch s) si el servidor lo manda.
     */
    fun confirmBackup(
        pkg: BackupPackage, evidenceType: String,
        destinationLabel: String
    ): Long? {
        // Fiabilidad (1.36.0): sin evidencia no se confirma; el
        // servidor exige tipo + SHA-256 + tamaño exactos de la
        // copia externa + reconocimiento explícito.
        val evidence = es.redmidrive.app.reliability
            .ReliabilityLogic.evidence(
                evidenceType, pkg.sha256, pkg.size, destinationLabel)
        val json = executeJson(postJson(
            apiUrl("backups", pkg.id, "confirm"),
            mapOf("evidence" to evidence)))
        val nested = json.optJSONObject("backup")
        val confirmedAt = when {
            !json.isNull("confirmed_at") -> json.optLong("confirmed_at")
            nested != null && !nested.isNull("confirmed_at") ->
                nested.optLong("confirmed_at")
            else -> 0L
        }
        return confirmedAt.takeIf { it > 0 }
    }

    // ---- Autoactualización de la APK (servidor 1.3.0) ----

    /** Manifiesto publicado, o null si el servidor no tiene actualización. */
    fun appUpdate(): AppUpdate? {
        val json = try {
            executeJson(get(apiUrl("app-update")))
        } catch (e: DriveException) {
            if (e.httpCode == 404) return null
            throw e
        }
        val update = json.optJSONObject("update") ?: return null
        return AppUpdate.fromJson(update)
    }

    /** Descarga la APK publicada en streaming, con progreso 0..1 si se conoce el tamaño. */
    fun downloadAppUpdate(
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        executeStreaming(get(apiUrl("app-update", "download"))) { input, total ->
            copyStream(input, destination, total, onProgress)
        }
    }


    // ---- Dispositivos emparejados (servidor 1.7.0) ----
    // Gestión de otros = solo frase maestra explícita; un token de
    // dispositivo recibe 403. El token devuelto al emparejar se muestra
    // una sola vez: lo guarda PairingManager cifrado, nunca se loguea.

    /** POST /api/devices/pair — solo con la frase maestra explícita. */
    fun pairDevice(name: String, masterCredential: String): PairResult {
        val clean = PairingLogic.sanitizeDeviceName(name, "Android")
        val payload = JSONObject().put("name", clean)
        val json = executeJson(
            Request.Builder().url(apiUrl("devices", "pair"))
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .authorizedWith(masterCredential).build()
        )
        return PairResult.fromJson(json)
    }

    /** GET /api/devices/me — con el token a verificar o con la maestra. */
    fun deviceMe(explicitCredential: String = credential): DeviceMe =
        DeviceMe.fromJson(
            executeJson(
                Request.Builder().url(apiUrl("devices", "me")).get()
                    .authorizedWith(explicitCredential).build()
            )
        )

    /** GET /api/devices — solo frase maestra explícita. */
    fun listDevices(masterCredential: String): List<DriveDevice> {
        val value = executeJsonValue(
            Request.Builder().url(apiUrl("devices")).get()
                .authorizedWith(masterCredential).build()
        )
        return when (value) {
            is JSONObject -> DriveDevice.listFromJson(value)
            is org.json.JSONArray -> DriveDevice.listFromMap(
                mapOf("devices" to value.toMapList())
            )
            else -> emptyList()
        }
    }

    /** PATCH /api/devices/me — renombra este dispositivo con su token. */
    fun renameMyDevice(
        name: String,
        explicitCredential: String = credential
    ): DriveDevice? = patchDevice(
        apiUrl("devices", "me"), name, explicitCredential
    )

    /** PATCH /api/devices/{id} — solo frase maestra explícita. */
    fun renameDevice(
        deviceId: String,
        name: String,
        masterCredential: String
    ): DriveDevice? = patchDevice(
        apiUrl("devices", deviceId), name, masterCredential
    )

    /** POST /api/devices/me/revoke — revoca este dispositivo con su token. */
    fun revokeMyDevice(explicitCredential: String = credential): DriveDevice? =
        revokeDeviceAt(apiUrl("devices", "me", "revoke"), explicitCredential)

    /** POST /api/devices/{id}/revoke — solo frase maestra explícita. */
    fun revokeDevice(deviceId: String, masterCredential: String): DriveDevice? =
        revokeDeviceAt(apiUrl("devices", deviceId, "revoke"), masterCredential)

    private fun patchDevice(
        url: String,
        name: String,
        explicitCredential: String
    ): DriveDevice? {
        val clean = PairingLogic.sanitizeDeviceName(name, "")
        if (clean.isEmpty()) {
            throw DriveException(0, "El nombre del dispositivo no puede estar vacío.")
        }
        val payload = JSONObject().put("name", clean)
        val json = executeJson(
            Request.Builder().url(url)
                .patch(payload.toString().toRequestBody(JSON_MEDIA))
                .authorizedWith(explicitCredential).build()
        )
        return DriveDevice.fromEnvelopeJson(json)
    }

    private fun revokeDeviceAt(
        url: String,
        explicitCredential: String
    ): DriveDevice? {
        val json = executeJson(
            Request.Builder().url(url)
                .post(ByteArray(0).toRequestBody(null))
                .authorizedWith(explicitCredential).build()
        )
        return DriveDevice.fromEnvelopeJson(json)
    }

    /** Primer campo numérico presente (null si el servidor no lo declara). */
    private fun JSONObject.optNullableLong(vararg keys: String): Long? {
        for (key in keys) {
            if (has(key) && !isNull(key)) return optLong(key)
        }
        return null
    }

    private fun apiUrl(vararg segments: String, query: Map<String, String> = emptyMap()): String =
        buildApiUrl(baseUrl, segments.asList(), query)

    private fun get(url: String): Request =
        Request.Builder().url(url).get().authorized().build()

    private fun delete(url: String): Request =
        Request.Builder().url(url).delete().authorized().build()

    private fun postEmpty(url: String): Request =
        Request.Builder().url(url).post(ByteArray(0).toRequestBody(null))
            .authorized().build()

    private fun Request.Builder.authorized(): Request.Builder =
        authorizedWith(credential)

    private fun Request.Builder.authorizedWith(explicit: String): Request.Builder =
        header("Authorization", "Bearer $explicit")
            .header("Accept-Language",
                es.redmidrive.app.i18n.I18n.current)

    private fun executeJson(request: Request): JSONObject = execute(request) { response ->
        val text = response.body?.string().orEmpty()
        if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /** Como [executeJson] pero acepta objeto o array en la raíz. */
    private fun executeJsonValue(request: Request): Any = execute(request) { response ->
        val text = response.body?.string().orEmpty()
        if (text.isBlank()) JSONObject() else org.json.JSONTokener(text).nextValue()
    }

    private fun executeBytes(request: Request): ByteArray = execute(request) { response ->
        response.body?.bytes() ?: ByteArray(0)
    }

    private fun executeStreaming(
        request: Request,
        sink: (java.io.InputStream, totalBytes: Long) -> Unit
    ) {
        execute(request) { response ->
            val body = response.body ?: throw DriveException(0, "Respuesta vacía del servidor.")
            body.byteStream().use { sink(it, body.contentLength()) }
        }
    }

    /**
     * Copia en streaming compartida (original, APK, paquete de backup):
     * progreso opcional y SHA-256 opcional calculado mientras escribe.
     * Devuelve los bytes escritos; no cierra el destino (lo hace el llamante).
     */
    private fun copyStream(
        input: java.io.InputStream,
        destination: OutputStream,
        totalBytes: Long,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        digest: java.security.MessageDigest? = null
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var downloaded = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            destination.write(buffer, 0, read)
            digest?.update(buffer, 0, read)
            downloaded += read
            onProgress(downloaded, totalBytes)
        }
        destination.flush()
        return downloaded
    }

    /** Ejecución HTTP compartida: red, errores de API y cierre de respuesta. */
    private fun <T> execute(request: Request, read: (okhttp3.Response) -> T): T {
        val response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            throw DriveException(
                0,
                "Sin conexión con el servidor (${e.message ?: "error de red"}). " +
                    "Comprueba que estés en la Wi-Fi de casa y NestStore encendido.",
                cause = e
            )
        }
        response.use {
            if (!it.isSuccessful) {
                val text = it.body?.string().orEmpty()
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                val rawServerMessage =
                    parsed?.optString("error").orEmpty().trim()
                // Detalle del servidor solo si es texto humano corto:
                // nunca JSON crudo ni volcados (v1.48.0). En English
                // manda error_localized del servidor (Accept-Language)
                // o el catálogo local por código; el detalle ES no se
                // mezcla en la UI inglesa.
                val english =
                    es.redmidrive.app.i18n.I18n.current == "en"
                val localized = parsed
                    ?.optString("error_localized").orEmpty().trim()
                val serverMessage = when {
                    english && localized.isNotEmpty() -> localized
                    english -> es.redmidrive.app.i18n.I18n.errorFor(
                        it.code, parsed?.optString("code"))
                    rawServerMessage.startsWith("{") ||
                        rawServerMessage.startsWith("[") ||
                        rawServerMessage.length > 300 -> ""
                    else -> rawServerMessage
                }
                val offset = if (parsed?.has("offset") == true) parsed.optLong("offset") else null
                val message = if (english) {
                    // Localizado + código/ruta para diagnosticar.
                    serverMessage + " (" + it.code + ", " +
                        request.url.encodedPath + ")"
                } else when (it.code) {
                    401 -> "Credencial no válida o dispositivo revocado (401). " +
                        "Revisa Ajustes → Seguridad."
                    403 -> serverMessage.ifEmpty {
                        "Operación no permitida con esta credencial (403): " +
                            "gestionar dispositivos necesita la frase maestra."
                    }
                    // La ruta en el mensaje permite traducir 404 de
                    // funciones nuevas (p. ej. bulk) sin adivinar.
                    404 -> (serverMessage.ifEmpty {
                        "No encontrado en el servidor"
                    }) + " (404, ${request.url.encodedPath})"
                    409 -> serverMessage.ifEmpty { "Conflicto en el servidor (409)." }
                    413 -> serverMessage.ifEmpty {
                        "Archivo o fragmento demasiado grande (413)."
                    }
                    422 -> "El servidor rechazó el archivo: el SHA-256 no coincide (422)."
                    else -> "El servidor respondió ${it.code}" +
                        if (serverMessage.isNotEmpty()) ": $serverMessage" else "."
                }
                throw DriveException(it.code, message, serverOffset = offset)
            }
            return read(it)
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        const val CHUNK_BYTES = 4 * 1024 * 1024 // 4 MiB inicial (adaptativo a 8)
        const val CHUNK_MAX_BYTES = 8 * 1024 * 1024 // máximo del servidor

        /**
         * OkHttp único con keep-alive: pool de 4 conexiones (2 subidas
         * en paralelo + galería/descubrimiento), TCP_NODELAY para que
         * las respuestas pequeñas (offset) no esperen a Nagle, y
         * timeouts por operación (sin callTimeout total: un PATCH de
         * 8 MiB lento pero vivo no debe cortarse).
         */
        val sharedHttp: OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .socketFactory(NoDelaySocketFactory)
            .build()

        /** Tope de páginas live-hashes: 1000 × 200 = 200 000 vivos. */
        const val MAX_LIVE_HASH_PAGES = 1000

        /**
         * Construye URLs de la API sin sobrecargas ambiguas: un único camino
         * para segmentos + query (la antigua sobrecarga (segment, query) se
         * resolvía a sí misma y provocaba StackOverflowError al listar).
         */
        fun buildApiUrl(
            baseUrl: String,
            segments: List<String>,
            query: Map<String, String> = emptyMap()
        ): String {
            val builder = "$baseUrl/api".toHttpUrl().newBuilder()
            segments.forEach { builder.addPathSegment(it) }
            query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
            return builder.build().toString()
        }
    }
}

/**
 * SocketFactory que activa TCP_NODELAY en cada socket creado: en LAN
 * las respuestas cortas de offset/complete no deben esperar el
 * temporizador de Nagle (~40 ms por fragmento en el peor caso).
 */
object NoDelaySocketFactory : javax.net.SocketFactory() {
    private val delegate = javax.net.SocketFactory.getDefault()

    private fun noDelay(socket: java.net.Socket): java.net.Socket =
        socket.apply { runCatching { tcpNoDelay = true } }

    override fun createSocket(): java.net.Socket =
        noDelay(delegate.createSocket())

    override fun createSocket(
        host: String, port: Int
    ): java.net.Socket = noDelay(delegate.createSocket(host, port))

    override fun createSocket(
        host: String, port: Int,
        localHost: java.net.InetAddress, localPort: Int
    ): java.net.Socket = noDelay(
        delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(
        address: java.net.InetAddress, port: Int
    ): java.net.Socket = noDelay(delegate.createSocket(address, port))

    override fun createSocket(
        address: java.net.InetAddress, port: Int,
        localAddress: java.net.InetAddress, localPort: Int
    ): java.net.Socket = noDelay(
        delegate.createSocket(address, port, localAddress, localPort))
}

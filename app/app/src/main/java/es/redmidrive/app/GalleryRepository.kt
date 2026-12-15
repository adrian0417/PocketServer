package es.redmidrive.app

import android.content.Context
import java.io.OutputStream
import es.redmidrive.app.cleanup.CleanupData
import es.redmidrive.app.cleanup.TagInfo
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sharing.CreatedShare
import es.redmidrive.app.sharing.ShareLogic
import es.redmidrive.app.sharing.ShareTargetType
import es.redmidrive.app.sharing.TemporaryShare
import es.redmidrive.app.theme.AlbumDraft
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.analysis.AnalysisKind
import es.redmidrive.app.cluster.ClusterLogic
import es.redmidrive.app.cluster.ClusterStatus
import es.redmidrive.app.cluster.ComputeStatus

/**
 * Repositorio de galería: reutiliza descubrimiento + identidad fijada y el
 * único DriveClient, siempre con la credencial normal (token verificado o
 * maestra en transición; el descubrimiento empareja automáticamente).
 * Cachea el cliente verificado; ante un fallo de red o un 401 en lecturas
 * invalida, redescubre (IP nueva, token revocado/re-emparejo) y reintenta
 * una vez. Las mutaciones no se reintentan a ciegas para no duplicar efectos.
 */
class GalleryRepository(
    private val context: Context,
    private val settings: Settings
) {
    @Volatile private var client: DriveClient? = null
    // Serializa el descubrimiento: galería, actualización diferida, copias
    // y sincronización no deben resolver LAN a la vez compitiendo por
    // settings/cliente (visto en logs: pares health+stats repetidos sin
    // llegar a pedir /api/files).
    private val resolveLock = Any()
    @Volatile var serverVersion: String = ""
        private set
    /** False tras un 404 de /api/trash: no repetirlo en cada refresco. */
    @Volatile private var bulkSummarySupported: Boolean? = null

    fun invalidate() {
        client = null
        // El servidor pudo actualizarse: reintentar /api/trash.
        bulkSummarySupported = null
    }

    private fun ensureClient(onStatus: (String) -> Unit = {}): DriveClient =
        synchronized(resolveLock) { ensureClientLocked(onStatus) }

    private fun ensureClientLocked(onStatus: (String) -> Unit): DriveClient {
        client?.let { return it }
        return when (val result = ServerDiscovery.resolve(context, settings, onStatus)) {
            is ServerDiscovery.Result.Found -> {
                serverVersion = result.verified.health.version
                val base = DriveClient(
                    result.verified.url, result.verified.credential)
                // Clúster (v1.42.0): leer del nodo más rápido
                // (latencia /health medida, identidad verificada y
                // credencial comprobada). Cualquier fallo deja el
                // nodo descubierto, como siempre.
                chooseReadNode(base).also { client = it }
            }
            is ServerDiscovery.Result.AuthFailed -> throw DriveException(401, result.message)
            is ServerDiscovery.Result.NotFound -> throw DriveException(0, result.message)
        }
    }

    private fun chooseReadNode(base: DriveClient): DriveClient {
        return try {
            val status = base.clusterStatus()
            if (status.onlineNodes.size <= 1) return base
            val latencies = mutableMapOf<String, Long>()
            for (node in status.onlineNodes) {
                val started = System.currentTimeMillis()
                val probe = DriveClient(node.baseUrl, "")
                    .healthProbe(timeoutMs = 1_200)
                if (probe.health?.serverId == node.nodeId) {
                    latencies[node.nodeId] =
                        System.currentTimeMillis() - started
                }
            }
            val target = ClusterLogic.readTarget(status, latencies)
                ?: return base
            if (target.baseUrl == base.baseUrl) return base
            val candidate = base.withBaseUrl(target.baseUrl)
            candidate.stats()  // credencial replicada verificada
            candidate
        } catch (e: Exception) {
            base
        }
    }

    // ---- Clúster doméstico (v1.42.0) ----
    fun clusterStatus(): ClusterStatus = read { it.clusterStatus() }

    fun clusterSyncNow(): Map<String, Any?> =
        mutate { it.clusterSyncNow() }

    fun clusterRepair(): Map<String, Any?> =
        mutate { it.clusterRepair() }

    fun clusterSetReplicaFactor(master: String, factor: Int): ClusterStatus =
        mutate { it.clusterSetReplicaFactor(master, factor) }

    fun clusterAddNode(master: String, qrText: String): Map<String, Any?> =
        mutate { it.clusterAddNode(master, qrText) }

    fun clusterEvacuate(master: String, nodeId: String): Map<String, Any?> =
        mutate { it.clusterEvacuate(master, nodeId) }

    fun clusterRemove(master: String, nodeId: String): Map<String, Any?> =
        mutate { it.clusterRemove(master, nodeId) }

    fun clusterResolveConflict(
        entityType: String, entityId: String, choice: String
    ): Map<String, Any?> = mutate {
        it.clusterResolveConflict(entityType, entityId, choice)
    }

    // ---- Cómputo distribuido (v1.43.0) ----
    fun clusterCompute(): ComputeStatus = read { it.clusterCompute() }

    fun clusterEnqueue(kind: String): Map<String, Any?> =
        mutate { it.clusterEnqueue(kind) }

    fun clusterRunJobs(): Map<String, Any?> =
        mutate { it.clusterRunJobs() }

    fun clusterJobCancel(jobId: String): Map<String, Any?> =
        mutate { it.clusterJobCancel(jobId) }

    fun clusterJobRetry(jobId: String): Map<String, Any?> =
        mutate { it.clusterJobRetry(jobId) }

    fun clusterComputeSettings(
        master: String, settings: Map<String, Any?>
    ): Map<String, Any?> =
        mutate { it.clusterComputeSettings(master, settings) }

    fun clusterPlaceService(
        master: String, serviceId: String, nodeId: String = "auto"
    ): Map<String, Any?> =
        mutate { it.clusterPlaceService(master, serviceId, nodeId) }

    private fun <T> read(onStatus: (String) -> Unit = {}, block: (DriveClient) -> T): T {
        return try {
            block(ensureClient(onStatus))
        } catch (e: DriveException) {
            // Red (IP cambiada) o 401 (token revocado a mitad de sesión):
            // redescubrir una vez — el descubrimiento descarta el token,
            // re-empareja si hay maestra o devuelve el estado revocado.
            if (e.httpCode != 0 && e.httpCode != 401) throw e
            invalidate()
            block(ensureClient(onStatus))
        }
    }

    private fun <T> mutate(block: (DriveClient) -> T): T {
        return try {
            block(ensureClient())
        } catch (e: DriveException) {
            if (e.httpCode == 0 || e.httpCode == 401) invalidate()
            throw e
        }
    }

    fun loadPage(
        filter: GalleryFilter,
        cursor: String?,
        onStatus: (String) -> Unit = {}
    ): FilePage = read(onStatus) { it.listFiles(filter, cursor) }

    fun folders(): List<DriveFolder> = read { it.listFolders() }

    fun imageBytes(file: DriveFile, kind: DriveClient.ImageKind): ByteArray =
        read { it.imageBytes(file.id, kind) }

    fun file(fileId: String): DriveFile = read { it.getFile(fileId) }

    /** Sube un derivado generado en el realme; sin reintento ciego. */
    fun uploadDerivative(file: DriveFile, kind: DerivativeKind, bytes: ByteArray): DriveFile =
        mutate { it.uploadDerivative(file.id, kind, bytes) }

    /**
     * Destino de streaming del reproductor: URL del original del cliente
     * ya verificado + cabeceras Authorization (nunca frase en la URL).
     */
    fun streamTarget(file: DriveFile): Pair<String, Map<String, String>> =
        read { client -> client.downloadUrl(file.id) to client.authHeaders() }

    fun downloadOriginal(
        file: DriveFile,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) = mutate { it.downloadOriginal(file.id, destination, onProgress) }

    /** Streaming Range del vídeo de una foto en movimiento (auth en cabecera). */
    fun motionStreamTarget(file: DriveFile): Pair<String, Map<String, String>> =
        read { client -> client.motionUrl(file.id) to client.authHeaders() }

    fun downloadMotion(
        file: DriveFile,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) = mutate { it.downloadMotion(file.id, destination, onProgress) }

    fun setFavorite(file: DriveFile, favorite: Boolean): DriveFile =
        mutate { it.updateFile(file.id, favorite = favorite) }

    fun rename(file: DriveFile, name: String): DriveFile =
        mutate { it.updateFile(file.id, name = name) }

    fun move(file: DriveFile, folder: DriveFolder?): DriveFile =
        mutate {
            if (folder == null) it.updateFile(file.id, moveToRoot = true)
            else it.updateFile(file.id, folderId = folder.id)
        }

    fun trash(file: DriveFile) = mutate { it.trashFile(file.id) }

    fun restore(file: DriveFile): DriveFile = mutate { it.restoreFile(file.id) }

    fun purge(file: DriveFile) = mutate { it.purgeFile(file.id) }

    // ---- Borrado masivo (v1.10.0) ----
    // Las mutaciones bulk no se reintentan ni degradan a operaciones
    // individuales: o el servidor las hace atómicas o se informa del error.

    fun bulkTrashAll(): BulkResult = mutate { it.bulkTrashAll() }

    fun bulkRestoreAll(): BulkResult = mutate { it.bulkRestoreAll() }

    fun bulkPurgeTrash(): BulkResult = mutate { it.bulkPurgeTrash() }

    fun bulkAction(action: BulkAction): BulkResult = when (action) {
        BulkAction.TRASH_ALL -> bulkTrashAll()
        BulkAction.RESTORE_ALL -> bulkRestoreAll()
        BulkAction.PURGE_TRASH -> bulkPurgeTrash()
    }

    /**
     * Recuento para el diálogo de confirmación: /api/trash + /api/stats
     * (servidor 1.8.0); si el servidor aún no tiene /api/trash (404),
     * se calcula paginando el listado (solo lectura, tope de seguridad).
     * Otros errores se propagan: confirmar a ciegas no es aceptable.
     */
    fun bulkSummary(): BulkSummary {
        if (bulkSummarySupported == false) return bulkSummaryByPaging()
        return try {
            read { it.bulkSummary() }.also { bulkSummarySupported = true }
        } catch (e: DriveException) {
            if (e.httpCode != 404) throw e
            bulkSummarySupported = false
            bulkSummaryByPaging()
        }
    }

    /**
     * Resumen oportunista para pintar contadores: /api/trash + /api/stats,
     * sin paginar en cada refresco. Null si el servidor no lo soporta.
     */
    fun bulkSummaryIfSupported(): BulkSummary? {
        if (bulkSummarySupported == false) return null
        return try {
            read { it.bulkSummary() }.also { bulkSummarySupported = true }
        } catch (e: DriveException) {
            if (e.httpCode == 404) {
                bulkSummarySupported = false
                null
            } else throw e
        }
    }

    private fun bulkSummaryByPaging(): BulkSummary {
        var truncated = false
        fun totals(trashed: Boolean): Triple<Long, Long, List<Long>> {
            var count = 0L
            var bytes = 0L
            val deletedAt = mutableListOf<Long>()
            var cursor: String? = null
            var pages = 0
            do {
                val filter = GalleryFilter(trashed = trashed)
                // Recuento exacto paginando por cursor (200/página, el
                // máximo que acepta queryParams) hasta agotar o el tope.
                val page = read { client ->
                    client.listFiles(filter, cursor, limit = 200)
                }
                count += page.files.size
                bytes += page.files.sumOf { it.size }
                page.files.mapNotNull { it.deletedAtSec }
                    .forEach { deletedAt += it }
                cursor = page.nextCursor
                pages++
                if (cursor != null && pages >= MAX_SUMMARY_PAGES) {
                    truncated = true
                    break
                }
            } while (cursor != null)
            return Triple(count, bytes, deletedAt)
        }
        val (liveCount, liveBytes, _) = totals(trashed = false)
        val (trashedCount, trashedBytes, deletedAt) = totals(trashed = true)
        return BulkSummary(
            liveCount = liveCount,
            liveBytes = liveBytes,
            trashedCount = trashedCount,
            trashedBytes = trashedBytes,
            oldestDeletedAtSec = deletedAt.minOrNull(),
            newestDeletedAtSec = deletedAt.maxOrNull(),
            truncated = truncated
        )
    }

    fun createFolder(name: String, parentId: String? = null): DriveFolder =
        mutate { it.createFolder(name, parentId) }

    fun renameFolder(folder: DriveFolder, name: String): DriveFolder =
        mutate { it.renameFolder(folder.id, name) }

    fun deleteFolder(folder: DriveFolder) = mutate { it.deleteFolder(folder.id) }

    // ---- Línea de tiempo y álbumes (v1.13.0; servidor 1.10.0) ----
    // Lecturas con redescubrimiento ante red/401 como el resto;
    // mutaciones sin reintento ciego (no duplicar efectos).

    fun timelinePage(
        query: TimelineQuery,
        cursor: String?,
        limit: Int = GalleryFilter.PAGE_SIZE,
        onStatus: (String) -> Unit = {}
    ): FilePage = read(onStatus) { it.timeline(query, cursor, limit) }

    /** Índice completo de cronología para el scrubber (v1.40.0). */
    fun timelineIndex(
        query: TimelineQuery,
        onStatus: (String) -> Unit = {}
    ): TimelineIndex = read(onStatus) { it.timelineIndex(query) }

    // Más Drive (v1.19.0): Inicio, búsqueda avanzada y actividad.
    fun home(onStatus: (String) -> Unit = {}): HomeData =
        read(onStatus) { it.home() }

    fun searchPage(
        filters: AdvancedSearch,
        query: String,
        sort: FileSort,
        trashed: Boolean = false,
        cursor: String? = null,
        onStatus: (String) -> Unit = {}
    ): FilePage = read(onStatus) {
        it.search(filters, query, sort, trashed, cursor)
    }

    fun activityPage(
        category: String? = null,
        cursor: String? = null
    ): ActivityPage = read { it.activity(category, cursor) }

    fun fileWithLocation(fileId: String): DriveFile =
        read { it.getFileWithLocation(fileId) }

    fun albums(): List<Album> = read { it.listAlbums() }

    fun createAlbum(name: String): Album = mutate { it.createAlbum(name) }

    fun createAlbum(draft: AlbumDraft): Album =
        mutate { it.createAlbum(draft) }

    fun renameAlbum(album: Album, name: String): Album =
        mutate { it.renameAlbum(album.id, name) }

    fun updateAlbum(
        album: Album,
        draft: AlbumDraft,
        manualOrder: List<String>? = null
    ): Album = mutate { it.updateAlbum(album.id, draft, manualOrder) }

    fun deleteAlbum(album: Album) = mutate { it.deleteAlbum(album.id) }

    fun albumFilesPage(
        albumId: String,
        query: TimelineQuery,
        cursor: String?,
        limit: Int = GalleryFilter.PAGE_SIZE,
        sort: AlbumSortOrder? = null
    ): FilePage = read {
        it.albumFiles(albumId, query, cursor, limit, sort)
    }

    fun addFilesToAlbum(
        albumId: String, fileIds: List<String>
    ): AlbumMembershipResult = mutate { it.addFilesToAlbum(albumId, fileIds) }

    fun removeFilesFromAlbum(
        albumId: String, fileIds: List<String>
    ): AlbumMembershipResult =
        mutate { it.removeFilesFromAlbum(albumId, fileIds) }

    fun bulkFileAction(
        action: BulkFileAction,
        fileIds: List<String>,
        folderId: String? = null,
        albumId: String? = null,
        confirm: Boolean = false,
        tags: List<String> = emptyList()
    ): BulkFilesResult = mutate {
        it.bulkFileAction(action, fileIds, folderId, albumId, confirm, tags)
    }

    /**
     * Reconciliación taken_at: mutación idempotente por lote, sin
     * reintento ciego (un lote a medias se informa y se puede repetir
     * la pasada; el servidor cuenta ya correctos lo ya aplicado).
     */
    // ---- Más Drive 3B (servidor 1.15.0) ----
    fun cleanup(): CleanupData = read { it.cleanup() }

    fun cleanupAction(
        action: String, fileIds: List<String>,
        keepFileId: String? = null
    ) = mutate { it.cleanupAction(action, fileIds, keepFileId) }

    // ---- Análisis derivado local (servidor 1.19.0, C1) ----
    fun analysisStatus() = read { it.analysisStatus() }

    fun similarGroups() = read { it.similarGroups() }

    fun fileAnalysis(fileId: String) = read { it.fileAnalysis(fileId) }

    fun decideAutoLabel(fileId: String, label: String, decision: String) =
        mutate { it.decideAutoLabel(fileId, label, decision) }

    fun phashBackfill() = mutate { it.phashBackfill() }

    /** Cliente verificado para el worker de análisis (mismo pool). */
    fun analysisClient(): DriveClient = ensureClient()

    fun experienceHome(locale: String): Map<String, Any?> =
        read { it.experienceHome(locale) }

    fun globalSearch(query: String, locale: String):
            Map<String, Any?> = read { it.globalSearch(query, locale) }

    fun offlineManifest() = read { it.offlineManifest() }

    fun allTags(): List<TagInfo> = read { it.allTags() }

    fun tags(targetType: String, targetId: String) =
        read { it.tags(targetType, targetId) }

    fun addTags(targetType: String, targetId: String, tags: List<String>) =
        mutate { it.addTags(targetType, targetId, tags) }

    fun removeTags(
        targetType: String, targetId: String, tags: List<String>
    ) = mutate { it.removeTags(targetType, targetId, tags) }

    fun comments(targetType: String, targetId: String) =
        read { it.comments(targetType, targetId) }

    fun addComment(targetType: String, targetId: String, body: String) =
        mutate { it.addComment(targetType, targetId, body) }

    fun updateComment(commentId: String, body: String) =
        mutate { it.updateComment(commentId, body) }

    fun deleteComment(commentId: String) =
        mutate { it.deleteComment(commentId) }

    fun versions(fileId: String) = read { it.versions(fileId) }

    fun restoreVersion(fileId: String, versionId: String) =
        mutate { it.restoreVersion(fileId, versionId) }

    fun downloadVersion(
        fileId: String, versionId: String, destination: OutputStream
    ) = mutate { it.downloadVersion(fileId, versionId, destination) }

    fun reconcileTakenAt(
        items: List<TakenAtReconcileItem>
    ): TakenAtReconcileCounts = mutate { it.reconcileTakenAt(items) }

    /**
     * Hashes vivos verificables para «Liberar espacio»: misma identidad
     * fijada y credencial normal que el resto. Lectura con
     * redescubrimiento ante red/401 (repetir la paginación es inocuo).
     * Un 404 significa servidor sin live-hashes y se propaga tal cual:
     * sin object_verified no se ofrece ningún borrado.
     */
    fun liveHashes(
        isCancelled: () -> Boolean = { false },
        onPage: (fetched: Int) -> Unit = {}
    ): List<ServerLiveHash> = read { client ->
        client.allLiveHashes(isCancelled, onPage)
    }

    // ---- Compartir temporal LAN (v1.17.0; servidor 1.12.0) ----
    // La URL sale de la base LAN descubierta/verificada del cliente
    // emparejado; si no es una dirección de la Wi-Fi local (p. ej.
    // Tailscale o loopback) no se crea ni el enlace en el servidor.

    fun createShareLink(
        targetType: ShareTargetType,
        targetId: String,
        expiresInSeconds: Long,
        maxDownloads: Long?
    ): Pair<CreatedShare, String> = mutate { client ->
        val probe = ShareLogic.shareUrl(
            client.baseUrl, "/s/" + "a".repeat(43))
        if (probe == null) {
            throw DriveException(
                0,
                "La dirección verificada de NestStore no es de la Wi-Fi " +
                    "local, así que no se creó el enlace. Conecta con " +
                    "la Wi-Fi de casa y reinténtalo."
            )
        }
        val created = client.createShare(
            targetType, targetId, expiresInSeconds, maxDownloads)
        val url = ShareLogic.shareUrl(client.baseUrl, created.path)
            ?: throw DriveException(
                0,
                "El servidor creó el enlace pero su ruta no es válida; " +
                    "revócalo en Ajustes → Compartidos."
            )
        created to url
    }

    fun shares(): List<TemporaryShare> = read { it.listShares() }

    fun revokeShare(share: TemporaryShare): TemporaryShare =
        mutate { it.revokeShare(share.id) }

    // ---- Autoactualización: misma identidad verificada que la galería ----

    fun appUpdate(onStatus: (String) -> Unit = {}): AppUpdate? =
        read(onStatus) { it.appUpdate() }

    /** Sin reintento automático: no duplicar una descarga parcial. */
    fun downloadAppUpdate(
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ) = mutate { it.downloadAppUpdate(destination, onProgress) }

    // ---- Copias de seguridad: mismo cliente verificado que la galería ----
    // Lecturas con redescubrimiento ante fallo de red; crear/confirmar y la
    // descarga del paquete sin reintento ciego (no duplicar efectos ni
    // reescribir un destino SAF a medias sin que el usuario lo pida).

    fun diagnostics(onStatus: (String) -> Unit = {}) =
        read(onStatus) { it.diagnostics() }

    fun platformServices(onStatus: (String) -> Unit = {}) =
        read(onStatus) { it.platformServices() }

    fun serviceAction(serviceId: String, action: String) =
        mutate { it.serviceAction(serviceId, action) }

    fun serviceInvoke(serviceId: String, path: String) =
        read { it.serviceInvoke(serviceId, path) }

    fun serviceInvokeMap(serviceId: String, path: String) =
        read { it.serviceInvokeMap(serviceId, path) }

    fun serviceInvokePostMap(
        serviceId: String, path: String,
        payload: Map<String, Any?>
    ) = mutate { it.serviceInvokePostMap(serviceId, path, payload) }

    fun serviceInvokeMethodMap(
        method: String, serviceId: String, path: String,
        payload: Map<String, Any?>? = null
    ) = mutate {
        it.serviceInvokeMethodMap(method, serviceId, path, payload)
    }

    fun stats(onStatus: (String) -> Unit = {}): DriveClient.Stats =
        read(onStatus) { it.stats() }

    fun listBackups(onStatus: (String) -> Unit = {}): List<BackupPackage> =
        read(onStatus) { it.listBackups() }

    fun getBackup(backupId: String): BackupPackage = read { it.getBackup(backupId) }

    fun createBackup(): BackupPackage = mutate { it.createBackup() }

    fun confirmBackup(
        pkg: BackupPackage, evidenceType: String,
        destinationLabel: String
    ): Long? = mutate {
        it.confirmBackup(pkg, evidenceType, destinationLabel)
    }

    fun downloadBackup(
        pkg: BackupPackage,
        destination: OutputStream,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): BackupDownloadResult = mutate { it.downloadBackup(pkg, destination, onProgress) }

    // ---- Seguridad / dispositivos (servidor 1.7.0) ----
    // La maestra de gestión llega explícita desde el diálogo y no se
    // guarda; solo se envía a la URL cuya identidad fijada se acaba de
    // reverificar por /health.

    /** URL verificada (identidad fijada) a la que sí puede ir la maestra. */
    private fun verifiedUrlForMaster(): String {
        var candidate = ensureClient()
        repeat(2) { attempt ->
            val health = candidate.healthInfo()
            if (health != null &&
                DiscoveryLogic.identityDecision(health, settings.pinnedServerId) ==
                DiscoveryLogic.IdentityDecision.ACCEPT
            ) {
                return candidate.baseUrl
            }
            if (attempt == 0) {
                invalidate()
                candidate = ensureClient()
            }
        }
        throw DriveException(
            403,
            "No se pudo verificar la identidad de NestStore fijado; no se " +
                "envió la frase maestra. Conecta con la Wi-Fi de casa y reinténtalo."
        )
    }

    /** Lista dispositivos con la maestra del diálogo (no se guarda). */
    fun listDevices(master: String): List<DriveDevice> =
        DriveClient(verifiedUrlForMaster(), master).listDevices(master)

    /** Revoca otro dispositivo con la maestra del diálogo (no se guarda). */
    fun revokeDevice(deviceId: String, master: String): DriveDevice? =
        DriveClient(verifiedUrlForMaster(), master).revokeDevice(deviceId, master)

    /**
     * Renombra este dispositivo: con su token si está emparejado; si aún
     * no, solo guarda el nombre preferido para el emparejamiento.
     */
    fun renameMyDevice(name: String): String {
        val clean = PairingLogic.sanitizeDeviceName(name, "")
        if (clean.isEmpty()) {
            throw DriveException(0, "El nombre del dispositivo no puede estar vacío.")
        }
        val stored = settings.deviceCredential()
        if (stored == null || !stored.verified) {
            if (stored != null) {
                settings.saveDeviceCredential(stored.copy(name = clean))
            } else {
                settings.preferredDeviceName = clean
            }
            return clean
        }
        val updated = mutate { it.renameMyDevice(clean, stored.token) }
        val finalName = PairingLogic.sanitizeDeviceName(updated?.name, clean)
        settings.saveDeviceCredential(stored.copy(name = finalName))
        return finalName
    }

    /**
     * Revoca este dispositivo con su propio token y borra la credencial
     * local. Un 401 cuenta como ya revocado. Si la red falla, el token se
     * conserva para poder reintentar (el servidor puede seguir activo).
     */
    fun revokeMyDevice() {
        val stored = settings.deviceCredential()
            ?: throw DriveException(0, "Este dispositivo no está emparejado.")
        try {
            DriveClient(verifiedUrlForMaster(), stored.token)
                .revokeMyDevice(stored.token)
        } catch (e: DriveException) {
            if (e.httpCode != 401) throw e
        }
        settings.clearDeviceCredential()
        settings.deviceRevoked = !settings.hasMasterPassphrase()
        settings.pairingSummary =
            "Este dispositivo ha sido revocado. Introduce la frase maestra " +
                "para volver a emparejarlo."
        invalidate()
    }

    companion object {
        /** Tope del recuento por paginación: 50 páginas × 200 = 10 000. */
        const val MAX_SUMMARY_PAGES = 50
    }
    // ---- Familia y permisos (v1.44.0) ----
    fun familyOverview(): Map<String, Any?> =
        read { it.familyOverview() }

    fun familyFiles(): Map<String, Any?> = read { it.familyFiles() }

    fun familyCreateUser(name: String, quotaBytes: Long?):
            Map<String, Any?> =
        mutate { it.familyCreateUser(name, quotaBytes) }

    fun familyUpdateUser(userId: String, payload: Map<String, Any?>):
            Map<String, Any?> =
        mutate { it.familyUpdateUser(userId, payload) }

    fun familyRevokeDevices(userId: String): Map<String, Any?> =
        mutate { it.familyRevokeDevices(userId) }

    fun familyInvite(userId: String): Map<String, Any?> =
        mutate { it.familyInvite(userId) }

    fun familySharedAlbum(name: String, userIds: List<String>):
            Map<String, Any?> =
        mutate { it.familySharedAlbum(name, userIds) }

    fun familySetPermission(
        userId: String, targetType: String, targetId: String,
        permission: String
    ): Map<String, Any?> = mutate {
        it.familySetPermission(userId, targetType, targetId, permission)
    }

    fun familySetSpaceMember(
        spaceId: String, userId: String, permission: String
    ): Map<String, Any?> = mutate {
        it.familySetSpaceMember(spaceId, userId, permission)
    }

    fun familySetRemote(mode: String, endpoint: String):
            Map<String, Any?> =
        mutate { it.familySetRemote(mode, endpoint) }

    // ---- Experiencia bloque D (v1.45.0) ----
    fun blockDGet(
        vararg segments: String,
        query: Map<String, String> = emptyMap()
    ): Map<String, Any?> = read { it.blockDGet(*segments, query = query) }

    fun blockDPost(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = mutate { it.blockDPost(payload, *segments) }

    fun blockDPut(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = mutate { it.blockDPut(payload, *segments) }

    fun blockDPatch(
        payload: Map<String, Any?>, vararg segments: String
    ): Map<String, Any?> = mutate { it.blockDPatch(payload, *segments) }

    fun blockDDelete(vararg segments: String): Map<String, Any?> =
        mutate { it.blockDDelete(*segments) }

    fun musicCoverBytes(fileId: String): ByteArray =
        read { it.musicCoverBytes(fileId) }

    fun familyThumbnailBytes(fileId: String): ByteArray =
        read { it.familyThumbnailBytes(fileId) }

    /** Streaming con permisos familiares (también para miembros). */
    fun familyStreamTarget(
        file: DriveFile
    ): Pair<String, Map<String, String>> = read { client ->
        client.familyDownloadUrl(file.id) to client.authHeaders()
    }

    /** Descarga familiar a un destino (offline/documentos). */
    fun familyDownload(
        file: DriveFile, destination: OutputStream
    ) = mutate { client ->
        client.downloadFamilyFile(file.id, destination)
    }



}

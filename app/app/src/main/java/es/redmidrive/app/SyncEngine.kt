package es.redmidrive.app

import android.content.Context
import android.net.Uri
import es.redmidrive.app.albums.AlbumUploadLogic
import es.redmidrive.app.cluster.ClusterLogic
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sync.UploadPipelineLogic
import es.redmidrive.app.sync.UploadProgressTracker

/**
 * Motor de sincronización: fotos de MediaStore, vídeos nuevos si Adrian lo
 * activa (desactivado por defecto) y cola manual SAF de cualquier archivo.
 * Toda la subida pasa por [ResumableUploader] (hash, dedup, reanudación).
 *
 * Nunca borra ni modifica los originales del teléfono: «subido a NestStore» no
 * significa respaldado hasta que exista la segunda copia externa verificada.
 */
class SyncEngine(private val context: Context) {

    data class Summary(
        val uploaded: Int,
        val deduplicated: Int,
        val skipped: Int,
        val failed: Int,
        val remaining: Int,
        val lastError: String?,
        /** Omitidos por los filtros de carpeta/formato en este escaneo. */
        val omittedByFilter: Int = 0,
        /**
         * Quedan sin fallos pero se agotó el presupuesto del Worker:
         * encadenar continuación inmediata NO expedita, sin backoff.
         */
        val continuationNeeded: Boolean = false,
        /** Diagnóstico de cuello medido, sin secretos. */
        val bottleneck: String = ""
    )

    private val settings = Settings(context)
    private val db = StateDb(context)
    private val uploader = ResumableUploader(context)

    /**
     * Sincroniza la cola completa encadenando tandas dentro de esta
     * misma ejecución (v1.22.0): el tope por tanda ya no devuelve el
     * trabajo a WorkManager con backoff. Solo se para por presupuesto
     * de tiempo/bytes ([budgetMs]/[budgetBytes], continuación
     * inmediata sin backoff), por fallos (retry con backoff) o por
     * cancelación/pausa ([isCancelled] entre archivos y tandas; pausar
     * el histórico apaga sus interruptores y el re-escaneo de la
     * siguiente tanda ya no lo incluye). 2 archivos en paralelo: el
     * hash local de uno solapa la red/servidor del otro.
     */
    fun syncNow(
        budgetMs: Long = UploadPipelineLogic.WORKER_BUDGET_MS,
        budgetBytes: Long = UploadPipelineLogic.WORKER_BUDGET_BYTES,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Summary = synchronized(SYNC_LOCK) {
        // Single-flight de proceso (v1.49.0): manual, periódico,
        // watcher MediaStore y continuación usan nombres únicos de
        // WorkManager distintos y podían subir en paralelo,
        // compitiendo por StateDb/cola manual. El segundo espera y
        // re-escanea: no duplica subidas (dedup + DONE).
        syncNowLocked(budgetMs, budgetBytes, isCancelled, onProgress)
    }

    private fun syncNowLocked(
        budgetMs: Long,
        budgetBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ): Summary {
        val startedMs = System.currentTimeMillis()
        val progress = UploadProgressTracker()
        progress.preparing("Buscando NestStore en tu Wi-Fi…")
        val verified = when (val discovery = ServerDiscovery.resolve(
            context, settings,
            onStatus = { message ->
                progress.preparing(message)
                onProgress(message)
            }
        )) {
            is ServerDiscovery.Result.Found -> discovery.verified
            is ServerDiscovery.Result.NotFound -> {
                progress.waiting(
                    "Esperando a NestStore en tu Wi-Fi. ${discovery.message}"
                )
                return Summary(
                    0, 0, 0, 0, db.manualPendingCount(),
                    discovery.message,
                    bottleneck = "Cuello medido: NestStore no encontrado " +
                        "en la Wi-Fi; la cola espera sin gastar intentos."
                )
            }
            is ServerDiscovery.Result.AuthFailed -> {
                progress.error(discovery.message)
                return Summary(
                    0, 0, 0, 0, db.manualPendingCount(),
                    discovery.message,
                    bottleneck = "Cuello medido: credencial rechazada; " +
                        "re-empareja el dispositivo."
                )
            }
        }
        onProgress("NestStore encontrado en ${verified.url}; sincronizando…")
        // Clúster (v1.42.0): subir al nodo online menos cargado
        // (identidad y credencial verificadas); si algo falla, el
        // nodo descubierto de siempre. El catálogo se replica, así
        // que la galería ve lo subido en cualquier nodo.
        val client = chooseUploadClient(
            DriveClient(verified.url, verified.credential), onProgress)
        val counters = Counters()
        // Reconciliación por hash (v1.49.0): un DONE local cuyo
        // SHA-256 ya no está vivo en el servidor (purgado) vuelve
        // a pendiente y se resube; sin hashes (servidor viejo/red)
        // se sigue como antes, sin inventar borrados.
        val serverLiveHashes: Set<String>? = runCatching {
            client.allLiveHashes().map { it.sha256.lowercase() }
                .toSet()
        }.getOrNull()

        // Plan total de la cola (manual + MediaStore pendiente) para
        // barra/velocidad/ETA reales durante todas las tandas.
        var scan = scanForSync()
        settings.filterDiagnostic = scan.diagnosticText()
        var plan = planMedia(scan, serverLiveHashes)
        val (manualTotal, manualBytes) = db.manualPendingStats()
        progress.batch(
            filesTotal = manualTotal + plan.pendingTotal,
            bytesTotal = manualBytes + plan.pendingBytes,
            remainingAfterBatch = 0,
            message = if (manualTotal + plan.pendingTotal == 0) {
                "Sin archivos pendientes."
            } else {
                "Sincronizando con el servidor…"
            }
        )
        counters.skipped = plan.skipped
        counters.omittedByFilter = scan.omittedTotal()

        var remaining = manualTotal + plan.pendingTotal
        var firstBatch = true
        while (true) {
            if (!firstBatch) {
                // Re-escaneo entre tandas: recoge fotos nuevas y
                // respeta pausas/filtros cambiados durante la subida.
                scan = scanForSync()
                settings.filterDiagnostic = scan.diagnosticText()
                val newPlan = planMedia(scan, serverLiveHashes)
                val (mTotal, mBytes) = db.manualPendingStats()
                val newRemaining = mTotal + newPlan.pendingTotal
                if (newRemaining > remaining) {
                    progress.extendBatch(
                        newRemaining - remaining,
                        (mBytes + newPlan.pendingBytes) -
                            (manualBytes + plan.pendingBytes)
                    )
                }
                plan = newPlan
                counters.skipped = maxOf(counters.skipped, plan.skipped)
                counters.omittedByFilter = scan.omittedTotal()
                remaining = newRemaining
            }
            firstBatch = false
            if (remaining <= 0 || isCancelled()) break

            val manual = db.manualPending(MAX_MANUAL_PER_RUN)
            val plannedMedia = plan.planned
            progress.remaining(
                (remaining - manual.size - plannedMedia.size)
                    .coerceAtLeast(0)
            )
            // 1) Cola manual SAF primero (elección explícita), 2 en
            // paralelo. 2) MediaStore planificado con topes por tanda.
            val authFailed = runParallel(manual, isCancelled) { item ->
                uploadManual(client, item, progress, counters, onProgress)
            } || runParallel(plannedMedia, isCancelled) { item ->
                uploadMedia(client, item, progress, counters, onProgress)
            }
            if (authFailed) break

            // Restante real tras la tanda (re-escaneo ligero de conteo
            // en la siguiente iteración; aquí manual + media sin DONE).
            val mediaRemaining = scan.items.count { item ->
                val record = db.get(item.mediaId, item.kind)
                record == null || record.status != StateDb.Status.DONE ||
                    record.size != item.size ||
                    record.modifiedSec != item.modifiedSec
            }
            remaining = mediaRemaining + db.manualPendingCount()
            val step = UploadPipelineLogic.nextStep(
                remaining = remaining,
                failedThisRun = counters.failed,
                elapsedMs = System.currentTimeMillis() - startedMs,
                bytesThisRun = counters.bytesTransferred,
                budgetMs = budgetMs,
                budgetBytes = budgetBytes,
                cancelled = isCancelled()
            )
            when (step) {
                UploadPipelineLogic.NextStep.CONTINUE_IN_WORKER -> {
                    progress.status(
                        "Tanda terminada; sigo con los $remaining " +
                            "restantes sin espera…"
                    )
                    onProgress(
                        "Sigo subiendo: quedan $remaining archivos…"
                    )
                }
                UploadPipelineLogic.NextStep.CHAIN_CONTINUATION -> {
                    counters.continuationNeeded = true
                    break
                }
                else -> break
            }
        }

        val totalMs = System.currentTimeMillis() - startedMs
        val bottleneck = UploadPipelineLogic.bottleneckText(
            UploadPipelineLogic.PhaseTimes(
                files = counters.uploaded + counters.deduplicated,
                deduplicated = counters.deduplicated,
                bytesTransferred = counters.bytesTransferred,
                hashMs = counters.hashMs,
                transferMs = counters.transferMs,
                totalMs = totalMs,
                failed = counters.failed,
                remaining = remaining
            )
        )
        when {
            counters.failed > 0 -> progress.error(
                "Sincronización con ${counters.failed} error(es). " +
                    (counters.lastError
                        ?: "Se reintentará con espera.")
            )
            isCancelled() -> progress.paused(
                "Sincronización pausada; quedan $remaining en cola."
            )
            counters.continuationNeeded -> progress.waiting(
                "Sigo en segundo plano sin espera: quedan " +
                    "$remaining archivos. $bottleneck"
            )
            else -> progress.done(
                when {
                    counters.uploaded + counters.deduplicated == 0 ->
                        "Sin archivos pendientes."
                    remaining > 0 ->
                        "Quedan $remaining para la siguiente pasada."
                    else -> "Todo sincronizado con el servidor."
                }
            )
        }
        if (counters.uploaded > 0) {
            // Propagar catálogo/réplicas sin esperar al ciclo de
            // fondo del servidor (best effort, no bloquea el resumen).
            try {
                client.clusterSyncNow()
            } catch (e: Exception) {
                // El fondo del servidor lo hará en ≤60 s.
            }
        }
        return Summary(
            counters.uploaded, counters.deduplicated, counters.skipped,
            counters.failed, remaining, counters.lastError,
            omittedByFilter = counters.omittedByFilter,
            continuationNeeded = counters.continuationNeeded,
            bottleneck = bottleneck
        )
    }

    private fun chooseUploadClient(
        base: DriveClient, onProgress: (String) -> Unit
    ): DriveClient {
        return try {
            val status = base.clusterStatus()
            if (status.onlineNodes.size <= 1) return base
            val target = ClusterLogic.uploadTarget(status) ?: return base
            if (target.baseUrl == base.baseUrl) return base
            val probe = DriveClient(target.baseUrl, "")
                .healthProbe(timeoutMs = 1_500)
            if (probe.health?.serverId != target.nodeId) return base
            val candidate = base.withBaseUrl(target.baseUrl)
            candidate.stats()
            onProgress(
                "Clúster: subiendo al nodo menos cargado " +
                    "«${target.name}».")
            candidate
        } catch (e: Exception) {
            base
        }
    }

    /** Contadores compartidos por los 2 hilos de subida. */
    private class Counters {
        @Volatile var uploaded = 0
        @Volatile var deduplicated = 0
        @Volatile var skipped = 0
        @Volatile var failed = 0
        @Volatile var omittedByFilter = 0
        @Volatile var lastError: String? = null
        @Volatile var continuationNeeded = false
        @Volatile var hashMs = 0L
        @Volatile var transferMs = 0L
        @Volatile var bytesTransferred = 0L

        @Synchronized
        fun addOutcome(outcome: ResumableUploader.Outcome) {
            if (outcome.deduplicated) deduplicated++ else uploaded++
            hashMs += outcome.hashMs
            transferMs += outcome.transferMs
            bytesTransferred += outcome.bytesTransferred
        }

        @Synchronized
        fun addFailure(message: String) {
            failed++
            lastError = message
        }
    }

    private data class MediaPlan(
        val planned: List<MediaCatalog.Item>,
        val pendingTotal: Int,
        val pendingBytes: Long,
        val skipped: Int
    )

    /** Pendientes MediaStore con topes de tanda por tipo. */
    private fun planMedia(
        scan: FilteredScan,
        serverLiveHashes: Set<String>? = null
    ): MediaPlan {
        val planned = mutableListOf<MediaCatalog.Item>()
        val plannedByKind = mutableMapOf<StateDb.MediaKind, Int>()
        var skipped = 0
        var pendingTotal = 0
        var pendingBytes = 0L
        for (item in scan.items) {
            val existing = db.get(item.mediaId, item.kind)
            val unchanged = existing != null &&
                existing.size == item.size &&
                existing.modifiedSec == item.modifiedSec
            val purgedOnServer = unchanged &&
                existing.status == StateDb.Status.DONE &&
                serverLiveHashes != null &&
                !existing.sha256.isNullOrBlank() &&
                existing.sha256.lowercase() !in serverLiveHashes
            if (unchanged && existing.status == StateDb.Status.DONE &&
                !purgedOnServer
            ) {
                skipped++
                continue
            }
            pendingTotal++
            pendingBytes += item.size
            val cap = when (item.kind) {
                StateDb.MediaKind.VIDEO -> MAX_VIDEOS_PER_RUN
                StateDb.MediaKind.AUDIO, StateDb.MediaKind.FILE ->
                    MAX_OTHER_PER_RUN
                StateDb.MediaKind.IMAGE -> MAX_PER_RUN
            }
            val count = plannedByKind[item.kind] ?: 0
            if (count < cap) {
                plannedByKind[item.kind] = count + 1
                planned += item
            }
        }
        return MediaPlan(planned, pendingTotal, pendingBytes, skipped)
    }

    private fun FilteredScan.omittedTotal(): Int =
        omittedFolder + omittedFormat + omittedCategory

    /**
     * Ejecuta [block] con hasta [UploadPipelineLogic.PARALLEL_FILES]
     * archivos a la vez y backpressure (cola acotada al tamaño de la
     * tanda). Devuelve true si hubo 401 (no seguir con más tandas).
     * La cancelación se comprueba antes de empezar cada archivo; el
     * que ya sube termina su fragmento y queda reanudable.
     */
    private fun <T> runParallel(
        items: List<T>,
        isCancelled: () -> Boolean,
        block: (T) -> Boolean
    ): Boolean {
        if (items.isEmpty()) return false
        val authFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(
            UploadPipelineLogic.PARALLEL_FILES
        )
        try {
            val futures = items.map { item ->
                pool.submit<Boolean> {
                    if (isCancelled() || authFailed.get()) {
                        false
                    } else {
                        block(item).also { failed401 ->
                            if (failed401) authFailed.set(true)
                        }
                    }
                }
            }
            futures.forEach { runCatching { it.get() } }
        } finally {
            pool.shutdown()
        }
        return authFailed.get()
    }

    /** Sube un elemento manual; true solo si 401 (parar todo). */
    private fun uploadManual(
        client: DriveClient,
        item: StateDb.ManualItem,
        progress: UploadProgressTracker,
        counters: Counters,
        onProgress: (String) -> Unit
    ): Boolean {
        val key = "manual-${item.id}"
        progress.fileStarted(item.name, item.size ?: 0L, key)
        onProgress("Subiendo ${item.name}…")
        return try {
            val outcome = uploader.upload(
                client,
                ResumableUploader.Source(
                    uri = Uri.parse(item.uri),
                    name = item.name,
                    mime = item.mime,
                    size = item.size,
                    folderId = item.folderId,
                    useFolderId = true,
                    takenAtSec = item.takenAtSec,
                    source = if (item.versionOfFileId != null) {
                        "version"
                    } else {
                        "manual"
                    },
                    versionOfFileId = item.versionOfFileId
                ),
                existingSha256 = item.sha256,
                existingUploadId = item.uploadId,
                onState = { sha, uploadId ->
                    db.updateManual(
                        item.copy(
                            status = StateDb.Status.UPLOADING,
                            sha256 = sha, uploadId = uploadId, error = null
                        )
                    )
                },
                onProgress = { done, total ->
                    progress.fileProgress(done, total, key)
                    onProgress(progressText(item.name, done, total))
                },
                onStatus = { message ->
                    progress.status(message)
                    onProgress(message)
                }
            )
            // Álbum destino (v1.22.0): tras upload/dedup y ANTES de
            // DONE. Idempotente en el servidor; 404 = álbum borrado,
            // DONE con aviso; resto = ERROR reintentable.
            var albumWarning: String? = null
            when (AlbumUploadLogic.outcomeBeforeDone(
                item.albumId, outcome.fileId
            )) {
                AlbumUploadLogic.AddOutcome.NO_ALBUM -> Unit
                AlbumUploadLogic.AddOutcome.RETRY_NO_FILE_ID ->
                    throw DriveException(
                        0,
                        "El servidor no dio el id de ${item.name}; " +
                            "se reintentará para añadirlo al álbum " +
                            "«${item.albumLabel ?: ""}»."
                    )
                AlbumUploadLogic.AddOutcome.ADD_THEN_DONE -> {
                    progress.status(
                        "Añadiendo ${item.name} al álbum " +
                            "«${item.albumLabel ?: ""}»…"
                    )
                    try {
                        client.addFilesToAlbum(
                            item.albumId!!, listOf(outcome.fileId!!)
                        )
                    } catch (e: DriveException) {
                        when (AlbumUploadLogic.classifyAddFailure(
                            e.httpCode
                        )) {
                            AlbumUploadLogic.AddFailure
                                .TERMINAL_ALBUM_GONE ->
                                albumWarning =
                                    "${item.name} se subió, pero el " +
                                        "álbum «${item.albumLabel ?: ""}» " +
                                        "ya no existe: queda en el " +
                                        "Drive sin álbum."
                            AlbumUploadLogic.AddFailure.RETRYABLE ->
                                throw e
                        }
                    }
                }
            }
            progress.fileFinished(true, outcome.size, key)
            db.updateManual(
                item.copy(
                    status = StateDb.Status.DONE,
                    sha256 = outcome.sha256, uploadId = outcome.uploadId,
                    size = outcome.size, progressBytes = outcome.size,
                    error = albumWarning
                )
            )
            counters.addOutcome(outcome)
            albumWarning?.let { counters.lastError = it }
            outcome.derivativeError?.let { problem ->
                counters.lastError = "Miniatura de ${item.name}: $problem"
            }
            false
        } catch (e: Exception) {
            progress.fileFinished(false, key = key)
            val message = "${item.name}: ${e.message ?: "error desconocido"}"
            counters.addFailure(message)
            val current = db.manualById(item.id) ?: item
            db.updateManual(
                current.copy(status = StateDb.Status.ERROR, error = e.message)
            )
            e is DriveException && e.httpCode == 401
        }
    }

    /** Sube un elemento MediaStore; true solo si 401 (parar todo). */
    private fun uploadMedia(
        client: DriveClient,
        item: MediaCatalog.Item,
        progress: UploadProgressTracker,
        counters: Counters,
        onProgress: (String) -> Unit
    ): Boolean {
        val key = "media-${item.kind}-${item.mediaId}"
        val existing = db.get(item.mediaId, item.kind)
        val unchanged = existing != null &&
            existing.size == item.size &&
            existing.modifiedSec == item.modifiedSec
        progress.fileStarted(item.name, item.size, key)
        onProgress("Subiendo ${item.name}…")
        return try {
            val outcome = uploader.upload(
                client,
                ResumableUploader.Source(
                    uri = item.uri,
                    name = item.name,
                    mime = item.mime,
                    size = item.size,
                    folder = item.folder.ifEmpty {
                        MediaCatalog.defaultFolder(item.kind)
                    },
                    takenAtSec = item.takenAtSec,
                    source = "auto"
                ),
                existingSha256 = if (unchanged) existing?.sha256 else null,
                existingUploadId = if (unchanged) existing?.uploadId else null,
                onState = { sha, uploadId ->
                    db.upsert(
                        record(item, StateDb.Status.UPLOADING, sha, uploadId, null)
                    )
                },
                onProgress = { done, total ->
                    progress.fileProgress(done, total, key)
                    onProgress(progressText(item.name, done, total))
                },
                onStatus = { message ->
                    progress.status(message)
                    onProgress(message)
                }
            )
            progress.fileFinished(true, outcome.size, key)
            db.upsert(
                record(
                    item, StateDb.Status.DONE,
                    outcome.sha256, outcome.uploadId, null
                )
            )
            counters.addOutcome(outcome)
            outcome.derivativeError?.let { problem ->
                counters.lastError = "Miniatura de ${item.name}: $problem"
            }
            false
        } catch (e: Exception) {
            progress.fileFinished(false, item.size, key)
            counters.addFailure(
                "${item.name}: ${e.message ?: "error desconocido"}"
            )
            val previous = db.get(item.mediaId, item.kind)
            db.upsert(
                record(
                    item, StateDb.Status.ERROR,
                    previous?.sha256, previous?.uploadId, e.message
                )
            )
            e is DriveException && e.httpCode == 401
        }
    }

    private fun record(
        item: MediaCatalog.Item,
        status: StateDb.Status,
        sha256: String?,
        uploadId: String?,
        error: String?
    ): StateDb.Record = StateDb.Record(
        mediaId = item.mediaId,
        size = item.size,
        modifiedSec = item.modifiedSec,
        status = status,
        sha256 = sha256,
        uploadId = uploadId,
        name = item.name,
        error = error,
        updatedAtMs = System.currentTimeMillis(),
        kind = item.kind
    )

    private fun progressText(name: String, done: Long, total: Long): String =
        if (total > 0) {
            // 99 % hasta que complete/dedup devuelva el resultado.
            "Subiendo $name… ${(done * 100 / total).coerceIn(0, 99)} %"
        } else {
            "Subiendo $name…"
        }

    /** Resultado de un escaneo filtrado listo para sincronizar. */
    data class FilteredScan(
        val items: List<MediaCatalog.Item>,
        val scanned: Int,
        val omittedFolder: Int,
        val omittedFormat: Int,
        val omittedCategory: Int,
        val notes: List<String>
    ) {
        fun diagnosticText(): String = buildString {
            val time = java.text.SimpleDateFormat(
                "dd/MM HH:mm", java.util.Locale("es", "ES")
            ).format(java.util.Date())
            append("Último escaneo $time: $scanned candidatos, ")
            append("${items.size} permitidos, omitidos por carpeta ")
            append("$omittedFolder, formato $omittedFormat, ")
            append("categoría $omittedCategory.")
            notes.forEach { append("\n$it") }
        }
    }

    /**
     * Colecciones que entran en la sync automática según interruptores y
     * categorías del filtro. Defaults = comportamiento anterior: fotos
     * siempre, vídeos solo con su interruptor, resto desactivado.
     */
    fun syncKinds(): Set<StateDb.MediaKind> {
        val filters = settings.uploadFilters
        val kinds = linkedSetOf(StateDb.MediaKind.IMAGE)
        if (settings.includeVideos) kinds += StateDb.MediaKind.VIDEO
        if (filters.categoryEnabled(FormatCategory.AUDIO)) {
            kinds += StateDb.MediaKind.AUDIO
        }
        if (filters.categoryEnabled(FormatCategory.DOCUMENT) ||
            filters.categoryEnabled(FormatCategory.ARCHIVE) ||
            filters.categoryEnabled(FormatCategory.OTHER)
        ) {
            kinds += StateDb.MediaKind.FILE
        }
        return kinds
    }

    private fun sinceByKind(): Map<StateDb.MediaKind, Long> = mapOf(
        StateDb.MediaKind.IMAGE to
            if (settings.includeExisting) 0L else settings.activationEpochSec,
        StateDb.MediaKind.VIDEO to
            if (settings.includeExistingVideos) 0L
            else settings.videoActivationEpochSec,
        StateDb.MediaKind.AUDIO to
            if (settings.includeExistingAudio) 0L
            else settings.audioActivationEpochSec,
        StateDb.MediaKind.FILE to
            if (settings.includeExistingFiles) 0L
            else settings.fileActivationEpochSec
    )

    fun scanForSync(): FilteredScan {
        val catalog = MediaCatalog.scan(context, syncKinds(), sinceByKind())
        return applyFilters(catalog, settings.uploadFilters)
    }

    private fun applyFilters(
        catalog: MediaCatalog.ScanResult,
        config: UploadFilterConfig
    ): FilteredScan {
        var omittedFolder = 0
        var omittedFormat = 0
        var omittedCategory = 0
        val allowed = catalog.items.filter { item ->
            when (UploadFilterLogic.decide(
                config, item.name, item.mime, item.folder
            ).block) {
                FilterBlock.NONE -> true
                FilterBlock.FOLDER -> { omittedFolder++; false }
                FilterBlock.FORMAT -> { omittedFormat++; false }
                FilterBlock.CATEGORY -> { omittedCategory++; false }
            }
        }
        return FilteredScan(
            items = allowed,
            scanned = catalog.items.size,
            omittedFolder = omittedFolder,
            omittedFormat = omittedFormat,
            omittedCategory = omittedCategory,
            notes = catalog.notes
        )
    }

    /**
     * Previsualización de históricos: escanea todo lo visible (sin corte
     * de fecha ni interruptores), aplica los filtros dados y cruza con el
     * estado local para separar pendientes de ya subidos sin cambios.
     * No sube ni marca nada.
     */
    fun previewHistorical(
        config: UploadFilterConfig = settings.uploadFilters
    ): Pair<FilterPreview, MediaCatalog.ScanResult> {
        val catalog = MediaCatalog.scan(
            context, StateDb.MediaKind.entries.toSet()
        )
        // Reconciliación por hash (v1.49.0): cruzar los DONE
        // locales con los hashes vivos del servidor. Un purgado
        // en el servidor ya no figura como «ya subido»: vuelve a
        // pendiente en la previsualización y en la subida.
        val serverLiveHashes: Set<String>? =
            if (!settings.hasNormalCredential()) {
                null
            } else {
                runCatching {
                    val verified = (ServerDiscovery.resolve(
                        context, settings
                    ) as? ServerDiscovery.Result.Found)?.verified
                        ?: return@runCatching null
                    DriveClient(verified.url, verified.credential)
                        .allLiveHashes()
                        .map { it.sha256.lowercase() }.toSet()
                }.getOrNull()
            }
        val candidates = catalog.items.map { item ->
            val record = db.get(item.mediaId, item.kind)
            val doneUnchanged = record != null &&
                record.status == StateDb.Status.DONE &&
                record.size == item.size &&
                record.modifiedSec == item.modifiedSec
            val purged = doneUnchanged &&
                serverLiveHashes != null &&
                !record.sha256.isNullOrBlank() &&
                record.sha256.lowercase() !in serverLiveHashes
            item.candidate(doneUnchanged && !purged)
                .copy(purgedOnServer = purged)
        }
        return FilterPreviewLogic.compute(
            config, candidates,
            reconciledWithServer = serverLiveHashes != null
        ) to catalog
    }

    /** Catálogo completo para listar carpetas/formatos en Filtros. */
    fun fullCatalog(): MediaCatalog.ScanResult =
        MediaCatalog.scan(context, StateDb.MediaKind.entries.toSet())

    companion object {
        private val SYNC_LOCK = Any()
        const val MAX_PER_RUN = 50
        const val MAX_VIDEOS_PER_RUN = 10
        const val MAX_MANUAL_PER_RUN = 20
        const val MAX_OTHER_PER_RUN = 20
    }
}

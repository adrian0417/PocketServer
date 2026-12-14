package es.redmidrive.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.sync.ReliabilityLogic
import es.redmidrive.app.sync.SyncDiagnostic
import es.redmidrive.app.sync.SyncTrigger
import es.redmidrive.app.sync.UploadPipelineLogic
import es.redmidrive.app.sync.UploadProgressPhase
import es.redmidrive.app.sync.UploadProgressSnapshot
import es.redmidrive.app.sync.UploadProgressStore

/**
 * Trabajo de subida con WorkManager: solo con red no medida (Wi-Fi
 * doméstica) y batería no baja, con backoff exponencial.
 *
 * Fiabilidad v1.9.0: además del periódico de 6 h hay un watcher
 * MediaStore (content URI trigger) que encola una sincronización
 * expedita al detectar fotos nuevas. Cada ejecución registra su origen
 * en el diagnóstico local, sin secretos.
 */
class SyncWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    private var lastNotifyMs = 0L
    private var lastNotifyPermille = -1

    override fun doWork(): Result {
        val settings = Settings(applicationContext)
        val trigger = SyncTrigger.fromName(inputData.getString(KEY_TRIGGER))
        if (!settings.hasNormalCredential()) {
            val message = if (settings.deviceRevoked) {
                "Dispositivo revocado o no emparejado: vuelve a emparejarlo " +
                    "con la frase maestra en Ajustes."
            } else {
                "Sin emparejar: introduce la frase maestra en Ajustes."
            }
            settings.lastSyncSummary = message
            record(settings, trigger, "bloqueada", message)
            return Result.failure()
        }
        notifyStatus("Sincronizando con el servidor…", ongoing = true)
        // Expedita (foto nueva) con presupuesto corto para no agotar
        // la cuota expedita; el resto encadena continuación normal.
        val expedited = trigger == SyncTrigger.MEDIA_CHANGE
        val summary = try {
            SyncEngine(applicationContext).syncNow(
                budgetMs = if (expedited) {
                    UploadPipelineLogic.EXPEDITED_BUDGET_MS
                } else {
                    UploadPipelineLogic.WORKER_BUDGET_MS
                },
                budgetBytes = if (expedited) {
                    UploadPipelineLogic.EXPEDITED_BUDGET_BYTES
                } else {
                    UploadPipelineLogic.WORKER_BUDGET_BYTES
                },
                isCancelled = { isStopped }
            ) { progress ->
                notifyStatus(progress, ongoing = true)
            }
        } catch (e: Exception) {
            val message = "Error de sincronización: ${e.message ?: "desconocido"}"
            UploadProgressStore.publish(
                UploadProgressSnapshot(
                    phase = UploadProgressPhase.ERROR,
                    message = message,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            notifyStatus(message, ongoing = false)
            record(settings, trigger, "error", message)
            return Result.retry()
        }

        val time = SimpleDateFormat("HH:mm", Locale("es", "ES")).format(Date())
        val counts = "${summary.uploaded} subidos, ${summary.deduplicated} ya " +
            "existían, ${summary.skipped} sin cambios, ${summary.failed} con error" +
            (if (summary.remaining > 0) ", quedan ${summary.remaining}" else "") +
            (if (summary.omittedByFilter > 0) {
                ", ${summary.omittedByFilter} omitidos por filtros"
            } else {
                ""
            })
        val text = buildString {
            append("Última sincronización $time (${trigger.label}): ")
            append(counts)
            append(".")
            summary.lastError?.let { append(" $it") }
            if (summary.bottleneck.isNotBlank()) {
                append(" ${summary.bottleneck}")
            }
        }
        settings.lastSyncSummary = text
        notifyStatus(text, ongoing = false)
        val result = when {
            summary.failed > 0 -> "con errores"
            summary.lastError != null && summary.uploaded == 0 &&
                summary.deduplicated == 0 -> "sin conexión"
            summary.remaining > 0 -> "parcial"
            else -> "correcta"
        }
        record(
            settings, trigger, result,
            counts + (summary.lastError?.let { ". $it" } ?: ".")
        )

        // v1.22.0: quedar cola SIN fallos ya no es retry (antes el
        // backoff exponencial + tope de 5 intentos dejaba huecos de
        // horas hasta el periódico). Se encadena continuación
        // inmediata no expedita con las mismas restricciones
        // Wi-Fi/batería; retry con backoff solo si hubo fallos.
        if (summary.continuationNeeded && summary.failed == 0 &&
            !isStopped
        ) {
            enqueueContinuation(applicationContext)
            return Result.success()
        }
        return if (UploadPipelineLogic.shouldRetryWorker(
                summary.failed, runAttemptCount
            )
        ) {
            Result.retry()
        } else if (summary.failed > 0) {
            Result.failure()
        } else {
            Result.success()
        }
    }

    private fun record(
        settings: Settings,
        trigger: SyncTrigger,
        result: String,
        summary: String
    ) {
        runCatching {
            settings.recordSyncDiagnostic(
                SyncDiagnostic(System.currentTimeMillis(), trigger, result, summary)
            )
        }
    }

    @Synchronized
    private fun notifyStatus(text: String, ongoing: Boolean) {
        val snapshot = UploadProgressStore.snapshot
        if (ongoing) {
            // No re-notificar por cada fragmento: como mucho cada 500 ms
            // o cuando el progreso avanza de forma visible.
            val now = System.currentTimeMillis()
            val advanced = kotlin.math.abs(
                snapshot.permille - lastNotifyPermille
            ) >= 5
            if (!advanced && now - lastNotifyMs < 500L) return
            lastNotifyMs = now
            lastNotifyPermille = snapshot.permille
        }
        val context = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, es.redmidrive.app.i18n.I18n.t(
                    "notif.channel_sync",
                    es.redmidrive.app.i18n.I18n.resolve(
                        es.redmidrive.app.settings.Settings
                            .readLanguagePreference(context),
                        context.resources.configuration
                            .locales[0]?.language)),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        val locale = es.redmidrive.app.i18n.I18n.resolve(
            es.redmidrive.app.settings.Settings.readLanguagePreference(context),
            context.resources.configuration.locales[0]?.language)
        val shownText = es.redmidrive.app.i18n.I18n.translateUiText(text, locale)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(Brand.NAME)
            .setContentText(shownText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(shownText))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
        if (ongoing && snapshot.active) {
            builder.setProgress(
                1000, snapshot.permille, snapshot.indeterminate
            )
        }
        val notification = builder.build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "redmi_drive_sync"
        private const val NOTIFICATION_ID = 1001
        const val PERIODIC_WORK = "redmi-drive-periodic-sync"
        const val MANUAL_WORK = "redmi-drive-manual-sync"
        const val CONTENT_SYNC_WORK = "redmi-drive-content-sync"
        const val CONTENT_WATCHER_WORK = "redmi-drive-media-watcher"
        const val CONTINUATION_WORK = "redmi-drive-sync-continuation"
        const val KEY_TRIGGER = "sync_trigger"

        private fun constraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()

        private fun input(trigger: SyncTrigger): Data =
            Data.Builder().putString(KEY_TRIGGER, trigger.name).build()

        /** Red de seguridad: cada 6 h, ventana flexible de 1 h. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                6, TimeUnit.HOURS, 1, TimeUnit.HOURS
            )
                .setConstraints(constraints())
                .setInputData(input(SyncTrigger.PERIODIC))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request
            )
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
        }

        /**
         * Watcher MediaStore: trabajo único sin restricciones de red que
         * despierta cuando cambia la colección de fotos (y vídeos solo si
         * Adrian los activó). Al disparar, [MediaChangeWorker] encola la
         * sync expedita y se rearma. WorkManager lo persiste entre
         * reinicios; realme UI puede retrasarlo si la app está restringida.
         */
        fun scheduleContentWatcher(context: Context, replace: Boolean = false) {
            val settings = Settings(context)
            if (!settings.autoSync) {
                cancelContentWatcher(context)
                return
            }
            val builder = Constraints.Builder()
                .addContentUriTrigger(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true
                )
                .setTriggerContentUpdateDelay(
                    ReliabilityLogic.CONTENT_TRIGGER_DELAY_SEC, TimeUnit.SECONDS
                )
                .setTriggerContentMaxDelay(
                    ReliabilityLogic.CONTENT_TRIGGER_MAX_DELAY_SEC, TimeUnit.SECONDS
                )
            if (settings.includeVideos) {
                builder.addContentUriTrigger(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true
                )
            }
            if (settings.uploadFilters.categoryEnabled(FormatCategory.AUDIO)) {
                builder.addContentUriTrigger(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true
                )
            }
            val request = OneTimeWorkRequestBuilder<MediaChangeWorker>()
                .setConstraints(builder.build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                CONTENT_WATCHER_WORK,
                if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        }

        fun cancelContentWatcher(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(CONTENT_WATCHER_WORK)
        }

        fun cancelAutomatic(context: Context) {
            cancelPeriodic(context)
            cancelContentWatcher(context)
            WorkManager.getInstance(context).cancelUniqueWork(CONTENT_SYNC_WORK)
        }

        /**
         * Sync expedita por foto nueva. Si Android agota la cuota de
         * trabajo expedito, degrada a trabajo normal con las mismas
         * restricciones en vez de fallar. APPEND_OR_REPLACE: si ya hay
         * una corriendo, esta queda detrás y no se pierde la foto hecha
         * durante la subida anterior.
         */
        fun enqueueContentSync(context: Context): Boolean {
            val settings = Settings(context)
            if (!settings.autoSync) return false
            val now = System.currentTimeMillis()
            if (!ReliabilityLogic.shouldEnqueueContentSync(
                    settings.lastContentSyncEnqueueMs, now
                )
            ) {
                return false
            }
            settings.lastContentSyncEnqueueMs = now
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints())
                .setInputData(input(SyncTrigger.MEDIA_CHANGE))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                CONTENT_SYNC_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
            )
            UploadProgressStore.waiting(
                "Foto nueva detectada: esperando Wi-Fi/batería para subir."
            )
            return true
        }

        /**
         * Continuación inmediata de una cola larga sin fallos
         * (v1.22.0): trabajo normal (NO expedito, no gasta cuota) con
         * las mismas restricciones Wi-Fi/batería y sin backoff.
         * APPEND_OR_REPLACE: si ya hay una continuación en cola o
         * corriendo, esta queda detrás y no se pierde ni duplica la
         * cadena (la siguiente pasada verá la cola real).
         */
        fun enqueueContinuation(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints())
                .setInputData(input(SyncTrigger.MANUAL_QUEUE))
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                CONTINUATION_WORK,
                ExistingWorkPolicy.APPEND_OR_REPLACE, request
            )
        }

        /** Cola manual SAF elegida por Adrian: detrás de la que corra. */
        fun syncNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints())
                .setInputData(input(SyncTrigger.MANUAL_QUEUE))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                MANUAL_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
            )
            val pending = runCatching {
                StateDb(context).manualPendingCount()
            }.getOrDefault(0)
            UploadProgressStore.waiting(
                "En cola: se subirá con Wi-Fi y batería no baja.",
                filesTotal = pending
            )
        }
    }
}

/**
 * Despierta con cambios en MediaStore, encola la sync expedita con
 * debounce y rearma el watcher para la siguiente foto. No sube nada por
 * sí mismo ni mira el contenido: solo reacciona al cambio.
 */
class MediaChangeWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    override fun doWork(): Result {
        val settings = Settings(applicationContext)
        settings.lastContentTriggerAtMs = System.currentTimeMillis()
        if (settings.autoSync) {
            SyncWorker.enqueueContentSync(applicationContext)
            // Rearmar para la siguiente foto. APPEND_OR_REPLACE pone el
            // nuevo watcher detrás de este, que está terminando.
            val builder = Constraints.Builder()
                .addContentUriTrigger(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true
                )
                .setTriggerContentUpdateDelay(
                    ReliabilityLogic.CONTENT_TRIGGER_DELAY_SEC, TimeUnit.SECONDS
                )
                .setTriggerContentMaxDelay(
                    ReliabilityLogic.CONTENT_TRIGGER_MAX_DELAY_SEC, TimeUnit.SECONDS
                )
            if (settings.includeVideos) {
                builder.addContentUriTrigger(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true
                )
            }
            if (settings.uploadFilters.categoryEnabled(FormatCategory.AUDIO)) {
                builder.addContentUriTrigger(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true
                )
            }
            val request = OneTimeWorkRequestBuilder<MediaChangeWorker>()
                .setConstraints(builder.build())
                .build()
            WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                SyncWorker.CONTENT_WATCHER_WORK,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
        return Result.success()
    }
}

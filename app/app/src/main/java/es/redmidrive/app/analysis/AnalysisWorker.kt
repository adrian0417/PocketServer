package es.redmidrive.app.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import es.redmidrive.app.CrashLog
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.settings.Settings
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Análisis local opt-in (v1.25.0, C1): OCR y etiquetado con ML Kit
 * on-device en este teléfono; el servidor solo recibe el resultado
 * pequeño por LAN. Sin nube, sin FCM, apagado por defecto.
 *
 * Restricciones según preferencias (Wi-Fi no medida y/o cargando por
 * defecto), lotes acotados por cursor del servidor, progreso en
 * Ajustes y cancelación entre archivos (isStopped). Un fallo por
 * archivo se registra como error en el servidor (máx. 3 intentos)
 * y no bloquea el resto; un fallo de red reintenta con backoff.
 */
class AnalysisWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    override fun doWork(): Result {
        val settings = Settings(applicationContext)
        val prefs = settings.analysisPrefs
        if (!prefs.anyEnabled) {
            settings.analysisLastSummary =
                "Análisis local apagado (opt-in en Ajustes)."
            return Result.success()
        }
        val repository = GalleryRepository(applicationContext, settings)
        val client = try {
            repository.analysisClient()
        } catch (e: Exception) {
            settings.analysisLastSummary =
                "Análisis en espera: ${e.message ?: "sin conexión"}"
            return Result.retry()
        }
        var processed = 0
        var errors = 0
        var remaining = false
        try {
            for (kind in prefs.enabledKinds()) {
                var cursor: String? = null
                var batches = 0
                while (!isStopped &&
                    batches < AnalysisLogic.MAX_BATCHES_PER_RUN
                ) {
                    val (files, next) = client.analysisPending(
                        kind, cursor, AnalysisLogic.BATCH_LIMIT)
                    if (files.isEmpty()) break
                    val results = files.map { file ->
                        if (isStopped) {
                            AnalysisLogic.resultPayload(
                                file, kind, error = "cancelado")
                        } else {
                            runCatching {
                                processFile(client, kind, file)
                            }.getOrElse { error ->
                                errors++
                                AnalysisLogic.resultPayload(
                                    file, kind,
                                    error = error.message
                                        ?: "error de análisis")
                            }
                        }
                    }
                    client.submitAnalysisResults(results)
                    processed += files.size
                    batches++
                    cursor = next
                    publishProgress(settings, kind, processed, errors)
                    if (next == null) break
                    if (batches >= AnalysisLogic.MAX_BATCHES_PER_RUN) {
                        remaining = true
                    }
                }
                if (isStopped) break
            }
        } catch (e: Exception) {
            CrashLog.record(applicationContext, "análisis local", e)
            settings.analysisLastSummary =
                "Análisis interrumpido ($processed procesados): " +
                    (e.message ?: "error de red") +
                    ". Se reanudará con Wi-Fi/carga."
            return Result.retry()
        }
        settings.analysisLastSummary = when {
            isStopped ->
                "Análisis cancelado tras $processed archivos. " +
                    "Lo ya enviado queda guardado en el servidor."
            remaining ->
                "Análisis parcial: $processed archivos" +
                    (if (errors > 0) ", $errors con error" else "") +
                    ". Queda histórico: vuelve a ejecutar o espera " +
                    "al pase periódico."
            else ->
                "Análisis al día: $processed archivos" +
                    (if (errors > 0) ", $errors con error" else "") +
                    ". Busca por texto o etiqueta en Galería."
        }
        return Result.success()
    }

    private fun publishProgress(
        settings: Settings, kind: AnalysisKind,
        processed: Int, errors: Int
    ) {
        val text = "Analizando ${kind.label}: $processed archivos" +
            if (errors > 0) " · $errors con error" else ""
        settings.analysisLastSummary = text
        setProgressAsync(
            Data.Builder()
                .putString(KEY_PROGRESS, text)
                .putInt(KEY_PROCESSED, processed)
                .build()
        )
    }

    private fun processFile(
        client: DriveClient, kind: AnalysisKind, file: DriveFile
    ): Map<String, Any?> {
        val source = AnalysisLogic.imageSource(kind, file)
            ?: return AnalysisLogic.resultPayload(
                file, kind, error = "sin derivado utilizable")
        val bytes = when (source) {
            "thumbnail" -> client.imageBytes(
                file.id, DriveClient.ImageKind.THUMBNAIL)
            "preview" -> client.imageBytes(
                file.id, DriveClient.ImageKind.PREVIEW)
            else -> ByteArrayOutputStream().use { out ->
                client.downloadOriginal(file.id, out)
                out.toByteArray()
            }
        }
        val maxSide = if (kind == AnalysisKind.OCR) 1600 else 512
        val bitmap = decodeDownsampled(bytes, maxSide)
            ?: return AnalysisLogic.resultPayload(
                file, kind, error = "imagen no decodificable")
        try {
            return when (kind) {
                AnalysisKind.PHASH -> {
                    val small = Bitmap.createScaledBitmap(
                        bitmap, 9, 8, true)
                    val pixels = IntArray(72)
                    small.getPixels(pixels, 0, 9, 0, 0, 9, 8)
                    if (small !== bitmap) small.recycle()
                    AnalysisLogic.resultPayload(
                        file, kind,
                        phash = PerceptualHash.dhash64Hex(
                            PerceptualHash.grayRowsFromArgb(pixels)))
                }
                AnalysisKind.OCR -> {
                    val recognizer = TextRecognition.getClient(
                        TextRecognizerOptions.DEFAULT_OPTIONS)
                    try {
                        val text = Tasks.await(
                            recognizer.process(
                                InputImage.fromBitmap(bitmap, 0)),
                            60, TimeUnit.SECONDS)
                        AnalysisLogic.resultPayload(
                            file, kind, text = text.text)
                    } finally {
                        recognizer.close()
                    }
                }
                AnalysisKind.LABELS -> {
                    val labeler = ImageLabeling.getClient(
                        ImageLabelerOptions.DEFAULT_OPTIONS)
                    try {
                        val labels = Tasks.await(
                            labeler.process(
                                InputImage.fromBitmap(bitmap, 0)),
                            60, TimeUnit.SECONDS)
                        AnalysisLogic.resultPayload(
                            file, kind,
                            labels = labels.map {
                                it.text to it.confidence.toDouble()
                            })
                    } finally {
                        labeler.close()
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeDownsampled(
        bytes: ByteArray, maxSide: Int
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide ||
            bounds.outHeight / (sample * 2) >= maxSide
        ) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    }

    companion object {
        const val UNIQUE_WORK = "redmi-analysis"
        const val PERIODIC_WORK = "redmi-analysis-periodic"
        const val KEY_PROGRESS = "progress"
        const val KEY_PROCESSED = "processed"

        private fun constraints(prefs: AnalysisPrefs): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(
                    if (prefs.wifiOnly) NetworkType.UNMETERED
                    else NetworkType.CONNECTED)
                .setRequiresCharging(prefs.chargingOnly)
                .setRequiresBatteryNotLow(true)
                .build()

        /** Encola un pase ahora (respeta Wi-Fi/carga elegidos). */
        fun enqueue(context: Context, prefs: AnalysisPrefs) {
            if (!prefs.anyEnabled) return
            val request = OneTimeWorkRequestBuilder<AnalysisWorker>()
                .setConstraints(constraints(prefs))
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .addTag(UNIQUE_WORK)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK, ExistingWorkPolicy.KEEP, request)
        }

        /** Pase periódico de mantenimiento si sigue opt-in. */
        fun schedulePeriodic(context: Context, prefs: AnalysisPrefs) {
            val manager = WorkManager.getInstance(context)
            if (!prefs.anyEnabled) {
                manager.cancelUniqueWork(PERIODIC_WORK)
                return
            }
            val request =
                PeriodicWorkRequestBuilder<AnalysisWorker>(
                    12, TimeUnit.HOURS)
                    .setConstraints(constraints(prefs))
                    .addTag(PERIODIC_WORK)
                    .build()
            manager.enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context)
                .cancelUniqueWork(UNIQUE_WORK)
        }
    }
}

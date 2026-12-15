package es.redmidrive.app.sync

import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToLong
import es.redmidrive.app.i18n.I18n

/**
 * Progreso de subida compartido por sincronización manual, automática,
 * histórico filtrado y cola manual SAF.
 *
 * Los bytes son los confirmados por el servidor (offset de cada fragmento
 * aceptado), no los leídos del teléfono. Un archivo solo suma a
 * [UploadProgressSnapshot.filesDone]/bytes completados cuando el motor
 * devuelve su resultado (complete o deduplicación confirmados); mientras
 * tanto el porcentaje se capa al 99 % para no inventar un 100 % durante
 * hash, complete o generación de miniatura.
 */
enum class UploadProgressPhase {
    IDLE, PREPARING, WAITING, UPLOADING, PAUSED, ERROR, DONE
}

data class UploadProgressSnapshot(
    val phase: UploadProgressPhase = UploadProgressPhase.IDLE,
    val message: String = "Sin subida en curso.",
    val currentFile: String? = null,
    val filesDone: Int = 0,
    val filesFailed: Int = 0,
    val filesTotal: Int = 0,
    /** Bytes de archivos ya confirmados + confirmados del actual. */
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val currentBytesDone: Long = 0L,
    val currentBytesTotal: Long = 0L,
    val remainingAfterBatch: Int = 0,
    val speedBytesPerSec: Long? = null,
    val etaSec: Long? = null,
    val updatedAtMs: Long = 0L,
    /** Archivos en curso a la vez (v1.22.0: hasta 2 en paralelo). */
    val activeFiles: Int = 0
) {
    val active: Boolean
        get() = phase == UploadProgressPhase.PREPARING ||
            phase == UploadProgressPhase.WAITING ||
            phase == UploadProgressPhase.UPLOADING ||
            phase == UploadProgressPhase.PAUSED

    /** Porcentaje entero; null si aún no hay total fiable. */
    val percent: Int?
        get() {
            if (phase == UploadProgressPhase.DONE) return 100
            val cap = if (active || filesFailed > 0) 99 else 100
            if (bytesTotal > 0L) {
                val raw = (bytesDone.coerceIn(0L, bytesTotal) * 100L /
                    bytesTotal).toInt()
                return raw.coerceAtMost(cap)
            }
            if (filesTotal > 0) {
                val raw = (filesDone + filesFailed) * 100 / filesTotal
                return raw.coerceAtMost(cap)
            }
            return null
        }

    val permille: Int get() = (percent ?: 0) * 10

    val indeterminate: Boolean
        get() = active && percent == null

    fun title(locale: String = I18n.current): String = I18n.t(
        when (phase) {
            UploadProgressPhase.IDLE -> "upload.title"
            UploadProgressPhase.PREPARING -> "upload.preparing"
            UploadProgressPhase.WAITING -> "upload.waiting"
            UploadProgressPhase.UPLOADING -> "upload.uploading"
            UploadProgressPhase.PAUSED -> "upload.paused"
            UploadProgressPhase.ERROR -> "upload.error"
            UploadProgressPhase.DONE -> "upload.done"
        }, locale)

    fun detailText(locale: String = I18n.current): String {
        val parts = mutableListOf<String>()
        percent?.let { parts += "$it %" }
        if (filesTotal > 0) {
            parts += I18n.t("upload.files", locale,
                filesDone.toString(), filesTotal.toString())
            if (filesFailed > 0) {
                parts += I18n.t("upload.failed", locale,
                    filesFailed.toString())
            }
        }
        if (bytesTotal > 0L) {
            parts += I18n.t("upload.bytes", locale,
                formatProgressBytes(bytesDone, locale),
                formatProgressBytes(bytesTotal, locale))
        }
        if (activeFiles > 1) {
            parts += if (currentBytesTotal > 0L) {
                I18n.t("upload.current_many", locale,
                    activeFiles.toString(),
                    formatProgressBytes(currentBytesDone, locale),
                    formatProgressBytes(currentBytesTotal, locale))
            } else {
                I18n.t("upload.current_many_plain", locale,
                    activeFiles.toString())
            }
        } else {
            currentFile?.takeIf { it.isNotBlank() }?.let { file ->
                parts += if (currentBytesTotal > 0L) {
                    I18n.t("upload.current", locale, file,
                        formatProgressBytes(currentBytesDone, locale),
                        formatProgressBytes(currentBytesTotal, locale))
                } else {
                    I18n.t("upload.current_plain", locale, file)
                }
            }
        }
        speedBytesPerSec?.takeIf { it > 0L }?.let { speed ->
            parts += "${formatProgressBytes(speed, locale)}/s"
        }
        etaSec?.takeIf { it > 0L && active }?.let { eta ->
            parts += I18n.t("upload.eta", locale,
                formatEta(eta, locale))
        }
        if (remainingAfterBatch > 0) {
            parts += I18n.t("upload.remaining_batch", locale,
                remainingAfterBatch.toString())
        }
        if (phase == UploadProgressPhase.ERROR && filesFailed > 0) {
            parts += I18n.t("upload.retry_hint", locale)
        } else if (message.isNotBlank()) {
            // Mensaje del motor: plantilla completa, nunca fragmentos.
            parts += I18n.translateUiText(message, locale)
        }
        return parts.joinToString(" · ")
    }

    companion object {
        fun formatProgressBytes(bytes: Long, locale: String = I18n.current): String {
            if (bytes < 1024L) return "$bytes B"
            val units = listOf("KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unit = "B"
            for (candidate in units) {
                value /= 1024.0
                unit = candidate
                if (value < 1024.0) break
            }
            return String.format(
                if (locale == "en") Locale.US else Locale("es", "ES"),
                "%.1f %s", value, unit)
        }

        fun formatEta(totalSec: Long, locale: String = I18n.current): String = when {
            totalSec < 60L -> "$totalSec s"
            totalSec < 3600L -> "${(totalSec + 30L) / 60L} min"
            else -> String.format(
                if (locale == "en") Locale.US else Locale("es", "ES"),
                "%.1f h", totalSec / 3600.0
            )
        }
    }
}

/**
 * Estado observable en memoria del proceso: cambiar de pestaña no lo
 * pierde y WorkManager puede actualizar la UI si la app está abierta.
 * No guarda secretos; solo nombre de archivo, conteos y bytes.
 */
object UploadProgressStore {
    @Volatile
    var snapshot: UploadProgressSnapshot = UploadProgressSnapshot()
        private set

    private val listeners =
        CopyOnWriteArraySet<(UploadProgressSnapshot) -> Unit>()

    fun addListener(listener: (UploadProgressSnapshot) -> Unit) {
        listeners += listener
        listener(snapshot)
    }

    fun removeListener(listener: (UploadProgressSnapshot) -> Unit) {
        listeners -= listener
    }

    fun publish(next: UploadProgressSnapshot) {
        snapshot = next
        listeners.forEach { listener ->
            runCatching { listener(next) }
        }
    }

    fun waiting(message: String, filesTotal: Int = 0) {
        // No pisar una subida activa con un aviso de cola posterior.
        if (snapshot.phase == UploadProgressPhase.UPLOADING ||
            snapshot.phase == UploadProgressPhase.PREPARING
        ) {
            return
        }
        publish(
            UploadProgressSnapshot(
                phase = UploadProgressPhase.WAITING,
                message = message,
                filesTotal = filesTotal,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }
}

/**
 * Acumulador puro de la cola completa (v1.22.0: tandas encadenadas y
 * hasta 2 archivos en paralelo). El motor le dice qué archivos
 * entran, qué bytes confirma el servidor y cuándo un archivo termina
 * de verdad. Thread-safe: los dos hilos de subida comparten tracker.
 * La clave por archivo distingue nombres repetidos.
 */
class UploadProgressTracker(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val publish: (UploadProgressSnapshot) -> Unit =
        UploadProgressStore::publish
) {
    private class Active(
        val name: String,
        var plannedBytes: Long,
        var doneBytes: Long = 0L,
        var totalBytes: Long = plannedBytes
    )

    private var phase = UploadProgressPhase.IDLE
    private var message = "Sin subida en curso."
    private var filesDone = 0
    private var filesFailed = 0
    private var filesTotal = 0
    private var completedBytes = 0L
    private var bytesTotal = 0L
    private var remainingAfterBatch = 0
    private var firstConfirmedAtMs: Long? = null
    private var firstConfirmedBytes = 0L
    private val active = linkedMapOf<String, Active>()
    private var lastKey: String? = null
    private var anonymousCounter = 0

    @Synchronized
    fun preparing(message: String) {
        phase = UploadProgressPhase.PREPARING
        this.message = message
        emit()
    }

    @Synchronized
    fun waiting(message: String) {
        phase = UploadProgressPhase.WAITING
        this.message = message
        emit()
    }

    @Synchronized
    fun paused(message: String) {
        phase = UploadProgressPhase.PAUSED
        this.message = message
        emit()
    }

    /** Fija el tamaño total de la cola antes de subir el primero. */
    @Synchronized
    fun batch(
        filesTotal: Int,
        bytesTotal: Long,
        remainingAfterBatch: Int = 0,
        message: String = "Sincronizando…"
    ) {
        this.filesTotal = filesTotal.coerceAtLeast(0)
        this.bytesTotal = bytesTotal.coerceAtLeast(0L)
        this.remainingAfterBatch = remainingAfterBatch.coerceAtLeast(0)
        phase = if (this.filesTotal == 0) {
            UploadProgressPhase.DONE
        } else {
            UploadProgressPhase.UPLOADING
        }
        this.message = message
        emit()
    }

    /** Actualiza cuántos quedan tras la tanda en curso. */
    @Synchronized
    fun remaining(remainingAfterBatch: Int) {
        this.remainingAfterBatch = remainingAfterBatch.coerceAtLeast(0)
        emit()
    }

    /**
     * La cola creció durante la subida (fotos nuevas): el total se
     * amplía en vez de mostrar un 100 % falso o retroceder.
     */
    @Synchronized
    fun extendBatch(addFiles: Int, addBytes: Long) {
        if (addFiles > 0) filesTotal += addFiles
        if (addBytes > 0) bytesTotal += addBytes
        emit()
    }

    @Synchronized
    fun fileStarted(name: String, plannedBytes: Long, key: String? = null) {
        phase = UploadProgressPhase.UPLOADING
        val activeKey = key ?: "anon-${anonymousCounter++}-$name"
        active[activeKey] = Active(name, plannedBytes.coerceAtLeast(0L))
        lastKey = activeKey
        message = if (active.size > 1) {
            "Subiendo ${active.size} archivos en paralelo…"
        } else {
            "Subiendo $name…"
        }
        emit()
    }

    /** Estado sin bytes nuevos: hash, dedup, complete o miniatura. */
    @Synchronized
    fun status(message: String) {
        if (phase == UploadProgressPhase.DONE ||
            phase == UploadProgressPhase.ERROR
        ) {
            return
        }
        phase = UploadProgressPhase.UPLOADING
        this.message = message
        emit()
    }

    /** Bytes confirmados por el servidor para un archivo en curso. */
    @Synchronized
    fun fileProgress(
        confirmedBytes: Long,
        totalBytes: Long,
        key: String? = null
    ) {
        phase = UploadProgressPhase.UPLOADING
        val entry = active[key ?: lastKey] ?: return
        val actualTotal = totalBytes.coerceAtLeast(0L)
        if (actualTotal > 0L && actualTotal != entry.plannedBytes) {
            // Tamaño real descubierto al escanear (SAF sin SIZE): el
            // total se corrige en vez de inventar bytes.
            bytesTotal = (bytesTotal - entry.plannedBytes + actualTotal)
                .coerceAtLeast(completedBytes + actualTotal)
            entry.plannedBytes = actualTotal
        }
        entry.totalBytes = maxOf(actualTotal, entry.plannedBytes)
        entry.doneBytes = confirmedBytes.coerceIn(
            0L, maxOf(entry.totalBytes, confirmedBytes)
        )
        val confirmedTotal = completedBytes +
            active.values.sumOf { it.doneBytes }
        if (firstConfirmedAtMs == null && confirmedTotal > 0L) {
            firstConfirmedAtMs = nowMs()
            firstConfirmedBytes = confirmedTotal
        }
        emit()
    }

    @Synchronized
    fun fileFinished(
        success: Boolean,
        actualBytes: Long? = null,
        key: String? = null
    ) {
        val entry = active.remove(key ?: lastKey)
        val planned = entry?.plannedBytes ?: 0L
        val finishedBytes = (actualBytes ?: planned).coerceAtLeast(0L)
        if (finishedBytes != planned) {
            bytesTotal = (bytesTotal - planned + finishedBytes)
                .coerceAtLeast(completedBytes + finishedBytes)
        }
        if (success) {
            filesDone++
            completedBytes += finishedBytes
        } else {
            filesFailed++
            // Los bytes de un archivo fallido no cuentan como
            // completados; al reanudar, el offset volverá a sumarlos.
            bytesTotal = (bytesTotal - finishedBytes)
                .coerceAtLeast(completedBytes)
        }
        if (lastKey != null && lastKey !in active) {
            lastKey = active.keys.lastOrNull()
        }
        emit()
    }

    @Synchronized
    fun done(message: String) {
        phase = UploadProgressPhase.DONE
        this.message = message
        active.clear()
        lastKey = null
        // Solo al terminar la cola el 100 % es real.
        if (filesTotal > 0 && filesFailed == 0) {
            filesDone = maxOf(filesDone, filesTotal)
            completedBytes = maxOf(completedBytes, bytesTotal)
        }
        emit()
    }

    @Synchronized
    fun error(message: String) {
        phase = UploadProgressPhase.ERROR
        this.message = message
        emit()
    }

    @Synchronized
    fun snapshot(): UploadProgressSnapshot {
        val activeDone = active.values.sumOf { it.doneBytes }
        val activeTotal = active.values.sumOf { it.totalBytes }
        val bytesDone = (completedBytes + activeDone)
            .coerceAtMost(maxOf(bytesTotal, completedBytes + activeDone))
        val speed = speedBytesPerSec(bytesDone)
        val eta = if (speed != null && speed > 0L && bytesTotal > bytesDone) {
            ((bytesTotal - bytesDone).toDouble() / speed.toDouble())
                .roundToLong().coerceAtLeast(1L)
        } else {
            null
        }
        return UploadProgressSnapshot(
            phase = phase,
            message = message,
            currentFile = active.values.lastOrNull()?.name,
            filesDone = filesDone,
            filesFailed = filesFailed,
            filesTotal = filesTotal,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            currentBytesDone = activeDone,
            currentBytesTotal = activeTotal,
            remainingAfterBatch = remainingAfterBatch,
            speedBytesPerSec = speed,
            etaSec = eta,
            updatedAtMs = nowMs(),
            activeFiles = active.size
        )
    }

    private fun speedBytesPerSec(confirmedBytes: Long): Long? {
        val started = firstConfirmedAtMs ?: return null
        val elapsedMs = nowMs() - started
        val delta = confirmedBytes - firstConfirmedBytes
        // Sin al menos 2 s y bytes nuevos, la velocidad sería ruido.
        if (elapsedMs < 2_000L || delta <= 0L) return null
        return (delta * 1000.0 / elapsedMs.toDouble()).roundToLong()
            .takeIf { it > 0L }
    }

    private fun emit() {
        publish(snapshot())
    }
}

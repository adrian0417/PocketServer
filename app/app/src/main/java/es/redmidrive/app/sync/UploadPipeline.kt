package es.redmidrive.app.sync

import java.util.Locale

/**
 * Política pura del pipeline de subida (v1.22.0).
 *
 * Causa dominante de las tandas exactas de 50 con huecos de horas: el
 * tope por ejecución devolvía `Result.retry()` aunque no hubiera
 * ningún fallo, WorkManager aplicaba backoff exponencial y tras 5
 * intentos la cadena moría hasta el periódico de 6 h. Aquí: tandas
 * encadenadas dentro del mismo Worker con presupuesto de tiempo/bytes
 * y, si el presupuesto se agota sin fallos, continuación inmediata
 * NO expedita (sin backoff y sin gastar cuota expedita). Retry con
 * backoff solo cuando hubo fallos reales.
 */
object UploadPipelineLogic {

    /** Archivos en paralelo: hash de uno solapa la red del otro. */
    const val PARALLEL_FILES = 2

    /** Presupuesto de un Worker normal (manual/periódica/continuación). */
    const val WORKER_BUDGET_MS = 25L * 60L * 1000L
    const val WORKER_BUDGET_BYTES = 2L * 1024L * 1024L * 1024L

    /**
     * Presupuesto expedito (foto nueva): corto para no agotar la cuota
     * expedita de Android; el resto sigue en continuación normal.
     */
    const val EXPEDITED_BUDGET_MS = 3L * 60L * 1000L
    const val EXPEDITED_BUDGET_BYTES = 256L * 1024L * 1024L

    const val CHUNK_MIN_BYTES = 4 * 1024 * 1024
    const val CHUNK_MAX_BYTES = 8 * 1024 * 1024 // máximo del servidor

    enum class NextStep {
        /** Quedan y hay presupuesto: siguiente tanda en este Worker. */
        CONTINUE_IN_WORKER,

        /** Quedan sin fallos pero sin presupuesto: encadenar ya. */
        CHAIN_CONTINUATION,

        /** Hubo fallos: retry con backoff (tope de intentos). */
        RETRY_WITH_BACKOFF,

        /** Nada pendiente o cancelado: terminar. */
        FINISH
    }

    fun nextStep(
        remaining: Int,
        failedThisRun: Int,
        elapsedMs: Long,
        bytesThisRun: Long,
        budgetMs: Long,
        budgetBytes: Long,
        cancelled: Boolean = false
    ): NextStep = when {
        cancelled -> NextStep.FINISH
        remaining <= 0 -> NextStep.FINISH
        failedThisRun > 0 -> NextStep.RETRY_WITH_BACKOFF
        elapsedMs < budgetMs && bytesThisRun < budgetBytes ->
            NextStep.CONTINUE_IN_WORKER
        else -> NextStep.CHAIN_CONTINUATION
    }

    /** Retry de WorkManager solo con fallos y bajo el tope histórico. */
    fun shouldRetryWorker(failed: Int, runAttemptCount: Int): Boolean =
        failed > 0 && runAttemptCount < 5

    /**
     * Chunk adaptativo seguro: empieza en 4 MiB; si un fragmento
     * completo tardó poco (<2 s) sube a 8 MiB (mitad de peticiones y
     * fsync); si tardó mucho (>20 s) o falló, vuelve a 4 MiB. Nunca
     * supera el máximo del servidor ni lo que queda del archivo.
     */
    fun nextChunkBytes(
        remainingBytes: Long,
        lastChunkBytes: Int,
        lastDurationMs: Long,
        lastFailed: Boolean
    ): Int {
        val wanted = when {
            lastFailed -> CHUNK_MIN_BYTES
            lastChunkBytes >= CHUNK_MIN_BYTES && lastDurationMs in 1..2_000L ->
                CHUNK_MAX_BYTES
            lastDurationMs > 20_000L -> CHUNK_MIN_BYTES
            else -> lastChunkBytes.coerceIn(CHUNK_MIN_BYTES, CHUNK_MAX_BYTES)
        }
        return minOf(wanted.toLong(), remainingBytes.coerceAtLeast(1L))
            .toInt()
    }

    /** Diagnóstico honesto del cuello a partir de tiempos medidos. */
    data class PhaseTimes(
        val files: Int,
        val deduplicated: Int,
        val bytesTransferred: Long,
        val hashMs: Long,
        val transferMs: Long,
        val totalMs: Long,
        val failed: Int,
        val remaining: Int
    )

    fun bottleneckText(t: PhaseTimes): String {
        if (t.files <= 0 && t.failed <= 0) {
            return if (t.remaining > 0) {
                "Cola en espera de Wi-Fi/batería: quedan " +
                    "${t.remaining} sin empezar."
            } else {
                "Sin cola pendiente."
            }
        }
        val parts = mutableListOf<String>()
        if (t.transferMs > 0 && t.bytesTransferred > 0) {
            val mibS = t.bytesTransferred / 1048576.0 /
                (t.transferMs / 1000.0)
            parts += String.format(
                Locale("es", "ES"),
                "red+servidor %.2f MiB/s", mibS
            )
        }
        if (t.totalMs > 0 && t.hashMs > 0) {
            parts += "hash local ${t.hashMs * 100 / t.totalMs} % " +
                "del tiempo"
        }
        if (t.deduplicated > 0) {
            parts += "${t.deduplicated} deduplicados sin transferir"
        }
        if (t.failed > 0) {
            parts += "${t.failed} con error (retry con espera)"
        }
        if (t.remaining > 0 && t.failed == 0) {
            parts += "quedan ${t.remaining}: continúa sin espera " +
                "en la siguiente tanda"
        }
        return "Cuello medido: " + parts.joinToString(" · ") + "."
    }
}

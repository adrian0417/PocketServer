package es.redmidrive.app.sync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnóstico de fiabilidad sin secretos: descubrimiento LAN y origen de
 * cada sincronización. Solo contiene método, URL LAN, tiempos, conteos y
 * resúmenes ya visibles en la UI; nunca frase maestra ni token.
 */
enum class DiscoveryMethod(val label: String) {
    LAST_URL("última dirección conocida"),
    MDNS("mDNS"),
    BROADCAST("broadcast LAN"),
    SCAN("escaneo LAN");

    companion object {
        fun fromName(name: String?): DiscoveryMethod? =
            entries.firstOrNull { it.name == name }
    }
}

data class DiscoveryAttempt(
    val method: DiscoveryMethod,
    val candidates: Int,
    val failures: Int,
    val durationMs: Long,
    val outcome: String
) {
    fun encode(): String =
        "${method.name}:$candidates:$failures:$durationMs:" +
            outcome.cleanField().replace(',', ';')

    fun summary(): String {
        val seconds = String.format(Locale("es", "ES"), "%.1f", durationMs / 1000.0)
        val candidateText = if (candidates == 1) "1 candidato" else "$candidates candidatos"
        return "${method.label}: $outcome ($candidateText, $failures fallos, $seconds s)"
    }

    companion object {
        fun decode(raw: String): DiscoveryAttempt? {
            val parts = raw.split(":", limit = 5)
            if (parts.size != 5) return null
            val method = DiscoveryMethod.fromName(parts[0]) ?: return null
            return DiscoveryAttempt(
                method = method,
                candidates = parts[1].toIntOrNull() ?: return null,
                failures = parts[2].toIntOrNull() ?: return null,
                durationMs = parts[3].toLongOrNull() ?: return null,
                outcome = parts[4]
            )
        }
    }
}

data class DiscoveryDiagnostic(
    val atMs: Long,
    val isTest: Boolean,
    val found: Boolean,
    val method: DiscoveryMethod?,
    val url: String?,
    val durationMs: Long,
    val attempts: List<DiscoveryAttempt>,
    val message: String
) {
    fun encode(): String = listOf(
        atMs.toString(),
        if (isTest) "1" else "0",
        if (found) "1" else "0",
        method?.name ?: "",
        (url ?: "").cleanField(),
        durationMs.toString(),
        attempts.joinToString(",") { it.encode() },
        message.cleanField()
    ).joinToString("|")

    fun summary(): String {
        val whenText = formatReliabilityTime(atMs)
        val seconds = String.format(Locale("es", "ES"), "%.1f", durationMs / 1000.0)
        val head = if (found) {
            "Último descubrimiento $whenText: encontrado por " +
                "${method?.label ?: "método desconocido"} en ${url ?: "URL desconocida"} " +
                "en $seconds s" + if (isTest) " (prueba sin última URL)." else "."
        } else {
            "Último descubrimiento $whenText: no encontrado en $seconds s" +
                if (isTest) " (prueba sin última URL)." else "."
        }
        val detail = attempts.joinToString("\n") { "• ${it.summary()}" }
        return if (detail.isEmpty()) "$head\n$message" else "$head\n$detail"
    }

    companion object {
        fun decode(raw: String): DiscoveryDiagnostic? {
            if (raw.isBlank()) return null
            val parts = raw.split("|", limit = 8)
            if (parts.size != 8) return null
            return DiscoveryDiagnostic(
                atMs = parts[0].toLongOrNull() ?: return null,
                isTest = parts[1] == "1",
                found = parts[2] == "1",
                method = DiscoveryMethod.fromName(parts[3]),
                url = parts[4].ifEmpty { null },
                durationMs = parts[5].toLongOrNull() ?: return null,
                attempts = if (parts[6].isEmpty()) emptyList() else {
                    parts[6].split(",").mapNotNull(DiscoveryAttempt::decode)
                },
                message = parts[7]
            )
        }
    }
}

enum class SyncTrigger(val label: String, val automatic: Boolean) {
    MANUAL("manual", false),
    MANUAL_QUEUE("cola manual", false),
    PERIODIC("periódica 6 h", true),
    MEDIA_CHANGE("foto/vídeo nuevo detectado", true),
    BOOT("arranque del teléfono", true),
    UNKNOWN("origen desconocido", true);

    companion object {
        fun fromName(name: String?): SyncTrigger =
            entries.firstOrNull { it.name == name } ?: UNKNOWN
    }
}

data class SyncDiagnostic(
    val atMs: Long,
    val trigger: SyncTrigger,
    val result: String,
    val summary: String
) {
    fun encode(): String = listOf(
        atMs.toString(), trigger.name, result.cleanField(), summary.cleanField()
    ).joinToString("|")

    fun line(): String =
        "${formatReliabilityTime(atMs)} · ${trigger.label} · $result: $summary"

    companion object {
        fun decode(raw: String): SyncDiagnostic? {
            val parts = raw.split("|", limit = 4)
            if (parts.size != 4) return null
            return SyncDiagnostic(
                atMs = parts[0].toLongOrNull() ?: return null,
                trigger = SyncTrigger.fromName(parts[1]),
                result = parts[2],
                summary = parts[3]
            )
        }

        fun encodeAll(items: List<SyncDiagnostic>): String =
            items.take(MAX_SYNC_DIAGNOSTICS).joinToString("\n") { it.encode() }

        fun decodeAll(raw: String): List<SyncDiagnostic> =
            raw.lineSequence().mapNotNull(::decode).take(MAX_SYNC_DIAGNOSTICS).toList()

        const val MAX_SYNC_DIAGNOSTICS = 8
    }
}

/** Decisiones puras de scheduling/diagnóstico, testeables sin Android. */
object ReliabilityLogic {
    const val CONTENT_DEBOUNCE_MS = 20_000L
    const val CONTENT_TRIGGER_DELAY_SEC = 10L
    const val CONTENT_TRIGGER_MAX_DELAY_SEC = 60L

    /**
     * Debounce del trigger MediaStore: una ráfaga de fotos encola una sola
     * sincronización expedita. Pasado el intervalo se vuelve a encolar,
     * aunque la anterior siga corriendo (APPEND_OR_REPLACE la pone detrás),
     * para no perder una foto hecha durante una subida larga.
     */
    fun shouldEnqueueContentSync(
        lastEnqueueMs: Long,
        nowMs: Long,
        debounceMs: Long = CONTENT_DEBOUNCE_MS
    ): Boolean = lastEnqueueMs <= 0L || nowMs - lastEnqueueMs >= debounceMs

    data class ConstraintSnapshot(
        val autoSync: Boolean,
        val hasCredential: Boolean,
        val hasPhotoPermission: Boolean,
        val unmeteredNetwork: Boolean,
        val batteryLow: Boolean,
        val ignoringBatteryOptimization: Boolean
    )

    fun blockers(snapshot: ConstraintSnapshot): List<String> = buildList {
        if (!snapshot.autoSync) add("subida automática pausada en Ajustes")
        if (!snapshot.hasCredential) add("dispositivo sin emparejar")
        if (!snapshot.hasPhotoPermission) add("sin permiso de fotos")
        if (!snapshot.unmeteredNetwork) {
            add("sin red no medida (Wi-Fi de casa no detectada)")
        }
        if (snapshot.batteryLow) add("batería baja sin cargar")
        if (!snapshot.ignoringBatteryOptimization) {
            add("optimización de batería activa para la app")
        }
    }

    fun workStateLabel(state: String): String = when (state) {
        "ENQUEUED" -> "en cola"
        "RUNNING" -> "ejecutándose"
        "BLOCKED" -> "bloqueado por dependencias"
        "SUCCEEDED" -> "completado"
        "FAILED" -> "falló"
        "CANCELLED" -> "cancelado"
        else -> state.lowercase(Locale("es", "ES"))
    }

    fun nextAttemptText(nextScheduleMs: Long, nowMs: Long): String? {
        if (nextScheduleMs <= 0L) return null
        val deltaMs = nextScheduleMs - nowMs
        return when {
            deltaMs <= 60_000L -> "próximo intento: en cuanto Android lo permita"
            deltaMs < 3_600_000L ->
                "próximo intento aprox.: en ${deltaMs / 60_000L} min"
            else -> "próximo intento aprox.: ${formatReliabilityTime(nextScheduleMs)}"
        }
    }
}

fun formatReliabilityTime(atMs: Long): String =
    SimpleDateFormat("dd/MM HH:mm:ss", Locale("es", "ES")).format(Date(atMs))

private fun String.cleanField(): String =
    replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim()

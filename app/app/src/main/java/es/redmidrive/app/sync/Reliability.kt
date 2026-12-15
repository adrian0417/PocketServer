package es.redmidrive.app.sync

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import es.redmidrive.app.i18n.I18n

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

    /** Etiqueta visible localizada (label ES queda para mensajes
     *  almacenados, que se traducen al mostrarlos). */
    val localizedLabel: String get() = I18n.t(when (this) {
        LAST_URL -> "relsync.method.last_url"
        MDNS -> "relsync.method.mdns"
        BROADCAST -> "relsync.method.broadcast"
        SCAN -> "relsync.method.scan"
    })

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
        // Localizado al mostrar: outcome almacenado puede ser un
        // mensaje conocido ES (sin candidatos/encontrado/timeout…)
        // y se traduce; datos (URL) quedan intactos.
        val candidateText = if (candidates == 1) {
            I18n.t("relsync.candidate.one")
        } else {
            I18n.t("relsync.candidate.other", I18n.current,
                I18n.formatNumber(candidates.toLong()))
        }
        return I18n.t(
            "relsync.attempt", I18n.current,
            method.localizedLabel,
            I18n.translateUiText(outcome),
            candidateText,
            I18n.formatNumber(failures.toLong()),
            I18n.formatDecimal(durationMs / 1000.0))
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
        val seconds = I18n.formatDecimal(durationMs / 1000.0)
        val head = if (found) {
            I18n.t(
                "relsync.discovery.found", I18n.current, whenText,
                method?.localizedLabel
                    ?: I18n.t("relsync.method.unknown"),
                url ?: I18n.t("relsync.url.unknown"), seconds)
        } else {
            I18n.t(
                "relsync.discovery.not_found", I18n.current,
                whenText, seconds)
        } + if (isTest) {
            I18n.t("relsync.discovery.test") + "."
        } else {
            "."
        }
        val detail = attempts.joinToString("\n") { "• ${it.summary()}" }
        // message almacenado: mensaje conocido ES -> EN al mostrar;
        // si no se conoce, se conserva tal cual (sin mezclar).
        return if (detail.isEmpty()) {
            "$head\n${I18n.translateUiText(message)}"
        } else {
            "$head\n$detail"
        }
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

    val localizedLabel: String get() = I18n.t(when (this) {
        MANUAL -> "relsync.trigger.manual"
        MANUAL_QUEUE -> "relsync.trigger.manual_queue"
        PERIODIC -> "relsync.trigger.periodic"
        MEDIA_CHANGE -> "relsync.trigger.media_change"
        BOOT -> "relsync.trigger.boot"
        UNKNOWN -> "relsync.trigger.unknown"
    })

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
        // result/summary almacenados son mensajes conocidos ES:
        // se traducen al mostrar, sin tocar nombres de archivo.
        "${formatReliabilityTime(atMs)} · ${trigger.localizedLabel} · " +
            "${I18n.translateUiText(result)}: " +
            I18n.translateUiText(summary)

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
        if (!snapshot.autoSync) add(I18n.t("relsync.blocker.auto"))
        if (!snapshot.hasCredential) {
            add(I18n.t("relsync.blocker.credential"))
        }
        if (!snapshot.hasPhotoPermission) {
            add(I18n.t("relsync.blocker.permission"))
        }
        if (!snapshot.unmeteredNetwork) {
            add(I18n.t("relsync.blocker.network"))
        }
        if (snapshot.batteryLow) add(I18n.t("relsync.blocker.battery"))
        if (!snapshot.ignoringBatteryOptimization) {
            add(I18n.t("relsync.blocker.optimization"))
        }
    }

    fun workStateLabel(state: String): String = when (state) {
        "ENQUEUED" -> I18n.t("relsync.work.enqueued")
        "RUNNING" -> I18n.t("relsync.work.running")
        "BLOCKED" -> I18n.t("relsync.work.blocked")
        "SUCCEEDED" -> I18n.t("relsync.work.succeeded")
        "FAILED" -> I18n.t("relsync.work.failed")
        "CANCELLED" -> I18n.t("relsync.work.cancelled")
        else -> state.lowercase(Locale.ROOT)
    }

    fun nextAttemptText(nextScheduleMs: Long, nowMs: Long): String? {
        if (nextScheduleMs <= 0L) return null
        val deltaMs = nextScheduleMs - nowMs
        return when {
            deltaMs <= 60_000L -> I18n.t("relsync.next.soon")
            deltaMs < 3_600_000L -> I18n.t(
                "relsync.next.minutes", I18n.current,
                I18n.formatNumber(deltaMs / 60_000L))
            else -> I18n.t(
                "relsync.next.at", I18n.current,
                formatReliabilityTime(nextScheduleMs))
        }
    }
}

fun formatReliabilityTime(atMs: Long): String =
    SimpleDateFormat("dd/MM HH:mm:ss", I18n.javaLocale())
        .format(Date(atMs))

private fun String.cleanField(): String =
    replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim()

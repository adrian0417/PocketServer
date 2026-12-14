package es.redmidrive.app.c2

import es.redmidrive.app.i18n.I18n

import kotlin.math.floor
import kotlin.math.round
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemeTokens

/**
 * Bloque C2 (v1.26.0): lógica pura reutilizable — lugares opt-in,
 * receta del editor, sync selectiva, invitados, importación CSV,
 * notificaciones por umbrales y accesibilidad. Sin Android: testeable
 * en JVM como el resto de lógicas del proyecto.
 */
object LocationLogic {
    /** Precisión reducida acordada: 3 decimales ≈ 111 m. */
    fun roundCoord(value: Double): Double = round(value * 1000) / 1000

    fun clusterKey(lat: Double, lon: Double, cell: Double = 0.05): String =
        "${floor(lat / cell).toInt()}:${floor(lon / cell).toInt()}"

    fun valid(lat: Double, lon: Double): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0)
}

data class EditRecipe(
    val cropLeft: Float = 0f, val cropTop: Float = 0f,
    val cropRight: Float = 1f, val cropBottom: Float = 1f,
    val rotateDegrees: Int = 0,
    val brightness: Float = 0f,      // -0.5..0.5
    val contrast: Float = 1f,        // 0.5..1.5
    val saturation: Float = 1f       // 0..2
) {
    fun validated(): EditRecipe = copy(
        cropLeft = cropLeft.coerceIn(0f, 0.9f),
        cropTop = cropTop.coerceIn(0f, 0.9f),
        cropRight = cropRight.coerceIn(0.1f, 1f),
        cropBottom = cropBottom.coerceIn(0.1f, 1f),
        rotateDegrees = ((rotateDegrees % 360) + 360) % 360 / 90 * 90,
        brightness = brightness.coerceIn(-0.5f, 0.5f),
        contrast = contrast.coerceIn(0.5f, 1.5f),
        saturation = saturation.coerceIn(0f, 2f)
    )

    fun toMap(): Map<String, Any?> {
        val r = validated()
        return mapOf(
            "version" to 1,
            "crop" to mapOf(
                "left" to r.cropLeft.toDouble(),
                "top" to r.cropTop.toDouble(),
                "right" to r.cropRight.toDouble(),
                "bottom" to r.cropBottom.toDouble()),
            "rotate_degrees" to r.rotateDegrees,
            "brightness" to r.brightness.toDouble(),
            "contrast" to r.contrast.toDouble(),
            "saturation" to r.saturation.toDouble())
    }

    val isIdentity: Boolean
        get() = validated() == EditRecipe()
}

object SelectiveSyncLogic {
    val QUOTAS = listOf(250L, 500L, 1024L, 2048L, 5120L)
        .map { it * 1024 * 1024 }

    /** Plan honesto: qué cabe en cuota y qué queda fuera, sin prometer. */
    fun plan(sizes: List<Long>, quotaBytes: Long): Pair<Int, Int> {
        var used = 0L
        var included = 0
        for (size in sizes) {
            val cost = minOf(size, 25L * 1024 * 1024)
            if (used + cost > quotaBytes) continue
            used += cost; included++
        }
        return included to (sizes.size - included)
    }
}

object GuestLogic {
    val PERMISSIONS = listOf("view" to "Ver", "upload" to "Ver y subir",
        "edit" to "Ver, subir y editar")
    fun label(permission: String): String =
        PERMISSIONS.firstOrNull { it.first == permission }?.second
            ?: permission
}

object ThemeImportLogic {
    const val MAX_CSV_BYTES = 256 * 1024
    const val MAX_ROWS = 2000

    data class Preview(
        val ok: Boolean,
        val summary: String,
        val diagnostics: List<String>,
        val usedFallback: Boolean
    )

    /**
     * Valida un CSV importado con el mismo parser/contraste Aurora:
     * preview antes de aplicar; si el contraste AA falla, el resolver
     * cae al fallback y se dice, nunca se aplica a ciegas.
     */
    fun preview(csv: String, palette: ThemePalette): Preview {
        if (csv.toByteArray(Charsets.UTF_8).size > MAX_CSV_BYTES) {
            return Preview(false, "CSV demasiado grande (máx. 256 KiB).",
                emptyList(), true)
        }
        if (csv.lines().size > MAX_ROWS) {
            return Preview(false, "CSV con demasiadas filas (máx. 2000).",
                emptyList(), true)
        }
        if (csv.contains("http://") || csv.contains("https://") ||
            csv.contains("=") && csv.lines().any {
                it.trimStart().startsWith("=") }) {
            // Sin URLs ni fórmulas: un tema son solo tokens de color.
            if (csv.contains("http")) return Preview(
                false, "El CSV contiene URLs; rechazado por seguridad.",
                emptyList(), true)
        }
        val doc = ThemeTokens.parse(csv)
        if (doc.rows.isEmpty()) {
            return Preview(false,
                "Sin filas válidas; se mantendría el tema actual.",
                doc.diagnostics.map { "Línea ${it.line}: ${it.reason}" },
                true)
        }
        val light = doc.resolve(palette, dark = false)
        val dark = doc.resolve(palette, dark = true)
        val diags = (doc.diagnostics + light.diagnostics +
            dark.diagnostics).distinct()
            .map { "Línea ${it.line}: ${it.reason}" }
        val fallback = light.usedFallback || dark.usedFallback
        return Preview(
            ok = true,
            summary = "${doc.rows.size} filas válidas para " +
                "${palette.label} (claro+oscuro)" +
                if (fallback) "; algún token cae al fallback seguro " +
                    "(contraste AA o token ausente)." else
                    "; contraste AA correcto.",
            diagnostics = diags, usedFallback = fallback)
    }
}

object NotificationLogic {
    data class Alert(val id: Int, val title: String, val text: String)

    /**
     * Solo notificaciones accionables, con umbrales conservadores y
     * anti-spam por estado (el llamante guarda la última clave vista).
     * Sin FCM/nube: se evalúa localmente al sincronizar/abrir.
     */
    fun evaluate(
        pendingUploads: Int,
        lastSyncMs: Long,
        nowMs: Long,
        serverFreeBytes: Long?,
        backupReady: Boolean,
        shareExpiringSoon: Boolean,
        enabled: Boolean,
        locale: String = I18n.current
    ): List<Alert> {
        if (!enabled) return emptyList()
        val out = mutableListOf<Alert>()
        if (pendingUploads > 0 && lastSyncMs > 0 &&
            nowMs - lastSyncMs > 24L * 3600 * 1000) {
            out += Alert(4101, I18n.t("notif.stuck_title", locale),
                I18n.t("notif.stuck_text", locale, pendingUploads))
        }
        if (serverFreeBytes != null &&
            serverFreeBytes < 1024L * 1024 * 1024) {
            out += Alert(4102, I18n.t("notif.space_title", locale),
                I18n.t("notif.space_text", locale))
        }
        if (backupReady) {
            out += Alert(4103, I18n.t("notif.backup_title", locale),
                I18n.t("notif.backup_text", locale))
        }
        if (shareExpiringSoon) {
            out += Alert(4104, I18n.t("notif.share_title", locale),
                I18n.t("notif.share_text", locale))
        }
        return out
    }

    fun key(alerts: List<Alert>): String =
        alerts.joinToString(",") { it.id.toString() }
}

object AccessibilityLogic {
    /** Objetivo táctil mínimo con fuente grande: nunca <48dp. */
    fun minTouchDp(fontScale: Float): Int =
        if (fontScale >= 1.3f) 56 else 48

    /** Apilar opciones en vez de comprimirlas con fuente grande. */
    fun stackOptions(widthDp: Int, fontScale: Float): Boolean =
        widthDp < 420 || fontScale >= 1.3f

    fun describe(enabled: Boolean, fontScale: Float,
                 locale: String = I18n.current): String =
        if (I18n.normalize(locale) == "en") {
            "Targets ≥${minTouchDp(fontScale)} dp, system font " +
                "respected (scale ${"%.2f".format(fontScale)}), " +
                "TalkBack descriptions on actions and AA contrast " +
                "verified in palettes" +
                if (enabled) " + high-contrast mode on." else "."
        } else {
            "Objetivos ≥${minTouchDp(fontScale)} dp, fuente del " +
                "sistema respetada (escala " +
                "${"%.2f".format(fontScale)}), descripciones " +
                "TalkBack en acciones y contraste AA verificado " +
                "en paletas" +
                if (enabled) " + modo contraste reforzado activo."
                else "."
        }
}

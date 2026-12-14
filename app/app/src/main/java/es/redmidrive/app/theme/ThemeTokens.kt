package es.redmidrive.app.theme

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import es.redmidrive.app.UiKit
import es.redmidrive.app.toMap

/**
 * Tokens de tema Aurora Material (v1.16.0): fuente única en
 * `assets/theme-tokens.csv`, versionado y validado.
 *
 * Tres ejes independientes: estilo (forma/densidad/tipografía), paleta
 * (colores semánticos) y modo (claro/oscuro, ver [ThemePreference]).
 * Las pantallas consumen tokens semánticos vía UiKit, nunca colores
 * literales, así añadir una paleta es añadir filas al CSV.
 *
 * Parser reutilizable y puro (sin Android): pensado para importar en el
 * futuro un CSV elegido por Adrian con la misma validación. Nunca lanza:
 * cada fila inválida se rechaza con diagnóstico (línea + motivo) y el
 * token cae al fallback seguro integrado. Si una combinación
 * paleta/modo no supera contraste WCAG AA en los pares de texto, se
 * descarta entera y se usa la paleta predeterminada de ese modo.
 */
enum class ThemeStyle(
    val storageValue: String,
    val label: String,
    val description: String
) {
    AURORA(
        "aurora",
        "Aurora Material",
        "Tarjetas suaves, radios amplios, primario marcado y " +
            "navegación en píldora."
    );

    companion object {
        fun decode(raw: String?): ThemeStyle =
            values().firstOrNull { it.storageValue == raw } ?: AURORA
    }
}

enum class ThemePalette(
    val storageValue: String,
    val label: String,
    val description: String
) {
    DEFAULT("default", "Predeterminada", "Azul profundo sobre neutros fríos."),
    OCEANO("oceano", "Océano", "Azul verdoso y cian, como agua clara."),
    BOSQUE("bosque", "Bosque", "Verde y salvia, tranquilo para fotos."),
    ATARDECER("atardecer", "Atardecer", "Coral cálido con fondo ciruela.");

    companion object {
        fun decode(raw: String?): ThemePalette =
            values().firstOrNull { it.storageValue == raw } ?: DEFAULT
    }
}

object ThemeTokens {

    const val CSV_VERSION = 1
    const val ASSET_NAME = "theme-tokens.csv"

    /** Fila rechazada: línea (1-based), motivo y texto original acotado. */
    data class RejectedRow(val line: Int, val reason: String, val raw: String)

    data class Row(
        val token: String,
        val style: String,
        val palette: String,
        val mode: String,
        val value: String,
        val line: Int
    )

    /** Tema ya resuelto para una paleta/modo, listo para la UI. */
    data class ResolvedTheme(
        val palette: ThemePalette,
        val dark: Boolean,
        val colors: Map<String, Int>,
        val dims: Map<String, Float>,
        /** True si algún token vino del fallback o se descartó la paleta. */
        val usedFallback: Boolean,
        val diagnostics: List<RejectedRow>
    ) {
        fun color(name: String): Int =
            colors[name] ?: builtinColors(dark)[name] ?: 0xFF000000.toInt()

        fun dim(name: String): Float =
            dims[name] ?: BUILTIN_DIMS[name] ?: 0f
    }

    data class ThemeDocument(
        val version: Int,
        val rows: List<Row>,
        val diagnostics: List<RejectedRow>
    ) {
        /**
         * Resuelve paleta/modo con precedencia: fila exacta >
         * paleta+comodín > comodín+modo > comodín+comodín > fallback.
         * Contraste AA obligatorio en pares de texto; si falla, la
         * combinación se descarta (diagnóstico) y se usa la paleta
         * predeterminada del mismo modo, y si también falla, el
         * fallback integrado (verificado por tests).
         */
        fun resolve(palette: ThemePalette, dark: Boolean): ResolvedTheme {
            val mode = if (dark) "dark" else "light"
            val colors = mutableMapOf<String, Int>()
            val dims = mutableMapOf<String, Float>()
            var fallback = false
            for (token in COLOR_TOKENS) {
                val raw = lookup("color.$token", palette, mode)
                val parsed = raw?.let { parseHex(it) }
                if (parsed == null) {
                    fallback = true
                    colors[token] = builtinColors(dark).getValue(token)
                } else {
                    colors[token] = parsed
                }
            }
            for (token in DIM_SPECS.keys) {
                val raw = lookup(token, palette, mode)
                val parsed = raw?.let { parseDim(token, it) }
                if (parsed == null) {
                    fallback = true
                    dims[token] = BUILTIN_DIMS.getValue(token)
                } else {
                    dims[token] = parsed
                }
            }
            val failures = contrastFailures(colors)
            if (failures.isEmpty()) {
                return ResolvedTheme(
                    palette, dark, colors, dims, fallback, diagnostics
                )
            }
            val note = RejectedRow(
                0,
                "Contraste AA insuficiente en ${palette.storageValue}/$mode " +
                    "(${failures.joinToString(", ")}); se usa el fallback.",
                ""
            )
            if (palette != ThemePalette.DEFAULT) {
                val base = resolve(ThemePalette.DEFAULT, dark)
                return base.copy(
                    palette = palette,
                    usedFallback = true,
                    diagnostics = base.diagnostics + note
                )
            }
            return ResolvedTheme(
                palette, dark, builtinColors(dark), BUILTIN_DIMS.toMap(),
                usedFallback = true, diagnostics = diagnostics + note
            )
        }

        private fun lookup(
            token: String, palette: ThemePalette, mode: String
        ): String? {
            var best: Row? = null
            var bestScore = -1
            for (row in rows) {
                if (row.token != token) continue
                if (row.palette != "*" &&
                    row.palette != palette.storageValue
                ) continue
                if (row.mode != "*" && row.mode != mode) continue
                val score = (if (row.palette != "*") 2 else 0) +
                    (if (row.mode != "*") 1 else 0)
                // A igual especificidad gana la última fila (override).
                if (score >= bestScore) {
                    best = row
                    bestScore = score
                }
            }
            return best?.value
        }

        /**
         * CSV efectivo de una paleta (claro+oscuro+dimensiones), en el
         * mismo formato versionado: reimportable tal cual cuando exista
         * la importación. Exporta valores ya validados/resueltos.
         */
        fun exportCsv(palette: ThemePalette): String {
            val out = StringBuilder()
            out.append("# NestStore - tema exportado\n")
            out.append("# neststore-theme-tokens;version=$CSV_VERSION\n")
            out.append("# estilo=aurora paleta=${palette.storageValue}\n")
            out.append("token,style,palette,mode,value\n")
            val light = resolve(palette, dark = false)
            for ((token, value) in light.dims) {
                val unit = DIM_SPECS.getValue(token).unit
                out.append("$token,aurora,*,*,${formatDim(value)}$unit\n")
            }
            for (dark in listOf(false, true)) {
                val resolved = resolve(palette, dark)
                val mode = if (dark) "dark" else "light"
                for (token in COLOR_TOKENS) {
                    out.append(
                        "color.$token,aurora,${palette.storageValue},$mode," +
                            "${formatHex(resolved.color(token))}\n"
                    )
                }
            }
            return out.toString()
        }
    }

    // ---- Especificación de tokens conocidos ----

    val COLOR_TOKENS = listOf(
        "background", "surface", "surfaceVariant", "onBackground",
        "onSurface", "muted", "outline", "primary", "primaryText",
        "onPrimary", "primaryContainer", "onPrimaryContainer", "success",
        "successContainer", "warning", "warningContainer", "danger",
        "onDanger", "dangerContainer", "overlay", "onOverlay", "favorite",
        "mediaBackground", "onMedia", "mediaSurface"
    )

    data class DimSpec(val unit: String, val min: Float, val max: Float)

    /** Rangos seguros: ni radios absurdos ni texto ilegible ni toques <40dp. */
    val DIM_SPECS: Map<String, DimSpec> = linkedMapOf(
        "radius.card" to DimSpec("dp", 0f, 48f),
        "radius.control" to DimSpec("dp", 0f, 48f),
        "radius.chip" to DimSpec("dp", 0f, 999f),
        "radius.navPill" to DimSpec("dp", 0f, 999f),
        "radius.thumbnail" to DimSpec("dp", 0f, 48f),
        "space.screen" to DimSpec("dp", 0f, 64f),
        "space.card" to DimSpec("dp", 0f, 64f),
        "space.gap" to DimSpec("dp", 0f, 48f),
        "space.section" to DimSpec("dp", 0f, 64f),
        "space.touch" to DimSpec("dp", 40f, 72f),
        "type.title" to DimSpec("sp", 16f, 40f),
        "type.header" to DimSpec("sp", 14f, 32f),
        "type.section" to DimSpec("sp", 12f, 24f),
        "type.body" to DimSpec("sp", 12f, 22f),
        "type.small" to DimSpec("sp", 10f, 18f),
        "type.nav" to DimSpec("sp", 9f, 16f),
        "elevation.card" to DimSpec("dp", 0f, 16f),
        "elevation.nav" to DimSpec("dp", 0f, 16f),
        "elevation.strip" to DimSpec("dp", 0f, 16f)
    )

    /** Pares texto/fondo que deben superar WCAG AA (4.5:1). */
    val CONTRAST_PAIRS = listOf(
        "onBackground" to "background",
        "onSurface" to "surface",
        "muted" to "surface",
        "muted" to "background",
        "primaryText" to "surface",
        "onPrimary" to "primary",
        "onPrimaryContainer" to "primaryContainer",
        "success" to "successContainer",
        "warning" to "warningContainer",
        "danger" to "dangerContainer",
        "onDanger" to "danger",
        "onOverlay" to "overlay",
        "onMedia" to "mediaBackground"
    )

    const val MIN_CONTRAST = 4.5

    // ---- Fallback integrado (paleta predeterminada Aurora) ----

    val BUILTIN_DIMS: Map<String, Float> = linkedMapOf(
        "radius.card" to 20f, "radius.control" to 14f,
        "radius.chip" to 999f, "radius.navPill" to 999f,
        "radius.thumbnail" to 16f, "space.screen" to 16f,
        "space.card" to 16f, "space.gap" to 8f, "space.section" to 20f,
        "space.touch" to 48f, "type.title" to 26f, "type.header" to 20f,
        "type.section" to 16f, "type.body" to 15f, "type.small" to 13f,
        "type.nav" to 11f, "elevation.card" to 1f, "elevation.nav" to 4f,
        "elevation.strip" to 3f
    )

    fun builtinColors(dark: Boolean): Map<String, Int> {
        val hex = if (!dark) {
            mapOf(
                "background" to "#F4F7F9", "surface" to "#FFFFFF",
                "surfaceVariant" to "#E8EEF2", "onBackground" to "#14212B",
                "onSurface" to "#14212B", "muted" to "#46596A",
                "outline" to "#C3D0DA", "primary" to "#0B5FA5",
                "primaryText" to "#0B5FA5", "onPrimary" to "#FFFFFF",
                "primaryContainer" to "#D7EBFA",
                "onPrimaryContainer" to "#083B63", "success" to "#146C2E",
                "successContainer" to "#DDF0E2", "warning" to "#7A4D00",
                "warningContainer" to "#FFF0CC", "danger" to "#B3261E",
                "onDanger" to "#FFFFFF", "dangerContainer" to "#F9DEDC"
            )
        } else {
            mapOf(
                "background" to "#0D141B", "surface" to "#17222C",
                "surfaceVariant" to "#22303D", "onBackground" to "#EAF2F7",
                "onSurface" to "#EAF2F7", "muted" to "#AFC3D1",
                "outline" to "#3A4C5C", "primary" to "#1F6FAE",
                "primaryText" to "#7FC4F0", "onPrimary" to "#FFFFFF",
                "primaryContainer" to "#173F5E",
                "onPrimaryContainer" to "#D7EBFA", "success" to "#7FD69A",
                "successContainer" to "#173D24", "warning" to "#FFCE7A",
                "warningContainer" to "#4A3603", "danger" to "#F2B8B5",
                "onDanger" to "#601410", "dangerContainer" to "#4A1D1A"
            )
        }
        val common = mapOf(
            "overlay" to "#CC101418", "onOverlay" to "#FFFFFF",
            "favorite" to "#FFC53D", "mediaBackground" to "#000000",
            "onMedia" to "#FFFFFF", "mediaSurface" to "#111111"
        )
        return (hex + common).mapValues { parseHex(it.value)!! }
    }

    /** Documento vacío: todo resuelve al fallback integrado. */
    fun builtinDocument(): ThemeDocument =
        ThemeDocument(CSV_VERSION, emptyList(), emptyList())

    // ---- Parser validador ----

    /**
     * Parsea sin lanzar nunca. Comentarios con `#`, cabecera obligatoria
     * `token,style,palette,mode,value`, versión en comentario
     * `neststore-theme-tokens;version=N` (también se acepta el
     * legacy `redmi-drive-theme-tokens`; sin versión se asume 1;
     * versión futura se rechaza entera por seguridad).
     */
    fun parse(csv: String): ThemeDocument {
        val diagnostics = mutableListOf<RejectedRow>()
        val rows = mutableListOf<Row>()
        var version = CSV_VERSION
        var headerSeen = false
        val lines = csv.removePrefix("\uFEFF").lines()
        for ((index, rawLine) in lines.withIndex()) {
            val lineNo = index + 1
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                val match = Regex("""version\s*=\s*(\d+)""")
                    .find(line)
                if ((line.contains("neststore-theme-tokens") ||
                        line.contains("redmi-drive-theme-tokens")) &&
                    match != null
                ) {
                    version = match.groupValues[1].toIntOrNull()
                        ?: CSV_VERSION
                }
                continue
            }
            if (!headerSeen) {
                val fields = line.split(',').map { it.trim().lowercase() }
                if (fields == listOf(
                        "token", "style", "palette", "mode", "value"
                    )
                ) {
                    headerSeen = true
                } else {
                    diagnostics += RejectedRow(
                        lineNo,
                        "Cabecera no reconocida; se esperaba " +
                            "token,style,palette,mode,value.",
                        line.take(120)
                    )
                    return ThemeDocument(version, emptyList(), diagnostics)
                }
                continue
            }
            val fields = line.split(',').map { it.trim() }
            fun reject(reason: String) {
                diagnostics += RejectedRow(lineNo, reason, line.take(120))
            }
            if (fields.size != 5) {
                reject("Se esperaban 5 columnas y hay ${fields.size}.")
                continue
            }
            val (token, style, palette, mode, value) = fields
            val isColor = token.startsWith("color.") &&
                token.removePrefix("color.") in COLOR_TOKENS
            val isDim = token in DIM_SPECS
            when {
                !isColor && !isDim ->
                    reject("Token desconocido: $token.")
                style != "*" && ThemeStyle.values()
                    .none { it.storageValue == style } ->
                    reject("Estilo desconocido: $style.")
                palette != "*" && ThemePalette.values()
                    .none { it.storageValue == palette } ->
                    reject("Paleta desconocida: $palette.")
                mode !in listOf("light", "dark", "*") ->
                    reject("Modo desconocido: $mode.")
                isColor && parseHex(value) == null ->
                    reject("Color no válido (se espera #RRGGBB): $value.")
                isDim && parseDim(token, value) == null -> {
                    val spec = DIM_SPECS.getValue(token)
                    reject(
                        "Dimensión fuera de rango o unidad incorrecta: " +
                            "$value (permitido ${formatDim(spec.min)}–" +
                            "${formatDim(spec.max)}${spec.unit})."
                    )
                }
                else -> rows += Row(token, style, palette, mode, value, lineNo)
            }
        }
        if (!headerSeen) {
            diagnostics += RejectedRow(
                0, "Falta la cabecera del CSV; se usa el fallback.", ""
            )
            return ThemeDocument(version, emptyList(), diagnostics)
        }
        if (version > CSV_VERSION) {
            diagnostics += RejectedRow(
                0,
                "Versión de CSV $version no soportada " +
                    "(máxima $CSV_VERSION); se usa el fallback.",
                ""
            )
            return ThemeDocument(version, emptyList(), diagnostics)
        }
        return ThemeDocument(version, rows, diagnostics)
    }

    // ---- Valores ----

    /** #RRGGBB o #AARRGGBB → ARGB; null si no es hex válido. */
    fun parseHex(value: String): Int? {
        val hex = value.trim()
        if (!hex.startsWith("#")) return null
        val digits = hex.drop(1)
        if (digits.length != 6 && digits.length != 8) return null
        if (digits.any { it !in '0'..'9' && it !in 'a'..'f' &&
                it !in 'A'..'F' }
        ) return null
        val parsed = digits.toLongOrNull(16) ?: return null
        return if (digits.length == 6) {
            (0xFF000000L or parsed).toInt()
        } else {
            parsed.toInt()
        }
    }

    fun formatHex(color: Int): String {
        val alpha = (color ushr 24) and 0xFF
        return if (alpha == 0xFF) {
            "#%06X".format(color and 0xFFFFFF)
        } else {
            "#%08X".format(color)
        }
    }

    /** Dimensión con unidad obligatoria y dentro del rango del token. */
    fun parseDim(token: String, value: String): Float? {
        val spec = DIM_SPECS[token] ?: return null
        val text = value.trim().lowercase()
        if (!text.endsWith(spec.unit)) return null
        val number = text.removeSuffix(spec.unit).toFloatOrNull()
            ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        return number.takeIf { it in spec.min..spec.max }
    }

    fun formatDim(value: Float): String =
        if (value == value.toInt().toFloat()) value.toInt().toString()
        else value.toString()

    // ---- Contraste WCAG ----

    /**
     * Relación de contraste entre dos colores ARGB. Si el fondo es
     * translúcido (overlay sobre foto) se compone sobre blanco y negro
     * y se toma el peor caso: el texto debe leerse sobre cualquier foto.
     */
    fun contrastRatio(foreground: Int, background: Int): Double {
        val alpha = ((background ushr 24) and 0xFF) / 255.0
        if (alpha >= 1.0) return opaqueContrast(foreground, background)
        fun composite(base: Int): Int {
            fun channel(shift: Int): Int {
                val fg = (background shr shift) and 0xFF
                val bg = (base shr shift) and 0xFF
                return (fg * alpha + bg * (1 - alpha)).toInt()
            }
            return (0xFF shl 24) or (channel(16) shl 16) or
                (channel(8) shl 8) or channel(0)
        }
        return min(
            opaqueContrast(foreground, composite(0xFFFFFFFF.toInt())),
            opaqueContrast(foreground, composite(0xFF000000.toInt()))
        )
    }

    private fun opaqueContrast(foreground: Int, background: Int): Double {
        fun luminance(color: Int): Double {
            fun channel(value: Int): Double {
                val srgb = value / 255.0
                return if (srgb <= 0.03928) srgb / 12.92
                else ((srgb + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel((color shr 16) and 0xFF) +
                0.7152 * channel((color shr 8) and 0xFF) +
                0.0722 * channel(color and 0xFF)
        }
        val first = luminance(foreground)
        val second = luminance(background)
        return (max(first, second) + 0.05) / (min(first, second) + 0.05)
    }

    /** Pares que no superan AA, como «texto/fondo=3.2». */
    fun contrastFailures(colors: Map<String, Int>): List<String> =
        CONTRAST_PAIRS.mapNotNull { (fg, bg) ->
            val f = colors[fg] ?: return@mapNotNull "$fg/$bg=sin valor"
            val b = colors[bg] ?: return@mapNotNull "$fg/$bg=sin valor"
            val ratio = contrastRatio(f, b)
            if (ratio >= MIN_CONTRAST) null
            else "$fg/$bg=${"%.2f".format(ratio)}"
        }
}

package es.redmidrive.app

import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

/**
 * Filtrado de subida controlada: reglas puras y testeables, sin Android.
 *
 * Adrian elige qué carpetas locales y qué formatos entran en la subida
 * automática (nuevos e históricos). Precedencia: una exclusión de carpeta
 * o de formato más específica gana; a igual ruta gana la exclusión. Cambiar los filtros no
 * marca nada como subido ni borra del servidor lo ya subido: solo decide
 * qué candidatos se procesan en cada escaneo.
 *
 * Defaults = comportamiento anterior a v1.11.0: todas las carpetas,
 * imágenes y vídeos permitidos por formato (los vídeos siguen gobernados
 * por su interruptor), audio/documentos/comprimidos/otros desactivados y
 * ningún histórico activado por defecto.
 */
enum class FolderMode(val label: String) {
    ALL_EXCEPT("Todas excepto las excluidas"),
    ONLY_SELECTED("Solo las carpetas elegidas")
}

enum class FormatCategory(val label: String) {
    IMAGE("Imágenes"),
    VIDEO("Vídeos"),
    AUDIO("Audio"),
    DOCUMENT("Documentos"),
    ARCHIVE("Comprimidos"),
    OTHER("Otros")
}

data class UploadFilterConfig(
    val folderMode: FolderMode = FolderMode.ALL_EXCEPT,
    /** Carpetas incluidas (modo ONLY_SELECTED), rutas normalizadas. */
    val includedFolders: Set<String> = emptySet(),
    /** Carpetas excluidas (ganan siempre), rutas normalizadas. */
    val excludedFolders: Set<String> = emptySet(),
    /** Extensiones excluidas (ganan siempre), normalizadas sin punto. */
    val excludedFormats: Set<String> = emptySet(),
    /** Categorías desactivadas por completo. */
    val disabledCategories: Set<FormatCategory> = setOf(
        FormatCategory.AUDIO, FormatCategory.DOCUMENT,
        FormatCategory.ARCHIVE, FormatCategory.OTHER
    )
) {
    fun categoryEnabled(category: FormatCategory): Boolean =
        category !in disabledCategories

    fun withCategory(category: FormatCategory, enabled: Boolean): UploadFilterConfig =
        copy(
            disabledCategories = if (enabled) {
                disabledCategories - category
            } else {
                disabledCategories + category
            }
        )

    fun withFormatAllowed(extension: String, allowed: Boolean): UploadFilterConfig {
        val ext = UploadFilterLogic.normalizeExtension(extension)
        if (ext.isEmpty()) return this
        return copy(
            excludedFormats = if (allowed) excludedFormats - ext
            else excludedFormats + ext
        )
    }

    /** Resumen corto para Sincronización/Ajustes. */
    fun summary(): String {
        val folders = when (folderMode) {
            FolderMode.ALL_EXCEPT ->
                if (excludedFolders.isEmpty()) "todas las carpetas"
                else "todas salvo ${excludedFolders.size} carpeta(s)"
            FolderMode.ONLY_SELECTED ->
                if (includedFolders.isEmpty()) "ninguna carpeta elegida"
                else "${includedFolders.size} carpeta(s) elegida(s)"
        }
        val categories = FormatCategory.entries
            .filter { categoryEnabled(it) }
            .joinToString(", ") { it.label.lowercase() }
        val formats = if (excludedFormats.isEmpty()) {
            "sin formatos excluidos"
        } else {
            "excluidos: ${excludedFormats.sorted().joinToString(", ") { it.uppercase() }}"
        }
        return "Carpetas: $folders. Categorías: $categories. Formatos: $formats."
    }

    /** Codificación persistente versionada; tolerante a datos corruptos. */
    fun encode(): String {
        fun enc(values: Collection<String>): String =
            values.sorted().joinToString(",") {
                // La raíz ("") necesita centinela: si no, un conjunto con
                // solo la raíz se codificaría igual que el conjunto vacío.
                URLEncoder.encode(
                    if (it.isEmpty()) ROOT_SENTINEL else it, "UTF-8"
                )
            }
        return listOf(
            "v1",
            folderMode.name,
            enc(includedFolders.map(UploadFilterLogic::normalizeFolder).toSet()),
            enc(excludedFolders.map(UploadFilterLogic::normalizeFolder).toSet()),
            enc(excludedFormats),
            enc(disabledCategories.map { it.name })
        ).joinToString("|")
    }

    companion object {
        private const val ROOT_SENTINEL = "\u0000root"
        val DEFAULT = UploadFilterConfig()

        fun decode(raw: String?): UploadFilterConfig {
            if (raw.isNullOrBlank()) return DEFAULT
            val parts = raw.split("|")
            if (parts.size != 6 || parts[0] != "v1") return DEFAULT
            fun dec(value: String): Set<String> =
                if (value.isEmpty()) emptySet() else value.split(",")
                    .mapNotNull {
                        runCatching { URLDecoder.decode(it, "UTF-8") }
                            .getOrNull()?.takeIf { v -> v.isNotEmpty() }
                    }.toSet()
            val mode = FolderMode.entries.firstOrNull { it.name == parts[1] }
                ?: FolderMode.ALL_EXCEPT
            return UploadFilterConfig(
                folderMode = mode,
                includedFolders = dec(parts[2])
                    .map(UploadFilterLogic::normalizeFolder).toSet(),
                excludedFolders = dec(parts[3])
                    .map(UploadFilterLogic::normalizeFolder).toSet(),
                excludedFormats = dec(parts[4])
                    .map(UploadFilterLogic::normalizeExtension)
                    .filter { it.isNotEmpty() }.toSet(),
                disabledCategories = dec(parts[5]).mapNotNull { name ->
                    FormatCategory.entries.firstOrNull { it.name == name }
                }.toSet()
            )
        }
    }
}

enum class FilterBlock { NONE, FOLDER, FORMAT, CATEGORY }

data class FilterDecision(
    val block: FilterBlock,
    val category: FormatCategory,
    val extension: String,
    val reason: String
) {
    val allowed: Boolean get() = block == FilterBlock.NONE
}

object UploadFilterLogic {

    /** Formatos conocidos por categoría para la UI (orden estable). */
    val KNOWN_FORMATS: Map<FormatCategory, List<String>> = linkedMapOf(
        FormatCategory.IMAGE to listOf(
            "jpg", "png", "heic", "webp", "gif", "bmp", "tiff", "avif", "dng"
        ),
        FormatCategory.VIDEO to listOf(
            "mp4", "mov", "mkv", "avi", "webm", "3gp", "m4v"
        ),
        FormatCategory.AUDIO to listOf(
            "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav"
        ),
        FormatCategory.DOCUMENT to listOf(
            "pdf", "doc", "docx", "odt", "rtf", "txt", "md",
            "xls", "xlsx", "ods", "csv", "ppt", "pptx", "odp"
        ),
        FormatCategory.ARCHIVE to listOf(
            "zip", "rar", "7z", "tar", "gz", "xz", "bz2"
        ),
        FormatCategory.OTHER to emptyList()
    )

    private val EXT_CATEGORY: Map<String, FormatCategory> =
        KNOWN_FORMATS.entries.flatMap { (category, exts) ->
            exts.map { it to category }
        }.toMap()

    /**
     * Ruta relativa normalizada: NFC, separadores /, sin bordes y
     * minúsculas. La raíz es "" y es una carpeta exacta, no un comodín:
     * seleccionarla no selecciona todo el teléfono.
     */
    fun normalizeFolder(path: String?): String {
        if (path.isNullOrBlank() || path == "\u0000root") return ""
        return Normalizer.normalize(path, Normalizer.Form.NFC)
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
            .lowercase(Locale.ROOT)
    }

    /** ¿[folder] es [ancestor] o cuelga de él? Ambos normalizados. */
    fun isWithin(folder: String, ancestor: String): Boolean {
        val f = normalizeFolder(folder)
        val a = normalizeFolder(ancestor)
        if (a.isEmpty()) return f.isEmpty()
        return f == a || f.startsWith("$a/")
    }

    /**
     * Estado efectivo de una carpeta: gana la regla guardada más
     * específica (la más larga) que la cubre; a igual ruta, la exclusión
     * gana por seguridad ante configs heredadas. Sin regla que la cubra,
     * manda el modo. Así una excepción de subcarpeta convive con la regla
     * de su padre sin reescribir a las hermanas.
     */
    fun folderAllowed(config: UploadFilterConfig, folder: String?): Boolean {
        val normalized = normalizeFolder(folder)
        val included = config.includedFolders
            .map(::normalizeFolder).filter { isWithin(normalized, it) }
            .maxOfOrNull { it.length }
        val excluded = config.excludedFolders
            .map(::normalizeFolder).filter { isWithin(normalized, it) }
            .maxOfOrNull { it.length }
        return when {
            excluded != null && (included == null || excluded >= included) -> false
            included != null -> true
            else -> config.folderMode == FolderMode.ALL_EXCEPT
        }
    }

    /** ¿Hay reglas propias de subcarpetas bajo [folder]? (estado parcial) */
    fun hasDescendantRules(
        config: UploadFilterConfig,
        folder: String
    ): Boolean {
        val target = normalizeFolder(folder)
        return (config.includedFolders + config.excludedFolders)
            .map(::normalizeFolder)
            .any { it != target && isWithin(it, target) }
    }

    /**
     * Marca/desmarca SOLO la carpeta exacta. Nunca toca reglas de
     * padres, hijos ni hermanas, y no depende del catálogo conocido:
     * la versión anterior reescribía la regla del padre en reglas de
     * las hermanas detectadas en ese escaneo, así que un escaneo
     * parcial (permiso, colección omitida, carpeta vacía) deseleccionaba
     * carpetas activas que no aparecían en él. Si el estado heredado ya
     * es el pedido, la regla exacta sobra y se retira; si no, se guarda
     * una excepción exacta que gana por ser la más específica.
     * [knownFolders] se conserva en la firma por compatibilidad y ya
     * no influye: el escaneo aporta metadatos, nunca poda reglas.
     */
    fun toggleFolder(
        config: UploadFilterConfig,
        folder: String,
        allowed: Boolean,
        knownFolders: Collection<String> = emptyList()
    ): UploadFilterConfig {
        val target = normalizeFolder(folder)
        val withoutExact = config.copy(
            includedFolders = config.includedFolders
                .map(::normalizeFolder).filterNot { it == target }.toSet(),
            excludedFolders = config.excludedFolders
                .map(::normalizeFolder).filterNot { it == target }.toSet()
        )
        return when {
            folderAllowed(withoutExact, target) == allowed -> withoutExact
            allowed -> withoutExact.copy(
                includedFolders = withoutExact.includedFolders + target
            )
            else -> withoutExact.copy(
                excludedFolders = withoutExact.excludedFolders + target
            )
        }
    }

    /** Deja solo las raíces mínimas (sin descendientes redundantes). */
    fun minimalRoots(folders: Collection<String>): Set<String> {
        val normalized = folders.map(::normalizeFolder).toSet()
        return normalized.filter { candidate ->
            normalized.none { other ->
                other != candidate && isWithin(candidate, other)
            }
        }.toSet()
    }

    /**
     * Cambia el modo sin podar ni colapsar reglas: se conservan todas
     * las reglas guardadas tal cual y se materializa el estado efectivo
     * de cada carpeta conocida como regla exacta, para que el nuevo
     * defecto del modo no resucite ni apague nada de lo conocido y lo
     * no detectado siga guardado. Colapsar a raíces mínimas perdía las
     * reglas exactas de las hijas y un toggle posterior del padre las
     * deseleccionaba.
     */
    fun convertMode(
        config: UploadFilterConfig,
        newMode: FolderMode,
        knownFolders: Collection<String>
    ): UploadFilterConfig {
        if (config.folderMode == newMode) return config
        val known = knownFolders.map(::normalizeFolder).toSet()
        val allowed = known.filter { folderAllowed(config, it) }.toSet()
        val blocked = known.filterNot { folderAllowed(config, it) }.toSet()
        return config.copy(
            folderMode = newMode,
            includedFolders = config.includedFolders
                .map(::normalizeFolder).toSet() + allowed,
            excludedFolders = config.excludedFolders
                .map(::normalizeFolder).toSet() + blocked
        )
    }

    /**
     * Diagnóstico copiable sin secretos: modo, reglas guardadas,
     * detectadas y última acción/guardado. Para que Adrian pueda
     * enviarlo si un toggle vuelve a moverse solo.
     */
    fun diagnosticText(
        config: UploadFilterConfig,
        detectedFolders: Collection<String>,
        lastAction: String
    ): String {
        fun list(values: Collection<String>): String =
            values.map(::normalizeFolder).sorted()
                .joinToString(", ") { it.ifEmpty { "(raíz)" } }
                .ifEmpty { "(ninguna)" }
        val detected = detectedFolders.map(::normalizeFolder).toSet()
        val saved = (config.includedFolders + config.excludedFolders)
            .map(::normalizeFolder).toSet()
        return buildString {
            appendLine("Diagnóstico de filtros de subida")
            appendLine("Modo: ${config.folderMode.name}")
            appendLine("Incluidas guardadas: ${list(config.includedFolders)}")
            appendLine("Excluidas guardadas: ${list(config.excludedFolders)}")
            appendLine(
                "Formatos excluidos: " +
                    config.excludedFormats.sorted().joinToString(", ")
                        .ifEmpty { "(ninguno)" }
            )
            appendLine(
                "Categorías desactivadas: " +
                    config.disabledCategories.joinToString(", ") { it.name }
                        .ifEmpty { "(ninguna)" }
            )
            appendLine("Carpetas detectadas (${detected.size}): ${list(detected)}")
            appendLine(
                "Reglas no detectadas ahora: ${list(saved - detected)}"
            )
            append("Última acción: $lastAction")
        }
    }

    /**
     * Filas para la UI: carpetas detectadas + reglas guardadas que este
     * escaneo no devuelve. Las guardadas se muestran como no detectadas
     * en vez de desaparecer (y parecer desactivadas); su interruptor
     * sigue reflejando la regla persistida y se puede cambiar.
     */
    fun mergeSavedFolders(
        stats: List<LocalFolderStat>,
        config: UploadFilterConfig
    ): List<LocalFolderStat> {
        val detected = stats.map { normalizeFolder(it.path) }.toSet()
        val saved = (config.includedFolders + config.excludedFolders)
            .map(::normalizeFolder).toSet()
        val missing = (saved - detected).sorted().map { path ->
            LocalFolderStat(
                path = path,
                count = 0,
                bytes = 0L,
                kinds = setOf("guardada; no detectada ahora"),
                detected = false
            )
        }
        return stats + missing
    }

    /** Extensión normalizada: sin punto, minúsculas, alias unificados. */
    fun normalizeExtension(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val ext = raw.trim().removePrefix(".").lowercase()
            .takeIf { it.length in 1..10 && it.all { c -> c.isLetterOrDigit() } }
            ?: return ""
        return when (ext) {
            "jpeg" -> "jpg"
            "tif" -> "tiff"
            "heif" -> "heic"
            "mpeg" -> "mpg"
            else -> ext
        }
    }

    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return ""
        return normalizeExtension(name.substring(dot + 1))
    }

    /**
     * Categoría por MIME primero (MediaStore lo conoce) y extensión como
     * respaldo cuando el MIME es genérico (SAF da octet-stream a veces).
     */
    fun categoryOf(name: String, mime: String?): FormatCategory {
        val type = mime?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        val ext = extensionOf(name)
        return when {
            type.startsWith("image/") -> FormatCategory.IMAGE
            type.startsWith("video/") -> FormatCategory.VIDEO
            type.startsWith("audio/") -> FormatCategory.AUDIO
            type == "application/pdf" -> FormatCategory.DOCUMENT
            type in ARCHIVE_MIME -> FormatCategory.ARCHIVE
            type.startsWith("text/") -> FormatCategory.DOCUMENT
            type.contains("wordprocessing") || type.contains("spreadsheet") ||
                type.contains("presentation") || type == "application/msword" ||
                type == "application/rtf" -> FormatCategory.DOCUMENT
            else -> EXT_CATEGORY[ext] ?: FormatCategory.OTHER
        }
    }

    /** Formato efectivo: extensión, o subtipo MIME si no hay extensión. */
    fun formatOf(name: String, mime: String?): String {
        val ext = extensionOf(name)
        if (ext.isNotEmpty()) return ext
        val subtype = mime?.lowercase()?.substringAfter('/', "")
            ?.substringBefore(';')?.trim().orEmpty()
        return normalizeExtension(subtype)
    }

    fun decide(
        config: UploadFilterConfig,
        name: String,
        mime: String?,
        folder: String?
    ): FilterDecision {
        val category = categoryOf(name, mime)
        val format = formatOf(name, mime)
        // Orden de precedencia: carpeta > formato > categoría. La carpeta
        // se comprueba primero para que el diagnóstico atribuya bien.
        if (folder != null && !folderAllowed(config, folder)) {
            return FilterDecision(
                FilterBlock.FOLDER, category, format,
                "carpeta no seleccionada"
            )
        }
        if (format.isNotEmpty() && format in config.excludedFormats) {
            return FilterDecision(
                FilterBlock.FORMAT, category, format,
                "formato ${format.uppercase()} excluido"
            )
        }
        if (!config.categoryEnabled(category)) {
            return FilterDecision(
                FilterBlock.CATEGORY, category, format,
                "categoría ${category.label} desactivada"
            )
        }
        return FilterDecision(FilterBlock.NONE, category, format, "permitido")
    }

    private val ARCHIVE_MIME = setOf(
        "application/zip", "application/x-rar-compressed",
        "application/x-7z-compressed", "application/x-tar",
        "application/gzip", "application/x-gzip", "application/x-bzip2",
        "application/x-xz"
    )
}

/** Candidato mínimo para previsualizar sin acoplar a Android/MediaStore. */
data class FilterCandidate(
    val name: String,
    val mime: String,
    val folder: String,
    val size: Long,
    val alreadyUploaded: Boolean,
    /** IMAGE/VIDEO/AUDIO/FILE (StateDb.MediaKind.name) o "". */
    val kind: String = "",
    /** DONE local cuyo hash ya no está vivo en el servidor. */
    val purgedOnServer: Boolean = false
)

data class BreakdownRow(val key: String, val count: Int, val bytes: Long)

data class FilterPreview(
    val scanned: Int,
    val pendingCount: Int,
    val pendingBytes: Long,
    val alreadyCount: Int,
    val alreadyBytes: Long,
    val omittedFolder: Int,
    val omittedFormat: Int,
    val omittedCategory: Int,
    val byFolder: List<BreakdownRow>,
    val byFormat: List<BreakdownRow>,
    /** Tipos con pendientes reales (para activar solo esos). */
    val pendingKinds: Set<String> = emptySet(),
    /** ¿Se cruzó con los hashes vivos del servidor? */
    val reconciledWithServer: Boolean = false,
    /** Pendientes porque el servidor ya no los tiene vivos. */
    val purgedCount: Int = 0
) {
    fun summaryLines(maxRows: Int = 6): List<String> {
        val lines = mutableListOf<String>()
        lines += "Pendientes de subir: $pendingCount archivo(s), " +
            "${formatPreviewBytes(pendingBytes)}."
                lines += "Ya subidos sin cambios: $alreadyCount " +
            "(${formatPreviewBytes(alreadyBytes)})."
        if (purgedCount > 0) {
            lines += "De ellos, $purgedCount ya no están vivos en " +
                "el servidor (purgados): vuelven a pendientes."
        }
        if (!reconciledWithServer) {
            lines += "Sin reconciliar con el servidor (sin " +
                "conexión o sin emparejar): un purgado podría " +
                "figurar como ya subido."
        }
        lines += "Omitidos por filtro: carpeta $omittedFolder, " +
            "formato $omittedFormat, categoría $omittedCategory " +
            "(de $scanned escaneados)."
        if (byFolder.isNotEmpty()) {
            lines += "Por carpeta (pendientes):"
            byFolder.take(maxRows).forEach {
                lines += "• ${it.key}: ${it.count}, ${formatPreviewBytes(it.bytes)}"
            }
            if (byFolder.size > maxRows) {
                lines += "• … y ${byFolder.size - maxRows} carpeta(s) más"
            }
        }
        if (byFormat.isNotEmpty()) {
            lines += "Por formato (pendientes):"
            byFormat.take(maxRows).forEach {
                lines += "• ${it.key}: ${it.count}, ${formatPreviewBytes(it.bytes)}"
            }
            if (byFormat.size > maxRows) {
                lines += "• … y ${byFormat.size - maxRows} formato(s) más"
            }
        }
        return lines
    }

    companion object {
        fun formatPreviewBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = listOf("KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unit = "B"
            for (candidate in units) {
                value /= 1024.0
                unit = candidate
                if (value < 1024.0) break
            }
            return String.format(
                java.util.Locale("es", "ES"), "%.1f %s", value, unit
            )
        }
    }
}

object FilterPreviewLogic {
    fun compute(
        config: UploadFilterConfig,
        candidates: List<FilterCandidate>,
        reconciledWithServer: Boolean = false
    ): FilterPreview {
        var pending = 0
        var pendingBytes = 0L
        var already = 0
        var alreadyBytes = 0L
        var omittedFolder = 0
        var omittedFormat = 0
        var omittedCategory = 0
        val folderAgg = linkedMapOf<String, LongArray>()
        val formatAgg = linkedMapOf<String, LongArray>()
        val pendingKinds = linkedSetOf<String>()
        var purged = 0
        for (candidate in candidates) {
            val decision = UploadFilterLogic.decide(
                config, candidate.name, candidate.mime, candidate.folder
            )
            when (decision.block) {
                FilterBlock.FOLDER -> omittedFolder++
                FilterBlock.FORMAT -> omittedFormat++
                FilterBlock.CATEGORY -> omittedCategory++
                FilterBlock.NONE -> {
                    if (candidate.alreadyUploaded) {
                        already++
                        alreadyBytes += candidate.size
                    } else {
                        pending++
                        pendingBytes += candidate.size
                        if (candidate.kind.isNotEmpty()) {
                            pendingKinds += candidate.kind
                        }
                        if (candidate.purgedOnServer) purged++
                        val folderKey = candidate.folder.ifEmpty { "(raíz)" }
                        val folderRow = folderAgg.getOrPut(folderKey) { LongArray(2) }
                        folderRow[0]++
                        folderRow[1] += candidate.size
                        val formatKey = decision.extension
                            .ifEmpty { "sin extensión" }.uppercase()
                        val formatRow = formatAgg.getOrPut(formatKey) { LongArray(2) }
                        formatRow[0]++
                        formatRow[1] += candidate.size
                    }
                }
            }
        }
        fun rows(agg: Map<String, LongArray>): List<BreakdownRow> =
            agg.entries.map { (key, values) ->
                BreakdownRow(key, values[0].toInt(), values[1])
            }.sortedWith(
                compareByDescending<BreakdownRow> { it.bytes }
                    .thenBy { it.key.lowercase() }
            )
        return FilterPreview(
            scanned = candidates.size,
            pendingCount = pending,
            pendingBytes = pendingBytes,
            alreadyCount = already,
            alreadyBytes = alreadyBytes,
            omittedFolder = omittedFolder,
            omittedFormat = omittedFormat,
            omittedCategory = omittedCategory,
            byFolder = rows(folderAgg),
            byFormat = rows(formatAgg),
            pendingKinds = pendingKinds,
            reconciledWithServer = reconciledWithServer,
            purgedCount = purged
        )
    }
}

/** Carpeta local detectada en MediaStore, agregada para la UI. */
data class LocalFolderStat(
    /** Ruta relativa tal como la da MediaStore (para mostrar). */
    val path: String,
    val count: Int,
    val bytes: Long,
    val kinds: Set<String>,
    /** false = regla guardada que el escaneo actual no ha devuelto. */
    val detected: Boolean = true
) {
    val displayName: String
        get() = path.trim('/').substringAfterLast('/')
            .ifEmpty { "(raíz)" }

    fun detailLine(): String =
        "${path.ifEmpty { "(raíz)" }} · $count archivo(s) · " +
            FilterPreview.formatPreviewBytes(bytes) +
            if (kinds.isNotEmpty()) " · ${kinds.joinToString(", ")}" else ""
}

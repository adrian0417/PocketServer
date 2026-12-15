package es.redmidrive.app.gallery

import es.redmidrive.app.DriveFile
import es.redmidrive.app.TimelineIndex
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Scrubber de cronología tipo Google Fotos (v1.39.0; completo en
 * v1.40.0), lógica pura.
 *
 * El asa lateral se mapea por posición de fila virtual (no por fecha
 * lineal: los meses con muchas fotos ocupan más recorrido, como en
 * la lista). Con el índice del servidor las anclas cubren todo el
 * rango hasta lo más antiguo aunque esas secciones aún no estén
 * cargadas: sus filas son placeholders y el salto carga solo la
 * página de la sección destino con su cursor. La burbuja muestra
 * mes y año, avisa si la sección usa fecha de subida (fallback sin
 * fecha de captura fiable) y si aún se está cargando.
 */
object TimelineScrubberLogic {

    data class Anchor(
        /** Fila de la cabecera de sección en la lista total. */
        val rowIndex: Int,
        val year: Int,
        /** Mes 0-11. */
        val month: Int,
        /** Etiqueta completa («diciembre de 2026»). */
        val label: String,
        val fileCount: Int,
        /** Archivos de la sección sin fecha de captura (fallback). */
        val fallbackCount: Int,
        /** Índice de sección en el índice del servidor, o -1 local. */
        val sectionIndex: Int = -1,
        /** Offset global del primer archivo de la sección. */
        val offset: Int = -1,
        /** Cursor para cargar la página desde esta sección. */
        val cursor: String? = null,
        /** ¿La ventana cargada ya cubre el inicio de la sección? */
        val loaded: Boolean = true
    ) {
        val allFallback: Boolean
            get() = fileCount > 0 && fallbackCount == fileCount
        val someFallback: Boolean
            get() = fallbackCount in 1 until fileCount
    }

    private val MONTHS_ES = listOf(
        "enero", "febrero", "marzo", "abril", "mayo", "junio",
        "julio", "agosto", "septiembre", "octubre", "noviembre",
        "diciembre"
    )
    private val MONTHS_EN = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November",
        "December"
    )

    fun monthName(monthZeroBased: Int, locale: String = "es"): String {
        val months = if (locale.lowercase().startsWith("en")) {
            MONTHS_EN
        } else {
            MONTHS_ES
        }
        return months[monthZeroBased.coerceIn(0, 11)]
    }

    /**
     * Anclas desde las secciones mes/año y la composición de filas:
     * [headerRows] filas previas (cabecera de álbum) y [columns]
     * celdas por fila (1 en vista lista).
     */
    fun anchors(
        sections: List<TimelineLogic.Section>,
        columns: Int,
        headerRows: Int = 0,
        timeZone: TimeZone = TimeZone.getDefault()
    ): List<Anchor> {
        val cols = columns.coerceAtLeast(1)
        val calendar = Calendar.getInstance(timeZone, Locale("es", "ES"))
        var row = headerRows.coerceAtLeast(0)
        return sections.map { section ->
            val first = section.files.firstOrNull()
            if (first != null) {
                calendar.timeInMillis = first.timelineAt * 1000
            }
            val anchor = Anchor(
                rowIndex = row,
                year = if (first != null) {
                    calendar.get(Calendar.YEAR)
                } else {
                    0
                },
                month = if (first != null) {
                    calendar.get(Calendar.MONTH)
                } else {
                    0
                },
                label = section.label,
                fileCount = section.files.size,
                fallbackCount = section.files.count {
                    !it.hasCaptureDate
                }
            )
            row += 1 + (section.files.size + cols - 1) / cols
            anchor
        }
    }

    /** Total de filas que ocupan las secciones (con cabecera previa). */
    fun totalRows(
        sections: List<TimelineLogic.Section>,
        columns: Int,
        headerRows: Int = 0
    ): Int {
        val cols = columns.coerceAtLeast(1)
        return headerRows.coerceAtLeast(0) + sections.sumOf {
            1 + (it.files.size + cols - 1) / cols
        }
    }

    /** Fracción 0..1 del asa para una fila visible. */
    fun fractionForRow(rowIndex: Int, totalRows: Int): Float {
        if (totalRows <= 1) return 0f
        return (rowIndex.toFloat() / (totalRows - 1)).coerceIn(0f, 1f)
    }

    /** Fila destino para una fracción del recorrido del asa. */
    fun rowForFraction(fraction: Float, totalRows: Int): Int {
        if (totalRows <= 1) return 0
        return (fraction.coerceIn(0f, 1f) * (totalRows - 1))
            .toInt().coerceIn(0, totalRows - 1)
    }

    /** Ancla más cercana a la fracción arrastrada (salto por mes). */
    fun anchorForFraction(
        anchors: List<Anchor>,
        fraction: Float,
        totalRows: Int
    ): Anchor? {
        if (anchors.isEmpty()) return null
        val targetRow = rowForFraction(fraction, totalRows)
        return anchors.minByOrNull { abs(it.rowIndex - targetRow) }
    }

    /** Ancla vigente para la primera fila visible (cabecera pegajosa). */
    fun anchorForRow(anchors: List<Anchor>, rowIndex: Int): Anchor? =
        anchors.lastOrNull { it.rowIndex <= rowIndex }
            ?: anchors.firstOrNull()

    /** Años presentes, en orden de aparición (para marcas del asa). */
    fun years(anchors: List<Anchor>): List<Int> =
        anchors.map { it.year }.distinct()

    /**
     * Texto de la burbuja: mes y año grandes; si la sección es de
     * fecha de subida (total o parcial) se etiqueta como tal.
     */
    fun bubbleText(anchor: Anchor, locale: String = "es"): String {
        val english = locale.lowercase().startsWith("en")
        val base = "${monthName(anchor.month, locale)}\n${anchor.year}"
        val dated = when {
            anchor.allFallback -> base + "\n" +
                if (english) "by upload date" else "por fecha de subida"
            anchor.someFallback -> base + "\n" +
                if (english) {
                    "some by upload date"
                } else {
                    "algunas por fecha de subida"
                }
            else -> base
        }
        // Sección aún sin cargar: la burbuja lo dice mientras la
        // página del salto llega (placeholders detrás).
        return if (!anchor.loaded) {
            dated + "\n" + if (english) "loading…" else "cargando…"
        } else {
            dated
        }
    }

    /** Etiqueta accesible del asa con la sección vigente. */
    fun accessibilityText(
        anchor: Anchor?,
        locale: String = "es"
    ): String {
        val english = locale.lowercase().startsWith("en")
        val where = anchor?.let {
            "${monthName(it.month, locale)} ${it.year}"
        } ?: ""
        return if (english) {
            "Timeline scrubber. $where. " +
                "Drag to jump by month and year."
        } else {
            "Deslizador de cronología. $where. " +
                "Arrastra para saltar por mes y año."
        }
    }

    // ---- Índice completo y ventana cargada (v1.40.0) ----

    /** Filas virtuales de una sección: cabecera + celdas. */
    fun sectionRows(count: Int, columns: Int): Int =
        1 + (count.coerceAtLeast(0) + columns.coerceAtLeast(1) - 1) /
            columns.coerceAtLeast(1)

    /**
     * Anclas de todo el rango desde el índice del servidor. La
     * ventana cargada ([windowOffset], [windowCount]) marca qué
     * secciones ya tienen archivos; el resto se salta con cursor.
     * [fallbackByKey] («2026-12» -> sin captura) conserva el aviso
     * de fecha de subida en las secciones ya conocidas.
     */
    fun anchorsFromIndex(
        index: TimelineIndex,
        columns: Int,
        windowOffset: Int = 0,
        windowCount: Int = 0,
        fallbackByKey: Map<String, Int> = emptyMap(),
        headerRows: Int = 0
    ): List<Anchor> {
        val cols = columns.coerceAtLeast(1)
        var row = headerRows.coerceAtLeast(0)
        return index.sections.mapIndexed { sectionIndex, section ->
            val anchor = Anchor(
                rowIndex = row,
                year = section.year,
                month = section.monthZeroBased,
                label = "${monthName(section.monthZeroBased)} " +
                    "de ${section.year}",
                fileCount = section.count,
                fallbackCount = fallbackByKey[section.key] ?: 0,
                sectionIndex = sectionIndex,
                offset = section.offset,
                cursor = section.cursor,
                loaded = windowCount > 0 &&
                    section.offset >= windowOffset &&
                    section.offset < windowOffset + windowCount
            )
            row += sectionRows(section.count, cols)
            anchor
        }
    }

    /** Total de filas virtuales de todo el rango del índice. */
    fun totalRowsFromIndex(
        index: TimelineIndex,
        columns: Int,
        headerRows: Int = 0
    ): Int = headerRows.coerceAtLeast(0) + index.sections.sumOf {
        sectionRows(it.count, columns)
    }

    /** Fila virtual que contiene un offset global de archivo. */
    fun rowForOffset(
        index: TimelineIndex,
        offset: Int,
        columns: Int,
        headerRows: Int = 0
    ): Int {
        val cols = columns.coerceAtLeast(1)
        var row = headerRows.coerceAtLeast(0)
        for (section in index.sections) {
            if (offset < section.endOffset) {
                val within = (offset - section.offset)
                    .coerceAtLeast(0)
                return row + 1 + within / cols
            }
            row += sectionRows(section.count, cols)
        }
        return (row - 1).coerceAtLeast(headerRows)
    }

    /** Offset global del primer archivo de una fila virtual. */
    fun offsetForRow(
        index: TimelineIndex,
        rowIndex: Int,
        columns: Int,
        headerRows: Int = 0
    ): Int {
        val cols = columns.coerceAtLeast(1)
        var row = headerRows.coerceAtLeast(0)
        for (section in index.sections) {
            val rows = sectionRows(section.count, cols)
            if (rowIndex < row + rows) {
                val withinRows = (rowIndex - row - 1)
                    .coerceAtLeast(0)
                return section.offset +
                    minOf(withinRows * cols, section.count - 1)
                        .coerceAtLeast(0)
            }
            row += rows
        }
        return (index.total - 1).coerceAtLeast(0)
    }

    /**
     * ¿Hay que cargar otra ventana para mostrar [offset]? Solo si
     * queda fuera de la ventana cargada (con un margen de
     * precarga hacia abajo para no llegar al placeholder).
     */
    fun needsWindowLoad(
        offset: Int,
        windowOffset: Int,
        windowCount: Int,
        margin: Int = 0
    ): Boolean {
        if (windowCount <= 0) return true
        if (offset < windowOffset) return true
        return offset >= windowOffset + windowCount - margin
    }

    /**
     * Tamaño de la página de salto: cubre la sección destino y un
     * tramo siguiente para seguir bajando sin otra petición, sin
     * traerse todo el rango. Acotado a lo que acepta el cliente.
     */
    fun jumpPageLimit(sectionCount: Int): Int =
        (sectionCount.coerceAtLeast(0) + 60).coerceIn(60, 200)

    /**
     * Marcas de año visibles sin solaparse: primera de cada año,
     * descartando las que queden a menos de [minSpacingFraction]
     * de la anterior conservada (la más reciente siempre queda).
     */
    fun yearMarks(
        anchors: List<Anchor>,
        totalRows: Int,
        minSpacingFraction: Float = 0.045f
    ): List<Anchor> {
        val firstOfYear = mutableListOf<Anchor>()
        var lastYear: Int? = null
        for (anchor in anchors) {
            if (anchor.year == lastYear) continue
            lastYear = anchor.year
            firstOfYear += anchor
        }
        if (totalRows <= 1) return firstOfYear
        val result = mutableListOf<Anchor>()
        var lastFraction = -1f
        for (anchor in firstOfYear) {
            val fraction = fractionForRow(anchor.rowIndex, totalRows)
            if (result.isEmpty() ||
                fraction - lastFraction >= minSpacingFraction
            ) {
                result += anchor
                lastFraction = fraction
            }
        }
        return result
    }


    // ---- Carril propio a la derecha (v1.62.0) ----

    /**
     * Ancho del carril que la lista reserva al scrubber cuando es
     * visible: pista, marcas y asa viven dentro y ninguna
     * miniatura entra. Debe coincidir con el padding derecho que
     * aplica la galería (Responsive.SCRUBBER_LANE_DP).
     */
    const val LANE_WIDTH_DP = 40

    /** Centro de pista/asa medido desde el borde derecho. */
    const val HANDLE_CENTER_FROM_END_DP = 20f

    /** Semiancho del asa en reposo; crece con la burbuja. */
    const val HANDLE_HALF_WIDTH_DP = 14f

    /** Escala máxima del asa (BubbleAnim.handleScale a progreso 1). */
    const val HANDLE_MAX_SCALE = 1.22f

    /**
     * Borde izquierdo del asa medido desde el borde derecho de la
     * pantalla. A escala máxima queda dentro del carril, con
     * separación de las fotos: 20 + 14*1.22 = 37.1 < 40.
     */
    fun handleLeftFromEndDp(scale: Float): Float =
        HANDLE_CENTER_FROM_END_DP +
            HANDLE_HALF_WIDTH_DP * scale.coerceIn(1f, HANDLE_MAX_SCALE)

    // ---- Geometría a casi toda la altura útil (v1.41.0) ----

    /**
     * Recorrido vertical del scrubber dentro de su overlay. La vista
     * ocupa todo el contenedor; [topDp] es el centro del asa en el
     * extremo reciente y [bottomInsetDp] el respiro del extremo
     * antiguo. Al retirarse el chrome, el recorrido crece hacia
     * arriba sin cambiar layoutParams ni desplazar la lista.
     */
    data class TrackLayout(
        val topDp: Float,
        val bottomInsetDp: Float,
        val touchWidthDp: Int,
        val thumbHalfHeightDp: Float
    ) {
        fun usableHeightDp(containerHeightDp: Float): Float =
            (containerHeightDp - topDp - bottomInsetDp)
                .coerceAtLeast(0f)

        fun usableFraction(containerHeightDp: Float): Float =
            if (containerHeightDp <= 0f) 0f
            else usableHeightDp(containerHeightDp) / containerHeightDp
    }

    /**
     * Calcula el recorrido entre el chrome visible (o la cabecera
     * pegajosa cuando el chrome ya se retiró) y el borde inferior
     * útil. El asa queda separada de ambos extremos por su mitad
     * más un margen, para que ni el pill ni la burbuja tapen la
     * cabecera. Con fuente grande la cabecera pegajosa medida manda.
     */
    fun trackLayout(
        chromeHeightDp: Float,
        chromeHiddenFraction: Float,
        stickyHeightDp: Float,
        fontScale: Float = 1f
    ): TrackLayout {
        val fraction = chromeHiddenFraction.coerceIn(0f, 1f)
        val visibleChromeDp =
            chromeHeightDp.coerceAtLeast(0f) * (1f - fraction)
        val stickyBottomDp = if (fraction > 0.5f) {
            8f + max(
                stickyHeightDp.coerceAtLeast(0f),
                30f * fontScale.coerceIn(0.85f, 2f)
            )
        } else {
            0f
        }
        val thumbHalfHeightDp = 22f
        val topDp = max(visibleChromeDp + 8f, stickyBottomDp + 8f) +
            thumbHalfHeightDp
        return TrackLayout(
            topDp = topDp,
            bottomInsetDp = thumbHalfHeightDp + 10f,
            // Solo el carril captura: el resto del overlay deja
            // pasar el toque a las fotos (v1.62.0).
            touchWidthDp = LANE_WIDTH_DP,
            thumbHalfHeightDp = thumbHalfHeightDp
        )
    }

    /**
     * ¿Debe verse la cabecera pegajosa? No cuando la propia
     * cabecera de sección sigue visible arriba (sería duplicarla y
     * solapar su título, como en la captura de diciembre): solo
     * cuando ya pasó por encima de la primera fila visible.
     */
    fun stickyHeaderVisible(
        anchorCount: Int,
        chromeHiddenFraction: Float,
        firstRow: Int,
        anchorRow: Int,
        firstRowTopPx: Int,
        detailOpen: Boolean
    ): Boolean {
        if (anchorCount < 2 || detailOpen ||
            chromeHiddenFraction <= 0.5f
        ) {
            return false
        }
        val sectionHeaderStillVisible =
            firstRow == anchorRow && firstRowTopPx >= 0
        return !sectionHeaderStillVisible
    }

    // ---- Animación de la burbuja (v1.40.0) ----

    /**
     * Estado puro de la burbuja mes/año: aparece al tocar, sigue al
     * arrastrar y se retira al soltar/cancelar. [progress] 0..1
     * interpola escala, opacidad y desplazamiento; la vista lo
     * avanza con el reloj de frames y [advance].
     */
    object BubbleAnim {
        const val ENTER_MS = 170L
        const val EXIT_MS = 150L

        enum class Phase { HIDDEN, ENTERING, VISIBLE, EXITING }

        data class State(
            val phase: Phase = Phase.HIDDEN,
            val progress: Float = 0f
        ) {
            val drawn: Boolean get() = phase != Phase.HIDDEN
            /** Escala 0.82 -> 1 al aparecer. */
            val scale: Float get() = 0.82f + 0.18f * eased(progress)
            val alpha: Float get() = eased(progress)
            /** Desplazamiento hacia el asa (dp) al estar oculta. */
            val translationXDp: Float
                get() = (1f - eased(progress)) * 26f
            /** Ligero ascenso al aparecer (dp, negativo = arriba). */
            val translationYDp: Float
                get() = (1f - eased(progress)) * 6f
            /** Asa pill que crece mientras la burbuja está fuera. */
            val handleScale: Float
                get() = 1f + 0.22f * eased(progress)
        }

        private fun eased(progress: Float): Float {
            val p = progress.coerceIn(0f, 1f)
            // Ease-out cúbico: entra rápido y asienta suave.
            val inverse = 1f - p
            return 1f - inverse * inverse * inverse
        }

        /** Tocar el asa: la burbuja entra (desde donde estuviera). */
        fun onTouch(state: State, reduceMotion: Boolean = false): State =
            if (reduceMotion) {
                State(Phase.VISIBLE, 1f)
            } else {
                State(Phase.ENTERING, state.progress)
            }

        /** Arrastrar la mantiene visible (completa la entrada). */
        fun onDrag(state: State, reduceMotion: Boolean = false): State =
            when {
                reduceMotion -> State(Phase.VISIBLE, 1f)
                state.phase == Phase.HIDDEN ||
                    state.phase == Phase.EXITING ->
                    State(Phase.ENTERING, state.progress)
                else -> state
            }

        /** Soltar/cancelar: se retira animada, no desaparece de golpe. */
        fun onRelease(
            state: State,
            reduceMotion: Boolean = false
        ): State = when {
            reduceMotion || state.progress <= 0f ->
                State(Phase.HIDDEN, 0f)
            else -> State(Phase.EXITING, state.progress)
        }

        /** Avanza la animación [elapsedMs]; estable en los extremos. */
        fun advance(state: State, elapsedMs: Long): State {
            if (elapsedMs <= 0) return state
            return when (state.phase) {
                Phase.ENTERING -> {
                    val next = state.progress +
                        elapsedMs.toFloat() / ENTER_MS
                    if (next >= 1f) State(Phase.VISIBLE, 1f)
                    else State(Phase.ENTERING, next)
                }
                Phase.EXITING -> {
                    val next = state.progress -
                        elapsedMs.toFloat() / EXIT_MS
                    if (next <= 0f) State(Phase.HIDDEN, 0f)
                    else State(Phase.EXITING, next)
                }
                else -> state
            }
        }
    }
}

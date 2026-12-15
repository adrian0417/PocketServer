package es.redmidrive.app

import es.redmidrive.app.gallery.TimelineLogic
import es.redmidrive.app.gallery.GalleryScrollLogic
import es.redmidrive.app.gallery.TimelineScrubberLogic
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineScrubberTest {

    private val tz: TimeZone = TimeZone.getTimeZone("Europe/Madrid")

    private fun epoch(year: Int, month: Int, day: Int): Long {
        val calendar = Calendar.getInstance(tz)
        calendar.set(year, month, day, 12, 0, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis / 1000
    }

    private fun file(
        id: String,
        takenAt: Long?,
        createdAt: Long
    ) = DriveFile(
        id = id, name = "$id.jpg", folder = "", folderId = null,
        mime = "image/jpeg", size = 1, sha256 = id, status = "stored",
        favorite = false, hasThumbnail = true, hasPreview = true,
        createdAtSec = createdAt, updatedAtSec = createdAt,
        backedUpAtSec = null, deletedAtSec = null,
        takenAtSec = takenAt,
        timelineAtSec = takenAt ?: createdAt
    )

    private fun sections(): List<TimelineLogic.Section> {
        val files = listOf(
            file("a", epoch(2026, 11, 10), epoch(2026, 11, 10)),
            file("b", epoch(2026, 11, 2), epoch(2026, 11, 2)),
            file("c", epoch(2026, 10, 20), epoch(2026, 10, 20)),
            // Sin captura: fallback etiquetado por fecha de subida.
            file("d", null, epoch(2025, 0, 15)),
            file("e", null, epoch(2025, 0, 3))
        )
        return TimelineLogic.sections(files, tz)
    }

    @Test
    fun `anclas por mes y ano con filas segun densidad`() {
        val anchors = TimelineScrubberLogic.anchors(
            sections(), columns = 3, timeZone = tz)
        assertEquals(3, anchors.size)
        assertEquals(2026, anchors[0].year)
        assertEquals(11, anchors[0].month)
        assertEquals(0, anchors[0].rowIndex)
        // dic: cabecera + 1 fila; nov: cabecera + 1 fila.
        assertEquals(2, anchors[1].rowIndex)
        assertEquals(4, anchors[2].rowIndex)
        assertEquals(2025, anchors[2].year)
        assertEquals(
            listOf(2026, 2025),
            TimelineScrubberLogic.years(anchors)
        )
        // Vista lista (1 columna): más filas, mismas secciones.
        val listAnchors = TimelineScrubberLogic.anchors(
            sections(), columns = 1, timeZone = tz)
        assertEquals(3, listAnchors[1].rowIndex)
        assertEquals(5, listAnchors[2].rowIndex)
    }

    @Test
    fun `fraccion y fila son inversas y acotadas`() {
        assertEquals(0f, TimelineScrubberLogic.fractionForRow(0, 10))
        assertEquals(1f, TimelineScrubberLogic.fractionForRow(9, 10))
        assertEquals(0, TimelineScrubberLogic.rowForFraction(-1f, 10))
        assertEquals(9, TimelineScrubberLogic.rowForFraction(2f, 10))
        assertEquals(0, TimelineScrubberLogic.rowForFraction(0.5f, 1))
    }

    @Test
    fun `arrastrar salta a la seccion mas cercana`() {
        val anchors = TimelineScrubberLogic.anchors(
            sections(), columns = 3, timeZone = tz)
        val total = TimelineScrubberLogic.totalRows(sections(), 3)
        assertEquals(
            11,
            TimelineScrubberLogic.anchorForFraction(
                anchors, 0f, total)?.month
        )
        assertEquals(
            0,
            TimelineScrubberLogic.anchorForFraction(
                anchors, 1f, total)?.month
        )
        assertEquals(
            2025,
            TimelineScrubberLogic.anchorForFraction(
                anchors, 1f, total)?.year
        )
    }

    @Test
    fun `burbuja muestra mes ano y etiqueta el fallback`() {
        val anchors = TimelineScrubberLogic.anchors(
            sections(), columns = 3, timeZone = tz)
        assertEquals(
            "diciembre\n2026",
            TimelineScrubberLogic.bubbleText(anchors[0])
        )
        val fallback = TimelineScrubberLogic.bubbleText(anchors[2])
        assertTrue(fallback.startsWith("enero\n2025"))
        assertTrue(fallback.contains("fecha de subida"))
        assertEquals(
            "December\n2026",
            TimelineScrubberLogic.bubbleText(anchors[0], "en")
        )
    }

    @Test
    fun `ancla vigente para cabecera pegajosa`() {
        val anchors = TimelineScrubberLogic.anchors(
            sections(), columns = 3, timeZone = tz)
        assertEquals(
            11,
            TimelineScrubberLogic.anchorForRow(anchors, 1)?.month
        )
        assertEquals(
            10,
            TimelineScrubberLogic.anchorForRow(anchors, 3)?.month
        )
        assertEquals(
            2025,
            TimelineScrubberLogic.anchorForRow(anchors, 99)?.year
        )
    }

    // ---- Índice completo y salto (v1.40.0) ----

    private fun index(): TimelineIndex = TimelineIndex.fromMap(
        mapOf(
            "ok" to true, "total" to 130L,
            "min_at" to epoch(2024, 0, 5),
            "max_at" to epoch(2026, 11, 10),
            "sections" to listOf(
                mapOf(
                    "year" to 2026L, "month" to 12L, "count" to 30L,
                    "min_at" to epoch(2026, 11, 1),
                    "max_at" to epoch(2026, 11, 10),
                    "offset" to 0L, "cursor" to null
                ),
                mapOf(
                    "year" to 2026L, "month" to 11L, "count" to 40L,
                    "min_at" to epoch(2026, 10, 1),
                    "max_at" to epoch(2026, 10, 28),
                    "offset" to 30L, "cursor" to "cursor-nov"
                ),
                mapOf(
                    "year" to 2024L, "month" to 1L, "count" to 60L,
                    "min_at" to epoch(2024, 0, 5),
                    "max_at" to epoch(2024, 0, 31),
                    "offset" to 70L, "cursor" to "cursor-ene24"
                ),
                // Imposible: se descarta sin romper el resto.
                mapOf(
                    "year" to 2024L, "month" to 13L, "count" to 5L,
                    "offset" to 130L, "cursor" to "x"
                )
            )
        )
    )

    @Test
    fun `indice parsea secciones mes 1-12 offsets y cursores`() {
        val index = index()
        assertEquals(130, index.total)
        assertEquals(3, index.sections.size)
        assertEquals(11, index.sections[0].monthZeroBased)
        assertEquals(0, index.sections[2].monthZeroBased)
        assertEquals(listOf(0, 30, 70),
            index.sections.map { it.offset })
        assertNull(index.sections[0].cursor)
        assertEquals("cursor-ene24", index.sections[2].cursor)
        assertEquals("2024-01", index.sections[2].key)
        // Offsets incoherentes se recomponen acumulados.
        val broken = TimelineIndex.fromMap(mapOf(
            "total" to 0L,
            "sections" to listOf(
                mapOf("year" to 2026L, "month" to 12L,
                    "count" to 10L, "offset" to 99L),
                mapOf("year" to 2026L, "month" to 11L,
                    "count" to 5L)
            )))
        assertEquals(listOf(0, 10), broken.sections.map { it.offset })
        assertEquals(15, broken.total)
    }

    @Test
    fun `anclas del indice recorren hasta lo mas antiguo sin cargar`() {
        val index = index()
        // Ventana inicial: solo la primera página (60 archivos).
        val anchors = TimelineScrubberLogic.anchorsFromIndex(
            index, columns = 3, windowOffset = 0, windowCount = 60)
        assertEquals(3, anchors.size)
        assertTrue(anchors[0].loaded)
        assertTrue(anchors[1].loaded)
        assertFalse(anchors[2].loaded)
        assertEquals("cursor-ene24", anchors[2].cursor)
        val total = TimelineScrubberLogic.totalRowsFromIndex(index, 3)
        // dic 1+10, nov 1+14 (40/3), ene24 1+20.
        assertEquals(11 + 15 + 21, total)
        // Abajo del todo: la sección más antigua aunque no cargada.
        val oldest = TimelineScrubberLogic.anchorForFraction(
            anchors, 1f, total)
        assertEquals(2024, oldest?.year)
        assertEquals(0, oldest?.month)
        assertTrue(
            TimelineScrubberLogic.bubbleText(oldest!!)
                .contains("cargando"))
        // Tras cargar su ventana deja de decir cargando.
        val loaded = TimelineScrubberLogic.anchorsFromIndex(
            index, columns = 3, windowOffset = 70, windowCount = 60)
        assertTrue(loaded[2].loaded)
        assertFalse(loaded[0].loaded)
        assertFalse(
            TimelineScrubberLogic.bubbleText(loaded[2])
                .contains("cargando"))
    }

    @Test
    fun `filas virtuales con placeholders y offset global`() {
        val rows = GalleryScrollLogic.timelineIndexRows(
            index(), fileColumns = 3)
        assertEquals(47, rows.size)
        assertTrue(rows.all { GalleryScrollLogic.isIndexRow(it) })
        val headers = rows.filter {
            it.type == GalleryScrollLogic.RowType.SECTION_HEADER
        }
        assertEquals(listOf(0, 30, 70), headers.map { it.start })
        assertEquals(listOf(30, 40, 60), headers.map { it.count })
        // Última fila de archivos: offsets 127..129 (lo más antiguo).
        assertEquals(127, rows.last().start)
        assertEquals(3, rows.last().count)
        val listRows = GalleryScrollLogic.timelineIndexRows(
            index(), fileColumns = 3, listLayout = true)
        assertEquals(3 + 130, listRows.size)
    }

    @Test
    fun `salto carga solo la ventana destino`() {
        // Dentro de la ventana no se pide nada; fuera, sí.
        assertFalse(TimelineScrubberLogic.needsWindowLoad(
            offset = 30, windowOffset = 0, windowCount = 60))
        assertTrue(TimelineScrubberLogic.needsWindowLoad(
            offset = 70, windowOffset = 0, windowCount = 60))
        assertTrue(TimelineScrubberLogic.needsWindowLoad(
            offset = 0, windowOffset = 70, windowCount = 60))
        assertTrue(TimelineScrubberLogic.needsWindowLoad(
            offset = 0, windowOffset = 0, windowCount = 0))
        // Página acotada: sección + tramo, nunca todo el rango.
        assertEquals(90, TimelineScrubberLogic.jumpPageLimit(30))
        assertEquals(60, TimelineScrubberLogic.jumpPageLimit(0))
        assertEquals(200, TimelineScrubberLogic.jumpPageLimit(5000))
    }

    @Test
    fun `densidad conserva el archivo visible por offset`() {
        val index = index()
        for (columns in listOf(2, 3, 4, 6)) {
            for (offset in listOf(0, 29, 30, 69, 70, 129)) {
                val row = TimelineScrubberLogic.rowForOffset(
                    index, offset, columns)
                val back = TimelineScrubberLogic.offsetForRow(
                    index, row, columns)
                assertTrue(
                    "cols=$columns offset=$offset back=$back",
                    back <= offset && offset - back < columns)
            }
        }
        // Cambiar de 3 a 2 columnas mantiene la misma zona: la
        // primera foto de la fila visible queda a menos de una
        // fila de distancia y en la misma sección.
        val row3 = TimelineScrubberLogic.rowForOffset(index, 75, 3)
        val offset = TimelineScrubberLogic.offsetForRow(index, row3, 3)
        val row2 = TimelineScrubberLogic.rowForOffset(index, offset, 2)
        val back = TimelineScrubberLogic.offsetForRow(index, row2, 2)
        assertTrue(offset - back in 0..2)
        assertEquals(
            index.sectionForOffset(offset),
            index.sectionForOffset(back))
    }

    @Test
    fun `marcas de ano sin solapar`() {
        val anchors = TimelineScrubberLogic.anchorsFromIndex(
            index(), columns = 3)
        val total = TimelineScrubberLogic.totalRowsFromIndex(index(), 3)
        assertEquals(listOf(2026, 2024),
            TimelineScrubberLogic.yearMarks(anchors, total)
                .map { it.year })
    }

    @Test
    fun `filtros del indice son los de la timeline`() {
        val query = TimelineQuery(
            query = " playa ", type = "motion", favorite = false)
        assertEquals(
            mapOf("q" to "playa", "favorite" to "false",
                "type" to "motion"),
            query.indexParams())
        // Sin limit/cursor en el índice; con ellos en la página.
        assertFalse(query.indexParams().containsKey("limit"))
        assertEquals("cursor-ene24",
            query.queryParams("cursor-ene24", 90)["cursor"])
        assertEquals("90", query.queryParams(null, 90)["limit"])
        // La clave cambia con cualquier filtro (precarga nueva).
        assertTrue(query.filterKey !=
            query.copy(query = "montaña").filterKey)
        assertTrue(query.filterKey !=
            query.copy(favorite = true).filterKey)
        assertTrue(query.filterKey !=
            query.copy(type = "image").filterKey)
        assertEquals(query.filterKey,
            TimelineQuery(query = "PLAYA", type = "motion",
                favorite = false).filterKey)
    }

    @Test
    fun `burbuja anima escala opacidad y desplazamiento`() {
        val anim = TimelineScrubberLogic.BubbleAnim
        var state = TimelineScrubberLogic.BubbleAnim.State()
        assertFalse(state.drawn)
        assertEquals(0f, state.alpha, 0.001f)
        assertTrue(state.translationXDp > 0f)
        assertTrue(state.scale < 1f)
        // Tocar: entra; a mitad ya se dibuja semitransparente.
        state = anim.onTouch(state)
        state = anim.advance(state, anim.ENTER_MS / 2)
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.ENTERING, state.phase)
        assertTrue(state.drawn)
        assertTrue(state.alpha in 0.1f..0.99f)
        // Arrastrar la mantiene; completar la entrada asienta.
        state = anim.onDrag(state)
        state = anim.advance(state, anim.ENTER_MS)
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.VISIBLE, state.phase)
        assertEquals(1f, state.alpha, 0.001f)
        assertEquals(1f, state.scale, 0.001f)
        assertEquals(0f, state.translationXDp, 0.001f)
        assertTrue(state.handleScale > 1f)
        // Soltar: sale animada, no desaparece de golpe.
        state = anim.onRelease(state)
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.EXITING, state.phase)
        assertTrue(state.drawn)
        state = anim.advance(state, anim.EXIT_MS / 2)
        assertTrue(state.alpha in 0.01f..0.99f)
        assertTrue(state.translationXDp > 0f)
        state = anim.advance(state, anim.EXIT_MS)
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.HIDDEN, state.phase)
        assertFalse(state.drawn)
        // Movimiento reducido: directa en ambos sentidos.
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.VISIBLE,
            anim.onTouch(TimelineScrubberLogic.BubbleAnim.State(), reduceMotion = true).phase)
        assertEquals(TimelineScrubberLogic.BubbleAnim.Phase.HIDDEN,
            anim.onRelease(
                TimelineScrubberLogic.BubbleAnim.State(TimelineScrubberLogic.BubbleAnim.Phase.VISIBLE, 1f),
                reduceMotion = true).phase)
    }

    // ---- Carril propio sin invadir fotos (v1.62.0) ----

    @Test
    fun `asa entera dentro del carril reservado`() {
        // El carril que reserva la lista y el del scrubber coinciden.
        assertEquals(
            Responsive.SCRUBBER_LANE_DP,
            TimelineScrubberLogic.LANE_WIDTH_DP)
        // En reposo y crecida al máximo, el borde izquierdo del asa
        // queda dentro del carril con separación de las miniaturas.
        for (scale in listOf(1f, 1.11f, TimelineScrubberLogic.HANDLE_MAX_SCALE)) {
            val leftFromEnd = TimelineScrubberLogic.handleLeftFromEndDp(scale)
            assertTrue(
                "escala $scale: borde a $leftFromEnd dp del extremo",
                leftFromEnd < TimelineScrubberLogic.LANE_WIDTH_DP)
            assertTrue(
                TimelineScrubberLogic.LANE_WIDTH_DP - leftFromEnd >= 2f)
        }
        // La escala de la burbuja nunca supera la prevista.
        val visible = TimelineScrubberLogic.BubbleAnim.State(
            TimelineScrubberLogic.BubbleAnim.Phase.VISIBLE, 1f)
        assertEquals(
            TimelineScrubberLogic.HANDLE_MAX_SCALE,
            visible.handleScale, 0.001f)
        // El centro de pista/asa también vive en el carril.
        assertTrue(
            TimelineScrubberLogic.HANDLE_CENTER_FROM_END_DP <
                TimelineScrubberLogic.LANE_WIDTH_DP)
    }

    // ---- Altura útil del scrubber (v1.41.0) ----

    @Test
    fun `scrubber ocupa casi toda la altura util sin chrome`() {
        // Vertical típico: contenedor 800 dp, chrome 280 dp ya
        // retirado y cabecera pegajosa de 36 dp.
        val hidden = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 280f, chromeHiddenFraction = 1f,
            stickyHeightDp = 36f)
        assertTrue(hidden.usableFraction(800f) > 0.85f)
        // Solo el carril reservado captura el toque (v1.62.0).
        assertEquals(
            TimelineScrubberLogic.LANE_WIDTH_DP, hidden.touchWidthDp)
        // Con chrome visible el recorrido empieza debajo de él,
        // sin taparlo, y sigue siendo amplio.
        val shown = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 280f, chromeHiddenFraction = 0f,
            stickyHeightDp = 36f)
        assertTrue(shown.topDp > 280f)
        assertTrue(shown.usableHeightDp(800f) > 450f)
        // A mitad de retirada el recorrido crece de forma monótona.
        val half = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 280f, chromeHiddenFraction = 0.5f,
            stickyHeightDp = 36f)
        assertTrue(half.topDp < shown.topDp)
        assertTrue(hidden.topDp < half.topDp)
    }

    @Test
    fun `altura util en horizontal fuente grande y densidades`() {
        // Horizontal: contenedor bajo (360 dp) y chrome retirado.
        val landscape = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 180f, chromeHiddenFraction = 1f,
            stickyHeightDp = 36f)
        assertTrue(landscape.usableFraction(360f) > 0.7f)
        // Fuente grande: la cabecera pegajosa medida (54 dp) manda
        // y el asa/burbuja quedan debajo de ella.
        val largeFont = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 340f, chromeHiddenFraction = 1f,
            stickyHeightDp = 54f, fontScale = 1.5f)
        val normal = TimelineScrubberLogic.trackLayout(
            chromeHeightDp = 340f, chromeHiddenFraction = 1f,
            stickyHeightDp = 36f)
        assertTrue(largeFont.topDp > normal.topDp)
        assertTrue(largeFont.usableFraction(800f) > 0.82f)
        // La geometría no depende de la densidad de la cuadrícula:
        // columnas 2/3/4/6 comparten recorrido y anclas por mes.
        val index = index()
        for (columns in listOf(2, 3, 4, 6)) {
            val anchors = TimelineScrubberLogic.anchorsFromIndex(
                index, columns = columns)
            assertEquals(3, anchors.size)
            assertEquals(2024, anchors.last().year)
        }
    }

    @Test
    fun `cabecera pegajosa no duplica la de seccion visible`() {
        // Captura v1.40: «diciembre 2026» pegajosa solapaba el
        // título de sección aún visible arriba.
        assertFalse(TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = 12, chromeHiddenFraction = 1f,
            firstRow = 0, anchorRow = 0, firstRowTopPx = 0,
            detailOpen = false))
        // La cabecera de sección ya pasó: pegajosa visible.
        assertTrue(TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = 12, chromeHiddenFraction = 1f,
            firstRow = 3, anchorRow = 0, firstRowTopPx = 0,
            detailOpen = false))
        // Cabecera de sección a medio salir por arriba: visible.
        assertTrue(TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = 12, chromeHiddenFraction = 1f,
            firstRow = 0, anchorRow = 0, firstRowTopPx = -40,
            detailOpen = false))
        // Chrome visible o detalle abierto: nunca pegajosa.
        assertFalse(TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = 12, chromeHiddenFraction = 0.2f,
            firstRow = 3, anchorRow = 0, firstRowTopPx = 0,
            detailOpen = false))
        assertFalse(TimelineScrubberLogic.stickyHeaderVisible(
            anchorCount = 12, chromeHiddenFraction = 1f,
            firstRow = 3, anchorRow = 0, firstRowTopPx = 0,
            detailOpen = true))
    }
}

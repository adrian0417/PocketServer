package es.redmidrive.app.gallery

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Selección moderna por arrastre (v1.56.0): pulsación larga sobre un
 * elemento y, sin soltar, recorrer la cuadrícula/lista.
 *
 * La sesión guarda la selección previa ([baseline]) y aplica el modo
 * decidido por el elemento inicial sobre el rango ancla→actual:
 * - empezar en no seleccionado selecciona el rango;
 * - empezar en seleccionado deselecciona el rango;
 * - retroceder acorta el rango y restaura el baseline fuera de él,
 *   sin toggles repetidos ni dependencia del camino del dedo.
 */
object DragSelectionLogic {

    /**
     * Profundidad base de cada zona invisible desde el viewport
     * útil, en dp. La zona real se extiende desde ese inicio hasta
     * el borde físico útil de la pantalla (arriba bajo la status
     * bar; abajo sobre tabs/barra oculta hasta el fondo), así que
     * su profundidad completa puede ser mayor.
     */
    const val EDGE_ZONE_DP = 128

    /** Tope seguro de auto-scroll al fondo/techo, en dp/frame. */
    const val MAX_AUTO_SCROLL_DP_PER_FRAME = 16

    /**
     * La barra de opciones solo aparece al soltar: durante el
     * arrastre no tapa fotos ni compite con el dedo.
     */
    fun selectionBarVisible(
        selectionActive: Boolean,
        dragging: Boolean
    ): Boolean = selectionActive && !dragging

    data class Session(
        val sequence: List<String>,
        val baseline: Set<String>,
        val anchorIndex: Int,
        val currentIndex: Int,
        val selectMode: Boolean
    ) {
        val selectedIds: Set<String>
            get() {
                val from = min(anchorIndex, currentIndex)
                val to = max(anchorIndex, currentIndex)
                val range = sequence.subList(from, to + 1).toSet()
                return if (selectMode) {
                    baseline + range
                } else {
                    baseline - range
                }
            }
    }

    /** Inicia sesión; null si el ancla no está en la secuencia visible. */
    fun start(
        sequence: List<String>,
        baseline: Collection<String>,
        anchorId: String
    ): Session? {
        val cleanSequence = sequence.filter { it.isNotBlank() }
            .distinct()
        val anchorIndex = cleanSequence.indexOf(anchorId)
        if (anchorIndex < 0) return null
        val cleanBaseline = baseline.filter { it.isNotBlank() }.toSet()
        return Session(
            sequence = cleanSequence,
            baseline = cleanBaseline,
            anchorIndex = anchorIndex,
            currentIndex = anchorIndex,
            selectMode = anchorId !in cleanBaseline
        )
    }

    /** Mueve el extremo del rango; índices fuera se acotan. */
    fun moveTo(session: Session, index: Int): Session =
        session.copy(
            currentIndex = index.coerceIn(
                0, session.sequence.lastIndex))

    fun moveToId(session: Session, id: String): Session {
        val index = session.sequence.indexOf(id)
        return if (index < 0) session else moveTo(session, index)
    }

    /** Zona de borde activa durante el drag-select. */
    enum class EdgeZone { NONE, TOP, BOTTOM }

    /**
     * Geometría completa de las zonas invisibles, en coordenadas
     * de la lista: [zoneTopPx] es el borde físico útil superior
     * (bajo la status bar/inset seguro) y [zoneBottomPx] el fondo
     * físico útil (incluye el área sobre tabs y barra de selección
     * oculta durante el arrastre). [topEdgePx]/[bottomEdgePx] son
     * las profundidades completas desde esos extremos hasta el
     * inicio de cada zona; la aceleración se recalcula sobre ellas.
     */
    data class EdgeGeometry(
        val zoneTopPx: Float,
        val zoneBottomPx: Float,
        val topEdgePx: Float,
        val bottomEdgePx: Float
    ) {
        val valid: Boolean
            get() = zoneBottomPx > zoneTopPx &&
                topEdgePx > 0f && bottomEdgePx > 0f
    }

    /**
     * Construye la geometría extendiendo las zonas del viewport
     * útil hasta los bordes físicos útiles sin mover su inicio:
     * la superior empieza donde empezaba y llega hasta
     * [physicalTopPx]; la inferior empieza donde empezaba y llega
     * hasta [physicalBottomPx].
     */
    fun edgeGeometry(
        viewportTopPx: Float,
        viewportBottomPx: Float,
        physicalTopPx: Float,
        physicalBottomPx: Float,
        baseEdgePx: Float
    ): EdgeGeometry {
        val top = min(physicalTopPx, viewportTopPx)
        val bottom = max(physicalBottomPx, viewportBottomPx)
        return EdgeGeometry(
            zoneTopPx = top,
            zoneBottomPx = bottom,
            topEdgePx = (viewportTopPx + baseEdgePx - top)
                .coerceAtLeast(1f),
            bottomEdgePx = (bottom - (viewportBottomPx - baseEdgePx))
                .coerceAtLeast(1f)
        )
    }

    /**
     * Zona que contiene el dedo. Pegado o más allá del extremo
     * físico sigue en esa zona (velocidad máxima acotada): el dedo
     * no puede salir de la pantalla, pero el stream táctil puede
     * reportar coordenadas fuera del viewport de la lista, p. ej.
     * sobre los tabs. Solo salir hacia el centro detiene el
     * auto-scroll; soltar termina la sesión.
     */
    fun edgeZone(yPx: Float, geometry: EdgeGeometry): EdgeZone {
        if (!geometry.valid) return EdgeZone.NONE
        return when {
            yPx - geometry.zoneTopPx < geometry.topEdgePx ->
                EdgeZone.TOP
            geometry.zoneBottomPx - yPx < geometry.bottomEdgePx ->
                EdgeZone.BOTTOM
            else -> EdgeZone.NONE
        }
    }

    /**
     * Penetración firmada en la zona invisible completa (-1 en el
     * extremo físico superior, +1 en el fondo, 0 fuera), para
     * acelerar según la profundidad sobre toda la zona extendida.
     */
    fun edgeFraction(yPx: Float, geometry: EdgeGeometry): Float {
        if (!geometry.valid) return 0f
        val clamped = yPx.coerceIn(
            geometry.zoneTopPx, geometry.zoneBottomPx)
        return when (edgeZone(clamped, geometry)) {
            EdgeZone.TOP -> -(
                (geometry.topEdgePx -
                    (clamped - geometry.zoneTopPx)) /
                    geometry.topEdgePx)
            EdgeZone.BOTTOM -> (
                (geometry.bottomEdgePx -
                    (geometry.zoneBottomPx - clamped)) /
                    geometry.bottomEdgePx)
            EdgeZone.NONE -> 0f
        }.coerceIn(-1f, 1f)
    }

    /**
     * Velocidad de auto-scroll en px por frame. Cero fuera de las
     * zonas; signo negativo hacia arriba y positivo hacia abajo,
     * con aceleración cúbica según la profundidad en la zona
     * completa: suave al entrar, máxima solo en el borde físico
     * extremo y acotada a [maxPxPerFrame].
     */
    fun autoScrollPxPerFrame(
        yPx: Float,
        geometry: EdgeGeometry,
        maxPxPerFrame: Float
    ): Int {
        if (!geometry.valid || maxPxPerFrame <= 0f) return 0
        val rawFraction = edgeFraction(yPx, geometry)
        val fraction = rawFraction * rawFraction * rawFraction
        if (fraction == 0f) return 0
        val px = (fraction * maxPxPerFrame).toInt()
        // Dentro de la zona siempre hay movimiento, aunque sea 1 px.
        return if (px == 0) {
            if (fraction < 0) -1 else 1
        } else {
            px
        }
    }

    /**
     * Columna tocada dentro de una fila de celdas a partir de los
     * centros visibles: en el hueco entre celdas manda la más cercana,
     * para que recorrer no pierda elementos al pasar por el spacing.
     */
    fun nearestColumn(xPx: Float, cellCentersPx: List<Float>): Int {
        if (cellCentersPx.isEmpty()) return -1
        var best = 0
        var bestDistance = abs(xPx - cellCentersPx[0])
        for (index in 1 until cellCentersPx.size) {
            val distance = abs(xPx - cellCentersPx[index])
            if (distance < bestDistance) {
                best = index
                bestDistance = distance
            }
        }
        return best
    }

    /**
     * Rampa de velocidad del auto-scroll: la velocidad actual se
     * acerca a la objetivo con constante de tiempo, sin saltos al
     * entrar en el borde ni al cambiar de dirección. [dtMs] se
     * acota para que un frame perdido no acelere de golpe.
     */
    fun rampVelocity(
        currentPxPerFrame: Float,
        targetPxPerFrame: Float,
        dtMs: Long
    ): Float {
        if (targetPxPerFrame == 0f) return 0f
        val dt = dtMs.coerceIn(1L, 34L).toFloat()
        val alpha = 1f - kotlin.math.exp(-dt / 65f)
        val next = currentPxPerFrame +
            (targetPxPerFrame - currentPxPerFrame) * alpha
        // Arranque perceptible pero suave desde parado.
        return if (currentPxPerFrame == 0f &&
            kotlin.math.abs(next) < 1f
        ) {
            if (targetPxPerFrame < 0) -1f else 1f
        } else {
            next
        }
    }

    /** Padding superior según chrome visible: sin hueco heredado. */
    fun topPaddingPx(visibleChromePx: Int, gapPx: Int): Int =
        visibleChromePx.coerceAtLeast(0) + gapPx.coerceAtLeast(0)
}

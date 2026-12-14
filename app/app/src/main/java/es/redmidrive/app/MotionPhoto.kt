package es.redmidrive.app

/**
 * Foto en movimiento (motion photo, v1.38.0): lógica pura.
 *
 * El servidor detecta el MP4 incrustado tras la imagen (campos
 * is_motion/motion_offset/motion_length/motion_duration_ms en el
 * JSON del archivo) y lo sirve con Range autenticado en
 * GET /api/files/{id}/motion (?download=1 para copia). La app solo
 * reproduce/exporta ese vídeo: nunca toca el original.
 */
object MotionLogic {

    /** MIME del vídeo extraído que sirve el servidor. */
    const val VIDEO_MIME = "video/mp4"

    /** ¿Se ofrece reproducir/exportar el movimiento de este archivo? */
    fun isPlayable(file: DriveFile): Boolean =
        file.isMotion && !file.trashed

    /**
     * Badge de cuadrícula: símbolo de movimiento + duración si se
     * conoce («◉ 0:03»). Nunca nombre ni tamaño, como el resto de
     * badges esenciales de la celda.
     */
    fun badgeText(durationMs: Long?): String =
        if (durationMs != null && durationMs > 0) {
            "◉ ${PlayerLogic.formatTime(durationMs)}"
        } else {
            "◉"
        }

    /** Nombre de la copia del vídeo extraído: IMG_1.jpg -> IMG_1_motion.mp4. */
    fun videoFileName(originalName: String): String {
        val base = originalName.substringBeforeLast('.', originalName)
            .trim().ifBlank { "foto" }
        return if (base.endsWith("_motion", ignoreCase = true)) {
            "$base.mp4"
        } else {
            "${base}_motion.mp4"
        }
    }

    /** Tamaño declarado del vídeo, si el servidor lo conoce. */
    fun expectedLength(file: DriveFile): Long? =
        file.motionLength?.takeIf { it > 0 }

    /**
     * Verificación de la copia exportada: sin tamaño declarado no se
     * inventa un fallo; con tamaño, debe coincidir byte a byte.
     */
    fun lengthMatches(file: DriveFile, written: Long): Boolean =
        expectedLength(file)?.let { written == it } ?: (written > 0)

    // -- Mantener pulsado en el detalle: reproduce, al soltar pausa --

    enum class HoldPhase { IDLE, PRESSING, PLAYING }

    data class HoldState(val phase: HoldPhase = HoldPhase.IDLE) {
        val playing: Boolean get() = phase == HoldPhase.PLAYING
    }

    /** Dedo apoyado: aún no reproduce (un toque corto no hace nada). */
    fun onDown(state: HoldState): HoldState =
        HoldState(HoldPhase.PRESSING)

    /** Pulsación larga confirmada con el dedo aún apoyado: reproduce. */
    fun onLongPress(state: HoldState): HoldState =
        if (state.phase == HoldPhase.PRESSING) {
            HoldState(HoldPhase.PLAYING)
        } else {
            state
        }

    /** Soltar o cancelación del sistema (scroll): pausa y vuelve a la foto. */
    fun onUpOrCancel(state: HoldState): HoldState = HoldState()
}

package es.redmidrive.app.gallery

/**
 * FAB «Subir» animado (v1.40.0), lógica pura.
 *
 * El FAB sigue al chrome inmersivo: bajar mirando fotos lo retira
 * (desplazamiento hacia abajo + opacidad + escala, sin tocar el
 * layout), subir o volver arriba lo devuelve, y al detener el
 * scroll queda como haya asentado el chrome. Arrastrar el scrubber
 * de cronología lo oculta siempre, para no competir con la burbuja
 * mes/año ni tapar las fotos destino del salto. La selección, el
 * detalle y las ventanas sin FAB lo retiran del todo (GONE) fuera
 * de esta lógica; el padding inferior de la lista reserva siempre
 * su hueco, así nunca tapa la última fila ni al reaparecer.
 */
object GalleryFabLogic {

    const val ANIMATION_MS = 200L
    /** Recorrido de salida hacia abajo (dp). */
    const val HIDE_TRANSLATION_DP = 76f
    /** Fracción desde la que ya no debe recibir toques. */
    const val CLICKABLE_MAX_FRACTION = 0.5f

    /** Transformación derivada de la fracción oculta 0..1. */
    data class Transform(
        val hiddenFraction: Float,
        val alpha: Float,
        val translationYDp: Float,
        val scale: Float,
        val clickable: Boolean,
        /** Totalmente fuera: puede pasar a INVISIBLE. */
        val fullyHidden: Boolean
    )

    private fun eased(fraction: Float): Float {
        val p = fraction.coerceIn(0f, 1f)
        // Ease-in-out suave: acompaña al chrome sin tirones.
        return p * p * (3f - 2f * p)
    }

    fun transform(hiddenFraction: Float): Transform {
        val fraction = hiddenFraction.coerceIn(0f, 1f)
        val eased = eased(fraction)
        return Transform(
            hiddenFraction = fraction,
            alpha = 1f - eased,
            translationYDp = HIDE_TRANSLATION_DP * eased,
            scale = 1f - 0.18f * eased,
            clickable = fraction < CLICKABLE_MAX_FRACTION,
            fullyHidden = fraction >= 1f
        )
    }

    /**
     * Fracción oculta objetivo. Manda el chrome (su fracción ya
     * incluye bajar/subir/asentar); arriba del todo o con el chrome
     * forzado visible el FAB siempre está dentro, y el scrubbing
     * siempre lo retira aunque el chrome esté visible.
     */
    fun targetHiddenFraction(
        chromeHiddenFraction: Float,
        scrubbing: Boolean = false,
        atTop: Boolean = false,
        forceVisible: Boolean = false
    ): Float = when {
        scrubbing -> 1f
        atTop || forceVisible -> 0f
        else -> chromeHiddenFraction.coerceIn(0f, 1f)
    }

    /**
     * ¿Debe animarse el cambio o seguir 1:1? Durante el scroll el
     * FAB acompaña al dedo (sin animador); al asentar el chrome,
     * empezar/terminar el scrubbing o volver arriba, se anima.
     */
    fun shouldAnimate(
        fromFraction: Float,
        toFraction: Float,
        scrolling: Boolean,
        reduceMotion: Boolean = false
    ): Boolean = !scrolling && !reduceMotion &&
        kotlin.math.abs(toFraction - fromFraction) > 0.001f

    fun animationMs(reduceMotion: Boolean): Long =
        if (reduceMotion) 0L else ANIMATION_MS
}

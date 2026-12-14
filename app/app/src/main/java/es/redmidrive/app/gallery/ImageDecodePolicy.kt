package es.redmidrive.app.gallery

/**
 * Política pura de decodificación de miniaturas/previews (v1.21.0,
 * refactor guiado por métricas): decodificar a tamaño visible en vez
 * de fijo 512/1600. Una celda de cuadrícula de ~256 px con una
 * miniatura de 512×512 ocupaba 1 MiB en RAM; a 256×256 son 256 KiB
 * (×4 menos) y la caché LRU retiene ~4× más celdas al hacer scroll.
 */
object ImageDecodePolicy {
    private val BUCKETS = intArrayOf(128, 192, 256, 384, 512, 768, 1024, 1600)

    /** Bucket de caché: menor tamaño >= objetivo, acotado por tipo. */
    fun bucketFor(targetPx: Int, kindMaxPx: Int): Int {
        if (targetPx <= 0) return kindMaxPx
        val wanted = BUCKETS.firstOrNull { it >= targetPx } ?: kindMaxPx
        return minOf(wanted, kindMaxPx)
    }

    /**
     * Mayor muestreo potencia de 2 tal que el resultado sigue siendo
     * >= [maxDim] en ambas dimensiones (nunca se decodifica por
     * debajo del tamaño visible si la fuente lo permite).
     */
    fun sampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 1
        var sample = 1
        while (width / (sample * 2) >= maxDim &&
            height / (sample * 2) >= maxDim
        ) {
            sample *= 2
        }
        return sample
    }

    /** Bytes estimados ARGB_8888 tras muestrear (presupuesto memoria). */
    fun estimatedBytes(width: Int, height: Int, sample: Int): Long {
        if (width <= 0 || height <= 0 || sample <= 0) return 0
        return (width / sample).toLong() * (height / sample) * 4L
    }
}

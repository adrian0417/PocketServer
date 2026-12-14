package es.redmidrive.app.sharing

/**
 * Generador QR mínimo y local (sin dependencias): modo byte UTF-8,
 * corrección de errores M, versiones 1-10, máscara elegida por
 * penalización estándar. Suficiente para la URL LAN de un enlace
 * temporal (~72 caracteres → versión 6). Puro y testeable: devuelve
 * la matriz de módulos sin zona tranquila.
 */
object QrCode {

    class QrMatrix(val version: Int, val modules: Array<BooleanArray>) {
        val size: Int get() = modules.size
        fun dark(x: Int, y: Int): Boolean = modules[y][x]
    }

    // Nivel M, versiones 1..10 (índice 0 sin uso).
    private val ECC_PER_BLOCK =
        intArrayOf(-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val NUM_BLOCKS =
        intArrayOf(-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
    private val ALIGNMENT = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50)
    )

    fun encode(text: String): QrMatrix {
        val data = text.toByteArray(Charsets.UTF_8)
        for (version in 1..10) {
            val capacityBits = dataCapacityBits(version)
            val countBits = if (version <= 9) 8 else 16
            if (4 + countBits + data.size * 8 <= capacityBits) {
                return encodeVersion(data, version)
            }
        }
        throw IllegalArgumentException(
            "Texto demasiado largo para QR local (máx. versión 10-M)"
        )
    }

    private fun rawDataModules(version: Int): Int {
        var result = (16 * version + 128) * version + 64
        if (version >= 2) {
            val numAlign = version / 7 + 2
            result -= (25 * numAlign - 10) * numAlign - 55
            if (version >= 7) result -= 36
        }
        return result
    }

    private fun dataCapacityBits(version: Int): Int {
        val rawCodewords = rawDataModules(version) / 8
        val dataCodewords = rawCodewords -
            ECC_PER_BLOCK[version] * NUM_BLOCKS[version]
        return dataCodewords * 8
    }

    private fun encodeVersion(data: ByteArray, version: Int): QrMatrix {
        val codewords = dataCodewordsWithEcc(data, version)
        var best: Array<BooleanArray>? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val modules = drawMatrix(version, codewords, mask)
            val penalty = penaltyScore(modules)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                best = modules
            }
        }
        return QrMatrix(version, best!!)
    }

    private fun dataCodewordsWithEcc(data: ByteArray, version: Int): ByteArray {
        val capacityBits = dataCapacityBits(version)
        val bits = mutableListOf<Boolean>()
        fun append(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits += ((value ushr i) and 1) != 0
        }
        append(0b0100, 4) // modo byte
        append(data.size, if (version <= 9) 8 else 16)
        for (byte in data) append(byte.toInt() and 0xFF, 8)
        // Terminador, alineación a byte y bytes de relleno EC/11.
        append(0, minOf(4, capacityBits - bits.size))
        append(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < capacityBits) {
            append(pad, 8)
            pad = pad xor 0xEC xor 0x11
        }
        val dataCodewords = ByteArray(bits.size / 8)
        for (i in bits.indices) {
            if (bits[i]) {
                dataCodewords[i / 8] =
                    (dataCodewords[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
            }
        }
        // Bloques + ECC Reed-Solomon + entrelazado.
        val numBlocks = NUM_BLOCKS[version]
        val eccLen = ECC_PER_BLOCK[version]
        val rawCodewords = rawDataModules(version) / 8
        val numShortBlocks = numBlocks - rawCodewords % numBlocks
        val shortBlockLen = rawCodewords / numBlocks
        val divisor = reedSolomonDivisor(eccLen)
        val blocks = mutableListOf<ByteArray>()
        var offset = 0
        for (i in 0 until numBlocks) {
            val datLen = shortBlockLen - eccLen +
                if (i >= numShortBlocks) 1 else 0
            val blockData = dataCodewords.copyOfRange(offset, offset + datLen)
            offset += datLen
            val ecc = reedSolomonRemainder(blockData, divisor)
            val block = ByteArray(shortBlockLen + 1)
            blockData.copyInto(block)
            // En bloques cortos queda un byte de relleno entre datos y
            // ECC que el entrelazado salta (posición shortBlockLen-eccLen).
            ecc.copyInto(block, block.size - eccLen)
            blocks += block
        }
        val result = mutableListOf<Byte>()
        for (i in 0 until shortBlockLen + 1) {
            for ((index, block) in blocks.withIndex()) {
                if (i != shortBlockLen - eccLen || index >= numShortBlocks) {
                    result += block[i]
                }
            }
        }
        return result.toByteArray()
    }

    private fun reedSolomonDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in result.indices) {
                result[j] = reedSolomonMultiply(result[j].toInt() and 0xFF, root)
                    .toByte()
                if (j + 1 < result.size) {
                    result[j] = (result[j].toInt() xor
                        (result[j + 1].toInt() and 0xFF)).toByte()
                }
            }
            root = reedSolomonMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val result = ByteArray(divisor.size)
        for (byte in data) {
            val factor = (byte.toInt() and 0xFF) xor (result[0].toInt() and 0xFF)
            result.copyInto(result, 0, 1, result.size)
            result[result.size - 1] = 0
            for (i in result.indices) {
                result[i] = (result[i].toInt() xor reedSolomonMultiply(
                    divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }

    private fun reedSolomonMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor if ((z ushr 7) != 0) 0x11D else 0
            if (((y ushr i) and 1) != 0) z = z xor x
        }
        return z and 0xFF
    }

    private fun drawMatrix(
        version: Int, codewords: ByteArray, mask: Int
    ): Array<BooleanArray> {
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val function = Array(size) { BooleanArray(size) }
        fun set(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                modules[y][x] = dark
                function[y][x] = true
            }
        }
        // Temporización.
        for (i in 0 until size) {
            set(6, i, i % 2 == 0)
            set(i, 6, i % 2 == 0)
        }
        // Buscadores con separadores.
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                set(cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
        finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
        // Alineación.
        val align = ALIGNMENT[version]
        for ((i, cy) in align.withIndex()) {
            for ((j, cx) in align.withIndex()) {
                if (!((i == 0 && j == 0) || (i == 0 && j == align.size - 1) ||
                        (i == align.size - 1 && j == 0))
                ) {
                    for (dy in -2..2) for (dx in -2..2) {
                        set(cx + dx, cy + dy,
                            maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
                    }
                }
            }
        }
        // Reserva de formato (se rellena al final) y módulo oscuro.
        drawFormatBits(modules, function, mask)
        if (version >= 7) {
            var rem = version
            for (i in 0 until 12) {
                rem = (rem shl 1) xor if ((rem ushr 11) != 0) 0x1F25 else 0
            }
            val bits = version shl 12 or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                set(size - 11 + i % 3, i / 3, dark)
                set(i / 3, size - 11 + i % 3, dark)
            }
        }
        // Datos en zigzag desde abajo a la derecha, saltando columna 6.
        var bitIndex = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vertical in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vertical else vertical
                    if (!function[y][x]) {
                        var dark = false
                        if (bitIndex < totalBits) {
                            dark = ((codewords[bitIndex / 8].toInt() ushr
                                (7 - bitIndex % 8)) and 1) != 0
                            bitIndex++
                        }
                        if (maskBit(mask, x, y)) dark = !dark
                        modules[y][x] = dark
                    }
                }
            }
            right -= 2
        }
        return modules
    }

    private fun maskBit(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
        else -> false
    }

    private fun drawFormatBits(
        modules: Array<BooleanArray>,
        function: Array<BooleanArray>,
        mask: Int
    ) {
        val size = modules.size
        // Nivel M = 0b00; datos = nivel(2) + máscara(3), BCH(10) + xor.
        val data = mask
        var rem = data
        for (i in 0 until 10) {
            rem = (rem shl 1) xor if ((rem ushr 9) != 0) 0x537 else 0
        }
        val bits = (data shl 10 or rem) xor 0x5412
        fun set(x: Int, y: Int, dark: Boolean) {
            modules[y][x] = dark
            function[y][x] = true
        }
        fun bit(i: Int) = ((bits ushr i) and 1) != 0
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(size - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true) // módulo oscuro
    }

    // Penalización estándar para elegir máscara (reglas N1..N4).
    private fun penaltyScore(modules: Array<BooleanArray>): Int {
        val size = modules.size
        var result = 0
        // Filas y columnas: rachas >= 5.
        for (y in 0 until size) {
            result += runPenalty((0 until size).map { modules[y][it] })
            result += runPenalty((0 until size).map { modules[it][y] })
        }
        // Bloques 2x2 del mismo color.
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val color = modules[y][x]
            if (color == modules[y][x + 1] && color == modules[y + 1][x] &&
                color == modules[y + 1][x + 1]
            ) result += 3
        }
        // Patrón tipo buscador con zona clara.
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (x + 7 <= size && isFinderLike(
                        (0 until 7).map { modules[y][x + it] }) &&
                    (x == 0 || x + 11 <= size && clearRun(modules, y, x + 7, 4, true) ||
                        x >= 4 && clearRun(modules, y, x - 4, 4, true))
                ) result += 40
                if (y + 7 <= size && isFinderLike(
                        (0 until 7).map { modules[y + it][x] }) &&
                    (y == 0 || y + 11 <= size && clearRun(modules, x, y + 7, 4, false) ||
                        y >= 4 && clearRun(modules, x, y - 4, 4, false))
                ) result += 40
            }
        }
        // Proporción de módulos oscuros.
        val dark = modules.sumOf { row -> row.count { it } }
        val total = size * size
        val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
        result += maxOf(0, k) * 10
        return result
    }

    private fun runPenalty(line: List<Boolean>): Int {
        var result = 0
        var runColor = line[0]
        var runLength = 1
        for (i in 1 until line.size) {
            if (line[i] == runColor) {
                runLength++
            } else {
                if (runLength >= 5) result += 3 + (runLength - 5)
                runColor = line[i]
                runLength = 1
            }
        }
        if (runLength >= 5) result += 3 + (runLength - 5)
        return result
    }

    private fun isFinderLike(cells: List<Boolean>): Boolean =
        cells == listOf(true, false, true, true, true, false, true)

    private fun clearRun(
        modules: Array<BooleanArray>, fixed: Int, start: Int,
        length: Int, horizontal: Boolean
    ): Boolean {
        for (i in 0 until length) {
            val dark = if (horizontal) modules[fixed][start + i]
            else modules[start + i][fixed]
            if (dark) return false
        }
        return true
    }
}

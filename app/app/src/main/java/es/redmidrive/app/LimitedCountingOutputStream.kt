package es.redmidrive.app

import java.io.IOException
import java.io.OutputStream

/**
 * OutputStream contador con límite duro, reutilizable y testeable en JVM.
 *
 * Delega directamente en el stream subyacente en TODOS los métodos write.
 * No hereda de FilterOutputStream a propósito: su write(ByteArray,off,len)
 * delega byte a byte en write(Int), y si write(Int) vuelve a
 * write(ByteArray,0,1) se produce recursión infinita (StackOverflowError
 * del visor PDF en v1.6.0–v1.7.1).
 */
class LimitedCountingOutputStream(
    private val out: OutputStream,
    private val maxBytes: Long,
    private val limitMessage: String = "Se superó el límite de tamaño."
) : OutputStream() {

    var written: Long = 0L
        private set

    private fun account(count: Int) {
        if (count < 0) throw IndexOutOfBoundsException("count < 0")
        if (written + count > maxBytes) {
            throw DriveException(0, limitMessage)
        }
        written += count
    }

    override fun write(b: Int) {
        account(1)
        out.write(b)
    }

    override fun write(b: ByteArray) {
        write(b, 0, b.size)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || off + len > b.size) {
            throw IndexOutOfBoundsException(
                "off=$off len=$len size=${b.size}"
            )
        }
        if (len == 0) return
        account(len)
        out.write(b, off, len)
    }

    @Throws(IOException::class)
    override fun flush() = out.flush()

    @Throws(IOException::class)
    override fun close() = out.close()
}

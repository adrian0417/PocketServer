package es.redmidrive.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Regresión del StackOverflowError del visor PDF (v1.7.2). */
class LimitedCountingOutputStreamTest {

    @Test
    fun `escribe array e int sin recursion y cuenta bytes`() {
        val sink = ByteArrayOutputStream()
        val counting = LimitedCountingOutputStream(sink, maxBytes = 1024)
        // DigestOutputStream.write(array) acaba llamando a write(array,off,len)
        // del stream envuelto: era la ruta que recursaba infinitamente.
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(counting, digest).use { out ->
            out.write("hola ".toByteArray(Charsets.UTF_8))
            out.write('P'.code)
            out.write("DF".toByteArray(Charsets.UTF_8), 0, 2)
            out.write(ByteArray(0))
        }
        assertEquals(8L, counting.written)
        assertArrayEquals(
            "hola PDF".toByteArray(Charsets.UTF_8), sink.toByteArray()
        )
    }

    @Test
    fun `limite duro rechaza antes de escribir el exceso`() {
        val sink = ByteArrayOutputStream()
        val counting = LimitedCountingOutputStream(sink, maxBytes = 4)
        counting.write(byteArrayOf(1, 2, 3))
        assertThrows(DriveException::class.java) {
            counting.write(byteArrayOf(4, 5))
        }
        assertThrows(DriveException::class.java) {
            counting.write(byteArrayOf(4, 5), 0, 2)
        }
        counting.write(4)
        assertThrows(DriveException::class.java) { counting.write(5) }
        assertEquals(4L, counting.written)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), sink.toByteArray())
    }

    @Test
    fun `rangos invalidos lanzan IndexOutOfBounds`() {
        val counting = LimitedCountingOutputStream(
            ByteArrayOutputStream(), maxBytes = 16
        )
        assertThrows(IndexOutOfBoundsException::class.java) {
            counting.write(byteArrayOf(1), 1, 1)
        }
        assertThrows(IndexOutOfBoundsException::class.java) {
            counting.write(byteArrayOf(1), -1, 1)
        }
    }
}

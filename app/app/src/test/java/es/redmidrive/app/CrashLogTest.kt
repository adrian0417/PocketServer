package es.redmidrive.app

import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogTest {

    @Test
    fun formatIncludesWhereErrorAndTrace() {
        val text = CrashLog.format(
            "galería",
            IllegalStateException("boom de prueba"),
            1_700_000_000_000L
        )
        assertTrue(text.contains("Dónde: galería"))
        assertTrue(text.contains("IllegalStateException"))
        assertTrue(text.contains("boom de prueba"))
        assertTrue(text.contains("CrashLogTest"))
    }

    @Test
    fun formatIsBounded() {
        val deep = generateSequence(IllegalStateException("nivel")) { cause ->
            IllegalStateException("nivel", cause)
        }.take(200).last()
        val text = CrashLog.format("arranque", deep, 0L)
        assertTrue(text.length <= 12_000)
    }
}

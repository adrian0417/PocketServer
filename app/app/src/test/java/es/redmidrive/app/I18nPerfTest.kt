package es.redmidrive.app

import es.redmidrive.app.i18n.I18n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresión v1.47.3: la traducción compuesta recursiva de v1.47.2
 * costaba 10-90 ms/texto en JVM y se invocaba en el hilo principal
 * al crear vistas, en translateTree y en cada snapshot de subida;
 * en el realme con English la app se cerraba cada dos por tres
 * (ANR/muerte del proceso; el servidor registraba ciclos
 * health→stats→cluster→home de reinicio del cliente).
 *
 * Aquí se fija: mismo resultado, caché efectiva en repetidos,
 * textos patológicos con muchos separadores sin StackOverflow y
 * textos muy largos sin coste combinatorio.
 */
class I18nPerfTest {

    private fun en(text: String) = I18n.translateUiText(text, "en")

    @Test
    fun composedTextsStillTranslateWhole() {
        val steps = "› 1. Crear el paquete en el servidor  ← estás aquí\n" +
            "   2. Descargarlo y copiarlo fuera (disco, PC o nube)\n" +
            "   3. Confirmar la copia externa\n\n" +
            "Crear o descargar no basta: hasta confirmar, sigue " +
            "habiendo una sola copia real."
        val out = en(steps)
        assertTrue(out, out.contains(
            "1. Create the package on the server"))
        assertTrue(out, out.contains("you are here"))
        assertFalse(out, I18n.hasSpanishResidual(
            out.replace(Regex("«[^»]*»"), "«»")))
        // Idempotente y estable entre llamadas (caché).
        assertEquals(out, en(steps))
        assertEquals(out, en(out))
    }

    @Test
    fun repeatedTranslationIsCached() {
        val text = "Progreso de subida: Subida en espera · 12 %. " +
            "Histórico activado: la próxima tanda subirá por Wi-Fi; " +
            "pulsa «Sincronizar ahora» para adelantarla.. " +
            "Pulsa para abrir Sincronización."
        en(text) // primera vez: índices + traducción
        val start = System.nanoTime()
        repeat(500) { en(text) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        // Sin caché eran ~500 × 10-50 ms; con caché, ~0.
        assertTrue("500 repetidas tardaron ${elapsedMs} ms",
            elapsedMs < 2_000)
    }

    @Test
    fun pathologicalSeparatorsDoNotExplode() {
        val nasty = (1..60).joinToString(", ") {
            "texto desconocido número $it; con separadores · varios" +
                " — y frases. Otra frase más aquí"
        }
        val start = System.nanoTime()
        val out = en(nasty)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(out.isNotEmpty())
        assertTrue("patológico tardó ${elapsedMs} ms",
            elapsedMs < 5_000)
    }

    @Test
    fun nestedLabelsDoNotStackOverflow() {
        var text = "la carpeta de fotos"
        repeat(40) { text = "Estado: $text" }
        val out = en(text)
        assertTrue(out.isNotEmpty())
    }

    @Test
    fun veryLongTextReturnsUnchanged() {
        val long = "palabra ".repeat(2_000)
        assertEquals(long, en(long))
    }

    @Test
    fun nestedPatternsAndCrashlogStayFast() {
        // «Error:» anidado era exponencial en v1.47.2 (×10 = 2,9 s).
        val nested = "Error: ".repeat(12) + "fallo de red, reintenta"
        var start = System.nanoTime()
        assertTrue(en(nested).isNotEmpty())
        assertTrue("Error anidado tardó",
            (System.nanoTime() - start) / 1_000_000 < 2_000)
        // Crashlog de 14 líneas: 5-10 s en v1.47.2.
        val crashlog = (1..14).joinToString("\n") {
            "at es.redmidrive.app.MainActivity.onCreate(MainActivity.kt:$it)" +
                " — hilo principal, estado: error, detalle: sin conexión"
        }
        start = System.nanoTime()
        assertTrue(en(crashlog).isNotEmpty())
        assertTrue("crashlog tardó",
            (System.nanoTime() - start) / 1_000_000 < 2_000)
        // «Subiendo »×400: StackOverflow en v1.47.2.
        assertTrue(en("Subiendo ".repeat(400) + "foto.jpg")
            .isNotEmpty())
    }

    @Test
    fun warmUpIsSafeAndIdempotent() {
        I18n.warmUp()
        I18n.warmUp()
        assertEquals("Cancel", en("Cancelar"))
    }
}

package es.redmidrive.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemeStyle
import es.redmidrive.app.theme.ThemeTokens

/**
 * Aurora Material (v1.16.0): parser/validador CSV, contraste AA de las
 * cuatro paletas en claro/oscuro, fallback seguro y export reimportable.
 */
class ThemeTokensTest {

    private fun shippedCsv(): String {
        // Manual build: cwd = raíz del proyecto. Android Studio: módulo app.
        val candidates = listOf(
            File("app/src/main/assets/theme-tokens.csv"),
            File("src/main/assets/theme-tokens.csv")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("No se encuentra theme-tokens.csv en ${candidates}")
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun shippedCsvParsesCleanAndAllPalettesPassAA() {
        val doc = ThemeTokens.parse(shippedCsv())
        assertEquals(ThemeTokens.CSV_VERSION, doc.version)
        assertTrue(
            "Filas rechazadas: ${doc.diagnostics}",
            doc.diagnostics.isEmpty()
        )
        for (palette in ThemePalette.values()) {
            for (dark in listOf(false, true)) {
                val resolved = doc.resolve(palette, dark)
                assertFalse(
                    "${palette.label} dark=$dark usa fallback",
                    resolved.usedFallback
                )
                val failures =
                    ThemeTokens.contrastFailures(resolved.colors)
                assertTrue(
                    "${palette.label} dark=$dark contraste: $failures",
                    failures.isEmpty()
                )
                // Aurora: tarjetas suaves 18–24 dp, toque >= 48 dp.
                assertTrue(resolved.dim("radius.card") in 18f..24f)
                assertTrue(resolved.dim("space.touch") >= 48f)
            }
        }
        // Las paletas realmente difieren en el primario.
        val primaries = ThemePalette.values().map {
            doc.resolve(it, dark = false).color("primary")
        }
        assertEquals(primaries.size, primaries.toSet().size)
    }

    @Test
    fun builtinFallbackPassesAA() {
        for (dark in listOf(false, true)) {
            val resolved = ThemeTokens.builtinDocument()
                .resolve(ThemePalette.OCEANO, dark)
            assertTrue(resolved.usedFallback)
            assertTrue(
                ThemeTokens.contrastFailures(resolved.colors).isEmpty()
            )
        }
    }

    @Test
    fun invalidRowsRejectedWithDiagnosticsAndFallback() {
        val csv = """
            # redmi-drive-theme-tokens;version=1
            token,style,palette,mode,value
            color.primary,aurora,oceano,light,#006B7A
            color.inventado,aurora,oceano,light,#000000
            color.surface,aurora,oceano,light,blanco
            color.surface,aurora,oceano,light,#FFF
            radius.card,aurora,*,*,200dp
            radius.card,aurora,*,*,20sp
            type.body,aurora,*,*,8sp
            space.touch,aurora,*,*,20dp
            color.primary,glass,oceano,light,#000000
            color.primary,aurora,neon,light,#000000
            color.primary,aurora,oceano,sepia,#000000
            color.primary,aurora,oceano
        """.trimIndent()
        val doc = ThemeTokens.parse(csv)
        assertEquals(1, doc.rows.size)
        assertEquals(11, doc.diagnostics.size)
        // Diagnóstico con línea real de cada fila rechazada.
        assertTrue(doc.diagnostics.all { it.line in 4..14 })
        assertTrue(doc.diagnostics.any { "desconocido" in it.reason })
        assertTrue(doc.diagnostics.any { "rango" in it.reason })
        val resolved = doc.resolve(ThemePalette.OCEANO, dark = false)
        assertEquals(
            ThemeTokens.parseHex("#006B7A"),
            resolved.color("primary")
        )
        // El resto cae al fallback, sin romper contraste.
        assertTrue(resolved.usedFallback)
        assertTrue(
            ThemeTokens.contrastFailures(resolved.colors).isEmpty()
        )
    }

    @Test
    fun contrastFailureDiscardsPaletteToDefault() {
        // Texto casi igual al fondo: AA imposible -> paleta descartada.
        val csv = """
            token,style,palette,mode,value
            color.background,aurora,bosque,light,#FFFFFF
            color.surface,aurora,bosque,light,#FFFFFF
            color.onBackground,aurora,bosque,light,#FEFEFE
            color.onSurface,aurora,bosque,light,#FEFEFE
            color.muted,aurora,bosque,light,#FEFEFE
        """.trimIndent()
        val doc = ThemeTokens.parse(csv)
        val resolved = doc.resolve(ThemePalette.BOSQUE, dark = false)
        assertTrue(resolved.usedFallback)
        assertTrue(
            resolved.diagnostics.any { "Contraste AA" in it.reason }
        )
        assertTrue(
            ThemeTokens.contrastFailures(resolved.colors).isEmpty()
        )
    }

    @Test
    fun wildcardPrecedenceAndLastRowWins() {
        val csv = """
            token,style,palette,mode,value
            color.primary,aurora,*,*,#111111
            color.primary,aurora,*,light,#222222
            color.primary,aurora,oceano,*,#333333
            color.primary,aurora,oceano,light,#006B7A
            color.primary,aurora,oceano,light,#005A66
            radius.card,aurora,*,*,18dp
            radius.card,aurora,oceano,*,24dp
        """.trimIndent()
        val doc = ThemeTokens.parse(csv)
        assertEquals(
            ThemeTokens.parseHex("#005A66"),
            doc.resolve(ThemePalette.OCEANO, false).color("primary")
        )
        assertEquals(
            24f, doc.resolve(ThemePalette.OCEANO, false)
                .dim("radius.card"), 0.01f
        )
        assertEquals(
            18f, doc.resolve(ThemePalette.BOSQUE, false)
                .dim("radius.card"), 0.01f
        )
    }

    @Test
    fun missingHeaderAndFutureVersionFallBackSafely() {
        val noHeader = ThemeTokens.parse("color.primary,aurora,*,*,#000000")
        assertTrue(noHeader.rows.isEmpty())
        assertTrue(noHeader.diagnostics.isNotEmpty())
        val future = ThemeTokens.parse(
            "# redmi-drive-theme-tokens;version=99\n" +
                "token,style,palette,mode,value\n" +
                "color.primary,aurora,*,*,#000000\n"
        )
        assertTrue(future.rows.isEmpty())
        assertTrue(
            future.diagnostics.any { "no soportada" in it.reason }
        )
        val empty = ThemeTokens.parse("")
        assertTrue(
            ThemeTokens.contrastFailures(
                empty.resolve(ThemePalette.DEFAULT, true).colors
            ).isEmpty()
        )
    }

    @Test
    fun exportRoundTripsThroughParser() {
        val doc = ThemeTokens.parse(shippedCsv())
        for (palette in ThemePalette.values()) {
            val exported = doc.exportCsv(palette)
            assertTrue(exported.contains("# neststore-theme-tokens;"))
            val reparsed = ThemeTokens.parse(exported)
            assertTrue(
                "${palette.label}: ${reparsed.diagnostics}",
                reparsed.diagnostics.isEmpty()
            )
            for (dark in listOf(false, true)) {
                assertEquals(
                    doc.resolve(palette, dark).colors,
                    reparsed.resolve(palette, dark).colors
                )
                assertEquals(
                    doc.resolve(palette, dark).dims,
                    reparsed.resolve(palette, dark).dims
                )
            }
        }
    }

    @Test
    fun paletteAndStyleDecodeDefaults() {
        assertEquals(ThemePalette.DEFAULT, ThemePalette.decode(null))
        assertEquals(ThemePalette.DEFAULT, ThemePalette.decode("neon"))
        assertEquals(ThemePalette.OCEANO, ThemePalette.decode("oceano"))
        assertEquals(ThemeStyle.AURORA, ThemeStyle.decode(null))
        assertEquals(ThemeStyle.AURORA, ThemeStyle.decode("glass"))
    }

    @Test
    fun overlayContrastUsesWorstCasePhoto() {
        val overlay = ThemeTokens.parseHex("#CC101418")!!
        val white = ThemeTokens.parseHex("#FFFFFF")!!
        assertTrue(ThemeTokens.contrastRatio(white, overlay) >= 4.5)
        // Un velo casi transparente no puede prometer AA sobre foto clara.
        val faint = ThemeTokens.parseHex("#20101418")!!
        assertTrue(ThemeTokens.contrastRatio(white, faint) < 4.5)
    }
}

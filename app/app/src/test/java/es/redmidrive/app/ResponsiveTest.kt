package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decisiones responsive: breakpoints, columnas, etiquetas, filas y alto
 * de navegación con insets para anchos representativos, landscape y
 * fuente grande. Sin Robolectric en el proyecto, la construcción de
 * vistas se audita estáticamente y la lógica de medidas se prueba aquí.
 */
class ResponsiveTest {

    private fun window(width: Int, height: Int = 800, fontScale: Float = 1f) =
        Responsive.Window(width, height, fontScale)

    @Test
    fun `breakpoints compact medium expanded`() {
        assertEquals(Responsive.WindowClass.COMPACT, Responsive.windowClass(320))
        assertEquals(Responsive.WindowClass.COMPACT, Responsive.windowClass(599))
        assertEquals(Responsive.WindowClass.MEDIUM, Responsive.windowClass(600))
        assertEquals(Responsive.WindowClass.MEDIUM, Responsive.windowClass(839))
        assertEquals(Responsive.WindowClass.EXPANDED, Responsive.windowClass(840))
        assertEquals(Responsive.WindowClass.EXPANDED, Responsive.windowClass(1280))
    }

    @Test
    fun `columnas de galeria por ancho`() {
        assertEquals(2, Responsive.galleryColumns(window(320)))
        assertEquals(3, Responsive.galleryColumns(window(360)))
        assertEquals(3, Responsive.galleryColumns(window(411)))
        assertEquals(5, Responsive.galleryColumns(window(600)))
        assertEquals(6, Responsive.galleryColumns(window(840)))
        assertEquals(6, Responsive.galleryColumns(window(1280)))
    }

    @Test
    fun `columnas en landscape y con fuente grande`() {
        // Teléfono en horizontal: más columnas, celdas razonables.
        val landscape = window(800, height = 360)
        assertTrue(Responsive.galleryColumns(landscape) >= 4)
        assertTrue(landscape.isShort)
        // Fuente grande: menos columnas para que el nombre quepa.
        assertEquals(2, Responsive.galleryColumns(window(360, fontScale = 1.5f)))
        assertTrue(
            Responsive.galleryColumns(window(411, fontScale = 1.5f)) <=
                Responsive.galleryColumns(window(411))
        )
    }

    @Test
    fun `celda y miniatura consistentes`() {
        for (width in listOf(320, 360, 411, 600, 840)) {
            val w = window(width)
            val columns = Responsive.galleryColumns(w)
            val cell = Responsive.galleryCellWidthDp(w, columns)
            assertTrue("celda $cell en $width", cell in 72..220)
            val thumb = Responsive.galleryThumbHeightDp(cell)
            assertTrue(thumb in 64..168)
        }
    }

    @Test
    fun `gutter fino y carril de scrubber solo cuando es visible`() {
        // Separación entre fotos: 3 dp en cualquier ancho/densidad.
        for (width in listOf(320, 360, 411, 600, 840)) {
            assertEquals(3, Responsive.gallerySpacingDp(window(width)))
        }
        assertEquals(3, Responsive.GALLERY_GUTTER_DP)
        // Sin scrubber manda el padding de pantalla; con scrubber
        // se reserva su carril entero a la derecha.
        val phone = window(411)
        assertEquals(16, Responsive.galleryRightPaddingDp(phone, false))
        assertEquals(
            Responsive.SCRUBBER_LANE_DP,
            Responsive.galleryRightPaddingDp(phone, true))
        assertEquals(
            411 - 16 - Responsive.SCRUBBER_LANE_DP,
            Responsive.galleryAvailableWidthDp(phone, scrubberLane = true))
        assertEquals(
            411 - 32,
            Responsive.galleryAvailableWidthDp(phone, scrubberLane = false))
        // En expanded el carril sigue ganando al padding (32 dp).
        assertEquals(
            Responsive.SCRUBBER_LANE_DP,
            Responsive.galleryRightPaddingDp(window(840), true))
        assertEquals(32, Responsive.galleryRightPaddingDp(window(840), false))
    }

    @Test
    fun `etiqueta de sincronizacion nunca se parte`() {
        assertEquals(
            "Sincronizar",
            Responsive.navLabel("Sincronización", window(320))
        )
        assertEquals(
            "Sincronizar",
            Responsive.navLabel("Sincronización", window(411))
        )
        assertEquals(
            "Sincronización",
            Responsive.navLabel("Sincronización", window(600))
        )
        // Fuente grande acorta aunque haya ancho.
        assertEquals(
            "Sincronizar",
            Responsive.navLabel("Sincronización", window(600, fontScale = 1.3f))
        )
        // El resto de etiquetas no cambian.
        assertEquals("Galería", Responsive.navLabel("Galería", window(320)))
        assertEquals("Ajustes", Responsive.navLabel("Ajustes", window(320)))
    }

    @Test
    fun `rail solo en expanded con alto suficiente`() {
        assertFalse(Responsive.useNavRail(window(411)))
        assertFalse(Responsive.useNavRail(window(600)))
        assertTrue(Responsive.useNavRail(window(840, height = 800)))
        assertFalse(Responsive.useNavRail(window(840, height = 400)))
    }

    @Test
    fun `fab solo en compact vertical`() {
        assertTrue(Responsive.useUploadFab(window(411, height = 800)))
        assertFalse(Responsive.useUploadFab(window(800, height = 360)))
        assertFalse(Responsive.useUploadFab(window(600, height = 900)))
        assertFalse(Responsive.useUploadFab(window(840, height = 900)))
        assertTrue(
            Responsive.galleryBottomPaddingDp(window(411, height = 800)) >
                Responsive.galleryBottomPaddingDp(window(840, height = 900))
        )
    }

    @Test
    fun `cabecera compacta con poco alto`() {
        assertEquals(26f, Responsive.headerTitleSp(window(411, height = 800)))
        assertEquals(20f, Responsive.headerTitleSp(window(800, height = 360)))
        assertEquals(1, Responsive.headerSubtitleMaxLines(window(800, height = 360)))
        assertEquals(3, Responsive.headerSubtitleMaxLines(window(411, height = 800)))
        assertFalse(Responsive.showHeaderSubtitle(window(411, height = 320)))
    }

    @Test
    fun `filas de botones se apilan en estrecho o fuente grande`() {
        assertTrue(Responsive.stackButtonRow(window(320)))
        assertTrue(Responsive.stackButtonRow(window(360)))
        assertFalse(Responsive.stackButtonRow(window(411)))
        assertTrue(Responsive.stackButtonRow(window(411, fontScale = 1.5f)))
        assertTrue(Responsive.stackButtonRow(window(500), buttonCount = 4))
        assertFalse(Responsive.stackButtonRow(window(840), buttonCount = 4))
    }

    @Test
    fun `padding y ancho maximo por ventana`() {
        assertEquals(12, Responsive.screenPaddingDp(window(320)))
        assertEquals(16, Responsive.screenPaddingDp(window(411)))
        assertEquals(24, Responsive.screenPaddingDp(window(600)))
        assertEquals(32, Responsive.screenPaddingDp(window(840)))
        assertEquals(12, Responsive.screenPaddingDp(window(411, fontScale = 1.5f)))
        assertEquals(Int.MAX_VALUE, Responsive.contentMaxWidthDp(window(411)))
        assertTrue(Responsive.contentMaxWidthDp(window(840)) in 900..1200)
    }

    @Test
    fun `preview del detalle acotada`() {
        assertTrue(Responsive.detailPreviewHeightDp(window(411, height = 800)) in 180..420)
        assertTrue(Responsive.detailPreviewHeightDp(window(800, height = 360)) in 180..420)
        assertEquals(420, Responsive.detailPreviewHeightDp(window(840, height = 1400)))
    }

    @Test
    fun `detalle respeta aspecto real sin franja vacia`() {
        val phone = window(411, height = 915)
        // Captura Adrian: 4096x2304 en ancho util 379 dp -> 379x213.
        assertEquals(
            379 to 213,
            Responsive.detailMediaSizeDp(phone, 4096, 2304)
        )
        // 4:3, vertical y panoramica conservan proporcion.
        assertEquals(
            379 to 284,
            Responsive.detailMediaSizeDp(phone, 4000, 3000)
        )
        val vertical = Responsive.detailMediaSizeDp(phone, 3000, 4000)
        assertEquals(379 to 505, vertical)
        val pano = Responsive.detailMediaSizeDp(phone, 6000, 2000)
        assertEquals(379 to 126, pano)
        // Landscape: manda el alto maximo y el ancho se reduce centrado.
        val landscape = Responsive.detailMediaSizeDp(
            window(915, height = 411), 3000, 4000
        )
        assertTrue(landscape.second <= 279)
        assertTrue(
            kotlin.math.abs(
                landscape.first.toDouble() / landscape.second - 0.75
            ) < 0.02
        )
        // Fuente grande reduce padding util pero no deforma.
        val largeFont = Responsive.detailMediaSizeDp(
            window(411, height = 915, fontScale = 1.5f), 4096, 2304
        )
        assertTrue(
            kotlin.math.abs(
                largeFont.first.toDouble() / largeFont.second -
                    4096.0 / 2304.0
            ) < 0.02
        )
        // Sin dimensiones: provisional 4:3, reajustable al decodificar.
        assertEquals(
            379 to 284,
            Responsive.detailMediaSizeDp(phone, null, null)
        )
    }

    @Test
    fun `alto navegacion suma inset sin recortar contenido`() {
        for (width in listOf(320, 411, 600)) {
            for (fontScale in listOf(1f, 1.3f, 1.5f)) {
                val w = window(width, fontScale = fontScale)
                val content = Responsive.navBarHeightDp(w)
                // El destino completo (icono+etiqueta+píldora) cabe
                // dentro de la cápsula: padding de barra + márgenes y
                // padding de cápsula + contenido del destino. Sin
                // reservar la cápsula, Notes/NestStore se recortaban
                // en vertical aunque Home/Settings se vieran bien.
                val capsuleChrome =
                    2 * (Responsive.NAV_CAPSULE_MARGIN_DP +
                        Responsive.NAV_CAPSULE_PADDING_DP)
                assertEquals(
                    Responsive.NAV_BAR_TOP_PADDING_DP + capsuleChrome +
                        Responsive.navItemContentHeightDp(w) +
                        Responsive.NAV_BAR_BOTTOM_PADDING_DP,
                    content
                )
                for (inset in listOf(0, 24, 48)) {
                    assertEquals(
                        content + inset,
                        Responsive.navBarTotalHeightDp(w, inset)
                    )
                    assertEquals(
                        Responsive.NAV_BAR_BOTTOM_PADDING_DP + inset,
                        Responsive.navBarBottomPaddingDp(inset)
                    )
                    // Área que queda para el destino dentro de la
                    // cápsula tras padding de barra, cápsula e inset.
                    val usable = Responsive.navBarTotalHeightDp(w, inset) -
                        Responsive.NAV_BAR_TOP_PADDING_DP -
                        Responsive.navBarBottomPaddingDp(inset) -
                        capsuleChrome
                    assertEquals(
                        Responsive.navItemContentHeightDp(w), usable)
                    // Home/Settings, fuera de la cápsula, también caben.
                    assertTrue(
                        usable + capsuleChrome >=
                            Responsive.navItemContentHeightDp(w))
                }
            }
        }
        // Insets negativos imposibles no restan alto.
        assertEquals(
            Responsive.navBarHeightDp(window(411)),
            Responsive.navBarTotalHeightDp(window(411), -10)
        )
        assertEquals(
            Responsive.NAV_BAR_BOTTOM_PADDING_DP,
            Responsive.navBarBottomPaddingDp(-10))
    }

    @Test
    fun `etiqueta y destino crecen con la fuente`() {
        assertEquals(20, Responsive.navLabelHeightDp(window(411)))
        assertTrue(
            Responsive.navLabelHeightDp(window(411, fontScale = 1.5f)) >= 30
        )
        assertTrue(
            Responsive.navBarHeightDp(window(411, fontScale = 1.5f)) >
                Responsive.navBarHeightDp(window(411))
        )
        // Expanded usa rail; compact/medium conservan barra inferior.
        assertFalse(Responsive.useNavRail(window(600, height = 900)))
        assertTrue(Responsive.useNavRail(window(840, height = 900)))
    }
}

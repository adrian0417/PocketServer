package es.redmidrive.app

import es.redmidrive.app.cleanup.CompareCopy
import es.redmidrive.app.cleanup.CompareLayout
import es.redmidrive.app.cleanup.DuplicateCompareLogic
import es.redmidrive.app.cleanup.DuplicateSelection
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemeTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comparación visual de duplicados exactos (v1.23.0). */
class DuplicateCompareTest {

    private fun file(
        id: String,
        folder: String = "DCIM/Camera",
        favorite: Boolean = false,
        createdAt: Long = 100,
        albums: List<AlbumRef> = emptyList(),
        takenAt: Long? = null,
        size: Long = 2_000_000
    ) = DriveFile(
        id = id, name = "$id.jpg", folder = folder, folderId = null,
        mime = "image/jpeg", size = size,
        sha256 = "a".repeat(64), status = "stored",
        favorite = favorite, hasThumbnail = true, hasPreview = true,
        createdAtSec = createdAt, updatedAtSec = createdAt,
        backedUpAtSec = null, deletedAtSec = null,
        takenAtSec = takenAt,
        takenSource = if (takenAt != null) "exif" else "upload",
        albums = albums, width = 4000, height = 3000)

    private fun copy(
        file: DriveFile, albumsKnown: Boolean = true
    ) = CompareCopy(file, albumsKnown)

    @Test fun recommendationFavoriteBeatsAlbumAndFolder() {
        val copies = listOf(
            copy(file("album", albums = listOf(
                AlbumRef("1", "Viaje")))),
            copy(file("fav", folder = "Download",
                favorite = true, createdAt = 200)))
        val rec = DuplicateCompareLogic.recommend(copies)!!
        assertEquals("fav", rec.fileId)
        assertTrue(rec.explanation.contains("favorita"))
        assertTrue(rec.explanation.contains("Criterio: favorito"))
    }

    @Test fun recommendationAlbumBeatsMainFolderAndOldest() {
        val copies = listOf(
            copy(file("old", createdAt = 50)),
            copy(file("album", folder = "WhatsApp Images",
                createdAt = 300,
                albums = listOf(AlbumRef("1", "Familia")))))
        val rec = DuplicateCompareLogic.recommend(copies)!!
        assertEquals("album", rec.fileId)
        assertTrue(rec.explanation.contains("álbum «Familia»"))
    }

    @Test fun recommendationMainFolderBeatsGenericAndRoot() {
        val copies = listOf(
            copy(file("dl", folder = "Download", createdAt = 50)),
            copy(file("root", folder = "", createdAt = 60)),
            copy(file("cam", folder = "DCIM/Camera",
                createdAt = 300)))
        val rec = DuplicateCompareLogic.recommend(copies)!!
        assertEquals("cam", rec.fileId)
        assertTrue(rec.explanation.contains("carpeta principal"))
        assertFalse(DuplicateCompareLogic.isMainFolder("Download"))
        assertFalse(DuplicateCompareLogic.isMainFolder(""))
        assertTrue(DuplicateCompareLogic.isMainFolder("Pictures/Viaje"))
    }

    @Test fun recommendationFallsBackToOldestWithExplanation() {
        val copies = listOf(
            copy(file("new", folder = "Download", createdAt = 300)),
            copy(file("old", folder = "Download", createdAt = 50)))
        val rec = DuplicateCompareLogic.recommend(copies)!!
        assertEquals("old", rec.fileId)
        assertTrue(rec.reasons.contains("es la copia más antigua"))
    }

    @Test fun albumsUnknownDoNotScoreUntilLoaded() {
        val withAlbum = file("a", folder = "Download",
            albums = listOf(AlbumRef("1", "Viaje")))
        val plain = file("b", folder = "Download", createdAt = 50)
        // Sin cargar detalle, el álbum no puntúa: gana la antigua.
        assertEquals("b", DuplicateCompareLogic.recommend(
            listOf(copy(withAlbum, albumsKnown = false),
                copy(plain)))!!.fileId)
        // Cargado, el álbum manda.
        assertEquals("a", DuplicateCompareLogic.recommend(
            listOf(copy(withAlbum), copy(plain)))!!.fileId)
    }

    @Test fun selectionKeepsOneOrSeveralNeverZero() {
        val copies = listOf(
            copy(file("a")), copy(file("b")), copy(file("c")))
        val selection = DuplicateSelection(copies, setOf("a"))
        assertEquals(listOf("a"), selection.keepIds)
        assertEquals(listOf("b", "c"), selection.trashIds)
        assertEquals(4_000_000L, selection.trashBytes)
        assertTrue(selection.canTrash)
        // Desmarcar la última conservada: rechazado, sin cambios.
        assertTrue(selection.toggleKeep("a") != null)
        assertEquals(listOf("a"), selection.keepIds)
        // Conservar varias.
        assertNull(selection.toggleKeep("b"))
        assertEquals(listOf("a", "b"), selection.keepIds)
        assertEquals(listOf("c"), selection.trashIds)
        // Conservar todas: acción inválida con motivo.
        selection.keepAll()
        assertFalse(selection.canTrash)
        assertTrue(selection.validationError()!!
            .contains("Conservas todas"))
        // Volver a solo la recomendada.
        selection.keepOnly("c")
        assertEquals(listOf("c"), selection.keepIds)
        assertTrue(selection.canTrash)
        // Id desconocido no rompe ni selecciona.
        assertTrue(selection.toggleKeep("zzz") != null)
        assertEquals(listOf("c"), selection.keepIds)
    }

    @Test fun selectionEmptyInitialKeepFallsBackToFirst() {
        val copies = listOf(copy(file("a")), copy(file("b")))
        val selection = DuplicateSelection(copies, emptySet())
        assertEquals(listOf("a"), selection.keepIds)
        assertTrue(selection.canTrash)
    }

    @Test fun confirmationTextExactCountSizeAndPhysicalZero() {
        val copies = listOf(
            copy(file("a", folder = "DCIM/Camera")),
            copy(file("b", folder = "Download")),
            copy(file("c", folder = "WhatsApp Images")))
        val selection = DuplicateSelection(copies, setOf("a"))
        val text = DuplicateCompareLogic.confirmationText(
            copies, selection) { "$it B" }
        assertTrue(text.contains("2 copia(s) repetida(s)"))
        assertTrue(text.contains("4000000 B lógicos"))
        assertTrue(text.contains("b.jpg · Download"))
        assertTrue(text.contains("Se conserva(n) 1 copia(s)"))
        assertTrue(text.contains("a.jpg · DCIM › Camera"))
        assertTrue(text.contains("borrado lógico recuperable"))
        assertTrue(text.contains("no se purga nada"))
        assertTrue(text.contains("libera 0 bytes"))
        assertTrue(text.contains("mientras quede una copia viva"))
    }

    @Test fun metadataLinesCompleteAndHonest() {
        val withAll = copy(file("a", favorite = true,
            takenAt = 90,
            albums = listOf(AlbumRef("1", "Viaje"))))
        val lines = DuplicateCompareLogic.metadataLines(
            withAll, { "$it B" }, { "fecha$it" }).toMap()
        assertEquals("a.jpg", lines["Nombre"])
        assertEquals("DCIM › Camera", lines["Carpeta"])
        assertEquals("Viaje", lines["Álbumes"])
        assertEquals("sí ★", lines["Favorito"])
        assertEquals("fecha90", lines["Fecha original"])
        assertEquals("fecha100", lines["Subida"])
        assertEquals("4000 × 3000 px", lines["Dimensiones"])
        assertEquals("2000000 B", lines["Tamaño"])
        assertTrue(lines["SHA-256"]!!.contains("…"))
        assertTrue(lines["Origen"]!!.contains("EXIF"))

        val bare = copy(file("b", folder = ""), albumsKnown = false)
        val bareLines = DuplicateCompareLogic.metadataLines(
            bare, { "$it B" }, { "fecha$it" }).toMap()
        assertEquals("Raíz", bareLines["Carpeta"])
        assertEquals("cargando…", bareLines["Álbumes"])
        assertEquals("no consta", bareLines["Fecha original"])
        assertEquals("no", bareLines["Favorito"])
    }

    @Test fun responsiveLayouts() {
        fun window(w: Int, h: Int, font: Float = 1f) =
            Responsive.Window(w, h, font)
        // Dos copias: lado a lado en ancho/horizontal, apiladas
        // en vertical estrecho o fuente grande.
        assertEquals(CompareLayout.SIDE_BY_SIDE,
            DuplicateCompareLogic.layout(window(800, 360), 2))
        assertEquals(CompareLayout.SIDE_BY_SIDE,
            DuplicateCompareLogic.layout(window(600, 900), 2))
        assertEquals(CompareLayout.STACKED,
            DuplicateCompareLogic.layout(window(360, 800), 2))
        assertEquals(CompareLayout.STACKED,
            DuplicateCompareLogic.layout(window(800, 360, 1.5f), 2))
        // Más de dos: carrusel en ancho, lista apilada en estrecho.
        assertEquals(CompareLayout.CAROUSEL,
            DuplicateCompareLogic.layout(window(800, 360), 4))
        assertEquals(CompareLayout.STACKED,
            DuplicateCompareLogic.layout(window(360, 800), 4))
        assertEquals(CompareLayout.STACKED,
            DuplicateCompareLogic.layout(window(800, 360, 1.5f), 3))
        // Medidas acotadas y legibles.
        assertTrue(DuplicateCompareLogic.previewHeightDp(
            window(360, 800), CompareLayout.STACKED) in 220..360)
        assertTrue(DuplicateCompareLogic.carouselCardWidthDp(
            window(800, 360)) in 280..420)
    }

    @Test fun referenceFirstThenRanked() {
        val copies = listOf(
            copy(file("fav", favorite = true, createdAt = 300)),
            copy(file("mid", createdAt = 200)),
            copy(file("old", createdAt = 50)))
        val ordered = DuplicateCompareLogic.ordered(copies, "mid")
        assertEquals(listOf("mid", "fav", "old"),
            ordered.map { it.file.id })
        // Referencia inválida: orden de preferencia completo.
        assertEquals("fav", DuplicateCompareLogic
            .ordered(copies, "zzz").first().file.id)
        assertEquals("fav", DuplicateCompareLogic
            .ordered(copies, null).first().file.id)
    }

    /**
     * Temas: los pares semánticos que usa la comparación
     * (badges conservar/papelera/recomendada/favorito, tarjeta y
     * preview) superan AA en todas las paletas, claro y oscuro.
     */
    @Test fun compareThemePairsPassContrastAllPalettes() {
        val pairs = listOf(
            "success" to "successContainer",
            "danger" to "dangerContainer",
            "onPrimaryContainer" to "primaryContainer",
            "warning" to "warningContainer",
            "onSurface" to "surface",
            "muted" to "surfaceVariant",
            "primaryText" to "surface"
        )
        val document = ThemeTokens.builtinDocument()
        for (palette in ThemePalette.entries) {
            for (dark in listOf(false, true)) {
                val theme = document.resolve(palette, dark)
                for ((fg, bg) in pairs) {
                    val ratio = ThemeTokens.contrastRatio(
                        theme.color(fg), theme.color(bg))
                    assertTrue(
                        "${palette.label} dark=$dark $fg/$bg=$ratio",
                        ratio >= 4.5)
                }
            }
        }
    }
}

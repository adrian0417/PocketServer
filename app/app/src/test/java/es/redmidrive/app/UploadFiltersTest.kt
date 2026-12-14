package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reglas puras de filtrado controlado (v1.11.0). */
class UploadFiltersTest {

    @Test
    fun defaultsPreservePreviousBehavior() {
        val config = UploadFilterConfig.DEFAULT
        assertTrue(
            UploadFilterLogic.decide(
                config, "IMG_1.JPG", "image/jpeg", "DCIM/Camera"
            ).allowed
        )
        assertTrue(
            UploadFilterLogic.decide(
                config, "VID_1.MP4", "video/mp4", "DCIM/Camera"
            ).allowed
        )
        // Audio/documentos/comprimidos nacen desactivados.
        assertEquals(
            FilterBlock.CATEGORY,
            UploadFilterLogic.decide(
                config, "nota.mp3", "audio/mpeg", "Music"
            ).block
        )
        assertEquals(
            FilterBlock.CATEGORY,
            UploadFilterLogic.decide(
                config, "doc.pdf", "application/pdf", "Download"
            ).block
        )
        assertEquals(
            FilterBlock.CATEGORY,
            UploadFilterLogic.decide(
                config, "copia.zip", "application/zip", "Download"
            ).block
        )
    }

    @Test
    fun folderExclusionWinsAndCoversSubfolders() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim"),
            excludedFolders = setOf("dcim/screenshots")
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots")
        )
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "dcim/screenshots/2026")
        )
        assertFalse(UploadFilterLogic.folderAllowed(config, "Pictures"))
        // Normalización: barras, bordes y mayúsculas.
        assertTrue(UploadFilterLogic.folderAllowed(config, "/DCIM\\Camera/"))
    }

    @Test
    fun onlySelectedWithNothingSelectedBlocksAll() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED
        )
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(config, ""))
    }

    @Test
    fun toggleFolderUnderExcludedParentKeepsSiblingsOff() {
        val known = listOf(
            "DCIM/Camera", "DCIM/Screenshots", "Pictures/Dibujos"
        )
        var config = UploadFilterConfig(
            excludedFolders = setOf("dcim")
        )
        config = UploadFilterLogic.toggleFolder(
            config, "DCIM/Camera", allowed = true, knownFolders = known
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots")
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "Pictures/Dibujos"))
    }

    @Test
    fun toggleFolderUnderIncludedParentKeepsSiblingsOn() {
        val known = listOf("DCIM/Camera", "DCIM/Screenshots")
        var config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim")
        )
        config = UploadFilterLogic.toggleFolder(
            config, "DCIM/Screenshots", allowed = false, knownFolders = known
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots")
        )
    }

    @Test
    fun convertModePreservesEffectiveSelection() {
        val known = listOf("DCIM/Camera", "DCIM/Screenshots", "Pictures")
        val allExcept = UploadFilterConfig(
            excludedFolders = setOf("dcim/screenshots")
        )
        val only = UploadFilterLogic.convertMode(
            allExcept, FolderMode.ONLY_SELECTED, known
        )
        assertTrue(UploadFilterLogic.folderAllowed(only, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(only, "DCIM/Screenshots"))
        assertTrue(UploadFilterLogic.folderAllowed(only, "Pictures"))
        val back = UploadFilterLogic.convertMode(
            only, FolderMode.ALL_EXCEPT, known
        )
        assertTrue(UploadFilterLogic.folderAllowed(back, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(back, "DCIM/Screenshots"))
    }

    @Test
    fun formatNormalizationAndExclusionPrecedence() {
        assertEquals("jpg", UploadFilterLogic.extensionOf("Foto.JPEG"))
        assertEquals("heic", UploadFilterLogic.extensionOf("Foto.HEIF"))
        assertEquals("", UploadFilterLogic.extensionOf("sin-extension"))
        assertEquals("", UploadFilterLogic.extensionOf(".oculto"))
        val config = UploadFilterConfig.DEFAULT
            .withFormatAllowed("HEIC", allowed = false)
        val decision = UploadFilterLogic.decide(
            config, "Foto.HEIF", "image/heif", "DCIM/Camera"
        )
        assertEquals(FilterBlock.FORMAT, decision.block)
        assertEquals("heic", decision.extension)
        // Permitirlo de nuevo lo deja entrar: nada quedó marcado.
        val reopened = config.withFormatAllowed("heic", allowed = true)
        assertTrue(
            UploadFilterLogic.decide(
                reopened, "Foto.HEIF", "image/heif", "DCIM/Camera"
            ).allowed
        )
    }

    @Test
    fun categoryByMimeThenExtension() {
        assertEquals(
            FormatCategory.IMAGE,
            UploadFilterLogic.categoryOf("x.bin", "image/png")
        )
        assertEquals(
            FormatCategory.ARCHIVE,
            UploadFilterLogic.categoryOf("x.zip", "application/octet-stream")
        )
        assertEquals(
            FormatCategory.DOCUMENT,
            UploadFilterLogic.categoryOf("x.pdf", null)
        )
        assertEquals(
            FormatCategory.OTHER,
            UploadFilterLogic.categoryOf("x.xyz", "application/octet-stream")
        )
        // Sin extensión: el subtipo MIME es el formato.
        assertEquals(
            "png",
            UploadFilterLogic.formatOf("captura", "image/png")
        )
    }

    @Test
    fun encodeDecodeRoundTripAndMigrationDefaults() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim/camera", "pictures/mis dibujos"),
            excludedFolders = setOf("dcim/screenshots"),
            excludedFormats = setOf("heic", "mkv"),
            disabledCategories = setOf(FormatCategory.OTHER)
        )
        assertEquals(config, UploadFilterConfig.decode(config.encode()))
        // Migración: sin clave o corrupta -> defaults anteriores.
        assertEquals(UploadFilterConfig.DEFAULT, UploadFilterConfig.decode(null))
        assertEquals(UploadFilterConfig.DEFAULT, UploadFilterConfig.decode(""))
        assertEquals(
            UploadFilterConfig.DEFAULT,
            UploadFilterConfig.decode("basura|sin|formato")
        )
    }

    @Test
    fun previewAggregatesPendingAlreadyAndOmitted() {
        val config = UploadFilterConfig(
            excludedFolders = setOf("dcim/screenshots"),
            excludedFormats = setOf("heic")
        ).withCategory(FormatCategory.DOCUMENT, enabled = true)
        val candidates = listOf(
            FilterCandidate("a.jpg", "image/jpeg", "DCIM/Camera", 100, false),
            FilterCandidate("b.jpg", "image/jpeg", "DCIM/Camera", 200, true),
            FilterCandidate("c.heic", "image/heic", "DCIM/Camera", 300, false),
            FilterCandidate(
                "d.png", "image/png", "DCIM/Screenshots", 400, false
            ),
            FilterCandidate(
                "e.pdf", "application/pdf", "Download", 500, false
            ),
            FilterCandidate("f.mp3", "audio/mpeg", "Music", 600, false)
        )
        val preview = FilterPreviewLogic.compute(config, candidates)
        assertEquals(6, preview.scanned)
        assertEquals(2, preview.pendingCount)
        assertEquals(600L, preview.pendingBytes)
        assertEquals(1, preview.alreadyCount)
        assertEquals(200L, preview.alreadyBytes)
        assertEquals(1, preview.omittedFolder)
        assertEquals(1, preview.omittedFormat)
        assertEquals(1, preview.omittedCategory)
        assertEquals("Download", preview.byFolder.first().key)
        assertEquals("PDF", preview.byFormat.first().key)
        assertTrue(preview.summaryLines().any { it.contains("Pendientes") })
    }

    @Test
    fun manualDecisionWithoutFolderOnlyChecksFormat() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED
        )
        // SAF sin carpeta local: no bloquea por carpeta.
        assertTrue(
            UploadFilterLogic.decide(config, "a.jpg", "image/jpeg", null)
                .allowed
        )
        assertFalse(
            UploadFilterLogic.decide(
                config, "a.zip", "application/zip", null
            ).allowed
        )
    }

    @Test
    fun rootFolderPersistsAndIsExactNotWildcard() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("")
        )
        val restored = UploadFilterConfig.decode(config.encode())
        assertEquals(setOf(""), restored.includedFolders)
        assertTrue(UploadFilterLogic.folderAllowed(restored, ""))
        assertFalse(UploadFilterLogic.folderAllowed(restored, "DCIM/Camera"))
        val off = UploadFilterLogic.toggleFolder(
            restored, "", allowed = false, knownFolders = listOf("", "DCIM")
        )
        assertFalse(UploadFilterLogic.folderAllowed(off, ""))
        val on = UploadFilterLogic.toggleFolder(
            off, "", allowed = true, knownFolders = listOf("", "DCIM")
        )
        assertTrue(UploadFilterLogic.folderAllowed(on, ""))
        assertFalse(UploadFilterLogic.folderAllowed(on, "DCIM"))
    }

    @Test
    fun persistenceNormalizesCaseSlashAndUnicode() {
        val decomposed = "Pictures/Cafe\u0301/"
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf(decomposed, "pictures/café")
        )
        val restored = UploadFilterConfig.decode(config.encode())
        assertEquals(setOf("pictures/café"), restored.includedFolders)
        assertTrue(
            UploadFilterLogic.folderAllowed(restored, "PICTURES/CAFÉ")
        )
        assertTrue(
            UploadFilterLogic.folderAllowed(restored, "Pictures/Café/Sub")
        )
    }

    @Test
    fun convertModeWithPartialCatalogPreservesSavedRules() {
        val only = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim/camera", "pictures/familia"),
            excludedFolders = setOf("dcim/camera/temporal")
        )
        // Escaneo parcial: falta Pictures/Familia (permiso/vacía).
        val all = UploadFilterLogic.convertMode(
            only, FolderMode.ALL_EXCEPT,
            knownFolders = listOf("DCIM/Camera", "DCIM/Camera/Temporal")
        )
        assertTrue("pictures/familia" in all.includedFolders)
        assertFalse(UploadFilterLogic.folderAllowed(all, "DCIM/Camera/Temporal"))
        val back = UploadFilterLogic.convertMode(
            all, FolderMode.ONLY_SELECTED,
            knownFolders = listOf("DCIM/Camera", "DCIM/Camera/Temporal")
        )
        assertTrue(UploadFilterLogic.folderAllowed(back, "Pictures/Familia"))
        assertTrue(UploadFilterLogic.folderAllowed(back, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(back, "DCIM/Camera/Temporal"))
    }

    @Test
    fun convertAllExceptWithMissingExcludedFolderKeepsExclusion() {
        val all = UploadFilterConfig(
            folderMode = FolderMode.ALL_EXCEPT,
            excludedFolders = setOf("dcim/screenshots", "whatsapp/media")
        )
        val only = UploadFilterLogic.convertMode(
            all, FolderMode.ONLY_SELECTED,
            knownFolders = listOf("DCIM/Camera", "DCIM/Screenshots")
        )
        assertTrue("whatsapp/media" in only.excludedFolders)
        assertFalse(UploadFilterLogic.folderAllowed(only, "WhatsApp/Media"))
        assertTrue(UploadFilterLogic.folderAllowed(only, "DCIM/Camera"))
    }

    @Test
    fun refreshMergeShowsSavedMissingFoldersWithoutChangingConfig() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim/camera", "pictures/familia"),
            excludedFolders = setOf("dcim/screenshots")
        )
        val before = config.encode()
        val detected = listOf(
            LocalFolderStat("DCIM/Camera", 3, 300, setOf("fotos")),
            LocalFolderStat("Download", 1, 100, setOf("otros"))
        )
        val merged = UploadFilterLogic.mergeSavedFolders(detected, config)
        assertEquals(before, config.encode())
        val missing = merged.filter { !it.detected }
        assertEquals(
            setOf("pictures/familia", "dcim/screenshots"),
            missing.map { it.path }.toSet()
        )
        assertTrue(missing.all { it.count == 0 })
        assertTrue(
            UploadFilterLogic.folderAllowed(config, "Pictures/Familia")
        )
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots")
        )
        // Carpeta nueva en el refresco: en solo-elegidas nace apagada y
        // no altera las reglas guardadas.
        assertFalse(UploadFilterLogic.folderAllowed(config, "Download"))
        assertEquals(before, config.encode())
    }

    @Test
    fun toggleParentAndChildKeepsSiblings() {
        val known = listOf(
            "DCIM/Camera", "DCIM/Screenshots", "Pictures/Familia"
        )
        var config = UploadFilterConfig(folderMode = FolderMode.ONLY_SELECTED)
        config = UploadFilterLogic.toggleFolder(config, "DCIM", true, known)
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots"))
        config = UploadFilterLogic.toggleFolder(
            config, "DCIM/Screenshots", false, known
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots"))
        val restored = UploadFilterConfig.decode(config.encode())
        assertTrue(UploadFilterLogic.folderAllowed(restored, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(restored, "DCIM/Screenshots"))
    }

    @Test
    fun toggleChildWithPartialScanNeverDeselectsOthers() {
        // Regresión v1.11.1: padre incluido, escaneo parcial que no
        // devuelve una hermana activa; apagar una hija no debe
        // deseleccionar a las demás ni a la no detectada.
        var config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("pictures")
        )
        val partialKnown = listOf("Pictures/Camera", "Pictures/Screenshots")
        config = UploadFilterLogic.toggleFolder(
            config, "Pictures/Screenshots", false, partialKnown
        )
        val restored = UploadFilterConfig.decode(config.encode())
        assertTrue(UploadFilterLogic.folderAllowed(restored, "Pictures/Camera"))
        assertTrue(UploadFilterLogic.folderAllowed(restored, "Pictures/Familia"))
        assertFalse(
            UploadFilterLogic.folderAllowed(restored, "Pictures/Screenshots")
        )
        assertTrue(UploadFilterLogic.folderAllowed(restored, "Pictures"))
        // Las reglas guardadas sobreviven a un refresco que no las ve.
        val merged = UploadFilterLogic.mergeSavedFolders(
            listOf(LocalFolderStat("Pictures/Camera", 1, 10, setOf("fotos"))),
            restored
        )
        assertTrue(merged.any { !it.detected && it.path == "pictures" })
        assertTrue(
            merged.any { !it.detected && it.path == "pictures/screenshots" }
        )
    }

    @Test
    fun toggleParentNeverRemovesChildExceptions() {
        var config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim/camera"),
            excludedFolders = setOf("dcim/camera/temporal")
        )
        config = UploadFilterLogic.toggleFolder(config, "DCIM", true, emptyList())
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Camera/Temporal")
        )
        config = UploadFilterLogic.toggleFolder(config, "DCIM", false, emptyList())
        // Apagar el padre no quita la excepción activa de la hija.
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM"))
        assertFalse(
            UploadFilterLogic.folderAllowed(config, "DCIM/Camera/Temporal")
        )
        val restored = UploadFilterConfig.decode(config.encode())
        assertEquals(config, restored)
    }

    @Test
    fun enableChildUnderExcludedParentWithPartialScanKeepsSiblingsOff() {
        var config = UploadFilterConfig(excludedFolders = setOf("dcim"))
        config = UploadFilterLogic.toggleFolder(
            config, "DCIM/Camera", true, listOf("DCIM/Camera")
        )
        assertTrue(UploadFilterLogic.folderAllowed(config, "DCIM/Camera"))
        // Hermanas no detectadas en ese escaneo siguen apagadas.
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots"))
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM"))
    }

    @Test
    fun sequenceSelectRescanRotateConvertSearchKeepsSelection() {
        val all = (1..80).map { "Carpeta$it/Sub" } +
            listOf("DCIM/Camera", "DCIM/Screenshots", "Pictures/Familia", "")
        var config = UploadFilterConfig(folderMode = FolderMode.ONLY_SELECTED)
        for (folder in listOf("DCIM/Camera", "Pictures/Familia", "", "Carpeta77/Sub")) {
            config = UploadFilterLogic.toggleFolder(config, folder, true, all)
        }
        // Proceso recreado: encode/decode.
        config = UploadFilterConfig.decode(config.encode())
        // Escaneo parcial + refresco: merge no muta reglas.
        val before = config.encode()
        UploadFilterLogic.mergeSavedFolders(
            listOf(LocalFolderStat("DCIM/Camera", 2, 20, setOf("fotos"))),
            config
        )
        assertEquals(before, config.encode())
        // Cambiar de modo con catálogo parcial y volver.
        config = UploadFilterLogic.convertMode(
            config, FolderMode.ALL_EXCEPT, listOf("DCIM/Camera")
        )
        config = UploadFilterConfig.decode(config.encode())
        config = UploadFilterLogic.convertMode(
            config, FolderMode.ONLY_SELECTED, listOf("DCIM/Camera")
        )
        for (folder in listOf("DCIM/Camera", "Pictures/Familia", "", "Carpeta77/Sub")) {
            assertTrue(
                folder,
                UploadFilterLogic.folderAllowed(config, folder)
            )
        }
        assertFalse(UploadFilterLogic.folderAllowed(config, "DCIM/Screenshots"))
        assertFalse(UploadFilterLogic.folderAllowed(config, "Carpeta1/Sub"))
    }

    @Test
    fun diagnosticTextListsSavedAndUndetectedRules() {
        val config = UploadFilterConfig(
            folderMode = FolderMode.ONLY_SELECTED,
            includedFolders = setOf("dcim/camera", "pictures/familia")
        )
        val text = UploadFilterLogic.diagnosticText(
            config, listOf("DCIM/Camera"), "toggle verificado"
        )
        assertTrue(text.contains("dcim/camera"))
        assertTrue(text.contains("pictures/familia"))
        assertTrue(text.contains("Reglas no detectadas ahora: pictures/familia"))
        assertTrue(text.contains("toggle verificado"))
    }
}

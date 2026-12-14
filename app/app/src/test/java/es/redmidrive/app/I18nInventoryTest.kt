package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.i18n.I18n

/**
 * v1.47.2: auditoría i18n de cadenas compuestas/dinámicas.
 * Inventario generado de los literales ES del código (app,
 * notificaciones, widget, diálogos, ajustes, galería, inicio,
 * copias, sync): en EN no debe quedar español residual salvo
 * nombres propios/archivos entre «» o con extensión.
 */
class I18nInventoryTest {

    private fun en(text: String) = I18n.translateUiText(text, "en")
    private fun es(text: String) = I18n.translateUiText(text, "es")

    /** Residual fuera de «nombres» y nombres de archivo. */
    private fun residual(text: String): Boolean {
        val clean = text.replace(Regex("«[^»]*»"), "«»")
            .replace(
                Regex(
                    """(?i)[^\s/\\]+\.(jpe?g|png|webp|mp4|mp3|pdf|zip|tar|gz|txt|apk)"""),
                "file")
        return I18n.hasSpanishResidual(clean)
    }

    @Test
    fun backupsCaptureExactComposed() {
        // Pasos tal como los compone BackupScreen.render()
        // (marcador «estás aquí» + párrafo concatenado).
        val stepsEs = "› 1. Crear el paquete en el servidor  ← estás aquí\n" +
            "   2. Descargarlo y copiarlo fuera (disco, PC o nube)\n" +
            "   3. Confirmar la copia externa\n\n" +
            "Crear o descargar no basta: hasta confirmar, sigue " +
            "habiendo una sola copia real."
        val stepsEn = en(stepsEs)
        assertTrue(stepsEn, stepsEn.contains(
            "1. Create the package on the server"))
        assertTrue(stepsEn, stepsEn.contains("you are here"))
        assertTrue(stepsEn, stepsEn.contains(
            "2. Download it and copy it elsewhere"))
        assertTrue(stepsEn, stepsEn.contains(
            "3. Confirm the external backup"))
        assertFalse(stepsEn, residual(stepsEn))
        assertEquals(stepsEs, es(stepsEs))

        // Estado tal como lo compone formatStats() (captura:
        // «Última confirmed external backup: nunca» mezclado).
        val statsEs = "Sin backup externo: 1,5 GB " +
            "(aviso a partir de 13 GB)\n" +
            "Última copia externa confirmada: nunca\n" +
            "⚠ Backup recomendado: crea el paquete, descárgalo, " +
            "cópialo fuera de NestStore y confirma.\n" +
            "708 archivos · 4,2 GB físicos de 27 GB de cuota · " +
            "libre en disco 35 GB"
        val statsEn = en(statsEs)
        assertTrue(statsEn, statsEn.contains(
            "Without external backup: 1,5 GB " +
                "(warning from 13 GB)"))
        assertTrue(statsEn, statsEn.contains(
            "Last confirmed external backup: never"))
        assertTrue(statsEn, statsEn.contains(
            "708 files · 4,2 GB physical of 27 GB quota · " +
                "free on disk 35 GB"))
        assertFalse(statsEn, residual(statsEn))
        assertEquals(statsEs, es(statsEs))

        // Tarjeta de paquete + estados.
        val pkgEs = "12/03/2026 10:30 · 1,5 GB · 708 archivos\n" +
            "Listo en el servidor, sin confirmar\n" +
            "SHA-256: abc123…\n" +
            "✓ Descarga verificada en este teléfono: " +
            "copia.tar.gz (12/03/2026 11:00)"
        val pkgEn = en(pkgEs)
        assertTrue(pkgEn, pkgEn.contains("708 files"))
        assertTrue(pkgEn, pkgEn.contains(
            "Ready on the server, unconfirmed"))
        assertTrue(pkgEn, pkgEn.contains(
            "Verified download on this phone: copia.tar.gz"))
        assertFalse(pkgEn, residual(pkgEn))
        assertEquals("Confirmed as external backup on 12/03/2026",
            en("Confirmado como copia externa el 12/03/2026"))
        assertEquals("No packages yet.",
            en("Sin paquetes todavía."))
    }

    @Test
    fun uploadBarAndHistoricalComposed() {
        // Título + detalle de la barra global (UploadProgress).
        assertEquals("Upload waiting", en("Subida en espera"))
        assertEquals("Upload waiting · 42 %",
            en("Subida en espera · 42 %"))
        val detailEs = "42 % · 3 de 10 archivo(s) · 2 con error · " +
            "1,5 GB de 3,5 GB · Actual: foto-playa.jpg " +
            "(10 MB de 25 MB) · 2,0 MB/s · quedan ~5 min · " +
            "después de esta tanda quedan 7 · " +
            "Histórico activado: esperando Wi-Fi/batería para " +
            "la tanda."
        val detailEn = en(detailEs)
        assertTrue(detailEn, detailEn.contains(
            "3 of 10 file(s) · 2 with errors"))
        assertTrue(detailEn, detailEn.contains(
            "Current: foto-playa.jpg (10 MB of 25 MB)"))
        assertTrue(detailEn, detailEn.contains("~5 min left"))
        assertTrue(detailEn, detailEn.contains(
            "7 left after this batch"))
        assertTrue(detailEn, detailEn.contains(
            "Historical upload on: waiting for Wi-Fi/battery"))
        assertFalse(detailEn, residual(detailEn))
        assertEquals(detailEs, es(detailEs))

        assertEquals(
            "Historical upload on: 12 pending, 1,5 GB.",
            en("Histórico activado: 12 pendiente(s), 1,5 GB."))
        assertEquals(
            "Historical upload on: the next batch will upload " +
                "over Wi-Fi; tap «Sync now» to bring it forward.",
            en("Histórico activado: la próxima tanda subirá por " +
                "Wi-Fi; pulsa «Sincronizar ahora» para adelantarla."))
        assertEquals(
            "Queued: it will upload on Wi-Fi with battery not low.",
            en("En cola: se subirá con Wi-Fi y batería no baja."))
        assertEquals("Upload progress: Upload waiting. " +
            "Tap to open Sync.",
            en("Progreso de subida: Subida en espera. " +
                "Pulsa para abrir Sincronización."))
    }

    @Test
    fun mainScreensComposedEsEn() {
        val cases = listOf(
            // Inicio / servicios / búsqueda
            "Inicio por servicios" to "Home by services",
            "3 servicios · 708 archivos" to
                "3 services · 708 files",
            // Galería
            "enero 2026 · 12 archivos · arrastra el deslizador " +
                "para saltar por mes" to
                "January 2026 · 12 files · drag the slider to " +
                    "jump by month",
            "Álbum «Vacaciones» · 12 archivos · 1,5 GB" to
                "Album «Vacaciones» · 12 files · 1,5 GB",
            "¿Enviar todo a la papelera?" to
                "Move everything to the trash?",
            // Ajustes / scaffold / resúmenes
            "Almacenamiento, copias y fiabilidad" to
                "Storage, backups and reliability",
            "Subida automática activada · solo fotos nuevas" to
                "Automatic upload on · new photos only",
            "Fiabilidad: integridad y copia externa" to
                "Reliability: integrity and external backup",
            // Sync / estado compuesto
            "708 archivos · 4,2 GB físicos de 27 GB de cuota " +
                "(15 %)\nLibre en disco: 35 GB\n" +
                "En la papelera: 5 archivos (10 MB)" to
                "708 files · 4,2 GB physical of 27 GB quota " +
                    "(15 %)\nFree on disk: 35 GB\n" +
                    "In the trash: 5 files (10 MB)",
            // Diálogos / errores compuestos
            "Error: Papelera vacía." to "Error: Trash is empty.",
            "No se pudo abrir el selector de destino: sin permiso" to
                "Could not open the destination picker: sin permiso",
            // Notificaciones / widget (texto hardcodeado)
            "Sincronización atascada" to "Sync is stuck",
            "Estado NestStore" to "NestStore status",
            "Abre la app para sincronizar" to
                "Open the app to sync"
        )
        for ((spanish, english) in cases) {
            assertEquals(spanish, spanish, es(spanish))
            assertEquals(spanish, english, en(spanish))
        }
    }

    @Test
    fun noPartialFragmentTranslation() {
        // Frase desconocida con fragmento conocido: original
        // entero antes que mezcla ES/EN.
        val unknown = "Inventado en el servidor mañana"
        assertEquals(unknown, en(unknown))
        // Idempotente y datos del usuario intactos.
        assertEquals("Cancel", en(en("Cancelar")))
        assertEquals("foto-playa.jpg", en("foto-playa.jpg"))
        assertEquals("Revocar «Mi teléfono»",
            en("Revocar «Mi teléfono»").replace(
                "Revoke", "Revocar"))
        assertEquals("Folder: Vacaciones 2026",
            en("Carpeta: Vacaciones 2026"))
    }

    @Test
    fun inventoryDictionaryNoSpanishResidual() {
        assertTrue(I18n.uiDictionarySize >= 1400)
        val bad = I18n.uiDictionaryKeys.filter { key ->
            residual(en(key))
        }
        assertTrue("residual en diccionario: $bad", bad.isEmpty())
    }

    @Test
    fun inventoryTemplatesNoSpanishResidual() {
        assertTrue(I18n.uiTemplateCount >= 450)
        val bad = mutableListOf<String>()
        for ((esTemplate, _) in I18n.uiTemplates) {
            // Muestra numérica: conteos/tamaños/fechas/nombres
            // quedan como dato; el texto UI debe salir en EN.
            val sample = esTemplate.replace(
                Regex("""\{\d*\}"""), "3")
            val out = en(sample)
            if (residual(out)) bad += "$sample => $out"
        }
        assertTrue("residual en plantillas: $bad", bad.isEmpty())
    }
}

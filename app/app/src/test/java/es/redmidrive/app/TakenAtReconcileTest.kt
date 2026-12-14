package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.gallery.TakenAtLogic

/**
 * Reconciliación taken_at v1.13.1: selección (DONE con SHA primero,
 * hash solo del resto), lotes de 200, payload/parseo del contrato y
 * etiquetas de fuente en español. Sin Android ni red.
 */
class TakenAtReconcileTest {

    private val now = 1_800_000_000L
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "c".repeat(64)

    private fun candidate(
        kind: StateDb.MediaKind = StateDb.MediaKind.IMAGE,
        mediaId: Long = 1,
        takenAtSec: Long? = now - 86_400,
        takenSource: String? = "mediastore",
        status: StateDb.Status? = null,
        sha: String? = null,
        unchanged: Boolean = true,
        size: Long = 1_000,
        modifiedSec: Long = now - 3_600
    ): TakenAtCandidate = TakenAtCandidate(
        kind = kind,
        mediaId = mediaId,
        name = "archivo-$mediaId",
        size = size,
        modifiedSec = modifiedSec,
        takenAtSec = takenAtSec,
        takenSource = takenSource,
        recordStatus = status,
        recordSha256 = sha,
        recordSize = if (status == null) null else if (unchanged) size else size + 1,
        recordModifiedSec = if (status == null) null else modifiedSec
    )

    @Test
    fun `mediastore fiable y date_modified fallback no se mezclan`() {
        // DATE_TAKEN manda y se etiqueta mediastore.
        val taken = TakenAtLogic.fromMediaStoreDated(
            (now - 86_400) * 1000, now - 10, now
        )
        assertEquals(now - 86_400, taken?.takenAtSec)
        assertEquals("mediastore", taken?.source)
        // Sin DATE_TAKEN (o futuro imposible): fallback etiquetado.
        val fallback = TakenAtLogic.fromMediaStoreDated(null, now - 10, now)
        assertEquals(now - 10, fallback?.takenAtSec)
        assertEquals("date_modified", fallback?.source)
        assertEquals(
            "date_modified",
            TakenAtLogic.fromMediaStoreDated((now + 100) * 1000, now - 10, now)
                ?.source
        )
        assertNull(TakenAtLogic.fromMediaStoreDated(null, 0L, now))
        assertNull(TakenAtLogic.fromMediaStoreDated(null, now + 100, now))
    }

    @Test
    fun `seleccion DONE con sha primero y hash solo del resto`() {
        val plan = TakenAtReconcileLogic.plan(
            listOf(
                // DONE sin cambios con SHA: fase ligera.
                candidate(mediaId = 1, status = StateDb.Status.DONE, sha = shaA),
                // No DONE con SHA conocido sin cambios: se reutiliza.
                candidate(mediaId = 2, status = StateDb.Status.ERROR, sha = shaB),
                // DONE sin SHA: a hashear, antes que el resto.
                candidate(mediaId = 3, status = StateDb.Status.DONE, sha = null),
                // Sin registro: a hashear en la pasada completa.
                candidate(mediaId = 4),
                // DONE cambiado: su SHA guardado ya no describe el archivo.
                candidate(
                    mediaId = 5, status = StateDb.Status.DONE,
                    sha = shaC, unchanged = false
                )
            ),
            now
        )
        assertEquals(listOf(shaA), plan.doneKnown.map { it.sha256 })
        assertEquals(listOf(shaB), plan.otherKnown.map { it.sha256 })
        assertEquals(listOf(3L, 5L, 4L), plan.needsHash.map { it.mediaId })
        assertEquals(0, plan.excluded)
    }

    @Test
    fun `audio y archivos solo con fecha fiable`() {
        val plan = TakenAtReconcileLogic.plan(
            listOf(
                candidate(
                    kind = StateDb.MediaKind.AUDIO, mediaId = 1,
                    takenSource = "date_modified"
                ),
                candidate(
                    kind = StateDb.MediaKind.FILE, mediaId = 2,
                    takenSource = "date_modified"
                ),
                candidate(
                    kind = StateDb.MediaKind.AUDIO, mediaId = 3,
                    takenSource = "mediastore"
                ),
                candidate(
                    kind = StateDb.MediaKind.VIDEO, mediaId = 4,
                    takenSource = "date_modified"
                ),
                // Sin fecha o fecha futura: fuera.
                candidate(mediaId = 5, takenAtSec = null, takenSource = null),
                candidate(mediaId = 6, takenAtSec = now + 100)
            ),
            now
        )
        assertEquals(listOf(3L, 4L), plan.needsHash.map { it.mediaId })
        assertEquals(4, plan.excluded)
    }

    @Test
    fun `duplicados mismo sha se quedan con la mejor fecha`() {
        val plan = TakenAtReconcileLogic.plan(
            listOf(
                // Misma foto dos veces: fallback reciente vs DATE_TAKEN.
                candidate(
                    mediaId = 1, takenAtSec = now - 100,
                    takenSource = "date_modified",
                    status = StateDb.Status.DONE, sha = shaA
                ),
                candidate(
                    mediaId = 2, takenAtSec = now - 86_400,
                    takenSource = "mediastore",
                    status = StateDb.Status.ERROR, sha = shaA
                ),
                // Mismo ítem detectado dos veces: una sola vez.
                candidate(mediaId = 3),
                candidate(mediaId = 3)
            ),
            now
        )
        // Un solo envío, con la fecha MediaStore, en fase DONE.
        assertEquals(1, plan.doneKnown.size)
        assertEquals(now - 86_400, plan.doneKnown.single().takenAtSec)
        assertEquals("mediastore", plan.doneKnown.single().source)
        assertTrue(plan.otherKnown.isEmpty())
        assertEquals(1, plan.needsHash.size)
        assertEquals(2, plan.deduped)
    }

    @Test
    fun `sha invalido o mayusculas no se reutiliza tal cual`() {
        val plan = TakenAtReconcileLogic.plan(
            listOf(
                candidate(
                    mediaId = 1, status = StateDb.Status.DONE, sha = "no-es-sha"
                ),
                candidate(
                    mediaId = 2, status = StateDb.Status.DONE,
                    sha = shaB.uppercase()
                )
            ),
            now
        )
        assertEquals(listOf(shaB), plan.doneKnown.map { it.sha256 })
        assertEquals(listOf(1L), plan.needsHash.map { it.mediaId })
        assertTrue(TakenAtReconcileLogic.isSha256(shaA))
        assertFalse(TakenAtReconcileLogic.isSha256("a".repeat(63)))
        assertFalse(TakenAtReconcileLogic.isSha256(null))
    }

    @Test
    fun `lotes de 200 y payload del contrato`() {
        val items = (1..450).map { index ->
            TakenAtReconcileItem(
                sha256 = "%064x".format(index),
                takenAtSec = now - index,
                source = if (index % 2 == 0) "mediastore" else "date_modified"
            )
        }
        val batches = TakenAtReconcileLogic.batches(items)
        assertEquals(listOf(200, 200, 50), batches.map { it.size })
        assertEquals(items, batches.flatten())
        assertTrue(TakenAtReconcileLogic.batches(emptyList()).isEmpty())

        val payload = TakenAtReconcileLogic.payload(items.take(1))
        val sent = (payload["items"] as List<*>).single() as Map<*, *>
        assertEquals(items.first().sha256, sent["sha256"])
        assertEquals(items.first().takenAtSec, sent["taken_at"])
        assertEquals("date_modified", sent["source"])
    }

    @Test
    fun `parseo de recuentos y suma de lotes`() {
        val counts = TakenAtReconcileCounts.fromMap(
            mapOf(
                "matched" to 10, "updated" to 7L,
                "skipped" to 3.0, "unknown" to 2
            )
        )
        assertEquals(TakenAtReconcileCounts(10, 7, 3, 2), counts)
        assertEquals(
            TakenAtReconcileCounts(12, 8, 4, 2),
            counts + TakenAtReconcileCounts(2, 1, 1, 0)
        )
        // Respuesta incompleta de un servidor viejo: ceros, sin romper.
        assertEquals(
            TakenAtReconcileCounts(),
            TakenAtReconcileCounts.fromMap(emptyMap())
        )
    }

    @Test
    fun `etiquetas de fuente en espanol`() {
        assertEquals("EXIF", TakenSourceLabels.label("exif"))
        assertEquals("MediaStore", TakenSourceLabels.label("mediastore"))
        assertEquals("vídeo", TakenSourceLabels.label("container"))
        assertEquals("PDF", TakenSourceLabels.label("pdf"))
        assertEquals("nombre", TakenSourceLabels.label("filename"))
        assertEquals(
            "modificación local", TakenSourceLabels.label("date_modified")
        )
        assertEquals("subida", TakenSourceLabels.label("upload"))
        assertEquals("captura", TakenSourceLabels.label("capture"))
        assertEquals("desconocida", TakenSourceLabels.label(null))
        assertEquals("desconocida", TakenSourceLabels.label("otra"))
    }

    @Test
    fun `resumen muestra actualizados ya correctos y no encontrados`() {
        val text = TakenAtReconcileLogic.summaryText(
            TakenAtReconcileSummary(
                scanned = 300,
                sent = 250,
                counts = TakenAtReconcileCounts(
                    matched = 240, updated = 200, skipped = 40, unknown = 10
                ),
                hashed = 50
            )
        )
        assertTrue(text.contains("200 actualizados"))
        assertTrue(text.contains("40 ya correctos"))
        assertTrue(text.contains("10 no encontrados"))
        assertTrue(text.contains("50 archivos"))
        val cancelled = TakenAtReconcileLogic.summaryText(
            TakenAtReconcileSummary(cancelled = true)
        )
        assertTrue(cancelled.contains("cancelada"))
    }
}

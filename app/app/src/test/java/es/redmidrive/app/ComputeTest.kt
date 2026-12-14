package es.redmidrive.app

import es.redmidrive.app.cluster.ComputeLogic
import es.redmidrive.app.cluster.ComputeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cómputo distribuido v1.43.0: parseo y resúmenes de la cola. */
class ComputeTest {

    private fun statusMap(): Map<String, Any?> = mapOf(
        "settings" to mapOf(
            "enabled" to true, "auto_enqueue" to true,
            "min_battery_percent" to 20, "require_charging" to false,
            "wifi_only" to true, "schedule_start_hour" to 0,
            "schedule_end_hour" to 7
        ),
        "counts" to mapOf(
            "queued" to 3, "running" to 1, "leased" to 0,
            "done" to 10, "failed" to 1, "cancelled" to 0,
            "by_kind" to mapOf("ocr" to mapOf("queued" to 3))
        ),
        "nodes" to listOf(
            mapOf(
                "node_id" to "a", "name" to "Redmi", "online" to true,
                "is_self" to true,
                "compute" to mapOf(
                    "capabilities" to mapOf(
                        "pillow" to true, "tesseract" to false,
                        "kinds" to listOf("thumbnail", "integrity")
                    ),
                    "running" to 1, "max_parallel" to 1,
                    "policy_ok" to true,
                    "policy_reasons" to emptyList<String>(),
                    "network_type" to "wifi"
                )
            ),
            mapOf(
                "node_id" to "b", "name" to "Viejo", "online" to true,
                "is_self" to false,
                "compute" to mapOf(
                    "capabilities" to mapOf(
                        "kinds" to listOf("thumbnail", "ocr")
                    ),
                    "running" to 0, "max_parallel" to 2,
                    "policy_ok" to false,
                    "policy_reasons" to listOf("batería 15% < 20%"),
                    "network_type" to "unknown"
                )
            )
        ),
        "recent_jobs" to listOf(
            mapOf(
                "id" to "j1", "kind" to "ocr", "status" to "queued",
                "attempts" to 0, "max_attempts" to 5,
                "created_at" to 100, "updated_at" to 100
            ),
            mapOf(
                "id" to "j2", "kind" to "transcode",
                "status" to "running", "attempts" to 2,
                "max_attempts" to 5, "lease_owner" to "a",
                "created_at" to 90, "updated_at" to 110
            )
        ),
        "services" to listOf(
            mapOf(
                "id" to "notas", "name" to "Notas",
                "actual_node_id" to "b", "desired_node_id" to "b",
                "standby_node_id" to "a",
                "placement_status" to "placed", "data_bytes" to 1234
            )
        )
    )

    @Test
    fun parseaEstadoCompleto() {
        val status = ComputeStatus.fromMap(statusMap())
        assertTrue(status.enabled)
        assertTrue(status.wifiOnly)
        assertEquals(20, status.minBatteryPercent)
        assertEquals(3L, status.counts["queued"])
        assertEquals(2, status.nodes.size)
        assertEquals(listOf("thumbnail", "integrity"),
            status.nodes[0].kinds)
        assertEquals(2, status.recentJobs.size)
        assertEquals("notas", status.services[0].id)
        assertEquals("b", status.services[0].actualNodeId)
    }

    @Test
    fun resumenesEnEspanol() {
        val status = ComputeStatus.fromMap(statusMap())
        val summary = ComputeLogic.summary(status)
        assertTrue(summary.contains("3 en cola"))
        assertTrue(summary.contains("1 ejecutándose"))
        assertTrue(summary.contains("1 nodo(s) pueden"))
        assertEquals("horario: 0:00–7:00",
            ComputeLogic.scheduleLabel(status))
        val names = mapOf("a" to "Redmi", "b" to "Viejo")
        assertTrue(ComputeLogic.nodeSummary(status.nodes[1])
            .contains("en pausa: batería"))
        assertTrue(ComputeLogic.jobSummary(status.recentJobs[1], names)
            .contains("720p · ejecutándose · en Redmi"))
        assertTrue(ComputeLogic.serviceSummary(
            status.services[0], names)
            .contains("en Viejo · standby en Redmi"))
    }

    @Test
    fun etiquetasDeTipoYEstado() {
        assertEquals("miniatura", ComputeLogic.kindLabel("thumbnail"))
        assertEquals("objetos", ComputeLogic.kindLabel("labels"))
        assertEquals("en cola", ComputeLogic.statusLabel("queued"))
        assertEquals("fallido", ComputeLogic.statusLabel("failed"))
        assertEquals(6, ComputeLogic.enqueueKinds.size)
    }

    @Test
    fun estadoVacioNoRompe() {
        val status = ComputeStatus.fromMap(emptyMap())
        assertTrue(status.enabled)
        assertEquals("horario: siempre",
            ComputeLogic.scheduleLabel(status))
        assertTrue(ComputeLogic.summary(status).contains("0 en cola"))
    }
}

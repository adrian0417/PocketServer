package es.redmidrive.app

import es.redmidrive.app.settings.PlatformSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformServicesTest {

    private fun platformMap(): Map<String, Any?> = mapOf(
        "server_version" to "1.18.0",
        "adapter" to "termux",
        "profile_source" to "auto",
        "configured_quota_bytes" to 27L * 1073741824,
        "recommended_quota_bytes" to 20L * 1073741824,
        "profile" to mapOf(
            "name" to "low",
            "max_concurrent_requests" to 12,
            "max_parallel_uploads" to 2,
            "idle_stop_seconds" to 300,
            "service_memory_mb" to 128,
            "budget_ram_mb" to 220,
            "budget_battery" to "sin trabajo en segundo plano"
        ),
        "contracts" to mapOf("api_version" to "v1")
    )

    private fun catalogMap(): Map<String, Any?> = mapOf(
        "isolation" to "directorio/puerto por servicio",
        "network" to "loopback tras proxy autenticado",
        "services" to listOf(
            mapOf(
                "id" to "drive", "name" to "Drive personal",
                "status" to "running", "healthy" to true,
                "on_demand" to false, "autostart" to true,
                "effective_idle_stop_seconds" to 300,
                "effective_memory_mb" to 128,
                "effective_max_concurrency" to 2,
                "proxy_path" to "/"
            ),
            mapOf(
                "id" to "notas", "name" to "Notas (ejemplo)",
                "description" to "Servicio ligero de ejemplo",
                "status" to "stopped", "healthy" to false,
                "on_demand" to true, "autostart" to false,
                "effective_idle_stop_seconds" to 300,
                "effective_memory_mb" to 128,
                "effective_max_concurrency" to 2,
                "proxy_path" to "/svc/notas/",
                "installed" to true, "enabled" to true,
                "available_version" to "1.1.0",
                "category" to "productividad",
                "permissions" to listOf("data:own"),
                "quota_mb" to 64, "data_bytes" to 2048,
                "hash_verified" to true
            ),
            mapOf(
                "id" to "voz", "name" to "Voz",
                "status" to "stopped", "healthy" to false,
                "on_demand" to true, "autostart" to false,
                "effective_idle_stop_seconds" to 300,
                "effective_memory_mb" to 64,
                "effective_max_concurrency" to 2,
                "proxy_path" to "/svc/voz/",
                "installed" to false, "enabled" to false,
                "available_version" to "1.0.0",
                "permissions" to listOf("data:own", "audio:play-server"),
                "quota_mb" to 32, "hash_verified" to true
            )
        )
    )

    @Test
    fun parsesProfileAndCatalog() {
        val summary = PlatformSummary.fromMaps(platformMap(), catalogMap())
        assertEquals("low", summary.profile)
        assertEquals("termux", summary.adapter)
        assertEquals(12L, summary.maxConcurrentRequests)
        assertEquals(3, summary.services.size)
        assertEquals(listOf("notas", "voz"),
            summary.actionableServices().map { it.id })
        assertFalse(summary.services[1].isRunning)
    }

    @Test
    fun formatLinesAreHonestAndSecretFree() {
        val text = PlatformSummary.fromMaps(platformMap(), catalogMap())
            .formatLines().joinToString("\n")
        assertTrue(text, text.contains("Perfil ligero"))
        assertTrue(text, text.contains("Notas — instalado y parado"))
        assertTrue(text.contains("se enciende al usarlo"))
        assertFalse(text.contains("token", ignoreCase = true))
        assertFalse(text.contains("Bearer"))
    }

    @Test
    fun oldServerMapsDegrade() {
        val summary = PlatformSummary.fromMaps(emptyMap(), emptyMap())
        assertEquals("auto", summary.profile)
        assertTrue(summary.services.isEmpty())
        assertTrue(summary.formatLines().any {
            it.contains("aún no ofrece el catálogo")
        })
    }

    @Test
    fun catalogActionsFollowState() {
        val summary = PlatformSummary.fromMaps(platformMap(), catalogMap())
        val notas = summary.services.first { it.id == "notas" }
        val voz = summary.services.first { it.id == "voz" }
        assertEquals(listOf("install"),
            voz.catalogActions().map { it.first })
        assertEquals("disponible para instalar", voz.stateLabel)
        assertEquals(
            listOf("start", "open", "disable", "uninstall"),
            notas.catalogActions().map { it.first })
        assertEquals("status", voz.openPath())
        assertTrue(notas.hashVerified)
        assertEquals(listOf("data:own", "audio:play-server"),
            voz.permissions)
    }
}

package es.redmidrive.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import es.redmidrive.app.cluster.ClusterLogic
import es.redmidrive.app.cluster.ClusterNode
import es.redmidrive.app.cluster.ClusterStatus
import es.redmidrive.app.cluster.QrDecodeLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Clúster doméstico v1.42.0: QR, elección de nodo y escáner. */
class ClusterTest {

    private fun node(
        id: String, load: Double, online: Boolean = true,
        latency: Long? = null
    ) = ClusterNode(
        nodeId = id, name = "nodo-$id", baseUrl = "http://192.168.1.10:8080",
        role = "member", effectiveRole = "member", isSelf = false,
        isCoordinator = false, status = if (online) "online" else "offline",
        online = online, version = "1.29.0", freeBytes = 10_000_000_000,
        totalBytes = 64_000_000_000, objectsBytes = 1_000_000_000,
        filesCount = 10, batteryPercent = 80, batteryCharging = true,
        temperatureC = 32.0, loadScore = load, reliability = 1.0,
        lastLatencyMs = latency, evacuating = false, removed = false
    )

    private fun status(nodes: List<ClusterNode>) = ClusterStatus(
        clusterId = "c1", clusterName = "Casa", replicaFactor = 2,
        nodeId = "a", coordinatorId = "a", singleNode = nodes.size <= 1,
        nodes = nodes, distinctObjects = 10, underReplicated = 0,
        presentCopies = 20, desiredCopies = 20, libraryFiles = 10,
        conflicts = emptyList(), uploadTargetNodeId = null,
        readOrderNodeIds = nodes.map { it.nodeId }
    )

    @Test
    fun parseJoinQrValidoEInvalido() {
        val parsed = ClusterLogic.parseJoinQr(
            "neststore://join?v=1&node=abc-123" +
                "&url=http%3A%2F%2F192.168.1.5%3A8080&code=xyz")
        assertNotNull(parsed)
        assertEquals("abc-123", parsed!!.nodeId)
        assertEquals("http://192.168.1.5:8080", parsed.url)
        assertEquals("xyz", parsed.code)
        assertTrue(ClusterLogic.isJoinQr(
            "redmidrive://join?node=a&url=http%3A%2F%2F10.0.0.2%3A8080&code=c"))
        assertNull(ClusterLogic.parseJoinQr("https://example.com"))
        assertNull(ClusterLogic.parseJoinQr(
            "neststore://pair?server_id=a&url=http%3A%2F%2F10.0.0.2"))
        assertNull(ClusterLogic.parseJoinQr(""))
        assertFalse(ClusterLogic.isJoinQr("texto cualquiera"))
    }

    @Test
    fun subidaAlMenosCargadoYLecturaAlMasRapido() {
        val nodes = listOf(
            node("a", load = 0.8), node("b", load = 0.2),
            node("c", load = 0.1, online = false)
        )
        val cluster = status(nodes)
        assertEquals("b", ClusterLogic.uploadTarget(cluster)?.nodeId)
        assertEquals(
            "a",
            ClusterLogic.readTarget(
                cluster, mapOf("a" to 5L, "b" to 40L))?.nodeId)
        // Sin medición: orden sugerido por el servidor.
        assertEquals(
            "a", ClusterLogic.readTarget(cluster, emptyMap())?.nodeId)
        assertTrue(ClusterLogic.validReplicaFactor(1))
        assertTrue(ClusterLogic.validReplicaFactor(3))
        assertFalse(ClusterLogic.validReplicaFactor(0))
        assertFalse(ClusterLogic.validReplicaFactor(4))
    }

    @Test
    fun resumenesSinSecretos() {
        val cluster = status(listOf(node("a", 0.3), node("b", 0.4)))
        val summary = ClusterLogic.statusSummary(cluster)
        assertTrue(summary.contains("2/2 nodos"))
        assertTrue(summary.contains("réplicas completas"))
        val nodeSummary = ClusterLogic.nodeSummary(node("a", 0.3))
        assertTrue(nodeSummary.contains("batería 80%"))
        assertTrue(nodeSummary.contains("32 °C"))
        assertEquals(
            "«foto.jpg», favorito",
            ClusterLogic.payloadSummary(
                mapOf("name" to "foto.jpg", "favorite" to 1)))
    }

    @Test
    fun decodificaQrGeneradoComoElDelServidor() {
        // Mismo payload que genera el servidor 1.29.0 en su QR PNG;
        // se codifica con ZXing y se decodifica por la ruta del
        // escáner (luminancia Y), sin cámara.
        val text = "neststore://join?v=1&node=abc-123" +
            "&url=http%3A%2F%2F192.168.1.5%3A8080&code=xyz"
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
        val scale = 8
        val border = 4
        val size = (matrix.width + border * 2) * scale
        val luminance = ByteArray(size * size) { 255.toByte() }
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) {
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            val px = (x + border) * scale + dx
                            val py = (y + border) * scale + dy
                            luminance[py * size + px] = 0
                        }
                    }
                }
            }
        }
        assertEquals(
            text, QrDecodeLogic.decodeLuminance(luminance, size, size))
        assertNull(QrDecodeLogic.decodeLuminance(
            ByteArray(100) { 255.toByte() }, 10, 10))
    }

    @Test
    fun estadoDesdeMapaDelServidor() {
        val parsed = ClusterStatus.fromMap(mapOf(
            "cluster_id" to "c1", "cluster_name" to "Casa",
            "replica_factor" to 2, "node_id" to "a",
            "coordinator_id" to "a", "single_node" to false,
            "nodes" to listOf(mapOf(
                "node_id" to "a", "name" to "Redmi",
                "base_url" to "http://192.168.1.5:8080",
                "role" to "founder", "effective_role" to "coordinator",
                "is_self" to true, "is_coordinator" to true,
                "status" to "online", "online" to true,
                "version" to "1.29.0", "free_bytes" to 20_000_000_000L,
                "battery_percent" to 90, "temperature_c" to 31.5,
                "load_score" to 0.25
            )),
            "objects" to mapOf(
                "distinct_objects" to 5, "under_replicated" to 1,
                "present_copies_online" to 9, "desired_copies" to 10),
            "library" to mapOf("files" to 5),
            "conflicts" to emptyList<Any>(),
            "upload_target_node_id" to "a",
            "read_order_node_ids" to listOf("a")
        ))
        assertEquals(2, parsed.replicaFactor)
        assertEquals("Redmi", parsed.nodes[0].name)
        assertEquals(90, parsed.nodes[0].batteryPercent)
        assertEquals(1L, parsed.underReplicated)
    }
}

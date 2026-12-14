package es.redmidrive.app.settings

/**
 * Diagnóstico local resumido (v1.21.0): parseo puro de
 * GET /api/diagnostics (métricas en memoria del servidor, sin
 * secretos/IP/query) y formato para Ajustes → Diagnóstico.
 */
data class DiagnosticsSummary(
    val serverVersion: String,
    val schemaVersion: Long,
    val liveFiles: Long,
    val trashedFiles: Long,
    val folders: Long,
    val albums: Long,
    val requests: Long,
    val errors: Long,
    val responseBytes: Long,
    val slowestRoutes: List<String>,
    val overBudgetRoutes: List<String>,
    /** Pipeline de subida del servidor 1.17.0; vacío en servidores viejos. */
    val pipelineLines: List<String> = emptyList(),
    /** Panel de salud 1.19.0 (espacio/BD/batería/análisis). */
    val healthLines: List<String> = emptyList()
) {
    fun formatLines(): List<String> = buildList {
        add("Servidor $serverVersion · schema v$schemaVersion")
        add("Catálogo: $liveFiles vivos, $trashedFiles en papelera, " +
            "$folders carpetas, $albums álbumes")
        add("Peticiones desde el arranque: $requests " +
            "(errores $errors, respuestas ${responseBytes / 1024} KiB)")
        if (slowestRoutes.isNotEmpty()) {
            add("Rutas más lentas (media): " + slowestRoutes.joinToString(" · "))
        }
        if (overBudgetRoutes.isNotEmpty()) {
            add("Sobre presupuesto: " + overBudgetRoutes.joinToString(", "))
        }
        addAll(pipelineLines)
        addAll(healthLines)
    }

    companion object {
        fun fromMap(map: Map<String, Any?>): DiagnosticsSummary {
            fun num(value: Any?): Long = (value as? Number)?.toLong() ?: 0L
            fun dbl(value: Any?): Double = (value as? Number)?.toDouble() ?: 0.0
            val catalog = map["catalog"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val metrics = map["metrics"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val routes = (metrics["routes"] as? List<*>)
                ?.filterIsInstance<Map<*, *>>() ?: emptyList()
            val slowest = routes
                .sortedByDescending {
                    maxOf(dbl(it["p95_ms"]), dbl(it["avg_ms"]))
                }
                .take(3)
                .map {
                    val p95 = dbl(it["p95_ms"])
                    if (p95 > 0) {
                        "${it["route"]} p95 ${"%.0f".format(p95)} ms"
                    } else {
                        "${it["route"]} ${"%.0f".format(dbl(it["avg_ms"]))} ms"
                    }
                }
            val over = routes
                .filter { it["over_budget"] == true }
                .map { it["route"].toString() }
            val pipeline = map["pipeline"] as? Map<*, *>
            val derivatives = pipeline?.get("derivatives") as? Map<*, *>
            val pipelineLines = buildList {
                if (pipeline != null) {
                    val keepAlive = pipeline["http_keep_alive"] == true
                    add(
                        "Pipeline: HTTP keep-alive " +
                            if (keepAlive) "activo" else "inactivo"
                    )
                    if (derivatives != null) {
                        add(
                            "Derivados en cola: " +
                                "${num(derivatives["pending"])} · " +
                                "procesados ${num(derivatives["processed"])}" +
                                " · media ${"%.0f".format(dbl(derivatives["avg_ms"]))} ms" +
                                if (num(derivatives["dropped"]) > 0) {
                                    " · descartados por saturación " +
                                        num(derivatives["dropped"])
                                } else {
                                    ""
                                }
                        )
                    }
                    add(
                        "Hash incremental: " +
                            "${num(pipeline["incremental_hash_uploads"])} " +
                            "subida(s) en curso · fragmento máx " +
                            "${num(pipeline["max_chunk_bytes"]) / 1048576} MiB"
                    )
                }
            }
            val health = map["health"] as? Map<*, *>
            val throughput = metrics["throughput"] as? Map<*, *>
            val analysis = map["analysis"] as? Map<*, *>
            fun mib(bytes: Long): String =
                if (bytes >= 1073741824) {
                    "%.1f GiB".format(bytes / 1073741824.0)
                } else {
                    "${bytes / 1048576} MiB"
                }
            val healthLines = buildList {
                if (throughput != null) {
                    add(
                        "Throughput desde el arranque: " +
                            "${"%.1f".format(dbl(throughput["requests_per_minute"]))} req/min · " +
                            "errores ${"%.1f".format(dbl(metrics["error_rate"]) * 100)} %"
                    )
                }
                if (health != null) {
                    val free = num(health["disk_free_bytes"])
                    val totalDisk = num(health["disk_total_bytes"])
                    if (totalDisk > 0) {
                        add(
                            "Espacio servidor: ${mib(free)} libres de " +
                                "${mib(totalDisk)} · cuota Drive " +
                                mib(num(health["quota_bytes"]))
                        )
                    }
                    add(
                        "Catálogo SQLite: ${mib(num(health["db_bytes"]))}" +
                            " · WAL ${num(health["wal_bytes"]) / 1024} KiB"
                    )
                    val battery = health["battery"] as? Map<*, *>
                    if (battery != null) {
                        add(
                            "Batería servidor: ${num(battery["percent"])} %" +
                                if (battery["charging"] == true) {
                                    " (cargando)"
                                } else {
                                    ""
                                }
                        )
                    } else {
                        add(
                            "Batería servidor: no disponible sin " +
                                "Termux:API (no se inventa)"
                        )
                    }
                }
                if (analysis != null) {
                    val kinds = analysis["kinds"] as? Map<*, *>
                    fun done(kind: String): Long =
                        num((kinds?.get(kind) as? Map<*, *>)?.get("done"))
                    add(
                        "Análisis local: pHash ${done("phash")} · " +
                            "OCR ${done("ocr")} · etiquetas " +
                            "${done("labels")} · índice " +
                            if (analysis["fts5"] == true) {
                                "FTS5"
                            } else {
                                "LIKE de reserva"
                            }
                    )
                }
            }
            return DiagnosticsSummary(
                serverVersion = map["server_version"]?.toString() ?: "?",
                schemaVersion = num(map["schema_version"]),
                liveFiles = num(catalog["live_files"]),
                trashedFiles = num(catalog["trashed_files"]),
                folders = num(catalog["folders"]),
                albums = num(catalog["albums"]),
                requests = num(metrics["requests"]),
                errors = num(metrics["errors"]),
                responseBytes = num(metrics["response_bytes"]),
                slowestRoutes = slowest,
                overBudgetRoutes = over,
                pipelineLines = pipelineLines,
                healthLines = healthLines
            )
        }
    }
}

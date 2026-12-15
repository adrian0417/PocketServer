package es.redmidrive.app.settings

import es.redmidrive.app.i18n.I18n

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
    /** Duraciones medias más lentas (ms), sin rutas de la API. */
    val slowestMs: List<Long>,
    val overBudgetCount: Int,
    /** Pipeline de subida del servidor 1.17.0; vacío en servidores viejos. */
    val pipelineLines: List<String> = emptyList(),
    /** Panel de salud 1.19.0 (espacio/BD/batería/análisis). */
    val healthLines: List<String> = emptyList()
) {
    /**
     * Texto para Ajustes, localizado vía [I18n]: sin rutas de la
     * API, sin bytes crudos y sin jerga (schema/WAL/FTS5/keep-alive).
     */
    fun formatLines(): List<String> = buildList {
        add(I18n.t("diag.server", I18n.current, serverVersion))
        add(I18n.t(
            "diag.catalog", I18n.current,
            I18n.formatNumber(liveFiles),
            I18n.formatNumber(trashedFiles),
            I18n.formatNumber(folders),
            I18n.formatNumber(albums)))
        add(I18n.t(
            "diag.requests", I18n.current,
            I18n.formatNumber(requests),
            I18n.formatNumber(errors),
            I18n.formatBytes(responseBytes)))
        if (slowestMs.isNotEmpty()) {
            add(I18n.t(
                "diag.slowest", I18n.current,
                slowestMs.joinToString(", ") {
                    "${I18n.formatNumber(it)} ms"
                }))
        }
        if (overBudgetCount == 1) {
            add(I18n.t("diag.over_one"))
        } else if (overBudgetCount > 1) {
            add(I18n.t(
                "diag.over_other", I18n.current,
                I18n.formatNumber(overBudgetCount.toLong())))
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
                .map {
                    maxOf(dbl(it["p95_ms"]), dbl(it["avg_ms"]))
                        .toLong()
                }
                .filter { it > 0 }
                .sortedDescending()
                .take(3)
            val over = routes.count { it["over_budget"] == true }
            val pipeline = map["pipeline"] as? Map<*, *>
            val derivatives = pipeline?.get("derivatives") as? Map<*, *>
            val pipelineLines = buildList {
                if (derivatives != null) {
                    add(
                        I18n.t(
                            "diag.derivatives", I18n.current,
                            I18n.formatNumber(
                                num(derivatives["pending"])),
                            I18n.formatNumber(
                                num(derivatives["processed"])),
                            I18n.formatNumber(
                                dbl(derivatives["avg_ms"]).toLong())) +
                            if (num(derivatives["dropped"]) > 0) {
                                I18n.t(
                                    "diag.derivatives_dropped",
                                    I18n.current,
                                    I18n.formatNumber(
                                        num(derivatives["dropped"])))
                            } else {
                                ""
                            })
                }
                if (pipeline != null &&
                    num(pipeline["incremental_hash_uploads"]) > 0) {
                    add(I18n.t(
                        "diag.uploads", I18n.current,
                        I18n.formatNumber(
                            num(pipeline["incremental_hash_uploads"]))))
                }
            }
            val health = map["health"] as? Map<*, *>
            val throughput = metrics["throughput"] as? Map<*, *>
            val analysis = map["analysis"] as? Map<*, *>
            val healthLines = buildList {
                if (throughput != null) {
                    add(I18n.t(
                        "diag.throughput", I18n.current,
                        I18n.formatDecimal(
                            dbl(throughput["requests_per_minute"])),
                        I18n.formatDecimal(
                            dbl(metrics["error_rate"]) * 100)))
                }
                if (health != null) {
                    val free = num(health["disk_free_bytes"])
                    val totalDisk = num(health["disk_total_bytes"])
                    if (totalDisk > 0) {
                        add(I18n.t(
                            "diag.space", I18n.current,
                            I18n.formatBytes(free),
                            I18n.formatBytes(totalDisk),
                            I18n.formatBytes(
                                num(health["quota_bytes"]))))
                    }
                    if (num(health["db_bytes"]) > 0) {
                        add(I18n.t(
                            "diag.catalog_size", I18n.current,
                            I18n.formatBytes(
                                num(health["db_bytes"]))))
                    }
                    val battery = health["battery"] as? Map<*, *>
                    val percent = battery?.get("percent") as? Number
                    if (percent != null) {
                        add(I18n.t(
                            if (battery["charging"] == true) {
                                "diag.battery_charging"
                            } else {
                                "diag.battery"
                            },
                            I18n.current,
                            I18n.formatNumber(percent.toLong())))
                    } else {
                        add(I18n.t("diag.battery_unknown"))
                    }
                }
                if (analysis != null) {
                    val kinds = analysis["kinds"] as? Map<*, *>
                    fun done(kind: String): Long =
                        num((kinds?.get(kind) as? Map<*, *>)?.get("done"))
                    add(I18n.t(
                        "diag.analysis", I18n.current,
                        I18n.formatNumber(done("phash")),
                        I18n.formatNumber(done("ocr")),
                        I18n.formatNumber(done("labels"))))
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
                slowestMs = slowest,
                overBudgetCount = over,
                pipelineLines = pipelineLines,
                healthLines = healthLines
            )
        }
    }
}

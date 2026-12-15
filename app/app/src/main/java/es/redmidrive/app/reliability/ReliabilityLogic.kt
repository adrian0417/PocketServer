package es.redmidrive.app.reliability

import es.redmidrive.app.i18n.I18n

/**
 * Bloque 4 fase 3 (v1.36.0): fiabilidad — lógica pura testeable.
 *
 * Confirmar una copia externa exige evidencia (tipo + SHA-256 +
 * tamaño exactos + reconocimiento de que está fuera y es legible);
 * sin evidencia el servidor rechaza y esta app ni lo intenta.
 * La primera copia no se fuerza: el recordatorio se puede aplazar.
 */
object ReliabilityLogic {
    val EVIDENCE_TYPES = setOf(
        "verified_download", "manual_external", "encrypted_download")

    fun evidence(
        type: String, sha256: String, size: Long,
        destinationLabel: String
    ): Map<String, Any?> {
        require(type in EVIDENCE_TYPES) { "Tipo de evidencia no válido" }
        require(sha256.length == 64 &&
            sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            "SHA-256 de evidencia no válido"
        }
        require(size > 0) { "Tamaño de evidencia no válido" }
        return mapOf(
            "type" to type,
            "sha256" to sha256.lowercase(),
            "size" to size,
            "external_copy_ack" to true,
            // Etiqueta libre acotada, nunca una ruta del teléfono.
            "destination_label" to destinationLabel
                .replace('/', ' ').replace('\\', ' ')
                .trim().take(80)
        )
    }

    private fun num(v: Any?): Long = (v as? Number)?.toLong() ?: 0L

    @Suppress("UNCHECKED_CAST")
    private fun map(v: Any?): Map<String, Any?> =
        v as? Map<String, Any?> ?: emptyMap()

    private fun modeLabel(raw: Any?): String = I18n.t(
        when (raw?.toString()?.lowercase()) {
            "sample" -> "rel.mode.sample"
            "full" -> "rel.mode.full"
            else -> "rel.mode.other"
        })

    private fun statusLabel(raw: Any?): String = I18n.t(
        when (raw?.toString()?.lowercase()) {
            "ok", "done", "completed", "success" -> "rel.status.ok"
            "problems", "failed", "error" -> "rel.status.problems"
            "running" -> "rel.status.running"
            else -> "rel.status.other"
        })

    /**
     * Resumen legible del estado de fiabilidad, localizado vía
     * [I18n]: sin bytes crudos, sin estados/modos del servidor y
     * sin inventar valores (lo que no consta se dice). Los avisos
     * y recomendaciones del servidor son mensajes conocidos ES:
     * se traducen al mostrar (translateUiText); un mensaje no
     * conocido se conserva tal cual, sin mezclar idiomas.
     */
    fun statusText(d: Map<String, Any?>): String {
        val ext = map(d["external_copy"])
        val integ = map(d["integrity"])
        val last = map(integ["last_run"])
        val health = map(d["health"])
        val battery = map(health["battery"])
        val thermal = map(health["thermal"])
        val storage = map(health["storage"])
        val alerts = (d["alerts"] as? List<*>)?.map { map(it) }
            ?: emptyList()
        val recs = (d["recommendations"] as? List<*>)?.map { map(it) }
            ?: emptyList()
        val volumes: List<*> =
            map(d["expansion"])["volumes"] as? List<*> ?: emptyList<Any>()
        return buildString {
            append(
                if (ext["first_copy_pending"] == true) {
                    I18n.t("rel.first_pending")
                } else {
                    I18n.t(
                        "rel.confirmed", I18n.current,
                        I18n.formatNumber(
                            num(ext["confirmed_packages"])))
                })
            append(I18n.t(
                "rel.unbacked", I18n.current,
                I18n.formatBytes(num(ext["unbacked_bytes"]))))
            if (ext["snoozed_until"] != null) {
                append(I18n.t("rel.snoozed"))
            }
            append(
                if (last.isEmpty()) {
                    I18n.t("rel.integrity_none")
                } else {
                    I18n.t(
                        "rel.integrity_last", I18n.current,
                        modeLabel(last["mode"]),
                        statusLabel(last["status"]),
                        I18n.formatNumber(
                            num(last["checked_objects"])))
                })
            if (integ["due"] == true) {
                append(I18n.t("rel.integrity_due"))
            }
            val percent = battery["percent"] as? Number
            append(
                if (percent != null) {
                    I18n.t(
                        "rel.battery", I18n.current,
                        I18n.formatNumber(percent.toLong()))
                } else {
                    I18n.t("rel.battery_unknown")
                })
            val hottest = thermal["hottest_c"] as? Number
            append(
                if (hottest != null) {
                    I18n.t(
                        "rel.temp", I18n.current,
                        I18n.formatDecimal(hottest.toDouble()))
                } else {
                    I18n.t("rel.temp_unknown")
                })
            append(I18n.t(
                "rel.free", I18n.current,
                I18n.formatBytes(num(storage["disk_free_bytes"]))))
            if (alerts.isNotEmpty()) {
                append(I18n.t(
                    "rel.alerts", I18n.current,
                    alerts.joinToString(" · ") { alert ->
                        val level = I18n.t(
                            when (alert["level"]?.toString()
                                ?.lowercase()) {
                                "warning" -> "rel.level.warning"
                                "error", "critical" -> "rel.level.error"
                                else -> "rel.level.info"
                            })
                        "$level: " + I18n.translateUiText(
                            alert["message"]?.toString().orEmpty())
                    }))
            }
            if (recs.isNotEmpty()) {
                append(recs.joinToString(" ") {
                    I18n.translateUiText(
                        it["text"]?.toString().orEmpty())
                })
            }
            val pub = map(d["publication"])
            if (pub.isNotEmpty()) {
                val lic = map(pub["license"])
                val spdx = (lic["spdx"] ?: lic["recommended"])
                    ?.toString().orEmpty()
                if (spdx.isNotBlank()) {
                    append(I18n.t(
                        "rel.publication", I18n.current, spdx))
                }
            }
            append(
                if (volumes.isEmpty()) {
                    I18n.t("rel.volumes_none")
                } else {
                    I18n.t(
                        "rel.volumes", I18n.current,
                        volumes.joinToString { raw ->
                            val v = map(raw)
                            I18n.t(
                                "rel.volume_free", I18n.current,
                                v["label"]?.toString().orEmpty(),
                                I18n.formatBytes(
                                    num(v["free_bytes"])))
                        })
                })
        }
    }

    fun integrityText(d: Map<String, Any?>): String = I18n.t(
        "rel.integrity_result", I18n.current,
        modeLabel(d["mode"]),
        statusLabel(d["status"]),
        I18n.formatNumber(num(d["checked_objects"])),
        I18n.formatNumber(num(d["referenced_objects"])),
        I18n.formatNumber(num(d["missing_count"])),
        I18n.formatNumber(num(d["corrupt_count"])),
        I18n.t(
            if (d["db_ok"] == true) "rel.catalog_ok"
            else "rel.catalog_bad"))

    fun rehearsalText(d: Map<String, Any?>): String = I18n.t(
        "rel.rehearsal", I18n.current,
        I18n.t(
            if (d["verified"] == true) "rel.verified_yes"
            else "rel.verified_no"),
        I18n.formatNumber(num(d["files"])),
        I18n.formatNumber(num(d["objects_verified"])),
        I18n.formatNumber(num(d["would_create"])))
}

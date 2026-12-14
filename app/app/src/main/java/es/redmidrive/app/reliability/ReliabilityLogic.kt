package es.redmidrive.app.reliability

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

    /** Resumen legible del estado /api/reliability (sin inventar
     *  valores: lo que no consta se dice). */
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
                    "Primera copia externa aún pendiente, sin " +
                        "forzar: puedes aplazar el recordatorio. "
                } else {
                    "Copia externa confirmada " +
                        "(${num(ext["confirmed_packages"])} paquetes). "
                })
            append("Sin respaldar: ${num(ext["unbacked_bytes"])} bytes. ")
            if (ext["snoozed_until"] != null) {
                append("Recordatorio aplazado. ")
            }
            append(
                if (last.isEmpty()) {
                    "Integridad sin ejecutar todavía. "
                } else {
                    "Integridad ${last["mode"]}: ${last["status"]} " +
                        "(${num(last["checked_objects"])} objetos). "
                })
            if (integ["due"] == true) {
                append("Integridad vencida: se hará una muestra " +
                    "acotada con batería/temperatura adecuadas. ")
            }
            append(
                "Batería: " + (battery["percent"]?.let { "$it%" }
                    ?: "no consta") + ". ")
            append(
                "Temperatura: " + (thermal["hottest_c"]?.let { "$it °C" }
                    ?: "no consta") + ". ")
            append("Libre en disco: ${num(storage["disk_free_bytes"])} bytes. ")
            if (alerts.isNotEmpty()) {
                append("Alertas: " + alerts.joinToString(" · ") {
                    "${it["level"]}: ${it["message"]}"
                } + ". ")
            }
            if (recs.isNotEmpty()) {
                append(recs.joinToString(" ") { "${it["text"]}" })
            }
            // Bloque E (v1.46.0): publicación local sin imponer.
            val pub = map(d["publication"])
            if (pub.isNotEmpty()) {
                val lic = map(pub["license"])
                append(" Publicación local: sin remoto Git " +
                    "(nada subido), licencia " +
                    "${lic["spdx"] ?: lic["recommended"]} aplicada, " +
                    "firma release con keystore " +
                    "externo (sin secretos en el repo) y beta con " +
                    "hardware variado antes de publicar.")
            }
            append(
                if (volumes.isEmpty()) {
                    " Sin volúmenes SD/USB detectados."
                } else {
                    " Expansión detectada: " + volumes.joinToString {
                        val v = map(it)
                        "${v["label"]} (libre ${num(v["free_bytes"])} B)"
                    } + "."
                })
        }
    }

    fun integrityText(d: Map<String, Any?>): String =
        "Integridad ${d["mode"]}: ${d["status"]} · " +
            "${num(d["checked_objects"])}/${num(d["referenced_objects"])} " +
            "objetos · ausentes ${num(d["missing_count"])} · " +
            "corruptos ${num(d["corrupt_count"])} · BD " +
            (if (d["db_ok"] == true) "ok" else "con problemas") +
            ". Solo diagnóstico: nada se ha borrado ni reparado."

    fun rehearsalText(d: Map<String, Any?>): String =
        "Ensayo de restauración (temporal, datos reales intactos): " +
            "verificado=${d["verified"]} · ${num(d["files"])} archivos · " +
            "${num(d["objects_verified"])} objetos verificados · " +
            "se crearían ${num(d["would_create"])}. ${d["next_step"]}"
}

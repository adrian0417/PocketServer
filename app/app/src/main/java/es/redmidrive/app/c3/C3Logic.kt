package es.redmidrive.app.c3

import es.redmidrive.app.i18n.I18n

/**
 * Bloque C3 (v1.27.0): lógica pura — copia cifrada/programada,
 * multi-dispositivo. Sin Android: testeable
 * en JVM. La frase de backup nunca se persiste en el teléfono: solo
 * viaja en la petición que cifra/verifica y se olvida.
 */
object BackupCryptoLogic {
    const val MIN_PASSPHRASE = 12

    fun passphraseError(passphrase: String): String? = when {
        passphrase.length < MIN_PASSPHRASE ->
            "La frase debe tener al menos $MIN_PASSPHRASE caracteres. " +
                "No se guarda en ningún sitio: si la pierdes, la " +
                "copia cifrada es irrecuperable."
        passphrase.length > 512 -> "Frase demasiado larga."
        else -> null
    }

    fun confirmError(passphrase: String, repeated: String): String? =
        passphraseError(passphrase)
            ?: if (passphrase != repeated) {
                "Las dos frases no coinciden; no se ha cifrado nada."
            } else null
}

object ScheduleLogic {
    /** Recordatorio accionable, sin spam: paquete listo envejecido
     *  o programación vencida con pendientes. */
    fun reminder(readyAgeDays: Long?, reminderAfterDays: Long,
                 due: Boolean, unbackedFiles: Long): Boolean =
        (readyAgeDays != null && readyAgeDays >= reminderAfterDays) ||
            (due && unbackedFiles > 0)

    fun statusText(enabled: Boolean, intervalDays: Long,
                   unbackedFiles: Long, readyAgeDays: Long?): String =
        buildString {
            append(
                if (enabled) {
                    I18n.t(
                        "schedule.on", I18n.current,
                        I18n.formatNumber(intervalDays))
                } else {
                    I18n.t("schedule.off")
                })
            append(I18n.t(
                "schedule.unbacked", I18n.current,
                I18n.formatNumber(unbackedFiles)))
            if (readyAgeDays != null) {
                append(I18n.t(
                    "schedule.ready", I18n.current,
                    I18n.formatNumber(readyAgeDays)))
            }
        }
}

object DeviceProfileLogic {
    /** Resumen de filtros que este dispositivo publica en su perfil
     *  (sin rutas ni secretos): otros clientes y la web lo muestran. */
    fun filterSummary(mode: String, folderCount: Int,
                      categories: List<String>,
                      autoUpload: Boolean): Map<String, Any?> = mapOf(
        "mode" to mode.take(40),
        "folder_count" to folderCount.coerceAtLeast(0),
        "categories" to categories.take(32).map { it.take(24) },
        "auto_upload" to autoUpload
    )

    fun deviceLine(name: String, state: String, uploadedFiles: Long,
                   targetAlbumName: String?): String =
        "$name · ${if (state == "revoked") "revocado" else "activo"} · " +
            "$uploadedFiles subidos" +
            (targetAlbumName?.let { " · destino: $it" } ?: "")

    /**
     * Línea legible del perfil publicado, localizada: nunca el
     * mapa crudo de filtros ni ids de álbum/dispositivo.
     */
    fun profileLine(
        summary: Map<String, Any?>?,
        targetAlbumName: String?
    ): String {
        val mode = I18n.t(
            when (summary?.get("mode")?.toString()?.lowercase()) {
                "all" -> "devices.mode.all"
                "only_selected" -> "devices.mode.only_selected"
                "except_selected" -> "devices.mode.except_selected"
                else -> "devices.mode.other"
            })
        val folderCount =
            (summary?.get("folder_count") as? Number)?.toLong() ?: 0L
        val categories = (summary?.get("categories") as? List<*>)
            ?.map { it.toString() }?.filter { it.isNotBlank() }
            ?: emptyList()
        val filters = I18n.t(
            "devices.filters", I18n.current, mode,
            I18n.formatNumber(folderCount),
            if (categories.isEmpty()) {
                I18n.t("devices.no_categories")
            } else {
                I18n.t(
                    "devices.categories", I18n.current,
                    categories.joinToString(", "))
            }) + " · " + I18n.t(
            if (summary?.get("auto_upload") == true) {
                "devices.auto_on"
            } else {
                "devices.auto_off"
            })
        return I18n.t(
            "devices.profile", I18n.current, filters,
            targetAlbumName?.takeIf { it.isNotBlank() }
                ?: I18n.t("devices.no_destination"))
    }
}

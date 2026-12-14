package es.redmidrive.app.c3

/**
 * Bloque C3 (v1.27.0): lógica pura — copia cifrada/programada,
 * multi-dispositivo y personas desactivadas. Sin Android: testeable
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
                if (enabled) "Programado cada $intervalDays días. "
                else "Sin programar. ")
            append("Sin copia externa: $unbackedFiles archivos. ")
            if (readyAgeDays != null) {
                append("Paquete listo desde hace $readyAgeDays días: " +
                    "descárgalo fuera de NestStore y confirma; en el " +
                    "NestStore no es copia externa.")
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
}

object PeopleLogic {
    /** Personas (v1.45.0): opt-in solo local, desactivado por
     *  defecto, manual y sin plantillas biométricas. La gestión
     *  vive en Ajustes → Experiencia. */
    const val ENABLED = false
    const val EXPLANATION =
        "Opt-in y solo local, desactivado por defecto: marcas " +
            "personas a mano en este nodo, sin reconocimiento " +
            "facial ni plantillas biométricas, y nada se sube, " +
            "se replica ni entra en copias. Actívalo y gestiónalo " +
            "en Ajustes → Experiencia → Personas; borrarlo todo " +
            "es un toque."
}

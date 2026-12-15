package es.redmidrive.app

/**
 * Marca visible centralizada (fase 3, bloque 1). applicationId,
 * preferencias, WorkManager, canales y datos legacy NO cambian:
 * renombrarlos perdería emparejamiento, cola y ajustes. Todo texto,
 * archivo o esquema nuevo sale de aquí; los alias legacy se aceptan
 * para siempre (descubrimiento, QR, temas).
 */
object Brand {
    const val NAME = "PocketServer"
    const val DEFAULT_SERVICE_NAME = "NestStore"
    const val SERVICE = "neststore"
    const val LEGACY_SERVICE = "redmi-drive"
    const val SERVICE_TYPE = "_neststore._tcp."
    const val LEGACY_SERVICE_TYPE = "_redmidrive._tcp."
    val SERVICE_TYPES = listOf(SERVICE_TYPE, LEGACY_SERVICE_TYPE)
    val ACCEPTED_SERVICES = setOf(SERVICE, LEGACY_SERVICE)
    const val PAIRING_SCHEME = "neststore"
    const val LEGACY_PAIRING_SCHEME = "redmidrive"
    val ACCEPTED_PAIRING_SCHEMES = listOf(PAIRING_SCHEME, LEGACY_PAIRING_SCHEME)
    const val UPDATE_FILENAME_PREFIX = "neststore-update-v"
    const val BACKUP_FILENAME_PREFIX = "neststore-backup-"
    const val THEME_FILENAME_PREFIX = "neststore-tema-"
}

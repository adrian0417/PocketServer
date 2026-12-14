"""NestStore server package (legacy data/API identifiers preserved).

Marca visible centralizada (fase 3, bloque 1): todo texto, nombre de
archivo o esquema nuevo sale de estas constantes. Los identificadores
legacy (paquete ``redmi_drive``, wire ``redmi-drive``, formato de copia,
directorio de datos existente) son alias de compatibilidad permanentes:
renombrarlos rompería emparejamiento, descubrimiento y datos.
"""

__version__ = "1.35.2"
BRAND_NAME = "NestStore"
SERVICE_NAME = "neststore"
LEGACY_SERVICE_NAME = "redmi-drive"
# Wire compat permanente: health.service y el payload broadcast
# anuncian LEGACY_SERVICE_NAME para que las APK pre-rebrand (que solo
# aceptan "redmi-drive") sigan descubriendo el servidor y puedan
# autoactualizarse. El nombre actual viaja en health.service_name.
WIRE_SERVICE_NAME = LEGACY_SERVICE_NAME
ACCEPTED_SERVICE_NAMES = (SERVICE_NAME, LEGACY_SERVICE_NAME)
MDNS_SERVICE_TYPE = "_neststore._tcp.local"
LEGACY_MDNS_SERVICE_TYPE = "_redmidrive._tcp.local"
MDNS_SERVICE_TYPES = (MDNS_SERVICE_TYPE, LEGACY_MDNS_SERVICE_TYPE)
# Emparejamiento QR/deep-link: esquema nuevo + alias legacy aceptado.
PAIRING_SCHEME = "neststore"
LEGACY_PAIRING_SCHEME = "redmidrive"
ACCEPTED_PAIRING_SCHEMES = (PAIRING_SCHEME, LEGACY_PAIRING_SCHEME)
# Nombres visibles de archivos generados.
UPDATE_FILENAME_PREFIX = "neststore-v"
BACKUP_FILENAME_PREFIX = "neststore-backup-"
THEME_FILENAME_PREFIX = "neststore-tema-"
# Directorios por defecto en instalaciones nuevas; si existe el legacy
# se reutiliza tal cual (migración sin mover ni perder datos).
DATA_DIR_NAME = "neststore-data"
LEGACY_DATA_DIR_NAME = "redmi-drive-data"
CONFIG_DIR_NAME = "neststore"
LEGACY_CONFIG_DIR_NAME = "redmi-drive"

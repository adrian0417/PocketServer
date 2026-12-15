"""Idiomas ES/EN (servidor 1.26.0, bloque 5 fase 3).

Un solo catálogo por idioma, sin duplicar lógica: la web, los errores
de la API, la página de invitado/compartido y la experiencia por
servicios resuelven textos aquí. Fallback siempre a español (idioma
original): clave ausente en EN -> ES; clave ausente en ambos -> la
propia clave (visible en tests, nunca excepción en producción).
Formatos locales de número/tamaño/fecha y plurales sin dependencias.
"""
from __future__ import annotations

import re
import time

LOCALES = ("es", "en")
DEFAULT_LOCALE = "es"

STRINGS: dict[str, dict[str, str]] = {
    "es": {
        "app.name": "NestStore",
        "nav.home": "Inicio", "nav.gallery": "Galería",
        "nav.sync": "Sincronización", "nav.backups": "Copias",
        "nav.settings": "Ajustes", "nav.search": "Buscar",
        "home.title": "Inicio por servicios",
        "home.subtitle": "Tus servicios domésticos, en este móvil servidor",
        "home.quick_actions": "Acciones rápidas",
        "home.services": "Servicios", "home.recent": "Recientes",
        "home.no_services": "Sin servicios disponibles todavía.",
        "search.global": "Búsqueda global",
        "search.hint": "Archivos, servicios, notas, documentos y música",
        "search.placeholder": "Buscar en todo NestStore…",
        "search.results": "Resultados", "search.none": "Sin resultados.",
        "search.group.files": "Archivos",
        "search.group.services": "Servicios",
        "search.group.notes": "Notas",
        "search.group.documents": "Documentos",
        "search.group.music": "Música",
        "action.search": "Buscar", "action.upload": "Subir ahora",
        "action.backups": "Copias", "action.settings": "Ajustes",
        "action.notes": "Notas", "action.gallery": "Galería",
        "action.refresh": "Actualizar", "action.save": "Guardar",
        "action.forget": "Olvidar", "action.download": "Descargar",
        "action.cancel": "Cancelar", "action.open": "Abrir",
        "service.drive": "NestStore",
        "service.drive.desc": "Archivos, galería, subidas y copias.",
        "service.notas": "Notas",
        "service.notas.desc": "Notas de texto bajo demanda.",
        "service.voz": "Voz",
        "service.voz.desc": "Lee texto por el altavoz del servidor, con efectos.",
        "service.asistente": "Asistente",
        "service.asistente.desc": "LLM ligero local, sin nube.",
        "service.sensores": "Sensores",
        "service.sensores.desc": "Batería, temperatura, RAM y disco.",
        "service.state.running": "en marcha",
        "service.state.stopped": "parado (arranca al consultar)",
        "service.state.available": "disponible para instalar",
        "service.state.resident": "residente",
        "service.state.disabled": "desactivado",
        "language.title": "Idioma", "language.system": "Sistema",
        "language.es": "Español", "language.en": "English",
        "language.help": "Sistema sigue el idioma del dispositivo; "
                         "Español/English lo fijan en app, web, "
                         "notificaciones y widget.",
        "a11y.title": "Accesibilidad",
        "a11y.help": "TalkBack en acciones, fuente grande respetada "
                     "y contraste reforzado opcional.",
        "a11y.high_contrast": "Contraste reforzado",
        "a11y.large_font": "Fuente grande",
        "web.subtitle": "Servidor doméstico · frase maestra o token "
                        "de dispositivo",
        "web.state": "Estado", "web.trash": "Papelera",
        "web.devices": "Dispositivos",
        "web.platform_services": "Plataforma y servicios",
        "web.upload": "Subir archivos", "web.search": "Buscar",
        "web.timeline": "Cronología", "web.albums": "Álbumes",
        "web.sharing": "Compartir (LAN temporal)",
        "web.duplicates": "Duplicados y similares",
        "web.encrypted_backup": "Copia cifrada y programada",
        "web.reliability": "Fiabilidad", "web.guests": "Invitados LAN",
        "web.people": "Personas", "web.gallery": "Galería y archivos",
        "web.loading": "Cargando…",
        "web.guest": "Invitado", "web.guest_help": "Acceso temporal "
                        "limitado a una carpeta o álbum, solo en "
                        "esta Wi-Fi.",
        "share.file": "Archivo compartido temporalmente",
        "share.folder": "Carpeta compartida temporalmente (ZIP)",
        "share.album": "Álbum compartido temporalmente (ZIP)",
        "share.other": "Compartido temporalmente",
        "share.lan_only": "solo en esta Wi-Fi",
        "share.expires": "El enlace caduca el {date} (en {remaining}).",
        "share.downloads_left": "Descargas restantes: {count}.",
        "share.note": "Cualquiera con este enlace dentro de la red "
                      "local puede descargar hasta que caduque o se "
                      "revoque. No se muestra el resto del Drive.",
        "share.unavailable": "Enlace no válido o caducado",
        "share.unavailable_help": "Este enlace ha caducado, se ha "
                                  "revocado o ya no existe.",
        "error.unauthorized": "Credencial no válida o ausente.",
        "error.forbidden": "La credencial no tiene el alcance necesario.",
        "error.not_found": "No encontrado.",
        "error.invalid": "Petición no válida.",
        "error.conflict": "Conflicto con el estado actual.",
        "error.rate_limited": "Demasiados intentos; espera un poco.",
        "error.server_busy": "Servidor saturado; reintenta en unos "
                             "segundos.",
        "error.internal": "Error interno.",
        "error.service_not_found": "Servicio no encontrado.",
        "error.invalid_query": "Búsqueda no válida.",
        "files.one": "{count} archivo", "files.other": "{count} archivos",
        "results.one": "{count} resultado",
        "results.other": "{count} resultados",
        "services.one": "{count} servicio",
        "services.other": "{count} servicios",
        "notes.one": "{count} nota", "notes.other": "{count} notas",
        "hours.one": "1 h", "hours.other": "unas {count} h",
        "minutes.one": "1 min", "minutes.other": "unos {count} min",
    },
    "en": {
        "app.name": "NestStore",
        "nav.home": "Home", "nav.gallery": "Gallery",
        "nav.sync": "Sync", "nav.backups": "Backups",
        "nav.settings": "Settings", "nav.search": "Search",
        "home.title": "Home by services",
        "home.subtitle": "Your home services, on this server phone",
        "home.quick_actions": "Quick actions",
        "home.services": "Services", "home.recent": "Recent",
        "home.no_services": "No services available yet.",
        "search.global": "Global search",
        "search.hint": "Files, services, notes, documents and music",
        "search.placeholder": "Search everything in NestStore…",
        "search.results": "Results", "search.none": "No results.",
        "search.group.files": "Files",
        "search.group.services": "Services",
        "search.group.notes": "Notes",
        "search.group.documents": "Documents",
        "search.group.music": "Music",
        "action.search": "Search", "action.upload": "Upload now",
        "action.backups": "Backups", "action.settings": "Settings",
        "action.notes": "Notes", "action.gallery": "Gallery",
        "action.refresh": "Refresh", "action.save": "Save",
        "action.forget": "Forget", "action.download": "Download",
        "action.cancel": "Cancel", "action.open": "Open",
        "service.drive": "NestStore",
        "service.drive.desc": "Files, gallery, uploads and backups.",
        "service.notas": "Notes",
        "service.notas.desc": "On-demand text notes.",
        "service.voz": "Voice",
        "service.voz.desc": "Reads text on the server speaker, with effects.",
        "service.asistente": "Assistant",
        "service.asistente.desc": "Lightweight local LLM, no cloud.",
        "service.sensores": "Sensors",
        "service.sensores.desc": "Battery, temperature, RAM and disk.",
        "service.state.running": "running",
        "service.state.stopped": "stopped (starts on demand)",
        "service.state.available": "available to install",
        "service.state.resident": "resident",
        "service.state.disabled": "disabled",
        "language.title": "Language", "language.system": "System",
        "language.es": "Español", "language.en": "English",
        "language.help": "System follows the device language; "
                         "Español/English pin it in the app, web, "
                         "notifications and widget.",
        "a11y.title": "Accessibility",
        "a11y.help": "TalkBack on actions, large fonts respected "
                     "and optional high contrast.",
        "a11y.high_contrast": "High contrast",
        "a11y.large_font": "Large font",
        "web.subtitle": "Home server · master passphrase or device token",
        "web.state": "Status", "web.trash": "Trash",
        "web.devices": "Devices",
        "web.platform_services": "Platform and services",
        "web.upload": "Upload files", "web.search": "Search",
        "web.timeline": "Timeline", "web.albums": "Albums",
        "web.sharing": "Sharing (temporary LAN)",
        "web.duplicates": "Duplicates and similar",
        "web.encrypted_backup": "Encrypted and scheduled backup",
        "web.reliability": "Reliability", "web.guests": "LAN guests",
        "web.people": "People", "web.gallery": "Gallery and files",
        "web.loading": "Loading…",
        "web.guest": "Guest", "web.guest_help": "Temporary access "
                        "limited to one folder or album, on this "
                        "Wi-Fi only.",
        "share.file": "Temporarily shared file",
        "share.folder": "Temporarily shared folder (ZIP)",
        "share.album": "Temporarily shared album (ZIP)",
        "share.other": "Temporarily shared",
        "share.lan_only": "on this Wi-Fi only",
        "share.expires": "This link expires on {date} (in {remaining}).",
        "share.downloads_left": "Downloads left: {count}.",
        "share.note": "Anyone with this link on the local network can "
                      "download until it expires or is revoked. The "
                      "rest of the Drive is not shown.",
        "share.unavailable": "Link unavailable",
        "share.unavailable_help": "This link has expired, was revoked "
                                  "or no longer exists.",
        "error.unauthorized": "Missing or invalid credential.",
        "error.forbidden": "The credential lacks the required scope.",
        "error.not_found": "Not found.",
        "error.invalid": "Invalid request.",
        "error.conflict": "Conflict with the current state.",
        "error.rate_limited": "Too many attempts; wait a moment.",
        "error.server_busy": "Server busy; retry in a few seconds.",
        "error.internal": "Internal error.",
        "error.service_not_found": "Service not found.",
        "error.invalid_query": "Invalid search.",
        "files.one": "{count} file", "files.other": "{count} files",
        "results.one": "{count} result",
        "results.other": "{count} results",
        "services.one": "{count} service",
        "services.other": "{count} services",
        "notes.one": "{count} note", "notes.other": "{count} notes",
        "hours.one": "1 h", "hours.other": "about {count} h",
        "minutes.one": "1 min", "minutes.other": "about {count} min",
    },
}

# Códigos de error conocidos -> clave localizada. El mensaje original
# (español) se conserva en "error"; "error_localized" es aditivo.
ERROR_CODE_KEYS = {
    "unauthorized": "error.unauthorized",
    "insufficient_scope": "error.forbidden",
    "not_found": "error.not_found",
    "service_not_found": "error.service_not_found",
    "invalid_query": "error.invalid_query",
    "rate_limited": "error.rate_limited",
    "server_busy": "error.server_busy",
    "internal_error": "error.internal",
}
_STATUS_KEYS = {400: "error.invalid", 401: "error.unauthorized",
                403: "error.forbidden", 404: "error.not_found",
                409: "error.conflict", 422: "error.invalid",
                429: "error.rate_limited", 500: "error.internal",
                503: "error.server_busy"}


def normalize_locale(value: str | None) -> str | None:
    if not value:
        return None
    tag = str(value).strip().lower().replace("_", "-")
    for part in tag.split(","):
        lang = part.split(";")[0].strip().split("-")[0]
        if lang in LOCALES:
            return lang
    return None


def resolve_locale(*, lang: str | None = None,
                   accept_language: str | None = None) -> str:
    """?lang= manda; luego Accept-Language; fallback español."""
    return (normalize_locale(lang)
            or normalize_locale(accept_language)
            or DEFAULT_LOCALE)


def t(key: str, locale: str = DEFAULT_LOCALE, **fmt) -> str:
    loc = normalize_locale(locale) or DEFAULT_LOCALE
    text = STRINGS[loc].get(key) or STRINGS[DEFAULT_LOCALE].get(key) or key
    if fmt:
        try:
            return text.format(**fmt)
        except (KeyError, IndexError, ValueError):
            return text
    return text


def plural(base: str, count: int, locale: str = DEFAULT_LOCALE) -> str:
    suffix = "one" if int(count) == 1 else "other"
    return t(f"{base}.{suffix}", locale,
             count=format_number(count, locale))


def format_number(value, locale: str = DEFAULT_LOCALE) -> str:
    loc = normalize_locale(locale) or DEFAULT_LOCALE
    if isinstance(value, float) and not value.is_integer():
        raw = f"{value:,.1f}"
    else:
        raw = f"{int(value):,}"
    if loc == "es":  # 1.234,5
        return raw.replace(",", "\0").replace(".", ",").replace("\0", ".")
    return raw


def format_bytes(size, locale: str = DEFAULT_LOCALE) -> str:
    value = float(size or 0)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if value < 1024 or unit == "TiB":
            if unit == "B":
                return f"{format_number(int(value), locale)} B"
            return f"{format_number(round(value, 1), locale)} {unit}"
        value /= 1024
    return f"{size} B"


def format_date(epoch, locale: str = DEFAULT_LOCALE) -> str:
    if not epoch:
        return "—"
    loc = normalize_locale(locale) or DEFAULT_LOCALE
    fmt = "%d/%m/%Y %H:%M" if loc == "es" else "%m/%d/%Y %H:%M"
    return time.strftime(fmt, time.localtime(int(epoch)))


def localized_error(status: int, code: str | None,
                    locale: str) -> str:
    key = ERROR_CODE_KEYS.get(code or "") or _STATUS_KEYS.get(
        status, "error.internal")
    return t(key, locale)


def catalog(locale: str) -> dict:
    loc = normalize_locale(locale) or DEFAULT_LOCALE
    # Cobertura completa: EN incompleto caería a ES clave a clave.
    merged = {**STRINGS[DEFAULT_LOCALE], **STRINGS[loc]}
    return {"locale": loc, "fallback_locale": DEFAULT_LOCALE,
            "locales": list(LOCALES), "strings": merged,
            "keys": sorted(merged),
            "ui_dictionary": WEB_ES_EN if loc == "en" else {}}


# ==== Capa ES->EN para texto web hardcodeado (v1.47) ====
# La web (http/web.py) tenía data-i18n solo en cabeceras: botones,
# párrafos, placeholders y textos dinámicos JS quedaban en español
# con English elegido. Este diccionario es la fuente única: web.py
# lo inyecta como JSON y applyI18n traduce nodos de texto/atributos
# sin data-i18n (conservando el original para volver a español).
# Nombres de archivo/usuario: la coincidencia es exacta o por
# patrones anclados; ver translate_ui_text.
WEB_ES_EN: dict[str, str] = {
    "Generar QR de unión (un solo uso, 10 min)":
        "Generate join QR (single use, 10 min)",
    "Papelera": "Trash", "Dispositivos": "Devices",
    "Galería y archivos": "Gallery and files",
    "Cronología": "Timeline", "Álbumes": "Albums",
    "Fiabilidad": "Reliability", "Personas": "People",
    "Preparar paquete de backup": "Prepare backup package",
    "Mover todo a la papelera": "Move everything to trash",
    "Restaurar todo": "Restore everything",
    "Vaciar papelera": "Empty trash",
    "Emparejar, listar, renombrar y revocar dispositivos requiere "
    "la frase maestra. El token de un dispositivo se muestra una "
    "sola vez al emparejarlo; guárdalo en ese dispositivo.":
        "Pairing, listing, renaming and revoking devices requires "
        "the master passphrase. A device token is shown only once "
        "when pairing; store it on that device.",
    "Sin borrado automático: la papelera solo se vacía con el "
    "botón de vaciar. Mover todo a la papelera no borra nada "
    "físico y se puede deshacer restaurando todo; vaciar sí borra "
    "definitivamente los objetos que ningún archivo vivo "
    "referencia. Las carpetas, los backups y los dispositivos no "
    "se tocan.":
        "No automatic deletion: the trash is only emptied with the "
        "empty button. Moving everything to trash deletes nothing "
        "physical and can be undone by restoring everything; "
        "emptying does permanently delete objects that no live "
        "file references. Folders, backups and devices are not "
        "touched.",
    "Perfil según RAM/CPU/espacio/batería y catálogo de servicios "
    "ligeros sin root: cada uno en su directorio y puerto de "
    "loopback, arranque bajo demanda y parada por inactividad. "
    "Acceso solo por este proxy autenticado en la LAN; sin abrir "
    "el router.":
        "Profile based on RAM/CPU/space/battery and a catalogue of "
        "lightweight no-root services: each in its own directory "
        "and loopback port, on-demand start and idle stop. Access "
        "only through this authenticated LAN proxy; the router is "
        "never opened.",
    "Emparejar dispositivo": "Pair device", "Listar": "List",
    "Actualizar catálogo": "Refresh catalogue",
    "Subir por fragmentos": "Upload in chunks",
    "Texto": "Text", "Tema": "Theme", "Tema visual": "Visual theme",
    "Predeterminada": "Default", "Océano": "Ocean",
    "Bosque": "Forest", "Atardecer": "Sunset", "Claro": "Light",
    "Busca en nombre, texto OCR y etiquetas.":
        "Searches name, OCR text and tags.",
    "Cargar timeline": "Load timeline",
    "Por fecha de captura (o de subida si no hay).":
        "By capture date (or upload date if none).",
    "Cargar álbumes": "Load albums",
    "Enlaces con caducidad y revocación; solo red local, sin "
    "abrir el router. El token se muestra una vez.":
        "Links with expiry and revocation; local network only, "
        "without opening the router. The token is shown once.",
    "Ver enlaces": "View links",
    "Solo propuesta: nada se borra desde aquí; la papelera lógica "
    "exige confirmación en la app tras comparar.":
        "Proposal only: nothing is deleted from here; the logical "
        "trash requires confirmation in the app after comparing.",
    "Revisar": "Review",
    "La frase de backup no se almacena: sin ella el paquete .rdbk "
    "es irrecuperable. Programar crea el paquete en el El "
    "servidor; no es copia externa hasta descargarlo fuera y "
    "confirmar.":
        "The backup passphrase is not stored: without it the .rdbk "
        "package is unrecoverable. Scheduling creates the package "
        "on the server; it is not an external backup until you "
        "download it elsewhere and confirm.",
    "Programar": "Schedule", "Cada": "Every", "días": "days",
    "Guardar programación": "Save schedule", "Estado": "Status",
    "Cifrar paquete listo": "Encrypt ready package",
    "Restauración guiada (dry-run)": "Guided restore (dry-run)",
    "Copia externa guiada sin forzar la primera (confirmar exige "
    "evidencia: SHA-256/tamaño de la copia ya fuera), integridad "
    "periódica de objetos/BD/manifiestos, ensayo de restauración "
    "solo en temporal, salud del móvil servidor, migración "
    "verificada sin secretos y expansión SD/USB como plan (nada "
    "se mueve solo).":
        "Guided external backup without forcing the first one "
        "(confirming requires evidence: SHA-256/size of the copy "
        "already outside), periodic object/DB/manifest integrity, "
        "restore rehearsal only in a temporary area, server phone "
        "health, verified secret-free migration and SD/USB "
        "expansion as a plan (nothing moves by itself).",
    "Estado de fiabilidad": "Reliability status",
    "Integridad (muestra)": "Integrity (sample)",
    "Integridad completa": "Full integrity",
    "Aplazar recordatorio 14 días": "Snooze reminder for 14 days",
    "Ensayar restauración del paquete listo":
        "Rehearse restoring the ready package",
    "Manifiesto de migración": "Migration manifest",
    "Plan de expansión SD/USB": "SD/USB expansion plan",
    "Token acotado a una carpeta o álbum, con caducidad y "
    "revocación. Un invitado puede ver su alcance pegando su "
    "token rg1 abajo; no accede al resto de la API.":
        "Token scoped to one folder or album, with expiry and "
        "revocation. A guest can view their scope by pasting "
        "their rg1 token below; they cannot access the rest of "
        "the API.",
    "Ver invitados": "View guests",
    "Ver como invitado": "View as guest",
    "Borrar datos de personas": "Delete people data",
    "Frase maestra o token rd1.…": "Master passphrase or rd1.… token",
    "Nombre del dispositivo": "Device name",
    "Carpeta opcional": "Optional folder",
    "nombre, OCR, etiqueta…": "name, OCR, tag…",
    "Frase de backup (mín. 12, no se guarda)":
        "Backup passphrase (min. 12, not stored)",
    "Token de invitado rg1.…": "Guest token rg1.…",
    "Cargando…": "Loading…",
    # Textos dinámicos JS (nodos insertados / confirmaciones)
    "Descargar vídeo": "Download video",
    "Reproducir motion": "Play motion",
    "Cerrar vídeo": "Close video",
    "Foto en movimiento": "Motion photo",
    "Papelera vacía.": "Trash is empty.",
    "Descargar original": "Download original",
    "Descargar": "Download", "Revocar": "Revoke",
    "Renombrar": "Rename", "Copiar": "Copy",
    "Sin dispositivos emparejados.": "No paired devices.",
    "La gestión de dispositivos requiere la frase maestra "
    "(estás usando un token de dispositivo).":
        "Device management requires the master passphrase "
        "(you are using a device token).",
    "Escribe un nombre para el dispositivo.":
        "Enter a name for the device.",
    "Emparejar requiere la frase maestra.":
        "Pairing requires the master passphrase.",
    "Vuelve a preparar/mostrar el paquete para confirmar con su "
    "evidencia.":
        "Prepare/show the package again to confirm with its "
        "evidence.",
    "Backup externo confirmado con evidencia.":
        "External backup confirmed with evidence.",
    "¿Revocar este dispositivo? Su token dejará de funcionar al "
    "instante.":
        "Revoke this device? Its token will stop working "
        "immediately.",
    "Confirmar que ya está copiado fuera":
        "Confirm it is already copied outside",
    "Ya hay un paquete listo sin confirmar":
        "There is already a ready, unconfirmed package",
    "No hay archivos sin backup externo.":
        "No files without an external backup.",
    "Paquete listo": "Package ready",
    "Movidos a la papelera": "Moved to trash",
    "Restaurados": "Restored", "Papelera vaciada": "Trash emptied",
    "¿Restaurar todos los archivos de la papelera?":
        "Restore all files from the trash?",
    "¿Vaciar la papelera DEFINITIVAMENTE?":
        "Empty the trash PERMANENTLY?",
    "Catálogo de servicios": "Service catalogue",
    "Instalar": "Install", "Arrancar": "Start", "Parar": "Stop",
    "Desactivar": "Disable", "Activar": "Enable",
    "Actualizar": "Refresh",
    "Desinstalar (conserva datos)": "Uninstall (keeps data)",
    "residente": "resident", "disponible": "available",
    "instalado": "installed", "desactivado": "disabled",
    "sano": "healthy", "permisos": "permissions",
    "cuota": "quota", "datos": "data",
    "hash verificado": "hash verified",
    "HASH NO VERIFICADO": "HASH NOT VERIFIED",
    "Sin acceso al catálogo: guarda una credencial válida.":
        "No catalogue access: save a valid credential.",
    "Copia externa": "External backup",
    "primera copia aún pendiente (sin forzar; aplazable)":
        "first copy still pending (not forced; can be snoozed)",
    "Integridad": "Integrity", "Salud": "Health",
    "Alertas": "Alerts", "Recomendaciones": "Recommendations",
    "Expansión": "Expansion", "sin ejecutar": "not run yet",
    "sin volúmenes SD/USB detectados": "no SD/USB volumes detected",
    "batería": "battery", "cargando": "charging",
    "no consta": "unknown", "libre": "free",
    "No hay paquete listo: prepara uno en Estado o carga "
    "Fiabilidad.":
        "No ready package: prepare one in Status or load "
        "Reliability.",
    "No hay paquete listo: prepara uno en Estado.":
        "No ready package: prepare one in Status.",
    "No hay paquete listo.": "No ready package.",
    "Descargar .rdbk": "Download .rdbk",
    "Sin resultados": "No results", "Sin archivos.": "No files.",
    "Sin álbumes.": "No albums.", "Álbum vacío.": "Album is empty.",
    "Ver": "View",
    "Sin enlaces. Crea enlaces desde la app (Compartir).":
        "No links. Create links from the app (Share).",
    "¿Revocar este enlace?": "Revoke this link?",
    "Sin invitados. Créalos desde la app.":
        "No guests. Create them from the app.",
    "¿Revocar este invitado?": "Revoke this guest?",
    "Alcance vacío.": "Empty scope.",
    "¿Borrar todos los datos de personas?":
        "Delete all people data?",
    "Sin programar": "Not scheduled",
    "RECORDATORIO: copia pendiente": "REMINDER: backup pending",
    "Activado (opt-in, solo local)": "On (opt-in, local only)",
    "Desactivado por defecto": "Off by default",
    "Personas": "People", "fotos marcadas": "tagged photos",
    "plantillas": "templates",
    "Gestión completa en la app: Ajustes → Experiencia.":
        "Full management in the app: Settings → Experience.",
    "respaldado": "backed up", "en papelera": "in trash",
    "Backup recomendado": "Backup recommended",
    "archivos": "files", "archivo": "file",
    "lógicos": "logical", "físicos": "physical",
    "sin backup externo": "without external backup",
    "libre en disco": "free on disk",
    "creado": "created", "último uso": "last used",
    "revocado": "revoked", "caduca": "expires",
    "descargas": "downloads",
    # Página de instalación (/setup)
    "NestStore · Asistente de instalación":
        "NestStore · Setup assistant",
    "Convierte cualquier móvil antiguo en tu servidor doméstico. "
    "Introduce la frase maestra para ver el diagnóstico de este "
    "servidor y el texto de emparejamiento (el QR no lleva la "
    "frase: una foto del QR no da acceso).":
        "Turn any old phone into your home server. Enter the "
        "master passphrase to see this server's diagnostics and "
        "the pairing text (the QR does not carry the passphrase: "
        "a photo of the QR grants no access).",
    "Frase maestra": "Master passphrase",
    "Ver diagnóstico": "View diagnostics",
    "Sin cargar.": "Not loaded.",
    "Emparejar el móvil nuevo": "Pair the new phone",
    "Carga el diagnóstico primero.": "Load the diagnostics first.",
    "Clúster doméstico": "Home cluster",
    "Para unir ESTE nodo a tu clúster: abre la app en el móvil "
    "nuevo (conectada a tu NestStore actual), Ajustes → Clúster "
    "→ Añadir nodo y escanea este QR. Es de un solo uso y caduca "
    "en 10 minutos: no lo compartas.":
        "To join THIS node to your cluster: open the app on the "
        "new phone (connected to your current NestStore), "
        "Settings → Cluster → Add node and scan this QR. It is "
        "single-use and expires in 10 minutes: do not share it.",
    "QR de unión de nodo": "Node join QR",
    "Familia y permisos": "Family and permissions",
    "Usuarios con espacios personales/familiares, permisos por "
    "carpeta/álbum/servicio e invitaciones QR de un solo uso se "
    "gestionan en la app (Ajustes → Familia). Fuera de casa: VPN "
    "propia (Tailscale/WireGuard), sin abrir el router; no hay "
    "relay público.":
        "Users with personal/family spaces, per-folder/album/"
        "service permissions and single-use QR invitations are "
        "managed in the app (Settings → Family). Away from home: "
        "your own VPN (Tailscale/WireGuard), without opening the "
        "router; there is no public relay.",
    "1. Crear el paquete (en el servidor aún no es copia externa)": "1. Create the package (on the server it is not an external backup yet)",
    "2. Descargarlo verificando tamaño y SHA-256": "2. Download it verifying size and SHA-256",
    "3. Copiarlo fuera de NestStore (disco/PC/nube) y comprobar que se lee allí": "3. Copy it outside NestStore (disk/PC/cloud) and check it reads there",
    "4. Confirmar con la evidencia (tipo + SHA-256 + tamaño): sin evidencia el servidor no confirma": "4. Confirm with the evidence (type + SHA-256 + size): without evidence the server does not confirm",
    "5. (Opcional, recomendado) Ensayar la restauración en temporal y guardar también el SHA-256 del paquete fuera de NestStore": "5. (Optional, recommended) Rehearse restoring in a temporary area and also keep the package SHA-256 outside NestStore",
    "La primera copia no se fuerza: puedes aplazar el recordatorio; hasta confirmarla hay una sola copia real de lo no respaldado.": "The first copy is not forced: you can snooze the reminder; until you confirm it there is only one real copy of unbacked data.",
    "Enchufa el móvil servidor; las comprobaciones pesadas se aplazan solas.": "Plug in the server phone; heavy checks snooze themselves.",
    "Ventila/aleja el móvil de fuentes de calor y revisa que no esté cargando bajo carga.": "Ventilate/move the phone away from heat sources and check it is not charging under load.",
    "Vigila la ventilación del móvil servidor.": "Watch the server phone's ventilation.",
    "Poco espacio libre en el móvil servidor": "Low free space on the server phone",
    "Haz copia externa y libera espacio con la herramienta segura (nada se borra solo).": "Make an external backup and free space with the safe tool (nothing deletes by itself).",
    "Cuota casi llena": "Quota almost full",
    "Copia externa confirmada y después libera espacio o amplía con SD/USB (plan en Fiabilidad).": "Confirmed external backup, then free space or expand with SD/USB (plan in Reliability).",
    "Cuota por encima del 80%": "Quota above 80%",
    "Prepara copia externa; valora expansión SD/USB.": "Prepare an external backup; consider SD/USB expansion.",
    "Copia externa pendiente": "External backup pending",
    "Sigue la guía de Copias (crear → descargar verificado → fuera → confirmar con evidencia) o aplaza el recordatorio.": "Follow the Backups guide (create → verified download → outside → confirm with evidence) or snooze the reminder.",
    "Aún no hay copia externa confirmada. Sin prisa ni obligación: cuando quieras, la guía de Copias lo hace en 4 pasos.": "There is no confirmed external backup yet. No rush or obligation: whenever you want, the Backups guide does it in 4 steps.",
    "La última integridad encontró problemas": "The last integrity check found problems",
    "Revisa el detalle (ausentes/corruptos) y recupera desde la copia externa; no borres nada a ciegas.": "Check the detail (missing/corrupt) and recover from the external backup; do not delete anything blindly.",
    "Comprobación de integridad vencida": "Integrity check overdue",
    "Se ejecutará una muestra acotada al consultar Fiabilidad con batería/temperatura adecuadas, o lánzala manualmente.": "A bounded sample will run when you check Reliability with suitable battery/temperature, or run it manually.",
    "Sin acciones pendientes de fiabilidad.": "No pending reliability actions.",
    "Un nodo basta: migrar = manifiesto sin secretos + paquetes verificados + re-emparejar; el origen no se borra solo.": "One node is enough: migrating = secret-free manifest + verified packages + pairing again; the source is not deleted by itself.",
    "Solo diagnóstico: no se ha borrado ni reparado nada. Un objeto corrupto/ausente se recupera desde la copia externa, no se inventa.": "Diagnosis only: nothing was deleted or repaired. A corrupt/missing object is recovered from the external backup, not invented.",
    "Recordatorio aplazado. La guía sigue en Copias cuando quieras; nada se ha creado ni confirmado.": "Reminder snoozed. The guide remains in Backups whenever you want; nothing was created or confirmed.",
    "La cuota de expansión es solo un plan: no cambia la cuota en caliente ni mueve datos.": "The expansion quota is only a plan: it does not change the quota live or move data.",
    "Ensayo de restauración (temporal)": "Restore rehearsal (temporary)",
    "Migración sin secretos": "Secret-free migration",
    "Plan de expansión (en seco)": "Expansion plan (dry run)",
    "Integridad muestra": "Integrity sample",
    "Recordatorio aplazado": "Reminder snoozed",
    "nunca": "never",
    "Crear el paquete en el servidor":
        "Create the package on the server",
    "1. Crear el paquete en el servidor":
        "1. Create the package on the server",
    "2. Descargarlo y copiarlo fuera (disco, PC o nube)":
        "2. Download it and copy it elsewhere (disk, PC or cloud)",
    "3. Confirmar la copia externa":
        "3. Confirm the external backup",
    "Última copia externa confirmada":
        "Last confirmed external backup",
    "Sin backup externo": "Without external backup",
    "Recuperación": "Recovery",
    "Sistema / System": "System / Sistema",
    # Fiabilidad: pasos/notas conocidos (logs web)
    "1. En el servidor nuevo instala NestStore y deja un directorio de datos vacío.": "1. On the new server install NestStore and leave an empty data directory.",
    "2. Copia TODOS los paquetes confirmados en orden y restaura con tools/restore_backup.py --dest <vacío> (o tools/migrate_import.py para un directorio de datos, sin archivos de identidad ni frase).": "2. Copy ALL confirmed packages in order and restore with tools/restore_backup.py --dest <empty> (or tools/migrate_import.py for a data directory, without identity files or passphrase).",
    "3. Arranca el destino: identidad y frase nuevas; re-empareja cada dispositivo.": "3. Start the destination: new identity and passphrase; pair each device again.",
    "4. Verifica con POST /api/reliability/migration/import/verify pegando este manifiesto: digest y hashes deben coincidir.": "4. Verify with POST /api/reliability/migration/import/verify pasting this manifest: digest and hashes must match.",
    "5. Solo tras verificar, retira el origen. El origen no se borra en ningún paso automático.": "5. Only after verifying, retire the source. The source is not deleted in any automatic step.",
    "1. Haz primero una copia externa confirmada (guía de Copias): la expansión no sustituye al backup.": "1. First make a confirmed external backup (Backups guide): expansion does not replace the backup.",
    "2. Para el servidor y copia el directorio de datos COMPLETO al volumen (sin token.txt/server-id.txt si cambias también de móvil; con ellos si es el mismo servidor y quieres conservar identidad).": "2. Stop the server and copy the COMPLETE data directory to the volume (without token.txt/server-id.txt if you are also changing phone; with them if it is the same server and you want to keep identity).",
    "3. Verifica la copia: manifiesto de migración (digest de objetos) y una integridad completa.": "3. Verify the copy: migration manifest (object digest) and a full integrity check.",
    "4. Comprueba /health, conteo de catálogo y una descarga; solo entonces retira la copia antigua.": "4. Check /health, catalogue count and a download; only then retire the old copy.",
    "6. No retires la SD/USB con el servidor en marcha: sin root no hay expulsión segura desde Termux.": "6. Do not remove the SD/USB with the server running: without root there is no safe eject from Termux.",
    "Plan en seco: no se ha copiado, movido ni borrado nada, y la cuota actual no ha cambiado.": "Dry-run plan: nothing was copied, moved or deleted, and the current quota has not changed.",
    "Ensaya en temporal (no toca datos reales)": "Rehearse in a temporary area (does not touch real data)",
    "Restaura todos los paquetes confirmados en orden con tools/restore_backup.py --verify-only": "Restore all confirmed packages in order with tools/restore_backup.py --verify-only",
    "Arranca un servidor temporal sobre el destino y comprueba health/catálogo antes de usarlo": "Start a temporary server on the destination and check health/catalogue before using it",
    "Con réplicas, apaga un nodo temporal y lee la biblioteca desde el otro": "With replicas, turn off a temporary node and read the library from the other",
    "Repara/rebalancea y verifica réplicas deseadas/presentes en el mapa de nodos": "Repair/rebalance and verify desired/present replicas in the node map",
    "El clúster no sustituye la copia externa": "The cluster does not replace the external backup",
    "Beta con hardware variado y guía para no técnicos antes de publicación abierta.": "Beta with varied hardware and a guide for non-technical users before open publication.",
    "SHA256SUMS junto a cada release local; verifica el SHA-256 antes de instalar.": "SHA256SUMS next to each local release; verify the SHA-256 before installing.",
}

# Plantillas compuestas completas (v1.47.2): espejo de los
# UI_PATTERNS JS de http/web.py. Orden: exacto -> plantillas ->
# segmentos -> fragmentos solo si no queda español (sin mezclar
# «Crear el paquete on the server»).
_UI_COUNT_UNITS = {
    "archivos": "files", "archivo": "file",
    "descargas": "downloads", "días": "days",
    "objetos": "objects", "nodo(s)": "node(s)",
    "usuario(s)": "user(s)", "espacio(s)": "space(s)",
    "dispositivo(s)": "device(s)",
    "dispositivo(s) activo(s)": "active device(s)",
    "fotos": "photos", "foto": "photo", "vídeos": "videos",
    "carpetas": "folders", "álbumes": "albums",
    "paquetes": "packages", "copias": "backups",
    "enlaces": "links", "invitados": "guests",
    "grupos": "groups", "resultados": "results",
    "pendientes": "pending", "fallidos": "failed",
    "horas": "hours", "minutos": "minutes",
}
_UI_PATTERNS = [
    (r"^([\d.,]+) archivos en papelera$", r"\1 files in trash"),
    (r"^([\d.,]+) (" + "|".join(
        re.escape(u) for u in sorted(
            _UI_COUNT_UNITS, key=len, reverse=True)) + r")$",
     lambda m: f"{m.group(1)} {_UI_COUNT_UNITS[m.group(2)]}"),
    (r"^(.+) lógicos$", r"\1 logical"),
    (r"^(.+) físicos solo en papelera$",
     r"\1 physical, trash only"),
    (r"^(.+) físicos liberados \((.*)$",
     r"\1 physical freed (\2"),
    (r"^(.+) físicos$", r"\1 physical"),
    (r"^el más antiguo desde (.+)$", r"oldest since \1"),
    (r"^(.+) sin backup externo$",
     r"\1 without external backup"),
    (r"^libre en disco (.+)$", r"free on disk \1"),
    (r"^creado (.+)$", r"created \1"),
    (r"^último uso (.+)$", r"last used \1"),
    (r"^revocado (.+)$", r"revoked \1"),
    (r"^caduca (.+)$", r"expires \1"),
    (r"^Servidor (.+)$", r"Server \1"),
    (r"^adaptador (.+)$", r"adapter \1"),
    (r"^perfil (.+)$", r"profile \1"),
    (r"^concurrencia (.+)$", r"concurrency \1"),
    (r"^cuota (.+) \(recomendada (.+)\)$",
     r"quota \1 (recommended \2)"),
    (r"^cuota (.+)$", r"quota \1"),
    (r"^permisos: (.+)$", r"permissions: \1"),
    (r"^datos (.+)$", r"data \1"),
    (r"^Programado cada (\d+) días$",
     r"Scheduled every \1 days"),
    (r"^próximo (.+)$", r"next \1"),
    (r"^próxima (.+)$", r"next \1"),
    (r"^sin copia externa: (.+)$",
     r"without external backup: \1"),
    (r"^paquete listo desde hace (\d+) días: descárgalo "
     r"fuera y confirma$",
     r"ready package for \1 days: download it elsewhere "
     r"and confirm"),
    (r"^paquete listo desde hace (\d+) días$",
     r"ready package for \1 days"),
    (r"^última confirmada (.+)$", r"last confirmed \1"),
    (r"^sin respaldar (.+)$", r"unbacked \1"),
    (r"^recordatorio aplazado hasta (.+)$",
     r"reminder snoozed until \1"),
    (r"^batería (.+)$", r"battery \1"),
    (r"^Batería al ([\d.,]+)% sin cargar$",
     r"Battery at \1% not charging"),
    (r"^Temperatura (.+) °C$", r"Temperature \1 °C"),
    (r"^temperatura (.+)$", r"temperature \1"),
    (r"^libre (.+)$", r"free \1"),
    (r"^Cargando vídeo de (.+)…$", r"Loading video from \1…"),
    (r"^Preparando (.+)$", r"Preparing \1"),
    (r"^Error subiendo (.+): (.+)$", r"Error uploading \1: \2"),
    (r"^(.+): ya existía, deduplicado$",
     r"\1: already existed, deduplicated"),
    (r"^(.+): almacenado$", r"\1: stored"),
    (r"^Sin resultados para «(.+)»\.$",
     r"No results for «\1»."),
    (r"^Grupos exactos: (\d+)$", r"Exact groups: \1"),
    (r"^grupos similares: (\d+)\. Compara y decide en la "
     r"app; aquí no se borra nada\.$",
     r"similar groups: \1. Compare and decide in the app; "
     r"nothing is deleted here."),
    (r"^Versión (.+)$", r"Version \1"),
    (r"^compatible: sí$", "compatible: yes"),
    (r"^compatible: revisa avisos$",
     "compatible: check warnings"),
    (r"^Clúster no disponible: (.+)$",
     r"Cluster unavailable: \1"),
    (r"^Familia no disponible: (.+)$",
     r"Family unavailable: \1"),
    (r"^acceso remoto: (.+)$", r"remote access: \1"),
    (r"^Error: (.+)$",
     lambda m: "Error: " + translate_ui_text(m.group(1), "en")),
    (r"^No se confirmó: (.+)$",
     lambda m: "Not confirmed: " +
     translate_ui_text(m.group(1), "en")),
    (r"^¿Desinstalar (.+)\? Sus datos se conservan\.$",
     r"Uninstall \1? Its data is kept."),
    (r"^Confirma solo si el paquete ya está copiado FUERA de "
     r"NestStore \(disco/PC/nube\), se lee allí y su SHA-256 "
     r"es (.+)$",
     r"Confirm only if the package is already copied OUTSIDE "
     r"NestStore (disk/PC/cloud), is readable there and its "
     r"SHA-256 is \1"),
    (r"^¿Mover TODOS los archivos vivos a la papelera\? No "
     r"se borra nada físico y puedes restaurarlos todos "
     r"después\.$",
     "Move ALL live files to the trash? Nothing physical is "
     "deleted and you can restore them all afterwards."),
    (r"^Se purgarán (\d+) archivos \((.+) lógicos\)\.$",
     r"\1 files will be purged (\2 logical)."),
    (r"^Los objetos que ningún archivo vivo referencia se "
     r"borrarán del disco y no se podrán recuperar\. "
     r"Carpetas, backups y dispositivos no se tocan\.$",
     "Objects that no live file references will be deleted "
     "from disk and cannot be recovered. Folders, backups "
     "and devices are not touched."),
    (r"^Migración sin secretos: (.+)$",
     r"Secret-free migration: \1"),
    (r"^(\d+) paquetes en cadena$",
     r"\1 packages in the chain"),
    (r"^4\. Arranca con DRIVE_DATA_DIR=<volumen>/neststore-"
     r"data y DRIVE_QUOTA_BYTES=(\d+)\.$",
     r"4. Start with DRIVE_DATA_DIR=<volume>/neststore-data "
     r"and DRIVE_QUOTA_BYTES=\1."),
    (r"^Última copia externa confirmada: (.+)$",
     lambda m: "Last confirmed external backup: " +
     translate_ui_text(m.group(1), "en")),
    (r"^Sin backup externo: (.+) \(aviso a partir de (.+)\)$",
     r"Without external backup: \1 (warning from \2)"),
    (r"^Sin backup externo: (.+)$",
     r"Without external backup: \1"),
    (r"^(warning|critical|info): (.+)$",
     lambda m: m.group(1) + ": " +
     translate_ui_text(m.group(2), "en")),
]
_UI_FRAGMENTS = [
    ("Personas:", "People:"), ("fotos marcadas:", "tagged photos:"),
    ("plantillas:", "templates:"), ("cargando", "charging"),
    ("sin backup externo", "without external backup"),
    ("en papelera", "in trash"), ("respaldado", "backed up"),
]
_ES_MARKERS = {
    "archivo", "archivos", "carpeta", "carpetas", "foto",
    "fotos", "vídeo", "vídeos", "copia", "copias", "servidor",
    "teléfono", "ajustes", "galería", "sincronización",
    "subida", "descargar", "borrar", "eliminar", "guardar",
    "cancelar", "crear", "nuevo", "nueva", "nombre", "tamaño",
    "fecha", "estado", "usuario", "dispositivo", "enlace",
    "papelera", "álbum", "álbumes", "nota", "notas", "música",
    "documentos", "servicio", "servicios", "externa",
    "paquete", "paquetes", "nunca", "última", "último",
    "activado", "activada", "desactivado", "pendiente",
    "pendientes", "conexión", "pulsa", "toca", "puede",
    "pueden", "todavía", "aún", "seguridad", "pantalla",
    "todos", "todas", "cada", "según", "durante", "además",
    "muy", "poco", "mucho", "nada", "algo", "todo", "toda",
    "porque", "fuera", "dentro", "antes", "después",
    "también", "este", "esta", "esto", "una", "los", "las",
    "del", "con", "para", "por", "sin", "desde", "hasta",
    "cuando", "donde", "hay", "está", "tiene", "falta",
}


def has_spanish_residual(text: str) -> bool:
    """¿Queda español UI reconocible? (tests/informe)."""
    if "¿" in text or "¡" in text:
        return True
    for word in re.findall(r"[^\W\d_]+", text.lower()):
        if word in _ES_MARKERS or (
                any(c in "áéíóúñ" for c in word)
                and word != "español"):
            return True
    return False


def translate_ui_text(text: str, locale: str = DEFAULT_LOCALE) -> str:
    """ES->EN de texto web hardcodeado; identidad en español.

    Orden (v1.47.2): exacto -> plantillas compuestas completas
    -> segmentos « · »/líneas -> fragmentos solo si el resultado
    no conserva español. Nombres de archivo no se tocan.
    """
    if normalize_locale(locale) != "en" or not text.strip():
        return text
    lead = text[:len(text) - len(text.lstrip())]
    trail = text[len(text.rstrip()):]
    core = text.strip()
    if re.fullmatch(r"[^\s/\\]+\.[A-Za-z0-9]{2,5}", core):
        return text
    flat = re.sub(r"\s+", " ", core)
    if flat in WEB_ES_EN:
        return lead + WEB_ES_EN[flat] + trail
    if flat.endswith(":") and flat[:-1] in WEB_ES_EN:
        return lead + WEB_ES_EN[flat[:-1]] + ":" + trail
    if core in WEB_ES_EN:
        return lead + WEB_ES_EN[core] + trail
    for pattern, replacement in _UI_PATTERNS:
        m = re.match(pattern, core, re.S)
        if m:
            out = (replacement(m) if callable(replacement)
                   else m.expand(replacement))
            return lead + out + trail
    for separator in ("\n", " · ", "; "):
        if separator in core:
            parts = [translate_ui_text(p, locale)
                     for p in core.split(separator)]
            if parts != core.split(separator):
                return lead + separator.join(parts) + trail
    out = core
    for es, en in _UI_FRAGMENTS:
        out = re.sub(r"(?<!\w)" + re.escape(es) + r"(?!\w)",
                     en, out)
    if out != core and has_spanish_residual(out):
        return text
    return lead + out + trail

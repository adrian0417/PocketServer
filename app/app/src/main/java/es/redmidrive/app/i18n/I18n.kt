package es.redmidrive.app.i18n

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/**
 * Idiomas ES/EN (v1.37.0, bloque 5 fase 3): un solo catálogo por
 * idioma para app, notificaciones, widget, atajos y errores, sin
 * duplicar lógica. Fallback siempre a español; clave ausente en
 * ambos devuelve la clave (visible en tests, nunca crashea).
 * El selector Sistema/Español/English se persiste en Settings y se
 * aplica en attachBaseContext (locale de recursos) + [current].
 */
enum class LangPref(val storageValue: String) {
    SYSTEM("system"), ES("es"), EN("en");

    companion object {
        fun decode(raw: String?): LangPref =
            entries.firstOrNull { it.storageValue == raw } ?: SYSTEM
    }
}

object I18n {
    const val FALLBACK = "es"
    val LOCALES = listOf("es", "en")

    /** Locale efectivo del proceso (lo fija MainActivity/Settings). */
    @Volatile var current: String = FALLBACK

    fun resolve(pref: LangPref, systemLanguage: String?): String =
        when (pref) {
            LangPref.ES -> "es"
            LangPref.EN -> "en"
            LangPref.SYSTEM ->
                if (systemLanguage?.lowercase()?.startsWith("en") == true)
                    "en" else FALLBACK
        }

    fun normalize(locale: String?): String =
        if (locale?.lowercase()?.startsWith("en") == true) "en"
        else FALLBACK

    fun t(key: String, locale: String = current,
          vararg args: Any?): String {
        val loc = normalize(locale)
        val text = STRINGS[loc]?.get(key)
            ?: STRINGS[FALLBACK]?.get(key) ?: key
        if (args.isEmpty()) return text
        return runCatching {
            String.format(javaLocale(loc), text, *args)
        }.getOrDefault(text)
    }

    fun plural(base: String, count: Long,
               locale: String = current): String = t(
        if (count == 1L) "$base.one" else "$base.other", locale,
        formatNumber(count, locale))

    fun javaLocale(locale: String = current): Locale =
        if (normalize(locale) == "en") Locale("en", "GB")
        else Locale("es", "ES")

    fun formatNumber(value: Long, locale: String = current): String =
        NumberFormat.getIntegerInstance(javaLocale(locale))
            .format(value)

    fun formatDecimal(value: Double,
                      locale: String = current): String =
        NumberFormat.getNumberInstance(javaLocale(locale)).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }.format(value)

    fun formatBytes(bytes: Long, locale: String = current): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${formatNumber(bytes, locale)} B"
        else "${formatDecimal(value, locale)} ${units[unit]}"
    }

    fun formatDate(epochSec: Long, locale: String = current): String =
        if (epochSec <= 0) "—"
        else SimpleDateFormat(
            if (normalize(locale) == "en") "MM/dd/yyyy HH:mm"
            else "dd/MM/yyyy HH:mm", javaLocale(locale))
            .format(Date(epochSec * 1000))

    /** Error localizado por código HTTP/código de servidor. */
    fun errorFor(httpCode: Int, serverCode: String? = null,
                 locale: String = current): String {
        val key = when (serverCode) {
            "insufficient_scope" -> "error.forbidden"
            "rate_limited" -> "error.rate_limited"
            "server_busy" -> "error.server_busy"
            "internal_error" -> "error.internal"
            else -> when (httpCode) {
                0 -> "error.network"
                400, 422 -> "error.invalid"
                401 -> "error.unauthorized"
                403 -> "error.forbidden"
                404 -> "error.not_found"
                409 -> "error.conflict"
                429 -> "error.rate_limited"
                503 -> "error.server_busy"
                in 500..599 -> "error.internal"
                else -> "error.generic"
            }
        }
        return t(key, locale)
    }

    // -- Layout con inglés largo / fuente grande (puro, testeable) --
    /** Ancho estimado de una etiqueta en dp (aprox. 8dp/carácter). */
    fun estimatedLabelWidthDp(label: String, fontScale: Float): Int =
        ceil(label.length * 8f * fontScale.coerceIn(0.85f, 1.6f))
            .toInt() + 24

    /** Apilar acciones en vez de comprimirlas si no caben. */
    fun stackActions(widthDp: Int, fontScale: Float,
                     labels: List<String>): Boolean =
        widthDp < 380 || fontScale >= 1.3f ||
            labels.sumOf { estimatedLabelWidthDp(it, fontScale) } >
                widthDp - 32

    /** Columnas de tarjetas de servicio: 1 con fuente grande. */
    fun serviceColumns(widthDp: Int, fontScale: Float): Int = when {
        fontScale >= 1.3f || widthDp < 520 -> 1
        widthDp >= 840 -> 3
        else -> 2
    }

    fun minTouchDp(fontScale: Float): Int =
        if (fontScale >= 1.3f) 56 else 48

    /** Etiqueta TalkBack completa aunque el texto visible se acorte. */
    fun a11yLabel(label: String, state: String? = null,
                  locale: String = current): String =
        if (state.isNullOrBlank()) label else "$label, $state"

    val STRINGS: Map<String, Map<String, String>> = mapOf(
        "es" to mapOf(
        "nav.home" to "Inicio",
        "nav.gallery" to "NestStore",
        "nav.sync" to "Sincronización",
        "nav.backups" to "Copias",
        "nav.settings" to "Ajustes",
        "nav.search" to "Buscar",
        "home.title" to "Inicio por servicios",
        "home.subtitle" to "Tus servicios domésticos, en este móvil servidor",
        "home.quick_actions" to "Acciones rápidas",
        "home.services" to "Servicios",
        "home.recent" to "Recientes",
        "home.loading" to "Cargando servicios…",
        "home.offline" to "Sin conexión con el servidor: se muestran las acciones locales. Reintenta al volver a la Wi-Fi de casa.",
        "search.global" to "Búsqueda global",
        "search.hint" to "Archivos, servicios, notas, documentos y música",
        "search.placeholder" to "Buscar en todo NestStore…",
        "search.none" to "Sin resultados.",
        "search.group.files" to "Archivos",
        "search.group.services" to "Servicios",
        "search.group.notes" to "Notas",
        "search.group.documents" to "Documentos",
        "search.group.music" to "Música",
        "action.search" to "Buscar",
        "action.upload" to "Subir ahora",
        "action.backups" to "Copias",
        "action.settings" to "Ajustes",
        "action.notes" to "Notas",
        "action.gallery" to "Galería",
        "action.refresh" to "Actualizar",
        "action.cancel" to "Cancelar",
        "action.open" to "Abrir",
        "action.retry" to "Reintentar",
        "service.drive" to "NestStore",
        "service.notas" to "Notas",
        "service.voz" to "Voz",
        "service.asistente" to "Asistente",
        "service.sensores" to "Sensores",
        "language.title" to "Idioma",
        "language.system" to "Sistema",
        "language.help" to "Sistema sigue el idioma del dispositivo; Español/English lo fijan en app, web, notificaciones, atajos y widget.",
        "a11y.title" to "Accesibilidad",
        "a11y.help" to "TalkBack en acciones, fuente grande respetada y contraste reforzado opcional.",
        "a11y.high_contrast" to "Contraste reforzado",
        "a11y.selected" to "activado",
        "a11y.not_selected" to "desactivado",
        "widget.open_sync" to "Abre la app para sincronizar",
        "widget.description" to "Estado local de sincronización de NestStore",
        "shortcut.search" to "Buscar",
        "shortcut.upload" to "Subir ahora",
        "shortcut.backups" to "Copias",
        "shortcut.settings" to "Ajustes",
        "shortcut.home" to "Inicio",
        "notif.channel_sync" to "Sincronización NestStore",
        "notif.channel_alerts" to "Avisos accionables",
        "notif.channel_alerts_desc" to "Sync atascada, poco espacio, copia lista o enlace a punto de expirar. Nada más.",
        "notif.stuck_title" to "Sincronización atascada",
        "notif.stuck_text" to "%1\$d subida(s) pendientes desde hace más de 24 h. Abre Sincronización para reintentar.",
        "notif.space_title" to "Poco espacio en el servidor",
        "notif.space_text" to "Quedan menos de 1 GiB libres en el servidor. Revisa Copias o libera espacio.",
        "notif.backup_title" to "Copia lista para descargar",
        "notif.backup_text" to "Hay un paquete de copia esperando en Copias; hasta que salga de NestStore no es copia externa.",
        "notif.share_title" to "Enlace a punto de expirar",
        "notif.share_text" to "Un enlace compartido expira en menos de 24 h.",
        "error.unauthorized" to "Credencial no válida o ausente. Vuelve a emparejar en Ajustes.",
        "error.forbidden" to "La credencial no tiene el alcance necesario.",
        "error.not_found" to "No encontrado en el servidor.",
        "error.invalid" to "Petición no válida.",
        "error.conflict" to "Conflicto con el estado actual; actualiza y reintenta.",
        "error.rate_limited" to "Demasiados intentos; espera un poco.",
        "error.server_busy" to "Servidor saturado; reintenta en unos segundos.",
        "error.internal" to "Error interno del servidor.",
        "error.network" to "Sin conexión con el servidor en la Wi-Fi de casa.",
        "error.generic" to "Algo ha fallado. Reintenta; si sigue, revisa Ajustes → Diagnóstico.",
        "files.one" to "%1\$s archivo",
        "files.other" to "%1\$s archivos",
        "results.one" to "%1\$s resultado",
        "results.other" to "%1\$s resultados",
        "services.one" to "%1\$s servicio",
        "services.other" to "%1\$s servicios",
        "settings.theme_a11y" to "Tema, accesibilidad y avisos",
        "settings.smart_notif" to "Notificaciones inteligentes",
        "settings.widget_hint" to "Widget «Estado NestStore» y atajos al mantener pulsado el icono usan solo estado local, sin consultar al servidor.",
        "motion.badge" to "Foto en movimiento",
        "motion.play" to "Reproducir movimiento",
        "motion.hold_hint" to "Mantén pulsada la foto para ver el movimiento; suelta para pausar.",
        "motion.detail" to "Foto en movimiento · vídeo %1\$s · %2\$s",
        "motion.filter" to "Fotos en movimiento",
        "motion.save_original" to "Guardar copia del original…",
        "motion.share_original" to "Compartir original con otra app",
        "motion.save_video" to "Guardar vídeo del movimiento…",
        "motion.share_video" to "Compartir vídeo del movimiento",
        "motion.share_title" to "Compartir vídeo de %1\$s",
        "motion.downloading" to "Descargando vídeo del movimiento…",
        "motion.saved" to "Vídeo del movimiento guardado: %1\$s",
        "motion.play_failed" to "No se pudo reproducir el movimiento: %1\$s",
        "motion.share_failed" to "No se pudo compartir el vídeo: %1\$s",
        "viewer.close" to "Cerrar visor",
        "viewer.hint" to "Toca para cerrar · pellizca o doble toque para zoom · desliza para cambiar de foto",
        "viewer.counter" to "%1\$s de %2\$s",
        "motion.save_failed" to "No se pudo guardar el vídeo: %1\$s",
        "common.loading" to "Cargando…",
        "common.working" to "Trabajando…",
        "section.load_error" to "No se pudo cargar: %1\$s Pulsa «Actualizar» para reintentar.",
        "platform.server" to "Servidor %1\$s",
        "platform.profile" to "Perfil %1\$s (%2\$s)",
        "platform.profile_plain" to "Perfil %1\$s",
        "platform.profile.low" to "ligero",
        "platform.profile.balanced" to "equilibrado",
        "platform.profile.high" to "potente",
        "platform.profile.auto" to "automático",
        "platform.profile.other" to "adaptado a tu servidor",
        "platform.source.auto" to "elegido automáticamente",
        "platform.source.manual" to "elegido por ti",
        "platform.concurrency" to "Peticiones a la vez: %1\$s · subidas en paralelo: %2\$s · %3\$s",
        "platform.idle_stop" to "se apaga tras %1\$s min sin uso",
        "platform.idle_never" to "no se apaga solo",
        "platform.budget" to "Memoria orientativa: Drive %1\$s · cada servicio %2\$s",
        "platform.quota" to "Cuota: %1\$s (recomendada para este servidor: %2\$s)",
        "platform.no_catalog" to "Este servidor aún no ofrece el catálogo de servicios. Actualiza el servidor para verlo.",
        "platform.services_title" to "Servicios que se encienden solo cuando los usas:",
        "platform.isolation" to "Cada servicio guarda sus datos por separado y solo se puede usar desde tu Wi-Fi.",
        "service.state.resident" to "siempre activo",
        "service.state.available" to "disponible para instalar",
        "service.state.installed_off" to "instalado y desactivado",
        "service.state.installed_on" to "instalado y en marcha",
        "service.state.installed_stopped" to "instalado y parado",
        "service.healthy" to "funciona bien",
        "service.on_demand" to "se enciende al usarlo",
        "service.memory" to "memoria orientativa %1\$s",
        "service.concurrency" to "hasta %1\$s a la vez",
        "service.version" to "versión %1\$s",
        "service.permissions" to "Puede: %1\$s",
        "service.perm.data_own" to "guardar sus propios datos",
        "service.perm.audio_play" to "sonar en el altavoz del servidor",
        "service.perm.other" to "usar funciones del servidor",
        "service.space" to "Espacio usado: %1\$s de %2\$s",
        "service.checked" to "comprobado",
        "service.unchecked" to "sin comprobar: actualízalo antes de usarlo",
        "service.last_problem" to "Tuvo un problema la última vez; prueba a encenderlo de nuevo.",
        "service.desc.drive" to "Tus fotos y archivos en casa.",
        "service.desc.notas" to "Notas de texto guardadas en tu servidor.",
        "service.desc.voz" to "Lee texto en voz alta en el altavoz del servidor.",
        "service.desc.asistente" to "Ayudante local que responde sin salir de casa.",
        "service.desc.sensores" to "Batería, temperatura y espacio del móvil servidor.",
        "service.action.install" to "Instalar %1\$s",
        "service.action.start" to "Encender %1\$s",
        "service.action.stop" to "Apagar %1\$s",
        "service.action.open" to "Abrir %1\$s",
        "service.action.enable" to "Activar %1\$s",
        "service.action.disable" to "Desactivar %1\$s",
        "service.action.update" to "Actualizar %1\$s",
        "service.action.uninstall" to "Desinstalar %1\$s (conserva sus datos)",
        "platform.intro" to "Perfil del servidor y servicios ligeros que se encienden solo cuando los usas, se apagan sin uso y solo funcionan en tu Wi-Fi.",
        "service.info" to "Información de %1\$s",
        "service.toggle.start" to "Arrancar",
        "service.toggle.stop" to "Cerrar",
        "service.toggle.install" to "Instalar",
        "service.toggle.starting" to "Arrancando…",
        "service.toggle.stopping" to "Cerrando…",
        "service.toggle.installing" to "Instalando…",
        "service.management" to "Gestión",
        "upload.title" to "Subida",
        "upload.preparing" to "Preparando subida…",
        "upload.waiting" to "Subida en espera",
        "upload.uploading" to "Subiendo a NestStore",
        "upload.paused" to "Subida pausada",
        "upload.error" to "Subida terminada con errores",
        "upload.done" to "Subida terminada",
        "upload.files" to "%1\$s de %2\$s archivo(s)",
        "upload.failed" to "%1\$s con error",
        "upload.bytes" to "%1\$s de %2\$s",
        "upload.current_many" to "Actuales: %1\$s archivos (%2\$s de %3\$s en curso)",
        "upload.current_many_plain" to "Actuales: %1\$s archivos",
        "upload.current" to "Actual: %1\$s (%2\$s de %3\$s)",
        "upload.current_plain" to "Actual: %1\$s",
        "upload.eta" to "quedan ~%1\$s",
        "upload.remaining_batch" to "después de esta tanda quedan %1\$s",
        "upload.retry_hint" to "Pulsa para revisar y reintentar en Sincronización",
        "upload.parallel" to "Subiendo %1\$s archivos en paralelo…",
        "dates.summary" to "Fechas originales: %1\$s actualizados, %2\$s ya correctos, %3\$s no encontrados en el servidor",
        "diag.server" to "Servidor %1\$s",
        "diag.catalog" to "%1\$s archivos · %2\$s en la papelera · %3\$s carpetas · %4\$s álbumes",
        "diag.requests" to "Desde que se encendió: %1\$s peticiones, %2\$s errores, %3\$s enviados",
        "diag.slowest" to "Operaciones más lentas: %1\$s de media",
        "diag.over_one" to "1 operación tarda más de lo deseado.",
        "diag.over_other" to "%1\$s operaciones tardan más de lo deseado.",
        "diag.derivatives" to "Miniaturas en cola: %1\$s · hechas: %2\$s · media %3\$s ms",
        "diag.derivatives_dropped" to " · descartadas por saturación: %1\$s",
        "diag.uploads" to "Subidas en curso: %1\$s",
        "diag.space" to "Espacio del servidor: %1\$s libres de %2\$s · cuota de Drive %3\$s",
        "diag.catalog_size" to "Catálogo: %1\$s",
        "diag.battery" to "Batería del servidor: %1\$s%%",
        "diag.battery_charging" to "Batería del servidor: %1\$s%% (cargando)",
        "diag.battery_unknown" to "Batería del servidor: no se puede leer en este móvil",
        "diag.analysis" to "Análisis en casa: similares %1\$s · texto en imágenes %2\$s · etiquetas %3\$s",
        "diag.thumbs" to "Miniaturas: %1\$s desde memoria, %2\$s desde disco, %3\$s desde el servidor",
        "diag.throughput" to "Ritmo: %1\$s peticiones por minuto · errores %2\$s%%",
        "rel.first_pending" to "Primera copia externa aún pendiente, sin forzar: puedes aplazar el recordatorio. ",
        "rel.confirmed" to "Copia externa confirmada (%1\$s paquetes). ",
        "rel.unbacked" to "Sin copia externa: %1\$s. ",
        "rel.snoozed" to "Recordatorio aplazado. ",
        "rel.integrity_none" to "Integridad sin ejecutar todavía. ",
        "rel.integrity_last" to "Última comprobación de integridad (%1\$s): %2\$s, %3\$s objetos revisados. ",
        "rel.mode.sample" to "muestra",
        "rel.mode.full" to "completa",
        "rel.mode.other" to "comprobación",
        "rel.status.ok" to "sin problemas",
        "rel.status.problems" to "con problemas",
        "rel.status.running" to "en curso",
        "rel.status.other" to "terminada",
        "rel.integrity_due" to "Toca comprobar la integridad: se hará una muestra acotada cuando la batería y la temperatura lo permitan. ",
        "rel.battery" to "Batería: %1\$s%%. ",
        "rel.battery_unknown" to "Batería: no consta. ",
        "rel.temp" to "Temperatura: %1\$s °C. ",
        "rel.temp_unknown" to "Temperatura: no consta. ",
        "rel.free" to "Libre en el servidor: %1\$s. ",
        "rel.alerts" to "Avisos: %1\$s. ",
        "rel.level.warning" to "atención",
        "rel.level.error" to "importante",
        "rel.level.info" to "información",
        "rel.publication" to " Publicación: nada se ha subido fuera de casa; licencia %1\$s.",
        "rel.volumes_none" to " Sin tarjetas ni discos de expansión detectados.",
        "rel.volumes" to " Expansión detectada: %1\$s.",
        "rel.volume_free" to "%1\$s (libre %2\$s)",
        "rel.integrity_result" to "Comprobación de integridad (%1\$s): %2\$s. Revisados %3\$s de %4\$s objetos · faltan %5\$s · dañados %6\$s · catálogo %7\$s. Solo es un diagnóstico: no se ha borrado ni reparado nada.",
        "rel.catalog_ok" to "en buen estado",
        "rel.catalog_bad" to "con problemas",
        "rel.rehearsal" to "Ensayo de restauración (temporal, tus datos intactos): %1\$s · %2\$s archivos · %3\$s objetos comprobados · se crearían %4\$s.",
        "rel.verified_yes" to "comprobación correcta",
        "rel.verified_no" to "la comprobación no ha salido bien",
        "places.disabled" to "Lugares desactivado. Ubicaciones guardadas: %1\$s.",
        "places.empty" to "Activado, aún sin zonas. Pulsa «Buscar GPS en mis fotos».",
        "places.zone" to "Zona %1\$s · %2\$s fotos",
        "places.open_zone" to "Abrir zona %1\$s en mapas",
        "places.note" to "Sin mapa en línea: abre una zona en tu app de mapas solo si tú lo decides.",
        "places.scanned" to "Revisadas %1\$s fotos, %2\$s con GPS, %3\$s sin GPS.",
        "selective.none" to "Sin carpetas ni álbumes fijados.",
        "selective.folder" to "Carpeta: %1\$s",
        "selective.album" to "Álbum: %1\$s",
        "selective.folder_unknown" to "Carpeta fijada",
        "selective.album_unknown" to "Álbum fijado",
        "selective.quota" to "cuota %1\$s",
        "selective.summary" to "Archivos en el plan sin conexión: %1\$s · fuera por cuota: %2\$s.",
        "guests.none" to "Sin invitados.",
        "guests.summary" to "%1\$s invitado(s) creado(s). Toca «Revocar un invitado…» para quitar el acceso.",
        "guests.revoked" to "revocado",
        "guests.token_title" to "Código de invitado",
        "guests.token_msg" to "Visible una sola vez. Compártelo solo con esa persona y solo servirá dentro de tu Wi-Fi:\n\n%1\$s",
        "schedule.on" to "Programado cada %1\$s días. ",
        "schedule.off" to "Sin programar. ",
        "schedule.unbacked" to "Sin copia externa: %1\$s archivos. ",
        "schedule.ready" to "Paquete listo desde hace %1\$s días: descárgalo fuera de NestStore y confirma; en el NestStore no es copia externa.",
        "devices.profile" to "Este dispositivo: %1\$s · destino: %2\$s",
        "devices.filters" to "filtros %1\$s, %2\$s carpeta(s), %3\$s",
        "devices.mode.all" to "todo",
        "devices.mode.only_selected" to "solo lo elegido",
        "devices.mode.except_selected" to "todo menos lo elegido",
        "devices.mode.other" to "personalizados",
        "devices.categories" to "tipos: %1\$s",
        "devices.no_categories" to "sin tipos concretos",
        "devices.auto_on" to "subida automática activada",
        "devices.auto_off" to "subida automática pausada",
        "devices.no_destination" to "sin álbum destino",
        "devices.published" to "Perfil publicado para este dispositivo. Los filtros locales no han cambiado; esto solo los hace visibles.",
        "backup.dryrun" to "Simulación de restauración: %1\$s · %2\$s archivos · ya presentes %3\$s · se crearían %4\$s. Tus datos reales están intactos.",
        "backup.encrypted_done" to "Cifrado y comprobado en el servidor: %1\$s. Ahora descárgalo fuera con el botón siguiente.",
        "backup.downloaded" to "Paquete cifrado descargado y comprobado (%1\$s). Guárdalo fuera de NestStore junto con tu frase (sin ella es irrecuperable) y confirma la copia en Copias.",
        "backup.open" to "Abrir Copias",
        "backup.entry_desc" to "Crear, descargar y confirmar la segunda copia fuera de NestStore se hace en un solo sitio: Copias.",
        "rel.migration" to "Migración: %1\$s objetos · %2\$s paquete(s) en la cadena. Sin secretos: la identidad y la frase se crean en el servidor nuevo y se vuelve a emparejar. El origen no se borra en ningún paso automático.",
        "rel.expansion_plan" to "Plan en seco, no mueve datos. Cuota actual: %1\$s. Cuando conectes la tarjeta o el disco, vuelve aquí para seguir los pasos.",
        "rel.snooze_done" to "Recordatorio de copia aplazado 14 días.",
        "notes.title" to "Notas",
        "notes.loading" to "Cargando notas…",
        "notes.reading" to "Leyendo notas del servidor…",
        "notes.empty" to "Sin notas todavía. Escribe la primera abajo.",
        "notes.count" to "%1\$s nota(s)",
        "notes.error" to "No se pudieron leer las notas. %1\$s",
        "notes.write_first" to "Escribe algo primero.",
        "notes.saving" to "Guardando nota…",
        "notes.save" to "Guardar nota",
        "notes.refresh" to "Actualizar notas",
        "notes.edit" to "Editar",
        "notes.delete" to "Borrar",
        "notes.edit_title" to "Editar nota",
        "notes.delete_title" to "Borrar nota",
        "notes.delete_msg" to "Se borrará esta nota del servidor. No se puede deshacer.",
        "notes.deleted" to "Nota borrada.",
        "notes.updated" to "Nota guardada.",
        "notes.created" to "Creada el %1\$s",
        "notes.edited" to "Editada el %1\$s",
        "notes.no_date" to "Sin fecha",
        "notes.hint" to "Escribe una nota…",
        "notes.desc" to "Notas de texto en tu servidor doméstico, bajo demanda y solo en tu Wi-Fi. Se guardan en el móvil servidor, no en la nube.",
        "notes.no_service" to "el servidor no ofrece el servicio Notas",
        "notes.edit_failed" to "No se pudo guardar la edición. %1\$s",
        "notes.delete_failed" to "No se pudo borrar la nota. %1\$s",
        "notes.too_long" to "La nota es demasiado larga para el servidor. Acórtala un poco; tu texto se conserva aquí.",
        "notes.limit" to "Has llegado al límite de notas del servidor. Borra alguna antes de crear otra.",
        "relsync.method.last_url" to "última dirección conocida",
        "relsync.method.mdns" to "mDNS",
        "relsync.method.broadcast" to "broadcast LAN",
        "relsync.method.scan" to "escaneo LAN",
        "relsync.method.unknown" to "método desconocido",
        "relsync.url.unknown" to "URL desconocida",
        "relsync.trigger.manual" to "manual",
        "relsync.trigger.manual_queue" to "cola manual",
        "relsync.trigger.periodic" to "periódica 6 h",
        "relsync.trigger.media_change" to "foto/vídeo nuevo detectado",
        "relsync.trigger.boot" to "arranque del teléfono",
        "relsync.trigger.unknown" to "origen desconocido",
        "relsync.blocker.auto" to "subida automática pausada en Ajustes",
        "relsync.blocker.credential" to "dispositivo sin emparejar",
        "relsync.blocker.permission" to "sin permiso de fotos",
        "relsync.blocker.network" to "sin red no medida (Wi-Fi de casa no detectada)",
        "relsync.blocker.battery" to "batería baja sin cargar",
        "relsync.blocker.optimization" to "optimización de batería activa para la app",
        "relsync.work.enqueued" to "en cola",
        "relsync.work.running" to "ejecutándose",
        "relsync.work.blocked" to "bloqueado por dependencias",
        "relsync.work.succeeded" to "completado",
        "relsync.work.failed" to "falló",
        "relsync.work.cancelled" to "cancelado",
        "relsync.next.soon" to "próximo intento: en cuanto Android lo permita",
        "relsync.next.minutes" to "próximo intento aprox.: en %1\$s min",
        "relsync.next.at" to "próximo intento aprox.: %1\$s",
        "relsync.discovery.found" to "Último descubrimiento %1\$s: encontrado por %2\$s en %3\$s en %4\$s s",
        "relsync.discovery.not_found" to "Último descubrimiento %1\$s: no encontrado en %2\$s s",
        "relsync.discovery.test" to " (prueba sin última URL)",
        "relsync.attempt" to "%1\$s: %2\$s (%3\$s, %4\$s fallos, %5\$s s)",
        "relsync.candidate.one" to "1 candidato",
        "relsync.candidate.other" to "%1\$s candidatos",
        "crash.none" to "Sin fallos registrados en esta instalación.",
        "crash.unreadable" to "No se pudo leer el registro de fallos.",
        "crash.date" to "Fecha",
        "crash.where" to "Dónde",
        "motion.mismatch" to "El vídeo descargado no coincide con el tamaño declarado por el servidor; se ha descartado."
        ),
        "en" to mapOf(
        "nav.home" to "Home",
        "nav.gallery" to "NestStore",
        "nav.sync" to "Sync",
        "nav.backups" to "Backups",
        "nav.settings" to "Settings",
        "nav.search" to "Search",
        "home.title" to "Home by services",
        "home.subtitle" to "Your home services, on this server phone",
        "home.quick_actions" to "Quick actions",
        "home.services" to "Services",
        "home.recent" to "Recent",
        "home.loading" to "Loading services…",
        "home.offline" to "No server connection: local actions are shown. Retry when back on your home Wi-Fi.",
        "search.global" to "Global search",
        "search.hint" to "Files, services, notes, documents and music",
        "search.placeholder" to "Search everything in NestStore…",
        "search.none" to "No results.",
        "search.group.files" to "Files",
        "search.group.services" to "Services",
        "search.group.notes" to "Notes",
        "search.group.documents" to "Documents",
        "search.group.music" to "Music",
        "action.search" to "Search",
        "action.upload" to "Upload now",
        "action.backups" to "Backups",
        "action.settings" to "Settings",
        "action.notes" to "Notes",
        "action.gallery" to "Gallery",
        "action.refresh" to "Refresh",
        "action.cancel" to "Cancel",
        "action.open" to "Open",
        "action.retry" to "Retry",
        "service.drive" to "NestStore",
        "service.notas" to "Notes",
        "service.voz" to "Voice",
        "service.asistente" to "Assistant",
        "service.sensores" to "Sensors",
        "language.title" to "Language",
        "language.system" to "System",
        "language.help" to "System follows the device language; Español/English pin it in the app, web, notifications, shortcuts and widget.",
        "a11y.title" to "Accessibility",
        "a11y.help" to "TalkBack on actions, large fonts respected and optional high contrast.",
        "a11y.high_contrast" to "High contrast",
        "a11y.selected" to "on",
        "a11y.not_selected" to "off",
        "widget.open_sync" to "Open the app to sync",
        "widget.description" to "NestStore local sync status",
        "shortcut.search" to "Search",
        "shortcut.upload" to "Upload now",
        "shortcut.backups" to "Backups",
        "shortcut.settings" to "Settings",
        "shortcut.home" to "Home",
        "notif.channel_sync" to "NestStore sync",
        "notif.channel_alerts" to "Actionable alerts",
        "notif.channel_alerts_desc" to "Stuck sync, low space, backup ready or a link about to expire. Nothing else.",
        "notif.stuck_title" to "Sync is stuck",
        "notif.stuck_text" to "%1\$d pending upload(s) for over 24 h. Open Sync to retry.",
        "notif.space_title" to "Low server space",
        "notif.space_text" to "Less than 1 GiB free on the server. Check Backups or free up space.",
        "notif.backup_title" to "Backup ready to download",
        "notif.backup_text" to "A backup package is waiting in Backups; until it leaves NestStore it is not an external backup.",
        "notif.share_title" to "Link about to expire",
        "notif.share_text" to "A shared link expires in under 24 h.",
        "error.unauthorized" to "Missing or invalid credential. Pair again in Settings.",
        "error.forbidden" to "The credential lacks the required scope.",
        "error.not_found" to "Not found on the server.",
        "error.invalid" to "Invalid request.",
        "error.conflict" to "Conflict with the current state; refresh and retry.",
        "error.rate_limited" to "Too many attempts; wait a moment.",
        "error.server_busy" to "Server busy; retry in a few seconds.",
        "error.internal" to "Internal server error.",
        "error.network" to "No connection to the server on your home Wi-Fi.",
        "error.generic" to "Something failed. Retry; if it persists, check Settings → Diagnostics.",
        "files.one" to "%1\$s file",
        "files.other" to "%1\$s files",
        "results.one" to "%1\$s result",
        "results.other" to "%1\$s results",
        "services.one" to "%1\$s service",
        "services.other" to "%1\$s services",
        "settings.theme_a11y" to "Theme, accessibility and alerts",
        "settings.smart_notif" to "Smart notifications",
        "settings.widget_hint" to "The NestStore status widget and long-press shortcuts use local state only, without querying the server.",
        "motion.badge" to "Motion photo",
        "motion.play" to "Play motion",
        "motion.hold_hint" to "Press and hold the photo to see the motion; release to pause.",
        "motion.detail" to "Motion photo · video %1\$s · %2\$s",
        "motion.filter" to "Motion photos",
        "motion.save_original" to "Save a copy of the original…",
        "motion.share_original" to "Share original with another app",
        "motion.save_video" to "Save motion video…",
        "motion.share_video" to "Share motion video",
        "motion.share_title" to "Share video from %1\$s",
        "motion.downloading" to "Downloading motion video…",
        "motion.saved" to "Motion video saved: %1\$s",
        "motion.play_failed" to "Could not play the motion: %1\$s",
        "motion.share_failed" to "Could not share the video: %1\$s",
        "viewer.close" to "Close viewer",
        "viewer.hint" to "Tap to close · pinch or double-tap to zoom · swipe to change photo",
        "viewer.counter" to "%1\$s of %2\$s",
        "motion.save_failed" to "Could not save the video: %1\$s",
        "common.loading" to "Loading…",
        "common.working" to "Working…",
        "section.load_error" to "Could not load: %1\$s Tap “Refresh” to try again.",
        "platform.server" to "Server %1\$s",
        "platform.profile" to "Profile %1\$s (%2\$s)",
        "platform.profile_plain" to "Profile %1\$s",
        "platform.profile.low" to "light",
        "platform.profile.balanced" to "balanced",
        "platform.profile.high" to "powerful",
        "platform.profile.auto" to "automatic",
        "platform.profile.other" to "adapted to your server",
        "platform.source.auto" to "chosen automatically",
        "platform.source.manual" to "chosen by you",
        "platform.concurrency" to "Requests at once: %1\$s · parallel uploads: %2\$s · %3\$s",
        "platform.idle_stop" to "turns off after %1\$s min unused",
        "platform.idle_never" to "does not turn off on its own",
        "platform.budget" to "Indicative memory: Drive %1\$s · each service %2\$s",
        "platform.quota" to "Quota: %1\$s (recommended for this server: %2\$s)",
        "platform.no_catalog" to "This server does not offer the service catalogue yet. Update the server to see it.",
        "platform.services_title" to "Services that only turn on when you use them:",
        "platform.isolation" to "Each service keeps its data separate and can only be used from your Wi-Fi.",
        "service.state.resident" to "always on",
        "service.state.available" to "available to install",
        "service.state.installed_off" to "installed and disabled",
        "service.state.installed_on" to "installed and running",
        "service.state.installed_stopped" to "installed and stopped",
        "service.healthy" to "working well",
        "service.on_demand" to "turns on when used",
        "service.memory" to "indicative memory %1\$s",
        "service.concurrency" to "up to %1\$s at once",
        "service.version" to "version %1\$s",
        "service.permissions" to "Can: %1\$s",
        "service.perm.data_own" to "store its own data",
        "service.perm.audio_play" to "play sound on the server speaker",
        "service.perm.other" to "use server features",
        "service.space" to "Space used: %1\$s of %2\$s",
        "service.checked" to "checked",
        "service.unchecked" to "not checked: update it before using it",
        "service.last_problem" to "It had a problem last time; try turning it on again.",
        "service.desc.drive" to "Your photos and files at home.",
        "service.desc.notas" to "Text notes stored on your server.",
        "service.desc.voz" to "Reads text aloud on the server speaker.",
        "service.desc.asistente" to "Local helper that answers without leaving home.",
        "service.desc.sensores" to "Battery, temperature and space of the server phone.",
        "service.action.install" to "Install %1\$s",
        "service.action.start" to "Turn on %1\$s",
        "service.action.stop" to "Turn off %1\$s",
        "service.action.open" to "Open %1\$s",
        "service.action.enable" to "Enable %1\$s",
        "service.action.disable" to "Disable %1\$s",
        "service.action.update" to "Update %1\$s",
        "service.action.uninstall" to "Uninstall %1\$s (keeps its data)",
        "platform.intro" to "Server profile and lightweight services that only turn on when you use them, turn off when idle and only work on your Wi-Fi.",
        "service.info" to "%1\$s information",
        "service.toggle.start" to "Start",
        "service.toggle.stop" to "Stop",
        "service.toggle.install" to "Install",
        "service.toggle.starting" to "Starting…",
        "service.toggle.stopping" to "Stopping…",
        "service.toggle.installing" to "Installing…",
        "service.management" to "Management",
        "upload.title" to "Upload",
        "upload.preparing" to "Preparing upload…",
        "upload.waiting" to "Upload waiting",
        "upload.uploading" to "Uploading to NestStore",
        "upload.paused" to "Upload paused",
        "upload.error" to "Upload finished with errors",
        "upload.done" to "Upload finished",
        "upload.files" to "%1\$s of %2\$s file(s)",
        "upload.failed" to "%1\$s with errors",
        "upload.bytes" to "%1\$s of %2\$s",
        "upload.current_many" to "Current: %1\$s files (%2\$s of %3\$s in progress)",
        "upload.current_many_plain" to "Current: %1\$s files",
        "upload.current" to "Current: %1\$s (%2\$s of %3\$s)",
        "upload.current_plain" to "Current: %1\$s",
        "upload.eta" to "~%1\$s left",
        "upload.remaining_batch" to "%1\$s left after this batch",
        "upload.retry_hint" to "Tap to review and retry in Sync",
        "upload.parallel" to "Uploading %1\$s files in parallel…",
        "dates.summary" to "Original dates: %1\$s updated, %2\$s already correct, %3\$s not found on the server",
        "diag.server" to "Server %1\$s",
        "diag.catalog" to "%1\$s files · %2\$s in the trash · %3\$s folders · %4\$s albums",
        "diag.requests" to "Since it turned on: %1\$s requests, %2\$s errors, %3\$s sent",
        "diag.slowest" to "Slowest operations: %1\$s on average",
        "diag.over_one" to "1 operation takes longer than it should.",
        "diag.over_other" to "%1\$s operations take longer than they should.",
        "diag.derivatives" to "Thumbnails queued: %1\$s · done: %2\$s · average %3\$s ms",
        "diag.derivatives_dropped" to " · dropped when saturated: %1\$s",
        "diag.uploads" to "Uploads in progress: %1\$s",
        "diag.space" to "Server space: %1\$s free of %2\$s · Drive quota %3\$s",
        "diag.catalog_size" to "Catalogue: %1\$s",
        "diag.battery" to "Server battery: %1\$s%%",
        "diag.battery_charging" to "Server battery: %1\$s%% (charging)",
        "diag.battery_unknown" to "Server battery: cannot be read on this phone",
        "diag.analysis" to "Analysis at home: similar %1\$s · text in images %2\$s · labels %3\$s",
        "diag.thumbs" to "Thumbnails: %1\$s from memory, %2\$s from disk, %3\$s from the server",
        "diag.throughput" to "Rate: %1\$s requests per minute · errors %2\$s%%",
        "rel.first_pending" to "First external backup still pending, not forced: you can snooze the reminder. ",
        "rel.confirmed" to "External backup confirmed (%1\$s packages). ",
        "rel.unbacked" to "Without an external backup: %1\$s. ",
        "rel.snoozed" to "Reminder snoozed. ",
        "rel.integrity_none" to "Integrity has not run yet. ",
        "rel.integrity_last" to "Last integrity check (%1\$s): %2\$s, %3\$s objects checked. ",
        "rel.mode.sample" to "sample",
        "rel.mode.full" to "full",
        "rel.mode.other" to "check",
        "rel.status.ok" to "no problems",
        "rel.status.problems" to "with problems",
        "rel.status.running" to "in progress",
        "rel.status.other" to "finished",
        "rel.integrity_due" to "An integrity check is due: a bounded sample will run when battery and temperature allow. ",
        "rel.battery" to "Battery: %1\$s%%. ",
        "rel.battery_unknown" to "Battery: not available. ",
        "rel.temp" to "Temperature: %1\$s °C. ",
        "rel.temp_unknown" to "Temperature: not available. ",
        "rel.free" to "Free on the server: %1\$s. ",
        "rel.alerts" to "Alerts: %1\$s. ",
        "rel.level.warning" to "attention",
        "rel.level.error" to "important",
        "rel.level.info" to "information",
        "rel.publication" to " Publication: nothing has been uploaded outside home; licence %1\$s.",
        "rel.volumes_none" to " No expansion cards or drives detected.",
        "rel.volumes" to " Expansion detected: %1\$s.",
        "rel.volume_free" to "%1\$s (free %2\$s)",
        "rel.integrity_result" to "Integrity check (%1\$s): %2\$s. Checked %3\$s of %4\$s objects · missing %5\$s · damaged %6\$s · catalogue %7\$s. This is only a diagnostic: nothing has been deleted or repaired.",
        "rel.catalog_ok" to "in good shape",
        "rel.catalog_bad" to "with problems",
        "rel.rehearsal" to "Restore rehearsal (temporary, your data untouched): %1\$s · %2\$s files · %3\$s objects checked · %4\$s would be created.",
        "rel.verified_yes" to "check passed",
        "rel.verified_no" to "the check did not pass",
        "places.disabled" to "Places is off. Stored locations: %1\$s.",
        "places.empty" to "On, no areas yet. Tap “Search my photos for GPS”.",
        "places.zone" to "Area %1\$s · %2\$s photos",
        "places.open_zone" to "Open area %1\$s in maps",
        "places.note" to "No online map: open an area in your maps app only if you decide to.",
        "places.scanned" to "Checked %1\$s photos, %2\$s with GPS, %3\$s without GPS.",
        "selective.none" to "No folders or albums pinned.",
        "selective.folder" to "Folder: %1\$s",
        "selective.album" to "Album: %1\$s",
        "selective.folder_unknown" to "Pinned folder",
        "selective.album_unknown" to "Pinned album",
        "selective.quota" to "quota %1\$s",
        "selective.summary" to "Files in the offline plan: %1\$s · left out by quota: %2\$s.",
        "guests.none" to "No guests.",
        "guests.summary" to "%1\$s guest(s) created. Tap “Revoke a guest…” to remove access.",
        "guests.revoked" to "revoked",
        "guests.token_title" to "Guest code",
        "guests.token_msg" to "Shown only once. Share it only with that person; it only works inside your Wi-Fi:\n\n%1\$s",
        "schedule.on" to "Scheduled every %1\$s days. ",
        "schedule.off" to "Not scheduled. ",
        "schedule.unbacked" to "Without an external backup: %1\$s files. ",
        "schedule.ready" to "Package ready for %1\$s days: download it outside NestStore and confirm; on NestStore it is not an external backup.",
        "devices.profile" to "This device: %1\$s · destination: %2\$s",
        "devices.filters" to "filters %1\$s, %2\$s folder(s), %3\$s",
        "devices.mode.all" to "everything",
        "devices.mode.only_selected" to "only what you chose",
        "devices.mode.except_selected" to "everything except what you chose",
        "devices.mode.other" to "custom",
        "devices.categories" to "types: %1\$s",
        "devices.no_categories" to "no specific types",
        "devices.auto_on" to "automatic upload on",
        "devices.auto_off" to "automatic upload paused",
        "devices.no_destination" to "no destination album",
        "devices.published" to "Profile published for this device. Your local filters have not changed; this only makes them visible.",
        "backup.dryrun" to "Restore simulation: %1\$s · %2\$s files · already present %3\$s · %4\$s would be created. Your real data is untouched.",
        "backup.encrypted_done" to "Encrypted and checked on the server: %1\$s. Now download it outside with the next button.",
        "backup.downloaded" to "Encrypted package downloaded and checked (%1\$s). Keep it outside NestStore together with your passphrase (without it, it cannot be recovered) and confirm the backup in Backups.",
        "backup.open" to "Open Backups",
        "backup.entry_desc" to "Creating, downloading and confirming the second copy outside NestStore happens in one place: Backups.",
        "rel.migration" to "Migration: %1\$s objects · %2\$s package(s) in the chain. No secrets: identity and passphrase are created on the new server and you pair again. The source is never deleted by an automatic step.",
        "rel.expansion_plan" to "Dry-run plan, it moves no data. Current quota: %1\$s. When you connect the card or drive, come back here to follow the steps.",
        "rel.snooze_done" to "Backup reminder snoozed for 14 days.",
        "notes.title" to "Notes",
        "notes.loading" to "Loading notes…",
        "notes.reading" to "Reading notes from the server…",
        "notes.empty" to "No notes yet. Write the first one below.",
        "notes.count" to "%1\$s note(s)",
        "notes.error" to "Notes could not be read. %1\$s",
        "notes.write_first" to "Write something first.",
        "notes.saving" to "Saving note…",
        "notes.save" to "Save note",
        "notes.refresh" to "Refresh notes",
        "notes.edit" to "Edit",
        "notes.delete" to "Delete",
        "notes.edit_title" to "Edit note",
        "notes.delete_title" to "Delete note",
        "notes.delete_msg" to "This note will be deleted from the server. This cannot be undone.",
        "notes.deleted" to "Note deleted.",
        "notes.updated" to "Note saved.",
        "notes.created" to "Created on %1\$s",
        "notes.edited" to "Edited on %1\$s",
        "notes.no_date" to "No date",
        "notes.hint" to "Write a note…",
        "notes.desc" to "Text notes on your home server, on demand and only on your Wi-Fi. They are stored on the server phone, not in the cloud.",
        "notes.no_service" to "the server does not offer the Notes service",
        "notes.edit_failed" to "The edit could not be saved. %1\$s",
        "notes.delete_failed" to "The note could not be deleted. %1\$s",
        "notes.too_long" to "The note is too long for the server. Shorten it a little; your text is kept here.",
        "notes.limit" to "You have reached the server note limit. Delete one before creating another.",
        "relsync.method.last_url" to "last known address",
        "relsync.method.mdns" to "mDNS",
        "relsync.method.broadcast" to "LAN broadcast",
        "relsync.method.scan" to "LAN scan",
        "relsync.method.unknown" to "unknown method",
        "relsync.url.unknown" to "unknown URL",
        "relsync.trigger.manual" to "manual",
        "relsync.trigger.manual_queue" to "manual queue",
        "relsync.trigger.periodic" to "periodic 6 h",
        "relsync.trigger.media_change" to "new photo/video detected",
        "relsync.trigger.boot" to "phone boot",
        "relsync.trigger.unknown" to "unknown origin",
        "relsync.blocker.auto" to "automatic upload paused in Settings",
        "relsync.blocker.credential" to "device not paired",
        "relsync.blocker.permission" to "no photo permission",
        "relsync.blocker.network" to "no unmetered network (home Wi-Fi not detected)",
        "relsync.blocker.battery" to "low battery, not charging",
        "relsync.blocker.optimization" to "battery optimisation active for the app",
        "relsync.work.enqueued" to "queued",
        "relsync.work.running" to "running",
        "relsync.work.blocked" to "blocked by dependencies",
        "relsync.work.succeeded" to "completed",
        "relsync.work.failed" to "failed",
        "relsync.work.cancelled" to "cancelled",
        "relsync.next.soon" to "next attempt: as soon as Android allows",
        "relsync.next.minutes" to "next attempt approx.: in %1\$s min",
        "relsync.next.at" to "next attempt approx.: %1\$s",
        "relsync.discovery.found" to "Last discovery %1\$s: found by %2\$s at %3\$s in %4\$s s",
        "relsync.discovery.not_found" to "Last discovery %1\$s: not found in %2\$s s",
        "relsync.discovery.test" to " (test without last URL)",
        "relsync.attempt" to "%1\$s: %2\$s (%3\$s, %4\$s failures, %5\$s s)",
        "relsync.candidate.one" to "1 candidate",
        "relsync.candidate.other" to "%1\$s candidates",
        "crash.none" to "No crashes recorded in this installation.",
        "crash.unreadable" to "Could not read the crash log.",
        "crash.date" to "Date",
        "crash.where" to "Where",
        "motion.mismatch" to "The downloaded video does not match the size declared by the server; it was discarded."
        )
    )

    // ==== Capa central ES->EN para texto UI hardcodeado (v1.47) ====
    //
    // Gran parte de la UI (ajustes, galería, diálogos, inicio) crea
    // vistas con literales en español en vez de claves de STRINGS:
    // por eso English salía mezclado. En vez de tocar cada pantalla,
    // UiKit traduce al crear cada vista (label/botón/chip/input/
    // switch/nav) y UiKit.translateTree cubre árboles ya creados
    // (scaffolds de Ajustes, diálogos). Aquí vive solo la lógica
    // pura. Orden estricto (v1.47.2, sin traducción parcial):
    //   1. diccionario exacto
    //   2. plantillas compuestas completas con placeholders {}
    //      (UI_TEMPLATES, generadas del inventario de literales ES
    //      del código: frases con números/tamaños/fechas/nombres)
    //   3. patrones dinámicos anclados (conteos, etiquetas…)
    //   4. segmentos (« · », líneas, frases) traducidos enteros
    //   5. fragmentos distintivos SOLO si el resultado no conserva
    //      marcadores de español; si no, se devuelve el original
    //      entero antes que mezclar («Crear el paquete on the
    //      server» era el fallo de la captura de Copias).
    //
    // Protección de datos del usuario: en español es identidad;
    // nombres con extensión de archivo, rutas, URLs y correos nunca
    // se traducen; las capturas de plantilla que parecen número,
    // tamaño, fecha, hash o archivo se preservan tal cual. Un
    // nombre de usuario que coincida palabra por palabra con una
    // etiqueta UI («Favoritos») sí se traduciría si pasa por un
    // helper: límite conocido y documentado.

    private val FILE_NAME = Regex(
        """(?i)^[^\s/\\]+\.(jpe?g|png|gif|webp|heic|heif|mp4|mov|mkv|avi|mp3|m4a|wav|flac|ogg|pdf|zip|tar|gz|txt|md|docx?|xlsx?|pptx?|apk|json|csv)$""")
    private val URL_OR_PATH = Regex(
        """(?i)^(https?://|neststore://)\S+$|^/\S+$|^[a-z]:\\\S*$|^\S+@\S+\.\S+$""")
    private val WHITESPACE = Regex("\\s+")
    private val QUOTED_NAME = Regex("«[^»]*»")
    private val FILE_IN_TEXT = Regex(
        """(?i)[^\s/\\]+\.(jpe?g|png|gif|webp|heic|heif|mp4|mov|mkv|avi|mp3|m4a|wav|flac|ogg|pdf|zip|tar|gz|txt|md|docx?|xlsx?|pptx?|apk|json|csv)""")
    private val SENTENCE_SPLIT = Regex("(?<=[.!?]) ")

    // v1.47.3 (crashes/ANR v1.47.2): la traducción compuesta es
    // recursiva y cara (10-90 ms/texto medidos en JVM; en el realme
    // más) y se invoca en el hilo principal al crear cada vista,
    // en translateTree y en cada snapshot de la barra de subida.
    // Caché LRU acotada: los textos UI se repiten (pantallas,
    // barra, diálogos) y la segunda vez cuestan ~0. La clave es el
    // texto completo; solo se cachea la ruta inglesa.
    private const val TRANSLATE_CACHE_MAX = 512
    private const val TRANSLATE_MAX_DEPTH = 6
    private const val TRANSLATE_MAX_LENGTH = 1500
    private const val TRANSLATE_NODE_BUDGET = 250
    // Presupuesto de nodos por llamada raíz (v1.47.4): textos con
    // separadores mixtos o patrones anidados («Error: Error: …»)
    // explotaban combinatoriamente (medido: crashlog de 14 líneas
    // 5-10 s, «Error:»×10 2,9 s en JVM). Agotado el presupuesto se
    // devuelve el original de ese nodo: nunca mezcla ni ANR.
    private val nodeBudget = ThreadLocal.withInitial { intArrayOf(0) }
    private val translateCache = object :
        LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, String>?
        ): Boolean = size > TRANSLATE_CACHE_MAX
    }

    /** ¿Parece dato del usuario (archivo/ruta/URL/correo)? */
    fun looksLikeUserData(text: String): Boolean {
        val trimmed = text.trim()
        return FILE_NAME.matches(trimmed) ||
            URL_OR_PATH.matches(trimmed)
    }

    /**
     * Traduce texto UI en español a inglés; en español (o con texto
     * ya inglés/desconocido) devuelve el original intacto. Seguro
     * para aplicar dos veces (idempotente con la salida EN).
     */
    fun translateUiText(text: String,
                        locale: String = current): String {
        if (normalize(locale) != "en" || text.isBlank()) return text
        if (text.length > TRANSLATE_MAX_LENGTH) {
            // Solo exacto: un texto muy largo (crashlog, nota) no
            // debe pasar por la recursión compuesta.
            return UI_ES_EN[text.trim()] ?: text
        }
        nodeBudget.get()[0] = TRANSLATE_NODE_BUDGET
        synchronized(translateCache) {
            translateCache[text]?.let { return it }
        }
        if (looksLikeUserData(text)) return text
        val lead = text.takeWhile { it == ' ' || it == '\t' }
        val trail = text.takeLastWhile { it == ' ' || it == '\t' }
        val core = text.trim()
        val result = lead + translateCore(core, 0) + trail
        synchronized(translateCache) { translateCache[text] = result }
        return result
    }

    // Diccionario con espacios normalizados: «A.\n\nB» casa con
    // la clave «A.\nB» del inventario.
    private val flatDictionary: Map<String, String> by lazy {
        UI_ES_EN.entries.associate {
            it.key.replace(WHITESPACE, " ") to it.value
        }
    }

    private fun translateCore(core: String, depth: Int = 0): String {
        UI_ES_EN[core]?.let { return it }
        val budget = nodeBudget.get()
        if (budget[0] <= 0) return core
        budget[0]--
        // Memo de subfrases: los intentos por separador/frase
        // repiten las mismas partes; sin esto el coste es
        // combinatorio en textos compuestos (v1.47.3).
        synchronized(translateCache) {
            translateCache[core]?.let { return it }
        }
        val result = translateCoreUncached(core, depth)
        if (depth <= 2) {
            synchronized(translateCache) {
                translateCache[core] = result
            }
        }
        return result
    }

    private fun translateCoreUncached(
        core: String, depth: Int): String {
        // Normalizado: saltos de línea/espacios de concatenaciones.
        val flat = core.replace(WHITESPACE, " ")
        if (flat != core) {
            UI_ES_EN[flat]?.let { return it }
            flatDictionary[flat]?.let { return it }
        }
        // Plantillas compuestas completas antes que patrones,
        // segmentos y fragmentos: una frase dinámica se traduce
        // entera o no se toca. Si una plantilla/patrón deja
        // español fuera de «nombres», se sigue probando
        // (segmentos) antes que devolver texto mezclado.
        var fallback: String? = null
        translateTemplate(core, depth)?.let {
            if (!residualOutsideQuotes(it)) return it
            fallback = it
        }
        if (flat != core) translateTemplate(flat, depth)?.let {
            if (!residualOutsideQuotes(it)) return it
            if (fallback == null) fallback = it
        }
        for ((pattern, replacement) in UI_PATTERNS) {
            if (!patternMayMatch(pattern.pattern, core)) continue
            val match = pattern.matchEntire(core) ?: continue
            val result = replacement(match)
            if (!residualOutsideQuotes(result)) return result
            if (fallback == null) fallback = result
        }
        // Segmentos compuestos: «A · B», líneas, «A; B», «A — B» y
        // frases seguidas («A. B.» de concatenaciones append).
        if (depth >= TRANSLATE_MAX_DEPTH) {
            val fragmentedDeep = applyFragments(core)
            return if (fragmentedDeep != core) fragmentedDeep
                else fallback ?: core
        }
        for (separator in listOf("\n", " · ", " — ", "; ", ", ")) {
            if (separator !in core) continue
            val parts = core.split(separator)
            if (parts.size < 2) continue
            val translated = parts.map { part ->
                if (part.isBlank() || looksLikeUserData(part)) part
                else translateCore(part.trim(), depth + 1)
                    .let { if (part.startsWith(" ")) " $it" else it }
            }
            if (translated != parts) {
                val joined = applyFragments(
                    translated.joinToString(separator))
                if (!residualOutsideQuotes(joined) ||
                    fallback == null) return joined
            }
        }
        val sentences = core.split(SENTENCE_SPLIT)
        if (sentences.size > 1) {
            val translated = sentences.map { translateCore(it, depth + 1) }
            if (translated != sentences) {
                val joined = applyFragments(
                    translated.joinToString(" "))
                if (!residualOutsideQuotes(joined) ||
                    fallback == null) return joined
            }
        }
        val fragmented = applyFragments(core)
        return if (fragmented != core) fragmented
            else fallback ?: core
    }

    // -- Plantillas compuestas con placeholders {} / {n} --
    // La plantilla ES se ancla entera (regex escapada, captura
    // perezosa por placeholder); la EN reordena con {n} si hace
    // falta. Índice por primera palabra para no probar ~mil
    // regex por texto; las que empiezan por placeholder/símbolo
    // van al cubo "" y se prueban siempre. Dentro de cada cubo,
    // primero la de más texto literal (más específica).

    private class CompiledTemplate(
        val regex: Regex, val en: String, val literalLength: Int,
        /** Literal más largo: si no está en el texto, no casa. */
        val needle: String)

    private val PLACEHOLDER = Regex("""\{(\d*)\}""")
    private val FIRST_WORD = Regex("""[\p{L}]+""")

    // Plantillas sin placeholder = exactas (frases compuestas
    // fijas de Copias/barra que viven junto a las dinámicas).
    private val exactTemplates: Map<String, String> by lazy {
        val exact = UI_TEMPLATES
            .filter { !PLACEHOLDER.containsMatchIn(it.first) }
        exact.toMap() + exact.associate {
            it.first.replace(WHITESPACE, " ") to it.second
        }
    }

    private fun buildTemplateIndex(flatten: Boolean):
            Map<String, List<CompiledTemplate>> {
        val buckets = mutableMapOf<String,
            MutableList<CompiledTemplate>>()
        for ((rawEs, en) in UI_TEMPLATES) {
            val es = if (flatten)
                rawEs.replace(WHITESPACE, " ") else rawEs
            val parts = PLACEHOLDER.split(es)
            if (parts.size < 2) continue
            val pattern = parts.joinToString("(.+?)") {
                Regex.escape(it)
            }
            val first = FIRST_WORD.find(es)?.value?.lowercase()
            // Solo se indexa por palabra si la plantilla empieza
            // por ella; «{}»/⚠/•/números van al cubo general
            // (la primera palabra del texto sería el nombre).
            val key = if (es.trimStart().firstOrNull()
                    ?.isLetter() == true) first ?: "" else ""
            buckets.getOrPut(key) { mutableListOf() } +=
                CompiledTemplate(
                    Regex(pattern, RegexOption.DOT_MATCHES_ALL),
                    en, parts.sumOf { it.length },
                    parts.maxByOrNull { it.trim().length }
                        ?.trim().orEmpty())
        }
        return buckets.mapValues { (_, list) ->
            list.sortedByDescending { it.literalLength }
        }
    }

    private val templateIndex by lazy { buildTemplateIndex(false) }
    // Con espacios/saltos normalizados: «A.\n\nB» de concatenación
    // casa con la plantilla «A.\nB» del inventario.
    private val templateIndexFlat by lazy {
        buildTemplateIndex(true)
    }

    // Candidatas fusionadas y ordenadas por primera palabra,
    // cacheadas: antes se concatenaban y ordenaban ~90 plantillas
    // en cada llamada (v1.47.3).
    private val templateCandidatesCache =
        mutableMapOf<String, List<CompiledTemplate>>()

    private fun templateCandidates(
        first: String?): List<CompiledTemplate> =
        synchronized(templateCandidatesCache) {
            templateCandidatesCache.getOrPut(first ?: "") {
                (templateIndex[first].orEmpty() +
                    templateIndex[""].orEmpty() +
                    templateIndexFlat[first].orEmpty() +
                    templateIndexFlat[""].orEmpty())
                    .sortedByDescending { it.literalLength }
            }
        }

    private fun translateTemplate(core: String, depth: Int = 0): String? {
        exactTemplates[core]?.let { return it }
        val flat = core.replace(WHITESPACE, " ")
        if (flat != core) exactTemplates[flat]?.let { return it }
        val first = FIRST_WORD.find(core)?.value?.lowercase()
        val candidates = templateCandidates(first)
        for (template in candidates) {
            // Prefiltro barato: el literal más largo de la plantilla
            // debe aparecer en el texto (o en su forma aplanada);
            // sin él, la regex con (.+?) ni se intenta. Y si la
            // forma aplanada es la misma, no se prueba dos veces.
            if (template.needle.isNotEmpty() &&
                template.needle !in core &&
                template.needle !in flat) continue
            val match = template.regex.matchEntire(core)
                ?: (if (flat != core)
                    template.regex.matchEntire(flat) else null)
                ?: continue
            val captures = match.groupValues.drop(1)
                .map { processCapture(it, core, depth) }
            var sequential = 0
            return PLACEHOLDER.replace(template.en) { m ->
                val index = m.groupValues[1].toIntOrNull()
                    ?.minus(1) ?: sequential++
                captures.getOrElse(index) { m.value }
            }
        }
        return null
    }

    /** Captura de plantilla: datos intactos; texto UI, recursivo. */
    private fun processCapture(capture: String,
                               whole: String,
                               depth: Int = 0): String {
        val trimmed = capture.trim()
        if (trimmed.isEmpty() || trimmed.length >= whole.length ||
            looksLikeUserData(trimmed) ||
            DATA_CAPTURE.matches(trimmed)) return capture
        // Sufijo de segmento capturado por {} final (« · 3
        // físicos»): traducir tras el separador, no mezclar.
        val separator = listOf("· ", "— ", "; ", ", ", "\n")
            .firstOrNull { trimmed.startsWith(it) }
        if (separator != null) {
            val rest = trimmed.removePrefix(separator).trim()
            if (rest.isNotEmpty()) {
                val lead = capture.takeWhile { it == ' ' }
                return lead + separator + translateCore(rest, depth + 1)
            }
        }
        val lead = capture.takeWhile { it == ' ' }
        val trail = capture.takeLastWhile { it == ' ' }
        return lead + translateCore(trimmed, depth + 1) + trail
    }

    /** Residual ES ignorando «nombres» y archivos (datos). */
    private fun residualOutsideQuotes(text: String): Boolean {
        val withoutNames = text
            .replace(QUOTED_NAME, "«»")
            .replace(FILE_IN_TEXT, "file")
        return hasSpanishResidual(withoutNames)
    }

    // Número/tamaño/fecha/hora/hash/versión/porcentaje: no tocar.
    private val DATA_CAPTURE = Regex(
        """(?i)[\d.,]+ ?(B|KB|MB|GB|TB|KiB|MiB|GiB|TiB|%|s|min|h|ms)?""" +
        """|\d{1,2}/\d{1,2}/\d{2,4}( \d{1,2}:\d{2}(:\d{2})?)?""" +
        """|\d{1,2}:\d{2}(:\d{2})?|[0-9a-f]{8,}…?""" +
        """|v?\d+(\.\d+)+([-.+][\w.]+)?|[\d.,]+ ?/ ?[\d.,]+""" +
        """|https?://\S+|neststore://\S+""")

    // Marcadores inequívocos de español UI (no son inglés válido):
    // si tras los fragmentos queda alguno, no hubo traducción
    // completa y se devuelve el original sin mezclar.
    private val ES_MARKERS = setOf(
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
        "pendientes", "conexión", "pulsa", "toca", "quieres",
        "puede", "pueden", "todavía", "aún", "seguridad",
        "espacio", "liberable", "escanear", "fiabilidad",
        "integridad", "sensores", "descubrimiento", "volumen",
        "descarga", "subidas", "seleccionados", "protegido",
        "protegidos", "recientes",
        "pantalla", "botón", "todos", "todas", "cada", "según",
        "durante", "además", "muy", "poco", "mucho", "nada",
        "algo", "todo", "toda", "porque", "fuera", "dentro",
        "antes", "después", "también", "este", "esta", "esto",
        "una", "los", "las", "del", "con", "para", "por", "sin",
        "desde", "hasta", "cuando", "donde", "quien", "hay",
        "está", "están", "tiene", "tienen", "hace", "falta",
        "de", "en", "se", "al", "ya", "la", "el", "tu", "su",
        "lo", "le", "mi", "mis", "sus", "es", "qué", "cómo",
        "cuándo", "dónde", "cuál", "cuáles", "quién", "pero",
        "como", "más", "menos", "buscar", "salir", "volver",
        "pedir", "físicos", "lógicos", "caracteres", "fallos",
        "miniatura", "miniaturas", "favoritos", "cola")

    /** ¿Queda español UI reconocible en [text]? (tests/informe) */
    fun hasSpanishResidual(text: String): Boolean {
        if ('¿' in text || '¡' in text) return true
        return FIRST_WORD.findAll(text.lowercase())
            .any { it.value in ES_MARKERS ||
                (it.value.any { c -> c in "áéíóúñ" } &&
                    it.value != "español") }
    }

    // Fragmentos con regex precompilada una sola vez (v1.47.3:
    // antes se compilaban 53 regex en cada llamada).
    private val fragmentRegexes: List<Triple<String, String, Regex>>
        by lazy {
            UI_FRAGMENTS.map { (es, en) ->
                Triple(es, en, Regex(
                    "(?<![\\p{L}])" + Regex.escape(es) +
                        "(?![\\p{L}])"))
            }
        }

    private fun applyFragments(text: String): String {
        var result = text
        for ((es, en, regex) in fragmentRegexes) {
            // Límite de palabra: «ya existía» no debe comerse la
            // «n» de «ya existían» ni «activado» un sufijo.
            if (es !in result) continue
            result = regex.replace(result, en)
        }
        // Sin traducción parcial: si queda español, original.
        return if (result != text && hasSpanishResidual(result))
            text else result
    }

    /** Tamaño del diccionario exacto (cobertura, tests/informe). */
    val uiDictionarySize: Int get() = UI_ES_EN.size

    /** Nº de plantillas compuestas con placeholders. */
    val uiTemplateCount: Int get() = UI_TEMPLATES.size

    /** Claves ES del diccionario exacto (test de inventario). */
    val uiDictionaryKeys: Set<String> get() = UI_ES_EN.keys

    /** Plantillas ES->EN (test de inventario). */
    val uiTemplates: List<Pair<String, String>>
        get() = UI_TEMPLATES

    /**
     * Prefiltro barato de patrones (v1.47.3): la mayoría empieza
     * por literal, dígito o grupo de alternativas literales; si el
     * texto no puede casar, no se intenta la regex. Sin esto, cada
     * nivel de recursión probaba los 39 patrones enteros.
     */
    private val patternPrefixCache = mutableMapOf<String, String?>()

    private fun patternMayMatch(pattern: String, core: String): Boolean {
        if (core.isEmpty()) return false
        // Grupo inicial de alternativas literales: (A|B|C) resto
        if (pattern.startsWith("(") && !pattern.startsWith("(.") &&
            !pattern.startsWith("([\\d")) {
            val close = pattern.indexOf(')')
            if (close > 1) {
                val alternatives = pattern.substring(1, close)
                    .split('|')
                if (alternatives.all { alt ->
                        alt.isNotEmpty() && alt.none {
                            it in "\\[]{}()*+?.^$"
                        }
                    }) {
                    return alternatives.any { core.startsWith(it) }
                }
            }
            return true
        }
        if (pattern.startsWith("([\\d")) {
            return core.first().isDigit()
        }
        if (pattern.startsWith("(.+)")) {
            val suffix = pattern.removePrefix("(.+)")
                .replace("\\(", "(").replace("\\)", ")")
                .replace("\\?", "?").trim()
            return suffix.isEmpty() || suffix in core
        }
        // Prefijo literal hasta el primer grupo/clase.
        val prefix = synchronized(patternPrefixCache) {
            patternPrefixCache.getOrPut(pattern) {
                val raw = pattern.takeWhile { it != '(' && it != '[' }
                raw.replace("\\(", "(").replace("\\)", ")")
                    .replace("\\?", "?").replace("\\.", ".")
                    .ifEmpty { null }
            }
        }
        return prefix == null || core.startsWith(prefix)
    }

    /**
     * Precalienta índices perezosos fuera del hilo principal
     * (v1.47.3): compilar ~1.000 regex de plantillas y construir
     * el diccionario aplanado en el primer texto compuesto
     * bloqueaba el arranque en English. Seguro en cualquier hilo.
     */
    fun warmUp() {
        runCatching {
            flatDictionary.size
            exactTemplates.size
            templateIndex.size
            templateIndexFlat.size
            fragmentRegexes.size
            translateUiText(
                "Sin backup externo: 1 GB (aviso a partir de 2 GB)",
                "en")
        }
    }

    /** Patrones dinámicos anclados: capturas = datos intactos. */
    private val UI_PATTERNS: List<Pair<Regex, (MatchResult) -> String>> =
        listOf(
            // -- Barra de subida / detalle de progreso (compuesto) --
            Regex("""Progreso de subida: (.+)""") to
                { m: MatchResult ->
                    "Upload progress: " +
                        translateCore(m.groupValues[1])
                },
            Regex("""([\d.,]+) de ([\d.,]+) archivo\(s\)(.*)""") to
                { m: MatchResult ->
                    "${m.groupValues[1]} of ${m.groupValues[2]} " +
                        "file(s)" + translateCore(
                            m.groupValues[3].trim())
                            .let { if (it.isEmpty()) "" else " $it" }
                },
            Regex("""([\d.,]+) con error""") to
                { m: MatchResult -> "${m.groupValues[1]} with errors" },
            Regex("""Actual: (.+)""") to
                { m: MatchResult ->
                    "Current: " + processCapture(
                        m.groupValues[1], m.value)
                },
            Regex("""Actuales: ([\d.,]+) archivos(.*)""") to
                { m: MatchResult ->
                    "Current: ${m.groupValues[1]} files" +
                        translateCore(m.groupValues[2].trim())
                            .let { if (it.isEmpty()) "" else " $it" }
                },
            Regex("""\((.+) de (.+) en curso\)""") to
                { m: MatchResult ->
                    "(${m.groupValues[1]} of ${m.groupValues[2]} " +
                        "in progress)"
                },
            Regex("""quedan ~(.+)""") to
                { m: MatchResult -> "~${m.groupValues[1]} left" },
            Regex("""quedan ([\d.,]+)(.*)""") to
                { m: MatchResult ->
                    "${m.groupValues[1]}" +
                        translateCore(m.groupValues[2].trim())
                            .let { if (it.isEmpty()) "" else " $it" } +
                        " left"
                },
            Regex("""después de esta tanda quedan ([\d.,]+)""") to
                { m: MatchResult ->
                    "${m.groupValues[1]} left after this batch"
                },
            Regex("""Pulsa para abrir (.+)\.""") to
                { m: MatchResult ->
                    "Tap to open " +
                        translateCore(m.groupValues[1]) + "."
                },
            // Conteos con (s) y unidades compuestas frecuentes.
            Regex("""([\d.,]+) (archivo\(s\)|carpeta\(s\)|foto\(s\)|vídeo\(s\)|álbum\(es\)|dispositivo\(s\)|nodo\(s\)|usuario\(s\)|espacio\(s\)|pendiente\(s\)|seleccionado\(s\)|elegido\(s\)|visible\(s\)|grupo\(s\)|copia\(s\)|enlace\(s\)|invitado\(s\)|formato\(s\)|resultado\(s\)|elemento\(s\))""") to
                { m: MatchResult ->
                    val unit = mapOf(
                        "archivo(s)" to "file(s)",
                        "carpeta(s)" to "folder(s)",
                        "foto(s)" to "photo(s)",
                        "vídeo(s)" to "video(s)",
                        "álbum(es)" to "album(s)",
                        "dispositivo(s)" to "device(s)",
                        "nodo(s)" to "node(s)",
                        "usuario(s)" to "user(s)",
                        "espacio(s)" to "space(s)",
                        "pendiente(s)" to "pending",
                        "seleccionado(s)" to "selected",
                        "elegido(s)" to "chosen",
                        "visible(s)" to "visible",
                        "grupo(s)" to "group(s)",
                        "copia(s)" to "backup(s)",
                        "enlace(s)" to "link(s)",
                        "invitado(s)" to "guest(s)",
                        "formato(s)" to "format(s)",
                        "resultado(s)" to "result(s)",
                        "elemento(s)" to "item(s)")
                    "${m.groupValues[1]} ${unit[m.groupValues[2]]}"
                },
            Regex("""([\d.,]+) (subcarpetas|filas|tandas|ejecuciones|descargas|días|horas|minutos|segundos|semanas|meses|años|grupos|duplicados|similares|marcadas|marcados|seleccionados|seleccionadas|elegidos|elegidas|visibles|permitidos|omitidos|subidos|hechos|redundantes|válidas|válidos|nuevos|nuevas|antiguos|antiguas|recientes|favoritos|destacados|compartidos|ocultos|vacíos|vacías|libres|ocupados|usados|físicos|lógicos)""") to
                { m: MatchResult ->
                    val unit = mapOf(
                        "subcarpetas" to "subfolders",
                        "filas" to "rows", "tandas" to "batches",
                        "ejecuciones" to "runs",
                        "descargas" to "downloads", "días" to "days",
                        "horas" to "hours", "minutos" to "minutes",
                        "segundos" to "seconds",
                        "semanas" to "weeks", "meses" to "months",
                        "años" to "years", "grupos" to "groups",
                        "duplicados" to "duplicates",
                        "similares" to "similar",
                        "marcadas" to "tagged",
                        "marcados" to "tagged",
                        "seleccionados" to "selected",
                        "seleccionadas" to "selected",
                        "elegidos" to "chosen",
                        "elegidas" to "chosen",
                        "visibles" to "visible",
                        "permitidos" to "allowed",
                        "omitidos" to "skipped",
                        "subidos" to "uploaded", "hechos" to "done",
                        "redundantes" to "redundant",
                        "válidas" to "valid", "válidos" to "valid",
                        "nuevos" to "new", "nuevas" to "new",
                        "antiguos" to "old", "antiguas" to "old",
                        "recientes" to "recent",
                        "favoritos" to "favourites",
                        "destacados" to "starred",
                        "compartidos" to "shared",
                        "ocultos" to "hidden", "vacíos" to "empty",
                        "vacías" to "empty", "libres" to "free",
                        "ocupados" to "used", "usados" to "used",
                        "físicos" to "physical",
                        "lógicos" to "logical")
                    "${m.groupValues[1]} ${unit[m.groupValues[2]]}"
                },
            // Tamaño + cualificador: «1,5 GB físicos», «3 GB libres».
            Regex("""([\d.,]+ ?(?:B|KB|MB|GB|TB|KiB|MiB|GiB|TiB)) (físicos|físico|lógicos|lógico|libres|libre|usados|ocupados|sin backup externo|en papelera|respaldados)""") to
                { m: MatchResult ->
                    val qual = mapOf(
                        "físicos" to "physical",
                        "físico" to "physical",
                        "lógicos" to "logical",
                        "lógico" to "logical", "libres" to "free",
                        "libre" to "free", "usados" to "used",
                        "ocupados" to "used",
                        "sin backup externo" to
                            "without external backup",
                        "en papelera" to "in trash",
                        "respaldados" to "backed up")
                    "${m.groupValues[1]} ${qual[m.groupValues[2]]}"
                },
            Regex("""([\d.,]+) en cola""") to
                { m: MatchResult -> "${m.groupValues[1]} queued" },
            Regex("""([\d.,]+) ejecutándose""") to
                { m: MatchResult -> "${m.groupValues[1]} running" },
            Regex("""([\d.,]+) en papelera""") to
                { m: MatchResult -> "${m.groupValues[1]} in trash" },
            // Pasos numerados de Copias y marcador «estás aquí».
            Regex("""› (.+)  ← estás aquí""") to
                { m: MatchResult ->
                    "› " + translateCore(m.groupValues[1]) +
                        "  ← you are here"
                },
            Regex("""(.+) ← estás aquí""") to
                { m: MatchResult ->
                    translateCore(m.groupValues[1]) +
                        " ← you are here"
                },
            // Conteos: «12 archivos», «1 archivo», «3 álbumes»…
            Regex("""([\d.,]+) (archivo|archivos|foto|fotos|vídeo|vídeos|carpeta|carpetas|álbum|álbumes|resultado|resultados|elemento|elementos|evento|eventos|dispositivo|dispositivos|nodo|nodos|servicio|servicios|nota|notas|etiqueta|etiquetas|grupo|grupos|objeto|objetos|paquete|paquetes|copia|copias|enlace|enlaces|invitado|invitados|persona|personas|usuario|usuarios|espacio|espacios|formato|formatos|fallido|fallidos|pendiente|pendientes)""") to
                { m: MatchResult ->
                    val unit = mapOf(
                        "archivo" to "file", "archivos" to "files",
                        "foto" to "photo", "fotos" to "photos",
                        "vídeo" to "video", "vídeos" to "videos",
                        "carpeta" to "folder", "carpetas" to "folders",
                        "álbum" to "album", "álbumes" to "albums",
                        "resultado" to "result",
                        "resultados" to "results",
                        "elemento" to "item", "elementos" to "items",
                        "evento" to "event", "eventos" to "events",
                        "dispositivo" to "device",
                        "dispositivos" to "devices",
                        "nodo" to "node", "nodos" to "nodes",
                        "servicio" to "service",
                        "servicios" to "services",
                        "nota" to "note", "notas" to "notes",
                        "etiqueta" to "tag", "etiquetas" to "tags",
                        "grupo" to "group", "grupos" to "groups",
                        "objeto" to "object", "objetos" to "objects",
                        "paquete" to "package",
                        "paquetes" to "packages",
                        "copia" to "backup", "copias" to "backups",
                        "enlace" to "link", "enlaces" to "links",
                        "invitado" to "guest",
                        "invitados" to "guests",
                        "persona" to "person", "personas" to "people",
                        "usuario" to "user", "usuarios" to "users",
                        "espacio" to "space", "espacios" to "spaces",
                        "formato" to "format", "formatos" to "formats",
                        "fallido" to "failed", "fallidos" to "failed",
                        "pendiente" to "pending",
                        "pendientes" to "pending")
                    "${m.groupValues[1]} ${unit[m.groupValues[2]]}"
                },
            Regex("""([\d.,]+ ?(?:B|KB|MB|GB|TB|KiB|MiB|GiB|TiB)) de ([\d.,]+ ?(?:B|KB|MB|GB|TB|KiB|MiB|GiB|TiB))""") to
                { m: MatchResult ->
                    "${m.groupValues[1]} of ${m.groupValues[2]}"
                },
            Regex("""([\d.,]+) de ([\d.,]+)(.*)""") to
                { m: MatchResult ->
                    "${m.groupValues[1]} of ${m.groupValues[2]}" +
                        translateCore(m.groupValues[3].trim())
                            .let { if (it.isEmpty()) "" else " $it" }
                },
            // Prefijos de estado con resto libre (nombre/tamaño).
            Regex("""(Cargando|Descargando|Subiendo|Buscando|Preparando|Escaneando|Analizando|Leyendo|Conectando|Actualizando|Guardando|Borrando|Moviendo|Restaurando|Vaciando|Enviando|Comprobando|Verificando|Renderizando|Cifrando|Importando|Exportando|Sincronizando) (.+)""") to
                { m: MatchResult ->
                    val verb = mapOf(
                        "Cargando" to "Loading",
                        "Descargando" to "Downloading",
                        "Subiendo" to "Uploading",
                        "Buscando" to "Searching for",
                        "Preparando" to "Preparing",
                        "Escaneando" to "Scanning",
                        "Analizando" to "Analyzing",
                        "Leyendo" to "Reading",
                        "Conectando" to "Connecting",
                        "Actualizando" to "Updating",
                        "Guardando" to "Saving",
                        "Borrando" to "Deleting",
                        "Moviendo" to "Moving",
                        "Restaurando" to "Restoring",
                        "Vaciando" to "Emptying",
                        "Enviando" to "Sending",
                        "Comprobando" to "Checking",
                        "Verificando" to "Verifying",
                        "Renderizando" to "Rendering",
                        "Cifrando" to "Encrypting",
                        "Importando" to "Importing",
                        "Exportando" to "Exporting",
                        "Sincronizando" to "Syncing")
                    val rest = m.groupValues[2]
                    "${verb[m.groupValues[1]]} " +
                        if (looksLikeUserData(rest.removeSuffix("…")))
                            rest else translateCore(rest)
                },
            Regex("""Error: (.+)""") to
                { m: MatchResult ->
                    "Error: " + translateCore(m.groupValues[1])
                },
            Regex("""No se pudo (.+)""") to
                { m: MatchResult ->
                    "Could not " + translateCore(m.groupValues[1])
                },
            // Etiqueta: valor (valor puede ser nombre/tamaño/fecha).
            Regex("""(Carpeta|Álbum|Tamaño|Fecha|Fecha original|Fecha de subida|Tipo|Etiqueta|Nombre|Estado|Versión|Servidor|Dispositivo|Usuario|Objetivo|Permiso|Activo|Cuota|Libre|Libre en disco|Total|Restricciones ahora|Última sincronización|Último uso|Última copia externa confirmada|Sin backup externo|En la papelera|Caché offline|Batería|Temperatura|Perfil|Método|Destino|Origen|Formato|Duración|Resolución|Ubicación|Fuente|Motivo|Detalle|Progreso|Velocidad|Restante|Estimado|Atención|Error|SHA-256|Histórico activado|Histórico pausado|Backup recomendado|Sin subida|Subida|Actual|Actuales|Portada|Creado|Confirmado|Descarga verificada en este teléfono|Espacio estimado|Espacio estimado a liberar|Grupos exactos|Grupos similares|Distancia|Concurrencia|Adaptador|Próxima|Próximo|Recordatorio|Integridad|Salud|Alertas|Recomendaciones|Expansión|Personas|Fotos marcadas|Plantillas|Permisos|Datos|Cuota recomendada|Última confirmada|Sin respaldar|Sin copia externa|Paquete listo|Caduca|Descargas restantes): (.+)""") to
                { m: MatchResult ->
                    val label = translateCore(m.groupValues[1])
                    val value = m.groupValues[2]
                    "$label: " + processCapture(value, m.value)
                },
            // Nombre entre comillas angulares: se preserva.
            Regex("""(Revocar|Borrar|Eliminar|Editar|Renombrar|Abrir|Evacuar|Retirar|Compartir|Mover|Restaurar|Vaciar|Descargar|Subir a|Invitación para|Álbum|Carpeta|Archivo) «([^»]+)»(.*)""") to
                { m: MatchResult ->
                    val verb = translateCore(m.groupValues[1])
                    val tail = m.groupValues[3]
                    "$verb «${m.groupValues[2]}»" +
                        if (tail.isBlank()) tail
                        else translateCore(tail.trim())
                            .let { " $it" }
                },
            Regex("""«([^»]+)» (.+)""") to
                { m: MatchResult ->
                    "«${m.groupValues[1]}» " +
                        translateCore(m.groupValues[2])
                },
            Regex("""¿(.+)\?""") to
                { m: MatchResult ->
                    translateCore(m.groupValues[1])
                        .replaceFirstChar { it.uppercase() } + "?"
                },
            Regex("""(.+), activado""") to
                { m: MatchResult ->
                    translateCore(m.groupValues[1]) + ", on"
                },
            Regex("""(.+), seleccionado""") to
                { m: MatchResult ->
                    translateCore(m.groupValues[1]) + ", selected"
                },
            Regex("""(.+) seleccionado\(s\)""") to
                { m: MatchResult ->
                    translateCore(m.groupValues[1]) + " selected"
                },
            Regex("""([\d.,]+) seleccionado\(s\)""") to
                { m: MatchResult -> "${m.groupValues[1]} selected" },
            Regex("""Página ([\d.,]+) de ([\d.,]+)""") to
                { m: MatchResult ->
                    "Page ${m.groupValues[1]} of ${m.groupValues[2]}"
                },
            Regex("""Versión (.+)""") to
                { m: MatchResult -> "Version ${m.groupValues[1]}" },
            Regex("""Límite: (.+)""") to
                { m: MatchResult -> "Limit: ${m.groupValues[1]}" },
            Regex("""Tamaño: (.+)""") to
                { m: MatchResult ->
                    "Size: " + translateCore(m.groupValues[1])
                },
            // Meses de cronología/scrubber con año.
            Regex("""(enero|febrero|marzo|abril|mayo|junio|julio|agosto|septiembre|octubre|noviembre|diciembre)(?: de)? (\d{4})""") to
                { m: MatchResult ->
                    val month = translateCore(
                        m.groupValues[1].replaceFirstChar {
                            it.uppercase() })
                    "$month ${m.groupValues[2]}"
                },
            Regex("""hace ([\d.,]+) (minuto|minutos|hora|horas|día|días|semana|semanas|mes|meses)""") to
                { m: MatchResult ->
                    val unit = mapOf(
                        "minuto" to "minute", "minutos" to "minutes",
                        "hora" to "hour", "horas" to "hours",
                        "día" to "day", "días" to "days",
                        "semana" to "week", "semanas" to "weeks",
                        "mes" to "month", "meses" to "months")
                    "${m.groupValues[1]} ${unit[m.groupValues[2]]} ago"
                },
            Regex("""cada ([\d.,]+) (horas|días|minutos)""") to
                { m: MatchResult ->
                    val unit = mapOf("horas" to "hours",
                        "días" to "days", "minutos" to "minutes")
                    "every ${m.groupValues[1]} ${unit[m.groupValues[2]]}"
                }
        )

    /**
     * Plantillas compuestas ES->EN con placeholders {} (sección
     * generada del inventario de literales; ver test de inventario).
     * Cada entrada traduce la frase entera: nunca fragmentos.
     */
    private val UI_TEMPLATES: List<Pair<String, String>> = listOf(
        "{} nota(s)" to "{} note(s)",
        "¿Fijar este servidor para NestStore?\n\n{}\n\nEl enlace no contiene la frase maestra: se te pedirá al emparejar." to
            "Pin this server for NestStore?\n\n{}\n\nThe link does not contain the master passphrase: you will be asked for it when pairing.",
        "Buscando NestStore en la Wi-Fi ({})…" to
            "Looking for NestStore on Wi-Fi ({})…",
        "NestStore encontrado por {} en {} (servidor v{}). Introduce la frase maestra en Ajustes → Seguridad para emparejar este teléfono." to
            "NestStore found via {} at {} (server v{}). Enter the master passphrase in Settings → Security to pair this phone.",
        "No se encontró NestStore en esta Wi-Fi. Comprueba que el móvil servidor está encendido y en la misma red." to
            "NestStore was not found on this Wi-Fi. Check the server phone is on and on the same network.",
        "Se encontró un NestStore distinto al fijado; no se ha cambiado nada. Revisa que sea tu servidor." to
            "A different NestStore than the pinned one was found; nothing was changed. Check it is your server.",
        "De ellos, {} ya no están vivos en el servidor (purgados): vuelven a pendientes." to
            "Of those, {} are no longer live on the server (purged): they become pending again.",
        "Sin reconciliar con el servidor (sin conexión o sin emparejar): un purgado podría figurar como ya subido." to
            "Not reconciled with the server (offline or unpaired): a purged file could show as already uploaded.",
        // -- Galería dinámica captura Adrian v1.47.4 --
        "Subiendo {} · {} de {}" to "Uploading {} · {} of {}",
        "Sincronizado · {} archivos" to "Synced · {} files",
        "{} archivos · Subiendo {} · {}/{}" to
            "{} files · Uploading {} · {}/{}",
        "{} archivos · Última subida {}" to
            "{} files · Last upload {}",
        "{} archivos · Sin subidas todavía" to
            "{} files · No uploads yet",
        "Subir archivos nuevos al álbum {}" to
            "Upload new files to the album {}",
        "{}, {}. Sección plegada; toca para desplegar." to
            "{}, {}. Section collapsed; tap to expand.",
        "{}, {}. Sección desplegada; toca para plegar." to
            "{}, {}. Section expanded; tap to collapse.",
        "{} activos" to "{} active",
        "Filtros ({})" to "Filters ({})",
        "{} filtros" to "{} filters",
        "Filtros avanzados activos: {}" to
            "Active advanced filters: {}",
        "Vista actual {}. Tocar para cambiar entre lista y cuadrícula." to
            "Current view {}. Tap to switch between list and grid.",
        "Tamaño de fotos {}. Tocar para elegir pequeña, mediana o grande. También con pinza." to
            "Photo size {}. Tap to choose small, medium or large. Also with pinch.",
        "Orden actual: {}. Tocar para cambiar." to
            "Current sort: {}. Tap to change.",
        "Álbum «{}» · {} archivos · {}" to
            "Album «{}» · {} files · {}",
        "Cargando archivos de {}" to "Loading files from {}",
        "Cargando {}…" to "Loading {}…",
        "No se pudo cargar {}. {}" to "Could not load {}. {}",
        "Error en la galería: {}" to "Gallery error: {}",
        // -- Subida a álbum v1.47.2 --
        "Carpeta…" to "Folder…",
        "Subir aquí" to "Upload here",
        "Subir a «{}»" to "Upload to «{}»",
        "{} archivo(s) se subirán a la raíz y se añadirán al álbum «{}». La carpeta física es opcional." to
            "{} file(s) will be uploaded to the root and added to the album «{}». The physical folder is optional.",
        "Cualquier archivo (PDF, ZIP, vídeo, audio…): eliges archivos y después carpeta destino; quedan en cola persistente y se suben por Wi-Fi con reanudación. El original nunca se borra." to
            "Any file (PDF, ZIP, video, audio…): you pick files first and then the destination folder; they stay in a persistent queue and upload over Wi-Fi with resume. The original is never deleted.",
        // -- Copias (captura Adrian): pasos, estado, paquetes --
        "Sin backup externo: {} (aviso a partir de {})" to
            "Without external backup: {} (warning from {})",
        "Última copia externa confirmada: {}" to
            "Last confirmed external backup: {}",
        "⚠ Backup recomendado: crea el paquete, descárgalo, cópialo fuera de NestStore y confirma." to
            "⚠ Backup recommended: create the package, download it, copy it outside NestStore and confirm.",
        "⚠ Backup recomendado: créalo en la pestaña «Copias», descárgalo, cópialo fuera de NestStore y confirma." to
            "⚠ Backup recommended: create it in the «Backups» tab, download it, copy it outside NestStore and confirm.",
        "{} archivos · {} físicos de {} de cuota · libre en disco {}" to
            "{} files · {} physical of {} quota · free on disk {}",
        "{} archivos · {} físicos de {} de cuota ({} %)" to
            "{} files · {} physical of {} quota ({} %)",
        "Confirmado como copia externa el {}" to
            "Confirmed as external backup on {}",
        "✓ Descarga verificada en este teléfono: {} ({})" to
            "✓ Verified download on this phone: {} ({})",
        "Copia externa confirmada con evidencia: {}. Guarda también el SHA-256 {}… junto a la copia." to
            "External backup confirmed with evidence: {}. Also keep the SHA-256 {}… with the backup.",
        "Paquete creado: {} ({}, {} archivos). Aún NO es copia externa: descárgalo, cópialo fuera de NestStore y confirma después." to
            "Package created: {} ({}, {} files). It is NOT an external backup yet: download it, copy it outside NestStore and confirm afterwards.",
        // -- Barra de subida / histórico (captura Adrian) --
        "Histórico activado: {} pendiente(s), {}." to
            "Historical upload on: {} pending, {}.",
        "Histórico activado: la próxima tanda subirá por Wi-Fi; pulsa «Sincronizar ahora» para adelantarla." to
            "Historical upload on: the next batch will upload over Wi-Fi; tap «Sync now» to bring it forward.",
        "En cola: se subirá con Wi-Fi y batería no baja." to
            "Queued: it will upload on Wi-Fi with battery not low.",
        "Progreso de subida: {}. Pulsa para abrir Sincronización." to
            "Upload progress: {}. Tap to open Sync.",
        "{} de {} archivo(s) · {} con error" to
            "{} of {} file(s) · {} with errors",
        "Actual: {} ({} de {})" to "Current: {} ({} of {})",
        "Actuales: {} archivos ({} de {} en curso)" to
            "Current: {} files ({} of {} in progress)",
        // -- Generadas del inventario (v1.47.2) --
        "{}\nLa galería se ha actualizado para mostrar el estado actual de NestStore." to "{}\nThe gallery has been updated to show the current NestStore status.",
        "{}\n¿Abrirlo con una app externa?" to "{}\nOpen it with an external app?",
        "{} ({}) · {} archivos · tú: {}" to "{} ({}) · {} files · you: {}",
        "{} archivo(s) en cola → {}." to "{} file(s) queued → {}.",
        "{} archivos{}" to "{} files{}",
        "{} archivos · arrastra el deslizador para saltar por mes" to "{} files · drag the slider to jump by month",
        "{} carpeta(s) elegida(s)" to "{} folder(s) chosen",
        "{} carpeta(s), {} archivo(s) visibles." to "{} folder(s), {} visible file(s).",
        "{} con error (retry con espera)" to "{} with errors (retry with backoff)",
        "{} con etiqueta «{}»" to "{} tagged «{}»",
        "{} copias con el mismo contenido exacto (SHA-256 {} · {} cada una). Son el mismo archivo byte a byte, no fotos parecidas. Compara cada copia y elige cuál o cuáles conservar; nada se mueve sin tu confirmación." to "{} backups with exactly the same content (SHA-256 {} · {} each). They are the same file byte for byte, not similar photos. Compare each backup and choose which one(s) to keep; nothing moves without your confirmation.",
        "{} copias · {} cada una" to "{} backups · {} each",
        "{} de {} archivos" to "{} of {} files",
        "{} de {} archivos · {}" to "{} of {} files · {}",
        "{} de los últimos {} días" to "{} from the last {} days",
        "{} de un día como hoy" to "{} from a day like today",
        "{} de un álbum" to "{} from an album",
        "{} de una carpeta" to "{} from a folder",
        "{} de una persona" to "{} from a person",
        "{} deduplicados sin transferir" to "{} deduplicated without transferring",
        "{} en cola · {} ejecutándose · {} hechos · {} fallidos · {} nodo(s) pueden trabajar ahora" to "{} queued · {} running · {} done · {} failed · {} node(s) can work now",
        "{} filas válidas para {} (claro+oscuro){}(contraste AA o token ausente)." to "{} valid rows for {} (light+dark){}(AA contrast or missing token).",
        "{} fotos parecidas (ráfaga o casi-duplicadas, distancia perceptual máxima {}/64). NO son el mismo archivo: cada una es un contenido distinto. Compara y elige cuál conservar (se recomienda la de mayor resolución); el resto solo irá a la papelera lógica si confirmas." to "{} similar photos (burst or near-duplicates, maximum perceptual distance {}/64). They are NOT the same file: each one is different content. Compare and choose which to keep (the highest resolution is recommended); the rest will only go to the logical trash if you confirm.",
        "{} fotos similares · distancia máx. a la recomendada {}/64" to "{} similar photos · max. distance to the recommended one {}/64",
        "{} grupos duplicados · {} grupos similares · {} copias redundantes ({})" to "{} duplicate groups · {} similar groups · {} redundant backups ({})",
        "{} pasarán a la papelera de NestStore. Es un borrado lógico y recuperable desde Galería → Papelera → «Restaurar todo». Los originales de este teléfono no se tocan." to "{} will go to the NestStore trash. It is a logical, recoverable deletion from Gallery → Trash → «Restore everything». The originals on this phone are not touched.",
        "{} permitidos, omitidos por carpeta" to "{} allowed, skipped by folder",
        "{} se subió, pero el álbum «{}» ya no existe: queda en el Drive sin álbum." to "{} was uploaded, but the album «{}» no longer exists: it stays in Drive without an album.",
        "{} subcarpetas con contenido" to "{} subfolders with content",
        "{} subidos, {} ya existían, {} sin cambios, {} con error" to "{} uploaded, {} already existed, {} unchanged, {} with errors",
        "{} subidos, {} ya existían, {} sin cambios, {} con error{}" to "{} uploaded, {} already existed, {} unchanged, {} with errors{}",
        "{} · solo papelera" to "{} · trash only",
        "{} · streaming desde el servidor" to "{} · streaming from the server",
        "{} · vacía" to "{} · empty",
        "{} · álbum «{}»" to "{} · album «{}»",
        "{}. Puedes restaurarlas desde Papelera." to "{}. You can restore them from Trash.",
        "{}/{}=sin valor" to "{}/{}=no value",
        "{}: aquí {} · en otro nodo {}" to "{}: here {} · on another node {}",
        "{} archivo(s) ({}) sí tienen copia externa confirmada." to "{} file(s) ({}) do have a confirmed external backup.",
        "{} cambiaron durante el escaneo y se omitieron." to "{} changed during the scan and were skipped.",
        "Espacio estimado a liberar: {}. El borrado es definitivo en este teléfono: la única copia restante será la de NestStore{}" to "Estimated space to free: {}. Deletion is permanent on this phone: the only remaining copy will be the NestStore one{}",
        "Espacio estimado: {}, pero la papelera del sistema puede no liberarlo hasta vaciarla o que expire (unos 30 días). Mientras tanto puedes restaurarlos desde la galería del sistema." to "Estimated space: {}, but the system trash may not free it until you empty it or it expires (about 30 days). Meanwhile you can restore them from the system gallery.",
        "Con copia externa confirmada: {} · {} · Sin ella: {} · {}" to "With confirmed external backup: {} · {} · Without it: {} · {}",
        "En el servidor: {} vivo(s), {} con objeto verificado." to "On the server: {} live, {} with verified object.",
        "En la papelera desde {}" to "In the trash since {}",
        "En la papelera: {} archivos{}" to "In the trash: {} files{}",
        "Espacio estimado: {}, pero la papelera del sistema puede no liberarlo hasta vaciarla o que expire. Si restauras algo desde la papelera, la sincronización no lo duplicará: ya consta subido y el servidor deduplica por SHA-256." to "Estimated space: {}, but the system trash may not free it until you empty it or it expires. If you restore something from the trash, sync will not duplicate it: it is already recorded as uploaded and the server deduplicates by SHA-256.",
        "Incluye {} de los últimos {} días ({})." to "Includes {} from the last {} days ({}).",
        "No se pudo comprobar: {} ({}). Vuelve a escanear antes de reintentar." to "Could not check: {} ({}). Scan again before retrying.",
        "Quedan {} archivo(s) · {} revalidados. El siguiente paso es la confirmación reforzada con ese resumen exacto." to "{} file(s) left · {} revalidated. The next step is the reinforced confirmation with that exact summary.",
        "SHA-256: {} reutilizado(s) de la caché local, {} calculado(s)." to "SHA-256: {} reused from the local cache, {} computed.",
        "Se conserva(n) {} copia(s):" to "{} backup(s) kept:",
        "Siguen en el teléfono: {} ({}): {}" to "Still on the phone: {} ({}): {}",
        "⚠ {} archivo(s) ({}) no tienen copia externa confirmada: tras liberar quedará una sola copia, la de NestStore." to "⚠ {} file(s) ({}) have no confirmed external backup: after freeing, only one copy will remain, the NestStore one.",
        "{} cambiaron durante la pasada y se omitieron." to "{} changed during the pass and were skipped.",
        "({} archivos)" to "({} files)",
        "({} según tus filtros{})." to "({} according to your filters{}).",
        "(desde el {})" to "(since {})",
        "Expansión detectada: {}." to "Expansion detected: {}.",
        "Ojo: {} sin permiso persistente; si la subida se interrumpe, vuelve a elegirlos." to "Note: {} without persistent permission; if the upload is interrupted, choose them again.",
        "Publicación local: sin remoto Git (nada subido), licencia {} aplicada, firma release con keystore externo (sin secretos en el repo) y beta con hardware variado antes de publicar." to "Local publication: no Git remote (nothing uploaded), {} licence applied, release signing with an external keystore (no secrets in the repo) and beta with varied hardware before publishing.",
        "SHA-256 calculado en {} archivos locales." to "SHA-256 computed on {} local files.",
        "· {} (sin cuota)" to "· {} (no quota)",
        "· {} archivos" to "· {} files",
        "· {} carpeta(s) activa(s)" to "· {} active folder(s)",
        "· fecha: {}" to "· date: {}",
        ", {} omitidos por filtros" to ", {} skipped by filters",
        "Abriendo fotos de {}…" to "Opening photos from {}…",
        "Activado en este nodo · {} personas · {} marcas" to "On on this node · {} people · {} tags",
        "Activado. Revisadas {} fotos, {} con GPS, {} sin GPS. Pulsa «Ver estado y zonas»." to "On. Reviewed {} photos, {} with GPS, {} without GPS. Tap «View status and areas».",
        "Activado={} · disponible={} · plantillas guardadas={}. {}" to "On={} · available={} · saved templates={}. {}",
        "Actual: versión {}. La subida manual con el mismo nombre en la misma carpeta crea versión; la automática de fotos no." to "Current: version {}. Manual upload with the same name in the same folder creates a version; automatic photo upload does not.",
        "Actualización disponible: v{}" to "Update available: v{}",
        "Actualización disponible: v{} ({})." to "Update available: v{} ({}).",
        "Actualización v{} descargada y verificada." to "Update v{} downloaded and verified.",
        "Actualización: {}" to "Update: {}",
        "Analizando {}: {} archivos{}" to "Analyzing {}: {} files{}",
        "Android está pidiendo confirmación para {} archivo(s)…" to "Android is asking for confirmation for {} file(s)…",
        "Android no pudo abrir el PDF (¿cifrado o dañado?): {}" to "Android could not open the PDF (encrypted or damaged?): {}",
        "Análisis al día: {} archivos{}. Busca por texto o etiqueta en Galería." to "Analysis up to date: {} files{}. Search by text or tag in Gallery.",
        "Análisis cancelado tras {} archivos. Lo ya enviado queda guardado en el servidor." to "Analysis cancelled after {} files. What was already sent stays saved on the server.",
        "Análisis en espera: {}" to "Analysis waiting: {}",
        "Análisis encolado: se ejecutará con {}" to "Analysis queued: it will run with {}",
        "Análisis interrumpido ({} procesados): {}. Se reanudará con Wi-Fi/carga." to "Analysis interrupted ({} processed): {}. It will resume on Wi-Fi/charging.",
        "Análisis local de «{}»" to "Local analysis of «{}»",
        "Análisis local: pHash {} · OCR {} · etiquetas {} · índice {}" to "Local analysis: pHash {} · OCR {} · tags {} · index {}",
        "Análisis parcial: {} archivos{}. Queda histórico: vuelve a ejecutar o espera al pase periódico." to "Partial analysis: {} files{}. Historical remains: run again or wait for the periodic pass.",
        "Atención: {}" to "Warning: {}",
        "Añadida a {}." to "Added to {}.",
        "Añadidos a «{}»: {}" to "Added to «{}»: {}",
        "Añadiendo {} al álbum «{}»…" to "Adding {} to album «{}»…",
        "Añadir {} archivos a álbum" to "Add {} files to album",
        "Batería servidor: {} %{}" to "Server battery: {} %{}",
        "Borrado definitivo: escribe {} para habilitar el botón." to "Permanent deletion: type {} to enable the button.",
        "Caché offline: {}" to "Offline cache: {}",
        "Caché offline: {} archivos, {}." to "Offline cache: {} files, {}.",
        "Caché vaciada: {} archivos." to "Cache cleared: {} files.",
        "Cambiar réplicas a ×{}" to "Change replicas to ×{}",
        "Cancelar {}" to "Cancel {}",
        "Cargando archivos de {}" to "Loading files from {}",
        "Carpeta {}, {}" to "Folder {}, {}",
        "Carpeta física para «{}»" to "Physical folder for «{}»",
        "Carpetas detectadas ({}): {}" to "Detected folders ({}): {}",
        "Carpetas: {}. Categorías: {}. Formatos: {}." to "Folders: {}. Categories: {}. Formats: {}.",
        "Carpetas: {} carpeta(s) elegida(s). Categorías: {}. Formatos: {}." to "Folders: {} selected folder(s). Categories: {}. Formats: {}.",
        "Categorías desactivadas: {}" to "Disabled categories: {}",
        "Catálogo SQLite: {} · WAL {} KiB" to "SQLite catalogue: {} · WAL {} KiB",
        "Catálogo: {} vivos, {} en papelera, {} carpetas, {} álbumes" to "Catalogue: {} live, {} in trash, {} folders, {} albums",
        "Cifrado y verificado en el servidor: {}. Ahora descárgalo fuera con el botón siguiente." to "Encrypted and verified on the server: {}. Now download it elsewhere with the next button.",
        "Clúster no disponible: {} (¿servidor anterior a 1.29.0?)" to "Cluster unavailable: {} (server older than 1.29.0?)",
        "Clúster «{}»: {}/{} nodos en línea · {} archivos · {} objetos · {}" to "Cluster «{}»: {}/{} nodes online · {} files · {} objects · {}",
        "Clúster: subiendo al nodo menos cargado «{}»." to "Cluster: uploading to the least loaded node «{}».",
        "Coincidencia de búsqueda: «{}»" to "Search match: «{}»",
        "Cola en espera de Wi-Fi/batería: quedan {} sin empezar." to "Queue waiting for Wi-Fi/battery: {} left to start.",
        "Color no válido (se espera #RRGGBB): {}." to "Invalid colour (expected #RRGGBB): {}.",
        "Comparar las {} copias foto a foto antes de mover repetidas a la papelera" to "Compare the {} backups photo by photo before moving repeats to trash",
        "Comparar las {} fotos similares antes de mover ninguna a la papelera" to "Compare the {} similar photos before moving any to trash",
        "Compartir versión {} de {}" to "Share version {} of {}",
        "Comprobando deduplicación de {}…" to "Checking deduplication of {}…",
        "Confirmado como copia externa{}" to "Confirmed as external backup{}",
        "Conservar últimos {} días" to "Keep last {} days",
        "Conservar: {} · A papelera: {} ({} lógicos)\n{}" to "Keep: {} · To trash: {} ({} logical)\n{}",
        "Contenidos distintos parecidos (no exactos) · redundante lógico si conservas una: {}" to "Different similar contents (not exact) · logical redundant if you keep one: {}",
        "Copia {} en {}" to "Backup {} in {}",
        "Copia externa confirmada ({} paquetes)." to "External backup confirmed ({} packages).",
        "Copia externa: {}" to "External backup: {}",
        "Copia externa: pendiente" to "External backup: pending",
        "Dimensiones: {}" to "Dimensions: {}",
        "Fuente de la fecha: vídeo" to "Date source: video",
        "Fuente de la fecha: nombre" to "Date source: file name",
        "Fuente de la fecha: modificación local" to "Date source: local modification",
        "Fuente de la fecha: captura" to "Date source: capture",
        "Fuente de la fecha: subida" to "Date source: upload",
        "Fuente de la fecha: desconocida" to "Date source: unknown",
        "Actualizado: {}" to "Updated: {}",
        "Favorito: sí" to "Starred: yes",
        "Favorito: no" to "Starred: no",
        "Versión: {} de {} en el historial" to "Version: {} of {} in history",
        "Versión: {}" to "Version: {}",
        "Tamaño: {} · {}" to "Size: {} · {}",
        "Imagen {}" to "Image {}",
        "Vídeo {}" to "Video {}",
        "fecha de subida" to "upload date",
        "Copia guardada y verificada: {}" to "Backup saved and verified: {}",
        "Cuota configurada {} GiB · recomendada por perfil {} GiB" to "Configured quota {} GiB · recommended by profile {} GiB",
        "Cuota para {}" to "Quota for {}",
        "Códec/formato: {}" to "Codec/format: {}",
        "Desactivado. Ubicaciones borradas: {}." to "Off. Locations deleted: {}.",
        "Descarga fallida: {}\nEl archivo destino no es válido: bórralo antes de reintentarlo. No se ha marcado como verificado ni confirmado." to "Download failed: {}\nThe destination file is not valid: delete it before retrying. It has not been marked as verified or confirmed.",
        "Descarga no válida: {}. El archivo destino no es válido: bórralo y reinténtalo. No se ha marcado como verificado ni confirmado." to "Invalid download: {}. The destination file is not valid: delete it and retry. It has not been marked as verified or confirmed.",
        "Descarga verificada (tamaño y SHA-256 correctos): {}.\nTodavía NO está confirmado: cópialo fuera de NestStore (disco/PC/nube) y luego pulsa «Confirmar copia externa»." to "Verified download (correct size and SHA-256): {}.\nIt is NOT confirmed yet: copy it outside NestStore (disk/PC/cloud) and then tap «Confirm external backup».",
        "Descargando {} para abrirlo…" to "Downloading {} to open it…",
        "Descargando actualización v{}…" to "Downloading update v{}…",
        "Descargando actualización… {}" to "Downloading update… {}",
        "Descargando versión {}…" to "Downloading version {}…",
        "Descargar el paquete a este teléfono NO basta: debe estar copiado fuera de NestStore (disco externo, PC o nube) y ser legible allí.\nAl confirmar, el servidor marcará sus {} archivos como respaldados. No borres los originales del teléfono ni del NestStore por esta confirmación." to "Downloading the package to this phone is NOT enough: it must be copied outside NestStore (external disk, PC or cloud) and be readable there.\nOn confirming, the server will mark its {} files as backed up. Do not delete the originals from the phone or from NestStore because of this confirmation.",
        "Deslizador de cronología. {}. Arrastra para saltar por mes y año." to "Timeline slider. {}. Drag to jump by month and year.",
        "Dimensión fuera de rango o unidad incorrecta: {} (permitido {}–{})." to "Dimension out of range or wrong unit: {} (allowed {}–{}).",
        "Dispositivo {} · filtros {} · álbum destino {}" to "Device {} · filters {} · destination album {}",
        "Dispositivo emparejado como «{}»." to "Device paired as «{}».",
        "Dispositivo emparejado como «{}»; la frase maestra ya no se guarda en el teléfono." to "Device paired as «{}»; the master passphrase is no longer stored on the phone.",
        "Documentos no disponibles: {}" to "Documents unavailable: {}",
        "Dry-run: verificado={} · {} archivos · ya presentes {} · se crearían {}. Datos reales intactos. {}" to "Dry-run: verified={} · {} files · already present {} · would create {}. Real data intact. {}",
        "Duración: {}" to "Duration: {}",
        "El archivo vivirá en {}. Si eliges álbum, al terminar de subirse se añadirá también a esa colección y se verá dentro del álbum." to "The file will live in {}. If you choose an album, when the upload finishes it will also be added to that collection and shown inside the album.",
        "El enlace de «{}» dejará de funcionar inmediatamente, aunque no haya caducado." to "The link for «{}» will stop working immediately, even if it has not expired.",
        "El más antiguo entró en la papelera {}." to "The oldest entered the trash {}.",
        "El nombre supera {} caracteres." to "The name exceeds {} characters.",
        "El paquete declara un nombre no válido ({})." to "The package declares an invalid name ({}).",
        "El paquete declara un tamaño no válido ({} bytes)." to "The package declares an invalid size ({} bytes).",
        "El servidor no dio el id de {}; se reintentará para añadirlo al álbum «{}»." to "The server did not give the id of {}; it will retry to add it to album «{}».",
        "El servidor respondió {}" to "The server responded {}",
        "El servidor respondió {} Reinténtalo; si persiste, revisa el servidor." to "The server responded {} Retry; if it persists, check the server.",
        "Elige dónde guardar {}…" to "Choose where to save {}…",
        "Elige el archivo que será la nueva versión de «{}»." to "Choose the file that will be the new version of «{}».",
        "Emparejamiento no completado ({}). Esta sesión sigue con la frase maestra." to "Pairing not completed ({}). This session continues with the master passphrase.",
        "Emparejamiento no completado: {} Esta sesión sigue con la frase maestra." to "Pairing not completed: {} This session continues with the master passphrase.",
        "En este teléfono NO hay una descarga verificada registrada de este paquete.\n{}\nSolo continúa si copiaste el paquete por otra vía (web/PC) y comprobaste su SHA-256 completo:\n{}" to "On this phone there is NO registered verified download of this package.\n{}\nOnly continue if you copied the package another way (web/PC) and checked its full SHA-256:\n{}",
        "En papelera desde {} · {}" to "In trash since {} · {}",
        "Enlace de solo descarga para «{}», válido solo en esta Wi-Fi. Cualquiera con el enlace podrá descargar hasta que caduque o lo revoques; no se muestra el resto del Drive y no hay que abrir puertos del router." to "Download-only link for «{}», valid only on this Wi-Fi. Anyone with the link can download until it expires or you revoke it; the rest of Drive is not shown and no router ports need opening.",
        "Ensayo de restauración (temporal, datos reales intactos): verificado={} · {} archivos · {} objetos verificados · se crearían {}. {}" to "Restore rehearsal (temporary, real data intact): verified={} · {} files · {} verified objects · would create {}. {}",
        "Entiendo el resumen y que la copia que queda es la de NestStore{}." to "I understand the summary and that the remaining copy is the NestStore one{}.",
        "Enviados a la papelera: {}. Puedes restaurarlos desde Galería → Papelera." to "Moved to trash: {}. You can restore them from Gallery → Trash.",
        "Eres {} ({}) · {} usuario(s) · {} espacio(s) · fuera de casa: {}" to "You are {} ({}) · {} user(s) · {} space(s) · away from home: {}",
        "Error buscando el servidor: {}" to "Error searching for the server: {}",
        "Error de clúster: {}" to "Cluster error: {}",
        "Error de sincronización: {}" to "Sync error: {}",
        "Error en la galería: {}" to "Gallery error: {}",
        "Escanea el QR desde otro móvil en la misma Wi-Fi o copia el enlace. {} ({})." to "Scan the QR from another phone on the same Wi-Fi or copy the link. {} ({}).",
        "Escaneo terminado: {} liberable(s) verificado(s) en el servidor de {} archivo(s) visibles en el teléfono" to "Scan finished: {} verified freeable on the server of {} visible file(s) on the phone",
        "Escribe {} para activar el botón." to "Type {} to enable the button.",
        "Escribe {} para confirmar el vaciado permanente de la papelera" to "Type {} to confirm permanently emptying the trash",
        "Escribe solo la base del servidor, sin rutas (ej.: {})." to "Type only the server base, without paths (e.g.: {}).",
        "Ese texto contiene un secreto («{}»): el QR de NestStore nunca lleva la frase. No lo uses ni lo compartas; genera uno nuevo en /setup." to "That text contains a secret («{}»): the NestStore QR never carries the passphrase. Do not use or share it; generate a new one in /setup.",
        "Espacio servidor: {} libres de {} · cuota Drive {}" to "Server space: {} free of {} · Drive quota {}",
        "Este Android (API {}) no ofrece el diálogo seguro de papelera/borrado de MediaStore (llegó en Android 11): aquí solo puedes escanear y previsualizar, sin borrar." to "This Android (API {}) does not offer the secure MediaStore trash/delete dialog (it arrived in Android 11): here you can only scan and preview, without deleting.",
        "Este PDF pesa {} y supera el límite del visor interno ({}). Usa «Abrir con app externa» o «Guardar copia» en el detalle." to "This PDF is {} and exceeds the internal viewer's limit ({}). Use «Open with external app» or «Save a copy» in the detail.",
        "Este dispositivo está emparejado como «{}». Usa su propio token revocable; la frase maestra no se guarda en el teléfono." to "This device is paired as «{}». It uses its own revocable token; the master passphrase is not stored on the phone.",
        "Etiqueta {}. Tocar para quitar." to "Tag {}. Tap to remove.",
        "Etiqueta «{}» rechazada: no volverá a sugerirse." to "Tag «{}» rejected: it will not be suggested again.",
        "Etiquetar {} archivo(s)" to "Tag {} file(s)",
        "Experiencia no disponible: {} (¿servidor anterior a 1.32.0?)" to "Experience unavailable: {} (server older than 1.32.0?)",
        "Familia no disponible: {} (¿servidor anterior a 1.31.0?)" to "Family unavailable: {} (server older than 1.31.0?)",
        "Fecha de captura: {}" to "Capture date: {}",
        "Fijado {} con cuota {} (solo Wi-Fi). Pulsa «Descargar fijados»." to "Pinned {} with quota {} (Wi-Fi only). Tap «Download pinned».",
        "Fijados eliminados: {}. La caché local no se ha borrado." to "Pins removed: {}. The local cache was not deleted.",
        "Foto excluida de «{}»." to "Photo excluded from «{}».",
        "Foto similar {} en {}" to "Similar photo {} in {}",
        "Fuente de la fecha: {}" to "Date source: {}",
        "Guardado como versión {}." to "Saved as version {}.",
        "Hash incremental: {} subida(s) en curso · fragmento máx {} MiB" to "Incremental hash: {} upload(s) in progress · max chunk {} MiB",
        "Hashes calculados en el servidor: {}. Revisa Galería → Limpieza → Similares." to "Hashes computed on the server: {}. Check Gallery → Cleanup → Similar.",
        "Hay una liberación lanzada sin comprobar: {} archivo(s) · {} ({}, {}). Comprueba la existencia archivo a archivo antes de escanear o reintentar." to "There is a launched free-up unchecked: {} file(s) · {} ({}, {}). Check existence file by file before scanning or retrying.",
        "Histórico incluido: {} (por tandas; puedes pausarlo abajo)." to "Historical included: {} (in batches; you can pause it below).",
        "Integridad {}: {} · {}/{} objetos · ausentes {} · corruptos {} · BD {}. Solo diagnóstico: nada se ha borrado ni reparado." to "Integrity {}: {} · {}/{} objects · missing {} · corrupt {} · DB {}. Diagnosis only: nothing was deleted or repaired.",
        "Invitación para {}" to "Invitation for {}",
        "Invitado creado para {} ({}, 7 días)." to "Guest created for {} ({}, 7 days).",
        "Invitar a {} con QR" to "Invite {} with QR",
        "La actualización es para otro paquete ({})." to "The update is for another package ({}).",
        "La descarga está incompleta: {} de {} bytes." to "The download is incomplete: {} of {} bytes.",
        "La descarga se interrumpió ({}). El archivo destino no es válido: bórralo y reinténtalo." to "The download was interrupted ({}). The destination file is not valid: delete it and retry.",
        "La descripción supera {} caracteres." to "The description exceeds {} characters.",
        "La frase debe tener al menos {} caracteres. No se guarda en ningún sitio: si la pierdes, la copia cifrada es irrecuperable." to "The passphrase must be at least {} characters. It is stored nowhere: if you lose it, the encrypted backup is unrecoverable.",
        "La galería no pudo iniciarse ({}: {}).\nLa sincronización y los ajustes siguen disponibles. El detalle quedó en Ajustes → Último fallo registrado." to "The gallery could not start ({}: {}).\nSync and settings remain available. The detail is in Settings → Last recorded crash.",
        "La miniatura {} excede el límite del servidor ({} > {} bytes) incluso reducida." to "Thumbnail {} exceeds the server limit ({} > {} bytes) even reduced.",
        "La pantalla de copias no pudo iniciarse ({}: {}).\nEl resto de la app sigue disponible. El detalle quedó en Ajustes → Último fallo registrado." to "The backups screen could not start ({}: {}).\nThe rest of the app remains available. The detail is in Settings → Last recorded crash.",
        "La selección cambió al revalidar: {} excluido(s), quedan {}." to "The selection changed on revalidation: {} excluded, {} left.",
        "Liberables verificados en el servidor: {} archivo(s) · {}" to "Verified freeable on the server: {} file(s) · {}",
        "Liberados de la biblioteca: {} archivo(s) ({})." to "Freed from the library: {} file(s) ({}).",
        "Lo reciente queda fuera mientras esté activado ({} · {}). Desactivarlo no lo selecciona automáticamente." to "Recent items stay out while this is on ({} · {}). Turning it off does not select them automatically.",
        "Los favoritos de NestStore quedan fuera de la selección mientras esté activado ({} · {}). Desactivarlo no los selecciona: tendrás que marcarlos tú." to "NestStore favourites stay out of the selection while this is on ({} · {}). Turning it off does not select them: you will have to mark them yourself.",
        "Línea {}: {}" to "Line {}: {}",
        "Marcar foto de {}" to "Tag photo of {}",
        "Migración: {} objetos · digest {} · cadena de paquetes: {}. Sin secretos: identidad y frase se crean en el servidor nuevo y se re-empareja. El origen no se borra en ningún paso automático." to "Migration: {} objects · digest {} · package chain: {}. No secrets: identity and passphrase are created on the new server and devices pair again. The source is not deleted in any automatic step.",
        "Mismo contenido exacto · SHA-256: {} · redundante lógico: {}" to "Same exact content · SHA-256: {} · logical redundant: {}",
        "Modo de carpetas: {}. Se conserva lo que subía según el catálogo conocido." to "Folder mode: {}. What was uploading according to the known catalogue is kept.",
        "Modo: {}. Sin abrir el router no hay acceso externo sin una VPN propia (Tailscale o WireGuard tuyo): el túnel cifra el HTTP de casa. No hay relay público de NestStore y no se promete; nunca expongas el puerto HTTP a internet." to "Mode: {}. Without opening the router there is no external access without your own VPN (your Tailscale or WireGuard): the tunnel encrypts the home HTTP. There is no public NestStore relay and none is promised; never expose the HTTP port to the internet.",
        "Mostrando {} de {} carpetas; las reglas guardadas van primero." to "Showing {} of {} folders; saved rules come first.",
        "Mover {} archivo(s) a carpeta" to "Move {} file(s) to folder",
        "Mover {} copia(s) repetida(s) a la papelera lógica, con confirmación exacta" to "Move {} repeated backup(s) to the logical trash, with exact confirmation",
        "Movidos a Raíz: {}" to "Moved to Root: {}",
        "Máximo {} caracteres. Viaja en los backups; la actividad no guarda el texto." to "Maximum {} characters. It travels in backups; activity does not store the text.",
        "Máximo {} por elemento, {} caracteres cada una. Ejemplo: Viaje, familia" to "Maximum {} per item, {} characters each. Example: Travel, family",
        "Música no disponible: {}" to "Music unavailable: {}",
        "NestStore encontrado en {}, pero la frase maestra no es válida. Revísala en Ajustes." to "NestStore found at {}, but the master passphrase is not valid. Check it in Settings.",
        "NestStore encontrado por {} en {} (servidor v{}).{}" to "NestStore found by {} at {} (server v{}).{}",
        "NestStore encontrado por {}: {} (servidor v{}).{}" to "NestStore found by {}: {} (server v{}).{}",
        "Ninguna app puede abrir {}. Usa «Guardar copia»." to "No app can open {}. Use «Save a copy».",
        "No conservar {}: pasaría a la papelera si confirmas" to "Do not keep {}: it would go to trash if you confirm",
        "No se creó el paquete: {}" to "The package was not created: {}",
        "No se encontró NestStore en esta Wi-Fi. Las fotos quedan pendientes y se subirán al volver a casa. Métodos: {}." to "NestStore was not found on this Wi-Fi. Photos stay pending and will upload when you return home. Methods: {}.",
        "No se ha borrado nada ({}).{}" to "Nothing was deleted ({}).{}",
        "No se pudieron cargar las carpetas{}. Puedes subir a la raíz igualmente." to "Folders could not be loaded{}. You can upload to the root anyway.",
        "No se pudieron cargar las fotos: {}" to "Photos could not be loaded: {}",
        "No se pudieron cargar los archivos: {}" to "Files could not be loaded: {}",
        "No se pudieron cargar los álbumes{}. Puedes seguir sin álbum{}" to "Albums could not be loaded{}. You can continue without an album{}",
        "No se pudieron cargar más archivos. {}" to "More files could not be loaded. {}",
        "No se pudo abrir desde la caché: {}" to "Could not open from cache: {}",
        "No se pudo abrir el selector de archivos: {}" to "Could not open the file picker: {}",
        "No se pudo abrir la cámara (error {})." to "Could not open the camera (error {}).",
        "No se pudo abrir la cámara: {}" to "Could not open the camera: {}",
        "No se pudo cargar la galería. {} Pulsa «Buscar NestStore y reintentar»." to "The gallery could not be loaded. {} Tap «Find NestStore and retry».",
        "No se pudo crear: {}. Inténtalo de nuevo." to "Could not create: {}. Try again.",
        "No se pudo escanear: {} No se ha borrado nada." to "Could not scan: {} Nothing was deleted.",
        "No se pudo extraer imagen de «{}» (códec/formato no soportado por Android en este teléfono)." to "Could not extract an image from «{}» (codec/format not supported by Android on this phone).",
        "No se pudo guardar la copia: {}" to "Could not save the copy: {}",
        "No se pudo iniciar la cámara: {}" to "Could not start the camera: {}",
        "No se pudo leer {} en el offset {}. ¿Sigue existiendo el archivo y el permiso?" to "Could not read {} at offset {}. Does the file and permission still exist?",
        "No se pudo leer el diagnóstico: {}" to "Could not read diagnostics: {}",
        "No se pudo leer el progreso: {} (¿servidor anterior a 1.19.0?)" to "Could not read progress: {} (server older than 1.19.0?)",
        "No se pudo leer la plataforma: {} (¿servidor anterior a 1.18.0?)" to "Could not read the platform: {} (server older than 1.18.0?)",
        "No se pudo renderizar la página: {}" to "Could not render the page: {}",
        "No se pudo reproducir «{}» en este teléfono (error {}/{}). Puede ser un códec o contenedor no soportado por Android (p. ej. algunos MKV/AVI/AC3), o que el servidor no responda. Prueba «Abrir con app externa» o «Guardar copia» en el detalle." to "Could not play «{}» on this phone (error {}/{}). It may be a codec or container not supported by Android (e.g. some MKV/AVI/AC3), or the server may not respond. Try «Open with external app» or «Save a copy» in the detail.",
        "No se pudo revalidar: {} No se ha borrado nada." to "Could not revalidate: {} Nothing was deleted.",
        "Nombre guardado: {}" to "Name saved: {}",
        "Nueva carpeta en {}" to "New folder in {}",
        "Nueva versión de {}" to "New version of {}",
        "Objetivos ≥{} dp, fuente del sistema respetada (escala {}), descripciones TalkBack en acciones y contraste AA verificado en paletas{}" to "Targets ≥{} dp, system font respected (scale {}), TalkBack descriptions on actions and AA contrast verified in palettes{}",
        "Offline: {} archivos, {} (descargados {}, omitidos {})." to "Offline: {} files, {} (downloaded {}, skipped {}).",
        "Offline: {} descargadas, {} omitidas, caché {}." to "Offline: {} downloaded, {} skipped, cache {}.",
        "Omitidos por filtro: carpeta {}, formato {}, categoría {} (de {} escaneados)." to "Skipped by filter: folder {}, format {}, category {} (of {} scanned).",
        "Operación masiva fallida: {}" to "Bulk operation failed: {}",
        "Orden actual: {}. Tocar para cambiar." to "Current order: {}. Tap to change.",
        "Origen/carpeta: {}" to "Source/folder: {}",
        "Papelera antigua (>{} días)" to "Old trash (>{} days)",
        "Papelera vaciada: {}." to "Trash emptied: {}.",
        "Paquete cifrado descargado y verificado ({} bytes). Guárdalo fuera de NestStore junto con tu frase (sin ella es irrecuperable) y confirma la copia en la pestaña Copias." to "Encrypted package downloaded and verified ({} bytes). Keep it outside NestStore together with your passphrase (without it it is unrecoverable) and confirm the backup in the Backups tab.",
        "Paquete listo desde hace {} días: descárgalo fuera de NestStore y confirma; en el NestStore no es copia externa." to "Package ready for {} days: download it outside NestStore and confirm; in NestStore it is not an external backup.",
        "Pendientes de subir: {} archivo(s), {}." to "Pending upload: {} file(s), {}.",
        "Perfil publicado para este dispositivo: {}. Los filtros locales no han cambiado; esto solo los hace visibles." to "Profile published for this device: {}. Local filters have not changed; this only makes them visible.",
        "Peticiones desde el arranque: {} (errores {}, respuestas {} KiB)" to "Requests since startup: {} (errors {}, responses {} KiB)",
        "Política: batería mínima {}%{} · {}" to "Policy: minimum battery {}%{} · {}",
        "Presupuesto orientativo: RAM Drive ~{} MiB · servicio ~{} MiB" to "Indicative budget: Drive RAM ~{} MiB · service ~{} MiB",
        "Programado cada {} días." to "Scheduled every {} days.",
        "Progreso de liberación de espacio: {}" to "Free-up-space progress: {}",
        "Quedan {} para la siguiente pasada." to "{} left for the next pass.",
        "Quitados del álbum: {}" to "Removed from album: {}",
        "Recuerdos: {} · álbumes inteligentes: {}" to "Memories: {} · smart albums: {}",
        "Reflejo en el servidor de las rutas locales subidas.{}" to "Mirror on the server of the uploaded local paths.{}",
        "Renderizando página {}…" to "Rendering page {}…",
        "Restaurar versión {}" to "Restore version {}",
        "Retirar «{}» del clúster" to "Remove «{}» from the cluster",
        "Revalidación correcta: {} archivo(s) siguen vivos y verificados en el servidor." to "Revalidation correct: {} file(s) are still live and verified on the server.",
        "Revalidando {} archivo(s) antes de pedir el borrado a Android…" to "Revalidating {} file(s) before asking Android to delete…",
        "Revisadas {}, nuevas con GPS {}, sin GPS {}." to "Reviewed {}, new with GPS {}, without GPS {}.",
        "Revisar y liberar {} archivo(s)…" to "Review and free {} file(s)…",
        "Rutas más lentas (media): {}" to "Slowest routes (average): {}",
        "Se activará el histórico según los filtros actuales:\n{}\nSubirá por tandas solo con Wi-Fi y batería no baja si la automática está activada; también puedes pulsar «Sincronizar ahora». No se borra ningún original de este teléfono." to "Historical upload will turn on according to the current filters:\n{}\nIt will upload in batches only on Wi-Fi with battery not low if automatic upload is on; you can also tap «Sync now». No original on this phone is deleted.",
        "Se borrará el álbum «{}». Sus archivos se conservan en el Drive: solo desaparece la colección." to "Album «{}» will be deleted. Its files are kept in Drive: only the collection disappears.",
        "Se borrará este comentario de «{}»." to "This comment on «{}» will be deleted.",
        "Se borrará «{}» solo si está vacía." to "«{}» will be deleted only if it is empty.",
        "Se borrarán definitivamente {} de la papelera de NestStore. Solo afecta a la papelera: los archivos vivos no se tocan.{}\nEsta acción no se puede deshacer y no hay auto-purga: solo ocurre ahora, porque lo confirmas. Si otro archivo comparte el mismo contenido, el objeto físico se conserva. Los originales de este teléfono no se tocan." to "{} will be permanently deleted from the NestStore trash. It only affects the trash: live files are not touched.{}\nThis action cannot be undone and there is no auto-purge: it only happens now, because you confirm it. If another file shares the same content, the physical object is kept. Originals on this phone are not touched.",
        "Se encontró un NestStore distinto al fijado; no se envió ninguna credencial. Revisa que sea tu servidor. Métodos: {}." to "A different NestStore than the pinned one was found; no credential was sent. Check it is your server. Methods: {}.",
        "Se enviarán {} archivo(s) a la papelera. Podrás restaurarlos desde la vista Papelera." to "{} file(s) will be moved to trash. You can restore them from the Trash view.",
        "Se enviarán a la papelera {} del Drive de NestStore: todos, también los que no se ven con la búsqueda, carpeta o filtro actuales.\nEs un borrado lógico: no se libera espacio y podrás restaurarlo todo desde Galería → Papelera. No afecta a los originales de este teléfono ni a las copias externas ya confirmadas. Las carpetas se conservan." to "{} from the NestStore Drive will be moved to trash: all of them, including those not seen with the current search, folder or filter.\nIt is a logical deletion: no space is freed and you can restore everything from Gallery → Trash. It does not affect originals on this phone or already confirmed external backups. Folders are kept.",
        "Se esperaban 5 columnas y hay {}." to "5 columns were expected and there are {}.",
        "Se leyó el estado, pero no la lista de paquetes: {}" to "Status was read, but not the package list: {}",
        "Se moverán a la papelera lógica {} copia(s) repetida(s) ({} lógicos):" to "{} repeated backup(s) ({} logical) will be moved to the logical trash:",
        "Se muestran los {} mayores de {}; para el resto usa la selección por carpeta." to "The {} largest of {} are shown; for the rest use folder selection.",
        "Se pedirán a Android {} archivo(s) ({}) para {} en este teléfono. El diálogo final lo muestra el sistema; nada se borra en silencio." to "Android will be asked for {} file(s) ({}) to {} on this phone. The system shows the final dialog; nothing is deleted silently.",
        "Se quitará «#{}» de «{}»." to "«#{}» will be removed from «{}».",
        "Se quitarán {} archivo(s) de «{}». Los archivos se conservan en el Drive." to "{} file(s) will be removed from «{}». The files are kept in Drive.",
        "Se restaurarán {} de la papelera a su carpeta original.{}\nNo se toca ningún original de este teléfono." to "{} will be restored from trash to their original folder.{}\nNo original on this phone is touched.",
        "Se usará la automática{}." to "The automatic one will be used{}.",
        "Seleccionar carpeta {}" to "Select folder {}",
        "Selección: {} archivo(s) · {}" to "Selection: {} file(s) · {}",
        "Servidor {} · adaptador {} · API {}" to "Server {} · adapter {} · API {}",
        "Servidor {} · schema v{}" to "Server {} · schema v{}",
        "Servidor fijado: {}" to "Pinned server: {}",
        "Sigo en segundo plano sin espera: quedan {} archivos. {}" to "Continuing in the background without waiting: {} files left. {}",
        "Sigo subiendo: quedan {} archivos…" to "Still uploading: {} files left…",
        "Similares: {} imágenes con hash, umbral conservador ≤{}/64 (exactos aparte)" to "Similar: {} images with hash, conservative threshold ≤{}/64 (exact matches separate)",
        "Sin acceso a {}: revisa el permiso en Sincronización → Permisos." to "No access to {}: check the permission in Sync → Permissions.",
        "Sin análisis: {} (¿servidor anterior a 1.19.0?)" to "No analysis: {} (server older than 1.19.0?)",
        "Sin cambios en «{}»." to "No changes in «{}».",
        "Sin conexión con NestStore: {}" to "No connection to NestStore: {}",
        "Sin conexión con el servidor ({}). Comprueba que estés en la Wi-Fi de casa y NestStore encendido." to "No connection to the server ({}). Check you are on your home Wi-Fi and NestStore is on.",
        "Sin conexión · {} en caché ({} de {})" to "Offline · {} in cache ({} of {})",
        "Sin conexión · {} en caché ({}) · original {}" to "Offline · {} in cache ({}) · original {}",
        "Sin conexión: en caché offline ({}). No es copia de seguridad." to "Offline: in offline cache ({}). It is not a backup.",
        "Sin copia externa confirmada: {} archivo(s) · {}. Liberarlos dejaría una sola copia, la de NestStore." to "Without confirmed external backup: {} file(s) · {}. Freeing them would leave only one copy, the NestStore one.",
        "Sin copia externa: {} archivos." to "Without external backup: {} files.",
        "Sin respaldar: {} bytes." to "Unbacked: {} bytes.",
        "Sin resultados para «{}». Prueba con otro nombre." to "No results for «{}». Try another name.",
        "Sin álbumes para «{}»." to "No albums for «{}».",
        "Sincronización con {} error(es). {}" to "Sync with {} error(s). {}",
        "Sincronización pausada; quedan {} en cola." to "Sync paused; {} left in queue.",
        "Solo los permitidos ({})" to "Only allowed ones ({})",
        "Sube o baja cada archivo; el resto del álbum conserva su orden tras estos{}" to "Move each file up or down; the rest of the album keeps its order after these{}",
        "Subida automática activada{}" to "Automatic upload on{}",
        "Subiendo {} archivos en paralelo…" to "Uploading {} files in parallel…",
        "Subir archivos nuevos al álbum {}" to "Upload new files to album {}",
        "Tamaño de fotos {}. Tocar para elegir pequeña, mediana o grande. También con pinza." to "Photo size {}. Tap to choose small, medium or large. Also with pinch.",
        "Tanda terminada; sigo con los {} restantes sin espera…" to "Batch finished; continuing with the remaining {} without waiting…",
        "Throughput desde el arranque: {} req/min · errores {} %" to "Throughput since startup: {} req/min · errors {} %",
        "Tienes la v{}.\nTamaño: {}\n{}\nSe descargará desde el servidor y se verificará su SHA-256 y firma antes de abrir el instalador." to "You have v{}.\nSize: {}\n{}\nIt will download from the server and its SHA-256 and signature will be verified before opening the installer.",
        "Tipo sin miniatura: {}" to "Type without thumbnail: {}",
        "Toca un archivo para usarlo de portada{}" to "Tap a file to use it as cover{}",
        "Todos los móviles de {} perderán acceso al instante. Sus archivos no se borran." to "All of {}'s phones will lose access instantly. Their files are not deleted.",
        "Tokens Aurora v{} validados (contraste AA) sin filas rechazadas." to "Aurora tokens v{} validated (AA contrast) with no rejected rows.",
        "Tokens Aurora v{}: {} fila(s) rechazada(s), usando fallback seguro. Primera: línea {} · {}" to "Aurora tokens v{}: {} rejected row(s), using safe fallback. First: line {} · {}",
        "Traer «{}» a este servidor" to "Bring «{}» to this server",
        "Ubicación EXIF: {}" to "EXIF location: {}",
        "Unir el nodo {}… al clúster" to "Join node {}… to the cluster",
        "Usar {} como referencia de la comparación" to "Use {} as comparison reference",
        "Vas a marcar {} ({} archivos) como copiado fuera de NestStore sin verificación en este teléfono. Si esa copia no existe o está dañada, esos archivos quedarían con una sola copia real.\nNo borres los originales del teléfono ni dNestStore por esta confirmación." to "You are about to mark {} ({} files) as copied outside NestStore without verification on this phone. If that copy does not exist or is damaged, those files would be left with only one real copy.\nDo not delete the originals from the phone or NestStore because of this confirmation.",
        "Versión {} · actualización y diagnóstico" to "Version {} · updates and diagnostics",
        "Versión de CSV {} no soportada (máxima {}); se usa el fallback." to "CSV version {} not supported (maximum {}); the fallback is used.",
        "Versión instalada: {} ({}). Las nuevas versiones se publican en el servidor PocketServer y se instalan desde aquí." to "Installed version: {} ({}). New versions are published on the PocketServer server and installed from here.",
        "Visible una sola vez. En la misma Wi-Fi, con cabecera Authorization: Bearer …\n{}" to "Visible only once. On the same Wi-Fi, with Authorization: Bearer … header\n{}",
        "Vista actual {}. Tocar para cambiar entre lista y cuadrícula." to "Current view {}. Tap to switch between list and grid.",
        "Y {} carpeta(s) más ({} archivo(s) · {}), incluidas en «Todo lo no protegido»." to "And {} more folder(s) ({} file(s) · {}), included in «Everything unprotected».",
        "Ya existe una carpeta «{}» ahí." to "A folder «{}» already exists there.",
        "Ya subidos sin cambios: {} ({})." to "Already uploaded unchanged: {} ({}).",
        "Ya tienes la última versión publicada ({})." to "You already have the latest published version ({}).",
        "archivo-{}" to "file-{}",
        "autenticación rechazada (401) en {} con {}" to "authentication rejected (401) on {} with {}",
        "batería {}%{}" to "battery {}%{}",
        "carpeta {} {}" to "folder {} {}",
        "categoría {} {}" to "category {} {}",
        "categoría {} desactivada" to "category {} disabled",
        "categoría {}." to "category {}.",
        "está en {} álbumes ({})" to "is in {} albums ({})",
        "está en el álbum {}" to "is in album {}",
        "está en la carpeta principal «{}»" to "is in the main folder «{}»",
        "faltan réplicas de {} objetos" to "replicas missing for {} objects",
        "hash local {} % del tiempo" to "local hash {} % of the time",
        "identidad distinta a la fijada en {}; no se envió credencial" to "identity different from the pinned one at {}; no credential was sent",
        "payload /health inválido ({})" to "invalid /health payload ({})",
        "próximo intento aprox.: {}" to "next attempt approx.: {}",
        "próximo intento aprox.: en {} min" to "next attempt approx.: in {} min",
        "puede: {}" to "can: {}",
        "quedan {}: continúa sin espera en la siguiente tanda" to "{} left: continues without waiting in the next batch",
        "réplicas completas (×{})" to "replicas complete (×{})",
        "réplicas ×{}" to "replicas ×{}",
        "servicio rechazado en {}: declara '{}'{} (esperado neststore o redmi-drive)" to "service rejected at {}: declares '{}'{} (expected neststore or redmi-drive)",
        "sin respuesta /health en {}: {}" to "no /health response at {}: {}",
        "tamaño descargado {} bytes, esperado {} bytes" to "downloaded size {} bytes, expected {} bytes",
        "todas salvo {} carpeta(s)" to "all except {} folder(s)",
        "«{}» ({}) irá a la papelera lógica. Podrás restaurarlo." to "«{}» ({}) will go to the logical trash. You can restore it.",
        "«{}» dejará de poder descargarse con este enlace." to "«{}» will no longer be downloadable with this link.",
        "«{}» dejará de verse en la galería. Podrás restaurarlo desde la papelera." to "«{}» will stop showing in the gallery. You can restore it from trash.",
        "«{}» pesa {} y supera el límite de descarga para generar la miniatura ({}). La miniatura se generará automáticamente si vuelves a subir este archivo desde el teléfono (se detecta como duplicado y no se resube el original)." to "«{}» is {} and exceeds the download limit to generate the thumbnail ({}). The thumbnail will be generated automatically if you upload this file again from the phone (it is detected as a duplicate and the original is not re-uploaded).",
        "«{}» saldrá de «{}». El archivo se conserva en el Drive." to "«{}» will leave «{}». The file is kept in Drive.",
        "«{}» se purgará de NestStore y no podrá restaurarse. Si otro archivo comparte el mismo contenido, el objeto físico se conserva." to "«{}» will be purged from NestStore and cannot be restored. If another file shares the same content, the physical object is kept.",
        "Álbum {}, {}, {} archivos{}. Pulsación larga para opciones." to "Album {}, {}, {} files{}. Long-press for options.",
        "Álbum {}. {}. {} archivos." to "Album {}. {}. {} files.",
        "Álbum {}. Tocar para abrir o quitar." to "Album {}. Tap to open or remove.",
        "Álbum creado con {} archivos." to "Album created with {} files.",
        "Álbum inteligente «{}» creado." to "Smart album «{}» created.",
        "Álbum «{}» (este álbum)" to "Album «{}» (this album)",
        "Álbum «{}» · {} archivos · {}" to "Album «{}» · {} files · {}",
        "Índice de texto: {}" to "Text index: {}",
        "Última acción: {}" to "Last action: {}",
        "Última sincronización {} ({}):" to "Last sync {} ({}):",
        "Última sincronización {}:" to "Last sync {}:",
        "Último descubrimiento {}: encontrado por {} en {} en {} s{}" to "Last discovery {}: found by {} at {} in {} s{}",
        "Último descubrimiento {}: no encontrado en {} s{}" to "Last discovery {}: not found in {} s{}",
        "Último escaneo {}: {} candidatos," to "Last scan {}: {} candidates,",
        "• {} {} · cuota {}\nArchivos en plan: {}, fuera por cuota: {}." to "• {} {} · quota {}\nFiles in plan: {}, out by quota: {}.",
        "• {}: sin trabajo registrado" to "• {}: no recorded work",
        "• Zona {}, {}: {} fotos" to "• Area {}, {}: {} photos",
        "• … y {} carpeta(s) más" to "• … and {} more folder(s)",
        "• … y {} formato(s) más" to "• … and {} more format(s)",
        "• …y {} más." to "• …and {} more.",
        "⚠ {} de la selección ({}) no tienen copia externa confirmada: tras liberar quedará una sola copia, la de NestStore." to "⚠ {} of the selection ({}) have no confirmed external backup: after freeing, only one copy will remain, the NestStore one.",
        // -- Servidor: fiabilidad mostrada --
        "Batería al {}% sin cargar" to "Battery at {}% not charging",
        "Temperatura {} °C" to "Temperature {} °C",
        // -- Residual auditoría ampliada --
        "{} archivos · {} de {}" to "{} files · {} of {}",
        "{} archivos · {} físicos" to "{} files · {} physical",
        "{} no se pudieron leer y se omitieron." to "\n{} could not be read and were skipped.",
        "{} no se pudieron leer." to " {} could not be read.",
        "({} de {})" to " ({} of {})",
        "(aviso a partir de {})" to " (warning from {})",
        "de {} de cuota ({} %)" to " of {} quota ({} %)",
        "· {} de {}" to " · {} of {}",
        "· standby en {}" to " · standby on {}",
        "/health HTTP {} en {}" to "/health HTTP {} at {}",
        "Calculando SHA-256 de {}…" to "Calculating SHA-256 of {}…",
        "Contraste AA insuficiente en {}/{} ({}); se usa el fallback." to "Insufficient AA contrast in {}/{} ({}); the fallback is used.",
        "Derivados en cola: {} · procesados {} · media {} ms{}" to "Derivatives queued: {} · processed {} · average {} ms{}",
        "El comentario supera {} caracteres." to "The comment exceeds {} characters.",
        "En el Drive: {}." to "In Drive: {}.",
        "Espacio usado en {}" to "Space used in {}",
        "Esperando a NestStore en tu Wi-Fi. {}" to "Waiting for NestStore on your Wi-Fi. {}",
        "Etiquetas de «{}»" to "Tags of «{}»",
        "Fechas originales: {} actualizados, {} ya correctos, {} no encontrados en el servidor" to "Original dates: {} updated, {} already correct, {} not found on the server",
        "Formatos de {}" to "Formats of {}",
        "Formatos de {}…" to "Formats of {}…",
        "Formatos de {} ({} excluidos)…" to "Formats of {} ({} excluded)…",
        "Formatos permitidos: {}" to "Allowed formats: {}",
        // Resumen carpetas locales (captura v1.47.5): segmentos sin «·»
        // inicial y variantes completas del scaffold de filtros.
        "{} carpeta(s) activa(s)" to "{} active folder(s)",
        "{} excluida(s)" to "{} excluded",
        "{} incluida(s) puntual(es)" to "{} one-off included",
        "ninguna carpeta activa" to "no active folders",
        "sin carpetas excluidas" to "no excluded folders",
        "Solo elegidas · {} carpeta(s) activa(s) · {} excluida(s)" to "Only selected · {} active folder(s) · {} excluded",
        "Solo elegidas · {} carpeta(s) activa(s)" to "Only selected · {} active folder(s)",
        "Solo elegidas · ninguna carpeta activa · {} excluida(s)" to "Only selected · no active folders · {} excluded",
        "Solo elegidas · ninguna carpeta activa" to "Only selected · no active folders",
        "Todas excepto… · {} excluida(s) · {} incluida(s) puntual(es)" to "All except… · {} excluded · {} one-off included",
        "Todas excepto… · {} excluida(s)" to "All except… · {} excluded",
        "Todas excepto… · sin carpetas excluidas · {} incluida(s) puntual(es)" to "All except… · no excluded folders · {} one-off included",
        "Todas excepto… · sin carpetas excluidas" to "All except… · no excluded folders",
        "Carpetas locales, {}. Sección desplegada; toca para plegar." to "Local folders, {}. Section expanded; tap to collapse.",
        "Carpetas locales, {}. Sección plegada; toca para desplegar la lista de carpetas." to "Local folders, {}. Section collapsed; tap to expand the folder list.",
        "Carpetas: {}. Categorías: {}. Formatos: {}." to "Folders: {}. Categories: {}. Formats: {}.",
        "todas las carpetas" to "all folders",
        "todas salvo {} carpeta(s)" to "all except {} folder(s)",
        "ninguna carpeta elegida" to "no folders selected",
        "{} carpeta(s) elegida(s)" to "{} selected folder(s)",
        "sin formatos excluidos" to "no excluded formats",
        "excluidos: {}" to "excluded: {}",
        "Histórico: no incluido (solo archivos nuevos)." to "Historical: not included (new files only).",
        "Histórico incluido: {} (por tandas; puedes pausarlo abajo)." to "Historical included: {} (in batches; you can pause it below).",
        // Sensores (v1.47.6)
        "Ver sensores" to "View sensors",
        "Estado del móvil servidor en tiempo real." to "Live status of the server phone.",
        "Estado del móvil servidor: batería, temperatura, almacenamiento, RAM, tiempo encendido y carga." to "Server phone status: battery, temperature, storage, RAM, uptime and load.",
        "Actualizar sensores" to "Refresh sensors",
        "Leyendo sensores del servidor…" to "Reading server sensors…",
        "Batería: {}" to "Battery: {}",
        "Temperatura: {}" to "Temperature: {}",
        "Almacenamiento: {}" to "Storage: {}",
        "Memoria RAM: {}" to "RAM: {}",
        "Wi-Fi: {}" to "Wi-Fi: {}",
        "Tiempo encendido: {}" to "Uptime: {}",
        "Carga del sistema: {}" to "System load: {}",
        "no lo expone el servidor" to "not exposed by the server",
        "no consta (el sistema no lo expone sin root)" to "unknown (the system does not expose it without root)",
        "no consta" to "unknown",
        "cargando" to "charging", "descargando" to "discharging",
        "carga completa" to "fully charged",
        "sin cargar" to "not charging",
        "Almacenamiento: {} libres de {}" to "Storage: {} free of {}",
        "Memoria RAM: {} libres de {}" to "RAM: {} free of {}",
        "Carga del sistema: {} · {} núcleos" to "System load: {} · {} cores",
        "Pulsa «Ver sensores» para leer el estado del servidor." to "Tap «View sensors» to read the server status.",
        "Estado del móvil servidor: batería, temperatura, almacenamiento, RAM, tiempo encendido y carga. Lo que el sistema no expone sin root se muestra como «no consta», sin inventar valores." to "Server phone status: battery, temperature, storage, RAM, uptime and load. Anything the system does not expose without root shows as unknown, with no invented values.",
        "No se pudieron leer los sensores: {}. Comprueba que estás en casa (Wi-Fi) y pulsa «Ver sensores» para reintentar." to "Could not read the sensors: {}. Check you are at home (Wi-Fi) and tap «View sensors» to retry.",
        "el servidor no ofrece el servicio Sensores" to "the server does not offer the Sensors service",
        "{}: servicio abierto y respondiendo · {} elemento(s)." to "{}: service open and responding · {} item(s).",
        "{}: servicio abierto y respondiendo." to "{}: service open and responding.",
        "Generando miniatura de {}…" to "Generating thumbnail of {}…",
        "Leyendo hashes vivos de NestStore… {}" to "Reading live hashes from NestStore… {}",
        "Miniatura de {}: {}" to "Thumbnail of {}: {}",
        "Mover «{}» al mejor nodo" to "Move «{}» to the best node",
        "NestStore encontrado en {}; sincronizando…" to "NestStore found at {}; syncing…",
        "No se pudo abrir el PDF: {}" to "Could not open the PDF: {}",
        "No se pudo abrir el selector de destino: {}" to "Could not open the destination picker: {}",
        "No se pudo cargar el orden: {}" to "Could not load the order: {}",
        "No se pudo exportar el tema: {}" to "Could not export the theme: {}",
        "No se pudo generar la miniatura: {}" to "Could not generate the thumbnail: {}",
        "No se pudo obtener el recuento: {}" to "Could not get the count: {}",
        "No se pudo: {}" to "Could not: {}",
        "Paso {} de {} · {}" to "Step {} of {} · {}",
        "Perfil {} ({}): concurrencia {} · subidas en paralelo {} · parada idle {} min" to "Profile {} ({}): concurrency {} · parallel uploads {} · idle stop {} min",
        "Permiso en {}" to "Permission on {}",
        "Plan en seco, cuota {} bytes:\n{}\n{}" to "Dry-run plan, quota {} bytes:\n{}\n{}",
        "Quitado de favoritos: {}" to "Removed from favourites: {}",
        "Quitado de «{}»." to "Removed from «{}».",
        "Quitados {} fallidos de la cola." to "Removed {} failed from the queue.",
        "Recalculando SHA-256 de {}…" to "Recalculating SHA-256 of {}…",
        "Retirar «{}» (ya evacuado)" to "Remove «{}» (already evacuated)",
        "Revocar dispositivos de {}" to "Revoke {}'s devices",
        "Se recomienda conservar «{}»" to "Keeping «{}» is recommended",
        "Vista previa de {}" to "Preview of {}",
        "Vista previa de {} ({}, {})" to "Preview of {} ({}, {})",
        "Ya estaban en «{}»." to "They were already in «{}».",
        "caduca en {} h" to "expires in {} h",
        "caduca en {} min" to "expires in {} min",
        "en {}" to "in {}",
        "error de red en stats en {}" to "network error in stats at {}",
        "libres {} de {}" to "free {} of {}",
        "miniatura de {}" to "thumbnail of {}",
        "stats HTTP {} en {}" to "stats HTTP {} at {}",
        "timeout /health en {} tras {} ms{}" to "timeout /health at {} after {} ms{}",
        "• WorkManager: no se pudo consultar ({})" to "• WorkManager: could not query ({})",
        // -- Auditoría i18n Sync/Reliability/logs (v1.54) --
        "{} · parcial: subcarpetas con regla propia" to "{} · partial: subfolders with their own rule",
        "Añadidos a «{}»: {} ({} ya estaban)" to "Added to «{}»: {} ({} were already there)",
        "Última sincronización {}: {}" to "Last sync {}: {}",
        "Carpeta: {}" to "Folder: {}",
        "Álbum: {}" to "Album: {}",
        "Fecha original: {}" to "Original date: {}",
        "Fecha de subida: {}" to "Upload date: {}",
        "Tamaño: {}" to "Size: {}",
        "Etiqueta: {}" to "Tag: {}",
        "Sube o baja cada archivo; el resto del álbum conserva su orden tras estos ({} de {} cargados)." to "Move each file up or down; the rest of the album keeps its order after these ({} of {} loaded).",
        "Toca un archivo para usarlo de portada (primeros {} de {})." to "Tap a file to use it as the cover (first {} of {}).",
        "Se usará la automática («{}»)." to "The automatic one will be used («{}»).",
        "Portada {}" to "Cover {}",
        "Subir {}" to "Move {} up",
        "Bajar {}" to "Move {} down",
        "Conservar {}" to "Keep {}",
        "Conservar: {} · A papelera: {} ({} lógicos)" to "Keep: {} · To trash: {} ({} logical)",
        "Abrir recuerdo {}" to "Open memory {}",
        "Abriendo «{}»…" to "Opening «{}»…",
        "Álbum creado con {}" to "Album created with {}",
        "Sonando: {}" to "Now playing: {}",
        "{} · {} pistas · {}" to "{} · {} tracks · {}",
        "{}: {} pistas." to "{}: {} tracks.",
        "{} · solo lectura" to "{} · read-only",
        "Guardado como versión {}" to "Saved as version {}",
        "{} (este)" to "{} (this one)",
        "batería {}%" to "battery {}%",
        "Descarga verificada en este teléfono: {} ({}), SHA-256 {}… correcto." to "Verified download on this phone: {} ({}), SHA-256 {}… correct.",
        "Descarga verificada en este teléfono: {}, SHA-256 {}… correcto." to "Verified download on this phone: {}, SHA-256 {}… correct.",
        "{} archivos · {} de {} · última actualización {}" to "{} files · {} of {} · last updated {}",
        "{} archivos · {} de {} · sin actualizar todavía" to "{} files · {} of {} · not updated yet",
        "Límite: {} · {} fuera de caché (LRU)" to "Limit: {} · {} evicted from cache (LRU)",
        "No se pudieron cargar las carpetas: {}. Puedes subir a la raíz igualmente." to "The folders could not be loaded: {}. You can still upload to the root.",
        "No se pudieron cargar los álbumes: {}. Puedes seguir sin álbum o con «{}»." to "The albums could not be loaded: {}. You can continue without an album or with «{}».",
        "No se pudieron cargar los álbumes: {}. Puedes seguir sin álbum." to "The albums could not be loaded: {}. You can continue without an album.",
        "No se pudieron cargar los álbumes. Puedes seguir sin álbum o con «{}»." to "The albums could not be loaded. You can continue without an album or with «{}».",
        "• {} → {} — subido" to "• {} → {} — uploaded",
        "• {} → {} — en cola" to "• {} → {} — queued",
        "• {} → {} — subiendo" to "• {} → {} — uploading",
        "• {} → {} — subiendo {} %" to "• {} → {} — uploading {} %",
        "• {} → {} — error: {}" to "• {} → {} — error: {}",
        "• [{}] {} — subida ({})" to "• [{}] {} — uploaded ({})",
        "• [{}] {} — subiendo ({})" to "• [{}] {} — uploading ({})",
        "• [{}] {} — pendiente ({})" to "• [{}] {} — pending ({})",
        "• [{}] {} — error: {} ({})" to "• [{}] {} — error: {} ({})",
        "Álbum {}. {}. {} {} archivos." to "Album {}. {}. {} {} files.",
        "{} · {} · {} · recomendada conservar" to "{} · {} · {} · recommended to keep",
        "{} · {} · {} · distancia {}" to "{} · {} · {} · distance {}",
        "{} · {} · {} · distancia {} · {} copias exactas" to "{} · {} · {} · distance {} · {} exact copies",
        "{} · {} · {} · recomendada conservar · {} copias exactas" to "{} · {} · {} · recommended to keep · {} exact copies",
        "Subiendo {} · {}/{}" to "Uploading {} · {}/{}",
        "Última subida {}" to "Last upload {}",
        "bulk {}" to "bulk {}",
        "Seleccionar {}" to "Select {}",
        "NestStore encontrado por {} en {} (servidor v{})." to "NestStore found by {} at {} (server v{}).",
        "timeout /health en {} tras {} ms ({} intentos)" to "timeout /health at {} after {} ms ({} attempts)",
        "servicio rechazado en {}: declara '{}' (esperado neststore o redmi-drive)" to "service rejected at {}: declares '{}' (expected neststore or redmi-drive)",
        "servicio rechazado en {}: declara '{}' sin server_id (esperado neststore o redmi-drive)" to "service rejected at {}: declares '{}' without server_id (expected neststore or redmi-drive)",
        "{} subidos, {} ya existían, {} sin cambios, {} con error, quedan {}, {} omitidos por filtros." to "{} uploaded, {} already existed, {} unchanged, {} with errors, {} left, {} skipped by filters.",
        "{} subidos, {} ya existían, {} sin cambios, {} con error, quedan {}." to "{} uploaded, {} already existed, {} unchanged, {} with errors, {} left.",
        "{} subidos, {} ya existían, {} sin cambios, {} con error, {} omitidos por filtros." to "{} uploaded, {} already existed, {} unchanged, {} with errors, {} skipped by filters.",
        "Calculando SHA-256 de {}… ({}/{})" to "Calculating SHA-256 of {}… ({}/{})",
        "Recalculando SHA-256 de {}… ({}/{})" to "Recalculating SHA-256 of {}… ({}/{})",
        "Por tipo: {}" to "By type: {}",
        "Por fecha: {}" to "By date: {}",
        "Imagen {} ({})" to "Image {} ({})",
        "Vídeo {} ({})" to "Video {} ({})",
        "Audio {} ({})" to "Audio {} ({})",
        "PDF {} ({})" to "PDF {} ({})",
        "Comprimido {} ({})" to "Archive {} ({})",
        "Hoja de cálculo {} ({})" to "Spreadsheet {} ({})",
        "Presentación {} ({})" to "Presentation {} ({})",
        "Documento {} ({})" to "Document {} ({})",
        "Texto {} ({})" to "Text {} ({})",
        "Archivo {} ({})" to "File {} ({})",
        "Últimos 30 días {} ({})" to "Last 30 days {} ({})",
        "31–90 días {} ({})" to "31–90 days {} ({})",
        "91 días – 1 año {} ({})" to "91 days – 1 year {} ({})",
        "Más de 1 año {} ({})" to "Over 1 year {} ({})",
        "Sin fecha {} ({})" to "No date {} ({})",
        "Fechas: {} – {}" to "Dates: {} – {}",
        "Favoritos: {} · {} · Recientes: {} · {}" to "Favourites: {} · {} · Recent: {} · {}",
        "Escaneo terminado: {} liberable(s) verificado(s) en el servidor de {} archivo(s) visibles en el teléfono ({} según tus filtros, {} omitido(s) por filtros)." to "Scan finished: {} verified freeable on the server of {} visible file(s) on the phone ({} by your filters, {} skipped by filters).",
        "Escaneo terminado: {} liberable(s) verificado(s) en el servidor de {} archivo(s) visibles en el teléfono ({} según tus filtros)." to "Scan finished: {} verified freeable on the server of {} visible file(s) on the phone ({} by your filters).",
        "Espacio estimado liberado: {}." to "Estimated space freed: {}.",
        "Espacio estimado a liberar: {}. El borrado es definitivo en este teléfono: la única copia restante será la de NestStore (sin backup externo en parte de la selección)." to "Estimated space to free: {}. Deletion is permanent on this phone: the only remaining copy will be the NestStore one (no external backup for part of the selection).",
        "Espacio estimado a liberar: {}. El borrado es definitivo en este teléfono: la única copia restante será la de NestStore y su copia externa confirmada." to "Estimated space to free: {}. Deletion is permanent on this phone: the only remaining copy will be the NestStore one and its confirmed external backup.",
        "Entiendo el resumen y que la copia que queda es la de NestStore, sin backup externo en parte de la selección." to "I understand the summary and that the remaining copy is the NestStore one, with no external backup for part of the selection.",
        "Entiendo el resumen y que la copia que queda es la de NestStore." to "I understand the summary and that the remaining copy is the NestStore one.",
        "{} archivo(s) · {} · seleccionados {} · {} protegido(s)" to "{} file(s) · {} · {} selected · {} protected",
        "{} archivo(s) · {} · seleccionados {}" to "{} file(s) · {} · {} selected",
        "Estos archivos salen de la selección y NO se tocarán:\n{}" to "These files leave the selection and will NOT be touched:\n{}",
        "• {}: {}." to "• {}: {}.",
        "Releyendo hashes vivos… {}" to "Re-reading live hashes… {}",
        "No se ha borrado nada ({})." to "Nothing was deleted ({}).",
        "Algunos archivos (p. ej. documentos) no aceptan papelera. Puedes cambiar a borrado definitivo y repetir la revisión completa." to "Some files (e.g. documents) do not accept the trash. You can switch to permanent deletion and repeat the full review.",
        "Último descubrimiento {}: encontrado por {} en {} en {} s (prueba sin última URL)." to "Last discovery {}: found by {} at {} in {} s (test without last URL).",
        "Último descubrimiento {}: encontrado por {} en {} en {} s." to "Last discovery {}: found by {} at {} in {} s.",
        "Último descubrimiento {}: no encontrado en {} s (prueba sin última URL)." to "Last discovery {}: not found in {} s (test without last URL).",
        "Último descubrimiento {}: no encontrado en {} s." to "Last discovery {}: not found in {} s.",
        "{}: {} ({} candidato, {} fallos, {} s)" to "{}: {} ({} candidate, {} failures, {} s)",
        "{}: {} ({} candidatos, {} fallos, {} s)" to "{}: {} ({} candidates, {} failures, {} s)",
        "Última automática: {}" to "Last automatic: {}",
        "Última manual: {}" to "Last manual: {}",
        "Último cambio MediaStore detectado: {}" to "Last MediaStore change detected: {}",
        "Restricciones ahora: {}" to "Restrictions now: {}",
        "sin registro en esta versión." to "no record in this version.",
        "todavía ninguno." to "none yet.",
        "ninguna; puede sincronizar por Wi-Fi." to "none; it can sync over Wi-Fi.",
        "• {}: {} (intentos: {}); {}" to "• {}: {} (attempts: {}); {}",
        "• {}: {} (intentos: {})" to "• {}: {} (attempts: {})",
        "• {}: {}; {}" to "• {}: {}; {}",
        "• {}: {}" to "• {}: {}",
        "foto nueva" to "new photo",
        "watcher MediaStore" to "MediaStore watcher",
        "próximo intento: en cuanto Android lo permita" to "next attempt: as soon as Android allows",
        "{} · {} · {}: {}" to "{} · {} · {}: {}",
        "Fecha: {}\nDónde: {}\nError: {}" to "Date: {}\nWhere: {}\nError: {}",
        "hilo {}" to "thread {}",
        "el servidor no ofrece el servicio {}" to "the server does not offer the {} service",
        "Hablando en el móvil servidor · {} en cola" to "Speaking on the server phone · {} queued",
        "{} mensaje(s) en cola" to "{} message(s) queued",
        "Último aviso: {}" to "Last notice: {}",
        "Listo para hablar por el altavoz del servidor · volumen {} de 100" to "Ready to speak on the server speaker · volume {} of 100",
        "Velocidad: {} palabras por minuto" to "Speed: {} words per minute",
        "Tono: {} de 99" to "Pitch: {} of 99",
        "Volumen del servicio: {} de 100" to "Service volume: {} of 100",
        "No se pudo ajustar el volumen. {}" to "Could not adjust the volume. {}",
        "No se pudo leer el Asistente. {}" to "Could not read the Assistant. {}",
        "Respuesta en {} segundos" to "Answer in {} seconds",
        "El asistente no respondió. {}" to "The assistant did not respond. {}",
        "No se pudo leer la respuesta. {}" to "Could not read the answer. {}",
        "No se pudo descargar el modelo. {}" to "Could not download the model. {}",
        "{} núcleos" to "{} cores",
        "No se pudo confirmar: {}" to "Could not confirm: {}",
        "Descarga verificada (tamaño y SHA-256 correctos): {}\nTodavía NO está confirmado: cópialo fuera de NestStore (disco/PC/nube) y luego pulsa «Confirmar copia externa»." to "Verified download (correct size and SHA-256): {}\nIt is NOT confirmed yet: copy it outside NestStore (disk/PC/cloud) and then tap “Confirm external backup”.",
        "{} % ({} de {})" to "{} % ({} of {})",
        "Archivos de {}" to "Files from {}",
        "Álbum {}. {}. {}" to "Album {}. {}. {}",
        "{} archivos · {} · último {}" to "{} files · {} · last {}",
        "{} grupos duplicados · {} copias redundantes ({} lógicos)" to "{} duplicate groups · {} redundant copies ({} logical)",
        "Papelera de más de {} días: {} archivos ({})" to "Trash older than {} days: {} files ({})",
        "Se borrará solo la caché local de este teléfono ({}). Los originales de NestStore no se tocan." to "Only this phone's local cache will be deleted ({}). NestStore originals are not touched.",
        " · recomendada conservar" to " · recommended to keep",
        "Abrir {}" to "Open {}",
        "Subiendo {} · {}/{}Última subida {}" to "Uploading {} · {}/{}Last upload {}",
        "Cargando… {}" to "Loading… {}",
        "Álbum {}, {}, {} archivos" to "Album {}, {}, {} files",
        "{}. Pulsación larga para opciones." to "{}. Long-press for options.",
        "Marcados favoritos: {}" to "Marked as favourites: {}",
        "Movidos a {}: {}" to "Moved to {}: {}",
        "Copia externa: confirmada el {}" to "External backup: confirmed on {}",
        "Restaurado: {}" to "Restored: {}",
        "Aceptar «{}»" to "Accept «{}»",
        "Etiqueta «{}» aceptada." to "Tag «{}» accepted.",
        "Rechazar «{}»" to "Reject «{}»",
        "Movido a {}" to "Moved to {}",
        "Compartir {}" to "Share {}",
        "red disponible" to "network available",
        "Progreso aquí al volver a Ajustes." to "Progress here when you return to Settings.",
        "No se pudo leer el progreso: {} (¿servidor anterior a {}?)" to "Could not read progress: {} (server older than {}?)",
        "Hashes calculados en el servidor: {} Revisa Galería → Limpieza → Similares." to "Hashes computed on the server: {} Check Gallery → Cleanup → Similar.",
        " · incluye existentes" to " · includes existing",
        "Leyendo carpetas de NestStore…" to "Reading NestStore folders…",
        "Opcional: dónde vivirá el archivo. Sin cambiar nada se sube a la raíz y se añade a «{}»." to "Optional: where the file will live. Without changing anything it uploads to the root and is added to «{}».",
        "Dónde vivirá el archivo. Después puedes elegir un álbum (colección lógica) si quieres." to "Where the file will live. Afterwards you can choose an album (logical collection) if you want.",
        "No se pudieron cargar las carpetas: {}" to "Folders could not be loaded: {}",
        "{}. Puedes subir a la raíz igualmente." to "{}. You can still upload to the root.",
        "El archivo vivirá en {} Si eliges álbum, al terminar de subirse se añadirá también a esa colección y se verá dentro del álbum." to "The file will live in {} If you choose an album, when the upload finishes it will also be added to that collection and shown inside the album.",
        "No se pudieron cargar los álbumes: {}" to "Albums could not be loaded: {}",
        "{}. Puedes seguir sin álbum" to "{}. You can continue without an album",
        "este álbum" to "this album",
        "Subido: {} ({} archivos)" to "Uploaded: {} ({} files)",
        "Subido: {}" to "Uploaded: {}",
        "Enviado a la papelera: {}" to "Moved to trash: {}",
        "Borrado definitivamente: {}" to "Permanently deleted: {}",
        "Movido de carpeta: {}" to "Moved from folder: {}",
        "Añadido a álbum: {}" to "Added to album: {}",
        "Descarga por enlace temporal: {}" to "Download via temporary link: {}",
        "Todo a la papelera ({} archivos)" to "Everything to trash ({} files)",
        "Limpieza a papelera: {}" to "Cleanup to trash: {}",
        "{}: {} ({} archivos)" to "{}: {} ({} files)",
        "… ({} en total)" to "… ({} in total)",
    )

    /** Frases largas distintivas en texto compuesto (orden: largas). */
    private val UI_FRAGMENTS: List<Pair<String, String>> = listOf(
        "Azul profundo sobre neutros fríos." to
            "Deep blue on cool neutrals.",
        "Azul verdoso y cian, como agua clara." to
            "Teal and cyan, like clear water.",
        "Verde y salvia, tranquilo para fotos." to
            "Green and sage, calm for photos.",
        "Coral cálido con fondo ciruela." to
            "Warm coral on a plum background.",
        "Paleta " to "Palette ",
        "Océano" to "Ocean", "Bosque" to "Forest",
        "Atardecer" to "Sunset",
        "Predeterminada" to "Default",
        " Activada." to " On.", " Activado." to " On.",
        "sin backup externo" to "without external backup",
        "copia externa confirmada" to "confirmed external backup",
        "en la papelera" to "in the trash",
        "a la papelera" to "to the trash",
        "de la papelera" to "from the trash",
        "en este teléfono" to "on this phone",
        "en el servidor" to "on the server",
        "del servidor" to "from the server",
        "con el servidor" to "with the server",
        "en la Wi-Fi de casa" to "on your home Wi-Fi",
        "solo con Wi-Fi" to "Wi-Fi only",
        "solo Wi-Fi" to "Wi-Fi only",
        "no se ha borrado nada" to "nothing was deleted",
        "no se borrará nada" to "nothing will be deleted",
        "se conservan" to "are kept",
        "los archivos se conservan" to "the files are kept",
        "pulsa para" to "tap to",
        "toca para" to "tap to",
        "desplázate para cargar más" to "scroll to load more",
        "por fecha de subida" to "by upload date",
        "por fecha original" to "by original date",
        "fecha de captura" to "capture date",
        "frase maestra" to "master passphrase",
        "este dispositivo" to "this device",
        "dispositivos emparejados" to "paired devices",
        "actualización disponible" to "update available",
        "sin conexión" to "offline",
        "en curso" to "in progress",
        "ya existía" to "already existed",
        "deduplicado" to "deduplicated",
        "almacenado" to "stored",
        "revocado" to "revoked",
        "activado" to "on",
        "desactivado" to "off",
        "activada" to "on",
        "desactivada" to "off"
    ).sortedByDescending { it.first.length }

    /** Diccionario exacto ES->EN de UI hardcodeada (v1.47). */
    private val UI_ES_EN: Map<String, String> = mapOf(
        // Voz + Asistente v1.51.2
        "Voz" to "Voice",
        "Asistente" to "Assistant",
        "Texto y efectos por el altavoz del móvil servidor." to
            "Text and effects on the server phone speaker.",
        "LLM ligero local en el móvil servidor." to
            "Lightweight local LLM on the server phone.",
        "Escribe un texto y sonará en el altavoz del móvil servidor. Inserta efectos con botones, como [ding] o 🔔; son sintetizados y libres." to
            "Write text and it will play on the server phone speaker. Insert effects with the buttons, such as [ding] or 🔔; they are synthesized and free.",
        "Leyendo estado de Voz…" to "Reading Voice status…",
        "Escribe lo que debe decir el servidor…" to
            "Write what the server should say…",
        "Hablar en el servidor" to "Speak on the server",
        "Aplicar volumen" to "Apply volume",
        "Probar volumen" to "Test volume",
        "Silencio" to "Mute",
        "Servicio en silencio" to "Service muted",
        "Volumen del servicio: silencio" to "Service volume: muted",
        "El volumen es solo de este servicio en el servidor; no cambia el volumen general del móvil." to "Volume applies only to this service on the server; it does not change the phone's overall volume.",
        "España (tipo Loquendo)" to "Spain (Loquendo-like)",
        "España clara" to "Spain clear",
        "España femenina" to "Spain female",
        "España grave" to "Spain deep",
        "Voz libre eSpeak NG con acento de España; «tipo Loquendo» imita el estilo, no es Loquendo." to "Free eSpeak NG voice with a Spain accent; “Loquendo-like” imitates the style, it is not Loquendo.",
        "Parar y vaciar cola" to "Stop and clear queue",
        "Actualizar estado de Voz" to "Refresh Voice status",
        "Motor de voz no disponible en el servidor. Instala espeak y pulseaudio en Termux." to
            "Voice engine unavailable on the server. Install espeak and pulseaudio in Termux.",
        "Listo para hablar por el altavoz del servidor" to
            "Ready to speak on the server speaker",
        "No se pudo leer Voz. {}" to "Could not read Voice. {}",
        "Enviando al altavoz del servidor…" to
            "Sending to the server speaker…",
        "En cola para sonar en el móvil servidor" to
            "Queued to play on the server phone",
        "No se pudo hablar. {}" to "Could not speak. {}",
        "Voz parada y cola vacía" to "Voice stopped and queue cleared",
        "No se pudo parar. {}" to "Could not stop. {}",
        "LLM ligero Qwen3-0.6B en el móvil servidor, sin nube. Útil para respuestas cortas; no es un modelo grande." to
            "Lightweight Qwen3-0.6B LLM on the server phone, no cloud. Useful for short answers; it is not a large model.",
        "Leyendo estado del Asistente…" to
            "Reading Assistant status…",
        "Pregunta algo al asistente…" to "Ask the assistant something…",
        "Preguntar al asistente" to "Ask the assistant",
        "Leer la respuesta en el servidor" to
            "Read the answer on the server",
        "Descargar modelo del asistente" to
            "Download assistant model",
        "Actualizar estado del Asistente" to
            "Refresh Assistant status",
        "Descargando modelo Qwen3-0.6B…" to
            "Downloading Qwen3-0.6B model…",
        "Falta llama.cpp en Termux: pkg install llama-cpp" to
            "llama.cpp is missing in Termux: pkg install llama-cpp",
        "Modelo no instalado. Descarga 462 MiB una vez; después funciona sin nube." to
            "Model not installed. Download 462 MiB once; then it works without the cloud.",
        "Listo: Qwen3-0.6B local · medido en Redmi 10C a 20,8 tokens por segundo" to
            "Ready: local Qwen3-0.6B · measured on Redmi 10C at 20.8 tokens per second",
        "Tú" to "You",
        "Escribe una pregunta primero." to "Write a question first.",
        "Pensando en el móvil servidor…" to
            "Thinking on the server phone…",
        "Respuesta lista" to "Answer ready",
        "Todavía no hay respuesta que leer." to
            "There is no answer to read yet.",
        "Leyendo la respuesta en el móvil servidor" to
            "Reading the answer on the server phone",
        "Abrir Voz" to "Open Voice",
        "Abrir Asistente" to "Open Assistant",
        "Instalar Voz" to "Install Voice",
        "Instalar Asistente" to "Install Assistant",
        // Notas v1.49.0 + histórico reconciliado
        "Guardar nota" to "Save note",
        "Enlace de emparejamiento NestStore" to
            "NestStore pairing link",
        "Fijar servidor" to "Pin this server",
        "Ese enlace es de otro servidor distinto al fijado: no se cambia nada." to
            "That link is for a different server than the pinned one: nothing was changed.",
        "Actualizar notas" to "Refresh notes",
        "Escribe una nota…" to "Write a note…",
        "Cargando notas…" to "Loading notes…",
        "Leyendo notas del servidor…" to "Reading notes from the server…",
        "Guardando nota…" to "Saving note…",
        "Escribe algo primero." to "Write something first.",
        "Sin notas todavía. Escribe la primera abajo." to
            "No notes yet. Write the first one below.",
        "Notas de texto en tu servidor doméstico." to
            "Text notes on your home server.",
        "Notas de texto en tu servidor doméstico, bajo demanda y solo en tu Wi-Fi. Se guardan en el móvil servidor, no en la nube." to
            "Text notes on your home server, on demand and only on your Wi-Fi. They are stored on the server phone, not in the cloud.",
        "No se pudieron leer las notas. {}" to
            "Could not read the notes. {}",
        // Acciones y botones frecuentes
        "Cancelar" to "Cancel", "Cerrar" to "Close",
        "Borrar" to "Delete", "Eliminar" to "Delete",
        "Guardar" to "Save", "Guardar cambios" to "Save changes",
        "Guardar configuración" to "Save settings",
        "Guardar nombre" to "Save name",
        "Continuar" to "Continue", "Continuar…" to "Continue…",
        "Volver" to "Back", "Atrás" to "Back",
        "Siguiente" to "Next", "Anterior" to "Previous",
        "Entendido" to "Got it", "Hecho" to "Done",
        "Listo" to "Done", "Aceptar" to "Accept",
        "Confirmar" to "Confirm", "Crear" to "Create",
        "Editar" to "Edit", "Renombrar" to "Rename",
        "Abrir" to "Open", "Ver" to "View",
        "Descargar" to "Download", "Subir" to "Upload",
        "Compartir" to "Share", "Compartir…" to "Share…",
        "Actualizar" to "Refresh", "Reintentar" to "Retry",
        "Buscar" to "Search", "Aplicar" to "Apply",
        "Limpiar" to "Clear", "Añadir" to "Add",
        "Quitar" to "Remove", "Mover" to "Move",
        "Restaurar" to "Restore", "Revocar" to "Revoke",
        "Activar" to "Enable", "Desactivar" to "Disable",
        "Instalar" to "Install", "Desinstalar" to "Uninstall",
        "Arrancar" to "Start", "Parar" to "Stop",
        "Pausar" to "Pause", "Reproducir" to "Play",
        "▶ Reproducir" to "▶ Play", "Copiar" to "Copy",
        "Pegar" to "Paste", "Seleccionar" to "Select",
        "Seleccionar visibles" to "Select visible",
        "Cancelar selección" to "Cancel selection",
        "Quitar selección" to "Clear selection",
        "Más opciones" to "More options",
        "Descargar la selección" to "Download selection",
        "Mover la selección a una carpeta" to "Move selection to a folder",
        "Enviar la selección a la papelera" to "Send selection to trash",
        "Más opciones para la selección" to "More options for the selection",
        "Pulsa archivos para añadir o quitar" to "Tap files to add or remove",
        "Preparando ZIP de la selección…" to "Preparing selection ZIP…",
        "Descargando selección…" to "Downloading selection…",
        "ZIP guardado y verificado" to "ZIP saved and verified",
        "No se pudo descargar la selección" to "Could not download the selection",
        "Descarga de la selección cancelada" to "Selection download cancelled",
        "Compartir selección" to "Share selection",
        "No se pudo compartir la selección" to "Could not share the selection",
        "Detalles de la selección" to "Selection details",
        "Seleccionar todo" to "Select all",
        "Deseleccionar" to "Deselect",
        "Ahora no" to "Not now", "Todavía no" to "Not yet",
        "Sí" to "Yes", "No" to "No",
        "Entiendo, continuar" to "I understand, continue",
        "Trabajando…" to "Working…", "Cargando…" to "Loading…",
        "Cancelando…" to "Cancelling…",
        "Actualizando…" to "Updating…",
        "Escaneando…" to "Scanning…", "Guardando…" to "Saving…",
        "Leyendo progreso…" to "Reading progress…",
        "Acciones" to "Actions", "Opciones" to "Options",
        "Detalles" to "Details", "Estado" to "Status",
        "Nombre" to "Name", "Tamaño" to "Size",
        "Fecha" to "Date", "Tipo" to "Type",
        "Carpeta" to "Folder", "Álbum" to "Album",
        "Archivo" to "File", "Archivos" to "Files",
        "Foto" to "Photo", "Fotos" to "Photos",
        "Vídeo" to "Video", "Vídeos" to "Videos",
        "vídeos" to "videos", "imágenes" to "images",
        "documentos" to "documents", "comprimidos" to "archives",
        "otros" to "other", "audio" to "audio",
        "Imagen" to "Image", "Imágenes" to "Images",
        "Audio" to "Audio", "Documento" to "Document",
        "Documentos" to "Documents", "Música" to "Music",
        "Notas" to "Notes", "Nota" to "Note",
        "Etiqueta" to "Tag", "Etiquetas" to "Tags",
        "Comentario" to "Comment", "Comentarios" to "Comments",
        "Versión" to "Version", "Versiones" to "Versions",
        "Servidor" to "Server", "Dispositivo" to "Device",
        "Dispositivos" to "Devices", "Usuario" to "User",
        "Usuarios" to "Users", "Persona" to "Person",
        "Personas" to "People", "Invitado" to "Guest",
        "Invitados" to "Guests", "Enlace" to "Link",
        "Enlaces" to "Links", "Cuota" to "Quota",
        "Permiso" to "Permission", "Permisos" to "Permissions",
        "Todos" to "All", "Todas" to "All",
        "Ninguno" to "None", "Ninguna" to "None",
        "(ninguno)" to "(none)", "(ninguna)" to "(none)",
        "Otros" to "Other", "Otro" to "Other",
        "Raíz" to "Root", "(raíz)" to "(root)",
        "Raíz del Drive" to "Drive root",
        "Sin nombre" to "(unnamed)", "(sin nombre)" to "(unnamed)",
        "Activado" to "On", "Desactivado" to "Off",
        "Activada" to "On", "Desactivada" to "Off",
        "activado" to "on", "desactivado" to "off",
        "Seleccionado" to "Selected",
        "Favorito" to "Favourite", "Favoritos" to "Favourites",
        "Destacados" to "Starred", "Recientes" to "Recent",
        "Explorar" to "Explore",
        "Recientes, Destacados, Actividad…" to
            "Recent, Starred, Activity…",
        "Cuadrícula pequeña" to "Small grid",
        "Cuadrícula mediana" to "Medium grid",
        "Cuadrícula grande" to "Large grid",
        "pequeña" to "small", "mediana" to "medium",
        "grande" to "large", "1 filtro" to "1 filter",
        "Lista" to "List",
        "Subir un archivo a NestStore" to
            "Upload a file to NestStore",
        "Actualizar galería" to "Refresh gallery",
        "Filtros avanzados de búsqueda" to
            "Advanced search filters",
        "Por subida y actividad reciente" to
            "By upload and recent activity",
        "Enlaces temporales de la Wi-Fi (sin token guardado)" to
            "Temporary Wi-Fi links (no saved token)",
        "Por fecha de captura, lo más reciente primero" to
            "By capture date, newest first",
        "Tus álbumes tematizados en el servidor" to
            "Your themed albums on the server",
        "Todas las carpetas" to "All folders",
        "Destacados · tus favoritos" to "Starred · your favourites",
        "Duplicados, grandes y papelera antigua · nunca purga" to
            "Duplicates, large files and old trash · never purges",
        "Caché local de favoritos/recientes · sin servidor" to
            "Local cache of favourites/recent · no server",
        "Papelera · se puede restaurar" to "Trash · can be restored",
        "Buscando el servidor y cargando la galería…" to
            "Looking for the server and loading the gallery…",
        "Sin actividad todavía." to "No activity yet.",
        "Sin enlaces temporales. Crea uno desde un archivo, carpeta o álbum." to
            "No temporary links. Create one from a file, folder or album.",
        "Papelera" to "Trash", "Copias" to "Backups",
        "Copia" to "Backup", "Inicio" to "Home",
        "Galería" to "Gallery", "Ajustes" to "Settings",
        "Sincronización" to "Sync", "Sincronizar" to "Sync",
        "Sincronizar ahora" to "Sync now",
        "Subir ahora" to "Upload now",
        "Idioma" to "Language", "Tema" to "Theme",
        "Estilo" to "Style", "Paleta" to "Palette",
        "Modo" to "Mode", "Sistema" to "System",
        "Claro" to "Light", "Oscuro" to "Dark",
        "Predeterminada" to "Default", "Océano" to "Ocean",
        "Bosque" to "Forest", "Atardecer" to "Sunset",
        "Azul profundo sobre neutros fríos." to
            "Deep blue on cool neutrals.",
        "Azul verdoso y cian, como agua clara." to
            "Teal and cyan, like clear water.",
        "Verde y salvia, tranquilo para fotos." to
            "Green and sage, calm for photos.",
        "Coral cálido con fondo ciruela." to
            "Warm coral on a plum background.",
        "Pequeña" to "Small", "Mediana" to "Medium",
        "Grande" to "Large", "Compacta" to "Compact",
        "Cómoda" to "Comfortable", "Amplia" to "Spacious",
        "Enero" to "January", "Febrero" to "February",
        "Marzo" to "March", "Abril" to "April",
        "Mayo" to "May", "Junio" to "June",
        "Julio" to "July", "Agosto" to "August",
        "Septiembre" to "September", "Octubre" to "October",
        "Noviembre" to "November", "Diciembre" to "December",
        "Hoy" to "Today", "Ayer" to "Yesterday",
        "Esta semana" to "This week", "Este mes" to "This month",
        "Este año" to "This year",
        "Últimos 7 días" to "Last 7 days",
        "Últimos 30 días" to "Last 30 days",
        "Más de 1 año" to "Over 1 year",
        "Sin fecha" to "No date", "Sin clasificar" to "Unclassified",
        "Sin conexión" to "Offline",
        "Sin resultados." to "No results.",
        "Sin archivos." to "No files.",
        "Sin álbumes." to "No albums.",
        "Sin favoritos" to "No favourites",
        "Sin invitados." to "No guests.",
        "Ninguno todavía." to "None yet.",
        "Algo salió mal. Inténtalo de nuevo." to
            "Something went wrong. Try again.",
        "error desconocido" to "unknown error",
        "error de red" to "network error",
        "no consta" to "unknown",
        "en cola" to "queued", "ejecutándose" to "running",
        "en línea" to "online", "con errores" to "with errors",
        "en marcha" to "running", "residente" to "resident",
        "parado (arranca al consultar)" to
            "stopped (starts on demand)",
        "disponible para instalar" to "available to install",
        "sano" to "healthy", "revocado" to "revoked",
        "hash verificado" to "hash verified",
        "HASH NO VERIFICADO" to "HASH NOT VERIFIED",
        "DESHABILITADO" to "DISABLED",
        // Inicio / servicios
        "Inicio por servicios" to "Home by services",
        "Tus servicios domésticos, en este móvil servidor" to
            "Your home services, on this server phone",
        "Acciones rápidas" to "Quick actions",
        "Servicios" to "Services",
        "Cargando servicios…" to "Loading services…",
        "Cargando experiencia…" to "Loading experience…",
        "Búsqueda global" to "Global search",
        "Buscar en todo NestStore…" to "Search everything in NestStore…",
        "Archivos, servicios, notas, documentos y música" to
            "Files, services, notes, documents and music",
        "Sensores" to "Sensors", "Drive" to "Drive",
        "Plataforma y servicios" to "Platform and services",
        "Perfil del servidor y servicios ligeros que se encienden solo cuando los usas, se apagan sin uso y solo funcionan en tu Wi-Fi." to "Server profile and lightweight services that only turn on when you use them, turn off when idle and only work on your Wi-Fi.",
        "Arrancar" to "Start", "Cerrar" to "Stop", "Arrancando…" to "Starting…", "Cerrando…" to "Stopping…",
        "Catálogo de servicios" to "Service catalogue",
        "Actualizar catálogo" to "Refresh catalogue",
        "Leer plataforma y catálogo de servicios" to
            "Read platform and service catalogue",
        "Leyendo plataforma y servicios…" to
            "Reading platform and services…",
        "Sin servicios disponibles todavía." to
            "No services available yet.",
        "Recuerdos" to "Memories",
        "Álbumes inteligentes" to "Smart albums",
        "Documentos y música" to "Documents and music",
        // Secciones de Ajustes (scaffold) y resúmenes
        "Conexión y servidor" to "Connection and server",
        "Sincronización y subida" to "Sync and upload",
        "Galería y apariencia" to "Gallery and appearance",
        "Análisis local" to "Local analysis",
        "Seguridad y dispositivos" to "Security and devices",
        "Familia y permisos" to "Family and permissions",
        "Experiencia" to "Experience",
        "Clúster doméstico" to "Home cluster",
        "Almacenamiento y copias" to "Storage and backups",
        "Almacenamiento, copias y fiabilidad" to "Storage, backups and reliability",
        "Fiabilidad: integridad y copia externa" to "Reliability: integrity and external backup",
        "Avanzado y diagnóstico" to "Advanced and diagnostics",
        "Conexión, subida, apariencia y seguridad de PocketServer. Toca una sección para desplegarla." to
            "PocketServer connection, upload, appearance and security. Tap a section to expand it.",
        "Buscar en Ajustes…" to "Search Settings…",
        "Buscar en Ajustes" to "Search Settings",
        "Ninguna sección coincide con la búsqueda." to
            "No section matches your search.",
        "Sección desplegada; toca para plegar." to
            "Section expanded; tap to collapse.",
        "Sección plegada; toca para desplegar." to
            "Section collapsed; tap to expand.",
        "PocketServer por Wi-Fi · URL de respaldo y frase de emparejamiento" to
            "PocketServer over Wi-Fi · fallback URL and pairing passphrase",
        "Subida automática activada" to "Automatic upload on",
        "Subida automática pausada" to "Automatic upload paused",
        "incluye existentes" to "includes existing",
        "solo fotos nuevas" to "new photos only",
        "Emparejamiento, dispositivos y compartidos" to
            "Pairing, devices and shared links",
        "Usuarios, espacios, álbum compartido, permisos y VPN" to
            "Users, spaces, shared album, permissions and VPN",
        "Recuerdos, álbumes inteligentes, personas locales, música, documentos y mapa de nodos" to
            "Memories, smart albums, local people, music, documents and node map",
        "Notas y servicios ligeros bajo demanda, solo LAN" to
            "Notes and lightweight on-demand services, LAN only",
        "Nodos, réplicas ×1/×2/×3 y unión por QR" to
            "Nodes, ×1/×2/×3 replicas and QR joining",
        "actualización y diagnóstico" to "updates and diagnostics",
        "Zona de riesgo" to "Danger zone",
        "Fiabilidad" to "Reliability",
        "Diagnóstico" to "Diagnostics",
        "Actualización de la app" to "App update",
        "Buscar actualización" to "Check for updates",
        "Descargar e instalar" to "Download and install",
        "Permiso de instalación" to "Install permission",
        "Abrir ajustes" to "Open settings",
        "Último fallo registrado" to "Last recorded crash",
        "Leer diagnóstico" to "Read diagnostics",
        "Leyendo diagnóstico de NestStore…" to
            "Reading NestStore diagnostics…",
        "Rendimiento local (servidor y miniaturas, sin telemetría)" to
            "Local performance (server and thumbnails, no telemetry)",
        "Pulsa para leer /api/diagnostics de NestStore." to
            "Tap to read NestStore /api/diagnostics.",
        "Exportar tema CSV" to "Export theme CSV",
        "Importar tema CSV" to "Import theme CSV",
        "Previsualización del tema" to "Theme preview",
        "Aplicar tema" to "Apply theme",
        "Accesibilidad" to "Accessibility",
        "Contraste reforzado" to "High contrast",
        "Notificaciones inteligentes" to "Smart notifications",
        "Tema, accesibilidad y avisos" to
            "Theme, accessibility and alerts",
        "fotos pequeña" to "small photos",
        "fotos mediana" to "medium photos",
        "fotos grande" to "large photos",
        "Análisis local apagado (opt-in)." to
            "Local analysis off (opt-in).",
        "sin restricción de red/carga" to
            "no network/charging restriction",
        "solo Wi-Fi" to "Wi-Fi only",
        "solo cargando" to "charging only",
        "Fiabilidad, integridad y copia externa" to
            "Reliability, integrity and external backup",
        "caché offline activada" to "offline cache on",
        "caché offline pausada" to "offline cache paused",
        "copias y papelera" to "backups and trash",
        "Paleta" to "Palette",
        "Activo" to "Active",
        "Similares (hash perceptual)" to "Similar (perceptual hash)",
        "Objetos y escenas (etiquetas)" to
            "Objects and scenes (tags)",
        "Álbum destino (opcional)" to "Destination album (optional)",
        "Subir igualmente" to "Upload anyway",
        "Los filtros bloquearían parte de la elección" to
            "The filters would block part of your selection",
        "Buscando actualización en el servidor…" to
            "Checking the server for updates…",
        "método desconocido" to "unknown method",
        // Conexión, emparejamiento, seguridad
        "URL del servidor PocketServer (respaldo manual)" to
            "PocketServer URL (manual fallback)",
        "Frase maestra" to "Master passphrase",
        "Frase maestra del Drive" to "Drive master passphrase",
        "Frase maestra (no se guarda)" to
            "Master passphrase (not stored)",
        "La misma frase que usas en la web de PocketServer" to
            "The same passphrase you use on the PocketServer web",
        "Buscar PocketServer" to "Find PocketServer",
        "Probar conexión" to "Test connection",
        "Prueba de redescubrimiento" to "Rediscovery test",
        "Prueba de redescubrimiento sin última URL" to
            "Rediscovery test without last URL",
        "Asistente de instalación" to "Setup assistant",
        "Emparejar este dispositivo" to "Pair this device",
        "Volver a emparejar" to "Pair again",
        "Ir a emparejar" to "Go to pairing",
        "Revocar este dispositivo" to "Revoke this device",
        "Dispositivos emparejados" to "Paired devices",
        "Ver dispositivos emparejados…" to "View paired devices…",
        "Nombre de este dispositivo" to "This device's name",
        "Nombre del dispositivo" to "Device name",
        "p. ej. Mi teléfono" to "e.g. My phone",
        "Compartidos temporales" to "Temporary shares",
        "Enlaces temporales en esta Wi-Fi" to
            "Temporary links on this Wi-Fi",
        "Ver compartidos…" to "View shared links…",
        "Revocar enlace" to "Revoke link",
        "Copiar enlace" to "Copy link",
        "Enlace temporal creado" to "Temporary link created",
        "Compartir temporal (Wi-Fi)" to "Temporary share (Wi-Fi)",
        "Compartir temporal en esta Wi-Fi" to
            "Temporary share on this Wi-Fi",
        "Invitados en tu Wi-Fi" to "Guests on your Wi-Fi",
        "Sin invitados" to "No guests",
        "Invitados (toca para revocar)" to
            "Guests (tap to revoke)",
        "¿A qué accede?" to "What can they access?",
        "Permisos" to "Permissions",
        "Permiso de fotos y vídeos" to "Photos and videos permission",
        "Permiso de notificaciones" to "Notifications permission",
        "Conceder permisos" to "Grant permissions",
        "Ajustes de batería de la app" to "App battery settings",
        "Terminar" to "Finish",
        // Sincronización y subida
        "Subida automática" to "Automatic upload",
        "Incluir fotos ya existentes" to "Include existing photos",
        "Incluir vídeos nuevos" to "Include new videos",
        "Incluir archivos antiguos" to "Include old files",
        "Incluir y sincronizar" to "Include and sync",
        "Incluir antiguos según filtros…" to
            "Include old files matching filters…",
        "Pausar histórico" to "Pause historical upload",
        "Filtros de subida" to "Upload filters",
        "Carpetas locales" to "Local folders",
        "Todas excepto…" to "All except…",
        "Solo elegidas" to "Only selected",
        "Buscar carpeta…" to "Search folder…",
        "Formatos" to "Formats",
        "Calcular previsualización" to "Calculate preview",
        "Diagnóstico de filtros" to "Filter diagnostics",
        "Copiar diagnóstico de filtros" to "Copy filter diagnostics",
        "Ninguna carpeta coincide con la búsqueda." to
            "No folder matches your search.",
        "Escaneando este teléfono y calculando…" to
            "Scanning this phone and calculating…",
        "Subir un archivo" to "Upload a file",
        "Subir archivo…" to "Upload file…",
        "Subir un archivo a NestStore" to
            "Upload a file to NestStore",
        "Cola de archivos manuales" to "Manual file queue",
        "Quitar fallidos de la cola" to "Remove failed from queue",
        "No hay fallidos en la cola." to "No failed items in the queue.",
        "Servidor: espacio y backup" to "Server: space and backup",
        "Últimos procesados" to "Recently processed",
        "Sin subida en curso." to "No upload in progress.",
        "Subiendo a NestStore" to "Uploading to NestStore",
        "Subida" to "Upload",
        "Progreso de subida a NestStore" to
            "Upload progress to NestStore",
        "Ver progreso de subida en Sincronización" to
            "View upload progress in Sync",
        "Abrir sincronización de NestStore" to
            "Open NestStore sync",
        "Sincronizando con el servidor…" to "Syncing with the server…",
        "Buscando el servidor y sincronizando…" to
            "Finding the server and syncing…",
        "Sin archivos pendientes." to "No pending files.",
        "Espera a que termine la sincronización en marcha." to
            "Wait for the current sync to finish.",
        "Fechas originales" to "Original dates",
        "Recuperar fechas originales" to "Recover original dates",
        "Cancelar recuperación" to "Cancel recovery",
        "Progreso de recuperación de fechas" to
            "Date recovery progress",
        "Todavía no se ha ejecutado la recuperación de fechas." to
            "Date recovery has not run yet.",
        "Última sincronización" to "Last sync",
        "Última automática" to "Last automatic",
        "Última manual" to "Last manual",
        // Caché offline / liberar espacio
        "Caché offline (sin conexión)" to "Offline cache",
        "caché offline" to "offline cache",
        "Guardar favoritos y recientes" to
            "Save favourites and recent",
        "Límite de caché offline" to "Offline cache limit",
        "Actualizar caché ahora (solo Wi-Fi)" to
            "Update cache now (Wi-Fi only)",
        "Vaciar caché offline" to "Clear offline cache",
        "Vaciar caché" to "Clear cache",
        "Vaciar" to "Empty",
        "Activa primero la caché offline." to
            "Enable the offline cache first.",
        "Actualizando caché offline por Wi-Fi…" to
            "Updating offline cache over Wi-Fi…",
        "Caché offline activada: se descargará por Wi-Fi." to
            "Offline cache on: it will download over Wi-Fi.",
        "Caché offline pausada; lo guardado se conserva." to
            "Offline cache paused; saved items are kept.",
        "Liberar espacio en este teléfono" to
            "Free up space on this phone",
        "Progreso de liberación de espacio" to
            "Free-up-space progress",
        "Todo lo no protegido" to "Everything unprotected",
        "Mostrar más carpetas" to "Show more folders",
        "Archivos…" to "Files…",
        "La selección cambió al revalidar" to
            "The selection changed on revalidation",
        "Continuar con lo revalidado" to
            "Continue with the revalidated set",
        "Revalidación cancelada." to "Revalidation cancelled.",
        "No se ha borrado nada." to "Nothing was deleted.",
        "Usar borrado definitivo" to "Use permanent deletion",
        "Comprobar ahora" to "Check now",
        "Descartar registro pendiente" to
            "Discard pending record",
        "Descartar registro" to "Discard record",
        "Informe de liberación" to "Free-up report",
        "Android no pudo crear la petición" to
            "Android could not create the request",
        // Análisis local
        "Análisis local (opt-in)" to "Local analysis (opt-in)",
        "Similares (ráfagas y casi-duplicados)" to
            "Similar (bursts and near-duplicates)",
        "Texto en imágenes (OCR)" to "Text in images (OCR)",
        "Objetos y escenas (etiquetas sugeridas)" to
            "Objects and scenes (suggested tags)",
        "Solo con Wi-Fi" to "Wi-Fi only",
        "Solo cargando" to "Charging only",
        "Analizar ahora" to "Analyze now",
        "Cancelar análisis en curso" to "Cancel running analysis",
        "Leer progreso del servidor" to "Read server progress",
        "Calcular hashes en el servidor (miniaturas)" to
            "Compute hashes on the server (thumbnails)",
        "Activa primero algún tipo de análisis." to
            "Enable some kind of analysis first.",
        "Análisis encolado." to "Analysis queued.",
        "Análisis cancelado." to "Analysis cancelled.",
        "Lugares (opt-in)" to "Places (opt-in)",
        "Activar Lugares" to "Enable Places",
        "Borrar ubicaciones" to "Delete locations",
        "Ubicación EXIF" to "EXIF location",
        "Sincronización selectiva" to "Selective sync",
        "Fijar para offline" to "Pin for offline",
        "Descargar fijados" to "Download pinned",
        // Copias / backups
        "Paquetes" to "Packages",
        "Crear paquete" to "Create package",
        "Crear paquete incremental" to "Create incremental package",
        "Preparar paquete de backup" to "Prepare backup package",
        "Confirmar copia externa" to "Confirm external backup",
        "Ya está fuera: confirmar" to "Already outside: confirm",
        "Confirmación manual sin descarga verificada" to
            "Manual confirmation without verified download",
        "¿Confirmar definitivamente?" to "Confirm permanently?",
        "Ya hay una operación de copias en curso." to
            "A backup operation is already in progress.",
        "Copia cifrada y programada" to
            "Encrypted and scheduled backup",
        "Frase de backup (mín. 12)" to "Backup passphrase (min. 12)",
        "Repite la frase" to "Repeat the passphrase",
        "Ver estado" to "View status",
        "Descarga cifrada cancelada." to
            "Encrypted download cancelled.",
        "Descargando paquete cifrado…" to
            "Downloading encrypted package…",
        "Multi-dispositivo" to "Multi-device",
        "Borrar datos de personas" to "Delete people data",
        "Activar Personas" to "Enable People",
        "Desactivar Personas" to "Disable People",
        "Sí, activar" to "Yes, enable",
        "Nueva persona" to "New person",
        "Ver fotos" to "View photos",
        "Marcar foto" to "Tag photo",
        // Papelera / borrado masivo
        "Borrado masivo del Drive" to "Bulk Drive deletion",
        "Borrar todo el Drive" to "Delete the whole Drive",
        "Borrar todo…" to "Delete everything…",
        "Restaurar todo" to "Restore everything",
        "Restaurar todo…" to "Restore everything…",
        "Vaciar papelera" to "Empty trash",
        "Vaciar papelera…" to "Empty trash…",
        "Vaciar la papelera" to "Empty the trash",
        "Vaciar permanentemente" to "Empty permanently",
        "Enviar todo a la papelera" to "Move everything to trash",
        "¿Enviar todo a la papelera?" to
            "Move everything to the trash?",
        "Actualizar recuento" to "Refresh count",
        "Contando archivos de NestStore…" to
            "Counting NestStore files…",
        "Leyendo carpetas y álbumes de NestStore…" to
            "Reading NestStore folders and albums…",
        "Papelera vacía." to "Trash is empty.",
        "Enviado a la papelera" to "Moved to trash",
        "Enviar a la papelera" to "Move to trash",
        "Mover a papelera" to "Move to trash",
        "Borrar definitivamente" to "Delete permanently",
        // Galería
        "Actualizar galería" to "Refresh gallery",
        "Buscar por nombre o carpeta" to "Search by name or folder",
        "Filtros" to "Filters", "Orden" to "Sort",
        "Ordenar por" to "Sort by",
        "Limpiar filtros" to "Clear filters",
        "Filtros de búsqueda" to "Search filters",
        "Vista y filtros" to "View and filters",
        "Hay más filtros: desplaza los chips" to
            "More filters: scroll the chips",
        "Tamaño de fotos" to "Photo size",
        "Tamaño de fotos de la galería" to "Gallery photo size",
        "Mostrar vacías" to "Show empty",
        "Todas las carpetas" to "All folders",
        "Carpetas" to "Folders", "Álbumes" to "Albums",
        "Cronología" to "Timeline",
        "＋ Nueva carpeta" to "＋ New folder",
        "＋ Nuevo álbum" to "＋ New album",
        "＋ Nueva" to "＋ New",
        "Nueva carpeta" to "New folder",
        "Nombre de la carpeta" to "Folder name",
        "Renombrar carpeta" to "Rename folder",
        "Borrar carpeta" to "Delete folder",
        "Mover a carpeta" to "Move to folder",
        "Nuevo álbum" to "New album",
        "Crear álbum" to "Create album",
        "Editar álbum" to "Edit album",
        "Borrar álbum" to "Delete album",
        "Abrir álbum" to "Open album",
        "Nombre del álbum" to "Album name",
        "Etiquetas del álbum" to "Album tags",
        "Cargando archivos del álbum…" to "Loading album files…",
        "Álbum vacío." to "Album is empty.",
        "Álbum borrado; los archivos se conservan." to
            "Album deleted; the files are kept.",
        "Añadir a álbum (ya en el Drive)" to
            "Add to album (already in Drive)",
        "Quitar del álbum" to "Remove from album",
        "A álbum normal" to "To a regular album",
        "Regla del álbum inteligente" to "Smart album rule",
        "Automática" to "Automatic",
        "Portada" to "Cover", "Carátula" to "Cover art",
        "Ver detalle" to "View details",
        "Volver a la galería" to "Back to gallery",
        "Abrir con app externa" to "Open with external app",
        "Guardar copia" to "Save a copy",
        "Generar miniatura" to "Generate thumbnail",
        "Añadir etiquetas" to "Add tags",
        "Etiquetas separadas por comas" to "Comma-separated tags",
        "Ver historial" to "View history",
        "Historial" to "History", "Actividad" to "Activity",
        "Fecha original" to "Original date",
        "Fecha de subida" to "Upload date",
        "Solo favoritos" to "Favourites only",
        "Fotos en movimiento" to "Motion photos",
        "Foto en movimiento" to "Motion photo",
        "fotos en movimiento" to "motion photos",
        "Vídeos" to "Videos",
        "Sin clasificar" to "Unclassified",
        "Compartidos" to "Shared",
        "Duplicados" to "Duplicates",
        "Similares" to "Similar",
        "Duplicados y similares" to "Duplicates and similar",
        "Conservar esta copia" to "Keep this copy",
        "Debe quedar al menos una copia conservada." to
            "At least one copy must be kept.",
        "recomendada conservar" to "recommended to keep",
        "favorito" to "favourite",
        "destacado" to "starred",
        "Buscando el servidor y cargando la galería…" to
            "Finding the server and loading the gallery…",
        "Conectando con el servidor…" to "Connecting to the server…",
        "desplázate para cargar más" to "scroll to load more",
        // Detalle / reproductor / PDF / editor
        "Reproducir" to "Play", "Pausar" to "Pause",
        "Pantalla completa" to "Full screen",
        "Salir de pantalla completa" to "Exit full screen",
        "Fin de la reproducción." to "Playback finished.",
        "Cargando (buffer)…" to "Loading (buffering)…",
        "Streaming desde el servidor" to "Streaming from the server",
        "Aún conectando/cargando…" to "Still connecting/loading…",
        "Ver PDF" to "View PDF",
        "Página del PDF" to "PDF page",
        "Descargando PDF a caché (verificando SHA-256)…" to
            "Downloading PDF to cache (verifying SHA-256)…",
        "El PDF no tiene páginas legibles." to
            "The PDF has no readable pages.",
        "No se pudo abrir el PDF" to "Could not open the PDF",
        "Cargando imagen…" to "Loading image…",
        "Vista previa de la edición" to "Edit preview",
        "Rotar 90°" to "Rotate 90°",
        "Viendo el original." to "Viewing the original.",
        "Guardar versión" to "Save version",
        "Añadir comentario" to "Add comment",
        "Borrar comentario" to "Delete comment",
        "Marcador" to "Bookmark",
        // Música / documentos / notas (experiencia)
        "Buscar artista, álbum o tema" to
            "Search artist, album or track",
        "Cargando música…" to "Loading music…",
        "Buscar música" to "Search music",
        "Aleatorio" to "Shuffle",
        "Ninguna playlist." to "No playlists.",
        "Nueva playlist" to "New playlist",
        "Añadir a playlist" to "Add to playlist",
        "+ Lista" to "+ Playlist",
        "Cola" to "Queue",
        "Sin resultados para" to "No results for",
        // Familia / clúster / fiabilidad
        "Añadir familiar" to "Add family member",
        "Álbum compartido familiar" to "Family shared album",
        "Fuera de casa" to "Away from home",
        "Aceptar invitación familiar" to
            "Accept family invitation",
        "QR de invitación familiar" to "Family invitation QR",
        "Cuota en GB (vacío = sin cuota)" to
            "Quota in GB (empty = no quota)",
        "Pega el texto neststore://invite?…" to
            "Paste the neststore://invite?… text",
        "Pegar texto del QR…" to "Paste QR text…",
        "Reparar / rebalancear réplicas" to
            "Repair / rebalance replicas",
        "Actualizar estado" to "Refresh status",
        "Evacuar" to "Evacuate", "Retirar" to "Remove",
        "Añadir nodo" to "Add node", "Nodos" to "Nodes",
        "Réplicas" to "Replicas",
        "Cambiar política de cómputo" to "Change compute policy",
        "Aplicando política…" to "Applying policy…",
        "Escanear QR de nodo" to "Scan node QR",
        "Sin permiso de cámara: pega el texto del QR." to
            "No camera permission: paste the QR text.",
        "Este teléfono no expone cámara trasera." to
            "This phone has no rear camera.",
        "Estado de fiabilidad" to "Reliability status",
        "Integridad (muestra)" to "Integrity (sample)",
        "Integridad completa" to "Full integrity",
        "Aplazar recordatorio 14 días" to
            "Snooze reminder for 14 days",
        "Ensayar restauración del paquete listo" to
            "Rehearse restoring the ready package",
        "Manifiesto de migración" to "Migration manifest",
        "Plan de expansión SD/USB" to "SD/USB expansion plan",
        "Copia externa" to "External backup",
        "Integridad" to "Integrity", "Salud" to "Health",
        "Alertas" to "Alerts",
        "Recomendaciones" to "Recommendations",
        "Expansión" to "Expansion",
        "Batería" to "Battery", "Temperatura" to "Temperature",
        // Notificaciones / widget / atajos
        "Estado NestStore" to "NestStore status",
        "Estado local de sincronización de NestStore" to
            "NestStore local sync status",
        "Abre la app para sincronizar" to "Open the app to sync",
        "Sincronización NestStore" to "NestStore sync",
        "Avisos accionables" to "Actionable alerts",
        "Sincronización atascada" to "Sync is stuck",
        "Poco espacio en el servidor" to "Low server space",
        "Copia lista para descargar" to "Backup ready to download",
        "Enlace a punto de expirar" to "Link about to expire",
        // Errores y mensajes frecuentes
        "Dispositivo revocado o no emparejado. Introduce la frase maestra en Ajustes → Seguridad para volver a emparejarlo." to
            "Device revoked or not paired. Enter the master passphrase in Settings → Security to pair it again.",
        "No se localiza el servidor. Comprueba que estás en la Wi-Fi de casa y que el servidor está encendido." to
            "Server not found. Check you are on your home Wi-Fi and the server is on.",
        "Sin conexión con el servidor en la Wi-Fi de casa." to
            "No connection to the server on your home Wi-Fi.",
        "Credencial no válida o ausente. Vuelve a emparejar en Ajustes." to
            "Missing or invalid credential. Pair again in Settings.",
        "No encontrado en el servidor." to "Not found on the server.",
        "Petición no válida." to "Invalid request.",
        "Demasiados intentos; espera un poco." to
            "Too many attempts; wait a moment.",
        "Servidor saturado; reintenta en unos segundos." to
            "Server busy; retry in a few seconds.",
        "Error interno del servidor." to "Internal server error.",
        "El nombre del dispositivo no puede estar vacío." to
            "The device name cannot be empty.",
        "Espera a que termine la recuperación de fechas (o cancélala) antes de liberar espacio." to
            "Wait for date recovery to finish (or cancel it) before freeing space.",
        "Subido a NestStore no significa respaldado: hace falta la segunda copia externa de la pestaña Copias." to
            "Uploaded to NestStore does not mean backed up: you need the second external copy from the Backups tab.",
        "La app busca el servidor automáticamente en la Wi-Fi aunque cambie su IP. Esta URL es solo la última conocida o un respaldo manual." to
            "The app finds the server automatically on Wi-Fi even if its IP changes. This URL is only the last known one or a manual fallback.",
        "Muestras: primario y contenedor en claro, primario y superficie en oscuro. El cambio es inmediato y conserva pestaña, scroll, selección y subidas." to
            "Swatches: primary and container in light, primary and surface in dark. The change is immediate and keeps tab, scroll, selection and uploads.",
        "Guía paso a paso para cualquier móvil: encontrar el servidor (o pegar su texto neststore://pair), emparejar, permisos, carpetas y primera sincronización." to
            "Step-by-step guide for any phone: find the server (or paste its neststore://pair text), pair, permissions, folders and first sync.",
        "La prueba ignora temporalmente la última URL guardada y busca el mismo NestStore por mDNS, broadcast y escaneo LAN. Si lo encuentra actualiza la URL; si no, restaura la anterior." to
            "The test temporarily ignores the saved last URL and looks for the same NestStore via mDNS, broadcast and LAN scan. If found it updates the URL; otherwise it restores the previous one.",
        "Cualquier archivo (PDF, ZIP, vídeo, audio…): eliges carpeta destino y archivos; quedan en cola persistente y se suben por Wi-Fi con reanudación. El original nunca se borra." to
            "Any file (PDF, ZIP, video, audio…): choose a destination folder and files; they stay in a persistent queue and upload over Wi-Fi with resume. The original is never deleted.",
        "La subida automática necesita acceso a tus fotos (y vídeos si los activas). Las notificaciones avisan del progreso." to
            "Automatic upload needs access to your photos (and videos if you enable them). Notifications report progress.",
        // -- v1.47.2: Copias (captura), barra de subida, valores --
        "nunca" to "never", "Nunca" to "Never",
        "1. Crear el paquete en el servidor" to
            "1. Create the package on the server",
        "2. Descargarlo y copiarlo fuera (disco, PC o nube)" to
            "2. Download it and copy it elsewhere (disk, PC or cloud)",
        "3. Confirmar la copia externa" to
            "3. Confirm the external backup",
        "Crear o descargar no basta: hasta confirmar, sigue habiendo una sola copia real." to
            "Creating or downloading is not enough: until you confirm, there is still only one real copy.",
        "Segunda copia fuera de NestStore, en tres pasos y sin atajos." to
            "A second copy outside NestStore, in three steps with no shortcuts.",
        "La barra compara lo que falta por copiar fuera con el umbral de aviso." to
            "The bar compares what still needs copying elsewhere with the warning threshold.",
        "Pulsa «Actualizar» para leer el estado de copias de NestStore." to
            "Tap «Refresh» to read the NestStore backup status.",
        "Sin paquetes todavía." to "No packages yet.",
        "Sin datos todavía: pulsa «Actualizar»." to
            "No data yet: tap «Refresh».",
        "Confirmado como copia externa" to
            "Confirmed as external backup",
        "Listo en el servidor, sin confirmar" to
            "Ready on the server, unconfirmed",
        "Ya no disponible en el servidor" to
            "No longer available on the server",
        "Confirmado" to "Confirmed",
        "Confirmar manualmente…" to "Confirm manually…",
        "No disponible" to "Unavailable",
        "Backup no recomendado todavía por umbral." to
            "Backup not recommended yet by threshold.",
        "Última copia externa confirmada" to
            "Last confirmed external backup",
        "Sin backup externo" to "Without external backup",
        "Libre en disco" to "Free on disk",
        "En la papelera" to "In the trash",
        "Subida en espera" to "Upload waiting",
        "Subida pausada" to "Upload paused",
        "Subida con error" to "Upload error",
        "Subida terminada" to "Upload finished",
        "Preparando subida…" to "Preparing upload…",
        "Histórico activado: esperando Wi-Fi/batería para la tanda." to
            "Historical upload on: waiting for Wi-Fi/battery for the batch.",
        "Histórico activado" to "Historical upload on",
        "Histórico pausado" to "Historical upload paused",
        "en curso" to "in progress",
        "con error" to "with errors",
        "Actual" to "Current", "Actuales" to "Current",
        // -- Generadas del inventario (v1.47.2) --
        "Al confirmar se subirá por tandas (fotos 50, vídeos 10, resto 20 por ejecución), con reanudación. Puedes pausar el histórico cuando quieras." to "On confirming, it will upload in batches (photos 50, videos 10, the rest 20 per run), with resume. You can pause the historical upload whenever you want.",
        "El contenido exacto está vivo y verificado en el servidor, pero eso no es un backup externo." to "The exact content is live and verified on the server, but that is not an external backup.",
        "La subida manual es una elección explícita: puedes subir igualmente como excepción sin cambiar los filtros." to "Manual upload is an explicit choice: you can upload anyway as an exception without changing the filters.",
        "No se ha hecho ningún cambio." to "No change was made.",
        "Última automática:" to "Last automatic:",
        "Último aviso:" to "Last notice:",
        "Es borrado lógico recuperable desde Papelera: no se purga nada y no es automático." to "It is a logical, recoverable deletion from Trash: nothing is purged and it is not automatic.",
        "Nada que liberar con seguridad ahora mismo: o no está en el servidor, o el objeto aún no consta verificado, o tus filtros/permisos lo dejan fuera." to "Nothing can be safely freed right now: either it is not on the server, or the object is not yet recorded as verified, or your filters/permissions leave it out.",
        "Por fecha:" to "By date:",
        "Recordatorio: copia externa pendiente." to "Reminder: external backup pending.",
        "Sin mapa online: abre una zona en tu app de mapas solo si tú lo decides." to "No online map: open an area in your maps app only if you decide to.",
        "«Borrar todo» es lógico y recuperable; «Vaciar papelera» es permanente y pide escribir VACIAR. Sin auto-purga." to "«Delete everything» is logical and recoverable; «Empty trash» is permanent and asks you to type VACIAR. No auto-purge.",
        "Última manual:" to "Last manual:",
        "Último cambio MediaStore detectado:" to "Last MediaStore change detected:",
        "Último uso:" to "Last used:",
        "⚠ Backup recomendado: créalo en la pestaña «Copias»," to "⚠ Backup recommended: create it in the «Backups» tab,",
        "(nada que enviar)" to "(nothing to send)",
        "Criterio: favorito > álbumes > carpeta principal > fecha original > más antigua. Puedes conservar una o varias copias." to "Criterion: favourite > albums > main folder > original date > oldest. You can keep one or several backups.",
        "El diálogo no terminó en OK, pero la comprobación archivo a archivo manda sobre el código devuelto." to "The dialog did not finish with OK, but the file-by-file check overrides the returned code.",
        "Sin volúmenes SD/USB detectados." to "No SD/USB volumes detected.",
        "descárgalo, cópialo fuera de NestStore y confirma." to "download it, copy it outside NestStore and confirm.",
        "sin server_id" to "no server_id",
        "· 1 archivo" to "· 1 file",
        "· ninguna carpeta activa" to "· no active folder",
        "· sin carpetas excluidas" to "· no excluded folders",
        "· solo papelera" to "· trash only",
        "· vacía" to "· empty",
        "(sin acciones registradas)" to "(no recorded actions)",
        "(sin objetivos)" to "(no targets)",
        ". Progreso aquí al volver a Ajustes." to ". Progress here when you return to Settings.",
        ". Pulsa archivos para añadir o quitar." to ". Tap files to add or remove.",
        "1 subcarpeta con contenido" to "1 subfolder with content",
        "31–90 días" to "31–90 days",
        "91 días – 1 año" to "91 days – 1 year",
        ": ninguna copia es favorita, está en un álbum o en carpeta principal, así que se propone la más antigua." to ": no backup is a favourite, in an album or in a main folder, so the oldest is proposed.",
        "A papelera" to "To trash",
        "Abre Ajustes → Batería → uso en segundo plano y permite NestStore sin restricciones." to "Open Settings → Battery → background usage and allow NestStore unrestricted.",
        "Abre «Comparar copias» para ver cada foto lado a lado, elegir cuál conservar (favorito, álbumes, carpeta principal, más antigua) y mover las repetidas a la papelera lógica con confirmación exacta." to "Open «Compare backups» to see each photo side by side, choose which to keep (favourite, albums, main folder, oldest) and move the repeats to the logical trash with exact confirmation.",
        "Abrir desde caché (offline)" to "Open from cache (offline)",
        "Acceso temporal a UNA carpeta o álbum, sin frase maestra: ver, subir o editar, con caducidad y revocación. Solo dentro de tu Wi-Fi; no se abre el router." to "Temporary access to ONE folder or album, without the master passphrase: view, upload or edit, with expiry and revocation. Only inside your Wi-Fi; the router is not opened.",
        "Aceptando invitación…" to "Accepting invitation…",
        "Activado, aún sin zonas. Pulsa «Buscar GPS en mis fotos»." to "On, no areas yet. Tap «Search GPS in my photos».",
        "Activar Personas en este nodo" to "Enable People on this node",
        "Actualizando carpetas antes de cambiar el modo, para no perder tu selección." to "Updating folders before changing the mode, so you do not lose your selection.",
        "Actualizando estado de copias…" to "Updating backup status…",
        "Actualizando usuario…" to "Updating user…",
        "Actualizar carpetas y formatos" to "Refresh folders and formats",
        "Al detectar fotos nuevas y cada 6 horas como red de seguridad, solo con Wi-Fi (red no medida) y batería no baja." to "When new photos are detected and every 6 hours as a safety net, only on Wi-Fi (unmetered network) and battery not low.",
        "Alfabético A–Z." to "Alphabetical A–Z.",
        "Android 10 no ofrece el diálogo seguro de MediaStore; no se ha borrado nada." to "Android 10 does not offer the secure MediaStore dialog; nothing was deleted.",
        "Android 10 no ofrece este diálogo; no se borró nada." to "Android 10 does not offer this dialog; nothing was deleted.",
        "Android necesita que permitas a PocketServer instalar actualizaciones. Activa «Permitir desde esta fuente» y vuelve a pulsar «Buscar actualización»." to "Android needs you to allow PocketServer to install updates. Enable «Allow from this source» and tap «Check for updates» again.",
        "Android no permitió abrir el archivo (permiso revocado o archivo movido/borrado)." to "Android did not allow opening the file (permission revoked or file moved/deleted).",
        "Android no permitió escribir en el destino." to "Android did not allow writing to the destination.",
        "Android pedirá confirmación y los borrará definitivamente de este teléfono. Úsalo si la papelera no acepta algún archivo." to "Android will ask for confirmation and delete them permanently from this phone. Use it if the trash does not accept some file.",
        "Android pedirá confirmación y los moverá a su papelera: podrás restaurarlos unos 30 días, pero el espacio puede no liberarse hasta vaciarla o que expire." to "Android will ask for confirmation and move them to its trash: you can restore them for about 30 days, but space may not be freed until you empty it or it expires.",
        "Antes / después" to "Before / after",
        "Antes de pedir nada a Android se revalida cada archivo (id, tamaño, fecha, SHA-256 recalculado y vivo + verificado en el servidor) y se te pide una confirmación reforzada con el resumen exacto." to "Before asking Android for anything, each file is revalidated (id, size, date, recomputed SHA-256 and live + verified on the server) and you are asked for a reinforced confirmation with the exact summary.",
        "Análisis local apagado (opt-in en Ajustes)." to "Local analysis off (opt-in in Settings).",
        "Apagado por defecto. Si lo activas, el servidor lee el GPS EXIF de tus fotos ya subidas y guarda solo la zona redondeada (~111 m), sin tiles online. La ubicación no viaja en enlaces compartidos ni en copias de seguridad. Desactivarlo borra todas las ubicaciones." to "Off by default. If you enable it, the server reads the EXIF GPS of your already uploaded photos and stores only the rounded area (~111 m), without online tiles. Location does not travel in shared links or backups. Disabling it deletes all locations.",
        "Apagar un nodo no impide ver lo replicado. El clúster no sustituye la copia externa." to "Turning a node off does not prevent viewing replicated content. The cluster does not replace the external backup.",
        "Aplazar recordatorio de copia 14 días" to "Snooze backup reminder for 14 days",
        "Apunta al QR del nodo nuevo (web del servidor → Clúster doméstico)" to "Point at the new node's QR (server web → Home cluster)",
        "Aquí solo hay carpetas vacías. Activa «Mostrar vacías» para gestionarlas." to "There are only empty folders here. Enable «Show empty» to manage them.",
        "Archivo o fragmento demasiado grande (413)." to "File or chunk too large (413).",
        "Archivo purgado." to "File purged.",
        "Archivo restaurado." to "File restored.",
        "Archivos antiguos (histórico)" to "Old files (historical)",
        "Archivos grandes" to "Large files",
        "Archivos que puedes ver" to "Files you can view",
        "Archivos y carpetas" to "Files and folders",
        "Auditoría reciente" to "Recent audit",
        "Automática al crear. Cuando el álbum tenga archivos podrás elegir la portada al editarlo." to "Automatic on creation. When the album has files you can choose the cover when editing it.",
        "Añade archivos que ya están en el Drive. Para subir archivos nuevos entra en el álbum y pulsa «Subir a este álbum»." to "Add files already in Drive. To upload new files, enter the album and tap «Upload to this album».",
        "Añadido a álbum" to "Added to album",
        "Añadiendo…" to "Adding…",
        "Añadir a álbum" to "Add to album",
        "Añadir nodo escaneando su QR" to "Add node by scanning its QR",
        "Aún no hay recuerdos: sube fotos y aparecerán aquí (un día como hoy, favoritos, el mes pasado…)." to "No memories yet: upload photos and they will appear here (a day like today, favourites, last month…).",
        "Aún sin emparejar. Al conectar con el servidor se emparejará automáticamente y la frase maestra dejará de guardarse." to "Not paired yet. When connecting to the server it will pair automatically and the master passphrase will stop being stored.",
        "BORRAR" to "DELETE",
        "Batería servidor: no disponible sin Termux:API (no se inventa)" to "Server battery: unavailable without Termux:API (not invented)",
        "Biblioteca con carátulas, cola, segundo plano con controles y descarga offline verificada." to "Library with cover art, queue, background playback with controls and verified offline download.",
        "Blob no verificado o ausente: actualiza la caché por Wi-Fi." to "Unverified or missing blob: refresh the cache over Wi-Fi.",
        "Borrado total e inmediato en este nodo: nombres y marcas. No hay plantillas que borrar porque nunca se guardaron." to "Total and immediate deletion on this node: names and tags. There are no templates to delete because none were ever stored.",
        "Borrar carpeta (solo si está vacía)" to "Delete folder (only if empty)",
        "Borrar definitivamente del teléfono" to "Delete permanently from the phone",
        "Borrar persona" to "Delete person",
        "Borrar playlist" to "Delete playlist",
        "Borrar todos los datos de personas" to "Delete all people data",
        "Borrar álbum inteligente" to "Delete smart album",
        "Busca originales de este teléfono cuyo contenido exacto (SHA-256 y tamaño) ya está vivo y verificado en el NestStore, y te deja sacarlos de este teléfono con el diálogo del sistema. El escaneo es manual, respeta tus permisos y filtros de subida actuales y no cambia ningún ajuste ni activa el histórico." to "Finds originals on this phone whose exact content (SHA-256 and size) is already live and verified in NestStore, and lets you remove them from this phone with the system dialog. The scan is manual, respects your current upload permissions and filters and changes no setting nor enables historical upload.",
        "Buscando NestStore por broadcast LAN…" to "Searching for NestStore by LAN broadcast…",
        "Buscando NestStore por mDNS en la Wi-Fi…" to "Searching for NestStore by mDNS on Wi-Fi…",
        "Buscando el servidor y leyendo hashes vivos…" to "Searching for the server and reading live hashes…",
        "Buscando fotos…" to "Searching photos…",
        "Buscar GPS en más fotos" to "Search GPS in more photos",
        "CSV con demasiadas filas (máx. 2000)." to "CSV with too many rows (max. 2000).",
        "CSV demasiado grande (máx. 256 KiB)." to "CSV too large (max. 256 KiB).",
        "Caché local de favoritos/recientes · sin servidor" to "Local favourites/recent cache · no server",
        "Cada dispositivo tiene su token, filtros y álbum destino. Publica el resumen de filtros de este teléfono y consulta el estado de todos (la lista completa pide frase maestra en la web; aquí ves tu perfil). Revocar sigue en Dispositivos." to "Each device has its own token, filters and destination album. Publish this phone's filter summary and check everyone's status (the full list requires the master passphrase on the web; here you see your profile). Revoking remains in Devices.",
        "Cada familiar entra con su propio usuario y token de dispositivo revocable (invitación QR de un solo uso): nunca compartas la frase maestra. Lo personal de cada uno no lo ven los demás; lo familiar y los álbumes/carpetas/servicios concedidos, sí." to "Each family member signs in with their own user and revocable device token (single-use QR invitation): never share the master passphrase. Nobody sees anyone else's personal content; family content and granted albums/folders/services, yes.",
        "Caducidad no válida" to "Invalid expiry",
        "Calcula primero cuántos archivos antiguos cumplen los filtros, cuánto ocupan y cuántos ya están subidos. Solo tras confirmar se activa el histórico, por tandas con reanudación y deduplicación por SHA-256." to "First calculate how many old files match the filters, how much space they take and how many are already uploaded. Only after confirming does historical upload turn on, in batches with resume and SHA-256 deduplication.",
        "Calcula primero la previsualización." to "Calculate the preview first.",
        "Cambiar horario de cómputo" to "Change compute schedule",
        "Cambiar modo fuera de casa…" to "Change away-from-home mode…",
        "Cancelación pedida: lo ya enviado queda guardado; el resto queda pendiente." to "Cancellation requested: what was already sent stays saved; the rest stays pending.",
        "Cargando carpetas…" to "Loading folders…",
        "Cargando estado del clúster…" to "Loading cluster status…",
        "Cargando fotos…" to "Loading photos…",
        "Cargando álbumes de cada copia para recomendar cuál conservar…" to "Loading albums for each backup to recommend which to keep…",
        "Cargando álbumes…" to "Loading albums…",
        "Carpeta borrada" to "Folder deleted",
        "Carpeta borrada." to "Folder deleted.",
        "Carpeta creada" to "Folder created",
        "Carpeta creada." to "Folder created.",
        "Carpeta destino en el servidor" to "Destination folder on the server",
        "Carpeta renombrada" to "Folder renamed",
        "Carpeta renombrada." to "Folder renamed.",
        "Carpetas y primera sincronización" to "Folders and first sync",
        "Carrusel comparativo: la referencia va primero; desliza para ver el resto y puedes cambiar la referencia en cada tarjeta." to "Comparison carousel: the reference comes first; swipe to see the rest and you can change the reference on each card.",
        "Cifrar el paquete listo" to "Encrypt the ready package",
        "Cifrar paquete" to "Encrypt package",
        "Clúster actualizado" to "Cluster updated",
        "Cola vacía." to "Queue empty.",
        "Cola vacía: elige una pista." to "Queue empty: choose a track.",
        "Colecciones lógicas con plantilla, acento, portada y orden propios: borrar un álbum no borra sus archivos. Al crear uno se abre para subirle archivos; dentro, «Subir a este álbum» sube archivos nuevos y «Añadir a álbum» añade los que ya están en el Drive. Pulsación larga para editar, compartir o borrar." to "Logical collections with their own template, accent, cover and order: deleting an album does not delete its files. Creating one opens it to upload files; inside, «Upload to this album» uploads new files and «Add to album» adds those already in Drive. Long-press to edit, share or delete.",
        "Combina los filtros que quieras; se aplican a la vez sobre el servidor." to "Combine any filters you want; they apply together on the server.",
        "Comentario añadido" to "Comment added",
        "Comentario añadido." to "Comment added.",
        "Comparar copias" to "Compare backups",
        "Comparte un archivo, carpeta o álbum desde la galería con un enlace y QR de solo descarga que caduca (15 min, 1 h o 24 h). Solo funciona en la Wi-Fi de casa; no abras puertos del router. Aquí puedes ver el estado y revocar enlaces activos." to "Share a file, folder or album from the gallery with a download-only link and QR that expires (15 min, 1 h or 24 h). It only works on your home Wi-Fi; do not open router ports. Here you can see status and revoke active links.",
        "Compartir carpeta temporal (Wi-Fi)" to "Share folder temporarily (Wi-Fi)",
        "Compartir enlace temporal" to "Share temporary link",
        "Comprobación posterior de una liberación anterior." to "Later check of an earlier free-up.",
        "Comprobando archivo a archivo qué salió del teléfono…" to "Checking file by file what left the phone…",
        "Comprobando contra el servidor…" to "Checking against the server…",
        "Con el móvil servidor encendido y en la misma Wi-Fi, la app lo descubre sola (mDNS, broadcast y escaneo LAN). Si tienes el texto/QR de emparejamiento de su página /setup, pégalo aquí: identifica al servidor, pero no lleva la frase maestra." to "With the server phone on and on the same Wi-Fi, the app discovers it by itself (mDNS, broadcast and LAN scan). If you have the pairing text/QR from its /setup page, paste it here: it identifies the server, but does not carry the master passphrase.",
        "Concede el permiso de fotos (o encola un archivo con «Subir archivo…») y vuelve a pulsar «Sincronizar ahora»." to "Grant the photos permission (or queue a file with «Upload file…») and tap «Sync now» again.",
        "Concede el permiso de fotos y vuelve a pulsar «Escanear espacio liberable»." to "Grant the photos permission and tap «Scan freeable space» again.",
        "Concede el permiso de fotos y vuelve a pulsar «Recuperar fechas originales»." to "Grant the photos permission and tap «Recover original dates» again.",
        "Conectando con el servidor (streaming, sin descargar entero)…" to "Connecting to the server (streaming, without downloading it whole)…",
        "Configuración guardada." to "Settings saved.",
        "Confirmando copia externa…" to "Confirming external backup…",
        "Conflicto en el servidor (409). Actualiza la lista y reinténtalo." to "Conflict on the server (409). Refresh the list and retry.",
        "Conservar todas" to "Keep all",
        "Conservas todas las copias: no hay repetidas que mover." to "You keep all backups: there are no repeats to move.",
        "Contando archivos de la papelera…" to "Counting trash files…",
        "Contando archivos del Drive…" to "Counting Drive files…",
        "Copia desconocida." to "Unknown backup.",
        "Copia externa confirmada." to "External backup confirmed.",
        "Copias de cada objeto" to "Copies of each object",
        "Crea primero una playlist." to "Create a playlist first.",
        "Creando carpeta…" to "Creating folder…",
        "Creando enlace…" to "Creating link…",
        "Creando invitación…" to "Creating invitation…",
        "Creando paquete en el servidor… puede tardar." to "Creating package on the server… it may take a while.",
        "Creando usuario…" to "Creating user…",
        "Creando álbum compartido…" to "Creating shared album…",
        "Creando álbum inteligente…" to "Creating smart album…",
        "Creando álbum…" to "Creating album…",
        "Crear enlace" to "Create link",
        "Crear invitado…" to "Create guest…",
        "Crear álbum compartido familiar" to "Create family shared album",
        "Credencial no válida o dispositivo revocado (401). Revisa Ajustes → Seguridad." to "Invalid credential or revoked device (401). Check Settings → Security.",
        "Credencial rechazada (401): este dispositivo puede estar revocado o la frase de paso maestra no coincide. Revísalo en Ajustes → Seguridad." to "Credential rejected (401): this device may be revoked or the master passphrase does not match. Check it in Settings → Security.",
        "Cronológico" to "Chronological",
        "Cuadrícula" to "Grid",
        "Cualquier fecha" to "Any date",
        "Cualquier tamaño" to "Any size",
        "Cuello medido: NestStore no encontrado en la Wi-Fi; la cola espera sin gastar intentos." to "Measured bottleneck: NestStore not found on Wi-Fi; the queue waits without spending attempts.",
        "Cuello medido: credencial rechazada; re-empareja el dispositivo." to "Measured bottleneck: credential rejected; pair the device again.",
        "Cálido, lo más reciente primero." to "Warm, most recent first.",
        "Código QR del enlace temporal, para escanear en la misma Wi-Fi" to "QR code for the temporary link, to scan on the same Wi-Fi",
        "Cómo salen del teléfono" to "How they leave the phone",
        "Cómputo activado" to "Compute on",
        "Cómputo desactivado: la cola espera sin ejecutar." to "Compute off: the queue waits without running.",
        "Cómputo distribuido" to "Distributed compute",
        "Cómputo no disponible (¿servidor anterior a 1.30.0?)" to "Compute unavailable (server older than 1.30.0?)",
        "De lo más antiguo a lo nuevo." to "From oldest to newest.",
        "Dentro de (carpeta padre):" to "Inside (parent folder):",
        "Desactivado por defecto. Solo vídeos grabados desde que lo actives (nunca el histórico), máximo 10 por ejecución y solo Wi-Fi. Los vídeos ocupan mucho: vigila cuota y backup." to "Off by default. Only videos recorded since you enable it (never historical), maximum 10 per run and Wi-Fi only. Videos take a lot of space: watch quota and backup.",
        "Desactivado." to "Off.",
        "Desactivar programación" to "Disable schedule",
        "Desactivar y borrar ubicaciones" to "Disable and delete locations",
        "Descarga cancelada: no se ha descargado ni confirmado nada." to "Download cancelled: nothing was downloaded or confirmed.",
        "Descarga no válida; borra el archivo destino." to "Invalid download; delete the destination file.",
        "Descarga por enlace temporal" to "Download via temporary link",
        "Descarga verificada. Falta copiarla fuera y confirmar." to "Verified download. It still needs copying elsewhere and confirming.",
        "Descargando copia…" to "Downloading backup…",
        "Descargando original para generar la miniatura…" to "Downloading original to generate the thumbnail…",
        "Descargando paquete…" to "Downloading package…",
        "Descargando para offline…" to "Downloading for offline…",
        "Descargar fijados ahora" to "Download pinned now",
        "Descargar música para offline" to "Download music for offline",
        "Descargar paquete cifrado (.rdbk)" to "Download encrypted package (.rdbk)",
        "Descartar solo este registro…" to "Discard only this record…",
        "Descripción" to "Description",
        "Descripción (opcional)" to "Description (optional)",
        "Desde una fecha" to "From a date",
        "Diagnóstico de filtros copiado." to "Filter diagnostics copied.",
        "Diagnóstico de filtros de subida" to "Upload filter diagnostics",
        "Dispositivo creado pero sin verificar por un fallo de conexión; se verificará al volver a conectar, sin crear un duplicado. Esta sesión usa la frase maestra." to "Device created but unverified due to a connection failure; it will be verified on reconnecting, without creating a duplicate. This session uses the master passphrase.",
        "Dispositivo revocado o no emparejado. Introduce la frase maestra para volver a emparejar este teléfono." to "Device revoked or not paired. Enter the master passphrase to pair this phone again.",
        "Dispositivo revocado o no emparejado. Vuelve a emparejarlo con la frase maestra en Ajustes → Seguridad." to "Device revoked or not paired. Pair it again with the master passphrase in Settings → Security.",
        "Dispositivo revocado o no emparejado: introduce la frase maestra para volver a emparejarlo." to "Device revoked or not paired: enter the master passphrase to pair it again.",
        "Dispositivo revocado o no emparejado: vuelve a emparejarlo con la frase maestra en Ajustes." to "Device revoked or not paired: pair it again with the master passphrase in Settings.",
        "Dos nodos editaron lo mismo sin verse. Elige qué versión queda; la otra no borra archivos." to "Two nodes edited the same thing without seeing each other. Choose which version stays; the other does not delete files.",
        "Duplicados, grandes y papelera antigua · nunca purga" to "Duplicates, large files and old trash · never purges",
        "Duración" to "Duration",
        "Dónde vivirá el archivo. Después eliges el álbum (colección lógica) si quieres." to "Where the file will live. Afterwards you choose the album (logical collection) if you want.",
        "Dónde:" to "Where:",
        "Editar imagen sin tocar el original: recorte, rotación y ajustes; guarda versión o copia" to "Edit image without touching the original: crop, rotation and adjustments; save a version or copy",
        "Ejecutando trabajos en este servidor…" to "Running jobs on this server…",
        "El CSV contiene URLs; rechazado por seguridad." to "The CSV contains URLs; rejected for security.",
        "El OCR falló en esta imagen; se reintentará en el próximo pase." to "OCR failed on this image; it will retry on the next pass.",
        "El PDF supera el límite del visor interno." to "The PDF exceeds the internal viewer's limit.",
        "El SHA-256 de la actualización no coincide; no se instala." to "The update SHA-256 does not match; it will not be installed.",
        "El análisis descarga miniaturas/previews de NestStore: con esto activo espera a red no medida." to "Analysis downloads thumbnails/previews from NestStore: with this on, wait for an unmetered network.",
        "El archivo descargado no es una APK válida." to "The downloaded file is not a valid APK.",
        "El borrado definitivo no se puede deshacer." to "Permanent deletion cannot be undone.",
        "El comentario no puede estar vacío." to "The comment cannot be empty.",
        "El diálogo del sistema se canceló o no se confirmó: no se ha liberado nada." to "The system dialog was cancelled or not confirmed: nothing was freed.",
        "El nombre es demasiado largo (máx. 80)." to "The name is too long (max. 80).",
        "El nombre no puede contener / ni \\." to "The name cannot contain / or \\.",
        "El orden que tú fijes al editar." to "The order you set when editing.",
        "El original no se toca: guardar crea versión o copia." to "The original is not touched: saving creates a version or copy.",
        "El paquete declara un número de archivos no válido." to "The package declares an invalid file count.",
        "El paquete declara una fecha no válida." to "The package declares an invalid date.",
        "El paquete no declara un SHA-256 válido." to "The package does not declare a valid SHA-256.",
        "El paquete no declara un id válido." to "The package does not declare a valid id.",
        "El paquete no está cifrado: guárdalo en un sitio de confianza. Conserva todos los paquetes incrementales en orden; para restaurar hacen falta la cadena completa." to "The package is not encrypted: keep it somewhere trusted. Keep all incremental packages in order; restoring requires the complete chain.",
        "El paquete ya no está disponible en el servidor." to "The package is no longer available on the server.",
        "El servidor NestStore aún no ofrece /api/files/live-hashes (404): actualiza el servidor para poder liberar espacio con seguridad. No se ha borrado nada." to "The NestStore server does not offer /api/files/live-hashes yet (404): update the server to free space safely. Nothing was deleted.",
        "El servidor NestStore aún no soporta compartir temporal (hace falta servidor 1.12.0)." to "The NestStore server does not support temporary sharing yet (server 1.12.0 required).",
        "El servidor NestStore aún no soporta dispositivos (404). Actualiza el servidor a la v1.7.0; mientras tanto se sigue con la frase maestra." to "The NestStore server does not support devices yet (404). Update the server to v1.7.0; meanwhile the master passphrase keeps being used.",
        "El servidor NestStore aún no soporta el borrado masivo (404 en /api/files/bulk/…). Actualiza el servidor; no se ha borrado nada." to "The NestStore server does not support bulk deletion yet (404 on /api/files/bulk/…). Update the server; nothing was deleted.",
        "El servidor creó el enlace pero su ruta no es válida; revócalo en Ajustes → Compartidos." to "The server created the link but its path is invalid; revoke it in Settings → Shared.",
        "El servidor dejará de aceptar el token de este teléfono: galería, sincronización, copias y actualizaciones quedarán bloqueadas hasta volver a emparejarlo con la frase maestra. Los archivos del Drive no se borran." to "The server will stop accepting this phone's token: gallery, sync, backups and updates will be blocked until you pair it again with the master passphrase. Drive files are not deleted.",
        "El servidor devolvió un emparejamiento incompleto." to "The server returned an incomplete pairing.",
        "El servidor devolvió una paginación de hashes inválida; no se ha borrado nada." to "The server returned invalid hash pagination; nothing was deleted.",
        "El servidor no declaró el dispositivo emparejado." to "The server did not declare the paired device.",
        "El servidor no tiene Pillow: activa «Similares» y pulsa «Analizar ahora»." to "The server has no Pillow: enable «Similar» and tap «Analyze now».",
        "El servidor preparará un .tar.gz con todo lo que aún no tiene copia externa (puede tardar si hay mucho pendiente).\nEl paquete quedará en el servidor: eso todavía NO es una copia externa. Después habrá que descargarlo, copiarlo fuera (disco/PC/nube) y confirmar." to "The server will prepare a .tar.gz with everything that does not yet have an external backup (it may take a while if a lot is pending).\nThe package will stay on the server: that is still NOT an external backup. Afterwards you will need to download it, copy it elsewhere (disk/PC/cloud) and confirm.",
        "El servidor rechazó el archivo: el SHA-256 no coincide (422)." to "The server rejected the file: the SHA-256 does not match (422).",
        "El tema solo afecta a la tarjeta y cabecera de este álbum, no a toda la app." to "The theme only affects this album's card and header, not the whole app.",
        "El token anterior ya no era válido; se re-emparejará con la frase maestra." to "The previous token was no longer valid; it will pair again with the master passphrase.",
        "El token recién creado fue rechazado (401); se ha descartado y se conserva la frase maestra para reintentar." to "The newly created token was rejected (401); it was discarded and the master passphrase is kept to retry.",
        "El versionCode descargado no coincide con el manifiesto." to "The downloaded versionCode does not match the manifest.",
        "El álbum conserva su orden guardado." to "The album keeps its saved order.",
        "Elegir archivos" to "Choose files",
        "Elegir carpetas y filtros" to "Choose folders and filters",
        "Elige qué carpetas de este teléfono y qué formatos entran en la subida automática. Una exclusión siempre gana. Excluir algo ya subido no lo borra de NestStore, y permitir algo antes excluido lo deja entrar en el próximo escaneo." to "Choose which folders on this phone and which formats enter automatic upload. An exclusion always wins. Excluding something already uploaded does not delete it from NestStore, and allowing something previously excluded lets it in on the next scan.",
        "Elige un archivo del álbum como portada o usa la automática." to "Choose a file from the album as cover or use the automatic one.",
        "Elige una foto." to "Choose a photo.",
        "Empareja este dispositivo en Ajustes → Seguridad para ver las copias." to "Pair this device in Settings → Security to see backups.",
        "Empareja este dispositivo en Ajustes → Seguridad." to "Pair this device in Settings → Security.",
        "Empareja este teléfono" to "Pair this phone",
        "Empareja primero este dispositivo en Ajustes → Seguridad." to "Pair this device first in Settings → Security.",
        "Emparejado por invitación familiar." to "Paired by family invitation.",
        "Emparejamiento pendiente de verificar. Se reintentará al conectar con el servidor; mientras tanto se usa la frase maestra guardada." to "Pairing pending verification. It will retry when connecting to the server; meanwhile the stored master passphrase is used.",
        "Emparejar con la frase maestra…" to "Pair with the master passphrase…",
        "En el móvil nuevo instala NestStore servidor, abre su web → Clúster doméstico y escanea el QR que muestra. Es de un solo uso (10 min)." to "On the new phone install NestStore server, open its web → Home cluster and scan the QR it shows. It is single-use (10 min).",
        "Enciende o apaga categorías completas y formatos concretos (p. ej. fuera HEIC o MKV). Audio, documentos, comprimidos y otros vienen desactivados. Los vídeos además necesitan su interruptor en «Subida automática»." to "Turn whole categories and specific formats on or off (e.g. no HEIC or MKV). Audio, documents, archives and others come disabled. Videos also need their switch in «Automatic upload».",
        "Encuentra tu servidor" to "Find your server",
        "Enlace copiado." to "Link copied.",
        "Enlace revocado" to "Link revoked",
        "Enlace revocado." to "Link revoked.",
        "Enlace temporal NestStore" to "NestStore temporary link",
        "Enlaces temporales de la Wi-Fi (sin token guardado)" to "Temporary Wi-Fi links (no stored token)",
        "Ensayar restauración del paquete listo (temporal)" to "Rehearse restoring the ready package (temporary)",
        "Enviando todo a la papelera…" to "Moving everything to trash…",
        "Enviar a la papelera del sistema" to "Move to system trash",
        "Enviar a la papelera no borra el archivo: podrás restaurarlo." to "Moving to trash does not delete the file: you can restore it.",
        "Escaneando MediaStore según permisos y filtros…" to "Scanning MediaStore according to permissions and filters…",
        "Escribe la frase maestra una sola vez. Al conectar con el servidor se creará un token propio para este teléfono y la frase dejará de guardarse." to "Type the master passphrase once. When connecting to the server, a dedicated token will be created for this phone and the passphrase will stop being stored.",
        "Escribe un nombre" to "Enter a name",
        "Escribe un nombre para la carpeta." to "Enter a name for the folder.",
        "Ese QR no es de unión de nodo NestStore" to "That QR is not a NestStore node join QR",
        "Ese dispositivo dejará de poder acceder al Drive de inmediato. Podrá volver a emparejarse con la frase maestra." to "That device will immediately lose access to Drive. It can pair again with the master passphrase.",
        "Ese enlace es de otro servidor distinto al fijado: no se cambia la identidad guardada." to "That link is from a different server than the pinned one: the stored identity is not changed.",
        "Ese nombre no es válido." to "That name is not valid.",
        "Ese texto no es una invitación válida" to "That text is not a valid invitation",
        "Espacio físico: todas comparten el mismo objeto por SHA-256, así que moverlas libera 0 bytes ahora; y purgarlas de la papelera seguirá liberando 0 mientras quede una copia viva con ese contenido." to "Physical space: they all share the same object by SHA-256, so moving them frees 0 bytes now; and purging them from trash will keep freeing 0 while a live copy with that content remains.",
        "Espera a que carguen los álbumes para decidir con la recomendación completa." to "Wait for the albums to load to decide with the full recommendation.",
        "Espera a que termine la acción de clúster en curso" to "Wait for the current cluster action to finish",
        "Espera a que termine la operación de liberar espacio antes de sincronizar." to "Wait for the free-up-space operation to finish before syncing.",
        "Espera a que termine la operación de liberar espacio." to "Wait for the free-up-space operation to finish.",
        "Espera a que termine la recuperación de fechas (o cancélala) antes de sincronizar." to "Wait for date recovery to finish (or cancel it) before syncing.",
        "Esta acción de clúster pide la frase maestra del servidor actual. No se guarda." to "This cluster action requires the current server's master passphrase. It is not stored.",
        "Esta foto no guarda ubicación EXIF." to "This photo has no EXIF location.",
        "Esta operación necesita la frase maestra (403): un token de dispositivo no puede gestionar otros dispositivos." to "This operation needs the master passphrase (403): a device token cannot manage other devices.",
        "Estado actualizado." to "Status updated.",
        "Estado de fiabilidad y recomendaciones" to "Reliability status and recommendations",
        "Estado sin consultar todavía: pulsa «Estado de fiabilidad y recomendaciones» para ver copia externa, integridad y salud del servidor. La copia externa guiada no fuerza la primera (confirmar exige evidencia SHA-256/tamaño); el ensayo de restauración es solo temporal, la migración no incluye secretos y la expansión SD/USB es un plan: nada se mueve ni se borra solo." to "Status not checked yet: tap «Reliability status and recommendations» to see external backup, integrity and server health. The guided external backup does not force the first one (confirming requires SHA-256/size evidence); the restore rehearsal is temporary only, migration includes no secrets and SD/USB expansion is a plan: nothing moves or deletes by itself.",
        "Este archivo no está en ningún álbum." to "This file is not in any album.",
        "Este archivo ya tiene miniatura y preview." to "This file already has a thumbnail and preview.",
        "Este dispositivo ha sido revocado." to "This device has been revoked.",
        "Este dispositivo ha sido revocado. Introduce la frase maestra para volver a emparejarlo." to "This device has been revoked. Enter the master passphrase to pair it again.",
        "Este dispositivo no está emparejado." to "This device is not paired.",
        "Este dispositivo ya está emparejado: la frase maestra no se ha guardado. Úsala en Seguridad → Ver dispositivos." to "This device is already paired: the master passphrase was not stored. Use it in Security → View devices.",
        "Este dispositivo ya no está autorizado (401): puede haber sido revocado. Vuelve a emparejarlo con la frase maestra en Ajustes." to "This device is no longer authorized (401): it may have been revoked. Pair it again with the master passphrase in Settings.",
        "Este grupo ya no tiene duplicados." to "This group no longer has duplicates.",
        "Este móvil quedará emparejado como tu usuario, sin frase maestra. La invitación es de un solo uso." to "This phone will be paired as your user, without the master passphrase. The invitation is single-use.",
        "Este paquete ya está confirmado como copia externa." to "This package is already confirmed as an external backup.",
        "Este paquete ya no está disponible en el servidor." to "This package is no longer available on the server.",
        "Este teléfono no tiene un selector de archivos para guardar el paquete (Storage Access Framework no disponible)." to "This phone has no file picker to save the package (Storage Access Framework unavailable).",
        "Este tipo de archivo no tiene miniatura." to "This file type has no thumbnail.",
        "Este álbum aún no tiene archivos: la portada será automática hasta que añadas." to "This album has no files yet: the cover will be automatic until you add some.",
        "Este álbum está vacío. Pulsa «Subir a este álbum» para subir archivos nuevos, o añade archivos que ya están en el Drive desde la selección múltiple («Añadir a álbum»); después podrás elegir su portada al editarlo." to "This album is empty. Tap «Upload to this album» to upload new files, or add files already in Drive from multi-selection («Add to album»); afterwards you can choose its cover when editing it.",
        "Este álbum está vacío. Sube archivos nuevos con «Subir a este álbum» o añade existentes con «Añadir a álbum»." to "This album is empty. Upload new files with «Upload to this album» or add existing ones with «Add to album».",
        "Estos archivos salen de la selección y NO se tocarán:" to "These files leave the selection and will NOT be touched:",
        "Etiquetas automáticas" to "Automatic tags",
        "Etiquetas automáticas editables (perro, playa, comida…) con confianza; puedes aceptarlas o rechazarlas en el detalle de cada foto. No se mezclan con tus etiquetas manuales." to "Editable automatic tags (dog, beach, food…) with confidence; you can accept or reject them in each photo's detail. They do not mix with your manual tags.",
        "Etiquetas añadidas" to "Tags added",
        "Excluir de este álbum" to "Exclude from this album",
        "Experiencia: recuerdos, música y documentos" to "Experience: memories, music and documents",
        "Falta la cabecera del CSV; se usa el fallback." to "The CSV header is missing; the fallback is used.",
        "Fecha de captura" to "Capture date",
        "Fecha ↑" to "Date ↑",
        "Fecha ↓" to "Date ↓",
        "Fecha:" to "Date:",
        "Fiabilidad: integridad y copia externa. Ajustes, Almacenamiento, copias y fiabilidad, Fiabilidad. Integridad, copia externa, restauración, migración y expansión SD/USB." to "Reliability: integrity and external backup. Settings, Storage, backups and reliability, Reliability. Integrity, external backup, restore, migration and SD/USB expansion.",
        "Fija carpetas o álbumes para tenerlos sin conexión en este teléfono. Solo descarga, con cuota y Wi-Fi; nunca borra de NestStore." to "Pin folders or albums to have them offline on this phone. Download only, with quota and Wi-Fi; it never deletes from NestStore.",
        "Fijar carpeta o álbum…" to "Pin folder or album…",
        "Filtros avanzados de búsqueda" to "Advanced search filters",
        "Filtros cambiados: pulsa «Calcular» para actualizar la previsualización." to "Filters changed: tap «Calculate» to update the preview.",
        "Foto marcada a mano." to "Photo tagged manually.",
        "Foto nueva detectada: esperando Wi-Fi/batería para subir." to "New photo detected: waiting for Wi-Fi/battery to upload.",
        "Fotos de MediaStore." to "MediaStore photos.",
        "Fotos parecidas con contenido distinto (hash perceptual, umbral conservador). Compara antes de decidir: la papelera es lógica y siempre queda la que conserves." to "Similar photos with different content (perceptual hash, conservative threshold). Compare before deciding: trash is logical and the one you keep always remains.",
        "Frase maestra guardada hasta emparejar (vacío = no cambiar)" to "Master passphrase stored until pairing (empty = no change)",
        "Frase maestra vacía" to "Empty master passphrase",
        "Gestionar dispositivos necesita la frase maestra. Se usa solo para esta consulta y no se guarda en el teléfono." to "Managing devices requires the master passphrase. It is used only for this query and is not stored on the phone.",
        "Guardado cancelado: no se recibió destino." to "Save cancelled: no destination received.",
        "Guardado como copia editada." to "Saved as edited copy.",
        "Guardado como nueva versión." to "Saved as new version.",
        "Guardar como copia" to "Save as copy",
        "Guardar como nueva versión" to "Save as new version",
        "Guardar como álbum inteligente" to "Save as smart album",
        "Guardar copia…" to "Save copy…",
        "Guardar crea una versión nueva; la anterior queda en el historial." to "Saving creates a new version; the previous one stays in history.",
        "HTTP sin cifrar solo se permite hacia la LAN doméstica (IP privada o nombre .local). Para un servidor público usa https:// y no abras puertos en el router." to "Unencrypted HTTP is only allowed to the home LAN (private IP or .local name). For a public server use https:// and do not open router ports.",
        "Hash perceptual dHash de cada imagen; grupos con umbral conservador en Galería → Limpieza, con comparación visual antes de papelera lógica. Los exactos SHA-256 van aparte." to "Perceptual dHash of each image; groups with a conservative threshold in Gallery → Cleanup, with visual comparison before logical trash. Exact SHA-256 matches go separately.",
        "Hay una liberación anterior sin comprobar: verifícala antes de escanear de nuevo." to "There is an earlier free-up unchecked: verify it before scanning again.",
        "Histórico pausado. Lo ya subido se queda; los archivos nuevos siguen según tus interruptores y filtros." to "Historical upload paused. What is already uploaded stays; new files continue according to your switches and filters.",
        "Histórico pausado; los archivos nuevos siguen según tus interruptores y filtros." to "Historical upload paused; new files continue according to your switches and filters.",
        "Histórico: no incluido (solo archivos nuevos)." to "Historical: not included (new files only).",
        "Hoja de cálculo" to "Spreadsheet",
        "IP 100.x o nombre MagicDNS del servidor" to "Server 100.x IP or MagicDNS name",
        "Instala tu VPN en el móvil servidor y en cada móvil familiar. Fuera de casa, la URL de NestStore será esta dirección del túnel. NestStore no crea cuentas ni claves VPN." to "Install your VPN on the server phone and on each family phone. Away from home, the NestStore URL will be this tunnel address. NestStore creates no VPN accounts or keys.",
        "Integridad completa (puede tardar)" to "Full integrity (may take a while)",
        "Integridad sin ejecutar todavía." to "Integrity not run yet.",
        "Integridad vencida: se hará una muestra acotada con batería/temperatura adecuadas." to "Integrity overdue: a bounded sample will run with suitable battery/temperature.",
        "Introduce la frase maestra para emparejar de nuevo este teléfono, o cancela y hazlo cuando quieras desde Seguridad." to "Enter the master passphrase to pair this phone again, or cancel and do it whenever you want from Security.",
        "Introduce la frase maestra para emparejar este teléfono." to "Enter the master passphrase to pair this phone.",
        "Introduce la frase maestra una sola vez: se crea un token propio de este teléfono, revocable, y la frase deja de guardarse. Sin frase no hay emparejamiento." to "Enter the master passphrase once: a dedicated, revocable token for this phone is created, and the passphrase stops being stored. Without a passphrase there is no pairing.",
        "Introduce primero la frase maestra en Ajustes para buscar y emparejar." to "Enter the master passphrase in Settings first to search and pair.",
        "Invitación aceptada: ya eres parte de la familia en NestStore" to "Invitation accepted: you are now part of the family in NestStore",
        "Invitación no válida" to "Invalid invitation",
        "La APK descargada es de otro paquete; no se instala." to "The downloaded APK is for another package; it will not be installed.",
        "La APK descargada no es más nueva que la instalada." to "The downloaded APK is not newer than the installed one.",
        "La URL debe empezar por http:// o https://." to "The URL must start with http:// or https://.",
        "La URL del servidor no es válida." to "The server URL is not valid.",
        "La URL no contiene un servidor válido." to "The URL does not contain a valid server.",
        "La URL no debe contener parámetros ni fragmento." to "The URL must not contain parameters or a fragment.",
        "La URL no debe contener usuario ni contraseña." to "The URL must not contain a user or password.",
        "La URL no es válida." to "The URL is not valid.",
        "La actualización declara un nombre no válido." to "The update declares an invalid name.",
        "La actualización declara un tamaño no válido." to "The update declares an invalid size.",
        "La actualización no declara un SHA-256 válido." to "The update does not declare a valid SHA-256.",
        "La actualización no declara un versionCode válido." to "The update does not declare a valid versionCode.",
        "La actualización no declara versión." to "The update declares no version.",
        "La caché offline solo se actualiza por Wi-Fi." to "The offline cache only updates over Wi-Fi.",
        "La copia no coincide con el original (tamaño/SHA-256); se ha descartado." to "The copy does not match the original (size/SHA-256); it was discarded.",
        "La copia no coincide con el original (verificación SHA-256). No se ha dado por buena; reinténtalo." to "The copy does not match the original (SHA-256 verification). It was not accepted; retry.",
        "La descarga no coincide con el SHA-256 del servidor; no se comparte ni se abre." to "The download does not match the server SHA-256; it will not be shared or opened.",
        "La descarga no coincide con el original (tamaño/SHA-256); no se abre." to "The download does not match the original (size/SHA-256); it will not be opened.",
        "La dirección verificada de NestStore no es de la Wi-Fi local, así que no se creó el enlace. Conecta con la Wi-Fi de casa y reinténtalo." to "The verified NestStore address is not on the local Wi-Fi, so the link was not created. Connect to your home Wi-Fi and retry.",
        "La firma de la actualización no coincide con la app instalada; no se instala." to "The update signature does not match the installed app; it will not be installed.",
        "La foto reciente con miniatura." to "The recent photo with thumbnail.",
        "La frase de backup no se almacena ni en el servidor ni en este teléfono: sin ella el paquete .rdbk es irrecuperable. Programar crea el paquete en el NestStore; no es copia externa hasta descargarlo fuera y confirmar en Copias." to "The backup passphrase is stored neither on the server nor on this phone: without it the .rdbk package is unrecoverable. Scheduling creates the package in NestStore; it is not an external backup until you download it elsewhere and confirm in Backups.",
        "La frase maestra no es válida (401). Revisa que sea la misma que usas en la web del Drive." to "The master passphrase is not valid (401). Check it is the same one you use on the Drive web.",
        "La frase no se guarda en ningún sitio. Si la pierdes, la copia cifrada no se puede abrir: guárdala fuera del teléfono (papel/gestor)." to "The passphrase is stored nowhere. If you lose it, the encrypted backup cannot be opened: keep it outside the phone (paper/manager).",
        "La invitación es de otro servidor" to "The invitation is from another server",
        "La papelera está vacía. Lo que envíes aquí podrás restaurarlo." to "The trash is empty. What you move here can be restored.",
        "La papelera está vacía: no hay nada que restaurar." to "The trash is empty: there is nothing to restore.",
        "La papelera está vacía: no hay nada que vaciar." to "The trash is empty: there is nothing to empty.",
        "La portada elegida actual no está entre los archivos cargados; se conserva si no eliges otra." to "The currently chosen cover is not among the loaded files; it is kept if you do not choose another.",
        "La portada se elige al editar, cuando el álbum tenga archivos." to "The cover is chosen when editing, once the album has files.",
        "La prueba de redescubrimiento ya está en marcha." to "The rediscovery test is already running.",
        "La prueba falló. Revisa el último fallo en Ajustes → Diagnóstico." to "The test failed. Check the last crash in Settings → Diagnostics.",
        "La sincronización falló. Revisa el último fallo en Ajustes → Diagnóstico y reinténtalo." to "Sync failed. Check the last crash in Settings → Diagnostics and retry.",
        "La sincronización manual falló." to "Manual sync failed.",
        "La sincronización selectiva exige Wi-Fi." to "Selective sync requires Wi-Fi.",
        "La subida automática necesita acceso a tus fotos. Las notificaciones avisan del progreso y de copias listas. Puedes concederlos ahora o luego en Ajustes." to "Automatic upload needs access to your photos. Notifications report progress and ready backups. You can grant them now or later in Settings.",
        "La versión descargada no coincide con su SHA-256; no se comparte." to "The downloaded version does not match its SHA-256; it will not be shared.",
        "Las dos frases no coinciden; no se ha cifrado nada." to "The two passphrases do not match; nothing was encrypted.",
        "Lee texto de capturas/facturas en este teléfono (ML Kit latino on-device) y lo indexa en el el servidor para buscar por contenido." to "Reads text from screenshots/invoices on this phone (on-device Latin ML Kit) and indexes it on the server to search by content.",
        "Leyendo análisis local…" to "Reading local analysis…",
        "Leyendo carpetas de este teléfono…" to "Reading folders on this phone…",
        "Leyendo carpetas de este teléfono… Tu selección guardada se muestra igualmente." to "Reading folders on this phone… Your saved selection is shown anyway.",
        "Leyendo álbumes de NestStore…" to "Reading NestStore albums…",
        "Limpieza a papelera" to "Cleanup to trash",
        "Listar o revocar otros dispositivos pide la frase maestra en un diálogo y no la guarda. Un token de dispositivo no puede gestionar otros (403)." to "Listing or revoking other devices requires the master passphrase in a dialog and does not store it. A device token cannot manage others (403).",
        "Lo muestra la web del servidor nuevo en Clúster doméstico. Caduca en 10 minutos." to "The new server's web shows it in Home cluster. It expires in 10 minutes.",
        "Lo último primero, como la línea de tiempo." to "Latest first, like the timeline.",
        "Los cambios de esta sección se aplican al pulsar «Guardar configuración»." to "Changes in this section apply when you tap «Save settings».",
        "Los mayores del Drive. Enviar a la papelera es lógico y reversible." to "The largest in Drive. Moving to trash is logical and reversible.",
        "Límite de descargas" to "Download limit",
        "Límite de descargas no válido" to "Invalid download limit",
        "Línea de tiempo" to "Timeline",
        "Manifiesto de migración (sin secretos)" to "Migration manifest (no secrets)",
        "MediaStore no devuelve carpetas: revisa el permiso de fotos/vídeos en Sincronización → Permisos. Tu selección guardada se conserva." to "MediaStore returns no folders: check the photos/videos permission in Sync → Permissions. Your saved selection is kept.",
        "Miniatura generada y subida a NestStore." to "Thumbnail generated and uploaded to NestStore.",
        "Miniaturas pendientes" to "Pending thumbnails",
        "Miniaturas, duplicados, OCR, objetos, integridad y vídeo 720p se reparten entre nodos según capacidad, batería, temperatura, Wi-Fi y horario. OCR solo donde tesseract está instalado; objetos solo con comando de etiquetado. Sin capacidad, el trabajo espera visible en la cola." to "Thumbnails, duplicates, OCR, objects, integrity and 720p video are shared among nodes according to capacity, battery, temperature, Wi-Fi and schedule. OCR only where tesseract is installed; objects only with a tagging command. Without capacity, work waits visibly in the queue.",
        "Miniaturas/previews y originales pequeños (≤25 MiB) en almacenamiento privado de la app, solo por Wi-Fi, con eviction LRU. No es copia de seguridad y vaciarla no borra originales." to "Thumbnails/previews and small originals (≤25 MiB) in the app's private storage, Wi-Fi only, with LRU eviction. It is not a backup and clearing it does not delete originals.",
        "Mostrar también carpetas sin archivos para gestionarlas" to "Also show folders without files to manage them",
        "Mover repetidas a papelera…" to "Move repeats to trash…",
        "Movido de carpeta" to "Moved from folder",
        "Muestras Aurora claro/oscuro; el acento solo tiñe este álbum." to "Aurora light/dark swatches; the accent only tints this album.",
        "Más de 100 MB" to "Over 100 MB",
        "Más reciente" to "Most recent",
        "Método cambiado a definitivo: pulsa «Revisar y liberar» para revalidar y confirmar de nuevo." to "Method changed to permanent: tap «Review and free» to revalidate and confirm again.",
        "Móvil familiar" to "Family phone",
        "Música NestStore" to "NestStore Music",
        "Nada fijado o sin cuota." to "Nothing pinned or no quota.",
        "Nada sonando" to "Nothing playing",
        "NestStore convierte un móvil antiguo en tu servidor doméstico: tus fotos viven en casa, en tu Wi-Fi, sin cuentas ni nube. Este asistente deja este teléfono emparejado y sincronizando solo las fotos nuevas." to "NestStore turns an old phone into your home server: your photos live at home, on your Wi-Fi, with no accounts or cloud. This assistant leaves this phone paired and syncing only new photos.",
        "Neutro, como la galería." to "Neutral, like the gallery.",
        "Ninguna persona todavía." to "No people yet.",
        "Ninguno todavía en tu espacio ni compartido contigo." to "None yet in your space or shared with you.",
        "Ningún archivo de la selección sigue siendo liberable con seguridad. No se ha borrado nada." to "No file in the selection is still safely freeable. Nothing was deleted.",
        "No cabe: se alcanzó la cuota del Drive en el servidor." to "It does not fit: the Drive quota on the server was reached.",
        "No conservar esta copia" to "Do not keep this backup",
        "No es un texto de emparejamiento NestStore (debe empezar por neststore://pair)." to "It is not a NestStore pairing text (it must start with neststore://pair).",
        "No hay archivos en el Drive: no hay nada que enviar a la papelera." to "There are no files in Drive: nothing to move to trash.",
        "No hay archivos pendientes según estos filtros." to "There are no pending files according to these filters.",
        "No hay carpetas ni álbumes." to "There are no folders or albums.",
        "No hay dispositivos emparejados en el servidor." to "There are no paired devices on the server.",
        "No hay fotos visibles para marcar." to "There are no visible photos to tag.",
        "No hay objetivo de ese tipo todavía" to "No target of that type yet",
        "No hay paquete cifrado listo: ver estado y cifrar primero." to "No encrypted package ready: view status and encrypt first.",
        "No necesaria: dispositivo emparejado" to "Not needed: device paired",
        "No se eligió ningún archivo." to "No file was chosen.",
        "No se ha encolado ningún archivo." to "No file was queued.",
        "No se pudieron cargar los álbumes de alguna copia: la recomendación puede estar incompleta. Revisa cada tarjeta antes de mover nada." to "Albums for some backup could not be loaded: the recommendation may be incomplete. Check each card before moving anything.",
        "No se pudieron guardar los filtros; se restaura la selección anterior." to "Filters could not be saved; the previous selection is restored.",
        "No se pudo abrir el destino elegido para escribir." to "Could not open the chosen destination for writing.",
        "No se pudo abrir el selector de archivos." to "Could not open the file picker.",
        "No se pudo comprobar el resultado. El registro pendiente se conserva: pulsa «Comprobar ahora» antes de reintentar." to "The result could not be checked. The pending record is kept: tap «Check now» before retrying.",
        "No se pudo comprobar la actualización." to "The update could not be checked.",
        "No se pudo descargar la actualización." to "The update could not be downloaded.",
        "No se pudo iniciar la vista de cámara." to "Could not start the camera view.",
        "No se pudo preparar la actualización descargada." to "Could not prepare the downloaded update.",
        "No se pudo verificar el emparejamiento; se reintentará al conectar. Esta sesión usa la frase maestra." to "Pairing could not be verified; it will retry when connecting. This session uses the master passphrase.",
        "No se pudo verificar el servidor" to "The server could not be verified",
        "No se pudo verificar la identidad de NestStore fijado; no se envió la frase maestra. Conecta con la Wi-Fi de casa y reinténtalo." to "The pinned NestStore identity could not be verified; the master passphrase was not sent. Connect to your home Wi-Fi and retry.",
        "No subir nada" to "Upload nothing",
        "Nombre A–Z" to "Name A–Z",
        "Nombre Z–A" to "Name Z–A",
        "Nombre de la playlist" to "Playlist name",
        "Nombre guardado." to "Name saved.",
        "Nueva versión" to "New version",
        "Nuevo comentario" to "New comment",
        "Nuevo álbum inteligente" to "New smart album",
        "OCR pendiente" to "OCR pending",
        "Objetos/etiquetas pendientes" to "Objects/tags pending",
        "Ocultar los ocultos" to "Hide hidden items",
        "Operación no permitida con esta credencial (403): gestionar dispositivos necesita la frase maestra." to "Operation not allowed with this credential (403): managing devices requires the master passphrase.",
        "Opt-in y solo local, desactivado por defecto: marcas personas a mano en este nodo, sin reconocimiento facial ni plantillas biométricas, y nada se sube, se replica ni entra en copias. Actívalo y gestiónalo en Ajustes → Experiencia → Personas; borrarlo todo es un toque." to "Opt-in and local only, off by default: you tag people manually on this node, with no facial recognition or biometric templates, and nothing is uploaded, replicated or included in backups. Enable and manage it in Settings → Experience → People; deleting everything is one tap.",
        "PDF y documentos visibles en MediaStore (alcance limitado)." to "PDFs and documents visible in MediaStore (limited scope).",
        "Papelera (recomendado)" to "Trash (recommended)",
        "Papelera lógica recuperable, con confirmación exacta de número y tamaño. Nunca purga." to "Logical, recoverable trash, with exact count and size confirmation. It never purges.",
        "Papelera restaurada" to "Trash restored",
        "Papelera restaurada." to "Trash restored.",
        "Papelera vaciada" to "Trash emptied",
        "Papelera vaciada permanentemente." to "Trash emptied permanently.",
        "Papelera · se puede restaurar" to "Trash · can be restored",
        "Paquete creado. Falta descargarlo y copiarlo fuera." to "Package created. It still needs downloading and copying elsewhere.",
        "Pasará a ser el contenido actual como una versión nueva; la de ahora queda en el historial." to "It will become the current content as a new version; the current one stays in history.",
        "Pausar detiene las tandas históricas futuras; lo ya subido se queda y los archivos nuevos siguen su curso. Documentos/comprimidos solo se detectan si Android los expone en MediaStore; para un archivo concreto usa «Subir archivo…» en Sincronización." to "Pausing stops future historical batches; what is already uploaded stays and new files continue their course. Documents/archives are only detected if Android exposes them in MediaStore; for a specific file use «Upload file…» in Sync.",
        "Pedir papelera a Android" to "Ask Android for trash",
        "Pegar texto del QR del nodo nuevo" to "Paste the new node's QR text",
        "Pendiente: activa OCR en Ajustes → Análisis local y pulsa «Analizar ahora» (Wi-Fi/cargando)." to "Pending: enable OCR in Settings → Local analysis and tap «Analyze now» (Wi-Fi/charging).",
        "Perfil del servidor y servicios ligeros sin root (directorio/puerto propios, bajo demanda, parada por inactividad, solo LAN tras el proxy autenticado)." to "Server profile and lightweight no-root services (own directory/port, on demand, idle stop, LAN only behind the authenticated proxy).",
        "Permiso de fotos: concedido." to "Photos permission: granted.",
        "Permiso de fotos: pendiente." to "Photos permission: pending.",
        "Persona creada (solo en este nodo)." to "Person created (only on this node).",
        "Personas activado solo en este nodo." to "People enabled only on this node.",
        "Personas desactivado; los datos quedan ocultos hasta borrarlos." to "People disabled; data stays hidden until deleted.",
        "Personas es opt-in y solo local: desactivado por defecto, sin reconocimiento facial y sin plantillas biométricas. Solo guardas nombres que escribes tú y fotos que marcas a mano en este nodo; nada se sube, se replica ni entra en copias. Borrarlo todo es un toque." to "People is opt-in and local only: off by default, with no facial recognition and no biometric templates. You only store names you type and photos you tag manually on this node; nothing is uploaded, replicated or included in backups. Deleting everything is one tap.",
        "Plan de expansión SD/USB (en seco, no mueve datos)" to "SD/USB expansion plan (dry run, does not move data)",
        "Plantilla, acento y orden propios; la portada se elige al editar cuando tenga archivos." to "Own template, accent and order; the cover is chosen when editing once it has files.",
        "Playlist vacía." to "Playlist empty.",
        "Política del planificador" to "Scheduler policy",
        "Ponle un nombre al álbum." to "Give the album a name.",
        "Por carpeta (pendientes):" to "By folder (pending):",
        "Por carpeta local" to "By local folder",
        "Por carpeta:" to "By folder:",
        "Por defecto solo se suben las fotos nuevas desde la activación. Actívalo para subir también el carrete anterior; el servidor deduplica por SHA-256." to "By default only new photos since activation are uploaded. Enable it to also upload the earlier camera roll; the server deduplicates by SHA-256.",
        "Por defecto solo suben las fotos nuevas desde ahora; el histórico y las carpetas se eligen en Ajustes → Filtros de subida, con previsualización por tamaño. Los originales nunca se borran del teléfono." to "By default only new photos from now on are uploaded; historical and folders are chosen in Settings → Upload filters, with size preview. Originals are never deleted from the phone.",
        "Por fecha de captura, lo más reciente primero" to "By capture date, most recent first",
        "Por formato (pendientes):" to "By format (pending):",
        "Por subida y actividad reciente" to "By upload and recent activity",
        "Por tipo:" to "By type:",
        "Presentación" to "Slideshow",
        "Primera copia externa aún pendiente, sin forzar: puedes aplazar el recordatorio." to "First external backup still pending, not forced: you can snooze the reminder.",
        "Primera sincronización (solo fotos nuevas)" to "First sync (new photos only)",
        "Primero empareja este teléfono con el servidor (Ajustes → Seguridad)." to "Pair this phone with the server first (Settings → Security).",
        "Primero pulsa «Estado de fiabilidad» (y prepara un paquete en Copias si no hay ninguno)." to "Tap «Reliability status» first (and prepare a package in Backups if there is none).",
        "Primero pulsa «Ver estado» (y prepara un paquete en Copias si no hay ninguno)." to "Tap «View status» first (and prepare a package in Backups if there is none).",
        "Probando la última dirección conocida…" to "Trying the last known address…",
        "Programación desactivada. Las copias manuales de la pestaña Copias siguen igual." to "Schedule disabled. Manual backups in the Backups tab remain the same.",
        "Programado. Al vencer, el paquete se crea en el NestStore cuando consultes Copias/Ajustes; tendrás que descargarlo (cifrado si quieres) y confirmar." to "Scheduled. When due, the package is created in NestStore when you check Backups/Settings; you will need to download it (encrypted if you want) and confirm.",
        "Programar cada 7 días (recordatorio a los 3)" to "Schedule every 7 days (reminder at 3)",
        "Prueba de redescubrimiento: ignorando la última URL guardada…" to "Rediscovery test: ignoring the saved last URL…",
        "Prueba de redescubrimiento: ignorando la última URL…" to "Rediscovery test: ignoring the last URL…",
        "Puedes cerrar y retomarlo en Ajustes → Conexión → Asistente de instalación." to "You can close and resume it in Settings → Connection → Setup assistant.",
        "Pulsa para leer /api/v1/platform y /api/v1/services." to "Tap to read /api/v1/platform and /api/v1/services.",
        "Pulsa «Calcular» para ver el resumen antes de subir nada." to "Tap «Calculate» to see the summary before uploading anything.",
        "Pulsa «Probar conexión» para leer /api/stats." to "Tap «Test connection» to read /api/stats.",
        "Página (0 = inicio)" to "Page (0 = start)",
        "Quedarme con la de aquí" to "Keep the one here",
        "Quedarme con la del otro nodo" to "Keep the one on the other node",
        "Quitado del álbum" to "Removed from album",
        "Quitar de este álbum" to "Remove from this album",
        "Quitar todos los fijados" to "Remove all pins",
        "Raíz / sin carpeta" to "Root / no folder",
        "Recientes, destacados, álbumes, carpetas y compartidos" to "Recent, starred, albums, folders and shared",
        "Recomendado para el histórico: OCR/etiquetado consumen CPU y batería de este teléfono." to "Recommended for historical upload: OCR/tagging consume this phone's CPU and battery.",
        "Recuerdo oculto. Recupéralo con «Mostrar ocultos»." to "Memory hidden. Recover it with «Show hidden».",
        "Recuerdo visible de nuevo." to "Memory visible again.",
        "Recupera la fecha de captura de los archivos que ya están en el servidor usando las fechas de este teléfono, sin volver a subirlos ni activar el histórico. Primero usa los ya sincronizados; después calcula el SHA-256 del resto detectado para emparejarlo. Puedes cancelarlo." to "Recovers the capture date of files already on the server using this phone's dates, without re-uploading them or enabling historical upload. First it uses already synced ones; then it computes the SHA-256 of the rest detected to match them. You can cancel it.",
        "Recuperación de fechas cancelada." to "Date recovery cancelled.",
        "Recuperando fechas originales (automático, sin subir nada)…" to "Recovering original dates (automatic, without uploading anything)…",
        "Recuperando fechas originales (sin subir nada)…" to "Recovering original dates (without uploading anything)…",
        "Reintentando la última dirección conocida…" to "Retrying the last known address…",
        "Reparando réplicas…" to "Repairing replicas…",
        "Reproducción de música en segundo plano" to "Background music playback",
        "Respuesta de invitación incompleta" to "Incomplete invitation response",
        "Respuesta vacía del servidor." to "Empty response from the server.",
        "Restauración guiada (dry-run, no toca datos)" to "Guided restore (dry-run, does not touch data)",
        "Restaurando la papelera…" to "Restoring the trash…",
        "Restaurar devuelve el archivo a su carpeta. Vaciar definitivamente sigue en Papelera, con su confirmación reforzada." to "Restoring returns the file to its folder. Permanently emptying remains in Trash, with its reinforced confirmation.",
        "Restaurar devuelve todo a su carpeta. Vaciar es permanente y pide confirmación reforzada; no hay auto-purga." to "Restoring returns everything to its folder. Emptying is permanent and requires reinforced confirmation; there is no auto-purge.",
        "Restaurar tema de fábrica" to "Restore factory theme",
        "Restaurar una versión antigua crea una versión nueva con ese contenido: la actual no se pierde. La subida automática nunca crea versiones; sí la manual con el mismo nombre en la misma carpeta." to "Restoring an old version creates a new version with that content: the current one is not lost. Automatic upload never creates versions; manual upload with the same name in the same folder does.",
        "Resto de archivos visibles en MediaStore (alcance limitado)." to "Other files visible in MediaStore (limited scope).",
        "Revalidando selección…" to "Revalidating selection…",
        "Ruta e historia en orden cronológico." to "Path and history in chronological order.",
        "SHA-256 de evidencia no válido" to "Invalid evidence SHA-256",
        "SHA-256 no coincide: borra ese archivo y reinténtalo; no lo des por válido." to "SHA-256 does not match: delete that file and retry; do not accept it as valid.",
        "Saturación" to "Saturation",
        "Se actualizan solos según su regla; puedes renombrarlos, pausarlos, incluir/excluir fotos y convertirlos en álbum normal." to "They update by themselves according to their rule; you can rename them, pause them, include/exclude photos and convert them to a regular album.",
        "Se arrancan bajo demanda donde estén colocados, con sus datos migrados y copia standby: si ese nodo cae, otro lo levanta." to "They start on demand where they are placed, with their data migrated and a standby copy: if that node falls, another starts it.",
        "Se borra cualquier dato de personas/caras y queda desactivado. Hoy no hay plantillas, pero el borrado es total e idempotente." to "Any people/faces data is deleted and it stays off. Today there are no templates, but deletion is total and idempotent.",
        "Se borran el nombre y las marcas; ninguna foto se toca." to "The name and tags are deleted; no photo is touched.",
        "Se borrará solo la caché local de este teléfono. Los originales de NestStore no se tocan; la caché no es copia de seguridad." to "Only this phone's local cache will be deleted. NestStore originals are not touched; the cache is not a backup.",
        "Se copiarán sus objetos a los demás nodos hasta completar las réplicas deseadas. No se borra nada de ese móvil; después podrás retirarlo." to "Its objects will be copied to the other nodes until the desired replicas are complete. Nothing is deleted from that phone; afterwards you can remove it.",
        "Se crea su espacio personal. Después invítalo con QR: su móvil quedará emparejado como él, sin frase maestra." to "Their personal space is created. Then invite them with QR: their phone will be paired as them, without the master passphrase.",
        "Se desactivará Lugares y se borrarán todas las zonas guardadas. Las fotos no se tocan." to "Places will be disabled and all saved areas deleted. Photos are not touched.",
        "Se esperaban 72 píxeles 9x8" to "72 9x8 pixels were expected",
        "Se guardará la zona redondeada (~111 m) de las fotos con GPS EXIF, solo en tu NestStore. No viaja en compartidos ni en copias. Puedes desactivarlo y borrar todo cuando quieras." to "The rounded area (~111 m) of photos with EXIF GPS will be stored, only in your NestStore. It does not travel in shares or backups. You can disable it and delete everything whenever you want.",
        "Se leerá la ubicación guardada en la foto solo ahora, en tu red local. No se guarda en el servidor ni se incluye en enlaces compartidos." to "The location stored in the photo will be read only now, on your local network. It is not stored on the server or included in shared links.",
        "Se perdió la Wi-Fi; sincronización pausada." to "Wi-Fi was lost; sync paused.",
        "Se perdió qué paquete descargar (la app se reinició). Vuelve a pulsar «Descargar»." to "Which package to download was lost (the app restarted). Tap «Download» again.",
        "Se subirán por Wi-Fi; el original no se borra." to "They will upload over Wi-Fi; the original is not deleted.",
        "Se superó el límite de tamaño." to "The size limit was exceeded.",
        "Seleccionar los archivos visibles en esta vista" to "Select the visible files in this view",
        "Servicios en cualquier nodo" to "Services on any node",
        "Servicios ligeros sin root:" to "Lightweight no-root services:",
        "Servidor NestStore fijado desde el enlace de emparejamiento; introduce la frase para emparejar." to "NestStore server pinned from the pairing link; enter the passphrase to pair.",
        "Si una foto nueva tarda mucho en subir con la app cerrada, la capa del fabricante puede estar restringiéndola: en esos ajustes permite actividad en segundo plano / sin restricciones para NestStore. No hace falta si sube en minutos." to "If a new photo takes a long time to upload with the app closed, the manufacturer's layer may be restricting it: in those settings allow background activity / unrestricted for NestStore. It is not needed if it uploads in minutes.",
        "Similares por hash perceptual, texto en imágenes (OCR) y etiquetas de objetos/escenas. Todo se calcula en este teléfono sin nube; el servidor solo guarda el resultado y lo indexa (FTS5) para buscar. Nada se borra automáticamente." to "Similar by perceptual hash, text in images (OCR) and object/scene tags. Everything is computed on this phone without cloud; the server only stores the result and indexes it (FTS5) for searching. Nothing is deleted automatically.",
        "Sin actividad todavía." to "No activity yet.",
        "Sin archivos manuales. Pulsa «Subir archivo…» para encolar un PDF, ZIP, vídeo o cualquier otro archivo." to "No manual files. Tap «Upload file…» to queue a PDF, ZIP, video or any other file.",
        "Sin archivos todavía: se ordenarán al añadirlos, al final en orden de llegada." to "No files yet: they will be ordered when added, at the end in arrival order.",
        "Sin cambios que guardar." to "No changes to save.",
        "Sin cambios." to "No changes.",
        "Sin carpetas todavía: aparecerán al subir archivos." to "No folders yet: they will appear when files are uploaded.",
        "Sin carpetas/álbumes fijados." to "No pinned folders/albums.",
        "Sin catálogo de servicios (servidor anterior a 1.18.0)." to "No service catalogue (server older than 1.18.0).",
        "Sin cola pendiente." to "No pending queue.",
        "Sin comentarios todavía." to "No comments yet.",
        "Sin conexión con el servidor. Comprueba la Wi-Fi de casa y que el servidor está encendido; se reintentará sin perder el estado." to "No connection to the server. Check your home Wi-Fi and that the server is on; it will retry without losing state.",
        "Sin datos de nodos" to "No node data",
        "Sin destacados todavía. Marca un favorito desde el detalle o la selección." to "No starred items yet. Mark a favourite from the detail or selection.",
        "Sin documentos visibles." to "No visible documents.",
        "Sin duplicados vivos." to "No live duplicates.",
        "Sin emparejar. Introduce la frase maestra en Ajustes → Seguridad para emparejar este teléfono." to "Not paired. Enter the master passphrase in Settings → Security to pair this phone.",
        "Sin emparejar. Introduce la frase maestra en Ajustes → Seguridad." to "Not paired. Enter the master passphrase in Settings → Security.",
        "Sin emparejar. Introduce la frase maestra una sola vez para emparejar este teléfono automáticamente." to "Not paired. Enter the master passphrase once to pair this phone automatically.",
        "Sin emparejar: introduce la frase maestra en Ajustes." to "Not paired: enter the master passphrase in Settings.",
        "Sin enlaces temporales. Crea uno desde un archivo, carpeta o álbum." to "No temporary links. Create one from a file, folder or album.",
        "Sin etiquetas. Se puede buscar y filtrar por ellas." to "No tags. You can search and filter by them.",
        "Sin fallos registrados en esta instalación." to "No crashes recorded in this installation.",
        "Sin fijados (la caché local se conserva)." to "No pins (the local cache is kept).",
        "Sin filas válidas; se mantendría el tema actual." to "No valid rows; the current theme would be kept.",
        "Sin filtros" to "No filters",
        "Sin grupos similares. Activa «Similares» en Ajustes → Análisis local (opt-in) o calcula los hashes en el servidor desde ahí." to "No similar groups. Enable «Similar» in Settings → Local analysis (opt-in) or compute hashes on the server from there.",
        "Sin límite" to "No limit",
        "Sin notas de la versión." to "No release notes.",
        "Sin permiso de cámara: pega el texto del QR a mano en Ajustes → Clúster." to "No camera permission: paste the QR text manually in Settings → Cluster.",
        "Sin pistas para descargar." to "No tracks to download.",
        "Sin pistas visibles. Sube audio o pide el servicio Música al administrador." to "No visible tracks. Upload audio or ask the administrator for the Music service.",
        "Sin programar." to "Not scheduled.",
        "Sin repetir" to "No repeat",
        "Sin selección" to "No selection",
        "{} seleccionado" to "{} selected",
        "{} seleccionados" to "{} selected",
        "Sin subcarpetas con contenido aquí." to "No subfolders with content here.",
        "Sin sugerencias todavía (opt-in en Ajustes → Análisis local)." to "No suggestions yet (opt-in in Settings → Local analysis).",
        "Sin texto extraíble. Descárgalo desde la galería o activa el OCR local en Análisis." to "No extractable text. Download it from the gallery or enable local OCR in Analysis.",
        "Sin vista previa para este archivo." to "No preview for this file.",
        "Sin álbum" to "No album",
        "Sobrio y ordenado por nombre." to "Sober and ordered by name.",
        "Solo accionables: sync atascada >24 h, poco espacio, copia lista o enlace a punto de expirar. Sin nube." to "Actionable only: sync stuck >24 h, low space, backup ready or link about to expire. No cloud.",
        "Solo con Wi-Fi (no red medida)" to "Wi-Fi only (not metered network)",
        "Solo cuando esté cargando" to "Only while charging",
        "Solo las carpetas elegidas" to "Only the chosen folders",
        "Solo local y manual: sin reconocimiento ni plantillas, nada sale de este nodo ni entra en copias. ¿Das tu consentimiento?" to "Local and manual only: no recognition or templates, nothing leaves this node or enters backups. Do you consent?",
        "Solo se borra la lista; las pistas siguen en NestStore." to "Only the list is deleted; tracks stay in NestStore.",
        "Solo se borra la regla; ningún archivo se toca." to "Only the rule is deleted; no file is touched.",
        "Solo se olvida el registro local; no deshace nada de lo que Android hiciera. Después escanea de nuevo para ver qué queda." to "Only the local record is forgotten; it does not undo anything Android did. Then scan again to see what remains.",
        "Solo se retira si la evacuación está completa. Los bytes seguirán en ese móvil hasta que lo borres tú." to "It is only removed if evacuation is complete. The bytes will stay on that phone until you delete them.",
        "Solo sirve para emparejar este teléfono: al conectar con el el servidor se crea un token propio revocable y la frase maestra deja de guardarse. Mientras tanto se guarda cifrada con Android Keystore; déjala vacía si ya está guardada o si el dispositivo ya está emparejado." to "It is only for pairing this phone: when connecting to the server, a dedicated revocable token is created and the master passphrase stops being stored. Meanwhile it is stored encrypted with Android Keystore; leave it empty if it is already stored or if the device is already paired.",
        "Streaming desde el servidor (Range autenticado)" to "Streaming from the server (authenticated Range)",
        "Subida automática a NestStore por la Wi-Fi de casa, sin Tailscale en este teléfono. Fuera de casa queda pendiente." to "Automatic upload to NestStore over your home Wi-Fi, without Tailscale on this phone. Away from home it stays pending.",
        "Subida automática: activada." to "Automatic upload: on.",
        "Subida automática: pausada." to "Automatic upload: paused.",
        "Subida ↑" to "Upload ↑",
        "Subida ↓" to "Upload ↓",
        "Subidas, papelera, álbumes y compartidos recientes" to "Recent uploads, trash, albums and shares",
        "Subir a este álbum" to "Upload to this album",
        "Subir nueva versión…" to "Upload new version…",
        "Tamaño de evidencia no válido" to "Invalid evidence size",
        "Tamaño ↑" to "Size ↑",
        "Tamaño ↓" to "Size ↓",
        "Tarjetas suaves, radios amplios, primario marcado y navegación en píldora." to "Soft cards, wide radii, strong primary and pill navigation.",
        "Tema claro siempre, aunque Android esté en oscuro." to "Light theme always, even if Android is dark.",
        "Tema oscuro siempre, aunque Android esté en claro." to "Dark theme always, even if Android is light.",
        "Tema: CSV importado activo (con fallback seguro)." to "Theme: imported CSV active (with safe fallback).",
        "Tengo una invitación…" to "I have an invitation…",
        "Texto OCR y etiquetas automáticas calculados en este teléfono (opt-in en Ajustes). Las sugeridas puedes aceptarlas o rechazarlas; no se mezclan con tus etiquetas." to "OCR text and automatic tags computed on this phone (opt-in in Settings). You can accept or reject suggested ones; they do not mix with your tags.",
        "Texto de emparejamiento vacío." to "Empty pairing text.",
        "Texto demasiado largo para QR local (máx. versión 10-M)" to "Text too long for local QR (max. version 10-M)",
        "Texto secundario y bordes al máximo contraste." to "Secondary text and borders at maximum contrast.",
        "Tipo de archivo" to "File type",
        "Tipo de evidencia no válido" to "Invalid evidence type",
        "Toca para cambiar: usuario, tipo, objetivo y permiso. «Sin acceso» deniega aunque el espacio lo permita." to "Tap to change: user, type, target and permission. «No access» denies even if the space allows it.",
        "Toda la actividad" to "All activity",
        "Todas excepto las excluidas" to "All except excluded ones",
        "Todas · raíz del Drive" to "All · Drive root",
        "Todavía no has creado enlaces temporales. Comparte un archivo, carpeta o álbum desde la galería." to "You have not created temporary links yet. Share a file, folder or album from the gallery.",
        "Todavía no hay archivos aquí. Sube el primero con el botón «Subir archivo»." to "No files here yet. Upload the first one with the «Upload file» button.",
        "Todavía no hay diagnóstico de descubrimiento." to "No discovery diagnostics yet.",
        "Todavía no hay fotos aquí." to "No photos here yet.",
        "Todavía no hay paquetes. Crea el primero cuando haya datos sin copia externa." to "No packages yet. Create the first one when there is data without an external backup.",
        "Todavía no hay álbumes. Crea el primero y añade archivos desde la selección o el detalle." to "No albums yet. Create the first one and add files from selection or detail.",
        "Todavía no se ha escaneado en busca de espacio liberable." to "Freeable space has not been scanned yet.",
        "Todavía no se ha procesado ninguna foto ni vídeo." to "No photo or video has been processed yet.",
        "Todo a la papelera" to "Everything to trash",
        "Todo el Drive está ahora en la papelera. Puedes restaurarlo desde Galería → Papelera." to "The whole Drive is now in the trash. You can restore it from Gallery → Trash.",
        "Todo sincronizado con el servidor." to "Everything synced with the server.",
        "Todos los familiares podrán ver y añadir fotos a este álbum del espacio Familia." to "All family members will be able to view and add photos to this Family space album.",
        "Transcodificar vídeos a 720p" to "Transcode videos to 720p",
        "Tus servicios" to "Your services",
        "Tus álbumes tematizados en el servidor" to "Your themed albums on the server",
        "Ubicación consultada." to "Location checked.",
        "Un archivo concreto de este álbum." to "A specific file from this album.",
        "Un solo nodo: funcionalidad completa. Añade otro móvil antiguo escaneando su QR para ganar espacio y réplicas." to "One node: full functionality. Add another old phone by scanning its QR to gain space and replicas.",
        "Vaciando la papelera…" to "Emptying the trash…",
        "Varios móviles antiguos como un solo NestStore: una biblioteca transparente, subida al nodo menos cargado y lectura del más rápido. Con un nodo ya hay funcionalidad completa." to "Several old phones as a single NestStore: a transparent library, upload to the least loaded node and reading from the fastest. With one node there is already full functionality.",
        "Ver estado de la programación" to "View schedule status",
        "Ver estado en el servidor" to "View status on the server",
        "Ver estado primero: hace falta un paquete listo para simular." to "View status first: a ready package is needed to simulate.",
        "Ver estado y zonas" to "View status and areas",
        "Ver fijados y estado" to "View pins and status",
        "Ver mi perfil de dispositivo" to "View my device profile",
        "Ver texto y etiquetas automáticas" to "View automatic text and tags",
        "Ver ubicación EXIF (opcional)" to "View EXIF location (optional)",
        "Verificado en el servidor no es un backup externo. Si un archivo no tiene copia externa confirmada, tras liberarlo quedará una sola copia: la de NestStore. La previsualización y la confirmación lo señalan con recuento y tamaño exactos." to "Verified on the server is not an external backup. If a file has no confirmed external backup, after freeing it only one copy will remain: the NestStore one. The preview and confirmation flag it with exact count and size.",
        "Viendo la edición." to "Viewing the edit.",
        "Visor de texto (PDF/DOCX/… extraído en el servidor o por OCR local) y edición ligera de texto con versiones: guardar nunca pisa el anterior." to "Text viewer (PDF/DOCX/… extracted on the server or by local OCR) and light text editing with versions: saving never overwrites the previous one.",
        "Volver a álbumes" to "Back to albums",
        "Volvió el diálogo del sistema pero no consta qué se pidió (¿proceso reiniciado?). Escanea de nuevo para comprobar qué queda en el teléfono." to "The system dialog returned but what was requested is not recorded (process restarted?). Scan again to check what remains on the phone.",
        "Vídeos de MediaStore; además manda su interruptor de subida." to "MediaStore videos; their upload switch also applies.",
        "Vídeos nuevos: activados, permiso concedido." to "New videos: on, permission granted.",
        "Vídeos nuevos: activados, permiso pendiente." to "New videos: on, permission pending.",
        "Ya hay una operación de liberación en marcha." to "A free-up operation is already running.",
        "Ya hay una operación masiva en curso." to "A bulk operation is already in progress.",
        "Ya hay una recuperación de fechas en marcha." to "A date recovery is already running.",
        "Ya hay una sincronización en marcha." to "A sync is already running.",
        "Ya puedes sincronizar. Recuerda: subido a NestStore no es copia externa; prepara la segunda copia en la pestaña Copias cuando puedas." to "You can sync now. Remember: uploaded to NestStore is not an external backup; prepare the second copy in the Backups tab when you can.",
        "Ya tienes la última versión." to "You already have the latest version.",
        "acción de servicio no válida" to "invalid service action",
        "ahora está protegido (favorito/reciente)" to "now protected (favourite/recent)",
        "análisis local" to "local analysis",
        "arranque del teléfono" to "phone boot",
        "batería baja sin cargar" to "low battery not charging",
        "bloqueado por dependencias" to "blocked by dependencies",
        "cambió de tamaño o fecha de modificación" to "changed size or modification date",
        "carpeta no seleccionada" to "folder not selected",
        "conserva la fecha original" to "keeps the original date",
        "contenido por cargar" to "content to load",
        "dHash necesita una matriz 8x9" to "dHash needs an 8x9 matrix",
        "dispositivo sin emparejar" to "device not paired",
        "el servidor no dio el id del archivo; miniatura pendiente" to "the server did not give the file id; thumbnail pending",
        "es la copia más antigua" to "it is the oldest backup",
        "este servidor" to "this server",
        "falló" to "failed",
        "foto nueva" to "new photo",
        "foto/vídeo nuevo detectado" to "new photo/video detected",
        "galería" to "gallery",
        "hace menos de un minuto" to "less than a minute ago",
        "miniatura vídeo (retriever)" to "video thumbnail (retriever)",
        "modificación local" to "local modification",
        "ninguna carpeta elegida" to "no folder chosen",
        "ninguna; puede sincronizar por Wi-Fi." to "none; it can sync over Wi-Fi.",
        "no se encontró" to "not found",
        "nueva versión explícita" to "explicit new version",
        "optimización de batería activa para la app" to "battery optimization active for the app",
        "original pequeño" to "small original",
        "papelera del sistema" to "system trash",
        "periódica 6 h" to "periodic 6 h",
        "próximo intento: en cuanto Android lo permita" to "next attempt: as soon as Android allows",
        "reconciliación ligera" to "light reconciliation",
        "red+servidor %.2f MiB/s" to "network+server %.2f MiB/s",
        "restaurada de una anterior" to "restored from an earlier one",
        "selección" to "selection",
        "sin acceso" to "no access",
        "sin candidatos" to "no candidates",
        "sin colocar (bajo demanda en este servidor)" to "not placed (on demand on this server)",
        "sin derivado utilizable" to "no usable derivative",
        "sin elementos" to "no items",
        "sin emparejar" to "not paired",
        "sin extensión" to "no extension",
        "sin fecha" to "no date",
        "sin formatos excluidos" to "no excluded formats",
        "sin permiso de fotos" to "no photos permission",
        "sin red no medida (Wi-Fi de casa no detectada)" to "no unmetered network (home Wi-Fi not detected)",
        "sin registro en esta versión." to "no record in this version.",
        "sin trazas de gesto" to "no gesture traces",
        "sincronización manual" to "manual sync",
        "solo papelera" to "trash only",
        "su contenido ya no coincide con el de NestStore" to "its content no longer matches the NestStore one",
        "subida automática pausada en Ajustes" to "automatic upload paused in Settings",
        "subida manual mismo nombre" to "manual upload same name",
        "sí ★" to "yes ★",
        "toda la biblioteca visible" to "the whole visible library",
        "todas las carpetas" to "all folders",
        "todavía ninguno." to "none yet.",
        "token de dispositivo" to "device token",
        "un número desconocido de archivos" to "an unknown number of files",
        "vacía" to "empty",
        "vacío" to "empty",
        "ya no está en el teléfono" to "no longer on the phone",
        "ya no está vivo en el servidor" to "no longer live on the server",
        "«Borrar todo» envía todo el Drive de NestStore a la papelera (lógico y recuperable). «Vaciar papelera» borra definitivamente solo lo que ya está en la papelera y pide escribir VACIAR. Nada afecta a los originales de este teléfono y no hay auto-purga." to "«Delete everything» moves the whole NestStore Drive to trash (logical and recoverable). «Empty trash» permanently deletes only what is already in trash and asks you to type VACIAR. Nothing affects originals on this phone and there is no auto-purge.",
        "«Subir a este álbum» sube archivos nuevos desde el teléfono. Para archivos que ya están en el Drive usa «Añadir a álbum» desde la selección múltiple o el detalle." to "«Upload to this album» uploads new files from the phone. For files already in Drive use «Add to album» from multi-selection or detail.",
        "«Todas excepto…»: sube todo salvo las carpetas que apagues. «Solo elegidas»: solo sube las carpetas que enciendas. Apagar una carpeta apaga también sus subcarpetas." to "«All except…»: uploads everything except folders you turn off. «Only selected»: only uploads folders you turn on. Turning a folder off also turns off its subfolders.",
        "Álbum actualizado" to "Album updated",
        "Álbum actualizado." to "Album updated.",
        "Álbum borrado" to "Album deleted",
        "Álbum creado" to "Album created",
        "Álbum inteligente borrado." to "Smart album deleted.",
        "Álbum inteligente creado." to "Smart album created.",
        "×1 = solo en un nodo (como hoy). ×2/×3 = réplicas en otros nodos: si uno se apaga, la biblioteca replicada se sigue viendo. Cambiarlo pide la frase maestra." to "×1 = only on one node (as today). ×2/×3 = replicas on other nodes: if one turns off, the replicated library keeps showing. Changing it requires the master passphrase.",
        "Últimos 12 meses" to "Last 12 months",
        "álbum tematizado" to "themed album",
        "última dirección conocida" to "last known address",
        "✓ Todas excepto…" to "✓ All except…",
        "＋ Nueva carpeta…" to "＋ New folder…",
        "Buscar NestStore y reintentar" to "Find NestStore and retry",
        "Buscar en mi Wi-Fi" to "Search on my Wi-Fi",
        "Activar Lugares y buscar GPS" to
            "Enable Places and search GPS",
        "Pedir borrado a Android" to "Ask Android to delete",
        "Volver a Limpieza" to "Back to Cleanup",
        "Salir" to "Exit", "Limpieza" to "Cleanup",
        "Buscar GPS en mis fotos" to "Search GPS in my photos",
        "Ver estado y zonas" to "View status and areas",
        // -- Servidor: fiabilidad mostrada --
        "1. Crear el paquete (en el servidor aún no es copia externa)" to "1. Create the package (on the server it is not an external backup yet)",
        "2. Descargarlo verificando tamaño y SHA-256" to "2. Download it verifying size and SHA-256",
        "3. Copiarlo fuera de NestStore (disco/PC/nube) y comprobar que se lee allí" to "3. Copy it outside NestStore (disk/PC/cloud) and check it reads there",
        "4. Confirmar con la evidencia (tipo + SHA-256 + tamaño): sin evidencia el servidor no confirma" to "4. Confirm with the evidence (type + SHA-256 + size): without evidence the server does not confirm",
        "5. (Opcional, recomendado) Ensayar la restauración en temporal y guardar también el SHA-256 del paquete fuera de NestStore" to "5. (Optional, recommended) Rehearse restoring in a temporary area and also keep the package SHA-256 outside NestStore",
        "La primera copia no se fuerza: puedes aplazar el recordatorio; hasta confirmarla hay una sola copia real de lo no respaldado." to "The first copy is not forced: you can snooze the reminder; until you confirm it there is only one real copy of unbacked data.",
        "Enchufa el móvil servidor; las comprobaciones pesadas se aplazan solas." to "Plug in the server phone; heavy checks snooze themselves.",
        "Ventila/aleja el móvil de fuentes de calor y revisa que no esté cargando bajo carga." to "Ventilate/move the phone away from heat sources and check it is not charging under load.",
        "Vigila la ventilación del móvil servidor." to "Watch the server phone's ventilation.",
        "Poco espacio libre en el móvil servidor" to "Low free space on the server phone",
        "Haz copia externa y libera espacio con la herramienta segura (nada se borra solo)." to "Make an external backup and free space with the safe tool (nothing deletes by itself).",
        "Cuota casi llena" to "Quota almost full",
        "Copia externa confirmada y después libera espacio o amplía con SD/USB (plan en Fiabilidad)." to "Confirmed external backup, then free space or expand with SD/USB (plan in Reliability).",
        "Cuota por encima del 80%" to "Quota above 80%",
        "Prepara copia externa; valora expansión SD/USB." to "Prepare an external backup; consider SD/USB expansion.",
        "Copia externa pendiente" to "External backup pending",
        "Sigue la guía de Copias (crear → descargar verificado → fuera → confirmar con evidencia) o aplaza el recordatorio." to "Follow the Backups guide (create → verified download → outside → confirm with evidence) or snooze the reminder.",
        "Aún no hay copia externa confirmada. Sin prisa ni obligación: cuando quieras, la guía de Copias lo hace en 4 pasos." to "There is no confirmed external backup yet. No rush or obligation: whenever you want, the Backups guide does it in 4 steps.",
        "La última integridad encontró problemas" to "The last integrity check found problems",
        "Revisa el detalle (ausentes/corruptos) y recupera desde la copia externa; no borres nada a ciegas." to "Check the detail (missing/corrupt) and recover from the external backup; do not delete anything blindly.",
        "Comprobación de integridad vencida" to "Integrity check overdue",
        "Se ejecutará una muestra acotada al consultar Fiabilidad con batería/temperatura adecuadas, o lánzala manualmente." to "A bounded sample will run when you check Reliability with suitable battery/temperature, or run it manually.",
        "Sin acciones pendientes de fiabilidad." to "No pending reliability actions.",
        "Un nodo basta: migrar = manifiesto sin secretos + paquetes verificados + re-emparejar; el origen no se borra solo." to "One node is enough: migrating = secret-free manifest + verified packages + pairing again; the source is not deleted by itself.",
        "Solo diagnóstico: no se ha borrado ni reparado nada. Un objeto corrupto/ausente se recupera desde la copia externa, no se inventa." to "Diagnosis only: nothing was deleted or repaired. A corrupt/missing object is recovered from the external backup, not invented.",
        "Recordatorio aplazado. La guía sigue en Copias cuando quieras; nada se ha creado ni confirmado." to "Reminder snoozed. The guide remains in Backups whenever you want; nothing was created or confirmed.",
        "La cuota de expansión es solo un plan: no cambia la cuota en caliente ni mueve datos." to "The expansion quota is only a plan: it does not change the quota live or move data.",
        "Ensayo de restauración (temporal)" to "Restore rehearsal (temporary)",
        "Migración sin secretos" to "Secret-free migration",
        "Plan de expansión (en seco)" to "Expansion plan (dry run)",
        "Integridad muestra" to "Integrity sample",
        "Recordatorio aplazado" to "Reminder snoozed",
        // -- Residual auditoría ampliada --
        "Cualquier otro formato visible en MediaStore." to "Any other format visible in MediaStore.",
        "Audio de MediaStore; pide permiso de audio al activarlo." to "MediaStore audio; asks for audio permission when enabled.",
        "Buscando NestStore en la Wi-Fi…" to "Searching for NestStore on Wi-Fi…",
        "Buscando NestStore en la red local…" to "Searching for NestStore on the local network…",
        "Buscando NestStore en tu Wi-Fi…" to "Searching for NestStore on your Wi-Fi…",
        "Cabecera no reconocida; se esperaba token,style,palette,mode,value." to "Unrecognised header; expected token,style,palette,mode,value.",
        "Conflictos de metadatos" to "Metadata conflicts",
        "Consulta de hashes cancelada." to "Hash query cancelled.",
        "Datos de personas borrados." to "People data deleted.",
        "Datos de personas borrados; sigue desactivado." to "People data deleted; it stays off.",
        "Escribe la URL del servidor." to "Enter the server URL.",
        "Escribe la frase maestra." to "Enter the master passphrase.",
        "Faltan server_id o url en el texto de emparejamiento." to "Missing server_id or url in the pairing text.",
        "Fechas ya conocidas" to "Dates already known",
        "IP/host del servidor en tu WireGuard" to "Server IP/host in your WireGuard",
        "Integridad de objetos" to "Object integrity",
        "Invitado revocado al instante." to "Guest revoked instantly.",
        "Mapa de nodos" to "Node map",
        "Menos de 1 MB" to "Under 1 MB",
        "No se pudo abrir el destino elegido" to "Could not open the chosen destination",
        "No se pudo codificar la miniatura." to "Could not encode the thumbnail.",
        "No se pudo decodificar la imagen" to "Could not decode the image",
        "No se pudo leer el registro de fallos." to "Could not read the crash log.",
        "No se pudo obtener el recuento" to "Could not get the count",
        "Personas (opt-in, solo local)" to "People (opt-in, local only)",
        "Publicar filtros de este dispositivo" to "Publish this device's filters",
        "Que lo escanee o pegue en su app NestStore. Un solo uso, caduca en 72 h y no contiene la frase maestra." to "Have them scan or paste it in their NestStore app. Single use, expires in 72 h and does not contain the master passphrase.",
        "Quitado de favoritos" to "Removed from favourites",
        "Quitado de favoritos." to "Removed from favourites.",
        "Quitar de favoritos" to "Remove from favourites",
        "Quitar de la cola" to "Remove from queue",
        "Releyendo hashes vivos de NestStore…" to "Re-reading live hashes from NestStore…",
        "Restaurado en limpieza" to "Restored in cleanup",
        "Sigue el modo claro u oscuro de Android." to "Follows Android's light or dark mode.",
        "Solo de noche (00:00–07:00)" to "Night only (00:00–07:00)",
        "Solo en casa (LAN)" to "Home only (LAN)",
        "Solo la recomendada" to "Only the recommended one",
        "Texto en la imagen (OCR)" to "Text in the image (OCR)",
        "Token de invitado" to "Guest token",
        "Usar texto de emparejamiento" to "Use pairing text",
        "Verificando el emparejamiento de este dispositivo…" to "Verifying this device's pairing…",
        "ZIP/RAR/7z… visibles en MediaStore (alcance limitado)." to "ZIP/RAR/7z… visible in MediaStore (limited scope).",
        "caduca en 1 h" to "expires in 1 h",
        "caduca en menos de 1 min" to "expires in under 1 min",
        "cambio de filtros" to "filter change",
        "el objeto de NestStore ya no consta verificado" to "the NestStore object is no longer recorded as verified",
        "encolar archivos" to "queue files",
        "error de análisis" to "analysis error",
        "renombrar dispositivo" to "rename device",
        "✓ Solo elegidas" to "✓ Only selected",
        "pequeña" to "small", "mediana" to "medium",
        "grande" to "large", "compacta" to "compact",
        "cómoda" to "comfortable", "amplia" to "spacious",
        "copia externa" to "external backup",
        "integridad y copia externa" to
            "integrity and external backup",
        "en papelera" to "in trash",
        "vídeo" to "video", "vídeos" to "videos",
        "álbumes" to "albums", "álbum" to "album",
        // -- Auditoría i18n Sync/Reliability/logs (v1.54) --
        "documentos/otros" to "documents/other",
        "fotos, vídeos" to "photos, videos",
        "fotos, audio" to "photos, audio",
        "fotos, documentos/otros" to "photos, documents/other",
        "vídeos, audio" to "videos, audio",
        "vídeos, documentos/otros" to "videos, documents/other",
        "audio, documentos/otros" to "audio, documents/other",
        "fotos, vídeos, audio" to "photos, videos, audio",
        "fotos, vídeos, documentos/otros" to "photos, videos, documents/other",
        "fotos, audio, documentos/otros" to "photos, audio, documents/other",
        "vídeos, audio, documentos/otros" to "videos, audio, documents/other",
        "fotos, vídeos, audio, documentos/otros" to "photos, videos, audio, documents/other",

        "Rango personalizado" to "Custom range",
        "Orden manual" to "Manual order",
        "Portada elegida" to "Chosen cover",
        "Comparar duplicados" to "Compare duplicates",
        "Usar como referencia" to "Use as reference",
        "Son contenidos distintos: al purgar la papelera sí se liberaría su espacio. Hasta entonces es papelera lógica recuperable." to "They are different contents: purging the trash would free their space. Until then it is a recoverable logical trash.",
        "Espacio físico liberable ahora: 0 bytes (mismo objeto compartido por SHA-256; purgar la papelera seguirá liberando 0 mientras quede una copia viva)." to "Physical space that can be freed now: 0 bytes (same object shared by SHA-256; purging the trash will keep freeing 0 while a live copy remains).",
        "Editar comentario" to "Edit comment",
        "Comentario editado." to "Comment edited.",
        "Comentario borrado." to "Comment deleted.",
        "Actualizar experiencia" to "Refresh experience",
        "Mostrar ocultos" to "Show hidden",
        "Recuerdo actualizado." to "Memory updated.",
        "Persona borrada." to "Person deleted.",
        "Quitar marca" to "Remove mark",
        "Marca quitada." to "Mark removed.",
        "Recuperando cola…" to "Restoring queue…",
        "Cola recuperada." to "Queue restored.",
        "Reproducir ahora" to "Play now",
        "Playlist borrada." to "Playlist deleted.",
        "Playlist creada." to "Playlist created.",
        "Elige playlist." to "Choose a playlist.",
        "Abriendo documento…" to "Opening document…",
        "Marcador guardado." to "Bookmark saved.",
        "Revocar ahora" to "Revoke now",
        "Sección plegada; toca para desplegar la lista de carpetas." to "Section folded; tap to expand the folder list.",
        "Quitar favorito" to "Remove favourite",
        "Toca un archivo para usarlo de portada." to "Tap a file to use it as the cover.",
        "Se usará la automática." to "The automatic one will be used.",
        "Sube o baja cada archivo; el resto del álbum conserva su orden tras estos." to "Move each file up or down; the rest of the album keeps its order after these.",
        "No se pudo crear el paquete." to "The package could not be created.",
        "No se pudo confirmar la copia." to "The backup could not be confirmed.",
        "Histórico incluido: fotos (por tandas; puedes pausarlo abajo)." to "Historical included: photos (in batches; you can pause it below).",
        "Histórico incluido: vídeos (por tandas; puedes pausarlo abajo)." to "Historical included: videos (in batches; you can pause it below).",
        "Histórico incluido: audio (por tandas; puedes pausarlo abajo)." to "Historical included: audio (in batches; you can pause it below).",
        "Histórico incluido: documentos/otros (por tandas; puedes pausarlo abajo)." to "Historical included: documents/other (in batches; you can pause it below).",
        "Análisis encolado: se ejecutará con Wi-Fi. Progreso aquí al volver a Ajustes." to "Analysis queued: it will run on Wi-Fi. Progress here when you return to Settings.",
        "Análisis encolado: se ejecutará con carga. Progreso aquí al volver a Ajustes." to "Analysis queued: it will run while charging. Progress here when you return to Settings.",
        "Análisis encolado: se ejecutará con Wi-Fi y carga. Progreso aquí al volver a Ajustes." to "Analysis queued: it will run on Wi-Fi while charging. Progress here when you return to Settings.",
        "Análisis encolado: se ejecutará con red disponible. Progreso aquí al volver a Ajustes." to "Analysis queued: it will run when a network is available. Progress here when you return to Settings.",
        "Subida automática activada · incluye existentes" to "Automatic upload on · includes existing files",
        "Subida automática activada · solo fotos nuevas" to "Automatic upload on · new photos only",
        "No se pudieron cargar las carpetas. Puedes subir a la raíz igualmente." to "The folders could not be loaded. You can still upload to the root.",
        "No se pudieron cargar los álbumes. Puedes seguir sin álbum." to "The albums could not be loaded. You can continue without an album.",
        "backup cifrado onActivityResult" to "encrypted backup onActivityResult",
        "bulk recuento ajustes" to "bulk count in settings",
        "bulk resumen" to "bulk summary",
        "catálogo filtros" to "filter catalogue",
        "checkForUpdate diferido" to "deferred checkForUpdate",
        "compartir temporal" to "temporary sharing",
        "construir copias" to "build backups",
        "construir galería" to "build gallery",
        "copias SAF" to "backups SAF",
        "copias UI" to "backups UI",
        "copias actualizar" to "backups refresh",
        "copias confirmar" to "backups confirm",
        "copias crear" to "backups create",
        "copias descargar" to "backups download",
        "descubrimiento" to "discovery",
        "descubrimiento sin emparejar" to "unpaired discovery",
        "diagnóstico WorkManager" to "WorkManager diagnostics",
        "diálogo bulk" to "bulk dialog",
        "diálogo copias" to "backups dialog",
        "diálogo galería" to "gallery dialog",
        "encolar manual" to "queue manual",
        "exportar tema CSV" to "export theme CSV",
        "galería UI" to "gallery UI",
        "galería atrás" to "gallery back",
        "generar miniatura" to "generate thumbnail",
        "guardar copia" to "save copy",
        "guardar copia onActivityResult" to "save copy onActivityResult",
        "liberar espacio onActivityResult" to "free space onActivityResult",
        "limpieza" to "cleanup",
        "listar dispositivos" to "list devices",
        "previsualización filtros" to "filter preview",
        "prueba redescubrimiento" to "rediscovery test",
        "qr compartir" to "share QR",
        "reconciliación taken_at" to "taken_at reconciliation",
        "refreshStatus inicial" to "initial refreshStatus",
        "reproductor" to "player",
        "restaurar galería" to "restore gallery",
        "revocar enlace" to "revoke link",
        "revocar este dispositivo" to "revoke this device",
        "revocar otro dispositivo" to "revoke another device",
        "salto cronología" to "timeline jump",
        "versiones" to "versions",
        "visor PDF" to "PDF viewer",
        "visor PDF UI" to "PDF viewer UI",
        "visor PDF render" to "PDF viewer render",
        "índice cronología" to "timeline index",
        "auto-carga ajustes" to "settings auto-load",
        "No se encontró el servidor." to "The server was not found.",
        "WorkManager: consultando…" to "WorkManager: querying…",
        "★ favorito" to "★ favourite",
        "reciente" to "recent",
        "protegido" to "protected",
        "Comprimido" to "Archive",
        "Texto" to "Text",
        "Seleccionar carpeta" to "Select folder",
        "Escanear espacio liberable" to "Scan freeable space",
        "Conservar favoritos" to "Keep favourites",
        "backup externo confirmado" to "external backup confirmed",
        "borrado definitivo" to "permanent deletion",
        "escaneo liberar espacio" to "free-space scan",
        "revalidación liberar espacio" to "free-space revalidation",
        "lanzar diálogo liberar espacio" to "launch free-space dialog",
        "verificar liberar espacio" to "verify free-space",
        "liberar espacio UI" to "free-space UI",
        "Escaneo cancelado." to "Scan cancelled.",
        "Integridad ahora (muestra acotada)" to "Integrity now (bounded sample)",
        "Copia externa guiada sin forzar la primera, ensayo de restauración solo temporal, migración sin secretos y expansión SD/USB en plan: nada se mueve ni se borra solo." to "Guided external backup without forcing the first one, restore rehearsal only in a temporary area, secret-free migration and SD/USB expansion as a plan: nothing moves or deletes by itself.",
        "No hay paquete listo para ensayar: prepáralo en Copias y pulsa «Actualizar»." to "No ready package to rehearse: prepare it in Backups and tap “Refresh”.",
        "Sensores. Ajustes, Servicios, Sensores. Batería, temperatura, almacenamiento, Wi-Fi y tiempo encendido del móvil servidor." to "Sensors. Settings, Services, Sensors. Battery, temperature, storage, Wi-Fi and uptime of the server phone.",
        "Fiabilidad, integridad y copia externa · caché offline activada · copias y papelera" to "Reliability, integrity and external backup · offline cache on · backups and trash",
        "Fiabilidad, integridad y copia externa · caché offline pausada · copias y papelera" to "Reliability, integrity and external backup · offline cache paused · backups and trash",
        "cola manual" to "manual queue",
        "origen desconocido" to "unknown origin",
        "escaneo LAN" to "LAN scan",
        "broadcast LAN" to "LAN broadcast",
        "URL desconocida" to "unknown URL",
        "encontrado" to "found",
        "parcial" to "partial",
        "correcta" to "ok",
        "error" to "error",
        "hilo" to "thread",
        "Dónde" to "Where",
        "Memoria RAM" to "RAM",
        "el servidor no ofrece el servicio Voz" to "the server does not offer the Voice service",
        "el servidor no ofrece el servicio Asistente" to "the server does not offer the Assistant service",
        "[ding] Prueba de volumen" to "[ding] Volume test",
        "No se pudo ajustar el volumen." to "Could not adjust the volume.",
        "No se pudo leer el Asistente." to "Could not read the Assistant.",
        "El asistente no respondió." to "The assistant did not respond.",
        "No se pudo leer la respuesta." to "Could not read the answer.",
        "No se pudo descargar el modelo." to "Could not download the model.",
        "Abrir copias de NestStore" to "Open NestStore backups",
        "Menú de NestStore" to "NestStore menu",
        "Filtros avanzados activos" to "Advanced filters on",
        "Reflejo en el servidor de las rutas locales subidas." to "Mirror on the server of the uploaded local paths.",
        "Compartir temporal" to "Temporary sharing",
        "Etiquetas guardadas." to "Tags saved.",
        "automática" to "automatic",
        "Sin enlaces temporales" to "No temporary links",
        "Crea uno desde el detalle de un archivo, una carpeta o un álbum. Solo funciona en la misma Wi-Fi y caduca solo." to "Create one from a file, folder or album detail. It only works on the same Wi-Fi and expires by itself.",
        "Sin actividad todavía" to "No activity yet",
        "Aquí verás subidas, papelera, álbumes y compartidos recientes." to "Here you will see recent uploads, trash, albums and shares.",
        "Sin archivos recientes todavía." to "No recent files yet.",
        "Sin destacados todavía." to "No starred items yet.",
        "Sin enlaces compartidos activos." to "No active shared links.",
        "Sin actividad reciente." to "No recent activity.",
        "Sin elementos." to "No items.",
        "Sin álbumes todavía" to "No albums yet",
        "Crea un álbum Viaje, Familia, Trabajo o Minimal, con su acento y orden, y añade archivos desde la línea de tiempo (pulsación larga para seleccionar) o desde el detalle de cada archivo." to "Create a Trip, Family, Work or Minimal album, with its accent and order, and add files from the timeline (long-press to select) or from each file's detail.",
        "Limpieza segura" to "Safe cleanup",
        "Duplicados por contenido (SHA-256), archivos grandes y papelera antigua. Solo papelera lógica o restaurar, con previsualización exacta: aquí nunca se purga ni hay auto-purga." to "Duplicates by content (SHA-256), large files and old trash. Logical trash or restore only, with exact preview: nothing is purged here and there is no auto-purge.",
        "Indicador offline: esto es la caché local privada de favoritos/recientes, disponible sin el servidor. No es copia de seguridad y vaciarla no borra originales." to "Offline indicator: this is the private local favourites/recent cache, available without the server. It is not a backup and clearing it does not delete originals.",
        "Caché desactivada. Actívala en Ajustes → Caché offline." to "Cache off. Turn it on in Settings → Offline cache.",
        "Actualizar caché ahora (Wi-Fi)" to "Refresh cache now (Wi-Fi)",
        "Duplicados (mismo contenido)" to "Duplicates (same content)",
        "Comparar similares" to "Compare similar",
        "Enlaces temporales solo para la misma Wi-Fi. El enlace y el QR solo se muestran al crearlo: aquí puedes ver su estado y revocarlo." to "Temporary links for the same Wi-Fi only. The link and QR are only shown when created: here you can see their status and revoke them.",
        "Historial reciente sin secretos: subidas, papelera, álbumes, compartidos y cambios." to "Recent history without secrets: uploads, trash, albums, shares and changes.",
        "Sin subidas todavía" to "No uploads yet",
        "Copiar SHA-256 completo" to "Copy full SHA-256",
        "SHA-256 copiado." to "SHA-256 copied.",
        "Copiar coordenadas" to "Copy coordinates",
        "Coordenadas copiadas." to "Coordinates copied.",
        "Marcar favorito" to "Mark as favourite",
        "Marcado favorito." to "Marked as favourite.",
        "Editar (no destructivo)" to "Edit (non-destructive)",
        "Quitar etiqueta" to "Remove tag",
        "Etiqueta quitada." to "Tag removed.",
        "Ver dispositivos" to "View devices",
        "Tema NestStore · Aurora Material" to "NestStore theme · Aurora Material",
        "FALLÓ (revertido)" to "FAILED (reverted)",
        "Subido" to "Uploaded",
        "Restaurado" to "Restored",
        "Borrado definitivamente" to "Permanently deleted",
        "Marcado favorito" to "Marked as favourite",
        "Renombrado" to "Renamed",
        "Versión restaurada" to "Version restored",
        "Etiquetas quitadas" to "Tags removed",
        "Comentario editado" to "Comment edited",
        "Comentario borrado" to "Comment deleted",
    )
}

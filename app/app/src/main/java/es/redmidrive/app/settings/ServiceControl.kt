package es.redmidrive.app.settings

import es.redmidrive.app.R
import es.redmidrive.app.i18n.I18n

/**
 * Control compacto de servicios (v1.53.0): un solo botón principal
 * por servicio y tabs inferiores solo para los encendidos.
 *
 * Arrancar encadena instalar/activar si hace falta en
 * MainActivity; aquí solo se decide la acción visible. La gestión
 * secundaria (desactivar/actualizar/desinstalar) vive en el diálogo
 * de información «i», no como botones duplicados en la lista.
 */
object ServiceControlLogic {
    enum class PrimaryAction {
        NONE, INSTALL, START, STOP, STARTING, STOPPING, INSTALLING
    }

    fun primaryAction(
        entry: ServiceEntry, busyAction: String? = null
    ): PrimaryAction = when {
        entry.id == "drive" -> PrimaryAction.NONE
        busyAction == "start" || busyAction == "enable" ->
            PrimaryAction.STARTING
        busyAction == "stop" -> PrimaryAction.STOPPING
        busyAction == "install" -> PrimaryAction.INSTALLING
        entry.isRunning -> PrimaryAction.STOP
        !entry.installed -> PrimaryAction.INSTALL
        else -> PrimaryAction.START
    }

    fun primaryLabel(
        entry: ServiceEntry, busyAction: String? = null,
        locale: String = I18n.current
    ): String = I18n.t(
        when (primaryAction(entry, busyAction)) {
            PrimaryAction.INSTALL -> "service.toggle.install"
            PrimaryAction.START -> "service.toggle.start"
            PrimaryAction.STOP -> "service.toggle.stop"
            PrimaryAction.STARTING -> "service.toggle.starting"
            PrimaryAction.STOPPING -> "service.toggle.stopping"
            PrimaryAction.INSTALLING -> "service.toggle.installing"
            PrimaryAction.NONE -> "service.state.resident"
        }, locale)

    fun primaryEnabled(
        entry: ServiceEntry, busyAction: String? = null
    ): Boolean = primaryAction(entry, busyAction) in setOf(
        PrimaryAction.INSTALL, PrimaryAction.START,
        PrimaryAction.STOP)

    /** Acciones secundarias para el diálogo «i». */
    fun managementActions(
        entry: ServiceEntry
    ): List<Pair<String, String>> {
        if (entry.id == "drive" || !entry.installed) return emptyList()
        return buildList {
            add(
                if (entry.enabled) {
                    "disable" to I18n.t(
                        "service.action.disable", I18n.current,
                        entry.displayName)
                } else {
                    "enable" to I18n.t(
                        "service.action.enable", I18n.current,
                        entry.displayName)
                })
            if (entry.updateAvailable) {
                add("update" to I18n.t(
                    "service.action.update", I18n.current,
                    entry.displayName))
            }
            add("uninstall" to I18n.t(
                "service.action.uninstall", I18n.current,
                entry.displayName))
        }
    }

    /**
     * Tabs dinámicos: un servicio encendido = un tab, en orden de
     * catálogo y sin duplicados. NestStore residente no crea tab
     * porque su tab permanente ya incluye galería y sincronización.
     */
    fun runningTabs(
        services: List<ServiceEntry>
    ): List<ServiceEntry> = services
        .filter { it.id != "drive" && it.isRunning }
        .distinctBy { it.id }

    fun screenKey(serviceId: String): String = "service:$serviceId"

    /**
     * Orden inferior: Home fuera, cápsula [servicios encendidos,
     * NestStore] y Settings fuera. Sync y Copias viven dentro
     * de NestStore, sin tabs separados.
     */
    fun bottomNavOrder(runningServiceIds: List<String>): List<String> =
        listOf("home") + runningServiceIds.distinct()
            .filter { it != "drive" }
            .map { "service:$it" } +
            listOf("neststore", "settings")

    /** Iconos con degradado propio: no aplicar tinte de navegación. */
    fun hasColorIcon(serviceId: String): Boolean =
        serviceId in setOf("drive", "voz", "notas")

    fun iconRes(serviceId: String): Int = when (serviceId) {
        "drive" -> R.drawable.ic_service_neststore
        "voz" -> R.drawable.ic_service_voice
        "notas" -> R.drawable.ic_service_notes
        "asistente" -> R.drawable.ic_service_assistant
        "sensores" -> R.drawable.ic_service_sensors
        else -> R.drawable.ic_settings
    }
}

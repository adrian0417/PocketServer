package es.redmidrive.app.settings

/**
 * Estado de carga automática de una tarjeta de Ajustes
 * (Plataforma/Diagnóstico/Fiabilidad/C2/C3): la tarjeta se carga
 * sola al abrir Ajustes o desplegar su sección, sin exigir pulsar
 * «Ver estado». Un fallo deja la tarjeta sin cargar, así que el
 * siguiente despliegue (o el botón Actualizar) reintenta; un éxito
 * no se repite al plegar/desplegar. Puro y testeable sin Android.
 */
class SectionLoad {
    var busy: Boolean = false
        private set
    var loaded: Boolean = false
        private set
    var failed: Boolean = false
        private set

    /** ¿Toca cargar al mostrar la sección? Solo desplegada. */
    fun shouldAutoLoad(expanded: Boolean): Boolean =
        expanded && !busy && !loaded

    /**
     * Empieza una carga si toca: automática solo si no hay una en
     * curso ni un éxito previo; forzada (Actualizar/reintentar)
     * siempre que no haya otra en curso.
     */
    fun begin(force: Boolean = false): Boolean {
        if (busy) return false
        if (loaded && !force) return false
        busy = true
        return true
    }

    fun finish(success: Boolean) {
        busy = false
        loaded = success
        failed = !success
    }

    /** Una acción manual ya dejó el estado fresco en pantalla. */
    fun markLoaded() {
        if (!busy) {
            loaded = true
            failed = false
        }
    }
}

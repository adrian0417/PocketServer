package es.redmidrive.app.theme
import es.redmidrive.app.MainActivity

/**
 * Preferencia de apariencia elegida por Adrian (v1.14.0).
 *
 * SYSTEM conserva el comportamiento anterior: seguir el modo claro/oscuro
 * de Android. LIGHT y DARK fuerzan el tema de la app aunque el sistema
 * diga lo contrario. La lógica es pura para poder probarla sin Android;
 * MainActivity traduce el resultado a Configuration.uiMode antes de crear
 * ninguna vista, de modo que tokens, diálogos, barras e iconos nacen ya
 * con el tema elegido.
 */
enum class ThemePreference(
    val storageValue: String,
    val label: String,
    val description: String
) {
    SYSTEM(
        "system",
        "Sistema",
        "Sigue el modo claro u oscuro de Android."
    ),
    LIGHT(
        "light",
        "Claro",
        "Tema claro siempre, aunque Android esté en oscuro."
    ),
    DARK(
        "dark",
        "Oscuro",
        "Tema oscuro siempre, aunque Android esté en claro."
    );

    /** ¿Debe renderizarse oscuro con este estado del sistema? */
    fun resolveDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** Valor guardado desconocido o ausente: sistema (compatibilidad). */
        fun decode(raw: String?): ThemePreference =
            values().firstOrNull { it.storageValue == raw } ?: SYSTEM
    }
}

/** Geometría pura del selector segmentado Sistema/Claro/Oscuro. */
object ThemeSelectorLogic {

    /** Ancho estimado de una opción con padding y texto de una línea. */
    fun estimatedOptionWidthDp(label: String, fontScale: Float): Int {
        val scale = fontScale.coerceIn(0.85f, 1.6f)
        // 15 sp negrita aprox. 8 dp por carácter + padding horizontal.
        return (label.length * 8f * scale + 24f).toInt()
    }

    /**
     * ¿Caben las tres opciones en una fila? Si no, se apilan a ancho
     * completo: nunca se recorta «Sistema» ni se parte en dos líneas.
     */
    fun stackOptions(availableWidthDp: Int, fontScale: Float): Boolean {
        val needed = ThemePreference.values().sumOf {
            estimatedOptionWidthDp(it.label, fontScale)
        } + 16 // huecos entre opciones
        return availableWidthDp < needed
    }
}

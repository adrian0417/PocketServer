package es.redmidrive.app

/**
 * Scaffold plegable del filtro de carpetas locales (v1.12.2).
 *
 * Adrian pidió no mostrar tanto contenido en Ajustes → Filtros: la lista
 * de carpetas vive en una sección tipo acordeón, plegada por defecto,
 * con cabecera compacta (título, modo y resumen de reglas). Plegar o
 * desplegar es solo presentación: nunca toca las reglas guardadas ni
 * dispara escaneos; el estado plegado se recuerda entre sesiones.
 */
object FolderFilterScaffoldLogic {

    /** Primera vez: plegado. Solo se despliega si Adrian lo dejó así. */
    const val DEFAULT_EXPANDED = false

    /*
     * Medidas cerradas de la cabecera (v1.12.3). La v1.12.2 reutilizó
     * UiKit.label() para el chevron, que nace con ancho MATCH_PARENT:
     * en la fila horizontal se quedaba todo el ancho, los textos con
     * peso medían 0 px y se envolvían carácter a carácter hasta crear
     * una tarjeta de pantalla completa con solo el triángulo visible.
     * Icono y chevron tienen ancho fijo; solo el bloque de textos usa
     * peso, y la cabecera es wrap_content con mínimo táctil.
     */
    const val HEADER_MIN_HEIGHT_DP = 64
    const val HEADER_MAX_COLLAPSED_DP = 88
    const val ICON_SIZE_DP = 40
    const val CHEVRON_WIDTH_DP = 32
    const val SUMMARY_MAX_LINES = 2

    /** Ancho útil de textos para una tarjeta de [cardWidthDp]. */
    fun headerTextWidthDp(cardWidthDp: Int, cardPaddingDp: Int): Int =
        (cardWidthDp - 2 * cardPaddingDp - ICON_SIZE_DP - CHEVRON_WIDTH_DP)
            .coerceAtLeast(0)

    fun toggled(expanded: Boolean): Boolean = !expanded

    fun chevron(expanded: Boolean): String = if (expanded) "▾" else "▸"

    /** Resumen compacto de la cabecera según modo y reglas guardadas. */
    fun headerSummary(config: UploadFilterConfig): String {
        val included = config.includedFolders.size
        val excluded = config.excludedFolders.size
        return when (config.folderMode) {
            FolderMode.ALL_EXCEPT -> buildString {
                append("Todas excepto…")
                append(
                    if (excluded == 0) " · sin carpetas excluidas"
                    else " · $excluded excluida(s)"
                )
                if (included > 0) append(" · $included incluida(s) puntual(es)")
            }
            FolderMode.ONLY_SELECTED -> buildString {
                append("Solo elegidas")
                append(
                    if (included == 0) " · ninguna carpeta activa"
                    else " · $included carpeta(s) activa(s)"
                )
                if (excluded > 0) append(" · $excluded excluida(s)")
            }
        }
    }

    fun accessibilityLabel(
        config: UploadFilterConfig,
        expanded: Boolean
    ): String =
        "Carpetas locales, ${headerSummary(config)}. " +
            if (expanded) {
                "Sección desplegada; toca para plegar."
            } else {
                "Sección plegada; toca para desplegar la lista de carpetas."
            }
}

package es.redmidrive.app.gallery

import es.redmidrive.app.AdvancedSearch
import es.redmidrive.app.FileSort
import es.redmidrive.app.GalleryLayout

/**
 * Navegación scaffold de Galería (v1.28.0).
 *
 * Solo cuatro destinos principales ocupan tabs. El resto vive en
 * «Explorar», plegado por defecto, y las herramientas de presentación
 * en «Vista y filtros». Es presentación persistente: nunca cambia la
 * vista, la selección ni los filtros guardados.
 */
object GalleryNavigationScaffoldLogic {
    const val DEFAULT_EXPLORE_EXPANDED = false
    const val DEFAULT_TOOLS_EXPANDED = false
    const val DEFAULT_HOME_STARRED_EXPANDED = false
    const val DEFAULT_HOME_SHARED_EXPANDED = false
    const val DEFAULT_HOME_ACTIVITY_EXPANDED = false

    const val HEADER_MIN_HEIGHT_DP = 56
    const val HEADER_MAX_COLLAPSED_DP = 72
    const val ICON_SIZE_DP = 36
    const val CHEVRON_WIDTH_DP = 32
    const val SUMMARY_MAX_LINES = 1
    const val EXPLORE_ROW_MIN_HEIGHT_DP = 52

    val primaryViews: List<GalleryView> = listOf(
        GalleryView.HOME,
        GalleryView.TIMELINE,
        GalleryView.ALBUMS,
        GalleryView.FOLDERS
    )

    val exploreViews: List<GalleryView> = listOf(
        GalleryView.RECENT,
        GalleryView.FAVORITES,
        GalleryView.SHARED,
        GalleryView.ACTIVITY,
        GalleryView.CLEANUP,
        GalleryView.TRASH,
        GalleryView.OFFLINE
    )

    fun isPrimary(view: GalleryView): Boolean = view in primaryViews
    fun isExplore(view: GalleryView): Boolean = view in exploreViews
    fun toggled(expanded: Boolean): Boolean = !expanded
    fun chevron(expanded: Boolean): String = if (expanded) "⌃" else "⌄"

    /** Ancho útil del bloque título+resumen; icono/chevron son fijos. */
    fun headerTextWidthDp(cardWidthDp: Int, cardPaddingDp: Int): Int =
        (cardWidthDp - 2 * cardPaddingDp - ICON_SIZE_DP -
            CHEVRON_WIDTH_DP).coerceAtLeast(0)

    fun exploreSummary(current: GalleryView): String =
        if (isExplore(current)) {
            "Actual: " + exploreLabel(current)
        } else {
            "Recientes, Destacados, Actividad…"
        }

    fun exploreLabel(view: GalleryView): String = when (view) {
        GalleryView.FAVORITES -> "Destacados"
        else -> view.title
    }

    fun toolsSummary(
        layout: GalleryLayout,
        sort: FileSort,
        advanced: AdvancedSearch,
        searchQuery: String,
        density: GalleryDensity = GalleryDensity.DEFAULT
    ): String {
        val filters = advanced.activeCount +
            if (searchQuery.isNotBlank()) 1 else 0
        val filterText = when (filters) {
            0 -> "Sin filtros"
            1 -> "1 filtro"
            else -> "$filters filtros"
        }
        val layoutText = if (layout == GalleryLayout.GRID) {
            layout.label + " " + density.label.lowercase()
        } else {
            layout.label
        }
        return layoutText + " · " + shortSort(sort) + " · " + filterText
    }

    fun shortSort(sort: FileSort): String = when (sort) {
        FileSort.TAKEN_DESC -> "Fecha ↓"
        FileSort.TAKEN_ASC -> "Fecha ↑"
        FileSort.UPLOADED_DESC -> "Subida ↓"
        FileSort.UPLOADED_ASC -> "Subida ↑"
        FileSort.NAME_ASC -> "Nombre A–Z"
        FileSort.NAME_DESC -> "Nombre Z–A"
        FileSort.SIZE_DESC -> "Tamaño ↓"
        FileSort.SIZE_ASC -> "Tamaño ↑"
    }

    fun accessibilityLabel(
        title: String,
        summary: String,
        expanded: Boolean
    ): String =
        "$title, $summary. " +
            if (expanded) {
                "Sección desplegada; toca para plegar."
            } else {
                "Sección plegada; toca para desplegar."
            }
}

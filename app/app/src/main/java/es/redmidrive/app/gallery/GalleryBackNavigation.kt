package es.redmidrive.app.gallery

/**
 * Pila de navegación de Galería (v1.39.0), pura y testeable.
 *
 * Pulsar el icono inferior Galería estando ya en Galería equivale a
 * retroceder una vez, igual que el atrás del sistema:
 * detalle -> cuadrícula, carpeta -> carpeta padre (`cd ..`),
 * álbum -> lista de álbumes, cualquier vista -> Inicio de Galería.
 * En Inicio no se sale de la app: se consume el paso (subir arriba).
 */
object GalleryBackNavigation {

    enum class FolderLevel { ALL, ROOT, SPECIFIC }

    data class State(
        val view: GalleryView,
        val detailOpen: Boolean = false,
        val playerOpen: Boolean = false,
        val pdfOpen: Boolean = false,
        val selectionActive: Boolean = false,
        val albumOpen: Boolean = false,
        val folderLevel: FolderLevel = FolderLevel.ALL,
        /** Ruta de la carpeta específica abierta («Pictures/Camera»). */
        val folderPath: String = "",
        val searchActive: Boolean = false,
        val advancedFiltersActive: Boolean = false
    )

    enum class Action {
        CLOSE_PDF,
        CLOSE_PLAYER,
        CLOSE_DETAIL,
        CLEAR_SELECTION,
        CLEAR_SEARCH,
        CLEAR_ADVANCED_FILTERS,
        /** `cd ..`: a la carpeta padre (o a «Todas» desde el primer nivel). */
        FOLDER_PARENT,
        /** De «Raíz» a «Todas». */
        FOLDER_ALL,
        CLOSE_ALBUM,
        GO_HOME,
        /** Ya en el principio: no salir, solo subir arriba. */
        AT_HOME
    }

    fun backAction(state: State): Action = when {
        state.pdfOpen -> Action.CLOSE_PDF
        state.playerOpen -> Action.CLOSE_PLAYER
        state.detailOpen -> Action.CLOSE_DETAIL
        state.selectionActive -> Action.CLEAR_SELECTION
        state.searchActive -> Action.CLEAR_SEARCH
        state.advancedFiltersActive -> Action.CLEAR_ADVANCED_FILTERS
        state.view == GalleryView.FOLDERS &&
            state.folderLevel == FolderLevel.SPECIFIC ->
            Action.FOLDER_PARENT
        state.view == GalleryView.FOLDERS &&
            state.folderLevel == FolderLevel.ROOT ->
            Action.FOLDER_ALL
        state.view == GalleryView.ALBUMS && state.albumOpen ->
            Action.CLOSE_ALBUM
        state.view != GalleryView.HOME -> Action.GO_HOME
        else -> Action.AT_HOME
    }

    /**
     * Ruta padre de una carpeta específica: «a/b/c» -> «a/b»;
     * «a» -> null (primer nivel: `cd ..` vuelve a «Todas»).
     */
    fun parentFolderPath(path: String): String? {
        val clean = path.trim().trim('/')
        if (clean.isEmpty()) return null
        val parent = clean.substringBeforeLast('/', "")
        return parent.ifBlank { null }
    }
}

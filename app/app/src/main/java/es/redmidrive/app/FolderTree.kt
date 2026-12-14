package es.redmidrive.app

/**
 * Lógica pura del apartado Carpetas (v1.12.0): el árbol del servidor es
 * el reflejo de las rutas locales subidas. Una carpeta sin archivos
 * vivos en sí ni en descendientes (recursiveFileCount == 0, papelera
 * incluida) se oculta en la vista normal; nunca se borra del servidor,
 * solo es presentación. «Mostrar vacías» la devuelve para gestionarla.
 */
object FolderTree {

    /** Vacía = sin vivos recursivos conocidos. Desconocido (-1) no oculta. */
    fun isEmpty(folder: DriveFolder): Boolean = folder.recursiveFileCount == 0L

    fun isTrashOnly(folder: DriveFolder): Boolean =
        isEmpty(folder) && folder.recursiveTrashedCount > 0

    /**
     * Hijas visibles de [parentId] (null = raíz del árbol), ordenadas
     * por actividad reciente y luego nombre: orden útil y estable.
     */
    fun visibleChildren(
        folders: List<DriveFolder>,
        parentId: String?,
        showEmpty: Boolean
    ): List<DriveFolder> = folders
        .filter { it.parentId == parentId }
        .filter { showEmpty || !isEmpty(it) }
        .sortedWith(
            compareByDescending<DriveFolder> { it.latestFileAtSec ?: 0L }
                .thenBy { it.name.lowercase() }
        )

    /** Cuántas vacías se están ocultando en este nivel. */
    fun hiddenEmptyCount(folders: List<DriveFolder>, parentId: String?): Int =
        folders.count { it.parentId == parentId && isEmpty(it) }

    /** Segmentos del breadcrumb: «Pictures/Camera» -> [Pictures, Camera]. */
    fun breadcrumbSegments(path: String): List<String> =
        path.split('/').filter { it.isNotBlank() }

    /** Carpeta ancestro por prefijo de ruta, para breadcrumb clicable. */
    fun ancestorByPath(folders: List<DriveFolder>, path: String): DriveFolder? =
        folders.firstOrNull { it.path.equals(path, ignoreCase = true) }

    /**
     * Destinos válidos para mover/subir: todas las carpetas (también
     * vacías, son destino legítimo), ordenadas por ruta y etiquetadas.
     */
    fun destinationFolders(folders: List<DriveFolder>): List<DriveFolder> =
        folders.sortedBy { it.path.lowercase() }

    fun destinationLabel(folder: DriveFolder): String = when {
        isTrashOnly(folder) -> "${folder.path} · solo papelera"
        isEmpty(folder) -> "${folder.path} · vacía"
        else -> folder.path
    }

    /** Columnas de tarjetas según ancho útil (dp) y escala de fuente. */
    fun cardColumns(widthDp: Int, fontScale: Float): Int {
        val effective = (widthDp / fontScale.coerceAtLeast(1f)).toInt()
        return when {
            effective < 600 -> 2
            effective < 840 -> 3
            else -> 4
        }
    }

    /** Texto de estadísticas de la tarjeta, sin formatear bytes/fecha. */
    fun statsParts(folder: DriveFolder): List<String> {
        val parts = mutableListOf<String>()
        val count = folder.recursiveFileCount
        parts += when {
            count < 0 -> "contenido por cargar"
            count == 1L -> "1 archivo"
            else -> "$count archivos"
        }
        if (folder.nonemptyChildFolderCount == 1L) {
            parts += "1 subcarpeta con contenido"
        } else if (folder.nonemptyChildFolderCount > 1) {
            parts += "${folder.nonemptyChildFolderCount} subcarpetas con contenido"
        }
        if (isTrashOnly(folder)) {
            parts += if (folder.recursiveTrashedCount == 1L)
                "1 en papelera" else "${folder.recursiveTrashedCount} en papelera"
        }
        return parts
    }
}

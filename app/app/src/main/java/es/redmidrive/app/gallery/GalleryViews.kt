package es.redmidrive.app.gallery

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import es.redmidrive.app.DriveFile
import es.redmidrive.app.Responsive
import es.redmidrive.app.TakenAtReconcileLogic
import es.redmidrive.app.theme.AlbumCoverMode
import es.redmidrive.app.theme.AlbumSortOrder
import es.redmidrive.app.theme.AlbumTemplate
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.i18n.I18n

/**
 * Vistas de Galería (v1.13.0) y su lógica pura: chips responsive,
 * agrupación de la línea de tiempo por mes/año, estado de selección
 * múltiple y elección de la fecha de captura al subir. Sin Android:
 * todo se prueba en unit tests.
 */

/** Vista activa de Galería; la línea de tiempo es la de apertura. */
enum class GalleryView(val title: String) {
    HOME("Inicio"),
    RECENT("Recientes"),
    TIMELINE("Línea de tiempo"),
    ALBUMS("Álbumes"),
    FOLDERS("Carpetas"),
    FAVORITES("Destacados"),
    SHARED("Compartidos"),
    ACTIVITY("Actividad"),
    CLEANUP("Limpieza"),
    OFFLINE("Sin conexión"),
    TRASH("Papelera")
}

object GalleryChips {
    /** Solo destinos principales; el resto vive en «Explorar». */
    val order: List<GalleryView> =
        GalleryNavigationScaffoldLogic.primaryViews

    /**
     * Etiqueta del chip según ancho/fuente: una sola línea siempre.
     * «Línea de tiempo» se acorta a «Cronología» en estrecho o con
     * fuente grande (el contentDescription conserva el nombre completo);
     * el resto ya es corto y nunca se recorta.
     */
    fun label(view: GalleryView, window: Responsive.Window): String =
        if (view == GalleryView.TIMELINE) "Cronología" else view.title

    /** Ancho estimado del chip (dp) para auditar que la fila no satura. */
    fun estimatedChipWidthDp(label: String, fontScale: Float): Int {
        val textDp = label.length * 8f * fontScale.coerceAtLeast(0.85f)
        return (textDp + 28).toInt() // padding horizontal del chip
    }
}

/**
 * Agrupación de la línea de tiempo por mes/año en español. La entrada
 * ya viene ordenada por el servidor (fecha de captura descendente);
 * agrupar conserva ese orden y no reordena dentro del mes.
 */
object TimelineLogic {

    data class Section(
        /** Clave estable «2026-12» para reciclaje/diff. */
        val key: String,
        /** Cabecera visible: «diciembre de 2026». */
        val label: String,
        /** Índice del primer archivo de la sección en la lista total. */
        val startIndex: Int,
        val files: List<DriveFile>
    )

    private val MONTHS = listOf(
        "enero", "febrero", "marzo", "abril", "mayo", "junio",
        "julio", "agosto", "septiembre", "octubre", "noviembre",
        "diciembre"
    )

    private val MONTHS_EN = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November",
        "December"
    )

    fun monthLabel(year: Int, monthZeroBased: Int): String {
        val month = monthZeroBased.coerceIn(0, 11)
        return if (I18n.current == "en") {
            "${MONTHS_EN[month]} $year"
        } else {
            "${MONTHS[month]} de $year"
        }
    }

    /**
     * Secciones contiguas por (año, mes) de [DriveFile.timelineAt] en
     * la zona dada. Si la paginación trae un mes ya visto no contiguo
     * (orden del servidor), se abre sección nueva: nunca se fusiona
     * reordenando archivos.
     */
    fun sections(
        files: List<DriveFile>,
        timeZone: TimeZone = TimeZone.getDefault()
    ): List<Section> {
        if (files.isEmpty()) return emptyList()
        val calendar = Calendar.getInstance(timeZone, Locale("es", "ES"))
        val result = mutableListOf<Section>()
        var currentKey: String? = null
        var currentLabel = ""
        var currentStart = 0
        var currentFiles = mutableListOf<DriveFile>()
        files.forEachIndexed { index, file ->
            calendar.timeInMillis = file.timelineAt * 1000
            val year = calendar.get(Calendar.YEAR)
            val month = calendar.get(Calendar.MONTH)
            val key = "%04d-%02d".format(year, month + 1)
            if (key != currentKey) {
                if (currentFiles.isNotEmpty()) {
                    result += Section(
                        currentKey!!, currentLabel, currentStart,
                        currentFiles
                    )
                }
                currentKey = key
                currentLabel = monthLabel(year, month)
                currentStart = index
                currentFiles = mutableListOf()
            }
            currentFiles += file
        }
        if (currentFiles.isNotEmpty()) {
            result += Section(
                currentKey!!, currentLabel, currentStart, currentFiles
            )
        }
        return result
    }

    /**
     * Etiqueta honesta de fecha para el detalle: captura solo si el
     * servidor conoce taken_at; si no, la de subida, etiquetada.
     */
    fun detailDateLabel(file: DriveFile): String =
        if (file.hasCaptureDate) "Fecha de captura" else "Fecha de subida"

    fun detailDateSec(file: DriveFile): Long =
        if (file.hasCaptureDate) file.takenAtSec!! else file.createdAtSec
}

/** Acciones disponibles sobre una selección según la vista. */
enum class SelectionAction(val label: String) {
    DOWNLOAD("Descargar"),
    MOVE("Mover"),
    TRASH("Borrar"),
    MORE("Más opciones"),
    SELECT_VISIBLE("Seleccionar visibles"),
    FAVORITE("Favorito"),
    UNFAVORITE("Quitar favorito"),
    ADD_TO_ALBUM("Añadir a álbum"),
    ADD_TAGS("Etiquetar"),
    REMOVE_FROM_ALBUM("Quitar del álbum"),
    SHARE("Compartir"),
    DETAILS("Detalles")
}

object SelectionLogic {
    /** La papelera no entra en selección: allí manda restaurar/vaciar. */
    fun selectionAllowed(view: GalleryView): Boolean =
        view != GalleryView.TRASH && view != GalleryView.SHARED &&
            view != GalleryView.ACTIVITY &&
            view != GalleryView.CLEANUP &&
            view != GalleryView.OFFLINE

    /** Principales visibles en la barra, en orden exacto pedido. */
    fun primaryActions(
        view: GalleryView,
        inAlbum: Boolean
    ): List<SelectionAction> =
        if (!selectionAllowed(view)) emptyList() else listOf(
            SelectionAction.DOWNLOAD,
            SelectionAction.MOVE,
            SelectionAction.TRASH,
            SelectionAction.MORE
        )

    /** Resto de acciones existentes, tras «Más opciones». */
    fun moreActions(
        view: GalleryView,
        inAlbum: Boolean
    ): List<SelectionAction> {
        if (!selectionAllowed(view)) return emptyList()
        val actions = mutableListOf(
            SelectionAction.SELECT_VISIBLE,
            SelectionAction.FAVORITE,
            SelectionAction.UNFAVORITE,
            SelectionAction.ADD_TO_ALBUM,
            SelectionAction.ADD_TAGS
        )
        if (inAlbum) actions += SelectionAction.REMOVE_FROM_ALBUM
        actions += SelectionAction.SHARE
        actions += SelectionAction.DETAILS
        return actions
    }

    fun availableActions(
        view: GalleryView,
        inAlbum: Boolean
    ): List<SelectionAction> =
        primaryActions(view, inAlbum) + moreActions(view, inAlbum)

    /**
     * Tras una acción: éxito -> se sale de selección y se refresca;
     * error -> se conserva la selección para reintentar sin reseleccionar.
     */
    fun keepSelectionAfter(success: Boolean): Boolean = !success

    fun countText(
        count: Int,
        locale: String = I18n.current
    ): String = if (I18n.normalize(locale) == "en") {
        when (count) {
            0 -> "No selection"
            1 -> "1 selected"
            else -> "$count selected"
        }
    } else {
        when (count) {
            0 -> "Sin selección"
            1 -> "1 seleccionado"
            else -> "$count seleccionados"
        }
    }

    /**
     * Ids que «Seleccionar visibles» debe marcar en cada vista (v1.22.0).
     * Inicio no usa el adaptador paginado (vacío allí): sus archivos
     * visibles son recientes + destacados de Inicio, deduplicados en
     * ese orden. El resto de vistas seleccionables usa los archivos ya
     * cargados en el adaptador (incluye álbum abierto y carpetas).
     * Papelera y vistas sin selección nunca aportan ids, y un archivo
     * en papelera jamás entra aunque aparezca en una lista mixta.
     */
    fun visibleSelectableIds(
        view: GalleryView,
        homeRecent: List<DriveFile>,
        homeStarred: List<DriveFile>,
        loaded: List<DriveFile>
    ): List<String> {
        if (!selectionAllowed(view)) return emptyList()
        val source = if (view == GalleryView.HOME) {
            homeRecent + homeStarred
        } else {
            loaded
        }
        val seen = linkedSetOf<String>()
        for (file in source) {
            if (!file.trashed && file.id.isNotBlank()) seen += file.id
        }
        return seen.toList()
    }

    /**
     * Modelo de la barra de selección en 2 filas compactas (v1.22.0):
     * fila 1 = contador (peso, 1 línea) + Cancelar compacto; fila 2 =
     * scroll horizontal de acciones de 1 línea con minWidth 0. Antes el
     * contador compartía fila con «Seleccionar visibles» + Cancelar a
     * tamaño completo y quedaba a 0 dp (texto vertical) en 320 dp o con
     * fuente grande. Estimación conservadora en dp para tests de
     * layout 320–840/fuente/rotación: el contador siempre conserva al
     * menos [COUNTER_MIN_DP] y ninguna etiqueta se parte en 2 líneas.
     */
    object BarLayout {
        const val COUNTER_MIN_DP = 96
        const val COMPACT_PADDING_DP = 20 // 10+10 horizontal
        const val CARD_PADDING_DP = 32
        const val SCREEN_PADDING_DP = 24 // 12+12 en estrecho

        /** Ancho estimado de un botón compacto de 1 línea. */
        fun compactButtonWidthDp(label: String, fontScale: Float): Int {
            val textDp = label.length * 7.5f *
                fontScale.coerceAtLeast(0.85f)
            return (textDp + COMPACT_PADDING_DP).toInt()
        }

        /** Ancho que queda para el contador en la fila 1. */
        fun counterWidthDp(windowWidthDp: Int, fontScale: Float): Int {
            val cancel = compactButtonWidthDp("Cancelar", fontScale)
            val margins = 8
            return windowWidthDp - SCREEN_PADDING_DP - CARD_PADDING_DP -
                cancel - margins
        }

        fun counterFits(windowWidthDp: Int, fontScale: Float): Boolean =
            counterWidthDp(windowWidthDp, fontScale) >= COUNTER_MIN_DP

        /** Etiquetas principales de la fila 2, en orden exacto. */
        fun primaryLabels(
            view: GalleryView,
            inAlbum: Boolean
        ): List<String> =
            primaryActions(view, inAlbum).map { it.label }

        fun moreLabels(
            view: GalleryView,
            inAlbum: Boolean
        ): List<String> =
            moreActions(view, inAlbum).map { it.label }

        fun actionLabels(
            view: GalleryView,
            inAlbum: Boolean
        ): List<String> =
            primaryLabels(view, inAlbum) + moreLabels(view, inAlbum)
    }
}

/**
 * Estado de selección múltiple: conjunto ordenado de ids. Entrar con
 * pulsación larga selecciona ese archivo; tap alterna; quedarse a cero
 * sale del modo. «Seleccionar visibles» añade los cargados en pantalla
 * sin perder los ya elegidos de páginas anteriores.
 */
class SelectionState {
    private val ids = linkedSetOf<String>()

    val active: Boolean get() = ids.isNotEmpty()
    val count: Int get() = ids.size
    val selectedIds: List<String> get() = ids.toList()

    fun isSelected(id: String): Boolean = id in ids

    /** Pulsación larga: entra en selección con ese archivo marcado. */
    fun startWith(id: String) {
        ids += id
    }

    /** Tap en modo selección: alterna; devuelve si sigue activa. */
    fun toggle(id: String): Boolean {
        if (!ids.remove(id)) ids += id
        return active
    }

    fun selectVisible(visibleIds: List<String>) {
        ids += visibleIds
    }

    /** Sustituye la selección (rango de drag-select con baseline). */
    fun replace(selectedIds: Collection<String>) {
        ids.clear()
        ids += selectedIds.filter { it.isNotBlank() }
    }

    fun clear() {
        ids.clear()
    }

    /** Descarta ids que ya no existen tras un refresco. */
    fun retainOnly(existingIds: Collection<String>) {
        ids.retainAll(existingIds.toSet())
    }

    /** Restaura una selección guardada (recreación por cambio de tema). */
    fun restore(savedIds: Collection<String>) {
        ids.clear()
        ids += savedIds.filter { it.isNotBlank() }
    }
}

/**
 * Estado de galería que sobrevive a la recreación controlada por cambio
 * de tema (v1.14.0): vista, búsqueda, carpeta/álbum abiertos, selección
 * múltiple, mostrar vacías y posición de la lista. Solo ids y textos de
 * navegación, nunca credenciales ni contenido.
 */
data class GalleryStateSnapshot(
    val viewName: String = GalleryView.HOME.name,
    val searchQuery: String = "",
    val folderKind: String = "all",
    val folderId: String = "",
    val folderPath: String = "",
    val albumId: String = "",
    val albumName: String = "",
    val albumFileCount: Long = 0,
    val albumTotalSize: Long = 0,
    // Tema del álbum abierto (v1.18.0): la cabecera nace tematizada
    // tras recrear por cambio de paleta/modo, antes de recargar.
    val albumTemplate: String = AlbumTemplate.MINIMAL.wire,
    val albumDescription: String = "",
    val albumAccent: String = ThemePalette.DEFAULT.storageValue,
    val albumCoverMode: String = AlbumCoverMode.AUTO.wire,
    val albumChosenCoverFileId: String = "",
    val albumCoverFileId: String = "",
    val albumSortOrder: String =
        AlbumSortOrder.REVERSE_CHRONOLOGICAL.wire,
    val albumLatestAtSec: Long = 0,
    val selectedIds: List<String> = emptyList(),
    val showEmptyFolders: Boolean = false,
    val firstVisibleRow: Int = 0,
    val firstVisibleOffsetPx: Int = 0
) {
    val view: GalleryView
        get() = GalleryView.values().firstOrNull { it.name == viewName }
            ?: GalleryView.HOME
}

/**
 * Elección pura de taken_at (segundos epoch) al subir:
 * DATE_TAKEN de MediaStore (ms) manda en imágenes/vídeos; si falta o
 * es imposible (<=0 o futuro), DATE_MODIFIED (s) solo si es >0 y no
 * futuro. En SAF manual se usa el lastModified del documento (ms) con
 * la misma cordura. Sin fecha fiable -> null y el servidor usa la
 * subida (taken_source=upload), sin inventar una captura.
 */
object TakenAtLogic {

    /** Fecha elegida con su fuente: nunca se mezclan sin etiquetar. */
    data class Dated(val takenAtSec: Long, val source: String)

    /**
     * DATE_TAKEN válido → `mediastore` (fiable). Si falta o es imposible
     * (<=0 o futuro), DATE_MODIFIED válido → `date_modified` (fallback
     * etiquetado, no una captura disfrazada). Sin fecha fiable → null.
     */
    fun fromMediaStoreDated(
        dateTakenMs: Long?,
        dateModifiedSec: Long?,
        nowSec: Long
    ): Dated? {
        val takenSec = dateTakenMs?.takeIf { it > 0 }?.div(1000)
        if (takenSec != null && takenSec in 1..nowSec) {
            return Dated(takenSec, TakenAtReconcileLogic.SOURCE_MEDIASTORE)
        }
        val modified = dateModifiedSec?.takeIf { it > 0 }
            ?.takeIf { it <= nowSec }
        return modified?.let {
            Dated(it, TakenAtReconcileLogic.SOURCE_DATE_MODIFIED)
        }
    }

    fun fromMediaStore(
        dateTakenMs: Long?,
        dateModifiedSec: Long?,
        nowSec: Long
    ): Long? = fromMediaStoreDated(dateTakenMs, dateModifiedSec, nowSec)
        ?.takenAtSec

    fun fromSafLastModified(lastModifiedMs: Long?, nowSec: Long): Long? {
        val sec = lastModifiedMs?.takeIf { it > 0 }?.div(1000)
        return sec?.takeIf { it in 1..nowSec }
    }
}

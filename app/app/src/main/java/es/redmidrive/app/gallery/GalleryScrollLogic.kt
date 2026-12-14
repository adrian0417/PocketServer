package es.redmidrive.app.gallery

import es.redmidrive.app.TimelineIndex

/**
 * Composición pura de la única superficie desplazable de Galería
 * (v1.12.1). Carpetas y archivos son filas de la misma lista
 * virtualizada: no hay ScrollView anidado ni altura máxima que recorte
 * tarjetas. La cabecera de carpetas (breadcrumb incluido) es la primera
 * fila; después van todas las filas de carpetas y, a continuación,
 * todas las de archivos, sin tope.
 */
object GalleryScrollLogic {

    enum class RowType {
        FOLDER_HEADER, FOLDER_CARDS, FILE_CELLS,
        // v1.13.0: cabecera de mes de la línea de tiempo, cabecera y
        // tarjetas de álbumes y estado vacío, en la misma lista.
        SECTION_HEADER, ALBUM_HEADER, ALBUM_CARDS, EMPTY_STATE,
        // v1.19.0: Inicio/Compartidos/Actividad y vista lista.
        HOME_HEADER, SHARE_CARDS, ACTIVITY_ITEMS, FILE_LIST,
        // v1.20.0: limpieza/duplicados y caché offline.
        MORE_B_HEADER, MORE_B_ITEMS
    }

    data class Row(
        val type: RowType,
        /** Índice inicial dentro de carpetas o archivos según [type]. */
        val start: Int = 0,
        /** Elementos de esta fila (<= columnas). */
        val count: Int = 0,
        /** Clave/etiqueta de sección («2026-12» / «diciembre de 2026»). */
        val key: String = "",
        val label: String = ""
    )

    fun rows(
        showFolderHeader: Boolean,
        folderCount: Int,
        fileCount: Int,
        folderColumns: Int,
        fileColumns: Int,
        listLayout: Boolean = false
    ): List<Row> {
        val result = mutableListOf<Row>()
        if (showFolderHeader) result += Row(RowType.FOLDER_HEADER)
        result += chunkRows(
            RowType.FOLDER_CARDS, folderCount, folderColumns
        )
        result += if (listLayout) {
            chunkRows(RowType.FILE_LIST, fileCount, 1)
        } else {
            chunkRows(RowType.FILE_CELLS, fileCount, fileColumns)
        }
        return result
    }

    private fun chunkRows(type: RowType, count: Int, columns: Int): List<Row> {
        if (count <= 0) return emptyList()
        val cols = columns.coerceAtLeast(1)
        return (0 until count step cols).map { start ->
            Row(type, start, minOf(cols, count - start))
        }
    }

    /**
     * Línea de tiempo / álbum abierto: cabecera opcional (álbum), y por
     * cada mes su cabecera de sección seguida de las filas de celdas de
     * ese mes, todo en la única lista virtualizada. Los índices de
     * archivo son los de la lista total paginada.
     */
    fun timelineRows(
        sections: List<TimelineLogic.Section>,
        fileColumns: Int,
        showAlbumHeader: Boolean = false,
        listLayout: Boolean = false
    ): List<Row> {
        val result = mutableListOf<Row>()
        if (showAlbumHeader) result += Row(RowType.ALBUM_HEADER)
        for (section in sections) {
            result += Row(
                RowType.SECTION_HEADER,
                key = section.key, label = section.label
            )
            val cols = if (listLayout) 1
                else fileColumns.coerceAtLeast(1)
            var offset = 0
            while (offset < section.files.size) {
                val count = minOf(cols, section.files.size - offset)
                result += Row(
                    if (listLayout) RowType.FILE_LIST
                    else RowType.FILE_CELLS,
                    start = section.startIndex + offset, count = count,
                    key = section.key
                )
                offset += count
            }
        }
        return result
    }

    /**
     * Cronología completa desde el índice del servidor (v1.40.0):
     * cabecera y filas de TODAS las secciones mes/año, cargadas o
     * no. `start` es el offset global del archivo; la pantalla lo
     * traduce a la ventana cargada y pinta placeholder donde aún no
     * hay archivo. La clave lleva prefijo «idx:» para distinguirlo
     * de las secciones locales de álbum. Las filas no cambian al
     * cargar una ventana: el scroll se conserva en el salto.
     */
    fun timelineIndexRows(
        index: TimelineIndex,
        fileColumns: Int,
        listLayout: Boolean = false
    ): List<Row> {
        val result = mutableListOf<Row>()
        val cols = if (listLayout) 1 else fileColumns.coerceAtLeast(1)
        for (section in index.sections) {
            val label = TimelineLogic.monthLabel(
                section.year, section.monthZeroBased)
            result += Row(
                RowType.SECTION_HEADER,
                start = section.offset,
                count = section.count,
                key = "idx:" + section.key, label = label
            )
            var offset = 0
            while (offset < section.count) {
                val count = minOf(cols, section.count - offset)
                result += Row(
                    if (listLayout) RowType.FILE_LIST
                    else RowType.FILE_CELLS,
                    start = section.offset + offset, count = count,
                    key = "idx:" + section.key, label = label
                )
                offset += count
            }
        }
        return result
    }

    /** ¿La fila es de cronología indexada (offset global)? */
    fun isIndexRow(row: Row): Boolean = row.key.startsWith("idx:")

    /**
     * Álbum abierto con orden nombre/manual: cabecera + celdas planas
     * en el orden guardado, sin secciones de mes que lo contradigan.
     */
    fun albumFileRows(
        fileCount: Int,
        fileColumns: Int,
        listLayout: Boolean = false
    ): List<Row> {
        val result = mutableListOf(Row(RowType.ALBUM_HEADER))
        result += if (listLayout) {
            chunkRows(RowType.FILE_LIST, fileCount, 1)
        } else {
            chunkRows(RowType.FILE_CELLS, fileCount, fileColumns)
        }
        return result
    }

    /**
     * Lista de álbumes: cabecera (crear) + tarjetas; sin álbumes, una
     * fila de estado vacío con la acción de crear.
     */
    fun albumRows(albumCount: Int, albumColumns: Int): List<Row> {
        val result = mutableListOf(Row(RowType.ALBUM_HEADER))
        if (albumCount <= 0) {
            result += Row(RowType.EMPTY_STATE)
        } else {
            result += chunkRows(RowType.ALBUM_CARDS, albumCount, albumColumns)
        }
        return result
    }

    /**
     * Inicio compacto (v1.28.0): franja de estado, Recientes abierto
     * y Destacados/Compartidos/Actividad como scaffolds plegados por
     * defecto. Álbumes y carpetas ya tienen tab principal y no se
     * duplican aquí. Todo sigue en la única lista virtualizada.
     */
    fun homeRows(
        recentCount: Int,
        starredCount: Int,
        albumCount: Int = 0,
        folderCount: Int = 0,
        shareCount: Int,
        activityCount: Int = 0,
        fileColumns: Int,
        cardColumns: Int,
        listLayout: Boolean = false,
        starredExpanded: Boolean = false,
        sharedExpanded: Boolean = false,
        activityExpanded: Boolean = false
    ): List<Row> {
        val result = mutableListOf(Row(RowType.HOME_HEADER))
        fun files(label: String, count: Int, key: String) {
            result += Row(RowType.SECTION_HEADER, key = key, label = label)
            if (count <= 0) {
                result += Row(RowType.EMPTY_STATE, key = key)
            } else if (listLayout) {
                result += chunkRows(RowType.FILE_LIST, count, 1)
                    .map { it.copy(key = key) }
            } else {
                result += chunkRows(RowType.FILE_CELLS, count, fileColumns)
                    .map { it.copy(key = key) }
            }
        }
        files("Recientes", recentCount, "recent")
        result += Row(
            RowType.SECTION_HEADER, key = "starred",
            label = "Destacados · $starredCount")
        if (starredExpanded) {
            if (starredCount <= 0) {
                result += Row(RowType.EMPTY_STATE, key = "starred")
            } else if (listLayout) {
                result += chunkRows(RowType.FILE_LIST, starredCount, 1)
                    .map { it.copy(key = "starred") }
            } else {
                result += chunkRows(
                    RowType.FILE_CELLS, starredCount, fileColumns)
                    .map { it.copy(key = "starred") }
            }
        }
        result += Row(
            RowType.SECTION_HEADER, key = "shares",
            label = "Compartidos · $shareCount activos")
        if (sharedExpanded) {
            if (shareCount <= 0) {
                result += Row(RowType.EMPTY_STATE, key = "shares")
            } else {
                result += chunkRows(RowType.SHARE_CARDS, shareCount, 1)
                    .map { it.copy(key = "shares") }
            }
        }
        result += Row(
            RowType.SECTION_HEADER, key = "activity",
            label = if (activityCount > 0) {
                "Actividad · $activityCount eventos"
            } else {
                "Actividad"
            })
        if (activityExpanded) {
            if (activityCount <= 0) {
                result += Row(RowType.EMPTY_STATE, key = "activity")
            } else {
                result += chunkRows(
                    RowType.ACTIVITY_ITEMS, activityCount, 1)
                    .map { it.copy(key = "activity") }
            }
        }
        return result
    }

    /** Compartidos/Actividad: cabecera + filas de uno en uno. */
    fun simpleRows(type: RowType, count: Int): List<Row> {
        val result = mutableListOf(Row(RowType.HOME_HEADER))
        result += chunkRows(type, count, 1)
        if (count <= 0) result += Row(RowType.EMPTY_STATE)
        return result
    }

    /** Limpieza/Sin conexión: cabecera + filas de uno en uno. */
    fun moreBRows(count: Int): List<Row> {
        val result = mutableListOf(Row(RowType.MORE_B_HEADER))
        result += chunkRows(RowType.MORE_B_ITEMS, count, 1)
        if (count <= 0) result += Row(RowType.EMPTY_STATE)
        return result
    }

    /** Archivos en vista lista: una fila por archivo. */
    fun fileListRows(fileCount: Int): List<Row> =
        chunkRows(RowType.FILE_LIST, fileCount, 1)

    /** Última fila alcanzable: siempre el final de archivos si los hay. */
    fun lastRowIndex(rows: List<Row>): Int = rows.lastIndex
}

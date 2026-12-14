package es.redmidrive.app.theme
import es.redmidrive.app.Album
import es.redmidrive.app.AlbumPayloads
import es.redmidrive.app.DriveClient
import es.redmidrive.app.GalleryScreen

/**
 * Álbumes tematizados (v1.18.0, servidor 1.13.0): plantilla,
 * descripción, acento, portada y orden propios del álbum. El acento
 * es una paleta Aurora ya verificada AA en claro/oscuro
 * ([ThemePalette]), nunca un color libre: la cabecera/tarjeta del
 * álbum usa los tokens de esa paleta en el modo actual sin cambiar
 * el resto de la app. Lógica pura y testeable; la UI vive en
 * GalleryScreen y los cuerpos JSON en [AlbumPayloads].
 */
enum class AlbumTemplate(
    val wire: String,
    val label: String,
    val description: String,
    val defaultAccent: ThemePalette,
    val defaultSort: AlbumSortOrder
) {
    VIAJE(
        "viaje", "Viaje", "Ruta e historia en orden cronológico.",
        ThemePalette.OCEANO, AlbumSortOrder.CHRONOLOGICAL
    ),
    FAMILIA(
        "familia", "Familia", "Cálido, lo más reciente primero.",
        ThemePalette.ATARDECER, AlbumSortOrder.REVERSE_CHRONOLOGICAL
    ),
    TRABAJO(
        "trabajo", "Trabajo", "Sobrio y ordenado por nombre.",
        ThemePalette.DEFAULT, AlbumSortOrder.NAME
    ),
    MINIMAL(
        "minimal", "Minimal", "Neutro, como la galería.",
        ThemePalette.DEFAULT, AlbumSortOrder.REVERSE_CHRONOLOGICAL
    );

    companion object {
        fun decode(raw: String?): AlbumTemplate =
            entries.firstOrNull { it.wire == raw } ?: MINIMAL
    }
}

enum class AlbumSortOrder(
    val wire: String,
    val label: String,
    val description: String
) {
    CHRONOLOGICAL(
        "chronological", "Cronológico", "De lo más antiguo a lo nuevo."
    ),
    REVERSE_CHRONOLOGICAL(
        "reverse_chronological", "Más reciente",
        "Lo último primero, como la línea de tiempo."
    ),
    NAME("name", "Nombre", "Alfabético A–Z."),
    MANUAL(
        "manual", "Manual", "El orden que tú fijes al editar."
    );

    /** Agrupar por mes solo tiene sentido en órdenes por fecha. */
    val groupedByMonth: Boolean
        get() = this == CHRONOLOGICAL || this == REVERSE_CHRONOLOGICAL

    companion object {
        fun decode(raw: String?): AlbumSortOrder =
            entries.firstOrNull { it.wire == raw }
                ?: REVERSE_CHRONOLOGICAL
    }
}

enum class AlbumCoverMode(val wire: String, val label: String) {
    AUTO("auto", "Automática"),
    CHOSEN("chosen", "Elegida");

    companion object {
        fun decode(raw: String?): AlbumCoverMode =
            entries.firstOrNull { it.wire == raw } ?: AUTO
    }
}

/**
 * Borrador de crear/editar álbum. Al crear no hay archivos todavía:
 * la portada es automática y se elige después al editar. La
 * validación espeja la del servidor (nombre ≤128, descripción
 * ≤500, portada elegida exige archivo) para fallar en local con un
 * mensaje claro; el servidor sigue siendo la autoridad.
 */
data class AlbumDraft(
    val name: String = "",
    val template: AlbumTemplate = AlbumTemplate.MINIMAL,
    val description: String = "",
    val accent: ThemePalette = ThemePalette.DEFAULT,
    val coverMode: AlbumCoverMode = AlbumCoverMode.AUTO,
    val chosenCoverFileId: String? = null,
    val sortOrder: AlbumSortOrder = AlbumSortOrder.REVERSE_CHRONOLOGICAL
) {
    /** Errores accionables; vacío = listo para enviar. */
    fun validationErrors(creating: Boolean): List<String> {
        val errors = mutableListOf<String>()
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            errors += "Ponle un nombre al álbum."
        } else if (cleanName.length > MAX_NAME_LENGTH) {
            errors += "El nombre supera $MAX_NAME_LENGTH caracteres."
        }
        if (description.trim().length > MAX_DESCRIPTION_LENGTH) {
            errors += "La descripción supera " +
                "$MAX_DESCRIPTION_LENGTH caracteres."
        }
        if (coverMode == AlbumCoverMode.CHOSEN && creating) {
            errors += "La portada se elige al editar, cuando el " +
                "álbum tenga archivos."
        } else if (coverMode == AlbumCoverMode.CHOSEN &&
            chosenCoverFileId.isNullOrBlank()
        ) {
            errors += "Elige un archivo del álbum como portada o " +
                "usa la automática."
        }
        return errors
    }

    /** Cuerpo JSON como mapa puro (lo convierte DriveClient). */
    fun payload(
        creating: Boolean,
        manualOrder: List<String>? = null
    ): Map<String, Any?> {
        val payload = linkedMapOf<String, Any?>(
            "name" to name.trim(),
            "template" to template.wire,
            "description" to description.trim(),
            "accent" to accent.storageValue,
            "sort_order" to sortOrder.wire
        )
        if (!creating) {
            payload["cover_mode"] = coverMode.wire
            if (coverMode == AlbumCoverMode.CHOSEN) {
                payload["chosen_cover_file_id"] = chosenCoverFileId
            }
            // Automática: no se manda chosen_cover_file_id, así la
            // elección guardada se conserva por si se reactiva.
            if (manualOrder != null) {
                payload["manual_order"] = manualOrder.distinct()
            }
        }
        return payload
    }

    companion object {
        const val MAX_NAME_LENGTH = 128
        const val MAX_DESCRIPTION_LENGTH = 500

        /** Borrador inicial al crear con una plantilla (sugerencias). */
        fun forTemplate(template: AlbumTemplate): AlbumDraft = AlbumDraft(
            template = template,
            accent = template.defaultAccent,
            sortOrder = template.defaultSort
        )

        fun fromAlbum(album: Album): AlbumDraft = AlbumDraft(
            name = album.name,
            template = album.template,
            description = album.description,
            accent = album.accent,
            coverMode = album.coverMode,
            chosenCoverFileId = album.chosenCoverFileId,
            sortOrder = album.sortOrder
        )
    }
}

object AlbumThemeLogic {

    /** Firma para reciclaje de tarjeta/cabecera: cambia con el tema. */
    fun signature(album: Album): String = listOf(
        album.id, album.name, album.fileCount, album.totalSize,
        album.coverFileId, album.latestAtSec, album.template.wire,
        album.description, album.accent.storageValue,
        album.coverMode.wire, album.chosenCoverFileId,
        album.sortOrder.wire
    ).joinToString(":")

    /** «Viaje · Océano · Cronológico» para tarjeta/cabecera. */
    fun themeLabel(album: Album): String =
        "${album.template.label} · ${album.accent.label} · " +
            album.sortOrder.label

    /**
     * Mueve un elemento del orden manual una posición (delta -1/+1);
     * en los extremos devuelve la lista igual. Sin duplicar ids.
     */
    fun moveManual(ids: List<String>, index: Int, delta: Int): List<String> {
        if (index !in ids.indices) return ids
        val target = index + delta
        if (target !in ids.indices) return ids
        val result = ids.toMutableList()
        val item = result.removeAt(index)
        result.add(target, item)
        return result
    }

    /**
     * Orden manual a enviar: solo si el álbum queda en manual y el
     * orden cargado difiere del inicial; si no, null (no tocar).
     */
    fun manualOrderToSend(
        sortOrder: AlbumSortOrder,
        initialIds: List<String>,
        currentIds: List<String>
    ): List<String>? =
        if (sortOrder == AlbumSortOrder.MANUAL &&
            currentIds.isNotEmpty() && currentIds != initialIds
        ) {
            currentIds
        } else {
            null
        }
}

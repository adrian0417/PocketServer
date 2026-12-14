package es.redmidrive.app.albums

/**
 * Destino álbum de una subida manual (v1.22.0), solo cliente: el
 * servidor no conoce «subir a álbum»; tras upload/dedup el cliente
 * añade el fileId al álbum con la API existente e idempotente.
 * Lógica pura y testeada: identidad de cola, limpieza del destino
 * pendiente y clasificación del resultado al añadir.
 */
object AlbumUploadLogic {

    /** Qué hacer tras subir un archivo con álbum destino. */
    enum class AddOutcome {
        /** Sin álbum destino: DONE directo. */
        NO_ALBUM,

        /** Añadir fileId al álbum y solo entonces DONE. */
        ADD_THEN_DONE,

        /** Sin fileId no se puede añadir: ERROR reintentable. */
        RETRY_NO_FILE_ID
    }

    fun outcomeBeforeDone(
        albumId: String?,
        fileId: String?
    ): AddOutcome = when {
        albumId.isNullOrBlank() -> AddOutcome.NO_ALBUM
        fileId.isNullOrBlank() -> AddOutcome.RETRY_NO_FILE_ID
        else -> AddOutcome.ADD_THEN_DONE
    }

    /** Clasificación de un fallo al añadir al álbum ya subido. */
    enum class AddFailure {
        /** 404: el álbum ya no existe; DONE con aviso, no bloquea. */
        TERMINAL_ALBUM_GONE,

        /** Red/5xx/401/otros: ERROR reintentable (no DONE). */
        RETRYABLE
    }

    fun classifyAddFailure(httpCode: Int): AddFailure =
        if (httpCode == 404) {
            AddFailure.TERMINAL_ALBUM_GONE
        } else {
            AddFailure.RETRYABLE
        }

    /**
     * Identidad de un elemento de la cola manual: mismo URI a otra
     * carpeta, otro álbum u otra versión es OTRO elemento; repetir
     * exactamente el mismo destino reactiva el existente (reanudación
     * y dedup del servidor hacen el resto).
     */
    fun manualIdentity(
        uri: String,
        folderId: String?,
        albumId: String?,
        versionOfFileId: String?
    ): String = listOf(
        uri.trim(),
        folderId?.trim().orEmpty(),
        albumId?.trim().orEmpty(),
        versionOfFileId?.trim().orEmpty()
    ).joinToString("\u0001")

    /**
     * El destino álbum pendiente solo vive entre elegir destino y
     * recibir el resultado SAF. Subida genérica sin álbum, nueva
     * versión y cancelación SAF lo limpian siempre: un álbum viejo
     * nunca contamina la siguiente subida.
     */
    enum class PendingEvent {
        GENERIC_UPLOAD, NEW_VERSION, SAF_CANCELLED, SAF_PICKED
    }

    fun pendingAlbumSurvives(event: PendingEvent): Boolean = false

    /** Etiqueta de destino para cola/toast: carpeta física + álbum. */
    fun destinationLabel(
        folderLabel: String,
        albumLabel: String?
    ): String {
        val folder = folderLabel.ifBlank { "Raíz" }
        val album = albumLabel?.trim().orEmpty()
        return if (album.isEmpty()) {
            folder
        } else {
            "$folder · álbum «$album»"
        }
    }
}

/**
 * Orden del flujo de subida manual (v1.47.2, reporte de Adrian):
 * los archivos se eligen SIEMPRE primero con SAF; ningún diálogo de
 * destino va antes del selector.
 *
 * - «Subir a este álbum»: SAF directo -> confirmación con el álbum
 *   ya fijado (raíz por defecto; carpeta física solo como opción
 *   secundaria «Carpeta…» tras elegir archivos) -> encolar.
 * - «Subir archivo…» genérico: SAF -> carpeta destino (raíz u otra)
 *   -> álbum opcional -> encolar.
 * - «Subir nueva versión…»: SAF -> encolar (sin cambios).
 *
 * Cancelar en cualquier paso (SAF, confirmación, carpeta, álbum o
 * filtros, también con atrás/tocar fuera) limpia todo el estado
 * pendiente: ni álbum, ni carpeta, ni versión, ni archivos elegidos
 * sobreviven para contaminar la siguiente subida ni dejan la UI
 * bloqueada. Lógica pura: la UI solo sigue estos pasos.
 */
object UploadFlowLogic {

    /** Desde dónde se entra a subir. */
    enum class Entry { ALBUM, GENERIC, NEW_VERSION }

    /** Pasos visibles del flujo, en orden. */
    enum class Step {
        /** Selector de archivos del sistema (SAF). */
        SAF_PICK,

        /**
         * Confirmación «subir a este álbum» tras SAF: álbum fijado,
         * raíz por defecto y carpeta como opción secundaria.
         */
        ALBUM_CONFIRM,

        /** Carpeta física destino (raíz u otra). */
        FOLDER_DESTINATION,

        /** Álbum lógico destino opcional (solo genérico). */
        ALBUM_DESTINATION,

        /** Encolar en la cola manual persistente. */
        ENQUEUE
    }

    /** Secuencia completa de pasos para cada entrada. */
    fun steps(entry: Entry): List<Step> = when (entry) {
        Entry.ALBUM -> listOf(
            Step.SAF_PICK, Step.ALBUM_CONFIRM, Step.ENQUEUE)
        Entry.GENERIC -> listOf(
            Step.SAF_PICK, Step.FOLDER_DESTINATION,
            Step.ALBUM_DESTINATION, Step.ENQUEUE)
        Entry.NEW_VERSION -> listOf(Step.SAF_PICK, Step.ENQUEUE)
    }

    /**
     * La carpeta en flujo álbum es secundaria/opcional: no es un
     * paso obligatorio, solo se abre si Adrian pulsa «Carpeta…» en
     * la confirmación posterior a SAF.
     */
    fun folderIsOptionalSecondary(entry: Entry): Boolean =
        entry == Entry.ALBUM

    /** Carpeta por defecto si no se abre la opción secundaria. */
    fun defaultFolderId(entry: Entry): String? = null // raíz

    /** Primer paso siempre SAF: ningún destino se pide antes. */
    fun firstStep(entry: Entry): Step = steps(entry).first()

    /**
     * Cancelar cualquier paso limpia el pendiente completo
     * (álbum/carpeta/versión/archivos elegidos). Sin excepciones:
     * un estado a medias nunca sobrevive a una cancelación.
     */
    fun clearsPendingOnCancel(step: Step): Boolean = true

    /**
     * Qué entrada representa el estado pendiente al volver de SAF:
     * versión manda, después álbum fijado, si no genérico. Es la
     * misma precedencia que aplica la UI al encolar.
     */
    fun entryForPending(
        versionOfFileId: String?,
        albumId: String?
    ): Entry = when {
        !versionOfFileId.isNullOrBlank() -> Entry.NEW_VERSION
        !albumId.isNullOrBlank() -> Entry.ALBUM
        else -> Entry.GENERIC
    }
}

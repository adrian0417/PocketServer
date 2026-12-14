package es.redmidrive.app.experience

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.PlayerLogic
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.chip
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.cleanup.OfflineKind
import es.redmidrive.app.offline.OfflineCache
import es.redmidrive.app.settings.Settings
import kotlin.concurrent.thread


/**
 * Lógica pura de la cuadrícula de recuerdos/álbumes inteligentes/
 * personas (v1.47): columnas según ancho y fuente, filas, estado
 * carga/vacío/error/contenido y metadatos del detalle. La cuadrícula
 * muestra solo miniaturas, sin nombres; el nombre vive en el detalle
 * (y en la descripción accesible de cada celda).
 */
object MemoryGridLogic {

    enum class GridState { LOADING, EMPTY, ERROR, CONTENT }

    fun state(
        loading: Boolean, error: String?, fileCount: Int
    ): GridState = when {
        loading -> GridState.LOADING
        error != null -> GridState.ERROR
        fileCount == 0 -> GridState.EMPTY
        else -> GridState.CONTENT
    }

    /** Columnas: celda objetivo ~104 dp, entre 2 y 6. */
    fun columns(widthDp: Int, fontScale: Float): Int {
        val cell = 104f * fontScale.coerceIn(1f, 1.3f)
        return (widthDp / cell).toInt().coerceIn(2, 6)
    }

    /** Lado de celda (dp) para el ancho útil del diálogo. */
    fun cellDp(widthDp: Int, columns: Int): Int {
        val usable = (widthDp * 0.92f - 40f).coerceAtLeast(160f)
        return (usable / columns.coerceAtLeast(1)).toInt()
            .coerceIn(72, 180)
    }

    fun <T> rows(items: List<T>, columns: Int): List<List<T>> =
        items.chunked(columns.coerceAtLeast(1))

    /**
     * Metadatos del detalle como pares etiqueta/valor; fecha y
     * tamaño se formatean fuera para mantener esto puro.
     */
    fun metadataLines(
        file: DriveFile,
        formatDate: (Long) -> String,
        formatBytes: (Long) -> String
    ): List<Pair<String, String>> {
        val lines = mutableListOf<Pair<String, String>>()
        val dateLabel = if (file.hasCaptureDate) {
            "Fecha de captura"
        } else {
            "Fecha de subida"
        }
        lines += dateLabel to formatDate(file.timelineAt)
        lines += "Tamaño" to formatBytes(file.size)
        lines += "Tipo" to file.typeLabel
        lines += "Carpeta" to file.folder.ifBlank { "Raíz" }
        if (file.width != null && file.height != null) {
            lines += "Dimensiones" to "${file.width} × ${file.height}"
        }
        file.durationMs?.takeIf { it > 0 }?.let { ms ->
            val totalSec = ms / 1000
            lines += "Duración" to
                "%d:%02d".format(totalSec / 60, totalSec % 60)
        }
        if (file.favorite) lines += "Favorito" to "Sí"
        if (file.isMotion) {
            lines += "Foto en movimiento" to "Sí"
        }
        return lines
    }
}

/**
 * Sección Experiencia en Ajustes (v1.45.0, bloque D): recuerdos y
 * álbumes inteligentes editables, personas opt-in solo locales,
 * música real con cola/carátulas/segundo plano/offline, documentos
 * con visor y edición ligera, y mapa de nodos simple. Todo contra
 * /api/family/experience (permisos familiares aplicados).
 */
class BlockDUi(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val settings: Settings,
    private val toast: (String) -> Unit
) {
    private lateinit var statusView: TextView
    private lateinit var container: LinearLayout
    private var playerTitle: TextView? = null
    private var playerSeek: SeekBar? = null
    private var playerTime: TextView? = null
    private var playButton: android.widget.Button? = null
    private var coverView: ImageView? = null
    private var seeking = false
    @Volatile private var busy = false
    private var showHiddenMemories = false
    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null

    fun build(): View = with(activity) {
        val card = card()
        card.addView(label(
            "Experiencia: recuerdos, música y documentos",
            15f, bold = true, topMarginDp = 0))
        statusView = label("Cargando experiencia…", 14f, topMarginDp = 6)
        card.addView(statusView)
        container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(container)
        card.addView(secondaryButton(
            "Actualizar experiencia", R.drawable.ic_refresh) {
            refresh()
        })
        MusicPlayback.listener = { state ->
            activity.runOnUiThread { renderPlayerState(state) }
        }
        card
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            val overview = runCatching {
                val base = repository.blockDGet().toMutableMap()
                if (showHiddenMemories) {
                    val all = repository.blockDGet(
                        "memories",
                        query = mapOf("include_hidden" to "1"))
                    base["memories"] = all["memories"]
                }
                base
            }
            activity.runOnUiThread {
                busy = false
                overview.onSuccess { render(it) }.onFailure {
                    statusView.text = "Experiencia no disponible: " +
                        (it.message ?: "error") +
                        " (¿servidor anterior a 1.32.0?)"
                }
            }
        }
    }

    private fun runAction(
        working: String, refreshAfter: Boolean = true,
        work: () -> String
    ) {
        statusView.text = working
        thread {
            val result = runCatching(work)
            activity.runOnUiThread {
                result.onSuccess {
                    statusView.text = it
                    if (refreshAfter) refresh()
                }.onFailure {
                    statusView.text = "Error: " +
                        (it.message ?: "error")
                }
            }
        }
    }

    private fun render(overview: Map<String, Any?>) = with(activity) {
        container.removeAllViews()
        val memories = BlockDLogic.memories(overview)
        statusView.text = "Recuerdos: ${memories.size} · " +
            "álbumes inteligentes: " +
            "${overview["smart_albums_count"] ?: 0}"
        renderMemories(memories)
        renderSmartAlbums()
        renderPeople(overview)
        renderMusic()
        renderDocuments()
        renderNodeMap(overview)
    }

    // -- recuerdos -------------------------------------------------------
    private fun renderMemories(memories: List<MemoryCard>) =
        with(activity) {
            container.addView(label(
                "Recuerdos", 15f, bold = true, topMarginDp = 14))
            container.addView(chip(
                if (showHiddenMemories) "Ocultar los ocultos"
                else "Mostrar ocultos",
                showHiddenMemories
            ) {
                showHiddenMemories = !showHiddenMemories
                refresh()
            })
            if (memories.isEmpty()) {
                container.addView(caption(
                    "Aún no hay recuerdos: sube fotos y aparecerán " +
                        "aquí (un día como hoy, favoritos, el mes " +
                        "pasado…)."))
            }
            for (memory in memories) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isClickable = true
                    isFocusable = true
                    contentDescription =
                        "Abrir recuerdo ${memory.title}"
                    setOnClickListener { showMemoryFiles(memory) }
                }
                memory.coverFileId?.let { coverId ->
                    row.addView(thumbView(coverId, 56))
                }
                val texts = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    addView(label(
                        "${memory.title} · ${memory.fileCount}" +
                            if (memory.state == "hidden") {
                                " (oculto)"
                            } else {
                                ""
                            },
                        14f, bold = true, topMarginDp = 4))
                    addView(caption(memory.subtitle))
                }
                row.addView(texts)
                container.addView(row)
                val actions = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                actions.addView(rowButton("Ver") {
                    showMemoryFiles(memory)
                })
                actions.addView(rowButton(
                    if (memory.state == "pinned") "Desfijar"
                    else "Fijar"
                ) {
                    runAction("Guardando…") {
                        repository.blockDPost(
                            mapOf("key" to memory.key, "state" to
                                if (memory.state == "pinned") {
                                    "visible"
                                } else {
                                    "pinned"
                                }),
                            "memories", "preference")
                        "Recuerdo actualizado."
                    }
                })
                val hidden = memory.state == "hidden"
                actions.addView(rowButton(
                    if (hidden) "Mostrar" else "Ocultar"
                ) {
                    runAction(
                        if (hidden) "Mostrando…" else "Ocultando…"
                    ) {
                        repository.blockDPost(
                            mapOf("key" to memory.key,
                                "state" to if (hidden) {
                                    "visible"
                                } else {
                                    "hidden"
                                }),
                            "memories", "preference")
                        if (hidden) {
                            "Recuerdo visible de nuevo."
                        } else {
                            "Recuerdo oculto. Recupéralo con " +
                                "«Mostrar ocultos»."
                        }
                    }
                })
                container.addView(actions)
                container.addView(secondaryButton(
                    "Guardar como álbum inteligente") {
                    runAction("Creando álbum inteligente…") {
                        repository.blockDPost(
                            mapOf("name" to memory.title,
                                "rule" to memory.rule),
                            "smart-albums")
                        "Álbum inteligente «${memory.title}» creado."
                    }
                })
            }
        }

    private fun showMemoryFiles(memory: MemoryCard) {
        statusView.text = "Abriendo «${memory.title}»…"
        showFileGridDialog(
            title = memory.title,
            subtitle = memory.subtitle,
            load = {
                val data = repository.blockDGet(
                    "memories", memory.key, "files",
                    query = mapOf("limit" to "100"))
                @Suppress("UNCHECKED_CAST")
                (data["files"] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map { DriveFile.fromMap(it) } ?: emptyList()
            },
            extraActionLabel = "Guardar como álbum inteligente",
            onExtraAction = {
                runAction("Creando álbum inteligente…") {
                    repository.blockDPost(
                        mapOf("name" to memory.title,
                            "rule" to memory.rule),
                        "smart-albums")
                    "Álbum inteligente «${memory.title}» creado."
                }
            }
        )
    }

    // -- álbumes inteligentes ----------------------------------------------
    private fun renderSmartAlbums() = with(activity) {
        container.addView(label(
            "Álbumes inteligentes", 15f, bold = true, topMarginDp = 14))
        container.addView(caption(
            "Se actualizan solos según su regla; puedes renombrarlos, " +
                "pausarlos, incluir/excluir fotos y convertirlos en " +
                "álbum normal."))
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(list)
        thread {
            val albums = runCatching {
                BlockDLogic.smartAlbums(
                    repository.blockDGet("smart-albums"))
            }.getOrDefault(emptyList())
            activity.runOnUiThread {
                if (albums.isEmpty()) {
                    list.addView(caption("Ninguno todavía."))
                }
                for (album in albums) {
                    list.addView(label(
                        "${album.name} · ${album.fileCount}" +
                            if (album.enabled) "" else " (pausado)",
                        14f, bold = true, topMarginDp = 8))
                    list.addView(caption(album.ruleLabel))
                    val actions = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    actions.addView(rowButton("Ver") {
                        showSmartAlbumFiles(album)
                    })
                    actions.addView(rowButton("Editar") {
                        editSmartAlbum(album)
                    })
                    actions.addView(rowButton(
                        if (album.enabled) "Pausar" else "Activar"
                    ) {
                        runAction("Guardando…") {
                            repository.blockDPatch(
                                mapOf("enabled" to !album.enabled),
                                "smart-albums", album.id)
                            "Álbum actualizado."
                        }
                    })
                    list.addView(actions)
                    val actions2 = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    actions2.addView(rowButton("A álbum normal") {
                        runAction("Creando álbum…") {
                            val out = repository.blockDPost(
                                emptyMap(), "smart-albums", album.id,
                                "materialize")
                            "Álbum creado con " +
                                "${out["file_count"]} archivos."
                        }
                    })
                    actions2.addView(rowButton("Borrar") {
                        confirm(
                            "Borrar álbum inteligente",
                            "Solo se borra la regla; ningún archivo " +
                                "se toca."
                        ) {
                            runAction("Borrando…") {
                                repository.blockDDelete(
                                    "smart-albums", album.id)
                                "Álbum inteligente borrado."
                            }
                        }
                    })
                    list.addView(actions2)
                }
            }
        }
        container.addView(primaryButton(
            "Nuevo álbum inteligente") { createSmartAlbum() })
    }

    private fun createSmartAlbum() {
        val presets = BlockDLogic.RULE_PRESETS
        AlertDialog.Builder(activity)
            .setTitle("Regla del álbum inteligente")
            .setItems(presets.map { it.first }.toTypedArray()) {
                _, which ->
                val (label, rule) = presets[which]
                askText("Nombre", label) { name ->
                    runAction("Creando…") {
                        repository.blockDPost(
                            mapOf("name" to name, "rule" to rule),
                            "smart-albums")
                        "Álbum inteligente creado."
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun editSmartAlbum(album: SmartAlbumCard) {
        askText("Nombre del álbum", album.name) { name ->
            runAction("Guardando…") {
                repository.blockDPatch(
                    mapOf("name" to name), "smart-albums", album.id)
                "Nombre guardado."
            }
        }
    }

    private fun showSmartAlbumFiles(album: SmartAlbumCard) {
        statusView.text = "Abriendo «${album.name}»…"
        showFileGridDialog(
            title = album.name,
            subtitle = album.ruleLabel,
            load = {
                val data = repository.blockDGet(
                    "smart-albums", album.id,
                    query = mapOf("limit" to "100"))
                @Suppress("UNCHECKED_CAST")
                val smart = data["smart_album"]
                    as? Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                (smart?.get("files") as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map { DriveFile.fromMap(it) } ?: emptyList()
            },
            excludeLabel = "Excluir de este álbum",
            onExclude = { file, done ->
                thread {
                    val result = runCatching {
                        repository.blockDPost(
                            mapOf("file_id" to file.id,
                                "action" to "exclude"),
                            "smart-albums", album.id, "override")
                    }
                    activity.runOnUiThread {
                        result.onSuccess {
                            statusView.text =
                                "Foto excluida de «${album.name}»."
                            refresh()
                            done(true)
                        }.onFailure {
                            statusView.text = "Error: " +
                                (it.message ?: "error")
                            done(false)
                        }
                    }
                }
            }
        )
    }

    // -- personas ------------------------------------------------------------
    private fun renderPeople(overview: Map<String, Any?>) =
        with(activity) {
            container.addView(label(
                "Personas (opt-in, solo local)", 15f, bold = true,
                topMarginDp = 14))
            container.addView(caption(BlockDLogic.PEOPLE_EXPLANATION))
            @Suppress("UNCHECKED_CAST")
            val status = PeopleStatus.fromMap(
                (overview["people"] as? Map<String, Any?>)
                    ?: emptyMap())
            container.addView(caption(
                if (status.enabled) {
                    "Activado en este nodo · ${status.peopleCount} " +
                        "personas · ${status.taggedFiles} marcas"
                } else {
                    "Desactivado."
                }))
            if (!status.enabled) {
                container.addView(primaryButton(
                    "Activar Personas en este nodo") {
                    AlertDialog.Builder(activity)
                        .setTitle("Activar Personas")
                        .setMessage(
                            "Solo local y manual: sin reconocimiento " +
                                "ni plantillas, nada sale de este " +
                                "nodo ni entra en copias. ¿Das tu " +
                                "consentimiento?")
                        .setPositiveButton("Sí, activar") { _, _ ->
                            runAction("Activando…") {
                                repository.blockDPost(
                                    mapOf("consent" to true,
                                        "local_only" to true),
                                    "people", "enable")
                                "Personas activado solo en este nodo."
                            }
                        }
                        .setNegativeButton("Cancelar", null)
                        .showTranslated()
                })
                return@with
            }
            val list = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            container.addView(list)
            thread {
                val people = runCatching {
                    BlockDLogic.people(
                        repository.blockDGet("people"))
                }.getOrDefault(emptyList())
                activity.runOnUiThread {
                    if (people.isEmpty()) {
                        list.addView(caption(
                            "Ninguna persona todavía."))
                    }
                    for (person in people) {
                        list.addView(label(
                            "${person.name} · ${person.fileCount} " +
                                "fotos", 14f, bold = true,
                            topMarginDp = 8))
                        val actions = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        actions.addView(rowButton("Ver fotos") {
                            showPersonFiles(person)
                        })
                        actions.addView(rowButton("Marcar foto") {
                            tagPhotoFor(person)
                        })
                        actions.addView(rowButton("Borrar") {
                            confirm(
                                "Borrar persona",
                                "Se borran el nombre y las marcas; " +
                                    "ninguna foto se toca."
                            ) {
                                runAction("Borrando…") {
                                    repository.blockDDelete(
                                        "people", person.id)
                                    "Persona borrada."
                                }
                            }
                        })
                        list.addView(actions)
                    }
                }
            }
            container.addView(primaryButton("Nueva persona") {
                askText("Nombre", "") { name ->
                    runAction("Creando…") {
                        repository.blockDPost(
                            mapOf("name" to name), "people")
                        "Persona creada (solo en este nodo)."
                    }
                }
            })
            container.addView(secondaryButton("Desactivar Personas") {
                runAction("Desactivando…") {
                    repository.blockDPost(
                        emptyMap(), "people", "disable")
                    "Personas desactivado; los datos quedan " +
                        "ocultos hasta borrarlos."
                }
            })
            container.addView(dangerButton(
                "Borrar todos los datos de personas") {
                confirm(
                    "Borrar datos de personas",
                    "Borrado total e inmediato en este nodo: " +
                        "nombres y marcas. No hay plantillas que " +
                        "borrar porque nunca se guardaron."
                ) {
                    runAction("Borrando…") {
                        repository.blockDPost(
                            mapOf("scope" to "all"),
                            "people", "erase")
                        "Datos de personas borrados."
                    }
                }
            })
        }

    private fun showPersonFiles(person: PersonCard) {
        statusView.text = "Abriendo fotos de ${person.name}…"
        showFileGridDialog(
            title = person.name,
            load = {
                val data = repository.blockDGet(
                    "people", person.id,
                    query = mapOf("limit" to "100"))
                @Suppress("UNCHECKED_CAST")
                val personMap = data["person"]
                    as? Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                (personMap?.get("files") as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.map { DriveFile.fromMap(it) } ?: emptyList()
            },
            excludeLabel = "Quitar marca",
            onExclude = { file, done ->
                thread {
                    val result = runCatching {
                        repository.blockDPost(
                            mapOf("file_id" to file.id),
                            "people", person.id, "files", "remove")
                    }
                    activity.runOnUiThread {
                        result.onSuccess {
                            statusView.text = "Marca quitada."
                            refresh()
                            done(true)
                        }.onFailure {
                            statusView.text = "Error: " +
                                (it.message ?: "error")
                            done(false)
                        }
                    }
                }
            }
        )
    }

    private fun tagPhotoFor(person: PersonCard) {
        runAction("Buscando fotos…", refreshAfter = false) {
            val data = repository.familyFiles()
            @Suppress("UNCHECKED_CAST")
            val files = (data["files"] as? List<*>)
                ?.filterIsInstance<Map<String, Any?>>()
                ?.map { DriveFile.fromMap(it) }
                ?.filter { it.isImage }?.take(50) ?: emptyList()
            activity.runOnUiThread {
                if (files.isEmpty()) {
                    toast("No hay fotos visibles para marcar.")
                } else {
                    AlertDialog.Builder(activity)
                        .setTitle("Marcar foto de ${person.name}")
                        .setItems(files.map { it.name }
                            .toTypedArray()) { _, which ->
                            runAction("Marcando…") {
                                repository.blockDPost(
                                    mapOf(
                                        "file_id" to files[which].id,
                                        "source" to "manual"),
                                    "people", person.id, "files")
                                "Foto marcada a mano."
                            }
                        }
                        .setNegativeButton("Cancelar", null)
                        .showTranslated()
                }
            }
            "Elige una foto."
        }
    }

    // -- música ---------------------------------------------------------------
    private fun renderMusic() = with(activity) {
        container.addView(label(
            "Música", 15f, bold = true, topMarginDp = 14))
        container.addView(caption(
            "Biblioteca con carátulas, cola, segundo plano con " +
                "controles y descarga offline verificada."))
        renderPlayer()
        val searchField = EditText(activity).apply {
            hint = "Buscar artista, álbum o tema"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        container.addView(searchField)
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun loadMusic(query: String) {
            list.removeAllViews()
            list.addView(caption("Cargando música…"))
            thread {
                val result = runCatching {
                    val data = repository.blockDGet(
                        "music",
                        query = mapOf("limit" to "200",
                            "q" to query))
                    Track.listFrom(data) to data
                }
                activity.runOnUiThread {
                    list.removeAllViews()
                    result.onSuccess { (tracks, _) ->
                        if (tracks.isEmpty()) {
                            list.addView(caption(
                                "Sin pistas visibles. Sube audio " +
                                    "o pide el servicio Música al " +
                                    "administrador."))
                        }
                        for ((artist, artistTracks) in
                            BlockDLogic.byArtist(tracks)) {
                            list.addView(label(
                                "$artist · ${artistTracks.size}",
                                14f, bold = true, topMarginDp = 8))
                            for (track in artistTracks.take(50)) {
                                list.addView(trackRow(
                                    track, tracks))
                            }
                        }
                    }.onFailure {
                        list.addView(caption(
                            "Música no disponible: " +
                                (it.message ?: "error")))
                    }
                }
            }
        }
        container.addView(secondaryButton("Buscar música") {
            loadMusic(searchField.text.toString().trim())
        })
        container.addView(list)
        loadMusic("")
        renderPlaylists()
        container.addView(secondaryButton(
            "Descargar música para offline") {
            downloadMusicOffline(null)
        })
    }

    private fun trackRow(track: Track, queue: List<Track>): View =
        with(activity) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
            }
            if (track.hasCover) {
                row.addView(coverView(track.file.id, 48))
            }
            val texts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(label(track.title, 14f, bold = true,
                    topMarginDp = 0))
                addView(caption(
                    track.subtitle + " · " +
                        formatBytes(track.file.size) +
                        if (track.playCount > 0) {
                            " · ${track.playCount} escuchas"
                        } else {
                            ""
                        }))
            }
            row.addView(texts)
            row.addView(rowButton("▶") {
                playQueue(queue, queue.indexOf(track))
            })
            row.addView(rowButton("+ Lista") {
                addToPlaylist(track)
            })
            row
        }

    private fun renderPlayer() = with(activity) {
        val playerCard = card()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        coverView = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Carátula"
        }
        row.addView(coverView)
        playerTitle = label(
            "Nada sonando", 14f, bold = true, topMarginDp = 0)
        row.addView(playerTitle)
        playerCard.addView(row)
        playerSeek = SeekBar(activity).apply {
            max = 1000
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        bar: SeekBar?, progress: Int, fromUser: Boolean
                    ) {
                        if (fromUser) {
                            val duration =
                                MusicPlayback.state.durationMs
                            playerTime?.text = PlayerLogic.timeLabel(
                                PlayerLogic.seekTargetMs(
                                    progress, duration), duration)
                        }
                    }

                    override fun onStartTrackingTouch(bar: SeekBar?) {
                        seeking = true
                    }

                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        seeking = false
                        val duration =
                            MusicPlayback.state.durationMs
                        val target = PlayerLogic.seekTargetMs(
                            bar?.progress ?: 0, duration)
                        MusicService.send(
                            activity, MusicService.ACTION_SEEK, target)
                        saveQueueState(target)
                    }
                })
        }
        playerCard.addView(playerSeek)
        playerTime = caption("0:00 / 0:00")
        playerCard.addView(playerTime)
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        controls.addView(rowButton("⏮") {
            MusicService.send(activity, MusicService.ACTION_PREV)
        })
        playButton = rowButton("▶") {
            if (MusicPlayback.queue.isEmpty) {
                restoreQueueAndPlay()
            } else {
                MusicService.send(
                    activity, MusicService.ACTION_TOGGLE)
            }
        }
        controls.addView(playButton)
        controls.addView(rowButton("⏭") {
            MusicService.send(activity, MusicService.ACTION_NEXT)
        })
        controls.addView(rowButton("⏹") {
            MusicService.send(activity, MusicService.ACTION_STOP)
            saveQueueState(MusicPlayback.state.positionMs)
        })
        playerCard.addView(controls)
        val modes = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val queue = MusicPlayback.queue
        modes.addView(chip("Aleatorio", queue.shuffle) {
            MusicPlayback.queue = MusicPlayback.queue.copy(
                shuffle = !MusicPlayback.queue.shuffle)
            saveQueueState(MusicPlayback.state.positionMs)
            refresh()
        })
        modes.addView(chip(queue.repeat.label,
            queue.repeat != RepeatMode.OFF) {
            MusicPlayback.queue = MusicPlayback.queue.copy(
                repeat = MusicPlayback.queue.repeat.next())
            saveQueueState(MusicPlayback.state.positionMs)
            refresh()
        })
        modes.addView(chip("Cola (${queue.tracks.size})", false) {
            showQueue()
        })
        playerCard.addView(modes)
        container.addView(playerCard)
        renderPlayerState(MusicPlayback.state)
        startTicker()
    }

    private fun startTicker() {
        ticker?.let { handler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (activity.isFinishing || activity.isDestroyed ||
                    playerTitle?.isAttachedToWindow == false
                ) {
                    ticker = null
                    return
                }
                val state = MusicPlayback.state
                if (state.playing && !seeking) {
                    val position = state.positionMs + 1000
                    renderPlayerState(state.copy(
                        positionMs = position))
                    MusicPlayback.publish(state.copy(
                        positionMs = position))
                }
                handler.postDelayed(this, 1000)
            }
        }
        ticker = runnable
        handler.postDelayed(runnable, 1000)
    }

    private fun renderPlayerState(state: MusicPlayback.State) {
        val track = MusicPlayback.queue.current
        playerTitle?.text = when {
            state.error.isNotEmpty() -> state.error
            track == null -> "Nada sonando"
            else -> "${track.title}\n${track.subtitle}"
        }
        playButton?.text = if (state.playing) "⏸" else "▶"
        if (!seeking) {
            playerSeek?.progress = PlayerLogic.progressPermille(
                state.positionMs, state.durationMs)
            playerTime?.text = PlayerLogic.timeLabel(
                state.positionMs, state.durationMs)
        }
        if (track != null && track.hasCover &&
            coverView?.tag != track.file.id
        ) {
            coverView?.tag = track.file.id
            loadCoverInto(coverView, track.file.id)
        }
    }

    private fun playQueue(tracks: List<Track>, index: Int) {
        if (tracks.isEmpty() || index !in tracks.indices) return
        MusicPlayback.queue = PlayQueue(
            tracks = tracks, index = index,
            shuffle = MusicPlayback.queue.shuffle,
            repeat = MusicPlayback.queue.repeat)
        updateLocalPaths()
        val track = tracks[index]
        if (track.hasCover) {
            thread {
                MusicPlayback.coverBytes = runCatching {
                    repository.musicCoverBytes(track.file.id)
                }.getOrNull()
            }
        } else {
            MusicPlayback.coverBytes = null
        }
        MusicService.startQueue(activity, index)
        saveQueueState(0)
        toast("Sonando: ${track.title}")
    }

    private fun restoreQueueAndPlay() {
        runAction("Recuperando cola…", refreshAfter = false) {
            val data = repository.blockDGet("music", "queue")
            @Suppress("UNCHECKED_CAST")
            val queueMap = data["queue"] as? Map<String, Any?>
            val tracks = queueMap?.let { Track.listFrom(it) }
                ?: emptyList()
            if (tracks.isEmpty()) {
                "Cola vacía: elige una pista."
            } else {
                val index = (queueMap?.get("current_index") as? Number)
                    ?.toInt() ?: 0
                val position = (queueMap?.get("position_ms") as? Number)
                    ?.toLong() ?: 0
                activity.runOnUiThread {
                    MusicPlayback.queue = PlayQueue(
                        tracks = tracks, index = index,
                        shuffle = queueMap?.get("shuffle") == true,
                        repeat = RepeatMode.fromWire(
                            queueMap?.get("repeat_mode")?.toString()
                                ?: "off"))
                    updateLocalPaths()
                    MusicService.startQueue(
                        activity, index, position)
                }
                "Cola recuperada."
            }
        }
    }

    private fun saveQueueState(positionMs: Long) {
        val queue = MusicPlayback.queue
        if (queue.isEmpty) return
        thread {
            runCatching {
                repository.blockDPut(
                    queue.payload(positionMs), "music", "queue")
            }
        }
    }

    private fun updateLocalPaths() {
        val cache = OfflineCache(activity)
        val paths = mutableMapOf<String, String>()
        for (entry in cache.entries()) {
            cache.blob(entry, OfflineKind.ORIGINAL)?.let {
                paths[entry.fileId] = it.absolutePath
            }
        }
        MusicPlayback.localPaths = paths
    }

    private fun showQueue() {
        val queue = MusicPlayback.queue
        if (queue.isEmpty) {
            toast("Cola vacía.")
            return
        }
        val labels = queue.tracks.mapIndexed { index, track ->
            (if (index == queue.index) "▶ " else "") +
                "${track.title} — ${track.artist}"
        }
        AlertDialog.Builder(activity)
            .setTitle("Cola (${queue.tracks.size})")
            .setItems(labels.toTypedArray()) { _, which ->
                AlertDialog.Builder(activity)
                    .setTitle(queue.tracks[which].title)
                    .setItems(arrayOf(
                        "Reproducir ahora", "Subir", "Bajar",
                        "Quitar de la cola")) { _, action ->
                        when (action) {
                            0 -> playQueue(queue.tracks, which)
                            1 -> {
                                MusicPlayback.queue =
                                    queue.moved(which, which - 1)
                                saveQueueState(
                                    MusicPlayback.state.positionMs)
                                refresh()
                            }
                            2 -> {
                                MusicPlayback.queue =
                                    queue.moved(which, which + 1)
                                saveQueueState(
                                    MusicPlayback.state.positionMs)
                                refresh()
                            }
                            3 -> {
                                MusicPlayback.queue =
                                    queue.removed(which)
                                saveQueueState(
                                    MusicPlayback.state.positionMs)
                                refresh()
                            }
                        }
                    }
                    .showTranslated()
            }
            .setNegativeButton("Cerrar", null)
            .showTranslated()
    }

    private fun renderPlaylists() = with(activity) {
        container.addView(label(
            "Playlists", 14f, bold = true, topMarginDp = 12))
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(list)
        thread {
            val playlists = runCatching {
                BlockDLogic.playlists(
                    repository.blockDGet("music", "playlists"))
            }.getOrDefault(emptyList())
            activity.runOnUiThread {
                if (playlists.isEmpty()) {
                    list.addView(caption("Ninguna playlist."))
                }
                for (playlist in playlists) {
                    list.addView(label(
                        "${playlist.name} · ${playlist.trackCount} " +
                            "pistas · " +
                            formatBytes(playlist.totalBytes),
                        14f, bold = true, topMarginDp = 8))
                    val actions = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    actions.addView(rowButton("▶ Reproducir") {
                        playPlaylist(playlist)
                    })
                    actions.addView(rowButton("Offline") {
                        downloadMusicOffline(playlist.id)
                    })
                    actions.addView(rowButton("Borrar") {
                        confirm(
                            "Borrar playlist",
                            "Solo se borra la lista; las pistas " +
                                "siguen en NestStore."
                        ) {
                            runAction("Borrando…") {
                                repository.blockDDelete(
                                    "music", "playlists", playlist.id)
                                "Playlist borrada."
                            }
                        }
                    })
                    list.addView(actions)
                }
            }
        }
        container.addView(primaryButton("Nueva playlist") {
            askText("Nombre de la playlist", "") { name ->
                runAction("Creando…") {
                    repository.blockDPost(
                        mapOf("name" to name), "music", "playlists")
                    "Playlist creada."
                }
            }
        })
    }

    private fun playPlaylist(playlist: PlaylistCard) {
        runAction("Cargando playlist…", refreshAfter = false) {
            val data = repository.blockDGet(
                "music", "playlists", playlist.id)
            @Suppress("UNCHECKED_CAST")
            val map = data["playlist"] as? Map<String, Any?>
            val tracks = map?.let { Track.listFrom(it) }
                ?: emptyList()
            activity.runOnUiThread {
                if (tracks.isEmpty()) {
                    toast("Playlist vacía.")
                } else {
                    playQueue(tracks, 0)
                }
            }
            "${playlist.name}: ${tracks.size} pistas."
        }
    }

    private fun addToPlaylist(track: Track) {
        runAction("Buscando playlists…", refreshAfter = false) {
            val playlists = BlockDLogic.playlists(
                repository.blockDGet("music", "playlists"))
            activity.runOnUiThread {
                if (playlists.isEmpty()) {
                    toast("Crea primero una playlist.")
                } else {
                    AlertDialog.Builder(activity)
                        .setTitle("Añadir a playlist")
                        .setItems(playlists.map { it.name }
                            .toTypedArray()) { _, which ->
                            runAction("Añadiendo…") {
                                repository.blockDPost(
                                    mapOf("file_ids" to
                                        listOf(track.file.id)),
                                    "music", "playlists",
                                    playlists[which].id, "items")
                                "Añadida a " +
                                    playlists[which].name + "."
                            }
                        }
                        .setNegativeButton("Cancelar", null)
                        .showTranslated()
                }
            }
            "Elige playlist."
        }
    }

    private fun downloadMusicOffline(playlistId: String?) {
        runAction("Descargando para offline…") {
            val data = repository.blockDGet(
                "music", "offline-manifest",
                query = if (playlistId != null) {
                    mapOf("playlist_id" to playlistId)
                } else {
                    emptyMap()
                })
            val tracks = Track.listFrom(data)
            if (tracks.isEmpty()) {
                return@runAction "Sin pistas para descargar."
            }
            val cache = OfflineCache(activity)
            val summary = cache.syncFiles(
                activity, repository,
                tracks.map { it.file },
                settings.offlineLimitBytes,
                wifiOnly = false, evictOthers = false,
                onProgress = { message ->
                    activity.runOnUiThread {
                        statusView.text = message
                    }
                },
                useFamilyRoute = true, explicitOriginal = true,
                markExplicit = true)
            updateLocalPaths()
            "Offline: ${summary.downloaded} descargadas, " +
                "${summary.skipped} omitidas, caché " +
                formatBytes(summary.bytes) + "."
        }
    }

    // -- documentos -------------------------------------------------------------
    private fun renderDocuments() = with(activity) {
        container.addView(label(
            "Documentos", 15f, bold = true, topMarginDp = 14))
        container.addView(caption(
            "Visor de texto (PDF/DOCX/… extraído en el servidor o " +
                "por OCR local) y edición ligera de texto con " +
                "versiones: guardar nunca pisa el anterior."))
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(list)
        thread {
            val result = runCatching {
                BlockDLogic.documents(repository.blockDGet(
                    "documents", query = mapOf("limit" to "100")))
            }
            activity.runOnUiThread {
                result.onSuccess { docs ->
                    if (docs.isEmpty()) {
                        list.addView(caption(
                            "Sin documentos visibles."))
                    }
                    for (doc in docs) {
                        list.addView(label(
                            doc.file.name, 14f, bold = true,
                            topMarginDp = 8))
                        list.addView(caption(
                            "${doc.kind.uppercase()} · " +
                                formatBytes(doc.file.size) +
                                if (doc.editable) {
                                    " · editable"
                                } else {
                                    " · solo lectura"
                                } +
                                if (doc.bookmarks.isNotEmpty()) {
                                    " · ${doc.bookmarks.size} " +
                                        "marcadores"
                                } else {
                                    ""
                                }))
                        val actions = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        actions.addView(rowButton("Abrir") {
                            openDocument(doc)
                        })
                        actions.addView(rowButton("Marcador") {
                            bookmarkDocument(doc)
                        })
                        list.addView(actions)
                    }
                }.onFailure {
                    list.addView(caption(
                        "Documentos no disponibles: " +
                            (it.message ?: "error")))
                }
            }
        }
    }

    private fun openDocument(doc: DocumentCard) {
        runAction("Abriendo documento…", refreshAfter = false) {
            val data = repository.blockDGet(
                "documents", doc.file.id, "preview")
            val text = data["text"]?.toString() ?: ""
            val canEdit = data["can_edit"] == true
            val baseSha = data["base_sha256"]?.toString() ?: ""
            activity.runOnUiThread {
                if (canEdit) {
                    editDocumentDialog(doc, text, baseSha)
                } else {
                    val scroll = ScrollView(activity)
                    val view = TextView(activity).apply {
                        this.text = text.ifEmpty {
                            "Sin texto extraíble. Descárgalo " +
                                "desde la galería o activa el OCR " +
                                "local en Análisis."
                        }
                        setPadding(activity.dp(16), activity.dp(12), activity.dp(16), activity.dp(12))
                        setTextIsSelectable(true)
                    }
                    scroll.addView(view)
                    AlertDialog.Builder(activity)
                        .setTitle(doc.file.name)
                        .setView(scroll)
                        .setPositiveButton("Cerrar", null)
                        .showTranslated()
                }
            }
            doc.file.name
        }
    }

    private fun editDocumentDialog(
        doc: DocumentCard, text: String, baseSha: String
    ) {
        val editor = EditText(activity).apply {
            setText(text)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 10
            gravity = android.view.Gravity.TOP
        }
        val scroll = ScrollView(activity)
        scroll.addView(editor)
        AlertDialog.Builder(activity)
            .setTitle(doc.file.name)
            .setMessage(
                "Guardar crea una versión nueva; la anterior " +
                    "queda en el historial.")
            .setView(scroll)
            .setPositiveButton("Guardar versión") { _, _ ->
                runAction("Guardando…") {
                    val out = repository.blockDPut(
                        mapOf("content" to editor.text.toString(),
                            "base_sha256" to baseSha),
                        "documents", doc.file.id, "content")
                    if (out["changed"] == true) {
                        "Guardado como versión " +
                            "${out["version_no"]}."
                    } else {
                        "Sin cambios."
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun bookmarkDocument(doc: DocumentCard) {
        askText("Página (0 = inicio)", "0") { pageText ->
            askText("Nota", "") { note ->
                runAction("Guardando marcador…") {
                    repository.blockDPost(
                        mapOf(
                            "page" to (pageText.toIntOrNull() ?: 0),
                            "note" to note),
                        "documents", doc.file.id, "bookmark")
                    "Marcador guardado."
                }
            }
        }
    }

    // -- mapa de nodos -------------------------------------------------------------
    private fun renderNodeMap(overview: Map<String, Any?>) =
        with(activity) {
            container.addView(label(
                "Mapa de nodos", 15f, bold = true, topMarginDp = 14))
            @Suppress("UNCHECKED_CAST")
            val map = (overview["node_map"] as? Map<String, Any?>)
                ?: emptyMap()
            container.addView(label(
                BlockDLogic.nodeSummary(map), 14f, topMarginDp = 4))
            container.addView(caption(BlockDLogic.replicasLabel(map)))
            for (node in BlockDLogic.nodes(map)) {
                container.addView(label(
                    "${if (node.online) "●" else "○"} ${node.name}" +
                        if (node.isSelf) " (este)" else "" +
                        " · ${node.healthLabel}",
                    14f, bold = true, topMarginDp = 8))
                val details = mutableListOf<String>()
                if (node.freeBytes != null &&
                    node.totalBytes != null
                ) {
                    details += "libres " +
                        formatBytes(node.freeBytes) + " de " +
                        formatBytes(node.totalBytes)
                }
                node.batteryPercent?.let {
                    details += "batería $it%"
                }
                node.temperatureC?.let {
                    details += "${it.toInt()} °C"
                }
                if (node.version.isNotEmpty()) {
                    details += "v${node.version}"
                }
                if (details.isNotEmpty()) {
                    container.addView(caption(
                        details.joinToString(" · ")))
                }
                node.usedRatio?.let { ratio ->
                    container.addView(ProgressBar(
                        activity, null,
                        android.R.attr.progressBarStyleHorizontal
                    ).apply {
                        max = 1000
                        progress = (ratio * 1000).toInt()
                        contentDescription =
                            "Espacio usado en ${node.name}"
                    })
                }
            }
            container.addView(caption(
                "Apagar un nodo no impide ver lo replicado. El " +
                    "clúster no sustituye la copia externa."))
        }

    // -- helpers ---------------------------------------------------------------------
    private fun thumbView(fileId: String, sizeDp: Int): ImageView =
        ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(sizeDp), activity.dp(sizeDp))
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Portada"
            tag = fileId
            loadThumbInto(this, fileId)
        }

    private fun coverView(fileId: String, sizeDp: Int): ImageView =
        ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(sizeDp), activity.dp(sizeDp))
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Carátula"
            tag = fileId
            loadCoverInto(this, fileId)
        }

    private fun loadCoverInto(view: ImageView?, fileId: String) {
        if (view == null) return
        thread {
            val bytes = runCatching {
                repository.musicCoverBytes(fileId)
            }.getOrNull()
            if (bytes != null) {
                if (MusicPlayback.queue.current?.file?.id == fileId) {
                    MusicPlayback.coverBytes = bytes
                }
                val bitmap = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size)
                activity.runOnUiThread {
                    if (view.tag == fileId && bitmap != null) {
                        view.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    /**
     * Cuadrícula de miniaturas sin nombres (recuerdos, álbumes
     * inteligentes y personas comparten esta vista): carga, vacío
     * y error con reintento dentro del propio diálogo; tocar una
     * miniatura abre el detalle con preview y metadatos, donde
     * también se excluye/quita la marca si aplica.
     */
    private fun showFileGridDialog(
        title: String,
        subtitle: String? = null,
        load: () -> List<DriveFile>,
        excludeLabel: String? = null,
        onExclude: ((DriveFile, (Boolean) -> Unit) -> Unit)? = null,
        extraActionLabel: String? = null,
        onExtraAction: (() -> Unit)? = null
    ) = with(activity) {
        var files: List<DriveFile> = emptyList()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        subtitle?.takeIf { it.isNotBlank() }?.let {
            content.addView(caption(it, topMarginDp = 0))
        }
        val progress = ProgressBar(activity).apply {
            isIndeterminate = true
        }
        content.addView(progress)
        val stateView = label("Cargando fotos…", 14f, topMarginDp = 6)
        content.addView(stateView)
        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(grid)
        lateinit var dialog: AlertDialog
        lateinit var loadFiles: () -> Unit
        val retryButton = secondaryButton("Reintentar") {
            loadFiles()
        }.apply { visibility = View.GONE }
        content.addView(retryButton)

        fun renderGrid() {
            grid.removeAllViews()
            val metrics = resources.displayMetrics
            val widthDp = (metrics.widthPixels / metrics.density)
                .toInt()
            val columns = MemoryGridLogic.columns(
                widthDp, resources.configuration.fontScale)
            val cell = MemoryGridLogic.cellDp(widthDp, columns)
            for (rowFiles in MemoryGridLogic.rows(files, columns)) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for (file in rowFiles) {
                    row.addView(gridCell(file, cell) {
                        showFileDetailDialog(
                            file, excludeLabel
                        ) { done ->
                            onExclude?.invoke(file) { ok ->
                                if (ok) {
                                    files = files - file
                                    renderGrid()
                                    if (files.isEmpty()) {
                                        stateView.text =
                                            "Todavía no hay " +
                                                "fotos aquí."
                                        stateView.visibility =
                                            View.VISIBLE
                                    }
                                }
                                done(ok)
                            } ?: done(false)
                        }
                    })
                }
                // Relleno para que la última fila no estire celdas.
                repeat(columns - rowFiles.size) {
                    row.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, dp(cell), 1f)
                    })
                }
                grid.addView(row)
            }
        }

        loadFiles = {
            progress.visibility = View.VISIBLE
            retryButton.visibility = View.GONE
            stateView.visibility = View.VISIBLE
            stateView.text = "Cargando fotos…"
            grid.removeAllViews()
            thread {
                val result = runCatching(load)
                activity.runOnUiThread {
                    if (!dialog.isShowing) {
                        return@runOnUiThread
                    }
                    progress.visibility = View.GONE
                    result.onSuccess { loaded ->
                        files = loaded
                        when (MemoryGridLogic.state(
                            loading = false, error = null,
                            fileCount = files.size
                        )) {
                            MemoryGridLogic.GridState.EMPTY ->
                                stateView.text =
                                    "Todavía no hay fotos aquí."
                            else -> {
                                stateView.visibility = View.GONE
                                renderGrid()
                            }
                        }
                    }.onFailure {
                        stateView.text =
                            "No se pudieron cargar las fotos: " +
                                (it.message ?: "error")
                        retryButton.visibility = View.VISIBLE
                    }
                }
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply {
                addView(content)
            })
            .setNegativeButton("Cerrar", null)
        if (extraActionLabel != null && onExtraAction != null) {
            builder.setNeutralButton(extraActionLabel, null)
        }
        dialog = builder.create()
        dialog.setOnShowListener {
            if (extraActionLabel != null && onExtraAction != null) {
                val button = dialog.getButton(
                    AlertDialog.BUTTON_NEUTRAL)
                button.setOnClickListener {
                    // Guardar sin cerrar la cuadrícula y sin
                    // duplicar al tocar dos veces.
                    button.isEnabled = false
                    onExtraAction()
                }
            }
            loadFiles()
        }
        dialog.showTranslated()
    }

    /** Celda de miniatura: imagen a sangre, sin nombre visible. */
    private fun gridCell(
        file: DriveFile, cellDp: Int, onClick: () -> Unit
    ): View = with(activity) {
        val cell = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, dp(cellDp), 1f
            ).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            isClickable = true
            isFocusable = true
            contentDescription = file.name
            setOnClickListener { onClick() }
        }
        cell.addView(ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
            tag = file.id
            loadThumbInto(this, file.id)
        })
        if (!file.isImage) {
            cell.addView(caption(file.typeLabel, topMarginDp = 0)
                .apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.START
                    ).apply {
                        setMargins(dp(6), 0, 0, dp(4))
                    }
                })
        }
        cell
    }

    private fun loadThumbInto(view: ImageView, fileId: String) {
        thread {
            val bitmap = runCatching {
                val bytes = repository.familyThumbnailBytes(fileId)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bitmap != null) {
                activity.runOnUiThread {
                    if (view.tag == fileId) {
                        view.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    /**
     * Detalle desde la cuadrícula: preview con su proporción y
     * metadatos; excluir/quitar marca vive aquí, no en la celda.
     */
    private fun showFileDetailDialog(
        file: DriveFile,
        excludeLabel: String?,
        onExclude: ((Boolean) -> Unit) -> Unit
    ) = with(activity) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val preview = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(280))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Vista previa de ${file.name}"
            tag = file.id
        }
        content.addView(preview)
        val previewState = caption("Cargando vista previa…")
        content.addView(previewState)
        content.addView(label(
            file.name, 15f, bold = true, topMarginDp = 8))
        for ((name, value) in MemoryGridLogic.metadataLines(
            file, { formatDate(it) }, { formatBytes(it) }
        )) {
            content.addView(caption("$name: $value"))
        }
        thread {
            val bitmap = runCatching {
                val bytes = runCatching {
                    repository.imageBytes(
                        file, DriveClient.ImageKind.PREVIEW)
                }.getOrElse {
                    repository.familyThumbnailBytes(file.id)
                }
                decodeSampled(bytes, maxSide = 1080)
            }.getOrNull()
            activity.runOnUiThread {
                if (preview.tag != file.id) {
                    return@runOnUiThread
                }
                if (bitmap != null) {
                    preview.setImageBitmap(bitmap)
                    previewState.visibility = View.GONE
                } else {
                    previewState.text =
                        "Sin vista previa para este archivo."
                }
            }
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(file.typeLabel)
            .setView(ScrollView(activity).apply {
                addView(content)
            })
            .setNegativeButton("Cerrar", null)
        lateinit var dialog: AlertDialog
        if (excludeLabel != null) {
            builder.setPositiveButton(excludeLabel, null)
        }
        dialog = builder.create()
        dialog.setOnShowListener {
            if (excludeLabel != null) {
                val button = dialog.getButton(
                    AlertDialog.BUTTON_POSITIVE)
                button.setOnClickListener {
                    button.isEnabled = false
                    onExclude { ok ->
                        if (ok) {
                            dialog.dismiss()
                        } else {
                            button.isEnabled = true
                        }
                    }
                }
            }
        }
        dialog.showTranslated()
    }

    /** Decodifica acotando el lado mayor: un archivo malo no cierra. */
    private fun decodeSampled(
        bytes: ByteArray, maxSide: Int
    ): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }
        var sample = 1
        while (bounds.outWidth / sample > maxSide ||
            bounds.outHeight / sample > maxSide
        ) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun askText(
        title: String, initial: String, onOk: (String) -> Unit
    ) {
        val field = EditText(activity).apply {
            setText(initial)
            setSelection(text.length)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(field)
            .setPositiveButton("Guardar") { _, _ ->
                val value = field.text.toString().trim()
                if (value.isNotEmpty()) onOk(value)
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun confirm(
        title: String, message: String, onOk: () -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Sí") { _, _ -> onOk() }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }
}

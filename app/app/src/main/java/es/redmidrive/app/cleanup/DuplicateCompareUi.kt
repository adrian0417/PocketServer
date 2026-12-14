package es.redmidrive.app.cleanup

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import es.redmidrive.app.CrashLog
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.Responsive
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.noticeCard
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.UiKit.NoticeKind
import es.redmidrive.app.UiLogic
import es.redmidrive.app.gallery.ImageLoader
import es.redmidrive.app.responsiveWindow
import kotlin.concurrent.thread

/**
 * Comparación visual de un grupo duplicado exacto (v1.23.0).
 *
 * Pantalla completa alojada por GalleryScreen en su contenedor de
 * detalle (mismo patrón que el detalle de archivo): preview grande
 * de cada copia, lado a lado en ancho, apilada en vertical/estrecho
 * y carrusel con referencia elegida si hay >2. Los álbumes no viajan
 * en /api/cleanup: se cargan del detalle de cada copia al abrir
 * (sin cambio de servidor) y hasta que llegan la acción a papelera
 * queda deshabilitada, para que la recomendación ya los tenga en
 * cuenta. Colores solo de tokens Aurora (claro/oscuro y paletas).
 *
 * La única salida destructiva es «Mover repetidas a papelera» tras
 * esta comparación y una confirmación exacta: papelera lógica
 * recuperable vía cleanupAction(trash_duplicates), nunca purga.
 */
class DuplicateCompareScreen(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val imageLoader: ImageLoader,
    private val group: DuplicateGroup,
    private val onBack: () -> Unit,
    private val onTrashed: () -> Unit,
    private val toast: (String) -> Unit,
    /** true = similares perceptuales (contenidos distintos). */
    private val similar: Boolean = false,
    private val similarMaxDistance: Long = 0
) {
    private var copies: List<CompareCopy> =
        group.files.map { CompareCopy(it) }
    private var recommendation: KeepRecommendation? =
        DuplicateCompareLogic.recommend(copies)
    private var selection: DuplicateSelection = DuplicateSelection(
        copies,
        setOfNotNull(
            recommendation?.fileId ?: group.keeperFileId))
    private var referenceId: String? =
        recommendation?.fileId ?: group.keeperFileId
    private var loadingDetails = true
    private var detailsFailed = false
    private var selectionTouched = false
    private var busy = false
    private var started = false

    /** Arranca la carga de álbumes una sola vez (single-flight). */
    fun start(rebuild: () -> Unit) {
        if (started) return
        started = true
        thread {
            var failed = false
            val enriched = copies.map { copy ->
                val fresh = runCatching {
                    repository.file(copy.file.id)
                }.getOrNull()
                if (fresh == null) {
                    failed = true
                    copy
                } else {
                    CompareCopy(fresh, albumsKnown = true)
                }
            }
            activity.runOnUiThread {
                copies = enriched
                detailsFailed = failed
                loadingDetails = false
                recommendation =
                    DuplicateCompareLogic.recommend(copies)
                if (!selectionTouched) {
                    // La recomendación con álbumes manda si Adrian
                    // aún no tocó la selección.
                    selection = DuplicateSelection(
                        copies,
                        setOfNotNull(recommendation?.fileId))
                    referenceId = recommendation?.fileId
                }
                rebuild()
            }
        }
    }

    fun build(rebuild: () -> Unit): View {
        val window = activity.responsiveWindow()
        val pad = activity.dp(Responsive.screenPaddingDp(window))
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, activity.dp(8), pad, activity.dp(24))
        }
        content.addView(activity.secondaryButton(
            "Volver a Limpieza", R.drawable.ic_back) { onBack() })
        content.addView(activity.label(
            if (similar) "Comparar similares" else "Comparar duplicados",
            22f, bold = true, topMarginDp = 14))
        content.addView(activity.caption(
            if (similar) {
                "${copies.size} fotos parecidas (ráfaga o casi-" +
                    "duplicadas, distancia perceptual máxima " +
                    "$similarMaxDistance/64). NO son el mismo " +
                    "archivo: cada una es un contenido distinto. " +
                    "Compara y elige cuál conservar (se recomienda " +
                    "la de mayor resolución); el resto solo irá a " +
                    "la papelera lógica si confirmas."
            } else {
                "${copies.size} copias con el mismo contenido exacto " +
                    "(SHA-256 ${es.redmidrive.app.DetailLogic
                        .shortHash(group.sha256)} · " +
                    "${formatBytes(group.size)} cada una). Son el " +
                    "mismo archivo byte a byte, no fotos parecidas. " +
                    "Compara cada copia y elige cuál o cuáles " +
                    "conservar; nada se mueve sin tu confirmación."
            },
            topMarginDp = 2))

        if (loadingDetails) {
            content.addView(activity.noticeCard(
                NoticeKind.INFO,
                "Cargando álbumes de cada copia para recomendar " +
                    "cuál conservar…"))
        } else if (detailsFailed) {
            content.addView(activity.noticeCard(
                NoticeKind.WARNING,
                "No se pudieron cargar los álbumes de alguna " +
                    "copia: la recomendación puede estar " +
                    "incompleta. Revisa cada tarjeta antes de " +
                    "mover nada."))
        }
        recommendation?.let { rec ->
            content.addView(activity.noticeCard(
                NoticeKind.SUCCESS, rec.explanation))
        }

        val layout = DuplicateCompareLogic.layout(window, copies.size)
        val ordered = DuplicateCompareLogic.ordered(copies, referenceId)
        when (layout) {
            CompareLayout.SIDE_BY_SIDE -> {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                ordered.forEachIndexed { index, copy ->
                    val card = copyCard(copy, window, layout, rebuild)
                    card.layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        topMargin = activity.dp(12)
                        if (index > 0) marginStart = activity.dp(12)
                    }
                    row.addView(card)
                }
                content.addView(row)
            }
            CompareLayout.CAROUSEL -> {
                content.addView(activity.caption(
                    "Carrusel comparativo: la referencia va " +
                        "primero; desliza para ver el resto y " +
                        "puedes cambiar la referencia en cada " +
                        "tarjeta.", topMarginDp = 10))
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                ordered.forEachIndexed { index, copy ->
                    val card = copyCard(copy, window, layout, rebuild)
                    card.layoutParams = LinearLayout.LayoutParams(
                        activity.dp(
                            DuplicateCompareLogic
                                .carouselCardWidthDp(window)),
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = activity.dp(12)
                        if (index > 0) marginStart = activity.dp(12)
                    }
                    row.addView(card)
                }
                content.addView(HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = true
                    addView(row)
                })
            }
            CompareLayout.STACKED -> {
                for (copy in ordered) {
                    content.addView(
                        copyCard(copy, window, layout, rebuild))
                }
            }
        }

        content.addView(summaryCard(rebuild))
        return content
    }

    private fun copyCard(
        copy: CompareCopy,
        window: Responsive.Window,
        layout: CompareLayout,
        rebuild: () -> Unit
    ): LinearLayout {
        val file = copy.file
        val kept = selection.isKept(file.id)
        val theme = activity.theme()
        val card = activity.card(topMarginDp = 12)
        // Borde de estado: conservada = primario, repetida = peligro.
        card.background = activity.rounded(
            theme.surface, 20,
            if (kept) theme.primaryText else theme.danger)

        val badges = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        badges.addView(badge(
            if (kept) "Conservar" else "A papelera",
            if (kept) theme.successContainer
            else theme.dangerContainer,
            if (kept) theme.success else theme.danger))
        if (file.id == recommendation?.fileId) {
            badges.addView(badge(
                "Recomendada", theme.primaryContainer,
                theme.onPrimaryContainer))
        }
        if (file.id == referenceId && copies.size > 2) {
            badges.addView(badge(
                "Referencia", theme.primaryContainer,
                theme.onPrimaryContainer))
        }
        if (file.favorite) {
            badges.addView(badge(
                "Favorito ★", theme.warningContainer,
                theme.warning))
        }
        card.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(badges)
        })

        card.addView(preview(file, window, layout))
        card.addView(activity.label(
            file.name, 16f, bold = true, topMarginDp = 10).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val meta = DuplicateCompareLogic.metadataLines(
            copy, ::formatBytes, ::formatDate)
            .joinToString("\n") { "${it.first}: ${it.second}" }
        card.addView(activity.label(meta, 14f, topMarginDp = 6))

        card.addView(
            if (kept) {
                activity.secondaryButton(
                    "No conservar esta copia") {
                    toggle(file.id, rebuild)
                }
            } else {
                activity.primaryButton("Conservar esta copia") {
                    toggle(file.id, rebuild)
                }
            }.apply {
                contentDescription =
                    if (kept) {
                        "No conservar ${file.name}: pasaría a " +
                            "la papelera si confirmas"
                    } else {
                        "Conservar ${file.name}"
                    }
            })
        if (copies.size > 2 && file.id != referenceId) {
            card.addView(activity.secondaryButton(
                "Usar como referencia") {
                referenceId = file.id
                rebuild()
            }.apply {
                contentDescription =
                    "Usar ${file.name} como referencia de la " +
                        "comparación"
            })
        }
        return card
    }

    private fun badge(text: String, fill: Int, ink: Int): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ink)
            background = activity.rounded(fill, 999)
            setPadding(
                activity.dp(10), activity.dp(4),
                activity.dp(10), activity.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = activity.dp(6) }
            contentDescription = text
        }

    private fun preview(
        file: DriveFile,
        window: Responsive.Window,
        layout: CompareLayout
    ): ImageView {
        val theme = activity.theme()
        val image = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.dp(
                    DuplicateCompareLogic.previewHeightDp(
                        window, layout))
            ).apply { topMargin = activity.dp(10) }
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = activity.rounded(
                theme.surfaceVariant, 16, theme.outline)
            contentDescription =
                "Vista previa de ${file.name} " +
                    "(${file.typeLabel}, ${formatBytes(file.size)})"
        }
        val placeholder = when {
            file.isVideo -> android.R.drawable.ic_media_play
            file.isAudio ->
                android.R.drawable.ic_lock_silent_mode_off
            file.isPdf -> android.R.drawable.ic_menu_agenda
            else -> android.R.drawable.ic_menu_save
        }
        when {
            !file.trashed && (file.isImage || file.hasPreview) ->
                imageLoader.load(
                    image, file, DriveClient.ImageKind.PREVIEW,
                    placeholderRes = placeholder)
            !file.trashed && file.hasThumbnail ->
                imageLoader.load(
                    image, file, DriveClient.ImageKind.THUMBNAIL,
                    placeholderRes = placeholder)
            else -> {
                image.setImageResource(placeholder)
                image.imageTintList =
                    android.content.res.ColorStateList.valueOf(
                        theme.muted)
            }
        }
        return image
    }

    private fun toggle(fileId: String, rebuild: () -> Unit) {
        val error = selection.toggleKeep(fileId)
        if (error != null) {
            toast(error)
            return
        }
        selectionTouched = true
        rebuild()
    }

    private fun summaryCard(rebuild: () -> Unit): LinearLayout {
        val card = activity.card(topMarginDp = 16)
        card.addView(activity.label(
            "Resumen", 16f, bold = true, topMarginDp = 0))
        card.addView(activity.label(
            "Conservar: ${selection.keepIds.size} · " +
                "A papelera: ${selection.trashIds.size} " +
                "(${formatBytes(selection.trashBytes)} lógicos)\n" +
                if (similar) {
                    "Son contenidos distintos: al purgar la " +
                        "papelera sí se liberaría su espacio. " +
                        "Hasta entonces es papelera lógica " +
                        "recuperable."
                } else {
                    "Espacio físico liberable ahora: 0 bytes " +
                        "(mismo objeto compartido por SHA-256; " +
                        "purgar la papelera seguirá liberando 0 " +
                        "mientras quede una copia viva)."
                },
            14f, topMarginDp = 6))
        val resetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        resetRow.addView(activity.secondaryButton(
            "Solo la recomendada") {
            recommendation?.let {
                selection.keepOnly(it.fileId)
                selectionTouched = true
                rebuild()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                topMargin = activity.dp(10)
                marginEnd = activity.dp(6)
            }
        })
        resetRow.addView(activity.secondaryButton(
            "Conservar todas") {
            selection.keepAll()
            selectionTouched = true
            rebuild()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { topMargin = activity.dp(10) }
        })
        card.addView(resetRow)

        val error = selection.validationError()
        val action = activity.dangerButton(
            "Mover repetidas a papelera…") {
            confirmTrash(rebuild)
        }
        action.isEnabled = !busy && !loadingDetails && error == null
        action.contentDescription =
            "Mover ${selection.trashIds.size} copia(s) repetida(s) " +
                "a la papelera lógica, con confirmación exacta"
        card.addView(action)
        val hint = when {
            busy -> "Moviendo a la papelera…"
            loadingDetails ->
                "Espera a que carguen los álbumes para decidir " +
                    "con la recomendación completa."
            error != null -> error
            else ->
                "Papelera lógica recuperable, con confirmación " +
                    "exacta de número y tamaño. Nunca purga."
        }
        card.addView(activity.caption(hint, topMarginDp = 6))
        return card
    }

    private fun confirmTrash(rebuild: () -> Unit) {
        if (busy || loadingDetails) return
        val error = selection.validationError()
        if (error != null) {
            toast(error)
            return
        }
        val ids = selection.trashIds
        AlertDialog.Builder(activity)
            .setTitle(
                "Mover ${ids.size} repetida(s) a la papelera")
            .setMessage(
                DuplicateCompareLogic.confirmationText(
                    copies, selection, ::formatBytes))
            .setPositiveButton("Mover a papelera") { _, _ ->
                busy = true
                rebuild()
                thread {
                    try {
                        val result = if (similar) {
                            repository.cleanupAction(
                                "trash_similar", ids,
                                keepFileId = selection.keepIds
                                    .firstOrNull())
                        } else {
                            repository.cleanupAction(
                                "trash_duplicates", ids)
                        }
                        activity.runOnUiThread {
                            busy = false
                            toast(
                                (if (similar) {
                                    "Similares a la papelera: "
                                } else {
                                    "Repetidas a la papelera: "
                                }) + "${result.affected}. Puedes " +
                                    "restaurarlas desde Papelera.")
                            onTrashed()
                        }
                    } catch (e: Throwable) {
                        CrashLog.record(
                            activity, "comparar duplicados", e)
                        activity.runOnUiThread {
                            busy = false
                            toast(UiLogic.friendlyError(e.message))
                            rebuild()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }
}

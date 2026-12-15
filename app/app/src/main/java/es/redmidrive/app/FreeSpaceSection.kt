package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.input
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.noticeCard
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.progressBar
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.segmentedOption
import es.redmidrive.app.UiKit.switchRow
import es.redmidrive.app.UiKit.theme
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import es.redmidrive.app.settings.Settings

/**
 * Sección «Liberar espacio» (Sincronización, v1.15.0).
 *
 * Flujo completo y siempre manual:
 * 1. Escaneo con progreso/cancelación: hashes vivos dNestStore por el
 *    descubrimiento/identidad ya existentes + MediaStore según permisos
 *    y filtros de subida actuales, sin cambiar ningún ajuste. El
 *    SHA-256 se reutiliza de la caché local (tipo+id+tamaño+mtime) o se
 *    calcula en streaming solo si el tamaño puede coincidir con un
 *    objeto verificado del servidor.
 * 2. Previsualización exacta con desgloses y selección por grupos o
 *    archivos; favoritos y últimos 30 días protegidos por defecto.
 * 3. Revalidación completa (id/tamaño/mtime, SHA recalculado y vivo+
 *    verificado en el servidor) y confirmación reforzada con el resumen
 *    exacto; si algo cambió, se excluye y se vuelve a confirmar.
 * 4. Solo `MediaStore.createTrashRequest` (o, si Adrian lo elige o la
 *    papelera no se puede crear, `createDeleteRequest`), ambos API 30+
 *    con diálogo del sistema: nunca borrado silencioso. En Android 10
 *    (API 29) solo hay escaneo/previsualización.
 * 5. Verificación de existencia archivo a archivo tras el diálogo
 *    (también con cancelación o fallos parciales), marca DONE/liberado
 *    para no resubir si se restaura de la papelera, e informe con el
 *    aviso de que la papelera puede no liberar hasta vaciar/expirar.
 */
class FreeSpaceSection(
    private val activity: Activity,
    private val settings: Settings,
    private val repository: GalleryRepository,
    private val hasPhotoPermission: () -> Boolean,
    private val requestMediaPermission: () -> Unit,
    /** Motivo para no empezar ahora (sync/reconciliación en marcha). */
    private val blocker: () -> String?,
    private val toast: (String) -> Unit
) {
    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressDetail: TextView
    private lateinit var scanButton: Button
    private lateinit var cancelButton: Button
    private lateinit var dynamic: LinearLayout

    private var candidates: List<FreeSpaceCandidate> = emptyList()
    private var selected: Set<String> = emptySet()
    private var protections = FreeSpaceProtections()
    private var method = FreeSpaceMethod.TRASH
    private var scanInfo: String = ""
    private var groupLimit = MAX_GROUP_ROWS
    private var pendingInMemory: FreeSpacePending? = null

    private val cancelFlag = AtomicBoolean(false)
    @Volatile private var busyInternal = false

    /** Escaneo/revalidación/verificación en marcha (bloquea sync manual). */
    val busy: Boolean get() = busyInternal

    private var lastProgressUiMs = 0L

    fun build(parent: LinearLayout) {
        with(activity) {
            parent.addView(sectionTitle("Liberar espacio en este teléfono"))
            val card = card()
            card.addView(label(
                "Busca originales de este teléfono cuyo contenido exacto " +
                    "(SHA-256 y tamaño) ya está vivo y verificado en el " +
                    "NestStore, y te deja sacarlos de este teléfono con el " +
                    "diálogo " +
                    "del sistema. El escaneo es manual, respeta tus " +
                    "permisos y filtros de subida actuales y no cambia " +
                    "ningún ajuste ni activa el histórico.",
                14f, topMarginDp = 0
            ))
            card.addView(noticeCard(
                UiKit.NoticeKind.WARNING,
                "Verificado en el servidor no es un backup externo. Si un " +
                    "archivo no tiene copia externa confirmada, tras " +
                    "liberarlo quedará una sola copia: la de NestStore. " +
                    "La previsualización y la confirmación lo señalan " +
                    "con recuento y tamaño exactos."
            ))
            if (Build.VERSION.SDK_INT < 30) {
                card.addView(noticeCard(
                    UiKit.NoticeKind.INFO,
                    "Este Android (API ${Build.VERSION.SDK_INT}) no ofrece " +
                        "el diálogo seguro de papelera/borrado de " +
                        "MediaStore (llegó en Android 11): aquí solo " +
                        "puedes escanear y previsualizar, sin borrar."
                ))
            }
            statusView = label(
                settings.lastFreeSpaceSummary.ifEmpty {
                    "Todavía no se ha escaneado en busca de espacio liberable."
                },
                14f, topMarginDp = 10
            )
            card.addView(statusView)
            progressBar = progressBar().apply {
                contentDescription = UiKit.tr(
                    "Progreso de liberación de espacio")
                visibility = View.GONE
            }
            card.addView(progressBar)
            progressDetail = caption("").apply { visibility = View.GONE }
            card.addView(progressDetail)
            scanButton = primaryButton(
                "Escanear espacio liberable", R.drawable.ic_search
            ) { startScan() }
            card.addView(scanButton)
            cancelButton = secondaryButton("Cancelar") {
                cancelFlag.set(true)
                progressDetail.text = "Cancelando…"
            }.apply { visibility = View.GONE }
            card.addView(cancelButton)
            dynamic = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            card.addView(dynamic)
            parent.addView(card)
        }
        renderDynamic()
    }

    // ---- Escaneo ----

    private fun startScan() {
        if (busyInternal) {
            toast("Ya hay una operación de liberación en marcha.")
            return
        }
        blocker()?.let {
            toast(it)
            return
        }
        if (pendingStored() != null) {
            toast(
                "Hay una liberación anterior sin comprobar: verifícala " +
                    "antes de escanear de nuevo."
            )
            renderDynamic()
            return
        }
        if (!settings.hasNormalCredential()) {
            toast(
                "Primero empareja este teléfono con el servidor " +
                    "(Ajustes → Seguridad)."
            )
            return
        }
        if (!hasPhotoPermission()) {
            requestMediaPermission()
            toast(
                "Concede el permiso de fotos y vuelve a pulsar " +
                    "«Escanear espacio liberable»."
            )
            return
        }
        busyInternal = true
        cancelFlag.set(false)
        setBusyUi(cancellable = true)
        statusView.text = "Escaneando…"
        renderDynamic()
        thread {
            val result = try {
                FreeSpaceScanner(activity).scan(
                    settings = settings,
                    repository = repository,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { done, total, detail ->
                        uiProgress(done, total, detail)
                    }
                )
            } catch (e: CancellationException) {
                null
            } catch (t: Throwable) {
                CrashLog.record(activity, "escaneo liberar espacio", t)
                ui {
                    busyInternal = false
                    setBusyUi(cancellable = false)
                    statusView.text = scanErrorText(t)
                    renderDynamic()
                }
                return@thread
            }
            ui {
                busyInternal = false
                setBusyUi(cancellable = false)
                if (result == null) {
                    statusView.text =
                        "Escaneo cancelado. No se ha borrado nada."
                } else {
                    candidates = result.candidates
                    protections = FreeSpaceProtections()
                    method = FreeSpaceMethod.TRASH
                    groupLimit = MAX_GROUP_ROWS
                    selected = FreeSpaceLogic.defaultSelection(
                        candidates, protections, nowSec()
                    )
                    scanInfo = result.infoText()
                    statusView.text = scanInfo
                }
                renderDynamic()
            }
        }
    }

    private fun scanErrorText(error: Throwable): String {
        val message = error.message.orEmpty()
        return if (error is DriveException && error.httpCode == 404) {
            "El servidor NestStore aún no ofrece " +
                "/api/files/live-hashes (404): actualiza el servidor " +
                "para poder liberar espacio con seguridad. No se ha " +
                "borrado nada."
        } else {
            "No se pudo escanear: ${UiLogic.friendlyError(message)} " +
                "No se ha borrado nada."
        }
    }

    // ---- Render dinámico: protecciones, desglose, grupos, selección ----

    private fun renderDynamic() {
        if (!::dynamic.isInitialized) return
        with(activity) {
            dynamic.removeAllViews()
            renderPendingNotice()
            if (candidates.isEmpty()) return
            val now = nowSec()
            val total = FreeSpaceLogic.summarize(candidates, now)
            dynamic.addView(label(
                "Liberables verificados en el servidor: ${total.count} " +
                    "archivo(s) · ${formatBytes(total.bytes)}",
                15f, bold = true, topMarginDp = 14
            ))
            dynamic.addView(caption(breakdownText(total)))
            if (total.withoutBackupCount > 0) {
                dynamic.addView(noticeCard(
                    UiKit.NoticeKind.WARNING,
                    "Sin copia externa confirmada: " +
                        "${total.withoutBackupCount} archivo(s) · " +
                        "${formatBytes(total.withoutBackupBytes)}. " +
                        "Liberarlos dejaría una sola copia, la de NestStore."
                ))
            }

            // Protecciones (ON por defecto; desactivar no selecciona).
            val favSwitch = Switch(this).apply {
                isChecked = protections.keepFavorites
                isEnabled = !busyInternal
                setOnCheckedChangeListener { _, checked ->
                    protections = protections.copy(keepFavorites = checked)
                    selected = FreeSpaceLogic.applyProtections(
                        selected, candidates, protections, nowSec()
                    )
                    renderDynamic()
                }
            }
            dynamic.addView(switchRow(
                "Conservar favoritos",
                "Los favoritos de NestStore quedan fuera de la selección " +
                    "mientras esté activado (${total.favoriteCount} · " +
                    "${formatBytes(total.favoriteBytes)}). Desactivarlo " +
                    "no los selecciona: tendrás que marcarlos tú.",
                favSwitch
            ))
            val recentSwitch = Switch(this).apply {
                isChecked = protections.keepRecent30Days
                isEnabled = !busyInternal
                setOnCheckedChangeListener { _, checked ->
                    protections = protections.copy(
                        keepRecent30Days = checked
                    )
                    selected = FreeSpaceLogic.applyProtections(
                        selected, candidates, protections, nowSec()
                    )
                    renderDynamic()
                }
            }
            dynamic.addView(switchRow(
                "Conservar últimos ${FreeSpaceLogic.RECENT_DAYS} días",
                "Lo reciente queda fuera mientras esté activado " +
                    "(${total.recentCount} · " +
                    "${formatBytes(total.recentBytes)}). Desactivarlo " +
                    "no lo selecciona automáticamente.",
                recentSwitch
            ))

            val selectRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val selectAll = rowButton("Todo lo no protegido") {
                selected = FreeSpaceLogic.defaultSelection(
                    candidates, protections, nowSec()
                )
                renderDynamic()
            }.apply { isEnabled = !busyInternal }
            val selectNone = rowButton("Quitar selección") {
                selected = emptySet()
                renderDynamic()
            }.apply { isEnabled = !busyInternal }
            selectRow.addView(selectAll)
            selectRow.addView(selectNone)
            dynamic.addView(selectRow)

            // Grupos por carpeta (desglose + selección de golpe).
            val groups = FreeSpaceLogic.groups(candidates)
            dynamic.addView(label(
                "Por carpeta local", 15f, bold = true, topMarginDp = 14
            ))
            groups.take(groupLimit).forEach { group ->
                dynamic.addView(groupRow(group, now))
            }
            if (groups.size > groupLimit) {
                val hidden = groups.drop(groupLimit)
                dynamic.addView(caption(
                    "Y ${hidden.size} carpeta(s) más (" +
                        "${hidden.sumOf { it.count }} archivo(s) · " +
                        "${formatBytes(hidden.sumOf { it.bytes })}), " +
                        "incluidas en «Todo lo no protegido»."
                ))
                dynamic.addView(secondaryButton("Mostrar más carpetas") {
                    groupLimit += MAX_GROUP_ROWS
                    renderDynamic()
                })
            }

            renderSelectionAndMethod(now)
        }
    }

    private fun breakdownText(summary: FreeSpaceSummary): String =
        buildString {
            append("Por tipo: ")
            append(summary.byType.joinToString(", ") {
                "${it.label} ${it.count} (${formatBytes(it.bytes)})"
            })
            append("\nPor fecha: ")
            append(summary.byAge.joinToString(", ") {
                "${it.label} ${it.count} (${formatBytes(it.bytes)})"
            })
            if (summary.oldestSec != null && summary.newestSec != null) {
                append(
                    "\nFechas: ${formatDate(summary.oldestSec)} – " +
                        formatDate(summary.newestSec)
                )
            }
            append(
                "\nFavoritos: ${summary.favoriteCount} · " +
                    "${formatBytes(summary.favoriteBytes)} · " +
                    "Recientes: ${summary.recentCount} · " +
                    "${formatBytes(summary.recentBytes)}"
            )
            append(
                "\nCon copia externa confirmada: " +
                    "${summary.withBackupCount} · " +
                    "${formatBytes(summary.withBackupBytes)} · " +
                    "Sin ella: ${summary.withoutBackupCount} · " +
                    formatBytes(summary.withoutBackupBytes)
            )
        }

    private fun groupRow(
        group: FreeSpaceGroup,
        now: Long
    ): LinearLayout = with(activity) {
        val selectable = group.candidates.filterNot {
            FreeSpaceLogic.isProtected(it, protections, now)
        }
        val selectedInGroup = group.candidates.count { it.key in selected }
        val protectedCount = group.count - selectable.size
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(UiKit.Tokens.MIN_TOUCH)
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val check = CheckBox(this).apply {
            isChecked = selectable.isNotEmpty() &&
                selectable.all { it.key in selected }
            isEnabled = !busyInternal && selectable.isNotEmpty()
            buttonTintList = ColorStateList.valueOf(theme().primaryText)
            contentDescription = UiKit.tr(
                "Seleccionar carpeta ${group.folderLabel}")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnCheckedChangeListener { _, checked ->
                selected = FreeSpaceLogic.toggleGroup(
                    selected, group.candidates, protections, nowSec(),
                    select = checked
                )
                renderDynamic()
            }
        }
        row.addView(check)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        texts.addView(label(
            group.folderLabel, 14f, bold = true, topMarginDp = 0
        ).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(caption(
            "${group.count} archivo(s) · ${formatBytes(group.bytes)}" +
                " · seleccionados $selectedInGroup" +
                if (protectedCount > 0) {
                    " · $protectedCount protegido(s)"
                } else {
                    ""
                },
            topMarginDp = 0
        ))
        row.addView(texts)
        val filesButton = secondaryButton("Archivos…") {
            showGroupFiles(group)
        }.apply {
            isEnabled = !busyInternal
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        row.addView(filesButton)
        row
    }

    /** Archivos de un grupo (los mayores primero, con tope de filas). */
    private fun showGroupFiles(group: FreeSpaceGroup) = with(activity) {
        val now = nowSec()
        val shown = group.candidates.take(MAX_FILE_ROWS)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        if (group.count > shown.size) {
            container.addView(caption(
                "Se muestran los ${shown.size} mayores de ${group.count}; " +
                    "para el resto usa la selección por carpeta."
            ))
        }
        shown.forEach { candidate ->
            val protected = FreeSpaceLogic.isProtected(
                candidate, protections, now
            )
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(UiKit.Tokens.MIN_TOUCH)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val check = CheckBox(activity).apply {
                isChecked = candidate.key in selected
                isEnabled = !protected && !busyInternal
                buttonTintList =
                    ColorStateList.valueOf(theme().primaryText)
                contentDescription = UiKit.tr(
                    "Seleccionar ${candidate.local.name}")
                setOnCheckedChangeListener { _, checked ->
                    selected = FreeSpaceLogic.toggleCandidate(
                        selected, candidate, protections, nowSec(), checked
                    )
                }
            }
            row.addView(check)
            val badges = buildList {
                if (candidate.favorite) add("★ favorito")
                if (FreeSpaceLogic.isRecent(candidate, now)) {
                    add("reciente")
                }
                if (protected) add("protegido")
                add(
                    if (candidate.backupConfirmed) {
                        "backup externo confirmado"
                    } else {
                        "sin backup externo"
                    }
                )
            }.joinToString(" · ")
            val date = candidate.local.effectiveDateSec
                .takeIf { it > 0 }?.let { formatDate(it) } ?: "sin fecha"
            row.addView(label(
                "${candidate.local.name}\n" +
                    "${formatBytes(candidate.size)} · $date · $badges",
                13f, topMarginDp = 0
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            container.addView(row)
        }
        AlertDialog.Builder(activity)
            .setTitle(group.folderLabel)
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton("Hecho") { _, _ -> renderDynamic() }
            .setOnDismissListener { renderDynamic() }
            .showTranslated()
    }

    private fun renderSelectionAndMethod(now: Long) {
        with(activity) {
            val chosen = candidates.filter { it.key in selected }
            val summary = FreeSpaceLogic.summarize(chosen, now)
            dynamic.addView(label(
                "Selección: ${summary.count} archivo(s) · " +
                    formatBytes(summary.bytes),
                15f, bold = true, topMarginDp = 16
            ))
            if (summary.count > 0) {
                dynamic.addView(caption(breakdownText(summary)))
                if (summary.withoutBackupCount > 0) {
                    dynamic.addView(noticeCard(
                        UiKit.NoticeKind.WARNING,
                        "⚠ ${summary.withoutBackupCount} de la selección " +
                            "(${formatBytes(summary.withoutBackupBytes)}) " +
                            "no tienen copia externa confirmada: tras " +
                            "liberar quedará una sola copia, la de NestStore."
                    ))
                }
            }

            dynamic.addView(label(
                "Cómo salen del teléfono", 15f, bold = true,
                topMarginDp = 14
            ))
            val methodRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            for (option in FreeSpaceMethod.values()) {
                val text = when (option) {
                    FreeSpaceMethod.TRASH -> "Papelera (recomendado)"
                    FreeSpaceMethod.DELETE -> "Definitivo"
                }
                val button = segmentedOption(text, option == method) {
                    method = option
                    renderDynamic()
                }.apply {
                    isEnabled = !busyInternal &&
                        Build.VERSION.SDK_INT >= 30
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        topMargin = dp(8)
                        if (option == FreeSpaceMethod.TRASH) {
                            marginEnd = dp(8)
                        }
                    }
                }
                methodRow.addView(button)
            }
            dynamic.addView(methodRow)
            dynamic.addView(caption(
                when (method) {
                    FreeSpaceMethod.TRASH ->
                        "Android pedirá confirmación y los moverá a su " +
                            "papelera: podrás restaurarlos unos 30 días, " +
                            "pero el espacio puede no liberarse hasta " +
                            "vaciarla o que expire."
                    FreeSpaceMethod.DELETE ->
                        "Android pedirá confirmación y los borrará " +
                            "definitivamente de este teléfono. Úsalo si " +
                            "la papelera no acepta algún archivo."
                }
            ))
            val freeButton = dangerButton(
                "Revisar y liberar ${summary.count} archivo(s)…"
            ) { startRevalidation(chosen) }.apply {
                isEnabled = !busyInternal && summary.count > 0 &&
                    Build.VERSION.SDK_INT >= 30
            }
            dynamic.addView(freeButton)
            dynamic.addView(caption(
                "Antes de pedir nada a Android se revalida cada archivo " +
                    "(id, tamaño, fecha, SHA-256 recalculado y vivo + " +
                    "verificado en el servidor) y se te pide una " +
                    "confirmación reforzada con el resumen exacto."
            ))
        }
    }

    // ---- Revalidación + confirmación reforzada ----

    private fun startRevalidation(chosen: List<FreeSpaceCandidate>) {
        if (busyInternal || chosen.isEmpty()) return
        if (Build.VERSION.SDK_INT < 30) {
            toast(
                "Android 10 no ofrece el diálogo seguro de MediaStore; " +
                    "no se ha borrado nada."
            )
            return
        }
        blocker()?.let {
            toast(it)
            return
        }
        busyInternal = true
        cancelFlag.set(false)
        setBusyUi(cancellable = true)
        statusView.text =
            "Revalidando ${chosen.size} archivo(s) antes de pedir el " +
                "borrado a Android…"
        renderDynamic()
        thread {
            val revalidation = try {
                FreeSpaceScanner(activity).revalidate(
                    selected = chosen,
                    protections = protections,
                    repository = repository,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { done, total, detail ->
                        uiProgress(done, total, detail)
                    }
                )
            } catch (e: CancellationException) {
                null
            } catch (t: Throwable) {
                CrashLog.record(activity, "revalidación liberar espacio", t)
                ui {
                    busyInternal = false
                    setBusyUi(cancellable = false)
                    statusView.text =
                        "No se pudo revalidar: " +
                            "${UiLogic.friendlyError(t.message)} " +
                            "No se ha borrado nada."
                    renderDynamic()
                }
                return@thread
            }
            ui {
                busyInternal = false
                setBusyUi(cancellable = false)
                if (revalidation == null) {
                    statusView.text =
                        "Revalidación cancelada. No se ha borrado nada."
                    renderDynamic()
                    return@ui
                }
                // La selección viva se ajusta a lo revalidado: lo
                // excluido sale y los datos frescos del servidor mandan.
                val keptByKey = revalidation.kept.associateBy { it.key }
                candidates = candidates.map { candidate ->
                    keptByKey[candidate.key] ?: candidate
                }
                selected = revalidation.kept.map { it.key }.toSet()
                renderDynamic()
                if (revalidation.kept.isEmpty()) {
                    statusView.text =
                        "Ningún archivo de la selección sigue siendo " +
                            "liberable con seguridad. No se ha borrado nada."
                    showExcludedDialog(revalidation, canContinue = false)
                } else if (revalidation.changed) {
                    statusView.text =
                        "La selección cambió al revalidar: " +
                            "${revalidation.excluded.size} excluido(s), " +
                            "quedan ${revalidation.kept.size}."
                    showExcludedDialog(revalidation, canContinue = true)
                } else {
                    statusView.text =
                        "Revalidación correcta: ${revalidation.kept.size} " +
                            "archivo(s) siguen vivos y verificados en el servidor."
                    showConfirmation(revalidation.kept)
                }
            }
        }
    }

    /** Excluidos con motivo y resumen recalculado antes de confirmar. */
    private fun showExcludedDialog(
        revalidation: FreeSpaceRevalidation,
        canContinue: Boolean
    ) {
        val keptSummary = FreeSpaceLogic.summarize(
            revalidation.kept, nowSec()
        )
        val message = buildString {
            append(
                "Estos archivos salen de la selección y NO se tocarán:\n"
            )
            revalidation.excluded.take(10).forEach { excluded ->
                append(
                    "• ${excluded.candidate.local.name}: " +
                        "${excluded.reasonLabel}.\n"
                )
            }
            if (revalidation.excluded.size > 10) {
                append(
                    "• …y ${revalidation.excluded.size - 10} más.\n"
                )
            }
            if (canContinue) {
                append(
                    "\nQuedan ${keptSummary.count} archivo(s) · " +
                        "${formatBytes(keptSummary.bytes)} revalidados. " +
                        "El siguiente paso es la confirmación reforzada " +
                        "con ese resumen exacto."
                )
            }
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle("La selección cambió al revalidar")
            .setMessage(message)
            .setNegativeButton("Cancelar", null)
        if (canContinue) {
            builder.setPositiveButton("Continuar con lo revalidado") { _, _ ->
                showConfirmation(revalidation.kept)
            }
        }
        builder.showTranslated()
    }

    private fun showConfirmation(kept: List<FreeSpaceCandidate>) =
        with(activity) {
        val summary = FreeSpaceLogic.summarize(kept, nowSec())
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(label(
            FreeSpaceLogic.confirmationText(
                summary, method, ::formatBytes, ::formatDate
            ),
            14f, topMarginDp = 0
        ))
        val ack = CheckBox(activity).apply {
            // CheckBox plano: no traduce al asignar como UiKit.
            text = UiKit.tr(
                "Entiendo el resumen y que la copia que queda es la " +
                    "de NestStore" +
                    if (summary.withoutBackupCount > 0) {
                        ", sin backup externo en parte de la selección"
                    } else {
                        ""
                    } + ".")
            textSize = 14f
            setTextColor(theme().onSurface)
            buttonTintList = ColorStateList.valueOf(theme().primaryText)
            minimumHeight = dp(UiKit.Tokens.MIN_TOUCH)
        }
        container.addView(ack)
        val wordField = if (method == FreeSpaceMethod.DELETE) {
            input("Escribe ${FreeSpaceLogic.DELETE_CONFIRM_WORD}").apply {
                container.addView(caption(
                    "Borrado definitivo: escribe " +
                        "${FreeSpaceLogic.DELETE_CONFIRM_WORD} para " +
                        "habilitar el botón."
                ))
                container.addView(this)
            }
        } else {
            null
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(
                when (method) {
                    FreeSpaceMethod.TRASH ->
                        "Enviar a la papelera del sistema"
                    FreeSpaceMethod.DELETE ->
                        "Borrar definitivamente del teléfono"
                }
            )
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton(
                when (method) {
                    FreeSpaceMethod.TRASH -> "Pedir papelera a Android"
                    FreeSpaceMethod.DELETE -> "Pedir borrado a Android"
                }
            ) { _, _ -> launchSystemRequest(kept) }
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun refresh() {
                positive.isEnabled = FreeSpaceLogic.confirmationEnabled(
                    method, ack.isChecked,
                    wordField?.text?.toString().orEmpty()
                )
            }
            ack.setOnCheckedChangeListener { _, _ -> refresh() }
            wordField?.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) = Unit

                override fun afterTextChanged(s: Editable?) = refresh()
            })
            refresh()
        }
        dialog.showTranslated()
    }

    // ---- Diálogo del sistema y verificación posterior ----

    private fun launchSystemRequest(kept: List<FreeSpaceCandidate>) {
        if (Build.VERSION.SDK_INT < 30) {
            toast("Android 10 no ofrece este diálogo; no se borró nada.")
            return
        }
        val pending = FreeSpacePending(
            method, System.currentTimeMillis(), kept
        )
        // Persistir antes de lanzar: si el proceso muere con el diálogo
        // abierto, al volver se puede verificar archivo a archivo.
        settings.pendingFreeSpace = FreeSpaceLogic.encodePending(pending)
        pendingInMemory = pending
        val uris = kept.map {
            MediaCatalog.uriFor(it.local.kind, it.local.mediaId)
        }
        try {
            val intentSender = when (method) {
                // value=true: a la papelera (false sería restaurar).
                FreeSpaceMethod.TRASH -> MediaStore.createTrashRequest(
                    activity.contentResolver, uris, true
                ).intentSender
                FreeSpaceMethod.DELETE -> MediaStore.createDeleteRequest(
                    activity.contentResolver, uris
                ).intentSender
            }
            @Suppress("DEPRECATION")
            activity.startIntentSenderForResult(
                intentSender, REQ_FREE_SPACE, null, 0, 0, 0
            )
            statusView.text =
                "Android está pidiendo confirmación para " +
                    "${kept.size} archivo(s)…"
        } catch (t: Throwable) {
            // Nunca degradar en silencio a otro método: se informa y,
            // si era papelera, se ofrece elegir borrado definitivo y
            // repetir revalidación + confirmación reforzada.
            CrashLog.record(activity, "lanzar diálogo liberar espacio", t)
            settings.pendingFreeSpace = ""
            pendingInMemory = null
            val builder = AlertDialog.Builder(activity)
                .setTitle("Android no pudo crear la petición")
                .setMessage(
                    "No se ha borrado nada (${t.message ?: t.javaClass.simpleName})." +
                        if (method == FreeSpaceMethod.TRASH) {
                            "\n\nAlgunos archivos (p. ej. documentos) no " +
                                "aceptan papelera. Puedes cambiar a " +
                                "borrado definitivo y repetir la " +
                                "revisión completa."
                        } else {
                            ""
                        }
                )
                .setNegativeButton("Cerrar", null)
            if (method == FreeSpaceMethod.TRASH) {
                builder.setPositiveButton("Usar borrado definitivo") { _, _ ->
                    method = FreeSpaceMethod.DELETE
                    renderDynamic()
                    toast(
                        "Método cambiado a definitivo: pulsa «Revisar y " +
                            "liberar» para revalidar y confirmar de nuevo."
                    )
                }
            }
            builder.showTranslated()
        }
    }

    /**
     * Resultado del diálogo del sistema; lo delega MainActivity. El
     * código devuelto no manda: se verifica la existencia de cada
     * archivo (cancelación y fallos parciales incluidos).
     */
    fun handleActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQ_FREE_SPACE) return false
        val pending = pendingInMemory ?: pendingStored()
        if (pending == null) {
            statusView.text =
                "Volvió el diálogo del sistema pero no consta qué se " +
                    "pidió (¿proceso reiniciado?). Escanea de nuevo " +
                    "para comprobar qué queda en el teléfono."
            return true
        }
        verifyPending(pending, systemConfirmed = resultCode == Activity.RESULT_OK)
        return true
    }

    private fun pendingStored(): FreeSpacePending? =
        FreeSpaceLogic.decodePending(settings.pendingFreeSpace)

    private fun renderPendingNotice() {
        val pending = pendingStored() ?: return
        if (pendingInMemory != null || busyInternal) return
        with(activity) {
            dynamic.addView(noticeCard(
                UiKit.NoticeKind.WARNING,
                "Hay una liberación lanzada sin comprobar: " +
                    "${pending.candidates.size} archivo(s) · " +
                    "${formatBytes(pending.candidates.sumOf { it.size })} " +
                    "(${FreeSpaceLogic.methodLabel(pending.method)}, " +
                    "${formatDate(pending.startedAtMs / 1000)}). " +
                    "Comprueba la existencia archivo a archivo antes " +
                    "de escanear o reintentar."
            ))
            dynamic.addView(primaryButton("Comprobar ahora") {
                verifyPending(pending, systemConfirmed = null)
            })
            dynamic.addView(secondaryButton(
                "Descartar solo este registro…"
            ) {
                AlertDialog.Builder(activity)
                    .setTitle("Descartar registro pendiente")
                    .setMessage(
                        "Solo se olvida el registro local; no deshace " +
                            "nada de lo que Android hiciera. Después " +
                            "escanea de nuevo para ver qué queda."
                    )
                    .setPositiveButton("Descartar registro") { _, _ ->
                        settings.pendingFreeSpace = ""
                        renderDynamic()
                    }
                    .setNegativeButton("Cancelar", null)
                    .showTranslated()
            })
        }
    }

    private fun verifyPending(
        pending: FreeSpacePending,
        systemConfirmed: Boolean?
    ) {
        if (busyInternal) return
        busyInternal = true
        setBusyUi(cancellable = false)
        statusView.text =
            "Comprobando archivo a archivo qué salió del teléfono…"
        renderDynamic()
        thread {
            val outcome = try {
                val scanner = FreeSpaceScanner(activity)
                val observations = scanner.observe(pending.candidates)
                val result = FreeSpaceLogic.outcome(
                    pending.method, systemConfirmed, observations
                )
                // DONE/liberado solo para lo verificado como fuera: si
                // se restaura de la papelera, sync no lo resube.
                val db = StateDb(activity)
                result.removed.forEach { candidate ->
                    db.markFreed(
                        kind = candidate.local.kind,
                        mediaId = candidate.local.mediaId,
                        size = candidate.local.size,
                        modifiedSec = candidate.local.modifiedSec,
                        name = candidate.local.name,
                        sha256 = candidate.sha256
                    )
                }
                result
            } catch (t: Throwable) {
                CrashLog.record(activity, "verificar liberar espacio", t)
                null
            }
            ui {
                busyInternal = false
                setBusyUi(cancellable = false)
                if (outcome == null) {
                    // El registro pendiente se conserva para reintentar
                    // la comprobación; nada se da por liberado.
                    pendingInMemory = null
                    statusView.text =
                        "No se pudo comprobar el resultado. El registro " +
                            "pendiente se conserva: pulsa «Comprobar " +
                            "ahora» antes de reintentar."
                    renderDynamic()
                    return@ui
                }
                settings.pendingFreeSpace = ""
                pendingInMemory = null
                val removedKeys = outcome.removed.map { it.key }.toSet()
                val unknownKeys = outcome.unknown.map { it.key }.toSet()
                candidates = candidates.filterNot { it.key in removedKeys }
                selected = selected - removedKeys - unknownKeys
                val text = FreeSpaceLogic.outcomeText(
                    outcome, ::formatBytes
                )
                settings.lastFreeSpaceSummary = text
                statusView.text = text
                renderDynamic()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    AlertDialog.Builder(activity)
                        .setTitle("Informe de liberación")
                        .setMessage(text)
                        .setPositiveButton("Entendido", null)
                        .showTranslated()
                }
            }
        }
    }

    // ---- Utilidades de UI ----

    private fun setBusyUi(cancellable: Boolean) {
        scanButton.isEnabled = !busyInternal
        cancelButton.visibility =
            if (busyInternal && cancellable) View.VISIBLE else View.GONE
        progressBar.visibility =
            if (busyInternal) View.VISIBLE else View.GONE
        progressDetail.visibility =
            if (busyInternal) View.VISIBLE else View.GONE
        if (busyInternal) {
            progressBar.isIndeterminate = true
            progressDetail.text = "Trabajando…"
        }
    }

    private fun uiProgress(done: Int, total: Int, detail: String) {
        val nowMs = System.currentTimeMillis()
        if (done < total && nowMs - lastProgressUiMs < 120) return
        lastProgressUiMs = nowMs
        ui {
            if (total > 0) {
                progressBar.isIndeterminate = false
                progressBar.max = total
                progressBar.progress = done.coerceIn(0, total)
                progressDetail.text = "$detail ($done/$total)"
            } else {
                progressBar.isIndeterminate = true
                progressDetail.text = detail
            }
            progressBar.contentDescription = UiKit.tr(
                "Progreso de liberación de espacio: $detail")
        }
    }

    private fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                if (!activity.isDestroyed) block()
            } catch (t: Throwable) {
                CrashLog.record(activity, "liberar espacio UI", t)
            }
        }
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000

    companion object {
        const val REQ_FREE_SPACE = 4201
        private const val MAX_GROUP_ROWS = 60
        private const val MAX_FILE_ROWS = 200
    }
}

/**
 * Ejecutor Android de «Liberar espacio»: escaneo, revalidación y
 * observación posterior. No borra nada por sí mismo; el único borrado
 * posible es el diálogo del sistema que lanza la sección.
 */
class FreeSpaceScanner(private val context: android.content.Context) {

    data class ScanResult(
        val candidates: List<FreeSpaceCandidate>,
        val scanned: Int,
        val allowedByFilters: Int,
        val omittedByFilters: Int,
        val hashed: Int,
        val cached: Int,
        val unreadable: Int,
        val changedDuringScan: Int,
        val serverLive: Int,
        val serverVerified: Int,
        val notes: List<String>
    ) {
        fun infoText(): String = buildString {
            append(
                "Escaneo terminado: ${candidates.size} liberable(s) " +
                    "verificado(s) en el servidor de $scanned archivo(s) " +
                    "visibles en el teléfono"
            )
            append(
                " ($allowedByFilters según tus filtros" +
                    if (omittedByFilters > 0) {
                        ", $omittedByFilters omitido(s) por filtros"
                    } else {
                        ""
                    } + ")."
            )
            append(
                "\nEn el servidor: $serverLive vivo(s), $serverVerified " +
                    "con objeto verificado."
            )
            if (hashed > 0 || cached > 0) {
                append(
                    "\nSHA-256: $cached reutilizado(s) de la caché " +
                        "local, $hashed calculado(s)."
                )
            }
            if (unreadable > 0) {
                append("\n$unreadable no se pudieron leer y se omitieron.")
            }
            if (changedDuringScan > 0) {
                append(
                    "\n$changedDuringScan cambiaron durante el escaneo " +
                        "y se omitieron."
                )
            }
            notes.forEach { append("\n$it") }
            if (candidates.isEmpty()) {
                append(
                    "\nNada que liberar con seguridad ahora mismo: o no " +
                        "está en el servidor, o el objeto aún no consta " +
                        "verificado, o tus filtros/permisos lo dejan fuera."
                )
            }
        }
    }

    private fun MediaCatalog.Item.toLocal(): FreeSpaceLocalItem =
        FreeSpaceLocalItem(
            kind = kind,
            mediaId = mediaId,
            name = name,
            size = size,
            modifiedSec = modifiedSec,
            dateAddedSec = dateAddedSec,
            mime = mime,
            folder = folder,
            takenAtSec = takenAtSec
        )

    /**
     * Escaneo manual: primero el servidor (descubrimiento e identidad
     * ya existentes vía repositorio; si no hay NestStore no se hashea nada)
     * y después MediaStore completo visible, filtrado por los filtros
     * de subida actuales sin tocarlos. Sin corte de histórico: lo
     * antiguo es justo lo que se quiere liberar.
     */
    fun scan(
        settings: Settings,
        repository: GalleryRepository,
        isCancelled: () -> Boolean,
        onProgress: (done: Int, total: Int, detail: String) -> Unit
    ): ScanResult {
        onProgress(0, 0, "Buscando el servidor y leyendo hashes vivos…")
        val serverHashes = repository.liveHashes(isCancelled) { fetched ->
            onProgress(
                0, 0, "Leyendo hashes vivos de NestStore… $fetched"
            )
        }
        if (isCancelled()) throw CancellationException("Escaneo cancelado.")
        onProgress(0, 0, "Escaneando MediaStore según permisos y filtros…")
        val catalog = MediaCatalog.scan(
            context, StateDb.MediaKind.entries.toSet()
        )
        val config = settings.uploadFilters
        val allowed = catalog.items.filter { item ->
            UploadFilterLogic.decide(
                config, item.name, item.mime, item.folder
            ).allowed
        }
        // Solo puede ser candidato si su tamaño coincide con algún
        // objeto vivo verificado: el resto ni se hashea.
        val verifiedSizes = serverHashes
            .filter { it.objectVerified }
            .map { it.size }
            .toSet()
        val db = StateDb(context)
        val records = db.allRecords().associateBy { it.kind to it.mediaId }
        val work = allowed.filter { it.size in verifiedSizes }
        val uploader = ResumableUploader(context)
        val hashedLocals = mutableListOf<FreeSpaceHashedLocal>()
        var hashed = 0
        var cached = 0
        var unreadable = 0
        var changed = 0
        work.forEachIndexed { index, item ->
            if (isCancelled()) {
                throw CancellationException("Escaneo cancelado.")
            }
            val local = item.toLocal()
            val record = records[item.kind to item.mediaId]
            val knownSha = FreeSpaceLogic.cachedSha256(
                recordKind = record?.kind,
                recordMediaId = record?.mediaId,
                recordSize = record?.size,
                recordModifiedSec = record?.modifiedSec,
                recordSha256 = record?.sha256,
                item = local
            ) ?: db.cachedHash(
                item.kind, item.mediaId, item.size, item.modifiedSec
            )
            if (knownSha != null) {
                cached++
                hashedLocals += FreeSpaceHashedLocal(local, knownSha)
            } else {
                onProgress(
                    index, work.size,
                    "Calculando SHA-256 de ${item.name}…"
                )
                try {
                    val scanned = uploader.sha256(item.uri, isCancelled)
                    if (scanned.second != item.size) {
                        changed++
                    } else {
                        hashed++
                        db.putCachedHash(
                            item.kind, item.mediaId, item.size,
                            item.modifiedSec, scanned.first
                        )
                        hashedLocals += FreeSpaceHashedLocal(
                            local, scanned.first
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    unreadable++
                }
            }
            onProgress(
                index + 1, work.size,
                "Comprobando contra el servidor…"
            )
        }
        val candidates = FreeSpaceLogic.matchCandidates(
            hashedLocals, serverHashes
        )
        return ScanResult(
            candidates = candidates,
            scanned = catalog.items.size,
            allowedByFilters = allowed.size,
            omittedByFilters = catalog.items.size - allowed.size,
            hashed = hashed,
            cached = cached,
            unreadable = unreadable,
            changedDuringScan = changed,
            serverLive = serverHashes.size,
            serverVerified = serverHashes.count { it.objectVerified },
            notes = catalog.notes
        )
    }

    /**
     * Revalidación previa al borrado: hashes vivos frescos, foto fresca
     * de MediaStore y SHA-256 recalculado de cada seleccionado (la
     * caché no decide aquí). La decisión final es la lógica pura.
     */
    fun revalidate(
        selected: List<FreeSpaceCandidate>,
        protections: FreeSpaceProtections,
        repository: GalleryRepository,
        isCancelled: () -> Boolean,
        onProgress: (done: Int, total: Int, detail: String) -> Unit
    ): FreeSpaceRevalidation {
        onProgress(0, 0, "Releyendo hashes vivos de NestStore…")
        val freshServer = repository.liveHashes(isCancelled) { fetched ->
            onProgress(0, 0, "Releyendo hashes vivos… $fetched")
        }
        if (isCancelled()) {
            throw CancellationException("Revalidación cancelada.")
        }
        val catalog = MediaCatalog.scan(
            context, StateDb.MediaKind.entries.toSet()
        )
        val currentByKey = catalog.items.associateBy {
            "${it.kind.name}:${it.mediaId}"
        }
        val uploader = ResumableUploader(context)
        val recomputed = mutableMapOf<String, String?>()
        selected.forEachIndexed { index, candidate ->
            if (isCancelled()) {
                throw CancellationException("Revalidación cancelada.")
            }
            val current = currentByKey[candidate.key]
            if (current != null &&
                current.size == candidate.local.size &&
                current.modifiedSec == candidate.local.modifiedSec
            ) {
                onProgress(
                    index, selected.size,
                    "Recalculando SHA-256 de ${candidate.local.name}…"
                )
                recomputed[candidate.key] = try {
                    val scanned = uploader.sha256(
                        current.uri, isCancelled
                    )
                    // Si el tamaño leído ya no es el esperado, el hash
                    // no vale como prueba: fuera de la selección.
                    scanned.first.takeIf { scanned.second == candidate.size }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            onProgress(
                index + 1, selected.size, "Revalidando selección…"
            )
        }
        return FreeSpaceLogic.revalidate(
            selected = selected,
            currentLocals = currentByKey.mapValues { it.value.toLocal() },
            recomputedSha256 = recomputed,
            freshServerHashes = freshServer,
            protections = protections,
            nowSec = System.currentTimeMillis() / 1000
        )
    }

    /**
     * Existencia tras el diálogo: fila ausente o en papelera del sistema
     * (IS_TRASHED) = fuera de la biblioteca; fila presente = sigue;
     * error de consulta = desconocido, nunca «liberado» por sospecha.
     */
    fun observe(
        candidates: List<FreeSpaceCandidate>
    ): List<FreeSpaceObservation> = candidates.map { candidate ->
        val uri: Uri = MediaCatalog.uriFor(
            candidate.local.kind, candidate.local.mediaId
        )
        val exists = try {
            val projection = if (Build.VERSION.SDK_INT >= 30) {
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.IS_TRASHED
                )
            } else {
                arrayOf(MediaStore.MediaColumns._ID)
            }
            context.contentResolver.query(uri, projection, null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        false
                    } else {
                        val trashedCol = cursor.getColumnIndex(
                            MediaStore.MediaColumns.IS_TRASHED
                        )
                        !(trashedCol >= 0 && !cursor.isNull(trashedCol) &&
                            cursor.getInt(trashedCol) != 0)
                    }
                }
        } catch (e: Exception) {
            null
        }
        FreeSpaceObservation(candidate, exists)
    }
}

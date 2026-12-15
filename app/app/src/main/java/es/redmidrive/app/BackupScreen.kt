package es.redmidrive.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.header
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.noticeCard
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.progressBar
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.rowPrimaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.theme
import es.redmidrive.app.UiKit.actionRow
import es.redmidrive.app.UiKit.refreshActionRow
import kotlin.concurrent.thread
import es.redmidrive.app.settings.Settings

/**
 * Pantalla «Copias»: paquetes incrementales de backup externo.
 *
 * Flujo seguro en tres pasos, nunca automático:
 * 1. Crear el paquete en el servidor (sigue solo en el servidor).
 * 2. Descargarlo a este teléfono vía SAF, verificando tamaño y SHA-256;
 *    la descarga verificada queda registrada en Settings.
 * 3. Copiarlo fuera de NestStore (disco/PC/nube) y solo entonces confirmar,
 *    con diálogo explícito. Sin descarga verificada registrada solo cabe
 *    la confirmación manual reforzada (doble diálogo).
 *
 * Toda la red va por GalleryRepository (descubrimiento + identidad fijada),
 * igual que la galería; funcionalidad primero, sin rediseño.
 */
class BackupScreen(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val settings: Settings,
    /** Copias vive dentro de NestStore: vuelta clara a galería. */
    private val onBackToNestStore: () -> Unit = {}
) {
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = activity.dp(
            Responsive.screenPaddingDp(activity.responsiveWindow())
        )
        setPadding(pad, activity.dp(4), pad, activity.dp(28))
    }
    private var actionsRow: LinearLayout? = null
    val root: ScrollView = ScrollView(activity).apply { addView(content) }

    private lateinit var statsView: TextView
    private lateinit var stepsView: TextView
    private lateinit var unbackedBar: android.widget.ProgressBar
    private lateinit var statusView: TextView
    private lateinit var packagesContainer: LinearLayout
    private lateinit var refreshButton: Button
    private lateinit var createButton: Button

    private var stats: DriveClient.Stats? = null
    private var packages: List<BackupPackage> = emptyList()
    private var loadedOnce = false

    /** Operación en curso (red/descarga): bloquea botones para no duplicar. */
    private var busy = false

    /** Paquete esperando destino SAF (respaldo persistente: Settings). */
    private var pendingDownload: BackupPackage? = null

    init {
        buildUi()
        render()
    }

    fun onShown() {
        applyResponsive()
        if (!loadedOnce && !busy) refresh()
        else render()
    }

    /** Padding y filas de botones según ancho/fuente actuales. */
    fun applyResponsive() {
        val pad = activity.dp(
            Responsive.screenPaddingDp(activity.responsiveWindow())
        )
        content.setPadding(pad, activity.dp(4), pad, activity.dp(28))
        actionsRow?.let { activity.refreshActionRow(it) }
        render()
    }

    private fun buildUi() {
        content.addView(activity.secondaryButton(
            "NestStore", R.drawable.ic_service_neststore
        ) { onBackToNestStore() }.apply {
            compoundDrawableTintList = null
            compoundDrawables[0]?.setBounds(
                0, 0, activity.dp(24), activity.dp(24))
        })
        content.addView(activity.header(
            "Copias",
            "Segunda copia fuera de NestStore, en tres pasos y sin atajos."
        ))

        val stepsCard = activity.card(topMarginDp = 16)
        stepsView = activity.label("", 15f, topMarginDp = 0)
        stepsCard.addView(stepsView)
        content.addView(stepsCard)

        content.addView(activity.sectionTitle("Estado"))
        val statsCard = activity.card()
        statsView = activity.label("", 14f, topMarginDp = 0)
        statsCard.addView(statsView)
        unbackedBar = activity.progressBar()
        statsCard.addView(unbackedBar)
        statsCard.addView(activity.caption(
            "La barra compara lo que falta por copiar fuera con el umbral de aviso."
        ))
        refreshButton = activity.rowButton("Actualizar") { refresh() }
        createButton = activity.rowPrimaryButton("Crear paquete") { askCreate() }
        val actions = activity.actionRow(listOf(refreshButton, createButton))
        actionsRow = actions
        statsCard.addView(actions)
        content.addView(statsCard)

        statusView = activity.label("", 14f, topMarginDp = 12)
        content.addView(statusView)

        content.addView(activity.sectionTitle("Paquetes"))
        packagesContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(packagesContainer)

        content.addView(activity.noticeCard(
            UiKit.NoticeKind.INFO,
            "El paquete no está cifrado: guárdalo en un sitio de confianza. " +
                "Conserva todos los paquetes incrementales en orden; para " +
                "restaurar hacen falta la cadena completa."
        ))
    }

    // ---- Carga de estado ----

    /**
     * Recarga estado+paquetes. [keepStatus] conserva el mensaje de la
     * operación anterior (creado/error 409/confirmado) en vez de pisarlo
     * con «Estado actualizado».
     */
    fun refresh(keepStatus: String? = null) {
        if (busy) return
        if (!settings.hasNormalCredential()) {
            statusView.text =
                "Empareja este dispositivo en Ajustes → Seguridad para ver las copias."
            render()
            return
        }
        setBusy(true, "Actualizando estado de copias…")
        thread {
            var newStats: DriveClient.Stats? = null
            var newPackages: List<BackupPackage>? = null
            var error: Throwable? = null
            try {
                newStats = repository.stats()
                newPackages = repository.listBackups()
            } catch (t: Throwable) {
                error = t
                CrashLog.record(activity, "copias actualizar", t)
            }
            ui {
                setBusy(false)
                if (newStats != null) stats = newStats
                if (newPackages != null) {
                    packages = newPackages
                    loadedOnce = true
                }
                statusView.text = when {
                    keepStatus != null && error == null -> keepStatus
                    error == null ->
                        if (packages.isEmpty()) {
                            "Todavía no hay paquetes. Crea el primero cuando " +
                                "haya datos sin copia externa."
                        } else {
                            "Estado actualizado."
                        }
                    newStats != null ->
                        "Se leyó el estado, pero no la lista de paquetes: " +
                            UiLogic.friendlyError(error.message)
                    else ->
                        "No se pudo contactar con el servidor: " +
                            UiLogic.friendlyError(error.message)
                }
                render()
            }
        }
    }

    // ---- Crear paquete ----

    private fun askCreate() {
        if (busy) return
        if (!settings.hasNormalCredential()) {
            toast("Empareja este dispositivo en Ajustes → Seguridad.")
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("Crear paquete incremental")
            .setMessage(
                "El servidor preparará un .tar.gz con todo lo que aún no tiene " +
                    "copia externa (puede tardar si hay mucho pendiente).\n\n" +
                    "El paquete quedará en el servidor: eso todavía NO es una " +
                    "copia externa. Después habrá que descargarlo, copiarlo " +
                    "fuera (disco/PC/nube) y confirmar."
            )
            .setPositiveButton("Crear paquete") { _, _ -> createPackage() }
            .setNegativeButton("Cancelar", null)
            .showSafe()
    }

    private fun createPackage() {
        if (busy) return
        setBusy(true, "Creando paquete en el servidor… puede tardar.")
        thread {
            try {
                val pkg = repository.createBackup()
                ui {
                    setBusy(false)
                    statusView.text =
                        "Paquete creado: ${pkg.filename} (${formatBytes(pkg.size)}, " +
                            "${pkg.fileCount} archivos). Aún NO es copia externa: " +
                            "descárgalo, cópialo fuera de NestStore y confirma después."
                    toast("Paquete creado. Falta descargarlo y copiarlo fuera.")
                    refresh(keepStatus = statusView.text.toString())
                }
            } catch (t: Throwable) {
                // Incluye 409 (sin pendientes o paquete ya listo): el mensaje
                // del servidor se muestra tal cual y se refresca la lista.
                CrashLog.record(activity, "copias crear", t)
                ui {
                    setBusy(false)
                    statusView.text = "No se creó el paquete: " +
                        UiLogic.friendlyError(t.message)
                    toast(t.message ?: "No se pudo crear el paquete.")
                    refresh(keepStatus = statusView.text.toString())
                }
            }
        }
    }

    // ---- Descarga vía SAF ----

    private fun askDownloadDestination(pkg: BackupPackage) {
        if (busy) return
        pkg.validationError()?.let {
            toast(it)
            return
        }
        pendingDownload = pkg
        settings.pendingBackupDownloadId = pkg.id
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/gzip"
            putExtra(Intent.EXTRA_TITLE, pkg.suggestedFilename)
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ_CREATE_BACKUP)
            statusView.text = "Elige dónde guardar ${pkg.suggestedFilename}…"
        } catch (e: ActivityNotFoundException) {
            clearPendingDownload()
            statusView.text =
                "Este teléfono no tiene un selector de archivos para guardar " +
                    "el paquete (Storage Access Framework no disponible)."
            toast(statusView.text.toString())
        } catch (t: Throwable) {
            clearPendingDownload()
            CrashLog.record(activity, "copias SAF", t)
            statusView.text =
                "No se pudo abrir el selector de destino: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Resultado del selector SAF; lo delega MainActivity.onActivityResult.
     * Devuelve true si el requestCode era de esta pantalla.
     */
    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_CREATE_BACKUP) return false
        val pkg = pendingDownload
        val pendingId = settings.pendingBackupDownloadId
        clearPendingDownload()
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            statusView.text =
                "Descarga cancelada: no se ha descargado ni confirmado nada."
            render()
            return true
        }
        val backupId = pkg?.id ?: pendingId
        if (backupId.isBlank()) {
            statusView.text =
                "Se perdió qué paquete descargar (la app se reinició). " +
                    "Vuelve a pulsar «Descargar»."
            render()
            return true
        }
        downloadTo(pkg, backupId, uri)
        return true
    }

    private fun clearPendingDownload() {
        pendingDownload = null
        settings.pendingBackupDownloadId = ""
    }

    private fun downloadTo(known: BackupPackage?, backupId: String, uri: Uri) {
        if (busy) {
            statusView.text = "Ya hay una operación de copias en curso."
            return
        }
        setBusy(true, "Descargando paquete…")
        thread {
            try {
                // Si el proceso murió con el selector abierto, se recupera el
                // paquete por id para verificar tamaño y SHA-256 igual.
                val pkg = known ?: repository.getBackup(backupId)
                val resolver = activity.applicationContext.contentResolver
                val destinationName = displayName(uri) ?: pkg.suggestedFilename
                var lastPercent = -1
                val output = resolver.openOutputStream(uri, "wt")
                    ?: throw DriveException(
                        0, "No se pudo abrir el destino elegido para escribir."
                    )
                output.use { stream ->
                    repository.downloadBackup(pkg, stream) { downloaded, total ->
                        val percent =
                            if (total > 0) (downloaded * 100 / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            ui {
                                statusView.text = "Descargando ${pkg.filename}: " +
                                    if (percent >= 0) {
                                        "$percent % (${formatBytes(downloaded)} de " +
                                            "${formatBytes(total)})"
                                    } else {
                                        formatBytes(downloaded)
                                    }
                            }
                        }
                    }
                }
                // Solo tras verificar tamaño+SHA-256 dentro de downloadBackup.
                settings.markBackupVerified(
                    VerifiedBackupDownload(
                        backupId = pkg.id,
                        sha256 = pkg.sha256,
                        size = pkg.size,
                        destinationName = destinationName,
                        verifiedAtSec = System.currentTimeMillis() / 1000
                    )
                )
                ui {
                    setBusy(false)
                    statusView.text =
                        "Descarga verificada (tamaño y SHA-256 correctos): " +
                            "$destinationName.\nTodavía NO está confirmado: " +
                            "cópialo fuera de NestStore (disco/PC/nube) y luego " +
                            "pulsa «Confirmar copia externa»."
                    toast("Descarga verificada. Falta copiarla fuera y confirmar.")
                    render()
                }
            } catch (t: Throwable) {
                CrashLog.record(activity, "copias descargar", t)
                ui {
                    setBusy(false)
                    statusView.text =
                        "Descarga fallida: ${t.message ?: t.javaClass.simpleName}\n" +
                            "El archivo destino no es válido: bórralo antes de " +
                            "reintentarlo. No se ha marcado como verificado ni " +
                            "confirmado."
                    toast("Descarga no válida; borra el archivo destino.")
                    render()
                }
            }
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        activity.applicationContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else null
            }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    // ---- Confirmación de copia externa ----

    private fun askConfirm(pkg: BackupPackage) {
        if (busy) return
        val records = settings.verifiedBackups()
        when (pkg.confirmGate(records)) {
            BackupConfirmGate.ALREADY_CONFIRMED ->
                toast("Este paquete ya está confirmado como copia externa.")
            BackupConfirmGate.UNAVAILABLE ->
                toast("Este paquete ya no está disponible en el servidor.")
            BackupConfirmGate.VERIFIED_ON_THIS_PHONE -> {
                val record = pkg.verifiedRecord(records)
                AlertDialog.Builder(activity)
                    .setTitle("Confirmar copia externa")
                    .setMessage(
                        confirmWarning(pkg) +
                            "\n\nDescarga verificada en este teléfono: " +
                            "${record?.destinationName ?: pkg.filename}" +
                            (record?.let { " (${formatDate(it.verifiedAtSec)})" } ?: "") +
                            ", SHA-256 ${pkg.shortSha256}… correcto."
                    )
                    .setPositiveButton("Ya está fuera: confirmar") { _, _ ->
                        confirmPackage(
                            pkg, "verified_download",
                            record?.destinationName ?: pkg.filename)
                    }
                    .setNegativeButton("Todavía no", null)
                    .showSafe()
            }
            BackupConfirmGate.MANUAL_ONLY -> {
                // Vía separada y reforzada: doble diálogo, sin atajos.
                AlertDialog.Builder(activity)
                    .setTitle("Confirmación manual sin descarga verificada")
                    .setMessage(
                        "En este teléfono NO hay una descarga verificada " +
                            "registrada de este paquete.\n\n" +
                            confirmWarning(pkg) +
                            "\n\nSolo continúa si copiaste el paquete por " +
                            "otra vía (web/PC) y comprobaste su SHA-256 " +
                            "completo:\n${pkg.sha256}"
                    )
                    .setPositiveButton("Entiendo, continuar") { _, _ ->
                        AlertDialog.Builder(activity)
                            .setTitle("¿Confirmar definitivamente?")
                            .setMessage(
                                "Vas a marcar ${pkg.filename} " +
                                    "(${pkg.fileCount} archivos) como copiado " +
                                    "fuera de NestStore sin verificación en este " +
                                    "teléfono. Si esa copia no existe o está " +
                                    "dañada, esos archivos quedarían con una " +
                                    "sola copia real.\n\n" +
                                    "No borres los originales del teléfono " +
                                    "ni dNestStore por esta confirmación."
                            )
                            .setPositiveButton("Confirmar copia externa") { _, _ ->
                                confirmPackage(
                                    pkg, "manual_external", "manual")
                            }
                            .setNegativeButton("Cancelar", null)
                            .showSafe()
                    }
                    .setNegativeButton("Cancelar", null)
                    .showSafe()
            }
        }
    }

    private fun confirmWarning(pkg: BackupPackage): String =
        "Descargar el paquete a este teléfono NO basta: debe estar copiado " +
            "fuera de NestStore (disco externo, PC o nube) y ser legible allí.\n\n" +
            "Al confirmar, el servidor marcará sus ${pkg.fileCount} archivos " +
            "como respaldados. No borres los originales del teléfono ni del " +
            "NestStore por esta confirmación."

    private fun confirmPackage(
        pkg: BackupPackage, evidenceType: String,
        destinationLabel: String
    ) {
        if (busy) return
        setBusy(true, "Confirmando copia externa…")
        thread {
            try {
                repository.confirmBackup(
                    pkg, evidenceType, destinationLabel)
                ui {
                    setBusy(false)
                    statusView.text =
                        "Copia externa confirmada con evidencia: " +
                            "${pkg.filename}. " +
                            "Guarda también el SHA-256 ${pkg.shortSha256}… " +
                            "junto a la copia."
                    toast("Copia externa confirmada.")
                    refresh(keepStatus = statusView.text.toString())
                }
            } catch (t: Throwable) {
                CrashLog.record(activity, "copias confirmar", t)
                ui {
                    setBusy(false)
                    statusView.text = "No se pudo confirmar: " +
                        UiLogic.friendlyError(t.message)
                    toast(t.message ?: "No se pudo confirmar la copia.")
                    refresh(keepStatus = statusView.text.toString())
                }
            }
        }
    }

    // ---- Render ----

    private fun setBusy(value: Boolean, label: String = "") {
        busy = value
        if (value && label.isNotEmpty()) statusView.text = UiKit.tr(label)
        render() // también deshabilita Descargar/Confirmar por paquete
    }

    private fun render() {
        if (::statusView.isInitialized && statusView.text.isNotEmpty()) {
            statusView.text = UiKit.tr(statusView.text.toString())
        }
        val recordsNow = settings.verifiedBackups()
        val step = UiLogic.backupStep(
            hasReadyPackage = packages.any { it.status == BackupStatus.READY },
            hasVerifiedDownload = packages.any {
                it.verifiedRecord(recordsNow) != null &&
                    it.status != BackupStatus.CONFIRMED
            },
            allConfirmed = packages.isNotEmpty() &&
                packages.all { it.status == BackupStatus.CONFIRMED } &&
                (stats?.unbackedBytes ?: 1L) == 0L
        )
        stepsView.text = UiKit.tr(listOf(
            "1. Crear el paquete en el servidor",
            "2. Descargarlo y copiarlo fuera (disco, PC o nube)",
            "3. Confirmar la copia externa"
        ).mapIndexed { index, text ->
            if (index + 1 == step) "› $text  ← estás aquí" else "   $text"
        }.joinToString("\n") +
            "\n\nCrear o descargar no basta: hasta confirmar, sigue habiendo " +
            "una sola copia real.")
        statsView.text = UiKit.tr(stats?.let { formatStats(it) }
            ?: "Pulsa «Actualizar» para leer el estado de copias de NestStore.")
        unbackedBar.progress = stats?.let {
            UiLogic.unbackedPermille(it.unbackedBytes, it.backupThresholdBytes)
        } ?: 0
        refreshButton.isEnabled = !busy
        createButton.isEnabled = !busy
        packagesContainer.removeAllViews()
        if (packages.isEmpty()) {
            packagesContainer.addView(
                activity.label(
                    if (loadedOnce) {
                        "Sin paquetes todavía."
                    } else {
                        "Sin datos todavía: pulsa «Actualizar»."
                    },
                    14f, topMarginDp = 6
                )
            )
            return
        }
        val records = settings.verifiedBackups()
        for (pkg in packages) {
            packagesContainer.addView(packageView(pkg, records))
        }
    }

    private fun packageView(
        pkg: BackupPackage,
        records: List<VerifiedBackupDownload>
    ): LinearLayout {
        val block = activity.card(topMarginDp = 10)
        val stateLabel = when (pkg.status) {
            BackupStatus.CONFIRMED ->
                "Confirmado como copia externa" +
                    (pkg.confirmedAtSec?.let { " el ${formatDate(it)}" } ?: "")
            BackupStatus.READY -> "Listo en el servidor, sin confirmar"
            BackupStatus.UNAVAILABLE -> "Ya no disponible en el servidor"
        }
        val verified = pkg.verifiedRecord(records)
        block.addView(activity.label(pkg.filename, 15f, bold = true, topMarginDp = 0).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        block.addView(
            activity.label(
                "${formatDate(pkg.createdAtSec)} · ${formatBytes(pkg.size)} · " +
                    "${pkg.fileCount} archivos\n$stateLabel\n" +
                    "SHA-256: ${pkg.shortSha256}…" +
                    if (verified != null) {
                        "\n✓ Descarga verificada en este teléfono: " +
                            "${verified.destinationName} " +
                            "(${formatDate(verified.verifiedAtSec)})"
                    } else {
                        ""
                    },
                13f, topMarginDp = 2
            )
        )
        pkg.validationError()?.let { problem ->
            block.addView(activity.label("Atención: $problem", 13f, topMarginDp = 2).apply {
                setTextColor(activity.theme().warning)
            })
        }
        val downloadButton = activity.rowButton("Descargar") {
            askDownloadDestination(pkg)
        }
        downloadButton.isEnabled = !busy && pkg.isDownloadable
        val confirmLabel = when (pkg.confirmGate(records)) {
            BackupConfirmGate.ALREADY_CONFIRMED -> "Confirmado"
            BackupConfirmGate.VERIFIED_ON_THIS_PHONE -> "Confirmar copia externa"
            BackupConfirmGate.MANUAL_ONLY -> "Confirmar manualmente…"
            BackupConfirmGate.UNAVAILABLE -> "No disponible"
        }
        val confirmButton = activity.rowButton(confirmLabel) { askConfirm(pkg) }
        confirmButton.isEnabled = !busy &&
            pkg.confirmGate(records) != BackupConfirmGate.ALREADY_CONFIRMED &&
            pkg.confirmGate(records) != BackupConfirmGate.UNAVAILABLE &&
            pkg.validationError() == null
        block.addView(activity.actionRow(listOf(downloadButton, confirmButton)))
        return block
    }

    private fun formatStats(stats: DriveClient.Stats): String = buildString {
        append("Sin backup externo: ${formatBytes(stats.unbackedBytes)}")
        append(" (aviso a partir de ${formatBytes(stats.backupThresholdBytes)})")
        append(
            "\nÚltima copia externa confirmada: " +
                (stats.lastConfirmedBackupAtSec?.let { formatDate(it) } ?: "nunca")
        )
        append(
            if (stats.backupRecommended) {
                "\n⚠ Backup recomendado: crea el paquete, descárgalo, " +
                    "cópialo fuera de NestStore y confirma."
            } else {
                "\nBackup no recomendado todavía por umbral."
            }
        )
        append(
            "\n${stats.files} archivos · ${formatBytes(stats.physicalBytes)} " +
                "físicos de ${formatBytes(stats.quotaBytes)} de cuota · " +
                "libre en disco ${formatBytes(stats.diskFreeBytes)}"
        )
    }

    /** Callbacks UI protegidos: un fallo de copias nunca cierra la app. */
    private fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                if (!activity.isDestroyed) block()
            } catch (t: Throwable) {
                CrashLog.record(activity, "copias UI", t)
            }
        }
    }

    private fun AlertDialog.Builder.showSafe() {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching { showTranslated() }
            .onFailure { CrashLog.record(activity, "diálogo copias", it) }
    }

    private fun toast(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            Toast.makeText(activity, UiKit.tr(message), Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val REQ_CREATE_BACKUP = 4101
    }
}

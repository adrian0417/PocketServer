package es.redmidrive.app.c3

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import es.redmidrive.app.FormatCategory
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiLogic
import es.redmidrive.app.UiKit
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.SectionLoad
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.settings.SettingsScaffoldLogic

/**
 * Sección Ajustes del bloque C3 (v1.27.0): copia cifrada/programada
 * con frase no almacenada, restauración guiada (dry-run),
 * multi-dispositivo. Contra servidor
 * anterior cada acción muestra el error sin romper Ajustes.
 */
object C3Ui {
    const val REQ_ENCRYPTED_BACKUP = 7301

    // Descarga .rdbk pendiente de destino SAF (un solo hueco).
    private var pendingBackupId: String? = null
    private var pendingExpectedSha: String? = null
    private var pendingStatus: TextView? = null
    private var pendingRepository: GalleryRepository? = null

    fun handleActivityResult(
        activity: Activity, requestCode: Int, resultCode: Int,
        data: Intent?
    ): Boolean {
        if (requestCode != REQ_ENCRYPTED_BACKUP) return false
        val backupId = pendingBackupId
        val status = pendingStatus
        val repository = pendingRepository
        val expectedSha = pendingExpectedSha
        pendingBackupId = null; pendingStatus = null
        pendingRepository = null; pendingExpectedSha = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null ||
            backupId == null || repository == null) {
            status?.text = "Descarga cifrada cancelada."
            return true
        }
        status?.text = "Descargando paquete cifrado…"
        thread {
            val msg = runCatching {
                val out = activity.contentResolver.openOutputStream(uri)
                    ?: error("No se pudo abrir el destino elegido")
                val (bytes, sha) = out.use {
                    repository.analysisClient()
                        .downloadEncryptedBackup(backupId, it)
                }
                if (expectedSha != null && sha != expectedSha) {
                    error("SHA-256 no coincide: borra ese archivo y " +
                        "reinténtalo; no lo des por válido.")
                }
                I18n.t(
                    "backup.downloaded", I18n.current,
                    UiKit.formatBytes(bytes))
            }.getOrElse {
                I18n.t(
                    "section.load_error", I18n.current,
                    UiLogic.friendlyError(it.message))
            }
            activity.runOnUiThread { status?.text = msg }
        }
        return true
    }

    /**
     * [parent] es el destino por defecto; cada bloque va a su
     * scaffold de Ajustes (copia→Almacenamiento, multi-
     * dispositivo→Seguridad) sin duplicar controles. Personas
     * vive solo en Experiencia (opt-in real); aquí ya no hay una
     * segunda tarjeta muerta en Seguridad.
     */
    fun build(
        activity: Activity, parent: LinearLayout, settings: Settings,
        repository: GalleryRepository,
        backupParent: LinearLayout = parent,
        devicesParent: LinearLayout = parent,
        registerAutoLoad: (
            SettingsScaffoldLogic.Section, () -> Unit
        ) -> Unit = { _, _ -> },
        onOpenBackups: () -> Unit = {}
    ) {
        fun run(
            status: TextView, load: SectionLoad? = null,
            work: () -> String
        ) {
            status.text = I18n.t("common.working")
            thread {
                val result = runCatching(work)
                activity.runOnUiThread {
                    status.text = result.getOrElse {
                        I18n.t(
                            "section.load_error", I18n.current,
                            UiLogic.friendlyError(it.message))
                    }
                    if (result.isSuccess) load?.markLoaded()
                }
            }
        }
        fun autoLoad(
            status: TextView, load: SectionLoad,
            section: SettingsScaffoldLogic.Section,
            work: () -> String
        ): (Boolean) -> Unit {
            fun refresh(force: Boolean) {
                if (!load.begin(force)) return
                status.text = I18n.t("common.loading")
                thread {
                    val result = runCatching(work)
                    activity.runOnUiThread {
                        load.finish(result.isSuccess)
                        status.text = result.getOrElse {
                            I18n.t(
                                "section.load_error", I18n.current,
                                UiLogic.friendlyError(it.message))
                        }
                    }
                }
            }
            registerAutoLoad(section) { refresh(false) }
            return { force -> refresh(force) }
        }
        fun client() = repository.analysisClient()
        fun num(v: Any?): Long = (v as? Number)?.toLong() ?: 0L
        var readyBackupId: String? = null
        var encryptedSha: String? = null
        var encryptedName: String? = null

        // ---- Fiabilidad, primero en Almacenamiento ----
        // Antes que la copia cifrada: es el estado general (copia
        // externa/integridad/…) y no debe quedar enterrada tras
        // esa tarjeta al desplegar la sección o buscarla.
        es.redmidrive.app.reliability.ReliabilityUi.build(
            activity, backupParent, repository,
            registerAutoLoad, onOpenBackups)

        // ---- Copia cifrada y programada ----
        backupParent.addView(activity.sectionTitle("Copia cifrada y programada"))
        val backupCard = activity.card()
        val backupStatus = activity.caption(
            "La frase de backup no se almacena ni en el servidor ni en " +
                "este teléfono: sin ella el paquete .rdbk es " +
                "irrecuperable. Programar crea el paquete en el " +
                "NestStore; no es copia externa hasta descargarlo fuera " +
                "y confirmar en Copias.")
        backupCard.addView(backupStatus)
        val scheduleLoad = SectionLoad()
        val refreshSchedule = autoLoad(
            backupStatus, scheduleLoad,
            SettingsScaffoldLogic.Section.STORAGE) {
            val d = client().c2Get("backups", "schedule")
            @Suppress("UNCHECKED_CAST")
            val ready = d["ready_backup"] as? Map<String, Any?>
            readyBackupId = ready?.get("id") as? String
            encryptedSha = ready?.get("encrypted_sha256") as? String
            encryptedName = ready?.get("encrypted_filename") as? String
            ScheduleLogic.statusText(
                d["enabled"] == true, num(d["interval_days"]),
                num(d["unbacked_files"]),
                (d["ready_age_days"] as? Number)?.toLong()) +
                if (d["reminder"] == true) {
                    "\nRecordatorio: copia externa pendiente."
                } else ""
        }
        backupCard.addView(activity.secondaryButton(
            "Actualizar", R.drawable.ic_refresh) {
            refreshSchedule(true)
        })
        backupCard.addView(activity.secondaryButton(
            I18n.t("backup.open"), R.drawable.ic_backup) {
            onOpenBackups()
        })
        backupCard.addView(activity.secondaryButton(
            "Programar cada 7 días (recordatorio a los 3)") {
            run(backupStatus, scheduleLoad) {
                client().c2Put(
                    mapOf("enabled" to true, "interval_days" to 7,
                        "reminder_after_days" to 3),
                    "backups", "schedule")
                "Programado. Al vencer, el paquete se crea en el " +
                    "NestStore cuando consultes Copias/Ajustes; tendrás " +
                    "que descargarlo (cifrado si quieres) y confirmar."
            }
        })
        backupCard.addView(activity.secondaryButton(
            "Desactivar programación") {
            run(backupStatus, scheduleLoad) {
                client().c2Put(
                    mapOf("enabled" to false, "interval_days" to 7,
                        "reminder_after_days" to 3),
                    "backups", "schedule")
                "Programación desactivada. Las copias manuales de " +
                    "la pestaña Copias siguen igual."
            }
        })
        fun passphraseDialog(title: String, action: (String) -> Unit) {
            val first = EditText(activity).apply {
                hint = "Frase de backup (mín. 12)"
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val second = EditText(activity).apply {
                hint = "Repite la frase"
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(first); addView(second)
            }
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(
                    "La frase no se guarda en ningún sitio. Si la " +
                        "pierdes, la copia cifrada no se puede abrir: " +
                        "guárdala fuera del teléfono (papel/gestor).")
                .setView(box)
                .setPositiveButton("Continuar") { _, _ ->
                    val error = BackupCryptoLogic.confirmError(
                        first.text.toString(), second.text.toString())
                    if (error != null) {
                        backupStatus.text = error
                    } else {
                        action(first.text.toString())
                    }
                }
                .setNegativeButton("Cancelar", null).showTranslated()
        }
        backupCard.addView(activity.primaryButton(
            "Cifrar el paquete listo", R.drawable.ic_check) {
            val id = readyBackupId
            if (id == null) {
                backupStatus.text = "No hay paquete listo para " +
                    "cifrar: prepáralo en Copias y pulsa " +
                    "«Actualizar»."
            } else passphraseDialog("Cifrar paquete") { passphrase ->
                run(backupStatus, scheduleLoad) {
                    val d = client().c2Post(
                        mapOf("passphrase" to passphrase),
                        "backups", id, "encrypt")
                    @Suppress("UNCHECKED_CAST")
                    val backup = d["backup"] as? Map<String, Any?>
                    encryptedSha = backup?.get("encrypted_sha256")
                        as? String
                    encryptedName = backup?.get("encrypted_filename")
                        as? String
                    I18n.t(
                        "backup.encrypted_done", I18n.current,
                        encryptedName.orEmpty())
                }
            }
        })
        backupCard.addView(activity.secondaryButton(
            "Descargar paquete cifrado (.rdbk)") {
            val id = readyBackupId
            val name = encryptedName
            if (id == null || name == null) {
                backupStatus.text = "No hay paquete cifrado listo: " +
                    "cífralo primero con el botón anterior."
            } else {
                pendingBackupId = id
                pendingExpectedSha = encryptedSha
                pendingStatus = backupStatus
                pendingRepository = repository
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .setType("application/octet-stream")
                    .putExtra(Intent.EXTRA_TITLE, name)
                activity.startActivityForResult(
                    intent, REQ_ENCRYPTED_BACKUP)
            }
        })
        backupCard.addView(activity.secondaryButton(
            "Restauración guiada (dry-run, no toca datos)") {
            val id = readyBackupId
            if (id == null) {
                backupStatus.text = "Hace falta un paquete listo " +
                    "para simular: prepáralo en Copias y pulsa " +
                    "«Actualizar»."
            } else run(backupStatus, scheduleLoad) {
                val d = client().c2Post(
                    emptyMap(), "backups", id, "restore-dry-run")
                I18n.t(
                    "backup.dryrun", I18n.current,
                    I18n.t(
                        if (d["verified"] == true) {
                            "rel.verified_yes"
                        } else {
                            "rel.verified_no"
                        }),
                    I18n.formatNumber(num(d["files"])),
                    I18n.formatNumber(num(d["already_present"])),
                    I18n.formatNumber(num(d["would_create"])))
            }
        })
        backupParent.addView(backupCard)

        // ---- Multi-dispositivo ----
        devicesParent.addView(activity.sectionTitle("Multi-dispositivo"))
        val devicesCard = activity.card()
        val devicesStatus = activity.caption(
            "Cada dispositivo tiene su token, filtros y álbum " +
                "destino. Publica el resumen de filtros de este " +
                "teléfono y consulta el estado de todos (la lista " +
                "completa pide frase maestra en la web; aquí ves tu " +
                "perfil). Revocar sigue en Dispositivos.")
        devicesCard.addView(devicesStatus)
        val devicesLoad = SectionLoad()
        val refreshDevices = autoLoad(
            devicesStatus, devicesLoad,
            SettingsScaffoldLogic.Section.SECURITY) {
            val d = client().c2Get("devices", "me", "profile")
            @Suppress("UNCHECKED_CAST")
            val profile = d["profile"] as? Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val summary = profile?.get("filter_summary")
                as? Map<String, Any?>
            val albumId = profile?.get("target_album_id")
                ?.toString().orEmpty()
            val albumName = if (albumId.isBlank()) {
                null
            } else {
                runCatching {
                    client().listAlbums()
                        .firstOrNull { it.id == albumId }?.name
                }.getOrNull()
            }
            DeviceProfileLogic.profileLine(summary, albumName)
        }
        devicesCard.addView(activity.secondaryButton(
            "Actualizar", R.drawable.ic_refresh) {
            refreshDevices(true)
        })
        devicesCard.addView(activity.secondaryButton(
            "Publicar filtros de este dispositivo") {
            run(devicesStatus, devicesLoad) {
                val filters = settings.uploadFilters
                val summary = DeviceProfileLogic.filterSummary(
                    mode = filters.folderMode.name.lowercase(),
                    folderCount = filters.includedFolders.size +
                        filters.excludedFolders.size,
                    categories = FormatCategory.values()
                        .filter { filters.categoryEnabled(it) }
                        .map { it.name.lowercase() },
                    autoUpload = true)
                client().c2Put(
                    mapOf("filter_summary" to summary,
                        "target_folder" to ""),
                    "devices", "me", "profile")
                I18n.t("devices.published")
            }
        })
        devicesParent.addView(devicesCard)

    }
}

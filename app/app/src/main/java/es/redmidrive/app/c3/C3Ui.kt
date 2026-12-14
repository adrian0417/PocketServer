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
import es.redmidrive.app.settings.Settings

/**
 * Sección Ajustes del bloque C3 (v1.27.0): copia cifrada/programada
 * con frase no almacenada, restauración guiada (dry-run),
 * multi-dispositivo y personas desactivadas. Contra servidor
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
                "Paquete cifrado descargado y verificado " +
                    "($bytes bytes). Guárdalo fuera de NestStore junto " +
                    "con tu frase (sin ella es irrecuperable) y " +
                    "confirma la copia en la pestaña Copias."
            }.getOrElse { "Error: ${it.message ?: it.javaClass.simpleName}" }
            activity.runOnUiThread { status?.text = msg }
        }
        return true
    }

    /**
     * [parent] es el destino por defecto; en v1.30.0 cada bloque va
     * a su scaffold de Ajustes (copia→Almacenamiento, multi-
     * dispositivo y personas→Seguridad) sin duplicar controles.
     */
    fun build(
        activity: Activity, parent: LinearLayout, settings: Settings,
        repository: GalleryRepository,
        backupParent: LinearLayout = parent,
        devicesParent: LinearLayout = parent,
        peopleParent: LinearLayout = parent
    ) {
        fun run(status: TextView, work: () -> String) {
            status.text = "Trabajando…"
            thread {
                val msg = runCatching(work).getOrElse {
                    "Error: ${it.message ?: it.javaClass.simpleName}"
                }
                activity.runOnUiThread { status.text = msg }
            }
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
            activity, backupParent, repository)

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
        fun refreshSchedule(status: TextView) = run(status) {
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
            "Ver estado de la programación", R.drawable.ic_backup) {
            refreshSchedule(backupStatus)
        })
        backupCard.addView(activity.secondaryButton(
            "Programar cada 7 días (recordatorio a los 3)") {
            run(backupStatus) {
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
            run(backupStatus) {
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
                backupStatus.text = "Primero pulsa «Ver estado» (y " +
                    "prepara un paquete en Copias si no hay ninguno)."
            } else passphraseDialog("Cifrar paquete") { passphrase ->
                run(backupStatus) {
                    val d = client().c2Post(
                        mapOf("passphrase" to passphrase),
                        "backups", id, "encrypt")
                    @Suppress("UNCHECKED_CAST")
                    val backup = d["backup"] as? Map<String, Any?>
                    encryptedSha = backup?.get("encrypted_sha256")
                        as? String
                    encryptedName = backup?.get("encrypted_filename")
                        as? String
                    "Cifrado y verificado en el servidor: $encryptedName. " +
                        "Ahora descárgalo fuera con el botón siguiente."
                }
            }
        })
        backupCard.addView(activity.secondaryButton(
            "Descargar paquete cifrado (.rdbk)") {
            val id = readyBackupId
            val name = encryptedName
            if (id == null || name == null) {
                backupStatus.text = "No hay paquete cifrado listo: " +
                    "ver estado y cifrar primero."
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
                backupStatus.text = "Ver estado primero: hace falta " +
                    "un paquete listo para simular."
            } else run(backupStatus) {
                val d = client().c2Post(
                    emptyMap(), "backups", id, "restore-dry-run")
                "Dry-run: verificado=${d["verified"]} · " +
                    "${d["files"]} archivos · ya presentes " +
                    "${d["already_present"]} · se crearían " +
                    "${d["would_create"]}. Datos reales intactos. " +
                    "${d["next_step"]}"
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
        devicesCard.addView(activity.secondaryButton(
            "Publicar filtros de este dispositivo") {
            run(devicesStatus) {
                val filters = settings.uploadFilters
                val summary = DeviceProfileLogic.filterSummary(
                    mode = filters.folderMode.name.lowercase(),
                    folderCount = filters.includedFolders.size +
                        filters.excludedFolders.size,
                    categories = FormatCategory.values()
                        .filter { filters.categoryEnabled(it) }
                        .map { it.name.lowercase() },
                    autoUpload = true)
                val d = client().c2Put(
                    mapOf("filter_summary" to summary,
                        "target_folder" to ""),
                    "devices", "me", "profile")
                "Perfil publicado para este dispositivo: " +
                    "${d["device_id"]}. Los filtros locales no han " +
                    "cambiado; esto solo los hace visibles."
            }
        })
        devicesCard.addView(activity.secondaryButton(
            "Ver mi perfil de dispositivo") {
            run(devicesStatus) {
                val d = client().c2Get("devices", "me", "profile")
                @Suppress("UNCHECKED_CAST")
                val profile = d["profile"] as? Map<String, Any?>
                "Dispositivo ${d["device_id"] ?: "—"} · filtros " +
                    "${profile?.get("filter_summary")} · álbum " +
                    "destino ${profile?.get("target_album_id") ?: "—"}"
            }
        })
        devicesParent.addView(devicesCard)

        // ---- Personas (desactivado) ----
        peopleParent.addView(activity.sectionTitle("Personas"))
        val peopleCard = activity.card()
        val peopleStatus = activity.caption(PeopleLogic.EXPLANATION)
        peopleCard.addView(peopleStatus)
        peopleCard.addView(activity.secondaryButton(
            "Ver estado en el servidor") {
            run(peopleStatus) {
                val d = client().c2Get("people", "status")
                "Activado=${d["enabled"]} · disponible=" +
                    "${d["available"]} · plantillas guardadas=" +
                    "${d["templates_stored"]}. ${d["reason"]}"
            }
        })
        peopleCard.addView(activity.dangerButton(
            "Borrar datos de personas") {
            AlertDialog.Builder(activity)
                .setTitle("Borrar datos de personas")
                .setMessage(
                    "Se borra cualquier dato de personas/caras y " +
                        "queda desactivado. Hoy no hay plantillas, " +
                        "pero el borrado es total e idempotente.")
                .setPositiveButton("Borrar") { _, _ ->
                    run(peopleStatus) {
                        client().c2Delete("people", "data")
                        "Datos de personas borrados; sigue desactivado."
                    }
                }
                .setNegativeButton("Cancelar", null).showTranslated()
        })
        peopleParent.addView(peopleCard)
    }
}

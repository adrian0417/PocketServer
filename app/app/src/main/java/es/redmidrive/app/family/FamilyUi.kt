package es.redmidrive.app.family

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.sharing.QrCode
import kotlin.concurrent.thread

/**
 * Sección Familia en Ajustes (v1.44.0): usuarios, espacios,
 * álbum compartido, permisos carpeta/álbum/servicio, invitación
 * QR de un solo uso, revocación, cuotas, auditoría y acceso
 * fuera de casa honesto (VPN propia, sin relay ni router).
 * La gestión exige ser admin (Adrian); un miembro ve su espacio,
 * lo compartido con él y sus servicios.
 */
class FamilyUi(
    private val activity: Activity,
    private val repository: GalleryRepository,
    private val toast: (String) -> Unit,
    private val onAcceptInvite: (String) -> Unit = {}
) {
    private lateinit var statusView: TextView
    private lateinit var container: LinearLayout
    @Volatile private var busy = false
    @Volatile private var overview: FamilyOverview? = null
    // Selectores cíclicos de concesión de permisos.
    private var grantUserId = ""
    private var grantType = "album"
    private var grantTargetId = ""
    private var grantPermission = "edit"

    fun build(): View = with(activity) {
        val card = card()
        card.addView(label(
            "Familia y permisos", 15f, bold = true, topMarginDp = 0))
        statusView = label(
            "Cargando familia…", 14f, topMarginDp = 6)
        card.addView(statusView)
        card.addView(caption(
            "Cada familiar entra con su propio usuario y token de " +
                "dispositivo revocable (invitación QR de un solo " +
                "uso): nunca compartas la frase maestra. Lo personal " +
                "de cada uno no lo ven los demás; lo familiar y los " +
                "álbumes/carpetas/servicios concedidos, sí."))
        container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(container)
        card.addView(secondaryButton(
            "Tengo una invitación…") { askAcceptInvite() })
        card.addView(secondaryButton(
            "Actualizar familia", R.drawable.ic_refresh) { refresh() })
        card
    }

    fun refresh() {
        if (busy) return
        busy = true
        thread {
            try {
                val parsed = FamilyOverview.fromMap(
                    repository.familyOverview())
                val files = try {
                    @Suppress("UNCHECKED_CAST")
                    (repository.familyFiles()["files"] as? List<*>)
                        ?.filterIsInstance<Map<String, Any?>>()
                        ?.map { it["name"] as? String ?: "" }
                        ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
                overview = parsed
                activity.runOnUiThread { render(parsed, files) }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    statusView.text = "Familia no disponible: " +
                        (e.message ?: "error") +
                        " (¿servidor anterior a 1.31.0?)"
                }
            } finally {
                busy = false
            }
        }
    }

    private fun render(overview: FamilyOverview, files: List<String>) =
        with(activity) {
            statusView.text = FamilyLogic.summary(overview)
            container.removeAllViews()
            container.addView(label(
                "Usuarios", 15f, bold = true, topMarginDp = 12))
            for (user in overview.users) {
                container.addView(caption(
                    FamilyLogic.userSummary(user)))
                if (overview.isAdmin && user.role != "admin") {
                    container.addView(secondaryButton(
                        "Invitar a ${user.name} con QR") {
                        runAction("Creando invitación…") {
                            val invite = repository.familyInvite(user.id)
                            val qr = invite["qr_text"] as? String ?: ""
                            activity.runOnUiThread { showInvite(user, qr) }
                        }
                    })
                    container.addView(secondaryButton(
                        if (user.disabled) {
                            "Reactivar a ${user.name}"
                        } else {
                            "Deshabilitar a ${user.name}"
                        }) {
                        runAction("Actualizando usuario…") {
                            repository.familyUpdateUser(
                                user.id,
                                mapOf("disabled" to !user.disabled))
                        }
                    })
                    container.addView(dangerButton(
                        "Revocar dispositivos de ${user.name}") {
                        confirm(
                            "Revocar dispositivos",
                            "Todos los móviles de ${user.name} " +
                                "perderán acceso al instante. Sus " +
                                "archivos no se borran.") {
                            runAction("Revocando…") {
                                repository.familyRevokeDevices(user.id)
                            }
                        }
                    })
                }
            }
            if (overview.isAdmin) {
                container.addView(primaryButton(
                    "Añadir familiar", R.drawable.ic_check) {
                    askNewUser()
                })
                container.addView(secondaryButton(
                    "Crear álbum compartido familiar") {
                    askSharedAlbum(overview)
                })
            }
            container.addView(label(
                "Espacios", 15f, bold = true, topMarginDp = 16))
            for (space in overview.spaces) {
                container.addView(caption(
                    "${space.name} (${space.kind}) · " +
                        "${space.files} archivos · tú: " +
                        FamilyLogic.permissionLabel(
                            space.myPermission) +
                        if (space.members.isNotEmpty()) {
                            " · " + space.members.joinToString(", ")
                        } else {
                            ""
                        }))
            }
            container.addView(label(
                "Tus servicios", 15f, bold = true, topMarginDp = 16))
            container.addView(caption(
                overview.services.joinToString(" · ") {
                    "${it.first}: " +
                        FamilyLogic.permissionLabel(it.second)
                }))
            if (overview.isAdmin) {
                renderGrant(overview)
            }
            container.addView(label(
                "Archivos que puedes ver", 15f, bold = true,
                topMarginDp = 16))
            container.addView(caption(
                if (files.isEmpty()) {
                    "Ninguno todavía en tu espacio ni compartido " +
                        "contigo."
                } else {
                    files.take(20).joinToString(", ") +
                        if (files.size > 20) {
                            "… (${files.size} en total)"
                        } else {
                            ""
                        }
                }))
            container.addView(label(
                "Fuera de casa", 15f, bold = true, topMarginDp = 16))
            container.addView(caption(
                "Modo: " + FamilyLogic.remoteLabel(
                    overview.remoteMode) +
                    if (overview.remoteEndpoint.isNotEmpty()) {
                        " · ${overview.remoteEndpoint}"
                    } else {
                        ""
                    } +
                    ". Sin abrir el router no hay acceso externo sin " +
                    "una VPN propia (Tailscale o WireGuard tuyo): el " +
                    "túnel cifra el HTTP de casa. No hay relay " +
                    "público de NestStore y no se promete; nunca " +
                    "expongas el puerto HTTP a internet."))
            if (overview.isAdmin) {
                container.addView(secondaryButton(
                    "Cambiar modo fuera de casa…") {
                    askRemote(overview)
                })
            }
            if (overview.auditEvents.isNotEmpty()) {
                container.addView(label(
                    "Auditoría reciente", 15f, bold = true,
                    topMarginDp = 16))
                container.addView(caption(
                    overview.auditEvents.take(12)
                        .joinToString(" · ")))
            }
        }

    private fun renderGrant(overview: FamilyOverview) = with(activity) {
        val members = overview.users.filter { it.role != "admin" }
        if (members.isEmpty()) return@with
        if (grantUserId.isEmpty() ||
            members.none { it.id == grantUserId }) {
            grantUserId = members.first().id
        }
        val targets: List<Pair<String, String>> = when (grantType) {
            "folder" -> overview.catalogFolders
            "service" -> listOf(
                "notas" to "Notas", "musica" to "Música",
                "documentos" to "Documentos",
                "sensores" to "Sensores", "copias" to "Copias")
            "space" -> overview.spaces.map { it.id to it.name }
            else -> overview.catalogAlbums
        }
        if (targets.isNotEmpty() &&
            targets.none { it.first == grantTargetId }) {
            grantTargetId = targets.first().first
        }
        val userName = members.firstOrNull { it.id == grantUserId }
            ?.name ?: "?"
        val targetName = targets.firstOrNull {
            it.first == grantTargetId
        }?.second ?: "(sin objetivos)"
        container.addView(label(
            "Conceder permiso", 15f, bold = true, topMarginDp = 16))
        container.addView(caption(
            "Toca para cambiar: usuario, tipo, objetivo y permiso. " +
                "«Sin acceso» deniega aunque el espacio lo permita."))
        container.addView(secondaryButton("Usuario: $userName") {
            grantUserId = FamilyLogic.next(
                grantUserId, members.map { it.id })
            refresh()
        })
        container.addView(secondaryButton("Tipo: $grantType") {
            grantType = FamilyLogic.next(
                grantType,
                listOf("album", "folder", "service", "space"))
            grantTargetId = ""
            refresh()
        })
        container.addView(secondaryButton("Objetivo: $targetName") {
            if (targets.isNotEmpty()) {
                grantTargetId = FamilyLogic.next(
                    grantTargetId, targets.map { it.first })
            }
            refresh()
        })
        container.addView(secondaryButton(
            "Permiso: " +
                FamilyLogic.permissionLabel(grantPermission)) {
            grantPermission = FamilyLogic.next(
                grantPermission, FamilyLogic.permissions)
            refresh()
        })
        container.addView(primaryButton(
            "Aplicar permiso", R.drawable.ic_check) {
            if (grantTargetId.isEmpty()) {
                toast("No hay objetivo de ese tipo todavía")
            } else if (grantType == "space") {
                runAction("Aplicando permiso…") {
                    repository.familySetSpaceMember(
                        grantTargetId, grantUserId, grantPermission)
                }
            } else {
                runAction("Aplicando permiso…") {
                    repository.familySetPermission(
                        grantUserId, grantType, grantTargetId,
                        grantPermission)
                }
            }
        })
    }

    private fun askAcceptInvite() {
        val input = EditText(activity).apply {
            hint = "Pega el texto neststore://invite?…"
            setSingleLine(false)
        }
        AlertDialog.Builder(activity)
            .setTitle("Aceptar invitación familiar")
            .setMessage(
                "Este móvil quedará emparejado como tu usuario, " +
                    "sin frase maestra. La invitación es de un " +
                    "solo uso.")
            .setView(input)
            .setPositiveButton("Aceptar") { _, _ ->
                val text = input.text.toString().trim()
                if (FamilyLogic.parseInvite(text) == null) {
                    toast("Ese texto no es una invitación válida")
                } else {
                    onAcceptInvite(text)
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun runAction(message: String, action: () -> Unit) {
        if (busy) return
        busy = true
        toast(message)
        thread {
            try {
                action()
                activity.runOnUiThread { toast("Hecho") }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    toast("Error: " + (e.message ?: "desconocido"))
                }
            } finally {
                busy = false
                refresh()
            }
        }
    }

    private fun confirm(title: String, body: String,
                        action: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(title).setMessage(body)
            .setPositiveButton("Sí") { _, _ -> action() }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun askNewUser() {
        val name = EditText(activity).apply { hint = "Nombre" }
        val quota = EditText(activity).apply {
            hint = "Cuota en GB (vacío = sin cuota)"
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(name); addView(quota)
        }
        AlertDialog.Builder(activity)
            .setTitle("Añadir familiar")
            .setMessage(
                "Se crea su espacio personal. Después invítalo " +
                    "con QR: su móvil quedará emparejado como él, " +
                    "sin frase maestra.")
            .setView(box)
            .setPositiveButton("Crear") { _, _ ->
                val clean = name.text.toString().trim()
                if (clean.isEmpty()) {
                    toast("Escribe un nombre")
                } else {
                    runAction("Creando usuario…") {
                        repository.familyCreateUser(
                            clean,
                            FamilyLogic.parseQuotaGb(
                                quota.text.toString()))
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun askSharedAlbum(overview: FamilyOverview) {
        val name = EditText(activity).apply {
            hint = "Nombre del álbum"
            setText("Familia")
        }
        AlertDialog.Builder(activity)
            .setTitle("Álbum compartido familiar")
            .setMessage(
                "Todos los familiares podrán ver y añadir fotos " +
                    "a este álbum del espacio Familia.")
            .setView(name)
            .setPositiveButton("Crear") { _, _ ->
                val clean = name.text.toString().trim()
                if (clean.isNotEmpty()) {
                    runAction("Creando álbum compartido…") {
                        repository.familySharedAlbum(
                            clean,
                            overview.users
                                .filter { it.role != "admin" }
                                .map { it.id })
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun askRemote(overview: FamilyOverview) {
        val modes = FamilyLogic.remoteModes
        val labels = modes.map { FamilyLogic.remoteLabel(it) }
            .toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Fuera de casa")
            .setItems(labels) { _, which ->
                val mode = modes[which]
                if (mode == "off") {
                    runAction("Guardando…") {
                        repository.familySetRemote("off", "")
                    }
                } else {
                    val endpoint = EditText(activity).apply {
                        hint = if (mode == "tailscale") {
                            "IP 100.x o nombre MagicDNS del servidor"
                        } else {
                            "IP/host del servidor en tu WireGuard"
                        }
                        setText(overview.remoteEndpoint)
                    }
                    AlertDialog.Builder(activity)
                        .setTitle(FamilyLogic.remoteLabel(mode))
                        .setMessage(
                            "Instala tu VPN en el móvil servidor y " +
                                "en cada móvil familiar. Fuera de " +
                                "casa, la URL de NestStore será esta " +
                                "dirección del túnel. NestStore no " +
                                "crea cuentas ni claves VPN.")
                        .setView(endpoint)
                        .setPositiveButton("Guardar") { _, _ ->
                            runAction("Guardando…") {
                                repository.familySetRemote(
                                    mode,
                                    endpoint.text.toString().trim())
                            }
                        }
                        .setNegativeButton("Cancelar", null)
                        .showTranslated()
                }
            }
            .setNegativeButton("Cancelar", null)
            .showTranslated()
    }

    private fun showInvite(user: FamilyUser, qrText: String) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        qrView(qrText)?.let { box.addView(it) }
        box.addView(TextView(activity).apply {
            text = qrText
            setTextIsSelectable(true)
        })
        AlertDialog.Builder(activity)
            .setTitle("Invitación para ${user.name}")
            .setMessage(
                "Que lo escanee o pegue en su app NestStore. Un " +
                    "solo uso, caduca en 72 h y no contiene la " +
                    "frase maestra.")
            .setView(box)
            .setPositiveButton("Cerrar", null)
            .showTranslated()
    }

    private fun qrView(text: String): ImageView? {
        val matrix = try {
            QrCode.encode(text)
        } catch (e: Throwable) {
            return null
        }
        val quiet = 4
        val modules = matrix.size + quiet * 2
        val bitmap = Bitmap.createBitmap(
            modules, modules, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(modules * modules) { Color.WHITE }
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (matrix.dark(x, y)) {
                    pixels[(y + quiet) * modules + x + quiet] =
                        Color.BLACK
                }
            }
        }
        bitmap.setPixels(pixels, 0, modules, 0, 0, modules, modules)
        return ImageView(activity).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            contentDescription = "QR de invitación familiar"
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(240), activity.dp(240)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
    }
}

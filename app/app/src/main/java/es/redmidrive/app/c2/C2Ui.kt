package es.redmidrive.app.c2

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.R
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.sectionTitle
import es.redmidrive.app.UiKit.switchRow
import es.redmidrive.app.offline.OfflineCache
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.i18n.LangPref

/**
 * Sección Ajustes del bloque C2 (v1.26.0): Lugares opt-in, sync
 * selectiva, invitados LAN, tema CSV, accesibilidad y avisos.
 * Todo contra servidor 1.20.0; contra uno anterior cada acción
 * muestra el error sin romper Ajustes.
 */
object C2Ui {

    /**
     * [parent] es el destino por defecto; en v1.30.0 cada bloque va
     * a su scaffold de Ajustes (lugares→Análisis, selectiva→
     * Sincronización, invitados→Seguridad, tema→Galería) sin
     * duplicar controles.
     */
    fun build(
        activity: Activity,
        parent: LinearLayout,
        settings: Settings,
        repository: GalleryRepository,
        onImportTheme: () -> Unit,
        onRecreate: () -> Unit,
        placesParent: LinearLayout = parent,
        selectiveParent: LinearLayout = parent,
        guestsParent: LinearLayout = parent,
        miscParent: LinearLayout = parent
    ) {
        fun toast(msg: String) = activity.runOnUiThread {
            Toast.makeText(activity, es.redmidrive.app.UiKit.tr(msg), Toast.LENGTH_LONG).show()
        }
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

        // ---- Lugares (opt-in explícito) ----
        placesParent.addView(activity.sectionTitle("Lugares (opt-in)"))
        val places = activity.card()
        val placesStatus = activity.caption(
            "Apagado por defecto. Si lo activas, el servidor lee el GPS " +
                "EXIF de tus fotos ya subidas y guarda solo la zona " +
                "redondeada (~111 m), sin tiles online. La ubicación " +
                "no viaja en enlaces compartidos ni en copias de " +
                "seguridad. Desactivarlo borra todas las ubicaciones.")
        places.addView(placesStatus)
        places.addView(activity.secondaryButton(
            "Ver estado y zonas", R.drawable.ic_gallery) {
            run(placesStatus) {
                val st = client().c2Get("locations", "status")
                if (st["enabled"] != true) {
                    "Lugares desactivado. ${st["located_files"]} " +
                        "ubicaciones guardadas."
                } else {
                    val cl = client().c2Get("locations", "clusters")
                    @Suppress("UNCHECKED_CAST")
                    val clusters = cl["clusters"] as? List<Map<String, Any?>>
                        ?: emptyList()
                    if (clusters.isEmpty()) {
                        "Activado, aún sin zonas. Pulsa «Buscar GPS " +
                            "en mis fotos»."
                    } else clusters.take(20).joinToString("\n") { c ->
                        "• Zona ${c["lat"]}, ${c["lon"]}: " +
                            "${(c["file_count"] as? Number)?.toLong()} fotos"
                    } + "\nSin mapa online: abre una zona en tu app " +
                        "de mapas solo si tú lo decides."
                }
            }
        })
        places.addView(activity.primaryButton(
            "Activar Lugares y buscar GPS", R.drawable.ic_check) {
            AlertDialog.Builder(activity)
                .setTitle("Activar Lugares")
                .setMessage(
                    "Se guardará la zona redondeada (~111 m) de las " +
                        "fotos con GPS EXIF, solo en tu NestStore. No " +
                        "viaja en compartidos ni en copias. Puedes " +
                        "desactivarlo y borrar todo cuando quieras.")
                .setPositiveButton("Activar") { _, _ ->
                    run(placesStatus) {
                        client().c2Post(mapOf("enabled" to true),
                            "locations", "settings")
                        val scan = client().c2Post(
                            mapOf("limit" to 500), "locations", "scan")
                        "Activado. Revisadas ${scan["scanned"]} fotos, " +
                            "${scan["stored"]} con GPS, " +
                            "${scan["without_gps"]} sin GPS. " +
                            "Pulsa «Ver estado y zonas»."
                    }
                }
                .setNegativeButton("Cancelar", null).showTranslated()
        })
        places.addView(activity.secondaryButton(
            "Buscar GPS en más fotos") {
            run(placesStatus) {
                val scan = client().c2Post(mapOf("limit" to 500),
                    "locations", "scan")
                "Revisadas ${scan["scanned"]}, nuevas con GPS " +
                    "${scan["stored"]}, sin GPS ${scan["without_gps"]}."
            }
        })
        places.addView(activity.dangerButton(
            "Desactivar y borrar ubicaciones") {
            AlertDialog.Builder(activity)
                .setTitle("Borrar ubicaciones")
                .setMessage("Se desactivará Lugares y se borrarán " +
                    "todas las zonas guardadas. Las fotos no se tocan.")
                .setPositiveButton("Borrar") { _, _ ->
                    run(placesStatus) {
                        val out = client().c2Post(
                            mapOf("enabled" to false),
                            "locations", "settings")
                        "Desactivado. Ubicaciones borradas: " +
                            "${out["deleted_locations"]}."
                    }
                }
                .setNegativeButton("Cancelar", null).showTranslated()
        })
        placesParent.addView(places)

        // ---- Sincronización selectiva ----
        selectiveParent.addView(activity.sectionTitle("Sincronización selectiva"))
        val selective = activity.card()
        val selectiveStatus = activity.caption(
            settings.selectiveLastSummary.ifBlank {
                "Fija carpetas o álbumes para tenerlos sin conexión " +
                    "en este teléfono. Solo descarga, con cuota y " +
                    "Wi-Fi; nunca borra de NestStore."
            })
        selective.addView(selectiveStatus)
        selective.addView(activity.secondaryButton(
            "Ver fijados y estado", R.drawable.ic_sync) {
            run(selectiveStatus) {
                val man = client().c2Get("sync", "selective", "manifest")
                @Suppress("UNCHECKED_CAST")
                val pins = man["pins"] as? List<Map<String, Any?>>
                    ?: emptyList()
                if (pins.isEmpty()) "Sin carpetas/álbumes fijados."
                else pins.joinToString("\n") {
                    "• ${it["target_type"]} ${it["target_id"]} · cuota " +
                        UiKit.formatBytes(
                            (it["quota_bytes"] as? Number)?.toLong() ?: 0)
                } + "\nArchivos en plan: " +
                    "${(man["files"] as? List<*>)?.size ?: 0}, fuera " +
                    "por cuota: ${man["excluded_over_quota"]}."
            }
        })
        selective.addView(activity.primaryButton(
            "Fijar carpeta o álbum…", R.drawable.ic_folder) {
            thread {
                runCatching {
                    val folders = client().listFolders()
                    val albums = client().listAlbums()
                    val options = folders.map {
                        Triple("folder", it.id, "Carpeta: ${it.path}")
                    } + albums.map {
                        Triple("album", it.id, "Álbum: ${it.name}")
                    }
                    activity.runOnUiThread {
                        if (options.isEmpty()) {
                            toast("No hay carpetas ni álbumes.")
                            return@runOnUiThread
                        }
                        AlertDialog.Builder(activity)
                            .setTitle("Fijar para offline")
                            .setItems(options.map { it.third }
                                .toTypedArray()) { _, which ->
                                val (type, id, labelText) = options[which]
                                val quotas = SelectiveSyncLogic.QUOTAS
                                AlertDialog.Builder(activity)
                                    .setTitle("Cuota para $labelText")
                                    .setItems(quotas.map {
                                        UiKit.formatBytes(it)
                                    }.toTypedArray()) { _, q ->
                                        run(selectiveStatus) {
                                            client().c2Put(mapOf(
                                                "target_type" to type,
                                                "target_id" to id,
                                                "quota_bytes" to quotas[q],
                                                "wifi_only" to true),
                                                "sync", "selective", "pins")
                                            "Fijado $labelText con cuota " +
                                                UiKit.formatBytes(
                                                    quotas[q]) +
                                                " (solo Wi-Fi). Pulsa " +
                                                "«Descargar fijados»."
                                        }
                                    }.showTranslated()
                            }.showTranslated()
                    }
                }.onFailure { toast("Error: ${it.message}") }
            }
        })
        selective.addView(activity.secondaryButton(
            "Descargar fijados ahora", R.drawable.ic_download) {
            run(selectiveStatus) {
                val man = client().c2Get("sync", "selective", "manifest")
                @Suppress("UNCHECKED_CAST")
                val raw = man["files"] as? List<Map<String, Any?>>
                    ?: emptyList()
                val files = raw.mapNotNull {
                    runCatching { DriveFile.fromMap(it) }.getOrNull()
                }
                val quota = (man["quota_bytes"] as? Number)?.toLong()
                    ?: 0L
                if (files.isEmpty() || quota <= 0) {
                    "Nada fijado o sin cuota."
                } else {
                    val summary = OfflineCache(activity).syncFiles(
                        activity, repository, files, quota,
                        wifiOnly = man["wifi_only"] == true,
                        evictOthers = false, markExplicit = true)
                    val text = "Offline: ${summary.entries} archivos, " +
                        UiKit.formatBytes(summary.bytes) +
                        " (descargados ${summary.downloaded}, " +
                        "omitidos ${summary.skipped})."
                    settings.selectiveLastSummary = text
                    StatusWidget.refresh(activity)
                    text
                }
            }
        })
        selective.addView(activity.secondaryButton(
            "Quitar todos los fijados") {
            run(selectiveStatus) {
                val pins = client().c2Get("sync", "selective", "pins")
                @Suppress("UNCHECKED_CAST")
                val list = pins["pins"] as? List<Map<String, Any?>>
                    ?: emptyList()
                var removed = 0
                for (pin in list) {
                    client().c2Delete("sync", "selective", "pins",
                        pin["target_type"].toString(),
                        pin["target_id"].toString())
                    removed++
                }
                settings.selectiveLastSummary =
                    "Sin fijados (la caché local se conserva)."
                "Fijados eliminados: $removed. La caché local no " +
                    "se ha borrado."
            }
        })
        selectiveParent.addView(selective)

        // ---- Invitados LAN ----
        guestsParent.addView(activity.sectionTitle("Invitados en tu Wi-Fi"))
        val guests = activity.card()
        val guestStatus = activity.caption(
            "Acceso temporal a UNA carpeta o álbum, sin frase " +
                "maestra: ver, subir o editar, con caducidad y " +
                "revocación. Solo dentro de tu Wi-Fi; no se abre " +
                "el router.")
        guests.addView(guestStatus)
        guests.addView(activity.primaryButton(
            "Crear invitado…", R.drawable.ic_share) {
            thread {
                runCatching {
                    val folders = client().listFolders()
                    val albums = client().listAlbums()
                    val options = folders.map {
                        Triple("folder", it.id, "Carpeta: ${it.path}")
                    } + albums.map {
                        Triple("album", it.id, "Álbum: ${it.name}")
                    }
                    activity.runOnUiThread {
                        AlertDialog.Builder(activity)
                            .setTitle("¿A qué accede?")
                            .setItems(options.map { it.third }
                                .toTypedArray()) { _, which ->
                                val (type, id, labelText) = options[which]
                                AlertDialog.Builder(activity)
                                    .setTitle("Permiso en $labelText")
                                    .setItems(GuestLogic.PERMISSIONS
                                        .map { it.second }
                                        .toTypedArray()) { _, p ->
                                        run(guestStatus) {
                                            val out = client().c2Post(
                                                mapOf(
                                                    "name" to "Invitado",
                                                    "target_type" to type,
                                                    "target_id" to id,
                                                    "permission" to
                                                        GuestLogic
                                                            .PERMISSIONS[p]
                                                            .first,
                                                    "expires_days" to 7),
                                                "guests")
                                            val token = out["token"]
                                                .toString()
                                            activity.runOnUiThread {
                                                AlertDialog.Builder(activity)
                                                    .setTitle(
                                                        "Token de invitado")
                                                    .setMessage(
                                                        "Visible una " +
                                                        "sola vez. En " +
                                                        "la misma " +
                                                        "Wi-Fi, con " +
                                                        "cabecera " +
                                                        "Authorization: " +
                                                        "Bearer …\n\n" +
                                                        token)
                                                    .setPositiveButton(
                                                        "Entendido", null)
                                                    .showTranslated()
                                            }
                                            "Invitado creado para " +
                                                "$labelText " +
                                                "(${GuestLogic.PERMISSIONS[p].second}, 7 días)."
                                        }
                                    }.showTranslated()
                            }.showTranslated()
                    }
                }.onFailure { toast("Error: ${it.message}") }
            }
        })
        guests.addView(activity.secondaryButton(
            "Ver invitados y revocar…") {
            thread {
                runCatching {
                    val out = client().c2Get("guests")
                    @Suppress("UNCHECKED_CAST")
                    val list = out["guests"] as? List<Map<String, Any?>>
                        ?: emptyList()
                    activity.runOnUiThread {
                        if (list.isEmpty()) {
                            guestStatus.text = "Sin invitados."
                            return@runOnUiThread
                        }
                        val labels = list.map {
                            "${it["name"]} · ${it["target_name"]} · " +
                                GuestLogic.label(
                                    it["permission"].toString()) +
                                if (it["revoked_at"] != null)
                                    " · revocado" else ""
                        }
                        AlertDialog.Builder(activity)
                            .setTitle("Invitados (toca para revocar)")
                            .setItems(labels.toTypedArray()) { _, which ->
                                val id = list[which]["id"].toString()
                                run(guestStatus) {
                                    client().c2Post(emptyMap(),
                                        "guests", id, "revoke")
                                    "Invitado revocado al instante."
                                }
                            }.showTranslated()
                    }
                }.onFailure { toast("Error: ${it.message}") }
            }
        })
        guestsParent.addView(guests)

        // ---- Tema CSV + accesibilidad + avisos ----
        miscParent.addView(activity.sectionTitle(
            I18n.t("settings.theme_a11y")))
        val misc = activity.card()
        // Idioma Sistema/Español/English persistente (v1.37.0):
        // recrea la actividad para aplicar locale + catálogo.
        misc.addView(activity.label(
            I18n.t("language.title"), 15f, bold = true,
            topMarginDp = 0))
        misc.addView(activity.caption(I18n.t("language.help")))
        for ((pref, label) in listOf(
            LangPref.SYSTEM to I18n.t("language.system"),
            LangPref.ES to "Español",
            LangPref.EN to "English"
        )) {
            val selected = settings.languagePreference == pref
            val button = activity.secondaryButton(
                if (selected) "✓ $label" else label) {
                if (settings.languagePreference != pref) {
                    settings.languagePreference = pref
                    I18n.current = I18n.resolve(pref,
                        activity.resources.configuration
                            .locales[0]?.language)
                    ShortcutsC2.install(activity)
                    StatusWidget.refresh(activity)
                    onRecreate()
                }
            }
            button.contentDescription = I18n.a11yLabel(label,
                if (selected) I18n.t("a11y.selected")
                else I18n.t("a11y.not_selected"))
            misc.addView(button)
        }
        misc.addView(activity.label(
            if (settings.customThemeCsv.isBlank())
                "Tema: paletas Aurora integradas."
            else "Tema: CSV importado activo (con fallback seguro).",
            15f, bold = true, topMarginDp = 0))
        misc.addView(activity.secondaryButton(
            "Importar tema CSV…", R.drawable.ic_upload) {
            onImportTheme()
        })
        if (settings.customThemeCsv.isNotBlank()) {
            misc.addView(activity.secondaryButton(
                "Restaurar tema de fábrica") {
                settings.customThemeCsv = ""
                es.redmidrive.app.UiKit.reloadTheme(activity)
                onRecreate()
            })
        }
        val fontScale = activity.resources.configuration.fontScale
        misc.addView(activity.caption(
            AccessibilityLogic.describe(
                settings.highContrast, fontScale)))
        val contrastSwitch = Switch(activity).apply {
            isChecked = settings.highContrast
            contentDescription = I18n.t("a11y.high_contrast")
            setOnCheckedChangeListener { _, checked ->
                settings.highContrast = checked
                onRecreate()
            }
        }
        misc.addView(activity.switchRow(
            I18n.t("a11y.high_contrast"),
            "Texto secundario y bordes al máximo contraste.",
            contrastSwitch))
        val notifSwitch = Switch(activity).apply {
            isChecked = settings.smartNotifications
            contentDescription = I18n.t("settings.smart_notif")
            setOnCheckedChangeListener { _, checked ->
                settings.smartNotifications = checked
            }
        }
        misc.addView(activity.switchRow(
            I18n.t("settings.smart_notif"),
            "Solo accionables: sync atascada >24 h, poco espacio, " +
                "copia lista o enlace a punto de expirar. Sin nube.",
            notifSwitch))
        misc.addView(activity.caption(
            I18n.t("settings.widget_hint")))
        miscParent.addView(misc)
    }

    /** Preview de tema importado antes de aplicar (contraste/fallback). */
    fun previewTheme(
        activity: Activity, settings: Settings, csv: String,
        onRecreate: () -> Unit
    ) {
        val preview = ThemeImportLogic.preview(
            csv, settings.themePalette)
        val message = preview.summary + if (
            preview.diagnostics.isEmpty()) "" else
            "\n\n" + preview.diagnostics.take(8).joinToString("\n")
        val builder = AlertDialog.Builder(activity)
            .setTitle("Previsualización del tema")
            .setMessage(message)
            .setNegativeButton("Cancelar", null)
        if (preview.ok) {
            builder.setPositiveButton("Aplicar tema") { _, _ ->
                settings.customThemeCsv = csv
                es.redmidrive.app.UiKit.reloadTheme(activity)
                onRecreate()
            }
        }
        builder.showTranslated()
    }

    /** Abrir zona en mapas: solo acción explícita de Adrian. */
    fun openInMaps(activity: Activity, lat: Double, lon: Double) {
        val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon")
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }
}

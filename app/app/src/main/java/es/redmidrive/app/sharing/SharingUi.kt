package es.redmidrive.app.sharing

import es.redmidrive.app.showTranslated
import es.redmidrive.app.R

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import es.redmidrive.app.UiKit.actionRow
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.card
import es.redmidrive.app.UiKit.dangerButton
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.formatBytes
import es.redmidrive.app.UiKit.formatDate
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.noticeCard
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.rowButton
import es.redmidrive.app.UiKit.secondaryButton
import es.redmidrive.app.UiKit.segmentedOption
import kotlin.concurrent.thread
import es.redmidrive.app.CrashLog
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiLogic

/**
 * Diálogos de compartir temporal reutilizables desde detalle de
 * archivo, menú de carpeta/álbum y Ajustes → Compartidos. Tokens
 * Aurora, responsive (opciones apiladas en ancho estrecho/fuente
 * grande) y QR generado localmente sin dependencias.
 */
object SharingUi {

    fun promptShare(
        activity: Activity,
        repository: GalleryRepository,
        targetType: ShareTargetType,
        targetId: String,
        targetName: String
    ) {
        var expiry = ShareLogic.EXPIRY_OPTIONS[1].first // 1 hora
        var limit: Long? = null
        var busy = false
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4),
                activity.dp(20), activity.dp(8))
        }
        lateinit var dialog: AlertDialog
        fun rebuild() {
            content.removeAllViews()
            content.addView(activity.caption(
                "Enlace de solo descarga para «$targetName», válido " +
                    "solo en esta Wi-Fi. Cualquiera con el enlace podrá " +
                    "descargar hasta que caduque o lo revoques; no se " +
                    "muestra el resto del Drive y no hay que abrir " +
                    "puertos del router.",
                topMarginDp = 0))
            content.addView(activity.label(
                "Caducidad", 15f, bold = true, topMarginDp = 16))
            val expiryRow = LinearLayout(activity).apply {
                orientation = if (stackOptions(activity)) {
                    LinearLayout.VERTICAL
                } else LinearLayout.HORIZONTAL
            }
            for ((seconds, text) in ShareLogic.EXPIRY_OPTIONS) {
                val option = activity.segmentedOption(
                    text, seconds == expiry) {
                    expiry = seconds
                    rebuild()
                }
                option.layoutParams = optionParams(activity, expiryRow)
                option.isEnabled = !busy
                expiryRow.addView(option)
            }
            content.addView(expiryRow)
            content.addView(activity.label(
                "Límite de descargas", 15f, bold = true, topMarginDp = 16))
            val limitRow = LinearLayout(activity).apply {
                orientation = if (stackOptions(activity)) {
                    LinearLayout.VERTICAL
                } else LinearLayout.HORIZONTAL
            }
            for (optionLimit in ShareLogic.DOWNLOAD_LIMIT_OPTIONS) {
                val option = activity.segmentedOption(
                    ShareLogic.downloadLimitLabel(optionLimit),
                    optionLimit == limit) {
                    limit = optionLimit
                    rebuild()
                }
                option.layoutParams = optionParams(activity, limitRow)
                option.isEnabled = !busy
                limitRow.addView(option)
            }
            content.addView(limitRow)
            content.addView(activity.primaryButton(
                if (busy) "Creando enlace…" else "Crear enlace",
                R.drawable.ic_share) {
                if (busy) return@primaryButton
                busy = true
                rebuild()
                thread {
                    try {
                        val (created, url) = repository.createShareLink(
                            targetType, targetId, expiry, limit)
                        ui(activity) {
                            dialog.dismiss()
                            showCreated(activity, repository, created, url)
                        }
                    } catch (e: Throwable) {
                        CrashLog.record(activity, "compartir temporal", e)
                        ui(activity) {
                            busy = false
                            rebuild()
                            toast(activity, UiLogic.friendlyError(e.message))
                        }
                    }
                }
            }.apply { isEnabled = !busy })
        }
        rebuild()
        dialog = AlertDialog.Builder(activity)
            .setTitle("Compartir temporal en esta Wi-Fi")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.showSafe(activity)
    }

    private fun showCreated(
        activity: Activity,
        repository: GalleryRepository,
        created: CreatedShare,
        url: String
    ) {
        val share = created.share
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4),
                activity.dp(20), activity.dp(8))
        }
        content.addView(activity.caption(
            "Escanea el QR desde otro móvil en la misma Wi-Fi o copia " +
                "el enlace. ${ShareLogic.expiryText(share, nowSec())} " +
                "(${formatDate(share.expiresAtSec)}).",
            topMarginDp = 0))
        qrView(activity, url)?.let { content.addView(it) }
        content.addView(activity.label(url, 14f, topMarginDp = 12).apply {
            setTextIsSelectable(true)
        })
        content.addView(activity.actionRow(listOf(
            activity.rowButton("Copiar enlace") {
                copyLink(activity, url)
            },
            activity.rowButton("Compartir…") {
                shareLink(activity, share.targetName, url)
            }
        )))
        lateinit var dialog: AlertDialog
        content.addView(activity.dangerButton("Revocar ahora") {
            confirmRevoke(activity, repository, share) {
                toast(activity, "Enlace revocado.")
                dialog.dismiss()
            }
        })
        dialog = AlertDialog.Builder(activity)
            .setTitle("Enlace temporal creado")
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton("Listo", null)
            .create()
        dialog.showSafe(activity)
    }

    /** Lista de compartidos con estados y revocación (Ajustes). */
    fun showShares(activity: Activity, repository: GalleryRepository) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4),
                activity.dp(20), activity.dp(8))
        }
        content.addView(activity.caption(
            "Cargando enlaces…", topMarginDp = 0))
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Compartidos temporales")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("Cerrar", null)
            .create()
        dialog.showSafe(activity)

        fun load() {
            thread {
                try {
                    val shares = repository.shares()
                    ui(activity) {
                        content.removeAllViews()
                        if (shares.isEmpty()) {
                            content.addView(activity.caption(
                                "Todavía no has creado enlaces temporales. " +
                                    "Comparte un archivo, carpeta o álbum " +
                                    "desde la galería.",
                                topMarginDp = 0))
                        }
                        for (share in shares) {
                            content.addView(shareCard(
                                activity, repository, share) { load() })
                        }
                        content.addView(activity.secondaryButton(
                            "Actualizar", R.drawable.ic_refresh) { load() })
                    }
                } catch (e: Throwable) {
                    CrashLog.record(activity, "compartidos", e)
                    ui(activity) {
                        content.removeAllViews()
                        content.addView(activity.noticeCard(
                            UiKit.NoticeKind.WARNING,
                            UiLogic.friendlyError(e.message)))
                        content.addView(activity.secondaryButton(
                            "Reintentar", R.drawable.ic_refresh) { load() })
                    }
                }
            }
        }
        load()
    }

    private fun shareCard(
        activity: Activity,
        repository: GalleryRepository,
        share: TemporaryShare,
        onChanged: () -> Unit
    ): LinearLayout {
        val card = activity.card(topMarginDp = 12)
        card.addView(activity.label(
            share.targetName.ifEmpty { "(sin nombre)" },
            15f, bold = true, topMarginDp = 0).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val sizeText = share.totalSize?.let { " · ${formatBytes(it)}" } ?: ""
        val countText = share.fileCount?.let {
            if (it == 1L) " · 1 archivo" else " · $it archivos"
        } ?: ""
        card.addView(activity.caption(
            "${share.targetType.label}$countText$sizeText · " +
                "${ShareLogic.statusLabel(share.status)} · " +
                "${ShareLogic.expiryText(share, nowSec())} · " +
                ShareLogic.downloadsText(share)))
        if (share.isActive) {
            card.addView(activity.dangerButton("Revocar enlace") {
                confirmRevoke(activity, repository, share, onChanged)
            })
        }
        return card
    }

    private fun confirmRevoke(
        activity: Activity,
        repository: GalleryRepository,
        share: TemporaryShare,
        onDone: () -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle("Revocar enlace")
            .setMessage(
                "El enlace de «${share.targetName}» dejará de funcionar " +
                    "inmediatamente, aunque no haya caducado.")
            .setPositiveButton("Revocar") { _, _ ->
                thread {
                    try {
                        repository.revokeShare(share)
                        ui(activity) { onDone() }
                    } catch (e: Throwable) {
                        CrashLog.record(activity, "revocar enlace", e)
                        ui(activity) {
                            toast(activity, UiLogic.friendlyError(e.message))
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .create()
            .showSafe(activity)
    }

    /** QR blanco/negro (contenido, no tema) con zona tranquila. */
    private fun qrView(activity: Activity, url: String): ImageView? {
        val matrix = try {
            QrCode.encode(url)
        } catch (e: Throwable) {
            CrashLog.record(activity, "qr compartir", e)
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
                    pixels[(y + quiet) * modules + x + quiet] = Color.BLACK
                }
            }
        }
        bitmap.setPixels(pixels, 0, modules, 0, 0, modules, modules)
        val screenDp = activity.resources.configuration.screenWidthDp
        val sizeDp = minOf(260, (screenDp - 80).coerceAtLeast(160))
        return ImageView(activity).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            contentDescription =
                "Código QR del enlace temporal, para escanear en la misma Wi-Fi"
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(sizeDp), activity.dp(sizeDp)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = activity.dp(12)
            }
        }
    }

    private fun copyLink(activity: Activity, url: String) {
        val clipboard = activity.getSystemService(
            Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Enlace temporal NestStore", url))
        toast(activity, "Enlace copiado.")
    }

    private fun shareLink(activity: Activity, name: String, url: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "NestStore: $name")
            putExtra(Intent.EXTRA_TEXT,
                "Descarga temporal en la Wi-Fi de casa: $url")
        }
        activity.startActivity(
            Intent.createChooser(intent, "Compartir enlace temporal"))
    }

    private fun stackOptions(activity: Activity): Boolean {
        val config = activity.resources.configuration
        return config.screenWidthDp < 420 || config.fontScale > 1.15f
    }

    private fun optionParams(
        activity: Activity, row: LinearLayout
    ): LinearLayout.LayoutParams =
        if (row.orientation == LinearLayout.VERTICAL) {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        } else {
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                topMargin = activity.dp(8)
                marginEnd = activity.dp(8)
            }
        }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000

    private fun ui(activity: Activity, block: () -> Unit) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, es.redmidrive.app.UiKit.tr(message), Toast.LENGTH_LONG).show()
    }

    private fun AlertDialog.showSafe(activity: Activity) {
        if (!activity.isFinishing && !activity.isDestroyed) showTranslated()
    }
}

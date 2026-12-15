package es.redmidrive.app.c2

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import es.redmidrive.app.MainActivity
import es.redmidrive.app.R
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.i18n.I18n

/**
 * Widgets/atajos/notificaciones (C2): solo estado LOCAL cacheado, sin
 * red ni polling contra el servidor. El widget se refresca al abrir la
 * app/completar sync (updateWidget) y el sistema cada pocas horas.
 */
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(
        context: Context, manager: AppWidgetManager, ids: IntArray
    ) {
        for (id in ids) updateOne(context, manager, id)
    }

    companion object {
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, StatusWidget::class.java))
            for (id in ids) updateOne(context, manager, id)
        }

        private fun updateOne(
            context: Context, manager: AppWidgetManager, id: Int
        ) {
            val settings = Settings(context)
            val locale = I18n.resolve(
                Settings.readLanguagePreference(context),
                context.resources.configuration.locales[0]?.language)
            val summary = settings.selectiveLastSummary
                .ifBlank { I18n.t("widget.open_sync", locale) }
            val views = RemoteViews(
                context.packageName, R.layout.widget_status)
            views.setTextViewText(R.id.widget_title, es.redmidrive.app.Brand.NAME)
            views.setContentDescription(
                R.id.widget_root,
                I18n.t("widget.description", locale))
            views.setTextViewText(R.id.widget_text, I18n.translateUiText(summary, locale))
            val intent = Intent(context, MainActivity::class.java)
                .putExtra("shortcut", "sync")
            val pending = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            manager.updateAppWidget(id, views)
        }
    }
}

object ShortcutsC2 {
    /**
     * Único mecanismo de atajos (long-press del icono): dinámicos,
     * localizados vía [I18n] e instalados al abrir la app y al
     * cambiar el idioma. Los estáticos de res/xml/shortcuts.xml
     * duplicaban Inicio/Buscar/Subir/Copias y quedan vacíos; el
     * manifiesto no cambia. «Buscar» abre Inicio y enfoca el
     * buscador global (MainActivity + ExperienceUi.focusSearch).
     */
    fun install(context: Context) {
        if (Build.VERSION.SDK_INT < 25) return
        val manager = context.getSystemService(ShortcutManager::class.java)
            ?: return
        fun shortcut(
            id: String, label: String, target: String, iconRes: Int
        ) = ShortcutInfo.Builder(context, id)
            .setShortLabel(label)
            .setLongLabel("${es.redmidrive.app.Brand.NAME}: $label")
            .setIcon(Icon.createWithResource(context, iconRes))
            .setIntent(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .putExtra("shortcut", target))
            .build()
        val locale = I18n.resolve(
            Settings.readLanguagePreference(context),
            context.resources.configuration.locales[0]?.language)
        runCatching {
            manager.dynamicShortcuts = listOf(
                shortcut(
                    "inicio", I18n.t("shortcut.home", locale),
                    "home", R.drawable.ic_gallery),
                shortcut(
                    "buscar", I18n.t("shortcut.search", locale),
                    "search", R.drawable.ic_search),
                shortcut(
                    "subir", I18n.t("shortcut.upload", locale),
                    "sync", R.drawable.ic_upload),
                shortcut(
                    "copias", I18n.t("shortcut.backups", locale),
                    "backups", R.drawable.ic_backup),
                shortcut(
                    "ajustes", I18n.t("shortcut.settings", locale),
                    "settings", R.drawable.ic_settings))
        }
    }
}

object SmartNotifications {
    private const val CHANNEL = "redmi_drive_alerts"

    /** Evalúa umbrales y notifica solo si cambió el conjunto (anti-spam). */
    fun evaluateAndNotify(
        context: Context,
        pendingUploads: Int,
        lastSyncMs: Long,
        serverFreeBytes: Long?,
        backupReady: Boolean,
        shareExpiringSoon: Boolean
    ) {
        val settings = Settings(context)
        val locale = I18n.resolve(
            Settings.readLanguagePreference(context),
            context.resources.configuration.locales[0]?.language)
        val alerts = NotificationLogic.evaluate(
            pendingUploads, lastSyncMs, System.currentTimeMillis(),
            serverFreeBytes, backupReady, shareExpiringSoon,
            settings.smartNotifications, locale)
        val key = NotificationLogic.key(alerts)
        if (key == settings.lastNotificationKey) return
        settings.lastNotificationKey = key
        if (alerts.isEmpty()) return
        val manager = context.getSystemService(
            NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, I18n.t("notif.channel_alerts", locale),
            NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = I18n.t("notif.channel_alerts_desc", locale)
        })
        for (alert in alerts) {
            val intent = Intent(context, MainActivity::class.java)
            val pending = PendingIntent.getActivity(
                context, alert.id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_sync)
                .setContentTitle(alert.title)
                .setContentText(alert.text)
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(alert.text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            runCatching {
                NotificationManagerCompat.from(context)
                    .notify(alert.id, notification)
            }
        }
    }
}

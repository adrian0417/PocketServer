package es.redmidrive.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import es.redmidrive.app.settings.Settings

/**
 * Tras reiniciar el realme, rearma periódico + watcher MediaStore si la
 * subida automática sigue activada. WorkManager ya persiste sus trabajos;
 * esto cubre actualizaciones de la app y políticas agresivas del OEM.
 * No sube nada directamente ni activa histórico/vídeos.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val settings = Settings(context)
        if (!settings.autoSync) return
        runCatching { SyncWorker.schedulePeriodic(context) }
        runCatching { SyncWorker.scheduleContentWatcher(context) }
    }
}

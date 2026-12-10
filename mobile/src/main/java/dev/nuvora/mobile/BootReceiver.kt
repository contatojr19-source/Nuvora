package dev.nuvora.mobile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Após o boot, reagenda o backup automático (o job é persistido, mas o
 * reagendamento explícito cobre o caso do job ter sido cancelado).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            BackupScheduler.schedule(context)
        }
    }
}

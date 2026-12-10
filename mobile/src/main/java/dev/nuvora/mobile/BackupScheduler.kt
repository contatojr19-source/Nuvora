package dev.nuvora.mobile

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Agenda o backup automático no `JobScheduler`: a cada 15 min, persistido
 * entre reinícios (o [BootReceiver] reagenda após o boot). Rede sem medição
 * quando "só no Wi-Fi" está ligado, qualquer rede quando desligado.
 */
object BackupScheduler {

    const val JOB_ID = 1001

    /** Agenda (ou reagenda) o job periódico conforme as preferências atuais. */
    fun schedule(context: Context) {
        val store = BackupStore(context)
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!store.backupEnabled) {
            scheduler.cancel(JOB_ID)
            return
        }
        val networkType = if (store.wifiOnly) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }
        val info = JobInfo.Builder(JOB_ID, ComponentName(context, BackupJobService::class.java))
            .setRequiredNetworkType(networkType)
            .setPeriodic(TimeUnit.MINUTES.toMillis(15))
            .setPersisted(true)
            .build()
        scheduler.schedule(info)
    }

    /** Cancela o job periódico. */
    fun cancel(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        scheduler.cancel(JOB_ID)
    }

    /** Dispara um ciclo de backup agora (job único, sem mexer no periódico). */
    fun runNow(context: Context) {
        val store = BackupStore(context)
        val networkType = if (store.wifiOnly) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }
        val info = JobInfo.Builder(JOB_ID + 1, ComponentName(context, BackupJobService::class.java))
            .setRequiredNetworkType(networkType)
            .setMinimumLatency(0)
            .setOverrideDeadline(TimeUnit.SECONDS.toMillis(1))
            .build()
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        scheduler.schedule(info)
    }
}

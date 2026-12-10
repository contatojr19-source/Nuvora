package dev.nuvora.mobile

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ContentUris
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * Backup automático da câmera via `JobScheduler` (sem serviço em foreground):
 * lista fotos e vídeos novos no MediaStore, usa [BackupCore.isCandidate]
 * contra o watermark + ids enviados, e envia um arquivo por vez via TUS
 * (com retomada por `HEAD` no próximo ciclo — um job tem limite de ~10 min).
 * Respeita a quota ([BackupCore.quotaAllows]) e a opção "só no Wi-Fi".
 */
class BackupJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            var uploaded = 0
            try {
                uploaded = runBackup()
            } catch (error: Exception) {
                // Falha do ciclo: o próximo agendamento tenta de novo.
            }
            if (uploaded > 0) notifyDone(uploaded)
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        // Interrompido (ex.: sem rede): reagenda para o próximo ciclo.
        return true
    }

    /** Um ciclo de backup; devolve quantos arquivos novos foram enviados. */
    private fun runBackup(): Int {
        val context: Context = this
        val store = BackupStore(context)
        if (!store.backupEnabled) return 0
        val client = ClientHelper.clientFor(context) ?: return 0
        if (store.wifiOnly && !isWifi()) return 0

        val me = client.me()
        var usedBytes = me.usedBytes
        val quotaBytes = me.quotaBytes
        val uploadedIds = store.uploadedIds
        val watermark = store.lastBackupMs
        val records = queryMedia()
        var maxSeen = watermark
        var uploaded = 0
        for (record in records) {
            if (record.dateAddedMs > maxSeen) maxSeen = record.dateAddedMs
            if (!BackupCore.isCandidate(record.toRecord(), watermark, uploadedIds)) continue
            if (!BackupCore.quotaAllows(usedBytes, quotaBytes, record.sizeBytes)) continue
            val uri = ContentUris.withAppendedId(record.uri, record.id.toLongOrNull() ?: continue)
            val temp = copyToTempFile(uri, record.name) ?: continue
            try {
                val pendingId = store.pendingUpload(record.id)
                if (pendingId != null) {
                    TusUploader.resume(client, pendingId, temp)
                } else {
                    val session = client.createUpload(record.name, null, temp.length())
                    store.setPendingUpload(record.id, session.uploadId)
                    TusUploader.resume(client, session.uploadId, temp)
                }
                store.clearPendingUpload(record.id)
                store.markUploaded(record.id)
                usedBytes += temp.length()
                uploaded++
            } catch (error: Exception) {
                // Mantém o upload pendente: o próximo ciclo retoma por HEAD.
            } finally {
                temp.delete()
            }
        }
        store.lastBackupMs = maxSeen
        return uploaded
    }

    /** Fotos e vídeos do MediaStore, do mais recente ao mais antigo. */
    private fun queryMedia(): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        for (uri in listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        )) {
            val cursor = contentResolver.query(uri, projection, null, null, sort) ?: continue
            cursor.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                while (it.moveToNext()) {
                    out.add(
                        MediaItem(
                            uri = uri,
                            id = it.getLong(idCol).toString(),
                            name = it.getString(nameCol) ?: "media",
                            sizeBytes = it.getLong(sizeCol),
                            dateAddedMs = it.getLong(dateCol) * 1000L,
                            mime = it.getString(mimeCol),
                        ),
                    )
                }
            }
        }
        return out.sortedByDescending { it.dateAddedMs }
    }

    private fun copyToTempFile(uri: Uri, name: String): File? {
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val temp = File(cacheDir, "backup-$safeName")
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output) }
            } ?: return null
            temp
        } catch (error: Exception) {
            null
        }
    }

    private fun isWifi(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 23) {
            val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
        @Suppress("DEPRECATION")
        val info = manager.activeNetworkInfo ?: return false
        @Suppress("DEPRECATION")
        return info.type == ConnectivityManager.TYPE_WIFI && info.isConnected
    }

    private fun notifyDone(count: Int) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                manager.createNotificationChannel(channel)
            }
            val notification = if (Build.VERSION.SDK_INT >= 26) {
                android.app.Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
                .setSmallIcon(android.R.drawable.ic_menu_upload)
                .setContentTitle(getString(R.string.notification_backup_title))
                .setContentText(getString(R.string.backup_done, count))
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (error: Exception) {
            // Sem permissão de notificação: o backup já foi feito mesmo assim.
        }
    }

    /** Um registro do MediaStore com a URI da coleção (Images ou Video). */
    private data class MediaItem(
        val uri: Uri,
        val id: String,
        val name: String,
        val sizeBytes: Long,
        val dateAddedMs: Long,
        val mime: String?,
    ) {
        fun toRecord(): BackupCore.MediaRecord =
            BackupCore.MediaRecord(id, name, sizeBytes, dateAddedMs, mime)
    }

    companion object {
        private const val CHANNEL_ID = "nuvora-backup"
        private const val NOTIFICATION_ID = 1
    }
}

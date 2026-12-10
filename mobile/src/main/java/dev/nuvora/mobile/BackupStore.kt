package dev.nuvora.mobile

import android.content.Context

/**
 * Preferências do backup automático (prefs privadas `nuvora_backup`):
 * ligado/desligado, só no Wi-Fi, watermark do último ciclo e ids já enviados.
 * Uploads interrompidos ficam em `pendingUploads` como
 * `mediaId=uploadId;...` para o próximo ciclo retomar por `HEAD`.
 */
class BackupStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var backupEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, true)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    /** `dateAdded` (epoch ms) do registro mais recente avaliado. */
    var lastBackupMs: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_BACKUP_MS, value).apply()

    /** Ids do MediaStore já enviados (e confirmados pelo servidor). */
    var uploadedIds: Set<String>
        get() = prefs.getStringSet(KEY_UPLOADED_IDS, emptySet()) ?: emptySet()
        private set(value) = prefs.edit().putStringSet(KEY_UPLOADED_IDS, value).apply()

    /** Marca um registro do MediaStore como enviado. */
    fun markUploaded(mediaId: String) {
        uploadedIds = uploadedIds + mediaId
    }

    /** O `uploadId` TUS pendente do registro, ou null quando não há. */
    fun pendingUpload(mediaId: String): String? = pendingMap()[mediaId]

    /** Guarda o `uploadId` TUS pendente do registro (para retomar depois). */
    fun setPendingUpload(mediaId: String, uploadId: String) {
        val map = pendingMap().toMutableMap()
        map[mediaId] = uploadId
        savePendingMap(map)
    }

    /** Esquece o upload pendente do registro (concluído ou abortado). */
    fun clearPendingUpload(mediaId: String) {
        val map = pendingMap().toMutableMap()
        if (map.remove(mediaId) != null) savePendingMap(map)
    }

    private fun pendingMap(): Map<String, String> {
        val raw = prefs.getString(KEY_PENDING_UPLOADS, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (entry in raw.split(';')) {
            val eq = entry.indexOf('=')
            if (eq > 0) out[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        return out
    }

    private fun savePendingMap(map: Map<String, String>) {
        val raw = map.entries.joinToString(";") { (k, v) -> "$k=$v" }
        prefs.edit().putString(KEY_PENDING_UPLOADS, raw).apply()
    }

    companion object {
        private const val PREFS_NAME = "nuvora_backup"
        private const val KEY_ENABLED = "backup_enabled"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_LAST_BACKUP_MS = "last_backup_ms"
        private const val KEY_UPLOADED_IDS = "uploaded_ids"
        private const val KEY_PENDING_UPLOADS = "pending_uploads"
    }
}

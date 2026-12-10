package dev.nuvora.mobile

/**
 * Lógica pura do backup automático da câmera: quais registros do MediaStore
 * são candidatos a envio e se a quota permite. Zero imports Android — o
 * registro chega como [MediaRecord] (a leitura do MediaStore é da etapa de
 * UI/backup, não deste Core).
 */
object BackupCore {

    /** Um registro do MediaStore: o mínimo que o backup precisa para decidir. */
    data class MediaRecord(
        val id: String,
        val name: String,
        val sizeBytes: Long,
        val dateAddedMs: Long,
        val mime: String?,
    )

    /**
     * Candidato a backup quando é mais novo que o watermark `lastBackupMs`
     * (tudo até o watermark já foi considerado) e ainda não foi enviado
     * (o id não está em `uploadedIds`). O watermark é o `dateAdded` do último
     * registro avaliado, em epoch ms.
     */
    fun isCandidate(record: MediaRecord, lastBackupMs: Long, uploadedIds: Set<String>): Boolean {
        if (record.id in uploadedIds) return false
        return record.dateAddedMs > lastBackupMs
    }

    /**
     * A quota permite um arquivo de `fileSize` quando o uso atual mais o
     * arquivo cabe na quota. Quota 0 = ilimitada (admin). A subtração evita
     * overflow de `usedBytes + fileSize`.
     */
    fun quotaAllows(usedBytes: Long, quotaBytes: Long, fileSize: Long): Boolean {
        if (quotaBytes == 0L) return true
        if (fileSize < 0L) return false
        return fileSize <= quotaBytes - usedBytes
    }
}

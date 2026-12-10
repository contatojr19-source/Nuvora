package dev.homedroid

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Limpeza e alertas do Nuvora (módulo M8 da Fase 2, desenho §2e/§2f/§2a).
 *
 * Camada fina acoplada ao Android e ao disco: expira uploads abandonados,
 * purga a lixeira fora da retenção e faz o backup do banco no HD. Toda decisão
 * (janelas de expiração, retenção, alerta de disco) vive no
 * [NuvoraMaintenanceCore]; aqui só há I/O e escrita no [NuvoraStore].
 *
 * **Não agenda nada**: quem chama [runOnce] periodicamente é o `scheduler` do
 * `ServerService` (etapa de integração), com o `hdRoot` resolvido por
 * `NuvoraSetup.hdRoot()` — sem HD presente, a purga da lixeira e o backup são
 * pulados e o relatório marca `hdPresent = false`.
 *
 * Segurança: nenhum arquivo fora da raiz Nuvora é apagado — todo caminho a
 * apagar é resolvido para o canônico e conferido contra a raiz antes do
 * `delete()`. Um caminho que escape da raiz é ignorado (a linha fica no banco
 * para intervenção manual), nunca apagado.
 */
class NuvoraMaintenance(private val store: NuvoraStore) {
    /**
     * Relatório de uma passada de manutenção: o que foi expirado, purgado e
     * copiado, e o uso de disco do HD no fim da passada.
     */
    data class MaintenanceReport(
        /** Sessões de upload `active` marcadas como `expired` nesta passada. */
        val expiredUploads: Int,
        /** Arquivos e pastas removidos da lixeira por fim da retenção. */
        val purgedFiles: Int,
        /** Bytes liberados pela purga da lixeira. */
        val purgedBytes: Long,
        /** Arquivo do backup do banco, ou null quando o HD não estava presente ou o backup falhou. */
        val backupFile: File?,
        /** `true` quando a raiz Nuvora estava presente (HD conectado). */
        val hdPresent: Boolean,
        /** Capacidade total do HD em bytes (0 quando ausente). */
        val totalBytes: Long,
        /** Espaço livre no HD em bytes (0 quando ausente). */
        val freeBytes: Long,
        /** Uso do disco em percentual (0–100). */
        val diskUsagePercent: Double,
        /** `true` quando o uso passou de 90% (alerta de disco cheio). */
        val diskAlert: Boolean,
    )

    /**
     * Uma passada completa de manutenção sobre a raiz Nuvora [hdRoot]:
     * (a) expira uploads abandonados e apaga seus `.part`; (b) purga da
     * lixeira o que passou da retenção, apagando do HD e do banco e ajustando
     * a quota (`used_bytes`); (c) copia o banco para
     * `<hdRoot>/.nuvora/backups/nuvora-YYYYMMDD-HHmm.sqlite` (com checkpoint
     * do WAL, via [NuvoraStore.checkpointAndCopy]); (d) devolve o relatório.
     *
     * Sem HD presente ([hdRoot] não é um diretório), só a marcação de uploads
     * expirados no banco acontece — a purga e o backup precisam do disco, e
     * apagar linhas da lixeira com o HD fora corromperia a contabilidade
     * quando ele voltasse. O backup que falha (disco cheio, I/O) não derruba
     * a passada: o relatório volta com `backupFile = null`.
     */
    fun runOnce(hdRoot: File): MaintenanceReport {
        val now = System.currentTimeMillis()
        val hdPresent = hdRoot.isDirectory
        val expiredUploads = expireUploads(hdRoot, now)
        val (purgedFiles, purgedBytes) =
            if (hdPresent) purgeTrash(hdRoot, now) else 0 to 0L
        val backupFile = if (hdPresent) runCatching { backupDatabase(hdRoot, now) }.getOrNull() else null
        val totalBytes = if (hdPresent) hdRoot.totalSpace else 0L
        val freeBytes = if (hdPresent) hdRoot.freeSpace else 0L
        return MaintenanceReport(
            expiredUploads = expiredUploads,
            purgedFiles = purgedFiles,
            purgedBytes = purgedBytes,
            backupFile = backupFile,
            hdPresent = hdPresent,
            totalBytes = totalBytes,
            freeBytes = freeBytes,
            diskUsagePercent = NuvoraMaintenanceCore.diskUsagePercent(totalBytes, freeBytes),
            diskAlert = NuvoraMaintenanceCore.diskAlert(totalBytes, freeBytes),
        )
    }

    /**
     * Expira as sessões de upload `active` sem `PATCH` há mais de 24 h ou
     * criadas há mais de 7 dias ([NuvoraMaintenanceCore]): marca `expired` no
     * banco e apaga o `.part`. Também varre os `.part` que restaram de sessões
     * já `expired`/`aborted` (falha anterior, processo morto no meio da
     * passada). Devolve quantas sessões foram marcadas como expiradas agora.
     */
    private fun expireUploads(hdRoot: File, now: Long): Int {
        val rows = store.query(
            "SELECT id, temp_path, created_at, updated_at, status FROM uploads " +
                "WHERE status IN ('active', 'expired', 'aborted')",
        )
        val hdRootCanonical = canonical(hdRoot)
        var expired = 0
        for (row in rows) {
            val id = row["id"] as? String ?: continue
            val status = row["status"] as? String ?: continue
            val tempPath = row["temp_path"] as? String
            if (status == "active") {
                val createdAt = (row["created_at"] as? Number)?.toLong() ?: continue
                val updatedAt = (row["updated_at"] as? Number)?.toLong() ?: continue
                val idleExpired = NuvoraMaintenanceCore.uploadExpired(updatedAt, now)
                val ttlExpired = NuvoraMaintenanceCore.uploadSessionExpired(createdAt, now)
                if (!idleExpired && !ttlExpired) continue
                store.exec(
                    "UPDATE uploads SET status = 'expired', updated_at = ? " +
                        "WHERE id = ? AND status = 'active'",
                    now, id,
                )
                expired++
            }
            // O `.part` some junto com a sessão expirada/abortada — nunca apagar
            // o `.part` de uma sessão `active` dentro da janela.
            if (tempPath != null) deleteInsideRoot(hdRoot, hdRootCanonical, File(tempPath))
        }
        return expired
    }

    /**
     * Purga da lixeira o que passou da retenção (padrão 30 dias,
     * [NuvoraMaintenanceCore]): apaga o arquivo do HD, remove a linha e
     * devolve os bytes à quota do dono (`used_bytes`, sem ficar negativo).
     * Pastas na lixeira têm os filhos devolvidos à raiz da conta antes da
     * remoção da linha, e o diretório só é removido quando vazio. Devolve
     * (arquivos purgados, bytes liberados).
     */
    private fun purgeTrash(hdRoot: File, now: Long): Pair<Int, Long> {
        val rows = store.query(
            "SELECT id, owner_id, kind, size_bytes, storage_path, trashed_at FROM files " +
                "WHERE trashed_at IS NOT NULL",
        )
        val hdRootCanonical = canonical(hdRoot)
        var purged = 0
        var purgedBytes = 0L
        for (row in rows) {
            val trashedAt = (row["trashed_at"] as? Number)?.toLong() ?: continue
            if (!NuvoraMaintenanceCore.retentionExpired(trashedAt, now)) continue
            val id = row["id"] as? String ?: continue
            val ownerId = row["owner_id"] as? String ?: continue
            val kind = row["kind"] as? String ?: continue
            val sizeBytes = (row["size_bytes"] as? Number)?.toLong() ?: 0L
            val storagePath = row["storage_path"] as? String ?: continue
            val file = File(hdRoot, storagePath)
            // Sem confirmação de que o caminho está dentro da raiz, nada é
            // apagado nem do disco nem do banco (ver KDoc da classe).
            if (!isInsideRoot(hdRootCanonical, file)) continue
            runCatching { canonical(file).delete() }
            store.tx { s ->
                if (kind == "folder") {
                    // Os filhos voltam à raiz da conta em vez de órfãos.
                    s.exec("UPDATE files SET parent_id = NULL WHERE parent_id = ?", id)
                }
                s.exec("DELETE FROM files WHERE id = ?", id)
                if (sizeBytes > 0) {
                    s.exec(
                        "UPDATE users SET used_bytes = MAX(0, used_bytes - ?) WHERE id = ?",
                        sizeBytes, ownerId,
                    )
                }
            }
            purged++
            purgedBytes += sizeBytes
        }
        return purged to purgedBytes
    }

    /**
     * Backup consistente do banco em
     * `<hdRoot>/.nuvora/backups/nuvora-YYYYMMDD-HHmm.sqlite`. O nome carrega
     * data e hora para nunca sobrescrever um backup anterior.
     */
    private fun backupDatabase(hdRoot: File, now: Long): File {
        val stamp = SimpleDateFormat(BACKUP_NAME_FORMAT, Locale.US).format(Date(now))
        val dest = File(File(hdRoot, BACKUP_DIR), "nuvora-$stamp.sqlite")
        store.checkpointAndCopy(dest)
        return dest
    }

    /** Apaga [file] só quando o caminho canônico está dentro de [rootCanonical]. */
    private fun deleteInsideRoot(root: File, rootCanonical: File, file: File): Boolean {
        val target = if (file.isAbsolute) file else File(root, file.path)
        if (!isInsideRoot(rootCanonical, target)) return false
        return runCatching { canonical(target).delete() }.getOrDefault(false)
    }

    /** `true` quando o caminho canônico de [file] está dentro de [rootCanonical]. */
    private fun isInsideRoot(rootCanonical: File, file: File): Boolean {
        val target = canonical(file)
        return target == rootCanonical ||
            target.path.startsWith(rootCanonical.path + File.separator)
    }

    /** O caminho canônico, ou o absoluto quando a canonização falha. */
    private fun canonical(file: File): File =
        runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)

    companion object {
        /** Pasta dos backups do banco dentro da raiz Nuvora. */
        const val BACKUP_DIR = ".nuvora/backups"

        /** Formato do carimbo de data/hora no nome do backup. */
        const val BACKUP_NAME_FORMAT = "yyyyMMdd-HHmm"
    }
}

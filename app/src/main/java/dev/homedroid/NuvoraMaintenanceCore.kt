package dev.homedroid

/**
 * Lógica pura da limpeza e dos alertas do Nuvora (módulo M8 da Fase 2, desenho §2e/§2f).
 *
 * Zero imports Android: só aritmética sobre timestamps em epoch ms, tamanhos em bytes
 * e listas de uso. O agendamento (o `scheduler` do `ServerService`) e o I/O (apagar
 * `.part`, apagar arquivos da lixeira, copiar o `.db`) vivem na camada Android
 * ([NuvoraMaintenance], outra etapa), que chama estas funções para decidir o quê.
 *
 * Todas as janelas são constantes documentadas aqui; a retenção da lixeira também
 * pode vir de `meta` (padrão 30 dias, desenho §2f) e ser passada por parâmetro.
 */
object NuvoraMaintenanceCore {
    /** Um dia em milissegundos. */
    const val DAY_MS = 24L * 60L * 60L * 1000L

    /** Uma hora em milissegundos. */
    const val HOUR_MS = 60L * 60L * 1000L

    /** Retenção padrão da lixeira: 30 dias (desenho §2f). */
    const val TRASH_RETENTION_DAYS = 30

    /** Upload sem `PATCH` por mais de 24 h é dado como expirado (desenho §2e). */
    const val UPLOAD_IDLE_TIMEOUT_MS = 24L * HOUR_MS

    /** Sessão de upload expira 7 dias após o `create` (desenho §2e). */
    const val UPLOAD_SESSION_TTL_MS = 7L * DAY_MS

    /** Alerta de disco quando o uso passa de 90% (desenho §2d, `GET /api/nuvora/storage`). */
    const val DISK_ALERT_USAGE_PERCENT = 90.0

    /** Intervalo do backup do banco (`.db` + configuração, desenho §2a). */
    const val DB_BACKUP_INTERVAL_MS = 24L * HOUR_MS

    /** Uso de armazenamento de um usuário, para somar por conta. */
    data class UserUsage(
        val userId: String,
        /** Bytes do arquivo (ou da sessão de upload reservada); negativos são ignorados. */
        val bytes: Long,
    )

    /**
     * True quando um item da lixeira passou da retenção e pode ser apagado de vez.
     * [trashedAtMs] null significa "não está na lixeira" (nunca expira por aqui).
     * Relógio atrasado ([nowMs] antes de [trashedAtMs]) não expira (fail-closed).
     */
    fun retentionExpired(trashedAtMs: Long?, nowMs: Long, retentionDays: Int = TRASH_RETENTION_DAYS): Boolean {
        if (trashedAtMs == null) return false
        if (retentionDays <= 0) return nowMs >= trashedAtMs
        val elapsed = nowMs - trashedAtMs
        if (elapsed < 0) return false
        return elapsed >= retentionDays.toLong() * DAY_MS
    }

    /**
     * True quando uma sessão de upload está sem `PATCH` há mais de [idleTimeoutMs]
     * (padrão 24 h): o `.part` pode ser apagado e a sessão marcada como `expired`.
     * Relógio atrasado não expira (fail-closed).
     */
    fun uploadExpired(updatedAtMs: Long, nowMs: Long, idleTimeoutMs: Long = UPLOAD_IDLE_TIMEOUT_MS): Boolean {
        val elapsed = nowMs - updatedAtMs
        if (elapsed < 0) return false
        return elapsed > idleTimeoutMs
    }

    /**
     * True quando a sessão de upload passou do seu tempo de vida desde o `create`
     * (padrão 7 dias), mesmo com `PATCH` recentes. Relógio atrasado não expira.
     */
    fun uploadSessionExpired(createdAtMs: Long, nowMs: Long, ttlMs: Long = UPLOAD_SESSION_TTL_MS): Boolean {
        val elapsed = nowMs - createdAtMs
        if (elapsed < 0) return false
        return elapsed > ttlMs
    }

    /**
     * Percentual de uso do disco (0–100). Devolve 0.0 quando [totalBytes] é
     * desconhecido ou inválido (<= 0); [freeBytes] fora do intervalo é limitado.
     */
    fun diskUsagePercent(totalBytes: Long, freeBytes: Long): Double {
        if (totalBytes <= 0) return 0.0
        val free = freeBytes.coerceIn(0L, totalBytes)
        return (totalBytes - free).toDouble() / totalBytes.toDouble() * 100.0
    }

    /** True quando o uso do disco está acima de 90% (alerta de disco cheio). */
    fun diskAlert(totalBytes: Long, freeBytes: Long): Boolean =
        diskUsagePercent(totalBytes, freeBytes) > DISK_ALERT_USAGE_PERCENT

    /**
     * True quando já passou o intervalo desde o último backup do banco — ou quando
     * nunca houve backup ([lastBackupMs] null). Relógio atrasado não dispara.
     */
    fun nextBackupDue(lastBackupMs: Long?, nowMs: Long, intervalMs: Long = DB_BACKUP_INTERVAL_MS): Boolean {
        if (lastBackupMs == null) return true
        val elapsed = nowMs - lastBackupMs
        if (elapsed < 0) return false
        return elapsed >= intervalMs
    }

    /**
     * Soma os bytes por usuário a partir de uma lista de `(userId, bytes)`.
     * Entradas com `userId` em branco ou bytes negativos são ignoradas; a soma
     * por usuário satura em [Long.MAX_VALUE] em vez de estourar.
     */
    fun usageByUser(entries: List<UserUsage>): Map<String, Long> {
        val totals = mutableMapOf<String, Long>()
        for (entry in entries) {
            if (entry.userId.isBlank() || entry.bytes < 0) continue
            val previous = totals[entry.userId] ?: 0L
            totals[entry.userId] = if (Long.MAX_VALUE - previous < entry.bytes) Long.MAX_VALUE else previous + entry.bytes
        }
        return totals
    }

    /**
     * True quando o uso passou da quota. Quota <= 0 significa sem limite (só o
     * admin tem quota 0, desenho §2a); uso negativo é tratado como zero.
     */
    fun quotaExceeded(usedBytes: Long, quotaBytes: Long): Boolean {
        if (quotaBytes <= 0) return false
        return usedBytes.coerceAtLeast(0L) > quotaBytes
    }
}

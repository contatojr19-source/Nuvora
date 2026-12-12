package dev.homedroid

/**
 * Lógica pura do upload resumível (estilo TUS, sem biblioteca) do Nuvora.
 *
 * Zero imports Android: nenhuma decisão aqui toca em disco, rede ou SQLite. A camada
 * Android/HTTP (NuvoraUpload, outra etapa) usa estas funções para validar cada passo e
 * persiste o estado da sessão na tabela `uploads` (ver desenho da Fase 2, §2e).
 *
 * Regras vindas do desenho:
 * - O servidor é a única fonte de verdade do offset; divergência devolve 409 com o
 *   offset correto e o cliente retoma sozinho.
 * - O temporário vive no mesmo volume/filesystem do destino final
 *   (`<raiz Nuvora>/.uploads/<uploadId>.part`) e o `complete` faz um `renameTo`
 *   atômico — o mesmo truque de `FileBrowser.upload()`.
 * - A quota é verificada no `create` (o `used_bytes` só é debitado no `complete`, mas
 *   as sessões ativas contam como reservadas para dois uploads não estourarem a
 *   quota juntos); o espaço livre é verificado com `File.usableSpace`, como em
 *   `FileBrowser.upload()`, que responde 507.
 * - Sessão sem PATCH há mais de 24 h expira; a sessão como um todo vive no máximo
 *   7 dias desde o `create`. Nada apaga `.part` de sessão ativa dentro da janela.
 */
object NuvoraUploadCore {
    /** Diretório dos temporários dentro da raiz Nuvora, no HD. */
    const val UPLOADS_DIR = ".uploads"

    /** Sufixo do arquivo temporário de uma sessão de upload. */
    const val TEMP_SUFFIX = ".part"

    /** Maior arquivo que um volume FAT32 aceita: 2^32 - 1 bytes (4 GiB - 1). */
    const val FAT32_MAX_FILE_BYTES = 4_294_967_295L

    /** Maior arquivo que um volume FAT16 aceita: 2 GiB - 1 bytes. */
    const val FAT16_MAX_FILE_BYTES = 2_147_483_647L

    /** Janela de retomada: sem PATCH por mais que isto, a sessão expira. */
    const val RESUME_WINDOW_MS = 24L * 60 * 60 * 1000

    /** Vida máxima de uma sessão de upload, contada desde o `create`. */
    const val SESSION_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /** Uploads simultâneos por usuário (a box tem 2 GB de RAM; ver desenho §5). */
    const val MAX_CONCURRENT_PER_USER = 2

    /** Uploads simultâneos no total, somando todos os usuários. */
    const val MAX_CONCURRENT_TOTAL = 4

    /** Códigos de erro de [validateCreate], estáveis para o cliente traduzir. */
    const val ERR_INVALID_TOTAL = "INVALID_TOTAL"
    const val ERR_FILE_TOO_LARGE = "FILE_TOO_LARGE"
    const val ERR_QUOTA_EXCEEDED = "QUOTA_EXCEEDED"
    const val ERR_NOT_ENOUGH_SPACE = "NOT_ENOUGH_SPACE"

    /** Códigos de erro de [validateChunk], estáveis para o cliente traduzir. */
    const val ERR_INVALID_OFFSET = "INVALID_OFFSET"
    const val ERR_OFFSET_MISMATCH = "OFFSET_MISMATCH"
    const val ERR_INVALID_CHUNK_LENGTH = "INVALID_CHUNK_LENGTH"
    const val ERR_CHUNK_BEYOND_TOTAL = "CHUNK_BEYOND_TOTAL"

    /**
     * Valida a criação de uma sessão de upload. Devolve a lista de erros (vazia = pode
     * criar). [quotaBytes] 0 significa sem quota (só o admin); [reservedBytes] é a soma
     * do `total_bytes` das sessões ativas do usuário, para dois uploads simultâneos
     * não estourarem a quota juntos. [maxFileBytes] é o limite por arquivo do
     * filesystem de destino (ver [maxFileBytesFor]).
     */
    fun validateCreate(
        totalBytes: Long,
        quotaBytes: Long,
        usedBytes: Long,
        reservedBytes: Long,
        freeBytes: Long,
        maxFileBytes: Long,
    ): List<String> {
        if (totalBytes <= 0) return listOf(ERR_INVALID_TOTAL)
        val errors = ArrayList<String>()
        if (totalBytes > maxFileBytes) errors += ERR_FILE_TOO_LARGE
        if (quotaBytes > 0 && usedBytes + reservedBytes + totalBytes > quotaBytes) {
            errors += ERR_QUOTA_EXCEEDED
        }
        if (totalBytes > freeBytes) errors += ERR_NOT_ENOUGH_SPACE
        return errors
    }

    /**
     * Valida um chunk de PATCH. Devolve o código do erro ou null quando o chunk pode
     * ser escrito. [offsetHeader] é o `Upload-Offset` enviado pelo cliente e
     * [serverOffset] é o offset persistido no banco — o servidor é a fonte de verdade.
     */
    fun validateChunk(offsetHeader: Long, serverOffset: Long, chunkLength: Long, totalBytes: Long): String? {
        if (offsetHeader < 0 || serverOffset < 0) return ERR_INVALID_OFFSET
        if (offsetHeader != serverOffset) return ERR_OFFSET_MISMATCH
        if (chunkLength <= 0) return ERR_INVALID_CHUNK_LENGTH
        if (totalBytes < 0) return ERR_INVALID_TOTAL
        // Comparação por subtração para não estourar Long com offset + length.
        if (chunkLength > totalBytes - serverOffset) return ERR_CHUNK_BEYOND_TOTAL
        return null
    }

    /** Nome do temporário de uma sessão: `<uploadId>.part`. */
    fun tempFileName(uploadId: String): String {
        require(uploadId.isNotEmpty() && '/' !in uploadId && '\u0000' !in uploadId) { "ID de upload inválido" }
        return uploadId + TEMP_SUFFIX
    }

    /** Se [name] é um temporário de upload (termina em `.part` com algo antes). */
    fun isTempFile(name: String) = name.length > TEMP_SUFFIX.length && name.endsWith(TEMP_SUFFIX)

    /**
     * Se a sessão expirou por inatividade: sem PATCH há mais de [RESUME_WINDOW_MS]
     * (24 h) desde [updatedAtMs]. A expiração em si não apaga nada — o trabalho
     * periódico marca a sessão como `expired` e só então remove o `.part`.
     */
    fun isExpired(updatedAtMs: Long, nowMs: Long, windowMs: Long = RESUME_WINDOW_MS) =
        nowMs - updatedAtMs > windowMs

    /**
     * Se a sessão foi abandonada: criada há mais de [SESSION_TTL_MS] (7 dias), mesmo
     * que ainda receba PATCH. Passado o TTL, a sessão expira mesmo dentro da janela
     * de retomada.
     */
    fun isAbandoned(createdAtMs: Long, nowMs: Long, ttlMs: Long = SESSION_TTL_MS) =
        nowMs - createdAtMs > ttlMs

    /** Se a sessão já não vale mais, por inatividade ou por ter passado do TTL. */
    fun isSessionExpired(createdAtMs: Long, updatedAtMs: Long, nowMs: Long) =
        isExpired(updatedAtMs, nowMs) || isAbandoned(createdAtMs, nowMs)

    /** Se um novo upload pode começar, dados os uploads ativos do usuário e do total. */
    fun canStartUpload(activeCountUser: Int, activeCountTotal: Int) =
        activeCountUser < MAX_CONCURRENT_PER_USER && activeCountTotal < MAX_CONCURRENT_TOTAL

    /**
     * Se [fsType] é da família FAT. O nome vem do `statfs`/`Os.statvfs` feito na
     * camada Android — este Core só decide a partir do nome, sem tocar no disco.
     */
    fun isFat32(fsType: String?): Boolean {
        val t = fsType?.trim()?.lowercase() ?: return false
        return t == "vfat" || t == "fat32" || t == "fat" || t == "fat16" || t == "msdos"
    }

    /**
     * Maior arquivo aceito num volume do tipo [fsType], limitado ainda por
     * [configuredMaxBytes] (limite configurado pelo admin, se houver). FAT32 impõe
     * 4 GiB - 1 e FAT16 2 GiB - 1; qualquer outro tipo não impõe limite aqui
     * (Long.MAX_VALUE), e o limite configurado continua valendo.
     */
    fun maxFileBytesFor(fsType: String?, configuredMaxBytes: Long = Long.MAX_VALUE): Long {
        val t = fsType?.trim()?.lowercase()
        val fsLimit = when (t) {
            "vfat", "fat32", "fat", "msdos" -> FAT32_MAX_FILE_BYTES
            "fat16" -> FAT16_MAX_FILE_BYTES
            else -> Long.MAX_VALUE
        }
        return minOf(fsLimit, configuredMaxBytes)
    }
}

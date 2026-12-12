package dev.homedroid

/**
 * Lógica pura do banco Nuvora, sem imports Android, para os testes JVM cobrirem.
 *
 * O que vive aqui: validação de nomes de arquivo/pasta, paginação das listagens,
 * escape de LIKE para a busca por nome, normalização de e-mail e os helpers de
 * quota que o upload resumível e o `complete` usam. Nada aqui abre SQLite nem
 * toca no disco — isso é papel do [NuvoraStore].
 *
 * As mensagens de erro devolvidas são em inglês, como as dos outros `*Core.kt`
 * do repo; o cliente traduz a partir do código estável da API.
 */
object NuvoraDbCore {
    /** Teto de itens por página nas listagens (`GET /api/nuvora/files`, auditoria…). */
    const val MAX_PAGE = 200
    /** Tamanho de página quando o cliente não informa `limit`. */
    const val DEFAULT_PAGE = 50
    /** Tamanho máximo de um nome de arquivo ou pasta, como no esquema v1. */
    const val MAX_NAME_LENGTH = 255

    /** Uma página já normalizada: `limit` dentro de 1..[MAX_PAGE], `offset` >= 0. */
    data class Page(val limit: Int, val offset: Long)

    /** Normaliza `limit`/`offset` vindos da query string para uma [Page] válida. */
    fun page(limit: Int?, offset: Long?): Page {
        val l = (limit ?: DEFAULT_PAGE).coerceIn(1, MAX_PAGE)
        val o = (offset ?: 0L).coerceAtLeast(0L)
        return Page(l, o)
    }

    /**
     * Valida um nome de arquivo ou pasta. Devolve `null` quando o nome é válido,
     * ou a mensagem do problema: vazio, `.`/`..`, com `/`, com caractere de
     * controle (inclui `\0`) ou com mais de [MAX_NAME_LENGTH] caracteres.
     */
    fun validateName(name: String): String? = when {
        name.isBlank() -> "O nome não pode ficar vazio"
        name.length > MAX_NAME_LENGTH -> "O nome é longo demais (máximo $MAX_NAME_LENGTH caracteres)"
        name == "." || name == ".." -> "O nome não pode ser . nem .."
        '/' in name -> "O nome não pode conter /"
        name.any { it.code < 32 } -> "O nome não pode conter caracteres de controle"
        else -> null
    }

    /**
     * Escapa `\`, `%` e `_` para uso em `LIKE ? ESCAPE '\'`: o termo do usuário
     * nunca vira curinga. Usar junto com [likePattern].
     */
    fun escapeLike(term: String): String = buildString(term.length) {
        for (c in term) {
            if (c == '\\' || c == '%' || c == '_') append('\\')
            append(c)
        }
    }

    /** O termo escapado por [escapeLike] envolto em `%…%` (busca por substring). */
    fun likePattern(term: String): String = "%${escapeLike(term)}%"

    /** E-mail normalizado como o esquema v1 exige: sem espaços e em minúsculas. */
    fun normalizeEmail(email: String): String = email.trim().lowercase()

    /**
     * Se um arquivo de [sizeBytes] cabe na quota do usuário: `quotaBytes == 0`
     * significa sem quota (admin) e aceita qualquer tamanho. Valores negativos
     * nunca cabem. A comparação é feita por subtração para não estourar `Long`
     * quando `usedBytes` e `sizeBytes` estão perto do máximo.
     */
    fun canReserve(usedBytes: Long, quotaBytes: Long, sizeBytes: Long): Boolean {
        if (usedBytes < 0 || quotaBytes < 0 || sizeBytes < 0) return false
        if (quotaBytes == 0L) return true
        return sizeBytes <= quotaBytes - usedBytes
    }

    /**
     * Quantos bytes ainda restam na quota, ou `null` quando não há quota
     * (`quotaBytes == 0`). Nunca devolve negativo: acima da quota, resta 0.
     */
    fun remainingBytes(usedBytes: Long, quotaBytes: Long): Long? {
        if (quotaBytes == 0L) return null
        return (quotaBytes - usedBytes).coerceAtLeast(0L)
    }

    /**
     * Soma dos `total_bytes` das sessões de upload ativas de um usuário — o
     * "reservado" que o `create` soma ao `used_bytes` para dois uploads
     * simultâneos não estourarem a quota juntos. Satura em `Long.MAX_VALUE`
     * em vez de estourar; valores negativos são recusados.
     */
    fun sumReserved(activeTotals: List<Long>): Long {
        var total = 0L
        for (v in activeTotals) {
            require(v >= 0) { "Os totais de upload não podem ser negativos" }
            total = if (Long.MAX_VALUE - total < v) Long.MAX_VALUE else total + v
        }
        return total
    }
}

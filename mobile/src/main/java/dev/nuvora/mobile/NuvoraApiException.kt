package dev.nuvora.mobile

/**
 * Erro tipado da API Nuvora: o status HTTP, o código estável do servidor
 * (ex.: `INVALID_CREDENTIALS`, `OFFSET_MISMATCH`, `RATE_LIMITED`) e a
 * mensagem em inglês do servidor. [retryAfterSeconds] vem do header
 * `Retry-After` do 429; [serverOffset] vem do header `Upload-Offset` do 409
 * de divergência de offset (o offset correto para retomar o upload).
 */
class NuvoraApiException(
    val status: Int,
    val code: String,
    message: String,
    val retryAfterSeconds: Long? = null,
    val serverOffset: Long? = null,
) : Exception(message) {

    /** Verdadeiro quando o erro é de autenticação/autorização (401 ou 403). */
    val isAuthError: Boolean get() = status == 401 || status == 403

    override fun toString(): String =
        "NuvoraApiException(status=$status, code=$code, message=$message" +
            (retryAfterSeconds?.let { ", retryAfterSeconds=$it" } ?: "") +
            (serverOffset?.let { ", serverOffset=$it" } ?: "") + ")"
}

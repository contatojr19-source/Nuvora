package dev.homedroid

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Lógica pura do pareamento por QR (Fase 3 — o QR é uma opção extra, nunca
 * o único caminho: o pareamento principal é digitar o endereço do servidor
 * + o login de admin, que já existe na API).
 *
 * Um token de pareamento é um token aleatório de 32 bytes em hex (o mesmo
 * formato de [NuvoraAuthCore.newToken]); só o SHA-256 fica guardado em
 * `meta`, na chave `pairing:<sha256>` com a expiração em epoch ms como valor.
 * O token vale 15 minutos e é de uso único: quem valida com sucesso o
 * consome (a validação apaga a chave).
 *
 * O payload do QR é `nuvora://pair?u=<endereço url-encoded>&t=<token>`,
 * onde o endereço é o base do servidor como visto na requisição que criou o
 * token. Montar e ler esse payload é puro e vive aqui, para o app do celular
 * (módulo `:mobile`) reutilizar sem depender do servidor.
 */
object NuvoraPairingCore {
    /** Validade de um token de pareamento: 15 minutos. */
    const val PAIRING_VALIDITY_MS = 15 * 60_000L

    /** Prefixo da chave em `meta` onde o hash do token fica guardado. */
    const val META_KEY_PREFIX = "pairing:"

    /** Formato de um token de pareamento: 32 bytes em hex (64 caracteres). */
    private val TOKEN_FORMAT = Regex("[0-9a-f]{64}")

    /** Prefixo do esquema do payload do QR. */
    private const val PAYLOAD_PREFIX = "nuvora://pair?"

    /** Chave em `meta` para o hash SHA-256 de um token de pareamento. */
    fun metaKey(tokenHash: String): String = META_KEY_PREFIX + tokenHash

    /** Verdadeiro quando o token tem o formato de 32 bytes em hex. */
    fun isValidTokenFormat(token: String): Boolean = TOKEN_FORMAT.matches(token)

    /** Verdadeiro quando a expiração (epoch ms) já passou em `nowMs`. */
    fun isExpired(expiresAtMs: Long, nowMs: Long): Boolean = expiresAtMs <= nowMs

    /**
     * Monta o payload do QR a partir do endereço-base do servidor e do token
     * em claro. Os dois valores vão url-encoded como parâmetros `u` e `t`.
     */
    fun buildPairPayload(baseUrl: String, token: String): String =
        PAYLOAD_PREFIX + "u=" + URLEncoder.encode(baseUrl, "UTF-8") +
            "&t=" + URLEncoder.encode(token, "UTF-8")

    /**
     * Lê um payload `nuvora://pair?...` e devolve o par (endereço, token),
     * ou null quando o esquema, os parâmetros ou o formato do token são
     * inválidos. O endereço volta url-decoded; o token é conferido com
     * [isValidTokenFormat]. Parâmetros extras são ignorados.
     */
    fun parsePairPayload(payload: String): Pair<String, String>? {
        if (!payload.startsWith(PAYLOAD_PREFIX)) return null
        val params = payload.removePrefix(PAYLOAD_PREFIX).split('&')
            .mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
        val baseUrl = params["u"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?.takeIf { it.isNotBlank() } ?: return null
        val token = params["t"]?.takeIf { isValidTokenFormat(it) } ?: return null
        return baseUrl to token
    }
}

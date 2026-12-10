package dev.nuvora.mobile

import java.net.URI
import java.net.URLDecoder

/**
 * Lógica pura do pareamento por QR (opcional — o pareamento principal é
 * endereço manual + login de admin). Zero imports Android.
 *
 * Formatos aceitos:
 * - URI do QR: `nuvora://pair?u=<endereço do servidor>&t=<token>`
 * - Link colado: `https://<host>[:porta]/nuvora/pair?t=<token>`
 *   (o endereço do servidor é o esquema + host + porta do link).
 */
object PairingCore {

    /** Endereço do servidor + token de pareamento extraídos de um QR/link. */
    data class PairingInfo(val baseUrl: String, val token: String)

    /**
     * Monta a URI que vai no QR: `nuvora://pair?u=<baseUrl>&t=<token>`.
     * O `u` vai URL-encoded; o token é hex e não precisa de encoding.
     */
    fun buildPairUri(baseUrl: String, token: String): String {
        val encoded = java.net.URLEncoder.encode(baseUrl.trimEnd('/'), "UTF-8")
        return "nuvora://pair?u=$encoded&t=$token"
    }

    /**
     * Parse de `nuvora://pair?u=...&t=...`. Null quando o formato é inválido
     * (esquema/host errado, endereço ausente ou inválido, token ausente).
     */
    fun parsePairUri(uri: String): PairingInfo? {
        val parsed = runCatching { URI(uri.trim()) }.getOrNull() ?: return null
        if (!parsed.scheme.equals("nuvora", ignoreCase = true)) return null
        if (!parsed.host.equals("pair", ignoreCase = true)) return null
        val params = queryParams(parsed.rawQuery ?: return null)
        val baseUrl = params["u"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: return null
        val token = params["t"]?.takeIf { isValidToken(it) } ?: return null
        return PairingInfo(normalizeBaseUrl(baseUrl) ?: return null, token)
    }

    /**
     * Parse de um link `http(s)://<host>[:porta]/nuvora/pair?t=<token>` colado
     * pelo usuário. O endereço do servidor é o esquema + host + porta do link.
     * Null quando o formato é inválido.
     */
    fun parsePairLink(url: String): PairingInfo? {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = parsed.host?.takeIf { it.isNotEmpty() } ?: return null
        if (parsed.path?.trimEnd('/') != "/nuvora/pair") return null
        val params = queryParams(parsed.rawQuery ?: return null)
        val token = params["t"]?.takeIf { isValidToken(it) } ?: return null
        val port = if (parsed.port != -1) ":${parsed.port}" else ""
        return PairingInfo("$scheme://$host$port", token)
    }

    /**
     * Token de pareamento válido: não-vazio, sem espaços, só letras, dígitos,
     * `-` e `_` (o servidor gera hex). Não exige tamanho fixo — o formato do
     * token é do servidor, e o cliente só valida o formato.
     */
    fun isValidToken(token: String): Boolean {
        if (token.isEmpty()) return false
        return token.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }

    /**
     * Normaliza o endereço do servidor: `http(s)://<host>[:porta]`, sem barra
     * final e sem caminho. Null quando não é um endereço HTTP(S) válido.
     */
    fun normalizeBaseUrl(baseUrl: String): String? {
        val parsed = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = parsed.host?.takeIf { it.isNotEmpty() } ?: return null
        if (parsed.path != null && parsed.path.isNotEmpty() && parsed.path != "/") return null
        val port = if (parsed.port != -1) ":${parsed.port}" else ""
        return "$scheme://$host$port"
    }

    /** Query string crua → mapa (primeiro valor de cada chave; sem decoding). */
    private fun queryParams(rawQuery: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in rawQuery.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq)
            if (!out.containsKey(key)) out[key] = part.substring(eq + 1)
        }
        return out
    }
}

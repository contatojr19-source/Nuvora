package dev.nuvora.mobile

import java.io.InputStream

/**
 * Resposta crua de uma requisição HTTP: status, headers e corpo inteiro.
 * Os nomes dos headers são normalizados para minúsculas pelo transporte,
 * mas [header] também compara sem diferenciar maiúsculas de minúsculas.
 */
data class RawResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    /** Primeiro valor do header [name], sem diferenciar maiúsculas de minúsculas. */
    fun header(name: String): String? {
        val lower = name.lowercase()
        for ((key, values) in headers) {
            if (key.lowercase() == lower) return values.firstOrNull()
        }
        return null
    }

    /** Corpo como texto UTF-8 (vazio quando não há corpo). */
    fun bodyText(): String = body.toString(Charsets.UTF_8)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawResponse) return false
        return status == other.status && headers == other.headers && body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/** Resposta de streaming (download): o corpo chega por [stream], sem passar pela RAM. */
data class StreamResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val stream: InputStream,
) {
    /** Primeiro valor do header [name], sem diferenciar maiúsculas de minúsculas. */
    fun header(name: String): String? {
        val lower = name.lowercase()
        for ((key, values) in headers) {
            if (key.lowercase() == lower) return values.firstOrNull()
        }
        return null
    }
}

/**
 * Transporte HTTP injetável do [NuvoraClient]. O [request] lê o corpo inteiro
 * (respostas JSON); o [requestStream] devolve o corpo como stream (download de
 * arquivos — nunca carregar o arquivo inteiro em RAM). Quem chama
 * [requestStream] é dono do stream e deve fechá-lo.
 */
interface HttpTransport {
    fun request(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): RawResponse

    fun requestStream(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): StreamResponse {
        val raw = request(method, path, headers, bodyBytes)
        return StreamResponse(raw.status, raw.headers, raw.body.inputStream())
    }
}

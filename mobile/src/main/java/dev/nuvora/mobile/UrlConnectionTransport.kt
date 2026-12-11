package dev.nuvora.mobile

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Transporte real sobre [HttpURLConnection]. Timeouts de 15 s (connect) e
 * 30 s (read) por padrão; [probe] usa timeouts curtos (~5 s) para testar
 * qual endereço responde. Nunca usa chunked: todo corpo é enviado com
 * `Content-Length` fixo (`setFixedLengthStreamingMode`) — o servidor rejeita
 * `Transfer-Encoding: chunked` na entrada.
 */
class UrlConnectionTransport(
    private val baseUrl: String,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
) : HttpTransport {

    override fun request(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): RawResponse {
        val connection = openConnection(method, path, headers, bodyBytes)
        return try {
            val status = connection.responseCode
            val responseHeaders = readHeaders(connection)
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val body = stream?.readFully() ?: ByteArray(0)
            RawResponse(status, responseHeaders, body)
        } finally {
            connection.disconnect()
        }
    }

    override fun requestStream(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): StreamResponse {
        val connection = openConnection(method, path, headers, bodyBytes)
        val status = connection.responseCode
        val responseHeaders = readHeaders(connection)
        val stream: InputStream = if (status >= 400) {
            connection.errorStream ?: ByteArray(0).inputStream()
        } else {
            connection.inputStream
        }
        // O stream segura a conexão: quem chama fecha o stream e depois chama
        // disconnect() via [StreamResponse] — ver [NuvoraClient.download].
        return StreamResponse(status, responseHeaders, DisconnectingStream(stream, connection))
    }

    private fun openConnection(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): HttpURLConnection {
        val url = URL(baseUrl.trimEnd('/') + path)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        for ((name, value) in headers) {
            connection.setRequestProperty(name, value)
        }
        if (bodyBytes != null) {
            connection.doOutput = true
            // Content-Length sempre: nunca chunked.
            connection.setFixedLengthStreamingMode(bodyBytes.size)
            connection.outputStream.use { it.write(bodyBytes) }
        }
        return connection
    }

    private fun readHeaders(connection: HttpURLConnection): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        for ((key, values) in connection.headerFields) {
            if (key != null) out[key.lowercase()] = values
        }
        return out
    }

    private fun InputStream.readFully(): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Fecha o stream e desconecta — a conexão só é liberada no close. */
    private class DisconnectingStream(
        private val inner: InputStream,
        private val connection: HttpURLConnection,
    ) : InputStream() {
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
        override fun close() {
            try {
                inner.close()
            } finally {
                connection.disconnect()
            }
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        /** Timeouts curtos para testar qual endereço responde (local/remoto). */
        const val PROBE_TIMEOUT_MS = 5_000
    }
}

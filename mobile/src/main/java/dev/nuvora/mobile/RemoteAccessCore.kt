package dev.nuvora.mobile

import java.net.URI
import org.json.JSONObject

/**
 * Lógica pura do acesso remoto (rede local + Tailscale Funnel). Zero imports
 * Android.
 *
 * O app guarda dois endereços — o da rede local (`http://192.168.x.x:8800`)
 * e o remoto opcional (`https://<host>.<tailnet>.ts.net`) — e tenta o local
 * primeiro, caindo para o remoto quando o local não responde. A URL pública
 * vem do servidor (`GET /api/nuvora/remote-access`), mas o cliente também
 * sabe montá-la a partir de hostname + tailnet.
 */
object RemoteAccessCore {

    /** De onde um endereço veio: rede local, remoto (internet) ou inválido. */
    enum class AddressKind { LOCAL, REMOTE, INVALID }

    /** Qual endereço funcionou por último: `"local"`, `"remote"` ou null. */
    const val LAST_WORKING_LOCAL = "local"
    const val LAST_WORKING_REMOTE = "remote"

    /**
     * Normaliza um endereço digitado: aceita com ou sem esquema e com ou sem
     * porta, tira a barra final e o caminho. Sem esquema, usa `https` para
     * host `.ts.net` e `http` para o resto. Null quando não é um endereço
     * HTTP(S) válido.
     */
    fun normalizeAddress(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) {
            trimmed
        } else {
            val hostPart = trimmed.substringBefore('/').substringBefore(':')
            val scheme = if (hostPart.endsWith(".ts.net", ignoreCase = true)) "https" else "http"
            "$scheme://$trimmed"
        }
        return PairingCore.normalizeBaseUrl(withScheme)
    }

    /**
     * Classifica um endereço já normalizado (ou digitado): local quando o
     * host é da rede interna, remoto quando é um host público, inválido
     * quando não dá para parsear.
     */
    fun classifyAddress(raw: String?): AddressKind {
        val normalized = raw?.let { normalizeAddress(it) } ?: return AddressKind.INVALID
        return if (isLocalAddress(normalized)) AddressKind.LOCAL else AddressKind.REMOTE
    }

    /**
     * Verdadeiro quando o endereço é da rede local: `localhost`, `127.x.x.x`,
     * `10.x.x.x`, `192.168.x.x`, `172.16-31.x.x` ou `::1`. Falso para hosts
     * públicos (ex.: `*.ts.net`) e para endereços inválidos.
     */
    fun isLocalAddress(raw: String?): Boolean {
        val normalized = raw?.let { normalizeAddress(it) } ?: return false
        val host = runCatching { URI(normalized).host }.getOrNull()?.lowercase() ?: return false
        if (host == "localhost" || host == "::1" || host == "[::1]") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it < 0 || it > 255 }) return false
        return when (octets[0]) {
            10 -> true
            127 -> true
            192 -> octets[1] == 168
            172 -> octets[1] in 16..31
            else -> false
        }
    }

    /**
     * Monta a URL pública do Funnel: `https://<hostname>.<tailnet>.ts.net`.
     * Null quando o hostname ou o tailnet está vazio.
     */
    fun buildPublicUrl(hostname: String, tailnet: String): String? {
        val host = hostname.trim().lowercase()
        val tail = tailnet.trim().lowercase().removeSuffix(".ts.net")
        if (host.isEmpty() || tail.isEmpty()) return null
        if (host.contains('.') || host.contains('/') || host.contains(':')) return null
        if (tail.contains('/') || tail.contains(':')) return null
        return "https://$host.$tail.ts.net"
    }

    /** O tailnet de uma URL pública `https://<host>.<tailnet>.ts.net`, ou null. */
    fun tailnetFromPublicUrl(publicUrl: String?): String? {
        val host = publicUrl?.let { runCatching { URI(it.trim()).host }.getOrNull() } ?: return null
        if (!host.endsWith(".ts.net", ignoreCase = true)) return null
        val dot = host.indexOf('.')
        if (dot <= 0) return null
        return host.substring(dot + 1).lowercase()
    }

    /** O hostname de uma URL pública `https://<host>.<tailnet>.ts.net`, ou null. */
    fun hostnameFromPublicUrl(publicUrl: String?): String? {
        val host = publicUrl?.let { runCatching { URI(it.trim()).host }.getOrNull() } ?: return null
        if (!host.endsWith(".ts.net", ignoreCase = true)) return null
        val first = host.substringBefore('.')
        return first.takeIf { it.isNotEmpty() }?.lowercase()
    }

    /**
     * Ordem de tentativa de conexão: o endereço local primeiro e o remoto
     * depois — exceto quando o último que funcionou foi o remoto, aí o
     * remoto vai primeiro. Endereços vazios ou duplicados saem da lista.
     * Cada item é `"local"` ou `"remote"` com o endereço normalizado.
     */
    fun orderAttempts(
        localUrl: String?,
        remoteUrl: String?,
        lastWorking: String?,
    ): List<Pair<String, String>> {
        val local = localUrl?.let { normalizeAddress(it) }
        val remote = remoteUrl?.let { normalizeAddress(it) }
        val ordered = ArrayList<Pair<String, String>>()
        val firstRemote = lastWorking == LAST_WORKING_REMOTE
        val pairs = if (firstRemote) {
            listOf(LAST_WORKING_REMOTE to remote, LAST_WORKING_LOCAL to local)
        } else {
            listOf(LAST_WORKING_LOCAL to local, LAST_WORKING_REMOTE to remote)
        }
        for ((kind, url) in pairs) {
            if (url != null && ordered.none { it.second == url }) ordered.add(kind to url)
        }
        return ordered
    }

    /**
     * Parse do JSON de `GET /api/nuvora/remote-access` (e do POST, que
     * devolve o mesmo formato). Campos ausentes viram os padrões do
     * servidor: `serve` é `"off"`, `loginRequired` é false.
     */
    fun parseStatus(json: JSONObject): RemoteAccessStatus = RemoteAccessStatus.fromJson(json)

    /**
     * A URL pública do status, quando o Funnel está publicado: o `publicUrl`
     * do servidor quando vier, senão a montada a partir de hostname +
     * tailnet. Null quando não há publicação ativa.
     */
    fun publicUrlOf(status: RemoteAccessStatus): String? {
        if (status.serve != "funnel") return null
        status.publicUrl?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        val tailnet = status.publicUrl?.let { tailnetFromPublicUrl(it) }
            ?: status.tailnet?.takeIf { it.isNotBlank() }
            ?: return null
        if (status.hostname.isBlank()) return null
        return buildPublicUrl(status.hostname, tailnet)
    }
}

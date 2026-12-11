package dev.homedroid

import org.json.JSONObject

/**
 * Lógica pura do acesso remoto do Nuvora (Tailscale): validação do modo de
 * publicação e montagem da resposta do acesso remoto.
 *
 * O app do celular (módulo `:mobile`) e o painel web usam o mesmo formato:
 * `GET /api/nuvora/remote-access` e `POST /api/nuvora/remote-access` (admin)
 * devolvem `tailscaleEnabled`, `serve` (`off`, `tailnet` ou `funnel`),
 * `hostname`, `publicUrl`, `state`, `authUrl` e `loginRequired`. A URL pública
 * só existe com Funnel e o daemon Running — é o endereço https do tailnet
 * que o [Tailscale.status] já publica como `serveUrl`. Com o módulo
 * desligado, a resposta diz `tailscaleEnabled=false` e `state=Stopped`, sem
 * URL pública e sem link de login.
 */
object NuvoraRemoteAccessCore {
    /** Publicação desligada: o painel não ganha endereço https. */
    const val SERVE_OFF = "off"

    /** Publicação só na tailnet (Tailscale Serve). */
    const val SERVE_TAILNET = "tailnet"

    /** Publicação na internet (Tailscale Funnel). */
    const val SERVE_FUNNEL = "funnel"

    /** Os modos de publicação que o POST aceita. */
    val SERVE_MODES = setOf(SERVE_OFF, SERVE_TAILNET, SERVE_FUNNEL)

    /** Verdadeiro quando [serve] é um dos modos de publicação aceitos. */
    fun isValidServe(serve: String?): Boolean = serve in SERVE_MODES

    /**
     * A URL pública do servidor: o `serveUrl` do status, mas só quando o modo
     * é Funnel e o daemon está Running. Qualquer outra combinação — Tailnet,
     * desligado, aguardando login — não tem endereço público.
     */
    fun publicUrl(serve: String, state: String, serveUrl: String?): String? =
        if (serve == SERVE_FUNNEL && state == "Running") serveUrl?.takeIf { it.isNotBlank() } else null

    /** Verdadeiro quando o status traz um link de login do Tailscale. */
    fun loginRequired(authUrl: String?): Boolean = !authUrl.isNullOrBlank()

    /**
     * Monta o corpo da resposta do acesso remoto a partir do estado do módulo
     * e do [status] do [Tailscale.status]. Com o módulo desligado, [status]
     * é ignorado: `state` é `Stopped` e não há URL pública nem link de login.
     * O `serve` é o valor guardado em `Config.tailscaleServe`, mesmo com o
     * módulo desligado — desligar não apaga o modo escolhido.
     */
    fun response(tailscaleEnabled: Boolean, serve: String, hostname: String, status: JSONObject): JSONObject {
        val state = if (tailscaleEnabled) status.optString("state").ifEmpty { "Stopped" } else "Stopped"
        val authUrl = if (tailscaleEnabled) status.optString("authUrl").takeIf { it.isNotBlank() } else null
        val serveUrl = if (tailscaleEnabled) status.optString("serveUrl").takeIf { it.isNotBlank() } else null
        return JSONObject()
            .put("tailscaleEnabled", tailscaleEnabled)
            .put("serve", serve)
            .put("hostname", hostname)
            .put("publicUrl", publicUrl(serve, state, serveUrl) ?: JSONObject.NULL)
            .put("state", state)
            .put("authUrl", authUrl ?: JSONObject.NULL)
            .put("loginRequired", loginRequired(authUrl))
    }
}

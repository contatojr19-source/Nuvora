package dev.nuvora.mobile

import android.content.Context

/**
 * Guarda a sessão do Nuvora no celular (endereços do servidor + token +
 * usuário) em `SharedPreferences` privado, para o app reabrir já pareado
 * sem pedir login de novo. Android-acoplado por natureza (não é um Core).
 *
 * A senha **nunca** é guardada aqui: só o token de sessão, que o servidor
 * pode revogar a qualquer momento (logout, troca de senha, admin).
 *
 * Dois endereços: o da rede local (`local_url`) e o remoto opcional
 * (`remote_url`, ex.: o Funnel do Tailscale). `last_working` diz qual
 * respondeu por último (`"local"` ou `"remote"`) e é o primeiro a ser
 * tentado na próxima abertura. Migração: uma sessão antiga só tem
 * `base_url` — ele é classificado como local ou remoto na leitura.
 */
class SessionStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Sessão guardada: endereço efetivo, token e o usuário em JSON, mais os
     * dois endereços e qual funcionou por último. `baseUrl` é o endereço
     * que o app deve usar agora (o `last_working`, ou o local, ou o remoto).
     */
    data class SessionData(
        val baseUrl: String,
        val token: String,
        val userJson: String,
        val localUrl: String? = null,
        val remoteUrl: String? = null,
        val lastWorking: String? = null,
    )

    /** Guarda (ou substitui) a sessão atual, classificando o endereço. */
    fun save(baseUrl: String, token: String, userJson: String) {
        val normalized = RemoteAccessCore.normalizeAddress(baseUrl) ?: baseUrl.trimEnd('/')
        val (local, remote) = when (RemoteAccessCore.classifyAddress(normalized)) {
            RemoteAccessCore.AddressKind.LOCAL -> normalized to loadRemoteUrl()
            RemoteAccessCore.AddressKind.REMOTE -> loadLocalUrl() to normalized
            RemoteAccessCore.AddressKind.INVALID -> loadLocalUrl() to loadRemoteUrl()
        }
        val lastWorking = when (RemoteAccessCore.classifyAddress(normalized)) {
            RemoteAccessCore.AddressKind.LOCAL -> RemoteAccessCore.LAST_WORKING_LOCAL
            RemoteAccessCore.AddressKind.REMOTE -> RemoteAccessCore.LAST_WORKING_REMOTE
            RemoteAccessCore.AddressKind.INVALID -> loadLastWorking()
        }
        save(local, remote, lastWorking, token, userJson)
    }

    /** Guarda a sessão com os dois endereços e qual funcionou por último. */
    fun save(
        localUrl: String?,
        remoteUrl: String?,
        lastWorking: String?,
        token: String,
        userJson: String,
    ) {
        prefs.edit()
            .putString(KEY_LOCAL_URL, localUrl?.let { RemoteAccessCore.normalizeAddress(it) })
            .putString(KEY_REMOTE_URL, remoteUrl?.let { RemoteAccessCore.normalizeAddress(it) })
            .putString(KEY_LAST_WORKING, lastWorking)
            .putString(KEY_TOKEN, token)
            .putString(KEY_USER_JSON, userJson)
            .apply()
    }

    /** Guarda só os endereços (ex.: após o teste de conexão no login). */
    fun saveAddresses(localUrl: String?, remoteUrl: String?, lastWorking: String?) {
        prefs.edit()
            .putString(KEY_LOCAL_URL, localUrl?.let { RemoteAccessCore.normalizeAddress(it) })
            .putString(KEY_REMOTE_URL, remoteUrl?.let { RemoteAccessCore.normalizeAddress(it) })
            .putString(KEY_LAST_WORKING, lastWorking)
            .apply()
    }

    /** Marca qual endereço funcionou por último, sem mexer no resto. */
    fun updateLastWorking(lastWorking: String) {
        prefs.edit().putString(KEY_LAST_WORKING, lastWorking).apply()
    }

    /** A sessão guardada, ou null quando nunca houve login (ou após [clear]). */
    fun load(): SessionData? {
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        val userJson = prefs.getString(KEY_USER_JSON, null) ?: return null
        val local = loadLocalUrl()
        val remote = loadRemoteUrl()
        val lastWorking = loadLastWorking()
        val effective = when {
            lastWorking == RemoteAccessCore.LAST_WORKING_REMOTE && remote != null -> remote
            lastWorking == RemoteAccessCore.LAST_WORKING_LOCAL && local != null -> local
            local != null -> local
            remote != null -> remote
            else -> return null
        }
        return SessionData(effective, token, userJson, local, remote, lastWorking)
    }

    private fun loadLocalUrl(): String? {
        prefs.getString(KEY_LOCAL_URL, null)?.let { return it }
        // Migração: sessão antiga só tem `base_url` — classifica e usa.
        val legacy = prefs.getString(KEY_BASE_URL, null) ?: return null
        val normalized = RemoteAccessCore.normalizeAddress(legacy) ?: return null
        return if (RemoteAccessCore.classifyAddress(normalized) == RemoteAccessCore.AddressKind.LOCAL) {
            normalized
        } else null
    }

    private fun loadRemoteUrl(): String? {
        prefs.getString(KEY_REMOTE_URL, null)?.let { return it }
        val legacy = prefs.getString(KEY_BASE_URL, null) ?: return null
        val normalized = RemoteAccessCore.normalizeAddress(legacy) ?: return null
        return if (RemoteAccessCore.classifyAddress(normalized) == RemoteAccessCore.AddressKind.REMOTE) {
            normalized
        } else null
    }

    private fun loadLastWorking(): String? {
        prefs.getString(KEY_LAST_WORKING, null)?.let { return it }
        // Migração: sem `last_working`, o endereço legado é o que funcionava.
        val legacy = prefs.getString(KEY_BASE_URL, null) ?: return null
        return when (RemoteAccessCore.classifyAddress(legacy)) {
            RemoteAccessCore.AddressKind.LOCAL -> RemoteAccessCore.LAST_WORKING_LOCAL
            RemoteAccessCore.AddressKind.REMOTE -> RemoteAccessCore.LAST_WORKING_REMOTE
            RemoteAccessCore.AddressKind.INVALID -> null
        }
    }

    /** Esquece a sessão guardada (logout). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "nuvora_session"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_LOCAL_URL = "local_url"
        private const val KEY_REMOTE_URL = "remote_url"
        private const val KEY_LAST_WORKING = "last_working"
        private const val KEY_TOKEN = "token"
        private const val KEY_USER_JSON = "user_json"
    }
}

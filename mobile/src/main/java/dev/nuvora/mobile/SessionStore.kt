package dev.nuvora.mobile

import android.content.Context

/**
 * Guarda a sessão do Nuvora no celular (endereço do servidor + token +
 * usuário) em `SharedPreferences` privado, para o app reabrir já pareado
 * sem pedir login de novo. Android-acoplado por natureza (não é um Core).
 *
 * A senha **nunca** é guardada aqui: só o token de sessão, que o servidor
 * pode revogar a qualquer momento (logout, troca de senha, admin).
 */
class SessionStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Sessão guardada: endereço, token e o usuário em JSON. */
    data class SessionData(val baseUrl: String, val token: String, val userJson: String)

    /** Guarda (ou substitui) a sessão atual. */
    fun save(baseUrl: String, token: String, userJson: String) {
        prefs.edit()
            .putString(KEY_BASE_URL, baseUrl)
            .putString(KEY_TOKEN, token)
            .putString(KEY_USER_JSON, userJson)
            .apply()
    }

    /** A sessão guardada, ou null quando nunca houve login (ou após [clear]). */
    fun load(): SessionData? {
        val baseUrl = prefs.getString(KEY_BASE_URL, null) ?: return null
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        val userJson = prefs.getString(KEY_USER_JSON, null) ?: return null
        return SessionData(baseUrl, token, userJson)
    }

    /** Esquece a sessão guardada (logout). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "nuvora_session"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_USER_JSON = "user_json"
    }
}

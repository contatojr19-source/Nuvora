package dev.nuvora.mobile

import android.content.Context
import java.io.IOException
import java.net.UnknownHostException
import org.json.JSONObject

/**
 * Atalhos partilhados pelas telas do app: reconstruir o cliente a partir da
 * sessão guardada, ler o usuário guardado, guardar a sessão após o login e
 * traduzir erros da API/rede para texto claro. Activities finas usam isto
 * em vez de repetir a mesma lógica.
 */
object ClientHelper {

    /** Cliente com o token guardado, ou null quando não há sessão salva. */
    fun clientFor(context: Context): NuvoraClient? {
        val session = SessionStore(context).load() ?: return null
        val client = NuvoraClient(session.baseUrl, UrlConnectionTransport(session.baseUrl))
        client.setToken(session.token)
        return client
    }

    /** O usuário guardado na sessão, ou null quando não há sessão salva. */
    fun currentUser(context: Context): NuvoraUser? {
        val session = SessionStore(context).load() ?: return null
        return runCatching { NuvoraUser.fromJson(JSONObject(session.userJson)) }.getOrNull()
    }

    /**
     * Guarda a sessão após login ou troca de senha. Não faz nada quando o
     * cliente não tem token (o login falhou sem token, por exemplo).
     */
    fun saveSession(context: Context, baseUrl: String, client: NuvoraClient, user: NuvoraUser) {
        val token = client.sessionToken() ?: return
        SessionStore(context).save(baseUrl, token, user.toJson().toString())
    }

    /** Mensagem de erro legível para um erro da API ou de rede. */
    fun friendlyError(context: Context, error: Throwable): String {
        if (error is NuvoraApiException) {
            return when (error.status) {
                401, 403 -> context.getString(R.string.error_invalid_credentials)
                429 -> context.getString(
                    R.string.error_too_many_attempts,
                    error.retryAfterSeconds ?: 60L,
                )
                413, 507 -> context.getString(R.string.error_quota)
                else -> context.getString(R.string.error_generic, error.message ?: error.code)
            }
        }
        if (error is UnknownHostException || error is IOException) {
            return context.getString(R.string.error_no_connection)
        }
        return context.getString(R.string.error_generic, error.message ?: "")
    }

    /** Tamanho em bytes formatado (B, KB, MB, GB, TB) com uma casa decimal. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        return String.format("%.1f %s", value, units[unit])
    }

    /** Data/hora curta (dd/MM/yyyy HH:mm) a partir de epoch ms. */
    fun formatDate(epochMs: Long): String {
        val format = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.getDefault())
        return format.format(java.util.Date(epochMs))
    }
}

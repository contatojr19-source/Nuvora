package dev.nuvora.mobile

import java.io.InputStream
import java.net.URLEncoder
import org.json.JSONObject

/**
 * Cliente da API Nuvora (`/api/nuvora/...`, base `http://<host>:8800`).
 *
 * Zero imports `android.*`: o transporte HTTP é injetável ([HttpTransport]) e
 * o parse é com `org.json` (presente no `android.jar`; nos testes JVM vem do
 * `testImplementation`). Autenticação por token de sessão: o login lê o token
 * do header `Set-Cookie: nuvora_session=<token>` (o JSON de login não traz o
 * token) e as demais chamadas mandam `Authorization: Bearer <token>` mais o
 * header `X-Homedroid-Request: 1` (proteção CSRF do servidor).
 *
 * Erros HTTP viram [NuvoraApiException] com o status, o código estável do
 * servidor e a mensagem; 429 traz `retryAfterSeconds` e o 409 de offset traz
 * `serverOffset` (o offset correto para retomar o upload).
 */
class NuvoraClient(
    baseUrl: String,
    private val transport: HttpTransport,
) {
    /** Base sem barra final, ex.: `http://192.168.1.10:8800`. */
    val baseUrl: String = baseUrl.trimEnd('/')

    private var token: String? = null

    /** Define o token de sessão (ex.: restaurado do [SessionStore]). */
    fun setToken(newToken: String?) {
        token = newToken
    }

    /** Esquece o token de sessão (logout local). */
    fun clearToken() {
        token = null
    }

    /** O token de sessão atual (para guardar no [SessionStore] após o login). */
    fun sessionToken(): String? = token

    // --- status e sessão ----------------------------------------------------

    /** `GET /api/nuvora/status` (público): confirma que é um servidor Nuvora. */
    fun status(): ServerStatus =
        ServerStatus.fromJson(json("GET", "/api/nuvora/status"))

    /**
     * `POST /api/nuvora/login`: autentica e guarda o token lido do
     * `Set-Cookie`. A senha nunca é guardada — só o token, em memória.
     */
    fun login(email: String, password: String): NuvoraUser {
        val body = JSONObject().put("email", email).put("password", password)
        val raw = request("POST", "/api/nuvora/login", jsonBody = body)
        val newToken = extractSessionToken(raw)
            ?: throw IllegalStateException("O login deu certo, mas o servidor não retornou um cookie de sessão")
        token = newToken
        return NuvoraUser.fromJson(JSONObject(raw.bodyText()).getJSONObject("user"))
    }

    /** `GET /api/nuvora/me`: o usuário da sessão atual. */
    fun me(): NuvoraUser =
        NuvoraUser.fromJson(json("GET", "/api/nuvora/me"))

    /** `POST /api/nuvora/logout`: revoga a sessão atual e esquece o token. */
    fun logout() {
        runCatching { request("POST", "/api/nuvora/logout") }
        clearToken()
    }

    /** `POST /api/nuvora/logout-all`: revoga todas as sessões do usuário. */
    fun logoutAll() {
        request("POST", "/api/nuvora/logout-all")
        clearToken()
    }

    /**
     * `POST /api/nuvora/change-password`: troca a senha e emite uma sessão
     * nova (o servidor revoga todas as sessões antigas); o token novo é
     * guardado como no login.
     */
    fun changePassword(current: String, password: String, confirm: String): NuvoraUser {
        val body = JSONObject()
            .put("currentPassword", current)
            .put("password", password)
            .put("confirmPassword", confirm)
        val raw = request("POST", "/api/nuvora/change-password", jsonBody = body)
        extractSessionToken(raw)?.let { token = it }
        return NuvoraUser.fromJson(JSONObject(raw.bodyText()).getJSONObject("user"))
    }

    // --- arquivos -----------------------------------------------------------

    /**
     * `GET /api/nuvora/files`: lista uma pasta (raiz quando `parentId` é null),
     * busca por nome (`query`), só favoritos ou só recentes. Paginação com
     * `limit` (máx. 200 no servidor) e `offset`.
     */
    fun listFiles(
        parentId: String? = null,
        query: String? = null,
        favorites: Boolean = false,
        recent: Boolean = false,
        limit: Int? = null,
        offset: Long? = null,
    ): FileList {
        val params = LinkedHashMap<String, String>()
        parentId?.let { params["parentId"] = it }
        query?.takeIf { it.isNotBlank() }?.let { params["q"] = it }
        if (favorites) params["favorites"] = "1"
        if (recent) params["recent"] = "1"
        limit?.let { params["limit"] = it.toString() }
        offset?.let { params["offset"] = it.toString() }
        val json = json("GET", "/api/nuvora/files" + queryString(params))
        val files = json.optJSONArray("files").orEmpty()
            .map { NuvoraFile.fromJson(it as JSONObject) }
        val parent = if (json.isNull("parent")) null
            else NuvoraFile.fromJson(json.getJSONObject("parent"))
        return FileList(files, parent)
    }

    /** `GET /api/nuvora/files/{id}`: metadados + `downloadUrl`. */
    fun getFile(id: String): NuvoraFile =
        NuvoraFile.fromJson(json("GET", "/api/nuvora/files/${encode(id)}"))

    /** `POST /api/nuvora/files/mkdir`: cria uma pasta; devolve o id. */
    fun mkdir(parentId: String?, name: String): String {
        val body = JSONObject().put("name", name)
        parentId?.let { body.put("parentId", it) }
        return json("POST", "/api/nuvora/files/mkdir", jsonBody = body).getString("id")
    }

    /** `POST /api/nuvora/files/{id}/rename` `{name}`. */
    fun rename(id: String, name: String) {
        val body = JSONObject().put("name", name)
        request("POST", "/api/nuvora/files/${encode(id)}/rename", jsonBody = body)
    }

    /** `POST /api/nuvora/files/{id}/trash`: move para a lixeira (soft-delete). */
    fun trash(id: String) {
        request("POST", "/api/nuvora/files/${encode(id)}/trash")
    }

    /** `POST /api/nuvora/files/{id}/restore`: volta da lixeira. */
    fun restore(id: String) {
        request("POST", "/api/nuvora/files/${encode(id)}/restore")
    }

    /** `DELETE /api/nuvora/files/{id}`: exclusão permanente (só da lixeira). */
    fun delete(id: String) {
        request("DELETE", "/api/nuvora/files/${encode(id)}")
    }

    /**
     * `GET /api/nuvora/trash`: arquivos na lixeira (do usuário; o admin vê
     * os de todos). Paginação com `limit` (máx. 200 no servidor) e `offset`.
     */
    fun listTrash(limit: Int? = null, offset: Long? = null): List<NuvoraFile> {
        val params = LinkedHashMap<String, String>()
        limit?.let { params["limit"] = it.toString() }
        offset?.let { params["offset"] = it.toString() }
        val json = json("GET", "/api/nuvora/trash" + queryString(params))
        return json.optJSONArray("files").orEmpty()
            .map { NuvoraFile.fromJson(it as JSONObject) }
    }

    /**
     * `POST /api/nuvora/files/{id}/favorite` `{favorite}`: marca ou desmarca
     * o favorito; devolve o estado final.
     */
    fun favorite(id: String, fav: Boolean): Boolean {
        val body = JSONObject().put("favorite", fav)
        return json("POST", "/api/nuvora/files/${encode(id)}/favorite", jsonBody = body)
            .optBoolean("favorite", fav)
    }

    /**
     * `GET /api/nuvora/files/{id}/download` com streaming: o corpo chega por
     * [DownloadResult.stream] e **nunca** é carregado inteiro em RAM. Quem
     * chama é dono do stream e deve fechá-lo. `range` é o valor cru do header
     * `Range`, ex.: `bytes=0-1023`; `inline=true` pede `inline=1` (reprodução).
     */
    fun download(id: String, range: String? = null, inline: Boolean = false): DownloadResult {
        val headers = mutableMapOf<String, String>()
        range?.let { headers["Range"] = it }
        val path = "/api/nuvora/files/${encode(id)}/download" + if (inline) "?inline=1" else ""
        val response = transport.requestStream("GET", path, authHeaders(headers), null)
        if (response.status >= 400) {
            val errorBody = response.stream.readBytes()
            response.stream.close()
            throw errorFrom(response.status, response.headers, errorBody)
        }
        return DownloadResult(
            status = response.status,
            contentLength = response.header("Content-Length")?.toLongOrNull(),
            contentRange = response.header("Content-Range"),
            stream = response.stream,
        )
    }

    // --- upload resumível (TUS) ----------------------------------------------

    /**
     * `POST /api/nuvora/upload/create`: abre uma sessão de upload; devolve o
     * `uploadId` com offset 0. `sha256` é opcional (verificado no complete).
     */
    fun createUpload(filename: String, parentId: String?, totalBytes: Long, sha256: String? = null): UploadSession {
        val body = JSONObject().put("filename", filename).put("totalBytes", totalBytes)
        parentId?.let { body.put("parentId", it) }
        sha256?.let { body.put("sha256", it) }
        val raw = request("POST", "/api/nuvora/upload/create", jsonBody = body)
        return UploadSession.fromJson(JSONObject(raw.bodyText()))
    }

    /**
     * `PATCH /api/nuvora/upload/{id}`: envia um chunk a partir de `offset`
     * (header `Upload-Offset`, `Content-Length` obrigatório, nunca chunked).
     * Devolve o novo offset do servidor (header `Upload-Offset` do 204).
     * Divergência de offset é 409 com o offset correto em
     * [NuvoraApiException.serverOffset].
     */
    fun uploadChunk(uploadId: String, offset: Long, bytes: ByteArray): Long {
        val headers = mapOf(
            "Upload-Offset" to offset.toString(),
            "Tus-Resumable" to "1.0.0",
            "Content-Type" to "application/offset+octet-stream",
        )
        val raw = request("PATCH", "/api/nuvora/upload/${encode(uploadId)}", headers, bytes)
        return raw.header("Upload-Offset")?.toLongOrNull() ?: (offset + bytes.size)
    }

    /**
     * `HEAD /api/nuvora/upload/{id}`: retomada — devolve o offset atual do
     * servidor e o tamanho total, sem corpo.
     */
    fun headUpload(id: String): UploadSession {
        val raw = request("HEAD", "/api/nuvora/upload/${encode(id)}")
        return UploadSession(
            uploadId = id,
            offset = raw.header("Upload-Offset")?.toLongOrNull() ?: 0L,
            totalBytes = raw.header("Upload-Length")?.toLongOrNull() ?: 0L,
        )
    }

    /**
     * `POST /api/nuvora/upload/{id}/complete`: publica o arquivo; devolve o
     * `fileId` e, quando houver dedup, o `duplicateOf` (aviso — o cliente
     * decide manter os dois ou usar o existente).
     */
    fun completeUpload(id: String): CompleteUploadResult =
        CompleteUploadResult.fromJson(json("POST", "/api/nuvora/upload/${encode(id)}/complete"))

    /** `DELETE /api/nuvora/upload/{id}`: aborta e apaga o `.part`. */
    fun abortUpload(id: String) {
        request("DELETE", "/api/nuvora/upload/${encode(id)}")
    }

    // --- álbuns ---------------------------------------------------------------

    /** `GET /api/nuvora/albums`: álbuns do usuário + compartilhados com ele. */
    fun listAlbums(): List<Album> =
        json("GET", "/api/nuvora/albums").optJSONArray("albums").orEmpty()
            .map { Album.fromJson(it as JSONObject) }

    /** `POST /api/nuvora/albums` `{name}`: cria um álbum; devolve o id. */
    fun createAlbum(name: String): String {
        val body = JSONObject().put("name", name)
        return json("POST", "/api/nuvora/albums", jsonBody = body).getString("id")
    }

    /** `GET /api/nuvora/albums/{id}`: o álbum e seus arquivos. */
    fun getAlbum(id: String): Album =
        Album.fromJson(json("GET", "/api/nuvora/albums/${encode(id)}"))

    /** `POST /api/nuvora/albums/{id}/files` `{fileId}`: adiciona ao álbum. */
    fun addAlbumFile(albumId: String, fileId: String) {
        val body = JSONObject().put("fileId", fileId)
        request("POST", "/api/nuvora/albums/${encode(albumId)}/files", jsonBody = body)
    }

    /** `DELETE /api/nuvora/albums/{id}/files/{fileId}`: tira do álbum. */
    fun removeAlbumFile(albumId: String, fileId: String) {
        request("DELETE", "/api/nuvora/albums/${encode(albumId)}/files/${encode(fileId)}")
    }

    /**
     * `POST /api/nuvora/albums/{id}/share` `{userId, permission}`: compartilha
     * o álbum (`permission` é `view` ou `download`).
     */
    fun shareAlbum(albumId: String, userId: String, permission: String) {
        val body = JSONObject().put("userId", userId).put("permission", permission)
        request("POST", "/api/nuvora/albums/${encode(albumId)}/share", jsonBody = body)
    }

    // --- armazenamento ---------------------------------------------------------

    /** `GET /api/nuvora/storage`: espaço do HD e uso por usuário. */
    fun storage(): StorageInfo =
        StorageInfo.fromJson(json("GET", "/api/nuvora/storage"))

    // --- admin -----------------------------------------------------------------

    /** `GET /api/nuvora/users` (admin): todos os usuários. */
    fun listUsers(): List<NuvoraUser> =
        json("GET", "/api/nuvora/users").optJSONArray("users").orEmpty()
            .map { NuvoraUser.fromJson(it as JSONObject) }

    /**
     * `POST /api/nuvora/invites` (admin): cria um convite; devolve o convite
     * com o link (o token em claro não volta do servidor — o link traz o
     * placeholder; o convite é aceito pela página de login).
     */
    fun createInvite(email: String, role: String? = null, quotaBytes: Long? = null): Invite {
        val body = JSONObject().put("email", email)
        role?.let { body.put("role", it) }
        quotaBytes?.let { body.put("quotaBytes", it) }
        return Invite.fromJson(json("POST", "/api/nuvora/invites", jsonBody = body))
    }

    /** `GET /api/nuvora/invites` (admin): convites pendentes e usados. */
    fun listInvites(): List<Invite> =
        json("GET", "/api/nuvora/invites").optJSONArray("invites").orEmpty()
            .map { Invite.fromJson(it as JSONObject) }

    /** `DELETE /api/nuvora/invites/{id}` (admin): revoga o convite. */
    fun deleteInvite(id: String) {
        request("DELETE", "/api/nuvora/invites/${encode(id)}")
    }

    /**
     * `PATCH /api/nuvora/users/{id}` (admin): edita nome, quota, papel ou
     * desabilitado (só os campos não-nulos de [fields]); devolve o usuário.
     */
    fun updateUser(id: String, fields: UserUpdate): NuvoraUser {
        val body = JSONObject()
        fields.name?.let { body.put("name", it) }
        fields.quotaBytes?.let { body.put("quotaBytes", it) }
        fields.role?.let { body.put("role", it) }
        fields.disabled?.let { body.put("disabled", it) }
        return NuvoraUser.fromJson(
            json("PATCH", "/api/nuvora/users/${encode(id)}", jsonBody = body).getJSONObject("user"),
        )
    }

    /** `DELETE /api/nuvora/users/{id}` (admin): exclui o usuário. */
    fun deleteUser(id: String) {
        request("DELETE", "/api/nuvora/users/${encode(id)}")
    }

    /** `GET /api/nuvora/sessions` (admin): sessões ativas por usuário. */
    fun listSessions(): List<NuvoraSession> =
        json("GET", "/api/nuvora/sessions").optJSONArray("sessions").orEmpty()
            .map { NuvoraSession.fromJson(it as JSONObject) }

    /** `DELETE /api/nuvora/sessions/{id}`: revoga uma sessão (dono ou admin). */
    fun revokeSession(id: String) {
        request("DELETE", "/api/nuvora/sessions/${encode(id)}")
    }

    /** `GET /api/nuvora/audit?limit=` (admin): últimos eventos de auditoria. */
    fun audit(limit: Int? = null): List<AuditEvent> {
        val path = "/api/nuvora/audit" + if (limit != null) "?limit=$limit" else ""
        return json("GET", path).optJSONArray("events").orEmpty()
            .map { AuditEvent.fromJson(it as JSONObject) }
    }

    // --- acesso remoto (Tailscale Funnel) --------------------------------------

    /**
     * `GET /api/nuvora/remote-access` (admin): estado do Tailscale, modo de
     * publicação (`off`, `tailnet` ou `funnel`), URL pública e link de login
     * quando o Tailscale precisa de autenticação.
     */
    fun getRemoteAccess(): RemoteAccessStatus =
        RemoteAccessStatus.fromJson(json("GET", "/api/nuvora/remote-access"))

    /**
     * `POST /api/nuvora/remote-access` `{serve}` (admin): muda o modo de
     * publicação (`off`, `tailnet` ou `funnel`); devolve o estado novo.
     * Erros: 400 `INVALID_SERVE`, 409 `TAILSCALE_DISABLED`.
     */
    fun setRemoteAccess(serve: String): RemoteAccessStatus {
        val body = JSONObject().put("serve", serve)
        return RemoteAccessStatus.fromJson(json("POST", "/api/nuvora/remote-access", jsonBody = body))
    }

    // --- pareamento por QR (opcional) -------------------------------------------

    /**
     * `GET /api/nuvora/pairing/{token}` (público): valida o token de
     * pareamento do QR e devolve o nome do servidor. O pareamento principal
     * continua sendo endereço manual + login de admin; o QR é só opção extra.
     */
    fun validatePairing(token: String): PairingValidation =
        PairingValidation.fromJson(json("GET", "/api/nuvora/pairing/${encode(token)}"))

    // --- infra ------------------------------------------------------------------

    /** Requisição JSON: devolve o corpo parseado (ou lança [NuvoraApiException]). */
    private fun json(method: String, path: String, jsonBody: JSONObject? = null): JSONObject {
        val raw = request(method, path, jsonBody = jsonBody)
        val text = raw.bodyText()
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /**
     * Requisição crua com os headers de auth. `extraHeaders` soma aos
     * padrões; `jsonBody` vira corpo JSON; `bodyBytes` é corpo binário cru.
     */
    private fun request(
        method: String,
        path: String,
        extraHeaders: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null,
        jsonBody: JSONObject? = null,
    ): RawResponse {
        val headers = authHeaders(extraHeaders)
        val body = when {
            jsonBody != null -> {
                headers["Content-Type"] = "application/json; charset=utf-8"
                jsonBody.toString().toByteArray(Charsets.UTF_8)
            }
            else -> bodyBytes
        }
        val raw = transport.request(method, path, headers, body)
        if (raw.status >= 400) throw errorFrom(raw.status, raw.headers, raw.body)
        return raw
    }

    /** Headers de toda chamada autenticada: Bearer + proteção CSRF. */
    private fun authHeaders(extra: Map<String, String> = emptyMap()): MutableMap<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["X-Homedroid-Request"] = "1"
        token?.let { headers["Authorization"] = "Bearer $it" }
        headers.putAll(extra)
        return headers
    }

    /** Extrai o token de `Set-Cookie: nuvora_session=<token>; ...`. */
    private fun extractSessionToken(raw: RawResponse): String? {
        val cookies = raw.headers.entries
            .filter { (key, _) -> key.equals("set-cookie", ignoreCase = true) }
            .flatMap { (_, values) -> values }
        for (cookie in cookies) {
            val first = cookie.split(';').firstOrNull()?.trim() ?: continue
            if (first.startsWith("$SESSION_COOKIE=")) {
                return first.removePrefix("$SESSION_COOKIE=").takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    /** Monta a exceção a partir do status, dos headers e do corpo de erro. */
    private fun errorFrom(status: Int, headers: Map<String, List<String>>, body: ByteArray): NuvoraApiException {
        val text = body.toString(Charsets.UTF_8)
        var message = "HTTP $status"
        var code = "HTTP_$status"
        runCatching {
            val json = JSONObject(text)
            json.optString("error").takeIf { it.isNotEmpty() }?.let { message = it }
            json.optString("code").takeIf { it.isNotEmpty() }?.let { code = it }
        }
        val retryAfter = header(headers, "Retry-After")?.toLongOrNull()
            ?: runCatching { JSONObject(text).optLong("retryAfter") }
                .getOrNull()?.takeIf { it > 0 }
        val serverOffset = header(headers, "Upload-Offset")?.toLongOrNull()
        return NuvoraApiException(status, code, message, retryAfter, serverOffset)
    }

    /** Primeiro valor do header [name] num mapa de headers, sem diferenciar maiúsculas. */
    private fun header(headers: Map<String, List<String>>, name: String): String? {
        val lower = name.lowercase()
        for ((key, values) in headers) {
            if (key.lowercase() == lower) return values.firstOrNull()
        }
        return null
    }

    private fun queryString(params: Map<String, String>): String {
        if (params.isEmpty()) return ""
        return "?" + params.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    companion object {
        const val SESSION_COOKIE = "nuvora_session"
    }
}

/** Resultado de [NuvoraClient.download]: metadados + stream do corpo. */
data class DownloadResult(
    val status: Int,
    val contentLength: Long?,
    val contentRange: String?,
    val stream: InputStream,
)

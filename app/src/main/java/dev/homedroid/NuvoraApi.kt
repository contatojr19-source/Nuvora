package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Erro HTTP da API Nuvora, com código estável para o cliente traduzir
 * (desenho §2h): o corpo é sempre `{"error": "...", "code": "..."}`. Os
 * handlers lançam e o [NuvoraApi.handle] converte em [Response]; nada vaza
 * detalhe interno além da mensagem genérica.
 */
class NuvoraApiError(
    /** Status HTTP da resposta. */
    val status: Int,
    message: String,
    /** Código estável (ex.: `SETUP_DONE`, `OFFSET_MISMATCH`). */
    val code: String,
    /** Headers extras da resposta (ex.: `Upload-Offset` no 409 de offset). */
    val headers: Map<String, String> = emptyMap(),
) : Exception(message)

/**
 * A API HTTP do Nuvora (módulo M3 da Fase 2, desenho §2c/§2d): roteamento
 * /api/nuvora/...` + páginas /nuvora/...`, com auth própria.
 *
 * Separação do dashboard (desenho §2c, risco 2): as rotas Nuvora nunca passam
 * por `Dashboard.authorized()` nem aceitam a sessão `homedroid_session` — a
 * sessão Nuvora é outra (cookie `nuvora_session` ou `Authorization: Bearer`),
 * validada contra a tabela `sessions` do SQLite. Um membro da família
 * autenticado no Nuvora não alcança nenhuma rota /api/...` do Homedroid.
 *
 * - CSRF: [AuthSecurity.browserAllowed] é checado **antes** da auth própria,
 *   em toda rota /api/nuvora/...` (o cliente web manda `X-Homedroid-Request: 1`,
 *   como o `api()` do `dashboard.html`).
 * - Rate limiting: segunda instância de [AuthSecurity] (`cfg.nuvoraAuth`),
 *   aplicada **só** a login, setup, aceite de convite e validação de
 *   pareamento (5 tentativas por peer, 50 globais, cooldown de 15 min).
 *   Endpoints autenticados de leitura e uso normal não têm rate limit por IP.
 * - Single-node: `peer != null` (requisição encaminhada de outro telefone do
 *   cluster) responde 403 — o Nuvora vive num só aparelho por definição.
 * - Arquivos/álbuns/lixeira vivem no [NuvoraFiles]; o upload resumível (TUS)
 *   no [NuvoraUpload]. Este arquivo só roteia e resolve sessão/admin.
 *
 * Sobre o cookie: o desenho pede `Path=/nuvora`, mas um cookie com esse
 * caminho **não** é enviado pelo navegador a /api/nuvora/...` (o caminho do
 * cookie precisa ser prefixo do caminho da requisição), e as páginas web
 * precisam dele justamente para chamar a API. Por isso o cookie sai com
 * `Path=/api/nuvora`: o escopo continua restrito (só a API Nuvora o recebe —
 * nunca as rotas /api/...` do dashboard), e a sessão por cookie funciona no
 * navegador. As páginas em /nuvora/...` não precisam do cookie.
 */
class NuvoraApi(ctx: Context, paths: Paths, cfg: Config) {
    private val appCtx: Context = ctx.applicationContext
    private val store = NuvoraStore(paths)
    private val auth = NuvoraAuth(store)
    private val setup = NuvoraSetup(store, ctx)
    private val maintenance = NuvoraMaintenance(store)
    private val files = NuvoraFiles(store, auth, setup)
    private val upload = NuvoraUpload(store, auth, setup)
    private val rateLimit = AuthSecurity(cfg.nuvoraAuth, persist = { cfg.nuvoraAuth = it })
    private val config = cfg
    private val tailscale = Tailscale(paths, config)

    /** Páginas web da família, lidas uma vez dos assets (só mudam com o app). */
    private val setupPage by lazy { appCtx.assets.open("nuvora/setup.html").use { it.readBytes() } }
    private val loginPage by lazy { appCtx.assets.open("nuvora/login.html").use { it.readBytes() } }
    private val pairPage by lazy { appCtx.assets.open("nuvora/pair.html").use { it.readBytes() } }

    /**
     * Entrada de tudo que é Nuvora: o `Dashboard` desvia para cá antes do gate
     * `authorized(r)`. Páginas /nuvora/...` são públicas; a API passa por CSRF
     * e depois pelo roteamento com auth própria.
     */
    fun handle(r: Request): Response {
        if (r.peer != null) return error(403, "O Nuvora é de nó único", CODE_FORBIDDEN)
        if (r.path == "/nuvora" || r.path.startsWith("/nuvora/")) return webPage(r)
        if (!r.path.startsWith("/api/nuvora/")) return error(404, "endpoint não encontrado", CODE_NOT_FOUND)
        if (!AuthSecurity.browserAllowed(r.method, r.headers)) {
            return error(403, "Use o Nuvora pelo endereço dele mesmo", CODE_FORBIDDEN)
        }
        return try {
            route(r)
        } catch (e: NuvoraApiError) {
            error(e)
        } catch (_: JSONException) {
            error(400, "JSON inválido", CODE_INVALID_REQUEST)
        } catch (_: IllegalArgumentException) {
            error(400, "solicitação inválida", CODE_INVALID_REQUEST)
        } catch (_: IllegalStateException) {
            error(409, "conflict", CODE_CONFLICT)
        } catch (_: Exception) {
            error(500, "a solicitação falhou", CODE_INTERNAL)
        }
    }

    /** Fecha o store (chamado em `Dashboard.stop()`). */
    fun close() {
        store.close()
    }

    /**
     * Uma passada de manutenção (expiração de uploads, purga da lixeira,
     * backup do banco): só roda com o setup feito e o HD presente — sem HD,
     * [NuvoraMaintenance.runOnce] ainda expira os uploads no banco, usando o
     * caminho guardado em `meta`. Nunca lança: uma falha aqui não pode matar
     * o agendamento do `ServerService`.
     */
    fun runMaintenance() {
        runCatching {
            if (!setup.isSetupDone()) return@runCatching
            val root = setup.hdRoot() ?: storedHdRoot() ?: return@runCatching
            maintenance.runOnce(root)
            upload.dropDigestsForFinished()
        }.onFailure { Jobs.line("a manutenção do Nuvora falhou: ${it.message}") }
    }

    // --- roteamento -----------------------------------------------------------------------

    private fun route(r: Request): Response {
        val seg = r.path.removePrefix("/api/nuvora/").split('/').filter { it.isNotEmpty() }
        return when {
            r.method == "GET" && seg == listOf("status") -> status()
            r.method == "POST" && seg == listOf("setup") -> setup(r)
            r.method == "POST" && seg == listOf("login") -> login(r)
            r.method == "POST" && seg == listOf("logout") -> logout(r)
            r.method == "POST" && seg == listOf("logout-all") -> logoutAll(r)
            r.method == "GET" && seg == listOf("me") -> Response.json(userJson(requireSession(r)))
            r.method == "POST" && seg == listOf("change-password") -> changePassword(r)
            r.method == "GET" && seg == listOf("users") -> listUsers(r)
            r.method == "PATCH" && seg.size == 2 && seg[0] == "users" -> updateUser(r, seg[1])
            r.method == "DELETE" && seg.size == 2 && seg[0] == "users" -> deleteUser(r, seg[1])
            r.method == "POST" && seg == listOf("invites") -> createInvite(r)
            r.method == "GET" && seg == listOf("invites") -> listInvites(r)
            r.method == "DELETE" && seg.size == 2 && seg[0] == "invites" -> deleteInvite(r, seg[1])
            r.method == "POST" && seg.size == 3 && seg[0] == "invites" && seg[2] == "accept" ->
                acceptInvite(r, seg[1])
            r.method == "GET" && seg == listOf("sessions") -> listSessions(r)
            r.method == "DELETE" && seg.size == 2 && seg[0] == "sessions" -> revokeSession(r, seg[1])
            r.method == "GET" && seg == listOf("storage") -> storage(r)
            r.method == "GET" && seg == listOf("audit") -> audit(r)
            r.method == "POST" && seg == listOf("pairing") -> createPairing(r)
            r.method == "GET" && seg.size == 2 && seg[0] == "pairing" -> validatePairing(r, seg[1])
            r.method == "GET" && seg == listOf("remote-access") -> remoteAccess(r)
            r.method == "POST" && seg == listOf("remote-access") -> setRemoteAccess(r)
            r.method == "GET" && seg == listOf("trash") -> files.trash(r, requireSession(r))
            seg.firstOrNull() == "files" -> files.handle(r, requireSession(r), seg.drop(1))
            seg.firstOrNull() == "upload" -> upload.handle(r, requireSession(r), seg.drop(1))
            seg.firstOrNull() == "albums" -> files.handleAlbum(r, requireSession(r), seg.drop(1))
            else -> throw NuvoraApiError(404, "endpoint não encontrado", CODE_NOT_FOUND)
        }
    }

    // --- páginas web ----------------------------------------------------------------------

    /**
     * Serve `assets/nuvora/setup.html`, `login.html` e `pair.html` por caminho,
     * com a lista de nomes permitida (nada de traversal — mesmo padrão de
     * `page()`/`vendor()` do dashboard). `/nuvora` serve o setup antes da
     * configuração e o login depois dela. Qualquer outro caminho sob
     * `/nuvora/` é 404.
     *
     * A página de pareamento (`/nuvora/pair`) é servida sem checar a sessão
     * aqui: o cookie de sessão sai com `Path=/api/nuvora` (ver o KDoc da
     * classe) e o navegador não o envia a `/nuvora/pair`, então um gate de
     * sessão nesta rota travaria a página até para o admin logado. A página
     * não carrega segredo nenhum — o token só nasce no
     * `POST /api/nuvora/pairing`, que exige sessão de admin e para o qual o
     * cookie é enviado — e mostra o erro de admin quando a criação é
     * recusada. O gate que protege o pareamento é o do `POST`, não o da
     * página.
     */
    private fun webPage(r: Request): Response {
        if (r.method != "GET") return error(404, "não encontrado", CODE_NOT_FOUND)
        val page = when (r.path) {
            "/nuvora", "/nuvora/", "/nuvora/setup", "/nuvora/setup.html" ->
                if (setup.isSetupDone()) "login" else "setup"
            "/nuvora/login", "/nuvora/login.html" -> "login"
            "/nuvora/pair", "/nuvora/pair.html" -> "pair"
            else -> return error(404, "não encontrado", CODE_NOT_FOUND)
        }
        val bytes = when (page) {
            "setup" -> setupPage
            "pair" -> pairPage
            else -> loginPage
        }
        return Response(200, bytes, "text/html; charset=utf-8", PAGE_HEADERS)
    }

    // --- status e setup -------------------------------------------------------------------

    /**
     * `GET /api/nuvora/status` (público): o cliente decide se mostra o
     * assistente inicial. Com o setup pendente, inclui o diagnóstico de
     * hardware e volumes que o `setup.html` precisa (`diagnosisOf` lê os campos
     * no topo do `status`); com o setup feito, o diagnóstico é omitido — ele
     * faz teste de escrita nos volumes e não faz sentido a cada carga do login.
     */
    private fun status(): Response {
        val done = setup.isSetupDone()
        val json = JSONObject()
            .put("setupDone", done)
            .put("serverName", Device(appCtx).model)
            .put("version", appVersion())
            .put("build", appBuild())
        val diagnosis = if (done) null else runCatching { setup.diagnose() }.getOrNull()
        if (diagnosis != null) {
            json.put("model", diagnosis.model)
                .put("abi", diagnosis.abi)
                .put("ramMb", diagnosis.ramMb)
                .put("volumes", jsonArray(diagnosis.volumes.map { v ->
                    JSONObject().put("uuid", v.uuid).put("label", v.label)
                        .put("freeBytes", v.freeBytes).put("totalBytes", v.totalBytes)
                        .put("writable", v.writable).put("kind", v.kind)
                        .put("filesystem", v.filesystem ?: JSONObject.NULL)
                }))
                .put("issues", jsonArray(diagnosis.issues))
        } else {
            json.put("volumes", JSONArray()).put("issues", JSONArray())
            if (!done) json.put("issues", jsonArray(listOf("Não foi possível ler as unidades de armazenamento")))
        }
        return Response.json(json)
    }

    /**
     * `POST /api/nuvora/setup` (público, só com `setupDone=false`, só da rede
     * local, com rate limit): cria o admin e marca o setup como feito.
     * O corpo é `{name, email, password, confirmPassword, hdRoot}` — o `hdRoot`
     * que o `setup.html` manda é o **UUID** do volume escolhido (ver o comentário
     * no script da página); o [NuvoraSetup] resolve o caminho pelo UUID, então
     * `hdRootPath` vai vazio. A checagem de `confirmPassword` é do handler:
     * o [NuvoraSetup.setup] não a recebe. Ao concluir, `autostart = true`
     * (o serviço volta no boot).
     */
    private fun setup(r: Request): Response {
        if (setup.isSetupDone()) throw NuvoraApiError(409, "A configuração já foi feita", CODE_SETUP_DONE)
        if (!NuvoraSetupCore.isPrivateLanAddress(r.remote)) {
            throw NuvoraApiError(403, "A configuração só é permitida a partir da rede local", CODE_FORBIDDEN)
        }
        val body = r.json()
        val name = body.optString("name")
        val email = body.optString("email")
        val password = body.optString("password")
        if (password != body.optString("confirmPassword")) {
            throw NuvoraApiError(400, "As senhas não conferem", CODE_PASSWORD_MISMATCH)
        }
        val hdRoot = body.optString("hdRoot")
        var userId: String? = null
        var failure: Exception? = null
        val result = rateLimit.password(r.client) {
            try {
                userId = setup.setup(name, email, password, hdRoot, "")
                true
            } catch (e: Exception) {
                failure = e
                false
            }
        }
        if (!result.accepted) return rateLimited(result)
        failure?.let { throw mapSetupError(it) }
        config.autostart = true
        return Response.json(JSONObject().put("ok", true).put("userId", userId), 201)
    }

    private fun mapSetupError(e: Exception): NuvoraApiError = when (e) {
        is IllegalStateException -> NuvoraApiError(409, "A configuração já foi feita", CODE_SETUP_DONE)
        else -> NuvoraApiError(400, e.message ?: "solicitação inválida", CODE_INVALID_REQUEST)
    }

    // --- sessão ---------------------------------------------------------------------------

    /**
     * `POST /api/nuvora/login` (público, com rate limit): verifica as
     * credenciais e emite a sessão. O erro é sempre genérico — nunca distinguir
     * e-mail inexistente de senha errada — e o tempo é equalizado: quando o
     * e-mail não existe, o [NuvoraAuth.verify] não roda o PBKDF2, então um hash
     * descartável é calculado aqui para o tempo ficar parecido.
     */
    private fun login(r: Request): Response {
        val body = r.json()
        val email = body.optString("email")
        val password = body.optString("password")
        var user: NuvoraRow? = null
        val result = rateLimit.password(r.client) {
            auth.verify(email, password)?.also { user = it } != null
        }
        if (!result.accepted) return rateLimited(result)
        val found = user
        if (found == null) {
            runCatching { NuvoraAuthCore.hashPassword(password) }
            throw NuvoraApiError(401, "E-mail ou senha inválidos", CODE_INVALID_CREDENTIALS)
        }
        val userId = found["id"] as String
        val token = auth.newSession(userId, r.remote, r.headers["user-agent"])
        auth.audit(userId, "login", "user", userId, null, r.remote)
        return Response.json(
            JSONObject().put("ok", true).put("user", userJson(found)),
            headers = mapOf("Set-Cookie" to sessionCookie(token, r)),
        )
    }

    /**
     * `POST /api/nuvora/logout`: revoga a sessão apresentada (se houver) e
     * limpa o cookie. Idempotente de propósito — o logout nunca falha porque
     * a sessão já expirou — então não exige sessão válida.
     */
    private fun logout(r: Request): Response {
        val token = r.cookie(SESSION_COOKIE) ?: AuthSecurity.bearer(r.headers)
        if (token != null) auth.revokeSession(token)
        return Response.json(
            JSONObject().put("ok", true),
            headers = mapOf("Set-Cookie" to clearCookie()),
        )
    }

    /** `POST /api/nuvora/logout-all`: revoga todas as sessões do usuário. */
    private fun logoutAll(r: Request): Response {
        val user = requireSession(r)
        auth.revokeAllSessions(user["id"] as String)
        return Response.json(
            JSONObject().put("ok", true),
            headers = mapOf("Set-Cookie" to clearCookie()),
        )
    }

    /**
     * `POST /api/nuvora/change-password`: verifica a senha atual, grava o novo
     * hash e revoga **todas** as sessões ([NuvoraAuth.changePassword]); emite
     * uma sessão nova para o usuário não cair no login no meio da troca.
     */
    private fun changePassword(r: Request): Response {
        val user = requireSession(r)
        val body = r.json()
        val current = body.optString("currentPassword")
        val password = body.optString("password")
        if (password != body.optString("confirmPassword")) {
            throw NuvoraApiError(400, "As senhas não conferem", CODE_PASSWORD_MISMATCH)
        }
        val userId = user["id"] as String
        try {
            auth.changePassword(userId, current, password)
        } catch (_: IllegalArgumentException) {
            throw NuvoraApiError(400, "A senha atual está incorreta", CODE_INVALID_CURRENT_PASSWORD)
        }
        val token = auth.newSession(userId, r.remote, r.headers["user-agent"])
        return Response.json(
            JSONObject().put("ok", true).put("user", userJson(user)),
            headers = mapOf("Set-Cookie" to sessionCookie(token, r)),
        )
    }

    // --- usuários e convites ---------------------------------------------------------------

    /** `GET /api/nuvora/users` (admin): todos os usuários, sem `password_hash`. */
    private fun listUsers(r: Request): Response {
        requireAdmin(requireSession(r))
        return Response.json(JSONObject().put("users", jsonArray(auth.listUsers().map(::userJson))))
    }

    /**
     * `PATCH /api/nuvora/users/{id}` (admin): nome, quota, papel ou
     * desabilitado. O [NuvoraAuth.updateUser] já guarda o último admin; o
     * handler ainda recusa a auto-operação quando há mais de um admin
     * (auto-rebaixamento ou auto-desabilitação travariam a conta em uso).
     */
    private fun updateUser(r: Request, id: String): Response {
        val requester = requireAdmin(requireSession(r))
        val requesterId = requester["id"] as String
        userRow(id) ?: throw NuvoraApiError(404, "Usuário não encontrado", CODE_NOT_FOUND)
        val body = r.json()
        val name = if (body.has("name")) body.optString("name") else null
        val quotaBytes = if (body.has("quotaBytes")) body.optLong("quotaBytes") else null
        val role = if (body.has("role")) body.optString("role") else null
        val disabled = if (body.has("disabled")) body.optBoolean("disabled") else null
        if (id == requesterId && (role == NuvoraAuthCore.ROLE_MEMBER || disabled == true)) {
            throw NuvoraApiError(409, "Você não pode rebaixar nem desativar a própria conta", CODE_SELF_OPERATION)
        }
        try {
            auth.updateUser(id, name = name, quotaBytes = quotaBytes, role = role, disabled = disabled)
        } catch (e: IllegalArgumentException) {
            throw NuvoraApiError(400, e.message ?: "solicitação inválida", CODE_INVALID_REQUEST)
        } catch (e: IllegalStateException) {
            throw NuvoraApiError(409, e.message ?: "conflict", CODE_LAST_ADMIN)
        }
        return Response.json(JSONObject().put("ok", true).put("user", userJson(userRow(id)!!)))
    }

    /**
     * `DELETE /api/nuvora/users/{id}` (admin): exclui o usuário; os arquivos
     * dele vão para a lixeira do admin ([NuvoraAuth.deleteUser]). Nunca exclui
     * o último admin.
     */
    private fun deleteUser(r: Request, id: String): Response {
        val requester = requireAdmin(requireSession(r))
        userRow(id) ?: throw NuvoraApiError(404, "Usuário não encontrado", CODE_NOT_FOUND)
        try {
            auth.deleteUser(id, requester["id"] as String)
        } catch (e: IllegalStateException) {
            throw NuvoraApiError(409, e.message ?: "conflict", CODE_LAST_ADMIN)
        }
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `POST /api/nuvora/invites` (admin): cria um convite e devolve o link com
     * o token em claro **uma vez**; no banco fica só o SHA-256. A quota omitida
     * é 50 GiB para membro (decisão D2 do desenho, ainda em aberto) e ilimitada
     * (0) para admin.
     */
    private fun createInvite(r: Request): Response {
        val admin = requireAdmin(requireSession(r))
        val body = r.json()
        val email = body.optString("email")
        val role = body.optString("role").ifEmpty { NuvoraAuthCore.ROLE_MEMBER }
        val quotaBytes = if (body.has("quotaBytes")) body.optLong("quotaBytes")
            else if (role == NuvoraAuthCore.ROLE_ADMIN) 0L else DEFAULT_MEMBER_QUOTA_BYTES
        val (inviteId, token) = try {
            auth.createInvite(admin["id"] as String, email, role, quotaBytes)
        } catch (e: IllegalArgumentException) {
            throw NuvoraApiError(400, e.message ?: "solicitação inválida", CODE_INVALID_REQUEST)
        } catch (e: IllegalStateException) {
            throw NuvoraApiError(409, e.message ?: "conflict", CODE_EMAIL_EXISTS)
        }
        val expiresAt = System.currentTimeMillis() + NuvoraAuthCore.INVITE_VALIDITY_MS
        return Response.json(
            JSONObject().put("id", inviteId).put("email", NuvoraAuthCore.normalizeEmail(email))
                .put("role", role).put("quotaBytes", quotaBytes).put("expiresAt", expiresAt)
                .put("link", "/nuvora/login?invite=$inviteId&token=$token"),
            201,
        )
    }

    /** `GET /api/nuvora/invites` (admin): convites pendentes e usados, sem token. */
    private fun listInvites(r: Request): Response {
        requireAdmin(requireSession(r))
        val rows = store.query(
            "SELECT id, email, role, expires_at, used_at, created_by FROM invites ORDER BY expires_at ASC",
        )
        return Response.json(JSONObject().put("invites", jsonArray(rows.map { row ->
            JSONObject().put("id", row["id"]).put("email", row["email"]).put("role", row["role"])
                .put("expiresAt", row["expires_at"])
                .put("usedAt", row["used_at"] ?: JSONObject.NULL)
                .put("createdBy", row["created_by"])
        })))
    }

    /**
     * `DELETE /api/nuvora/invites/{id}` (admin): revoga o convite e apaga a
     * quota guardada em `meta` (`invite_quota:<id>`, o stopgap do
     * [NuvoraAuth.createInvite] — o formato da chave tem que bater com o de lá).
     */
    private fun deleteInvite(r: Request, id: String): Response {
        requireAdmin(requireSession(r))
        store.query("SELECT id FROM invites WHERE id = ?", id).firstOrNull()
            ?: throw NuvoraApiError(404, "Convite não encontrado", CODE_NOT_FOUND)
        store.tx { s ->
            s.exec("DELETE FROM invites WHERE id = ?", id)
            s.exec("DELETE FROM meta WHERE key = ?", INVITE_QUOTA_META_PREFIX + id)
        }
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `POST /api/nuvora/invites/{id}/accept` (público, com rate limit): cria o
     * membro com o papel e a quota do convite e marca `used_at`. O token do
     * corpo é conferido contra o convite do caminho — um token válido de outro
     * convite não aceita este. O erro é genérico (inválido, expirado ou usado
     * devolvem o mesmo 400). Emite a sessão do usuário criado.
     */
    private fun acceptInvite(r: Request, id: String): Response {
        val body = r.json()
        val token = body.optString("token")
        val name = body.optString("name")
        val password = body.optString("password")
        val invite = store.query("SELECT token_hash FROM invites WHERE id = ?", id).firstOrNull()
            ?: throw NuvoraApiError(400, "Convite inválido ou expirado", CODE_INVALID_INVITE)
        if (invite["token_hash"] != NuvoraAuthCore.sha256Hex(token)) {
            throw NuvoraApiError(400, "Convite inválido ou expirado", CODE_INVALID_INVITE)
        }
        var userId: String? = null
        var failure: Exception? = null
        val result = rateLimit.password(r.client) {
            try {
                userId = auth.acceptInvite(token, name, password)
                true
            } catch (e: Exception) {
                failure = e
                false
            }
        }
        if (!result.accepted) return rateLimited(result)
        when (val e = failure) {
            is IllegalStateException ->
                throw NuvoraApiError(409, e.message ?: "conflict", CODE_EMAIL_EXISTS)
            is IllegalArgumentException ->
                throw NuvoraApiError(400, "Convite inválido ou expirado", CODE_INVALID_INVITE)
            null -> Unit
            else -> throw e
        }
        val created = userRow(userId!!)!!
        val sessionToken = auth.newSession(created["id"] as String, r.remote, r.headers["user-agent"])
        return Response.json(
            JSONObject().put("ok", true).put("userId", created["id"]).put("user", userJson(created)),
            201,
            mapOf("Set-Cookie" to sessionCookie(sessionToken, r)),
        )
    }

    // --- sessões, armazenamento e auditoria ------------------------------------------------

    /** `GET /api/nuvora/sessions` (admin): sessões ativas, com e-mail e nome. */
    private fun listSessions(r: Request): Response {
        requireAdmin(requireSession(r))
        val usersById = auth.listUsers().associateBy { it["id"] as String }
        return Response.json(JSONObject().put("sessions", jsonArray(auth.listSessions(null).map { s ->
            val owner = usersById[s["user_id"] as? String]
            JSONObject().put("id", s["id"]).put("userId", s["user_id"])
                .put("userEmail", owner?.get("email") ?: JSONObject.NULL)
                .put("userName", owner?.get("name") ?: JSONObject.NULL)
                .put("createdAt", s["created_at"]).put("expiresAt", s["expires_at"])
                .put("lastSeenAt", s["last_seen_at"])
                .put("ip", s["ip"] ?: JSONObject.NULL)
                .put("userAgent", s["user_agent"] ?: JSONObject.NULL)
        })))
    }

    /** `DELETE /api/nuvora/sessions/{id}`: o dono da sessão ou um admin. */
    private fun revokeSession(r: Request, id: String): Response {
        val requester = requireSession(r)
        try {
            auth.revokeSessionById(id, requester["id"] as String)
        } catch (_: IllegalArgumentException) {
            throw NuvoraApiError(404, "Sessão não encontrada", CODE_NOT_FOUND)
        } catch (_: IllegalStateException) {
            throw NuvoraApiError(403, "Só o dono da sessão ou um administrador pode revogar esta sessão", CODE_FORBIDDEN)
        }
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `GET /api/nuvora/storage` (sessão): espaço do HD e uso por usuário. O
     * admin vê todos; o membro só a si mesmo.
     */
    private fun storage(r: Request): Response {
        val user = requireSession(r)
        val root = setup.hdRoot()
        val users = if (user["role"] == NuvoraAuthCore.ROLE_ADMIN) auth.listUsers()
            else listOf(user)
        val used = users.sumOf { (it["used_bytes"] as? Long) ?: 0L }
        return Response.json(
            JSONObject()
                .put("totalBytes", root?.totalSpace ?: 0L)
                .put("freeBytes", root?.freeSpace ?: 0L)
                .put("usedBytes", used)
                .put("byUser", jsonArray(users.map { u ->
                    JSONObject().put("userId", u["id"]).put("name", u["name"]).put("email", u["email"])
                        .put("usedBytes", u["used_bytes"]).put("quotaBytes", u["quota_bytes"])
                }))
                .put("hdPresent", root != null)
                .put("hdLabel", hdLabel() ?: JSONObject.NULL),
        )
    }

    /** `GET /api/nuvora/audit?limit=` (admin): últimos eventos, do mais novo ao mais antigo. */
    private fun audit(r: Request): Response {
        requireAdmin(requireSession(r))
        val limit = r.query["limit"]?.toIntOrNull()?.coerceIn(1, NuvoraDbCore.MAX_PAGE)
            ?: NuvoraDbCore.DEFAULT_PAGE
        val rows = store.query(
            "SELECT id, user_id, action, target_type, target_id, detail, ip, created_at " +
                "FROM audit ORDER BY created_at DESC, id DESC LIMIT ?",
            limit,
        )
        return Response.json(JSONObject().put("events", jsonArray(rows.map { row ->
            JSONObject().put("id", row["id"])
                .put("userId", row["user_id"] ?: JSONObject.NULL)
                .put("action", row["action"])
                .put("targetType", row["target_type"] ?: JSONObject.NULL)
                .put("targetId", row["target_id"] ?: JSONObject.NULL)
                .put("detail", row["detail"] ?: JSONObject.NULL)
                .put("ip", row["ip"] ?: JSONObject.NULL)
                .put("createdAt", row["created_at"])
        })))
    }

    // --- pareamento por QR (Fase 3, opcional e extra) ------------------------------------

    /**
     * `POST /api/nuvora/pairing` (admin): cria um token de pareamento de uso
     * único, válido por 15 minutos. Só o SHA-256 fica guardado em `meta`
     * (`pairing:<sha256>` → expiração em epoch ms); o token em claro volta
     * uma vez na resposta, junto com o endereço-base do servidor como visto
     * na requisição (ver [baseUrl]). O QR da página `/nuvora/pair` é montado
     * com esse token; o caminho principal de pareamento continua sendo o
     * endereço do servidor + o login de admin, que já existe.
     */
    private fun createPairing(r: Request): Response {
        requireAdmin(requireSession(r))
        val token = NuvoraAuthCore.newToken()
        val expiresAt = System.currentTimeMillis() + NuvoraPairingCore.PAIRING_VALIDITY_MS
        store.exec(
            "INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)",
            NuvoraPairingCore.metaKey(NuvoraAuthCore.sha256Hex(token)), expiresAt.toString(),
        )
        return Response.json(
            JSONObject().put("token", token).put("expiresAt", expiresAt).put("url", baseUrl(r)),
            201,
        )
    }

    /**
     * `GET /api/nuvora/pairing/{token}` (público, com o mesmo rate limit do
     * login — a instância `rateLimit`): valida o token e o consome (uso
     * único). Sucesso → `{ok:true, serverName, setupDone}`. Inválido ou
     * expirado → 400 genérico `INVALID_PAIRING`, sem distinguir os motivos.
     * Quando o rate limit trava, 429 como no login.
     *
     * O mapeamento do `rateLimit.password` aqui difere do `login()`: um
     * token inválido ainda não é rate limit — só vira 429 quando o
     * `retrySeconds` é maior que zero (o limite estourou). Por isso o
     * resultado do `verify` é guardado em `valid` e o 400 só sai quando o
     * limite não travou; sem esse cuidado, o primeiro token errado já
     * voltaria 429 em vez de 400.
     */
    private fun validatePairing(r: Request, token: String): Response {
        var valid = false
        val result = rateLimit.password(r.client) {
            valid = consumePairingToken(token)
            valid
        }
        if (!result.accepted && result.retrySeconds > 0) return rateLimited(result)
        if (!valid) throw NuvoraApiError(400, "Token de pareamento inválido ou expirado", CODE_INVALID_PAIRING)
        return Response.json(
            JSONObject().put("ok", true)
                .put("serverName", Device(appCtx).model)
                .put("setupDone", setup.isSetupDone()),
        )
    }

    /**
     * Valida um token de pareamento (formato, hash, expiração) e o consome:
     * o apagamento leva a expiração na condição, então duas validações
     * simultâneas só consomem o token uma vez. Um token expirado é apagado
     * ao ser visto, para não acumular linhas em `meta`.
     */
    private fun consumePairingToken(token: String): Boolean {
        if (!NuvoraPairingCore.isValidTokenFormat(token)) return false
        val key = NuvoraPairingCore.metaKey(NuvoraAuthCore.sha256Hex(token))
        val row = store.query("SELECT value FROM meta WHERE key = ?", key).firstOrNull()
            ?: return false
        val expiresAt = (row["value"] as? String)?.toLongOrNull() ?: return false
        val now = System.currentTimeMillis()
        if (NuvoraPairingCore.isExpired(expiresAt, now)) {
            store.exec("DELETE FROM meta WHERE key = ?", key)
            return false
        }
        return store.exec("DELETE FROM meta WHERE key = ? AND CAST(value AS INTEGER) > ?", key, now) > 0
    }

    /**
     * `GET /api/nuvora/remote-access` (admin): o estado do acesso remoto —
     * o formato do [NuvoraRemoteAccessCore.response], montado a partir de
     * `Config.tailscaleServe`/`tailscaleHostname` e do [Tailscale.status].
     * Com o módulo desligado, o status não é lido: a resposta diz
     * `tailscaleEnabled=false` e `state=Stopped`.
     */
    private fun remoteAccess(r: Request): Response {
        requireAdmin(requireSession(r))
        return Response.json(remoteAccessJson())
    }

    /** O corpo do acesso remoto, no formato do GET (ver [remoteAccess]). */
    private fun remoteAccessJson(): JSONObject {
        val enabled = config.tailscaleEnabled
        val status = if (enabled) tailscale.status() else JSONObject().put("state", "Stopped")
        return NuvoraRemoteAccessCore.response(enabled, config.tailscaleServe, config.tailscaleHostname, status)
    }

    /**
     * `POST /api/nuvora/remote-access` (admin, corpo `{serve}`): troca o modo
     * de publicação do painel (`off`, `tailnet` ou `funnel`) e aplica em
     * background com `tailscale.apply()` — o mesmo que o `tailscaleRoute` do
     * Dashboard faz: sem restart, só o apply; o proxy não muda aqui. A
     * resposta traz o formato do GET com o estado como ele está agora: o
     * apply é assíncrono, então `state` e `publicUrl` podem ainda mostrar o
     * estado anterior até o `tailscale up` terminar — o cliente lê de novo
     * com o GET para confirmar.
     *
     * Rate limit: a mesma instância do login (`rateLimit`): um peer bloqueado
     * por falhas de login recebe 429 aqui também; o POST de um admin conta
     * como sucesso e zera o contador, como no login.
     */
    private fun setRemoteAccess(r: Request): Response {
        requireAdmin(requireSession(r))
        val result = rateLimit.password(r.client) { true }
        if (!result.accepted) return rateLimited(result)
        val serve = r.json().optString("serve")
        if (!NuvoraRemoteAccessCore.isValidServe(serve)) {
            throw NuvoraApiError(400, "Modo de publicação inválido", CODE_INVALID_SERVE)
        }
        if (!config.tailscaleEnabled) {
            throw NuvoraApiError(409, "Ligue o módulo Tailscale primeiro", CODE_TAILSCALE_DISABLED)
        }
        config.tailscaleServe = serve
        Thread({ tailscale.apply() }, "tailscale-up").apply { isDaemon = true; start() }
        return Response.json(remoteAccessJson())
    }

    /**
     * Endereço-base do servidor como visto na requisição: esquema + header
     * `Host` como veio. O esquema é https só quando a origem é https (o
     * mesmo sinal do `Secure` do cookie de sessão); sem ele, http. A porta
     * nunca é inventada: quando o Host não traz porta e o esquema é http, o
     * cliente usa a porta 8800 por padrão (o `dashboardPort` do `Config`) —
     * o servidor devolve o endereço sem porta e o cliente completa.
     */
    private fun baseUrl(r: Request): String {
        val scheme = if (AuthSecurity.secureCookie(r.headers)) "https" else "http"
        val host = r.headers["host"]?.takeIf { it.isNotBlank() } ?: "localhost"
        return "$scheme://$host"
    }

    // --- sessão: resolução e cookies ------------------------------------------------------

    /** O usuário da sessão Nuvora (cookie ou Bearer), ou null sem sessão válida. */
    private fun sessionUser(r: Request): NuvoraRow? {
        val token = r.cookie(SESSION_COOKIE) ?: AuthSecurity.bearer(r.headers) ?: return null
        if (token.isEmpty()) return null
        return auth.sessionUser(token)
    }

    /** Exige sessão válida; sem ela, 401 com código estável. */
    private fun requireSession(r: Request): NuvoraRow =
        sessionUser(r) ?: throw NuvoraApiError(401, "faça login primeiro", CODE_UNAUTHORIZED)

    /** Exige papel admin; sem ele, 403. */
    private fun requireAdmin(user: NuvoraRow): NuvoraRow {
        if (user["role"] != NuvoraAuthCore.ROLE_ADMIN) {
            throw NuvoraApiError(403, "só para administradores", CODE_FORBIDDEN)
        }
        return user
    }

    /** Linha pública de usuário por id (sem `password_hash`), ou null. */
    private fun userRow(id: String): NuvoraRow? =
        store.query(
            "SELECT id, email, name, role, quota_bytes, used_bytes, disabled, created_at, updated_at " +
                "FROM users WHERE id = ?",
            id,
        ).firstOrNull()

    /** Resposta 429 do rate limiting, com `Retry-After` (mesmo formato do dashboard). */
    private fun rateLimited(result: AuthSecurity.Result): Response =
        Response.json(
            JSONObject().put("error", "Tentativas demais. Tente de novo em ${result.retrySeconds} segundos.")
                .put("code", CODE_RATE_LIMITED).put("retryAfter", result.retrySeconds),
            429, mapOf("Retry-After" to result.retrySeconds.toString()),
        )

    /** O cookie de sessão: `Path=/api/nuvora` (ver o KDoc da classe), `Secure` quando HTTPS. */
    private fun sessionCookie(token: String, r: Request): String =
        "$SESSION_COOKIE=$token; Max-Age=${NuvoraAuthCore.SESSION_VALIDITY_MS / 1000}; " +
            "Path=/api/nuvora; HttpOnly; SameSite=Strict" +
            if (AuthSecurity.secureCookie(r.headers)) "; Secure" else ""

    /** Limpa o cookie de sessão (logout). */
    private fun clearCookie(): String =
        "$SESSION_COOKIE=; Max-Age=0; Path=/api/nuvora; HttpOnly; SameSite=Strict"

    /** A raiz Nuvora guardada em `meta`, mesmo com o HD ausente (para a manutenção). */
    private fun storedHdRoot(): File? {
        val value = store.query("SELECT value FROM meta WHERE key = ?", NuvoraSetup.META_HD_ROOT)
            .firstOrNull()?.get("value") as? String
        return value?.takeIf { it.isNotBlank() }?.let { File(it) }
    }

    /** O rótulo do HD escolhido no setup, ou null quando ele não está montado. */
    private fun hdLabel(): String? {
        val uuid = store.query("SELECT value FROM meta WHERE key = ?", NuvoraSetup.META_HD_UUID)
            .firstOrNull()?.get("value") as? String ?: return null
        if (uuid.equals(NuvoraSetup.INTERNAL_UUID, ignoreCase = true)) return "Armazenamento interno"
        return Storage.volumes(appCtx)
            .firstOrNull { it.root.name.equals(uuid, ignoreCase = true) }?.label
    }

    private fun appVersion(): String = runCatching {
        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
    }.getOrNull().orEmpty()

    /** versionCode do servidor: o celular compara com o manifesto de versões. */
    private fun appBuild(): Long = runCatching {
        val info = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrNull() ?: 0L

    private fun error(status: Int, message: String, code: String): Response =
        Response.json(JSONObject().put("error", message).put("code", code), status)

    private fun error(e: NuvoraApiError): Response =
        Response.json(JSONObject().put("error", e.message).put("code", e.code), e.status, e.headers)

    companion object {
        /** Nome do cookie de sessão do Nuvora. */
        const val SESSION_COOKIE = "nuvora_session"

        /** Quota padrão de um membro convidado sem quota explícita: 50 GiB (desenho D2). */
        const val DEFAULT_MEMBER_QUOTA_BYTES = 50L * 1024L * 1024L * 1024L

        /**
         * Prefixo da chave em `meta` onde [NuvoraAuth.createInvite] guarda a quota
         * do convite — tem que bater com `NuvoraAuth.inviteQuotaKey`.
         */
        const val INVITE_QUOTA_META_PREFIX = "invite_quota:"

        /** Headers das páginas /nuvora/...` (mesmo CSP do dashboard, sem `frame-src`). */
        private val PAGE_HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'self'; img-src 'self' blob:; " +
                "style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; " +
                "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
            "X-Frame-Options" to "DENY",
            "Referrer-Policy" to "no-referrer",
            "Cache-Control" to "no-cache",
        )

        // Códigos estáveis de erro (desenho §2h), para o cliente traduzir.
        const val CODE_SETUP_DONE = "SETUP_DONE"
        const val CODE_INVALID_CREDENTIALS = "INVALID_CREDENTIALS"
        const val CODE_UNAUTHORIZED = "UNAUTHORIZED"
        const val CODE_FORBIDDEN = "FORBIDDEN"
        const val CODE_NOT_FOUND = "NOT_FOUND"
        const val CODE_INVALID_REQUEST = "INVALID_REQUEST"
        const val CODE_CONFLICT = "CONFLICT"
        const val CODE_INTERNAL = "INTERNAL"
        const val CODE_RATE_LIMITED = "RATE_LIMITED"
        const val CODE_PASSWORD_MISMATCH = "PASSWORD_MISMATCH"
        const val CODE_INVALID_CURRENT_PASSWORD = "INVALID_CURRENT_PASSWORD"
        const val CODE_INVALID_INVITE = "INVALID_INVITE"
        const val CODE_INVALID_PAIRING = "INVALID_PAIRING"
        const val CODE_INVALID_SERVE = "INVALID_SERVE"
        const val CODE_TAILSCALE_DISABLED = "TAILSCALE_DISABLED"
        const val CODE_EMAIL_EXISTS = "EMAIL_EXISTS"
        const val CODE_LAST_ADMIN = "LAST_ADMIN"
        const val CODE_SELF_OPERATION = "SELF_OPERATION"
        const val CODE_HD_MISSING = "HD_MISSING"
        const val CODE_NOT_ENOUGH_SPACE = "NOT_ENOUGH_SPACE"
        const val CODE_QUOTA_EXCEEDED = "QUOTA_EXCEEDED"
        const val CODE_FILE_TOO_LARGE = "FILE_TOO_LARGE"
        const val CODE_INVALID_TOTAL = "INVALID_TOTAL"
        const val CODE_OFFSET_MISMATCH = "OFFSET_MISMATCH"
        const val CODE_INVALID_OFFSET = "INVALID_OFFSET"
        const val CODE_INVALID_CHUNK_LENGTH = "INVALID_CHUNK_LENGTH"
        const val CODE_CHUNK_BEYOND_TOTAL = "CHUNK_BEYOND_TOTAL"
        const val CODE_CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH"
        const val CODE_UPLOAD_NOT_ACTIVE = "UPLOAD_NOT_ACTIVE"
        const val CODE_UPLOAD_EXPIRED = "UPLOAD_EXPIRED"
        const val CODE_UPLOAD_INCOMPLETE = "UPLOAD_INCOMPLETE"
        const val CODE_UPLOAD_CORRUPT = "UPLOAD_CORRUPT"
        const val CODE_NOT_IN_TRASH = "NOT_IN_TRASH"
        const val CODE_ALREADY_TRASHED = "ALREADY_TRASHED"
        const val CODE_ALREADY_EXISTS = "ALREADY_EXISTS"
        const val CODE_TOO_MANY_UPLOADS = "TOO_MANY_UPLOADS"
    }
}

/** Linha pública de usuário como JSON (nunca inclui `password_hash`). */
internal fun userJson(row: NuvoraRow): JSONObject = JSONObject()
    .put("id", row["id"])
    .put("name", row["name"])
    .put("email", row["email"])
    .put("role", row["role"])
    .put("quotaBytes", row["quota_bytes"])
    .put("usedBytes", row["used_bytes"])
    .put("disabled", ((row["disabled"] as? Long) ?: 0L) != 0L)
    .put("createdAt", row["created_at"])
    .put("updatedAt", row["updated_at"])

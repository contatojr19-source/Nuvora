package dev.homedroid

import java.util.UUID

/**
 * Orquestração de autenticação do Nuvora (Fase 2, M2): usuários, sessões,
 * convites e auditoria sobre o [NuvoraStore].
 *
 * Esta classe é a camada Android-acoplada: ela só orquestra leituras e
 * escritas no [NuvoraStore] e delega toda a lógica pura (hash de senha,
 * validação, tokens, regras de acesso) ao [NuvoraAuthCore]. Nenhuma regra de
 * negócio vive aqui além da orquestração transacional.
 *
 * Contrato de erros (o handler HTTP traduz para o status adequado):
 * - [IllegalArgumentException] para entrada inválida ou id desconhecido
 *   (e-mail/senha/nome fora das regras, sessão/convite/usuário inexistente,
 *   convite inválido/expirado/usado, senha atual incorreta).
 * - [IllegalStateException] para conflito de estado ou operação não permitida
 *   (já existe admin, e-mail já cadastrado, excluir/rebaixar/desabilitar o
 *   último admin, revogar sessão alheia sem ser admin).
 *
 * Segurança:
 * - Senhas só existem como hash PBKDF2 ([NuvoraAuthCore.hashPassword]);
 *   nenhuma linha devolvida por esta classe inclui `password_hash`.
 * - Tokens de sessão e de convite só existem como SHA-256 no banco; o valor
 *   em claro só é devolvido uma vez, no retorno da criação.
 * - [verify] nunca distingue "e-mail inexistente" de "senha errada": os dois
 *   casos devolvem `null` e registram o mesmo `login_failed` em `audit`.
 * - O admin nunca tem acesso automático a arquivos privados alheios (regra do
 *   [NuvoraAuthCore.canAccess]); esta classe não abre exceção a isso.
 *
 * Concorrência: o [NuvoraStore] já serializa as operações; os hashes PBKDF2
 * (caros) são calculados fora das transações, para não segurar o lock do
 * banco durante a derivação da chave.
 */
class NuvoraAuth(private val store: NuvoraStore) {

    /** Novo id v4 para usuários, convites e sessões. */
    fun newId(): String = UUID.randomUUID().toString()

    /**
     * Cria o administrador inicial da nuvem (o setup só acontece uma vez: o
     * chamador garante `setupDone=false` antes de chamar).
     *
     * Valida nome, e-mail e senha com o [NuvoraAuthCore] (senha mínima de
     * [NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH]), grava o hash PBKDF2 e
     * insere o usuário com papel `admin` e quota 0 (ilimitada). Falha com
     * [IllegalStateException] se já existir um admin ou o e-mail já estiver
     * cadastrado. Devolve o id do usuário criado.
     */
    fun createAdmin(name: String, email: String, password: String): String {
        val normalizedEmail = NuvoraAuthCore.normalizeEmail(email)
        require(NuvoraAuthCore.validateName(name)) { "Nome inválido" }
        require(NuvoraAuthCore.validateEmail(email)) { "E-mail inválido" }
        val passwordErrors =
            NuvoraAuthCore.validatePassword(password, NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH)
        require(passwordErrors.isEmpty()) { passwordErrors.joinToString("; ") }
        // Hash fora da transação: o PBKDF2 é caro e não precisa do lock do banco.
        val passwordHash = NuvoraAuthCore.hashPassword(password)
        val now = now()
        return store.tx {
            val admins = store.scalarLong(
                "SELECT COUNT(*) FROM users WHERE role = ?", NuvoraAuthCore.ROLE_ADMIN,
            ) ?: 0
            check(admins == 0L) { "Já existe um usuário administrador" }
            val existing = store.scalarLong(
                "SELECT COUNT(*) FROM users WHERE email = ?", normalizedEmail,
            ) ?: 0
            check(existing == 0L) { "E-mail já cadastrado" }
            val id = newId()
            store.exec(
                "INSERT INTO users(id, email, name, role, password_hash, quota_bytes, " +
                    "used_bytes, created_at, updated_at, disabled) " +
                    "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, normalizedEmail, name.trim(), NuvoraAuthCore.ROLE_ADMIN,
                passwordHash, 0L, 0L, now, now, 0,
            )
            id
        }
    }

    /**
     * Verifica as credenciais de um usuário e devolve a linha dele (sem
     * `password_hash`), ou `null` quando o e-mail não existe, a senha está
     * errada ou o usuário está desabilitado.
     *
     * Os dois casos de falha são indistinguíveis para o chamador — o handler
     * devolve sempre o mesmo erro genérico — e ambos registram `login_failed`
     * na tabela `audit` (com o id do usuário quando ele existe, `null` quando
     * o e-mail é desconhecido).
     */
    fun verify(email: String, password: String): NuvoraRow? {
        val normalizedEmail = NuvoraAuthCore.normalizeEmail(email)
        val row = store.query(
            "SELECT $USER_COLUMNS, password_hash FROM users WHERE email = ?",
            normalizedEmail,
        ).firstOrNull()
        val userId = row?.get("id") as? String
        val hash = row?.get("password_hash") as? String
        val disabled = (row?.get("disabled") as? Long) ?: 0L
        val ok = row != null && disabled == 0L && hash != null &&
            NuvoraAuthCore.verifyPassword(password, hash)
        if (!ok) {
            audit(userId, "login_failed", "user", userId, null, null)
            return null
        }
        return row?.minus("password_hash")
    }

    /**
     * Cria uma sessão para [userId] e devolve o token em claro (32 bytes em
     * hex, [NuvoraAuthCore.newToken]). No banco fica só o SHA-256 do token,
     * com validade de [NuvoraAuthCore.SESSION_VALIDITY_MS] (30 dias).
     * O chamador guarda o token no cookie `nuvora_session` ou no Bearer.
     */
    fun newSession(userId: String, ip: String?, userAgent: String?): String {
        val token = NuvoraAuthCore.newToken()
        val now = now()
        store.tx {
            val user = userById(userId) ?: throw IllegalArgumentException("Usuário não encontrado")
            require((user["disabled"] as? Long ?: 0L) == 0L) { "O usuário está desativado" }
            store.exec(
                "INSERT INTO sessions(id, user_id, token_hash, created_at, expires_at, " +
                    "last_seen_at, ip, user_agent, revoked) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                newId(), userId, NuvoraAuthCore.sha256Hex(token), now,
                now + NuvoraAuthCore.SESSION_VALIDITY_MS, now, ip, userAgent, 0,
            )
        }
        return token
    }

    /**
     * Valida um token de sessão (hash, não revogado, não expirado) e devolve
     * a linha do usuário (sem `password_hash`), ou `null` quando inválido.
     * Sessões de usuários desabilitados também são rejeitadas.
     *
     * Cada uso válido renova a sessão (renovação deslizante): atualiza
     * `last_seen_at` e empurra `expires_at` por mais
     * [NuvoraAuthCore.SESSION_VALIDITY_MS] a partir de agora.
     */
    fun sessionUser(token: String): NuvoraRow? {
        val tokenHash = NuvoraAuthCore.sha256Hex(token)
        val now = now()
        return store.tx {
            val session = store.query(
                "SELECT id, user_id FROM sessions " +
                    "WHERE token_hash = ? AND revoked = 0 AND expires_at > ?",
                tokenHash, now,
            ).firstOrNull() ?: return@tx null
            val userId = session["user_id"] as? String ?: return@tx null
            val sessionId = session["id"] as? String ?: return@tx null
            val user = userById(userId) ?: return@tx null
            if ((user["disabled"] as? Long ?: 0L) != 0L) return@tx null
            store.exec(
                "UPDATE sessions SET last_seen_at = ?, expires_at = ? WHERE id = ?",
                now, now + NuvoraAuthCore.SESSION_VALIDITY_MS, sessionId,
            )
            user
        }
    }

    /** Revoga uma sessão pelo token em claro. Silencioso quando o token é desconhecido (logout é idempotente). */
    fun revokeSession(token: String) {
        store.exec(
            "UPDATE sessions SET revoked = 1 WHERE token_hash = ?",
            NuvoraAuthCore.sha256Hex(token),
        )
    }

    /** Revoga todas as sessões de um usuário (logout em todos os aparelhos). */
    fun revokeAllSessions(userId: String) {
        store.exec("UPDATE sessions SET revoked = 1 WHERE user_id = ? AND revoked = 0", userId)
    }

    /**
     * Revoga uma sessão pelo id da linha. Só o dono da sessão ou um admin
     * pode revogá-la; qualquer outro requisitante falha com
     * [IllegalStateException]. Sessão inexistente falha com
     * [IllegalArgumentException].
     */
    fun revokeSessionById(id: String, requesterId: String) {
        store.tx {
            val session = store.query(
                "SELECT user_id FROM sessions WHERE id = ?", id,
            ).firstOrNull() ?: throw IllegalArgumentException("Sessão não encontrada")
            val requester = userById(requesterId)
                ?: throw IllegalArgumentException("Usuário não encontrado")
            val isAdmin = requester["role"] == NuvoraAuthCore.ROLE_ADMIN
            val isOwner = session["user_id"] == requesterId
            check(isAdmin || isOwner) { "Só o dono da sessão ou um administrador pode revogar esta sessão" }
            store.exec("UPDATE sessions SET revoked = 1 WHERE id = ?", id)
        }
    }

    /**
     * Cria um convite para um novo membro e devolve `(inviteId, token)` — o
     * token em claro aparece **uma vez** aqui; no banco fica só o SHA-256.
     * Validade de [NuvoraAuthCore.INVITE_VALIDITY_MS] (7 dias).
     *
     * A quota do convite é guardada na tabela `meta` (`invite_quota:<id>`):
     * o esquema v1 da tabela `invites` não tem coluna de quota, então
     * [acceptInvite] lê a quota de lá. Quando uma migração futura acrescentar
     * `invites.quota_bytes`, este atalho deve sumir (ver ponto em aberto no
     * relatório do módulo). A chave é apagada quando o convite é aceito.
     */
    fun createInvite(adminId: String, email: String, role: String, quotaBytes: Long): Pair<String, String> {
        val normalizedEmail = NuvoraAuthCore.normalizeEmail(email)
        require(NuvoraAuthCore.validateEmail(email)) { "E-mail inválido" }
        require(role == NuvoraAuthCore.ROLE_ADMIN || role == NuvoraAuthCore.ROLE_MEMBER) {
            "Função inválida"
        }
        require(quotaBytes >= 0) { "quotaBytes deve ser zero ou maior" }
        val token = NuvoraAuthCore.newToken()
        val inviteId = newId()
        val now = now()
        store.tx {
            val admin = userById(adminId) ?: throw IllegalArgumentException("Usuário não encontrado")
            check(admin["role"] == NuvoraAuthCore.ROLE_ADMIN) { "Só um administrador pode criar convites" }
            val existing = store.scalarLong(
                "SELECT COUNT(*) FROM users WHERE email = ?", normalizedEmail,
            ) ?: 0
            check(existing == 0L) { "E-mail já cadastrado" }
            store.exec(
                "INSERT INTO invites(id, email, role, token_hash, expires_at, used_at, created_by) " +
                    "VALUES(?, ?, ?, ?, ?, ?, ?)",
                inviteId, normalizedEmail, role, NuvoraAuthCore.sha256Hex(token),
                now + NuvoraAuthCore.INVITE_VALIDITY_MS, null, adminId,
            )
            store.exec(
                "INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)",
                inviteQuotaKey(inviteId), quotaBytes.toString(),
            )
        }
        return inviteId to token
    }

    /**
     * Aceita um convite: valida o token (e a expiração), cria o membro com o
     * papel e a quota do convite e marca `used_at`. Token inválido, expirado
     * ou já usado falha com [IllegalArgumentException] de mensagem genérica —
     * o handler não deve distinguir os três casos. Devolve o id do usuário
     * criado. A senha mínima é a de convidado
     * ([NuvoraAuthCore.GUEST_MIN_PASSWORD_LENGTH]).
     */
    fun acceptInvite(token: String, name: String, password: String): String {
        require(NuvoraAuthCore.validateName(name)) { "Nome inválido" }
        val passwordErrors =
            NuvoraAuthCore.validatePassword(password, NuvoraAuthCore.GUEST_MIN_PASSWORD_LENGTH)
        require(passwordErrors.isEmpty()) { passwordErrors.joinToString("; ") }
        // Hash fora da transação: o PBKDF2 é caro e não precisa do lock do banco.
        val passwordHash = NuvoraAuthCore.hashPassword(password)
        val now = now()
        return store.tx {
            val invite = store.query(
                "SELECT id, email, role FROM invites " +
                    "WHERE token_hash = ? AND used_at IS NULL AND expires_at > ?",
                NuvoraAuthCore.sha256Hex(token), now,
            ).firstOrNull() ?: throw IllegalArgumentException("Convite inválido ou expirado")
            val inviteId = invite["id"] as? String
                ?: throw IllegalArgumentException("Convite inválido ou expirado")
            val email = invite["email"] as? String
                ?: throw IllegalArgumentException("Convite inválido ou expirado")
            val role = invite["role"] as? String ?: NuvoraAuthCore.ROLE_MEMBER
            val existing = store.scalarLong(
                "SELECT COUNT(*) FROM users WHERE email = ?", email,
            ) ?: 0
            check(existing == 0L) { "E-mail já cadastrado" }
            // Quota guardada em meta por createInvite (o esquema v1 não tem
            // invites.quota_bytes); sem a chave, a quota é 0.
            val quota = store.scalarLong(
                "SELECT value FROM meta WHERE key = ?", inviteQuotaKey(inviteId),
            ) ?: 0L
            val userId = newId()
            store.exec(
                "INSERT INTO users(id, email, name, role, password_hash, quota_bytes, " +
                    "used_bytes, created_at, updated_at, disabled) " +
                    "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId, email, name.trim(), role, passwordHash, quota, 0L, now, now, 0,
            )
            store.exec("UPDATE invites SET used_at = ? WHERE id = ?", now, inviteId)
            store.exec("DELETE FROM meta WHERE key = ?", inviteQuotaKey(inviteId))
            userId
        }
    }

    /**
     * Troca a senha do usuário: verifica a senha atual, grava o novo hash
     * (mínimo de 12 caracteres para admin, 8 para membro) e revoga **todas**
     * as sessões dele, na mesma transação. O handler deve emitir uma sessão
     * nova ([newSession]) depois desta chamada, para o usuário não cair no
     * login no meio da troca.
     */
    fun changePassword(userId: String, currentPassword: String, newPassword: String) {
        val row = store.query(
            "SELECT role, password_hash FROM users WHERE id = ?", userId,
        ).firstOrNull() ?: throw IllegalArgumentException("Usuário não encontrado")
        val hash = row["password_hash"] as? String
        require(hash != null && NuvoraAuthCore.verifyPassword(currentPassword, hash)) {
            "A senha atual está incorreta"
        }
        val minLength = if (row["role"] == NuvoraAuthCore.ROLE_ADMIN) {
            NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH
        } else {
            NuvoraAuthCore.GUEST_MIN_PASSWORD_LENGTH
        }
        val errors = NuvoraAuthCore.validatePassword(newPassword, minLength)
        require(errors.isEmpty()) { errors.joinToString("; ") }
        // Hash fora da transação: o PBKDF2 é caro e não precisa do lock do banco.
        val newHash = NuvoraAuthCore.hashPassword(newPassword)
        val now = now()
        store.tx {
            store.exec(
                "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?",
                newHash, now, userId,
            )
            store.exec("UPDATE sessions SET revoked = 1 WHERE user_id = ?", userId)
        }
    }

    /**
     * Lista todos os usuários (sem `password_hash`), do mais antigo ao mais
     * novo. Colunas: id, email, name, role, quota_bytes, used_bytes,
     * disabled, created_at, updated_at.
     */
    fun listUsers(): List<NuvoraRow> =
        store.query("SELECT $USER_COLUMNS FROM users ORDER BY created_at ASC, email ASC")

    /**
     * Atualiza os campos informados de um usuário (`null` = não alterar).
     * Nome, quota (>= 0) e papel são validados; `updated_at` avança.
     *
     * Um admin não pode rebaixar nem desabilitar a si mesmo. Esta assinatura
     * não recebe o id do requisitante, então a guarda aplicável aqui é a do
     * **último admin**: rebaixar ou desabilitar o único admin travaria a
     * nuvem sem ninguém para reverter. O handler (que conhece o requisitante)
     * deve ainda recusar a auto-operação quando houver mais de um admin.
     */
    fun updateUser(
        id: String,
        name: String? = null,
        quotaBytes: Long? = null,
        role: String? = null,
        disabled: Boolean? = null,
    ) {
        if (name != null) require(NuvoraAuthCore.validateName(name)) { "Nome inválido" }
        if (quotaBytes != null) require(quotaBytes >= 0) { "quotaBytes deve ser zero ou maior" }
        if (role != null) {
            require(role == NuvoraAuthCore.ROLE_ADMIN || role == NuvoraAuthCore.ROLE_MEMBER) {
                "Função inválida"
            }
        }
        val now = now()
        store.tx {
            val current = userById(id) ?: throw IllegalArgumentException("Usuário não encontrado")
            val isLastAdmin = current["role"] == NuvoraAuthCore.ROLE_ADMIN &&
                (store.scalarLong(
                    "SELECT COUNT(*) FROM users WHERE role = ?", NuvoraAuthCore.ROLE_ADMIN,
                ) ?: 0) <= 1
            if (isLastAdmin) {
                check(role != NuvoraAuthCore.ROLE_MEMBER) { "Não é possível rebaixar o último administrador" }
                check(disabled != true) { "Não é possível desativar o último administrador" }
            }
            val sets = mutableListOf<String>()
            val args = mutableListOf<Any?>()
            if (name != null) {
                sets += "name = ?"
                args += name.trim()
            }
            if (quotaBytes != null) {
                sets += "quota_bytes = ?"
                args += quotaBytes
            }
            if (role != null) {
                sets += "role = ?"
                args += role
            }
            if (disabled != null) {
                sets += "disabled = ?"
                args += if (disabled) 1L else 0L
            }
            if (sets.isEmpty()) return@tx
            sets += "updated_at = ?"
            args += now
            args += id
            // Só nomes fixos de coluna entram na SQL; os valores vão por bind.
            store.exec("UPDATE users SET ${sets.joinToString(", ")} WHERE id = ?", *args.toTypedArray())
        }
    }

    /**
     * Exclui um usuário. Nunca exclui o último admin. Os arquivos dele vão
     * para a lixeira do admin que exclui: mudam de dono (a FK de
     * `files.owner_id` impede apagar o usuário com arquivos), ganham
     * `trashed_at` e voltam para a raiz, com sufixo numérico quando o nome
     * colide com um arquivo da raiz do admin. Álbuns, uploads, convites e
     * compartilhamentos criados por ele também mudam de dono para o admin
     * (uploads ativos são abortados); as sessões somem por
     * `ON DELETE CASCADE` e `audit.user_id` não tem FK. Tudo numa transação.
     */
    fun deleteUser(id: String, requesterId: String) {
        val now = now()
        store.tx {
            val target = userById(id) ?: throw IllegalArgumentException("Usuário não encontrado")
            val requester = userById(requesterId)
                ?: throw IllegalArgumentException("Usuário não encontrado")
            check(requester["role"] == NuvoraAuthCore.ROLE_ADMIN) {
                "Só um administrador pode apagar usuários"
            }
            if (target["role"] == NuvoraAuthCore.ROLE_ADMIN) {
                val admins = store.scalarLong(
                    "SELECT COUNT(*) FROM users WHERE role = ?", NuvoraAuthCore.ROLE_ADMIN,
                ) ?: 0
                check(admins > 1) { "Não é possível apagar o último administrador" }
            }
            reassignFilesToTrash(id, requesterId, now)
            store.exec("UPDATE albums SET owner_id = ? WHERE owner_id = ?", requesterId, id)
            // Abortar os uploads ativos do excluído ANTES de trocar o dono:
            // depois da troca, o filtro por owner_id pegaria os do admin.
            store.exec(
                "UPDATE uploads SET status = 'aborted' WHERE owner_id = ? AND status = 'active'",
                id,
            )
            store.exec("UPDATE uploads SET owner_id = ? WHERE owner_id = ?", requesterId, id)
            store.exec("UPDATE invites SET created_by = ? WHERE created_by = ?", requesterId, id)
            store.exec("UPDATE shares SET created_by = ? WHERE created_by = ?", requesterId, id)
            store.exec("DELETE FROM users WHERE id = ?", id)
        }
    }

    /**
     * Lista as sessões ativas (não revogadas, não expiradas), da mais
     * recentemente usada à mais antiga. Com [userId] devolve só as dele
     * (visão do membro); com `null`, as de todos os usuários (visão do
     * admin — o filtro por papel é do handler). O `token_hash` nunca é
     * devolvido. Colunas: id, user_id, created_at, expires_at, last_seen_at,
     * ip, user_agent, revoked.
     */
    fun listSessions(userId: String?): List<NuvoraRow> {
        val now = now()
        return if (userId == null) {
            store.query(
                "SELECT $SESSION_COLUMNS FROM sessions " +
                    "WHERE revoked = 0 AND expires_at > ? ORDER BY last_seen_at DESC",
                now,
            )
        } else {
            store.query(
                "SELECT $SESSION_COLUMNS FROM sessions " +
                    "WHERE user_id = ? AND revoked = 0 AND expires_at > ? ORDER BY last_seen_at DESC",
                userId, now,
            )
        }
    }

    /**
     * Registra um evento na tabela `audit` e devolve o id da linha. Usado
     * pelos handlers (login, convites, exclusões…) e internamente por
     * [verify] para o `login_failed`. `userId`, `targetType`, `targetId`,
     * `detail` e `ip` aceitam `null`.
     */
    fun audit(
        userId: String?,
        action: String,
        targetType: String?,
        targetId: String?,
        detail: String?,
        ip: String?,
    ): Long = store.insert(
        "INSERT INTO audit(user_id, action, target_type, target_id, detail, ip, created_at) " +
            "VALUES(?, ?, ?, ?, ?, ?, ?)",
        userId, action, targetType, targetId, detail, ip, now(),
    )

    private fun now(): Long = System.currentTimeMillis()

    /** Linha pública de usuário: todas as colunas, menos `password_hash`. */
    private fun userById(id: String): NuvoraRow? =
        store.query("SELECT $USER_COLUMNS FROM users WHERE id = ?", id).firstOrNull()

    /**
     * Move os arquivos de [ownerId] para a lixeira de [newOwnerId]: mudam de
     * dono, voltam para a raiz (`parent_id = NULL`, para não deixar pai
     * pendurado) e ganham `trashed_at`. Nomes que colidem com arquivos da
     * raiz do novo dono ganham sufixo ` (2)`, ` (3)`… — a unicidade é
     * `(owner_id, parent_id, name)`.
     */
    private fun reassignFilesToTrash(ownerId: String, newOwnerId: String, now: Long) {
        val files = store.query(
            "SELECT id, name FROM files WHERE owner_id = ?", ownerId,
        )
        val takenNames = store.query(
            "SELECT name FROM files WHERE owner_id = ? AND parent_id IS NULL", newOwnerId,
        ).mapNotNull { it["name"] as? String }.toMutableSet()
        for (file in files) {
            val fileId = file["id"] as? String ?: continue
            var name = file["name"] as? String ?: continue
            if (name in takenNames) {
                var n = 2
                while ("$name ($n)" in takenNames) n++
                name = "$name ($n)"
            }
            takenNames += name
            store.exec(
                "UPDATE files SET owner_id = ?, parent_id = NULL, name = ?, trashed_at = ? " +
                    "WHERE id = ?",
                newOwnerId, name, now, fileId,
            )
        }
    }

    /** Chave em `meta` onde [createInvite] guarda a quota do convite (ver KDoc do método). */
    private fun inviteQuotaKey(inviteId: String): String = "invite_quota:$inviteId"

    companion object {
        /** Colunas públicas de `users` — nunca incluir `password_hash`. */
        private const val USER_COLUMNS =
            "id, email, name, role, quota_bytes, used_bytes, disabled, created_at, updated_at"

        /** Colunas públicas de `sessions` — nunca incluir `token_hash`. */
        private const val SESSION_COLUMNS =
            "id, user_id, created_at, expires_at, last_seen_at, ip, user_agent, revoked"
    }
}

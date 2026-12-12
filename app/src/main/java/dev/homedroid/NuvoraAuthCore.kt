package dev.homedroid

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Lógica pura de autenticação e autorização do Nuvora (Fase 2, M2): hash de senha,
 * validação de e-mail/senha/nome, tokens de sessão/convite e decisão de acesso a
 * arquivos. Sem nenhuma dependência do Android, para ser testável na JVM.
 *
 * O hash de senha reutiliza o padrão já provado do [AppLockCore] (PBKDF2-HMAC-SHA256,
 * formato `"iterations:salt:hash"` em base64), só com o número de iterações recomendado
 * pela OWASP 2023 para senhas de conta. Os tokens seguem o padrão do [AuthSecurity]:
 * 32 bytes aleatórios em hex, persistindo-se apenas o SHA-256.
 */
object NuvoraAuthCore {
    /** Iterações do PBKDF2 para senhas de conta (OWASP 2023 para PBKDF2-HMAC-SHA256). */
    const val PASSWORD_ITERATIONS = 210_000
    /** Tamanho da saída do PBKDF2, em bits. */
    const val PASSWORD_HASH_BITS = 256
    /** Tamanho do salt por usuário, em bytes (nunca reutilizado). */
    const val SALT_BYTES = 16

    /** Tamanho mínimo da senha do admin (setup inicial). */
    const val ADMIN_MIN_PASSWORD_LENGTH = 12
    /** Tamanho mínimo da senha de convidado (membro). */
    const val GUEST_MIN_PASSWORD_LENGTH = 8
    /** Tamanho máximo de qualquer senha. */
    const val MAX_PASSWORD_LENGTH = 128

    /** Tamanho máximo do nome de exibição do usuário, em caracteres. */
    const val MAX_NAME_LENGTH = 64

    /** Validade de um convite: 7 dias a partir da criação. */
    const val INVITE_VALIDITY_MS = 7 * 24 * 3600_000L
    /** Validade de uma sessão: 30 dias, com renovação deslizante a cada uso. */
    const val SESSION_VALIDITY_MS = 30 * 24 * 3600_000L

    /** Tamanho máximo do nome de um arquivo ou pasta, em caracteres. */
    const val MAX_FILE_NAME_LENGTH = 255

    /** Papel do administrador da nuvem familiar. */
    const val ROLE_ADMIN = "admin"
    /** Papel de membro convidado da família. */
    const val ROLE_MEMBER = "member"

    /** Permissão de compartilhamento: só visualizar (sem baixar). */
    const val PERMISSION_VIEW = "view"
    /** Permissão de compartilhamento: visualizar e baixar. */
    const val PERMISSION_DOWNLOAD = "download"

    private val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}\$")

    /**
     * Gera o hash de [password] no formato `"iterations:salt:hash"` (base64), com
     * [PASSWORD_ITERATIONS] iterações e salt aleatório de [SALT_BYTES] bytes. Dois hashes
     * da mesma senha nunca são iguais, porque o salt muda a cada chamada.
     */
    fun hashPassword(password: String): String =
        AppLockCore.encode(password, iterations = PASSWORD_ITERATIONS)

    /**
     * Verifica [password] contra o hash [stored] no formato `"iterations:salt:hash"`.
     * A comparação é em tempo constante ([MessageDigest.isEqual]). Um formato inválido
     * retorna false e nunca lança.
     */
    fun verifyPassword(password: String, stored: String): Boolean =
        AppLockCore.verify(password, stored)

    /** Normaliza um e-mail para armazenamento e comparação: trim + lowercase. */
    fun normalizeEmail(email: String): String = email.trim().lowercase()

    /**
     * Valida um e-mail após a normalização ([normalizeEmail]): um `@`, parte local de
     * até 64 caracteres sem ponto no início/fim nem pontos seguidos, domínio com rótulos
     * válidos e TLD alfabético de ao menos 2 letras, no máximo 254 caracteres no total.
     */
    fun validateEmail(email: String): Boolean {
        val normalized = normalizeEmail(email)
        if (normalized.length > 254) return false
        if (!EMAIL_REGEX.matches(normalized)) return false
        val local = normalized.substringBefore('@')
        val domain = normalized.substringAfter('@')
        if (local.length > 64 || local.startsWith('.') || local.endsWith('.') || ".." in local) return false
        if (domain.startsWith('.') || domain.endsWith('.') || ".." in domain) return false
        if (domain.split('.').any { it.isEmpty() || it.startsWith('-') || it.endsWith('-') }) return false
        return true
    }

    /**
     * Valida [password] contra as regras de senha do Nuvora e retorna a lista de erros
     * (vazia = válida). O mínimo é parâmetro porque o admin exige 12 caracteres e o
     * convidado 8 ([ADMIN_MIN_PASSWORD_LENGTH] / [GUEST_MIN_PASSWORD_LENGTH]); o máximo
     * é sempre [MAX_PASSWORD_LENGTH]. Senhas com caracteres de controle são rejeitadas.
     * As mensagens seguem o padrão em inglês do [AppAuthCore.validateCredentials].
     */
    fun validatePassword(password: String, minLength: Int = GUEST_MIN_PASSWORD_LENGTH): List<String> {
        val errors = mutableListOf<String>()
        if (password.length < minLength) errors += "Use uma senha de pelo menos $minLength caracteres"
        if (password.length > MAX_PASSWORD_LENGTH) errors += "A senha deve ter no máximo $MAX_PASSWORD_LENGTH caracteres"
        if (password.any { it.code < 0x20 || it.code == 0x7f }) errors += "A senha contém caracteres de controle inválidos"
        return errors
    }

    /** Nome de exibição válido: 1 a [MAX_NAME_LENGTH] caracteres, sem caracteres de controle. */
    fun validateName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_LENGTH) return false
        return trimmed.none { it.code < 0x20 || it.code == 0x7f }
    }

    /** Novo token aleatório (convite, reset, sessão): 32 bytes de [SecureRandom], em hex. */
    fun newToken(): String =
        ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

    /** SHA-256 em hex de um token — só o hash é persistido, nunca o token em claro. */
    fun sha256Hex(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Decisão pura de acesso a um arquivo ou pasta.
     *
     * - O dono ([userId] == [ownerId]) sempre pode acessar.
     * - Quem recebeu um compartilhamento explícito ([sharedPermission] `view` ou
     *   `download`) pode acessar, qualquer que seja o seu papel.
     * - **O admin nunca tem acesso automático ao arquivo privado de outro usuário.**
     *   O admin só vê metadados de quota, nunca o conteúdo; para ler um arquivo alheio
     *   ele precisa de um compartilhamento explícito, como qualquer outro usuário.
     * - Qualquer outro caso (outro usuário sem compartilhamento, permissão desconhecida)
     *   retorna false.
     */
    fun canAccess(userId: String, userRole: String, ownerId: String, sharedPermission: String?): Boolean =
        when {
            userId == ownerId -> true
            sharedPermission == PERMISSION_VIEW || sharedPermission == PERMISSION_DOWNLOAD -> true
            // Nem o admin lê arquivo privado alheio sem compartilhamento explícito.
            userRole == ROLE_ADMIN -> false
            else -> false
        }

    /**
     * Nome de arquivo ou pasta válido: não vazio, até [MAX_FILE_NAME_LENGTH] caracteres,
     * sem `/`, sem NUL e diferente de `.` e `..`. A checagem de path traversal completa
     * (resolver dentro da raiz Nuvora) é feita na camada de arquivos, não aqui.
     */
    fun validateFileName(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_FILE_NAME_LENGTH) return false
        if (name == "." || name == "..") return false
        return name.none { it == '/' || it == '\u0000' }
    }
}

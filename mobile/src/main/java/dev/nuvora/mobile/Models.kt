package dev.nuvora.mobile

import org.json.JSONArray
import org.json.JSONObject

/** Arquivo ou pasta do Nuvora. `modified` é o `updated_at` do servidor. */
data class NuvoraFile(
    val id: String,
    val name: String,
    val kind: String,
    val sizeBytes: Long,
    val mime: String?,
    val sha256: String?,
    val modified: Long,
    val createdAt: Long,
    val trashedAt: Long?,
    val shared: Boolean,
    val favorite: Boolean,
    val downloadUrl: String? = null,
) {
    val isFolder: Boolean get() = kind == "folder"

    companion object {
        fun fromJson(json: JSONObject): NuvoraFile = NuvoraFile(
            id = json.getString("id"),
            name = json.getString("name"),
            kind = json.optString("kind", "file"),
            sizeBytes = json.optLong("sizeBytes", 0L),
            mime = json.optString("mime").takeIf { it.isNotEmpty() },
            sha256 = json.optString("sha256").takeIf { it.isNotEmpty() },
            modified = json.optLong("modified", 0L),
            createdAt = json.optLong("createdAt", 0L),
            trashedAt = if (json.isNull("trashedAt")) null else json.optLong("trashedAt"),
            shared = json.optBoolean("shared", false),
            favorite = json.optBoolean("favorite", false),
            downloadUrl = json.optString("downloadUrl").takeIf { it.isNotEmpty() },
        )
    }
}

/** Resultado de `GET /api/nuvora/files`: a lista e a pasta-pai (null na raiz). */
data class FileList(
    val files: List<NuvoraFile>,
    val parent: NuvoraFile?,
)

/** Usuário da família (nunca inclui hash de senha). */
data class NuvoraUser(
    val id: String,
    val name: String,
    val email: String,
    val role: String,
    val quotaBytes: Long,
    val usedBytes: Long,
    val disabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
) {
    val isAdmin: Boolean get() = role == "admin"

    /** Quota 0 = ilimitada (admin). */
    val hasUnlimitedQuota: Boolean get() = quotaBytes == 0L

    /** Serializa o usuário para guardar no [SessionStore] (sem senha). */
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("email", email)
        .put("role", role)
        .put("quotaBytes", quotaBytes)
        .put("usedBytes", usedBytes)
        .put("disabled", disabled)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)

    companion object {
        fun fromJson(json: JSONObject): NuvoraUser = NuvoraUser(
            id = json.getString("id"),
            name = json.optString("name", ""),
            email = json.optString("email", ""),
            role = json.optString("role", "member"),
            quotaBytes = json.optLong("quotaBytes", 0L),
            usedBytes = json.optLong("usedBytes", 0L),
            disabled = json.optBoolean("disabled", false),
            createdAt = json.optLong("createdAt", 0L),
            updatedAt = json.optLong("updatedAt", 0L),
        )
    }
}

/** Resposta de `GET /api/nuvora/status`. */
data class ServerStatus(
    val setupDone: Boolean,
    val serverName: String,
    val version: String,
    /** versionCode do servidor (0 em servidores antigos, sem o campo). */
    val build: Long = 0L,
) {
    companion object {
        fun fromJson(json: JSONObject): ServerStatus = ServerStatus(
            setupDone = json.optBoolean("setupDone", false),
            serverName = json.optString("serverName", ""),
            version = json.optString("version", ""),
            build = json.optLong("build", 0L),
        )
    }
}

/** Uso de armazenamento de um usuário (item de `byUser` do storage). */
data class StorageUser(
    val userId: String,
    val name: String,
    val email: String,
    val usedBytes: Long,
    val quotaBytes: Long,
) {
    companion object {
        fun fromJson(json: JSONObject): StorageUser = StorageUser(
            userId = json.getString("userId"),
            name = json.optString("name", ""),
            email = json.optString("email", ""),
            usedBytes = json.optLong("usedBytes", 0L),
            quotaBytes = json.optLong("quotaBytes", 0L),
        )
    }
}

/** Resposta de `GET /api/nuvora/storage`. */
data class StorageInfo(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val byUser: List<StorageUser>,
    val hdPresent: Boolean,
    val hdLabel: String?,
) {
    companion object {
        fun fromJson(json: JSONObject): StorageInfo = StorageInfo(
            totalBytes = json.optLong("totalBytes", 0L),
            freeBytes = json.optLong("freeBytes", 0L),
            usedBytes = json.optLong("usedBytes", 0L),
            byUser = json.optJSONArray("byUser").orEmpty().map { StorageUser.fromJson(it as JSONObject) },
            hdPresent = json.optBoolean("hdPresent", false),
            hdLabel = json.optString("hdLabel").takeIf { it.isNotEmpty() },
        )
    }
}

/** Álbum. `files` só vem preenchido em `GET /api/nuvora/albums/{id}`. */
data class Album(
    val id: String,
    val name: String,
    val ownerId: String,
    val coverFileId: String?,
    val shared: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val files: List<NuvoraFile> = emptyList(),
) {
    companion object {
        fun fromJson(json: JSONObject): Album = Album(
            id = json.getString("id"),
            name = json.optString("name", ""),
            ownerId = json.optString("ownerId", ""),
            coverFileId = json.optString("coverFileId").takeIf { it.isNotEmpty() },
            shared = json.optBoolean("shared", false),
            createdAt = json.optLong("createdAt", 0L),
            updatedAt = json.optLong("updatedAt", 0L),
            files = json.optJSONArray("files").orEmpty().map { NuvoraFile.fromJson(it as JSONObject) },
        )
    }
}

/** Sessão de upload TUS ativa (create / HEAD). */
data class UploadSession(
    val uploadId: String,
    val offset: Long,
    val totalBytes: Long,
) {
    companion object {
        fun fromJson(json: JSONObject): UploadSession = UploadSession(
            uploadId = json.getString("uploadId"),
            offset = json.optLong("offset", 0L),
            totalBytes = json.optLong("totalBytes", 0L),
        )
    }
}

/** Resultado de `POST /api/nuvora/upload/{id}/complete`. */
data class CompleteUploadResult(
    val fileId: String,
    /** Id do arquivo já existente com o mesmo conteúdo, quando houver dedup (aviso). */
    val duplicateOf: String?,
) {
    companion object {
        fun fromJson(json: JSONObject): CompleteUploadResult = CompleteUploadResult(
            fileId = json.getString("fileId"),
            duplicateOf = json.optString("duplicateOf").takeIf { it.isNotEmpty() },
        )
    }
}

/** Convite. `link` só vem no create; `usedAt`/`createdBy` só vêm na listagem. */
data class Invite(
    val id: String,
    val email: String,
    val role: String,
    val quotaBytes: Long?,
    val expiresAt: Long,
    val usedAt: Long?,
    val createdBy: String?,
    val link: String?,
) {
    val isUsed: Boolean get() = usedAt != null

    companion object {
        fun fromJson(json: JSONObject): Invite = Invite(
            id = json.getString("id"),
            email = json.optString("email", ""),
            role = json.optString("role", "member"),
            quotaBytes = if (json.has("quotaBytes")) json.optLong("quotaBytes") else null,
            expiresAt = json.optLong("expiresAt", 0L),
            usedAt = if (json.has("usedAt") && !json.isNull("usedAt")) json.optLong("usedAt") else null,
            createdBy = json.optString("createdBy").takeIf { it.isNotEmpty() },
            link = json.optString("link").takeIf { it.isNotEmpty() },
        )
    }
}

/** Sessão ativa (admin vê todas; o dono vê as suas na revogação). */
data class NuvoraSession(
    val id: String,
    val userId: String,
    val userEmail: String?,
    val userName: String?,
    val createdAt: Long,
    val expiresAt: Long,
    val lastSeenAt: Long,
    val ip: String?,
    val userAgent: String?,
) {
    companion object {
        fun fromJson(json: JSONObject): NuvoraSession = NuvoraSession(
            id = json.getString("id"),
            userId = json.optString("userId", ""),
            userEmail = json.optString("userEmail").takeIf { it.isNotEmpty() },
            userName = json.optString("userName").takeIf { it.isNotEmpty() },
            createdAt = json.optLong("createdAt", 0L),
            expiresAt = json.optLong("expiresAt", 0L),
            lastSeenAt = json.optLong("lastSeenAt", 0L),
            ip = json.optString("ip").takeIf { it.isNotEmpty() },
            userAgent = json.optString("userAgent").takeIf { it.isNotEmpty() },
        )
    }
}

/** Evento de auditoria (`GET /api/nuvora/audit`). */
data class AuditEvent(
    val id: Long,
    val userId: String?,
    val action: String,
    val targetType: String?,
    val targetId: String?,
    val detail: String?,
    val ip: String?,
    val createdAt: Long,
) {
    companion object {
        fun fromJson(json: JSONObject): AuditEvent = AuditEvent(
            id = json.optLong("id", 0L),
            userId = json.optString("userId").takeIf { it.isNotEmpty() },
            action = json.optString("action", ""),
            targetType = json.optString("targetType").takeIf { it.isNotEmpty() },
            targetId = json.optString("targetId").takeIf { it.isNotEmpty() },
            detail = json.optString("detail").takeIf { it.isNotEmpty() },
            ip = json.optString("ip").takeIf { it.isNotEmpty() },
            createdAt = json.optLong("createdAt", 0L),
        )
    }
}

/** Resultado de `GET /api/nuvora/pairing/{token}` (pareamento por QR, opcional). */
data class PairingValidation(
    val ok: Boolean,
    val serverName: String,
    val setupDone: Boolean,
) {
    companion object {
        fun fromJson(json: JSONObject): PairingValidation = PairingValidation(
            ok = json.optBoolean("ok", false),
            serverName = json.optString("serverName", ""),
            setupDone = json.optBoolean("setupDone", false),
        )
    }
}

/** Campos editáveis de um usuário em `PATCH /api/nuvora/users/{id}`. */
data class UserUpdate(
    val name: String? = null,
    val quotaBytes: Long? = null,
    val role: String? = null,
    val disabled: Boolean? = null,
)

/**
 * Estado do acesso remoto (`GET /api/nuvora/remote-access`, admin; o POST
 * com `{serve}` devolve o mesmo formato). `publicUrl` é
 * `https://<hostname>.<tailnet>.ts.net` quando `serve` é `"funnel"` e o
 * Tailscale está Running; senão null. `tailnet` é derivado do `publicUrl`
 * (ou do campo `tailnet`, quando o servidor o mandar).
 */
data class RemoteAccessStatus(
    val tailscaleEnabled: Boolean,
    val serve: String,
    val hostname: String,
    val publicUrl: String?,
    val state: String,
    val authUrl: String?,
    val loginRequired: Boolean,
    val tailnet: String? = null,
) {
    /** Verdadeiro quando o Funnel está publicado e a URL pública existe. */
    val isPublic: Boolean get() = serve == "funnel" && publicUrl != null

    companion object {
        fun fromJson(json: JSONObject): RemoteAccessStatus {
            val publicUrl = json.optString("publicUrl").takeIf { it.isNotEmpty() }
            val tailnet = json.optString("tailnet").takeIf { it.isNotEmpty() }
                ?: publicUrl?.let { RemoteAccessCore.tailnetFromPublicUrl(it) }
            return RemoteAccessStatus(
                tailscaleEnabled = json.optBoolean("tailscaleEnabled", false),
                serve = json.optString("serve", "off").takeIf { it.isNotEmpty() } ?: "off",
                hostname = json.optString("hostname", ""),
                publicUrl = publicUrl,
                state = json.optString("state", ""),
                authUrl = json.optString("authUrl").takeIf { it.isNotEmpty() },
                loginRequired = json.optBoolean("loginRequired", false),
                tailnet = tailnet,
            )
        }
    }
}

internal fun JSONArray?.orEmpty(): List<Any> {
    if (this == null) return emptyList()
    val out = ArrayList<Any>(length())
    for (i in 0 until length()) out.add(get(i))
    return out
}

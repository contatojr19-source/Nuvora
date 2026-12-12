package dev.homedroid

import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.file.Files

/** Prefixo da raiz de cada usuário dentro da raiz Nuvora: `<raiz>/users/<userId>/…`. */
internal fun userRootPrefix(userId: String) = "users/$userId"

/**
 * Se já existe um item com [name] na pasta [parentId] da conta [ownerId]
 * (raiz quando `parentId` é null). Conta também os itens na lixeira: o UNIQUE
 * `(owner_id, parent_id, name)` do esquema v1 não distingue lixeira, então
 * um nome na lixeira ainda bloqueia a criação (o handler de mkdir/upload
 * precisa consultar antes de inserir — o UNIQUE sozinho não impede duplicata
 * na raiz, onde `parent_id` é NULL).
 */
internal fun duplicateFileNameExists(
    store: NuvoraStore,
    ownerId: String,
    parentId: String?,
    name: String,
): Boolean {
    val count = if (parentId == null) {
        store.scalarLong(
            "SELECT COUNT(*) FROM files WHERE owner_id = ? AND parent_id IS NULL AND name = ?",
            ownerId, name,
        )
    } else {
        store.scalarLong(
            "SELECT COUNT(*) FROM files WHERE owner_id = ? AND parent_id = ? AND name = ?",
            ownerId, parentId, name,
        )
    } ?: 0
    return count > 0
}

/** `true` quando o caminho canônico de [file] está dentro de [rootCanonical]. */
internal fun isInsideRoot(rootCanonical: File, file: File): Boolean {
    val target = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
    return target == rootCanonical || target.path.startsWith(rootCanonical.path + File.separator)
}

/**
 * O arquivo no HD para um `storage_path` relativo à raiz Nuvora, ou null
 * quando o caminho escapa da raiz (traversal ou symlink). A checagem canônica
 * é a segunda barreira — a primeira é [NuvoraFilesCore.resolveStoragePath] na
 * criação do caminho.
 */
internal fun resolveInsideRoot(root: File, storagePath: String): File? {
    val canonicalRoot = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
    val target = File(canonicalRoot, storagePath)
    return if (isInsideRoot(canonicalRoot, target)) target else null
}

/** MIME pela extensão, como o `FileBrowser` faz (sem ele, `application/octet-stream`). */
internal fun mimeTypeFor(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

/**
 * Handlers de arquivos, álbuns e lixeira do Nuvora (módulo M3 da Fase 2,
 * desenho §2d/§2f). Camada fina: resolve permissão e dono no [NuvoraStore],
 * valida com o [NuvoraFilesCore] e toca no disco só dentro da raiz Nuvora.
 *
 * Permissão em toda requisição (desenho §04):
 * - o dono sempre pode tudo no próprio arquivo;
 * - quem recebeu compartilhamento explícito pode ler (`view`) ou ler e baixar
 *   (`download`), inclusive por herança de uma pasta ancestral compartilhada;
 * - **o admin nunca lê conteúdo privado alheio** — sem compartilhamento
 *   explícito, não há acesso, qualquer que seja o papel;
 * - sem nenhum acesso, a resposta é 404 (não 403): a existência de arquivo
 *   alheio nunca vaza. Só quem já tem acesso de leitura recebe 403, quando a
 *   ação exige mais (ex.: baixar um arquivo compartilhado como `view`, ou
 *   alterar um arquivo que não é seu).
 *
 * Favoritos e compartilhamento de álbum não têm coluna no esquema v1, então
 * vivem em `meta`: `favorite:<userId>:<fileId>` e
 * `album_share:<albumId>:<userId>` (= `view`/`download`). O favorito é por
 * usuário — favoritar um arquivo compartilhado não afeta o dono.
 */
class NuvoraFiles(
    private val store: NuvoraStore,
    private val auth: NuvoraAuth,
    private val setup: NuvoraSetup,
) {
    // --- arquivos ------------------------------------------------------------------------

    /** Despacha as rotas /api/nuvora/files/...` (o `seg` já vem sem o `files`). */
    fun handle(r: Request, user: NuvoraRow, seg: List<String>): Response {
        return when {
            r.method == "GET" && seg.isEmpty() -> list(r, user)
            r.method == "POST" && seg == listOf("mkdir") -> mkdir(r, user)
            r.method == "GET" && seg.size == 1 -> getFile(user, seg[0])
            r.method == "GET" && seg.size == 2 && seg[1] == "download" -> download(r, user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "move" -> move(r, user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "rename" -> rename(r, user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "favorite" -> favorite(r, user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "trash" -> trashItem(user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "restore" -> restore(user, seg[0])
            r.method == "DELETE" && seg.size == 1 -> delete(user, seg[0])
            else -> throw NuvoraApiError(404, "endpoint não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
    }

    /**
     * `GET /api/nuvora/files?parentId=&q=&favorites=&recent=`: lista uma pasta
     * (raiz quando sem `parentId`), busca por nome (`q`), só favoritos ou só
     * recentes. A raiz mostra os itens próprios mais os compartilhados
     * diretamente com o usuário; a busca e os recentes cobrem os próprios mais
     * os compartilhados diretamente (descendentes de pasta compartilhada não
     * entram na busca — aparecem navegando pela pasta). Paginação `limit`
     * (máx. 200) / `offset`.
     */
    private fun list(r: Request, user: NuvoraRow): Response {
        val page = NuvoraDbCore.page(r.query["limit"]?.toIntOrNull(), r.query["offset"]?.toLongOrNull())
        val uid = userId(user)
        val q = r.query["q"]?.trim().orEmpty()
        val parentId = r.query["parentId"]?.takeIf { it.isNotEmpty() }
        val rows: List<NuvoraRow>
        var parent: NuvoraRow? = null
        when {
            q.isNotEmpty() -> rows = searchFiles(uid, q, page)
            r.query["favorites"] == "1" -> rows = favoriteFiles(uid, page)
            r.query["recent"] == "1" -> rows = store.query(
                "SELECT $FILE_COLUMNS FROM files WHERE trashed_at IS NULL " +
                    "AND (owner_id = ? OR id IN (SELECT file_id FROM shares WHERE shared_with = ?)) " +
                    "ORDER BY created_at DESC LIMIT ? OFFSET ?",
                uid, uid, page.limit, page.offset,
            )
            parentId != null -> {
                parent = fileRow(parentId)
                    ?: throw NuvoraApiError(404, "Pasta não encontrada", NuvoraApi.CODE_NOT_FOUND)
                if ((parent["trashed_at"] as? Long) != null) {
                    throw NuvoraApiError(404, "Pasta não encontrada", NuvoraApi.CODE_NOT_FOUND)
                }
                if (parent["kind"] != "folder") {
                    throw NuvoraApiError(400, "Não é uma pasta", NuvoraApi.CODE_INVALID_REQUEST)
                }
                if (effectivePermission(parent, user) == null) {
                    throw NuvoraApiError(404, "Pasta não encontrada", NuvoraApi.CODE_NOT_FOUND)
                }
                rows = store.query(
                    "SELECT $FILE_COLUMNS FROM files WHERE parent_id = ? AND trashed_at IS NULL " +
                        "ORDER BY kind DESC, name ASC LIMIT ? OFFSET ?",
                    parentId, page.limit, page.offset,
                )
            }
            else -> rows = store.query(
                "SELECT $FILE_COLUMNS FROM files WHERE trashed_at IS NULL AND " +
                    "(owner_id = ? AND parent_id IS NULL " +
                    "OR id IN (SELECT file_id FROM shares WHERE shared_with = ?)) " +
                    "ORDER BY kind DESC, name ASC LIMIT ? OFFSET ?",
                uid, uid, page.limit, page.offset,
            )
        }
        return Response.json(
            JSONObject()
                .put("files", jsonArray(rows.map { fileJson(it, user) }))
                .put("parent", parent?.let { fileJson(it, user) } ?: JSONObject.NULL),
        )
    }

    /** `POST /api/nuvora/files/mkdir` `{parentId?, name}` → `{id}`. */
    private fun mkdir(r: Request, user: NuvoraRow): Response {
        val body = r.json()
        val name = body.optString("name")
        val parentId = body.optString("parentId").takeIf { it.isNotEmpty() }
        NuvoraDbCore.validateName(name)?.let {
            throw NuvoraApiError(400, it, NuvoraApi.CODE_INVALID_REQUEST)
        }
        val uid = userId(user)
        val parent = parentId?.let { resolveParentFolder(it, uid) }
        if (duplicateFileNameExists(store, uid, parentId, name)) {
            throw NuvoraApiError(409, "Já existe um item com este nome", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        val root = hdRoot()
        val parentPath = (parent?.get("storage_path") as? String) ?: userRootPrefix(uid)
        val storagePath = NuvoraFilesCore.resolveStoragePath(parentPath, name)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        val dir = resolveInsideRoot(root, storagePath)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw NuvoraApiError(500, "Não foi possível criar a pasta", NuvoraApi.CODE_INTERNAL)
        }
        val id = auth.newId()
        val now = System.currentTimeMillis()
        try {
            store.exec(
                "INSERT INTO files(id, owner_id, parent_id, name, kind, sha256, size_bytes, mime, " +
                    "storage_path, trashed_at, created_at, updated_at) " +
                    "VALUES(?, ?, ?, ?, 'folder', NULL, 0, NULL, ?, NULL, ?, ?)",
                id, uid, parentId, name, storagePath, now, now,
            )
        } catch (e: Exception) {
            runCatching { dir.delete() }
            throw e
        }
        return Response.json(JSONObject().put("ok", true).put("id", id), 201)
    }

    /** `GET /api/nuvora/files/{id}`: metadados + `downloadUrl`. */
    private fun getFile(user: NuvoraRow, id: String): Response {
        val file = requireReadable(user, id, download = false)
        return Response.json(
            fileJson(file, user).put("downloadUrl", "/api/nuvora/files/$id/download"),
        )
    }

    /**
     * `GET /api/nuvora/files/{id}/download`: streaming com Range (206/416),
     * no mesmo padrão do `FileBrowser.download()` — `inline=1` reproduz no
     * navegador em vez de baixar. Arquivos do usuário nunca rodam script nesta
     * origem (mesmo CSP do `FileBrowser`).
     */
    private fun download(r: Request, user: NuvoraRow, id: String): Response {
        val file = requireReadable(user, id, download = true)
        if (file["kind"] != "file") {
            throw NuvoraApiError(400, "Pastas não podem ser baixadas", NuvoraApi.CODE_INVALID_REQUEST)
        }
        val root = hdRoot()
        val disk = resolveInsideRoot(root, file["storage_path"] as String)
            ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (!disk.isFile) throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        return rangeResponse(r, disk, file["name"] as String, file["mime"] as? String)
    }

    /** `POST /api/nuvora/files/{id}/move` `{parentId}` (null = raiz da conta). */
    private fun move(r: Request, user: NuvoraRow, id: String): Response {
        val file = requireOwner(user, id)
        val newParentId = r.json().optString("parentId").takeIf { it.isNotEmpty() }
        if (newParentId == file["parent_id"]) return Response.json(JSONObject().put("ok", true))
        val uid = userId(user)
        if (newParentId != null) {
            resolveParentFolder(newParentId, uid)
            val ancestors = ancestorsOf(newParentId)
            if (!NuvoraFilesCore.canMove(id, newParentId, ancestors)) {
                throw NuvoraApiError(400, "Não é possível mover uma pasta para dentro dela mesma", NuvoraApi.CODE_INVALID_REQUEST)
            }
        }
        if (duplicateFileNameExists(store, uid, newParentId, file["name"] as String)) {
            throw NuvoraApiError(409, "Já existe um item com este nome", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        relocate(file, newParentId, file["name"] as String, hdRoot())
        return Response.json(JSONObject().put("ok", true))
    }

    /** `POST /api/nuvora/files/{id}/rename` `{name}`. */
    private fun rename(r: Request, user: NuvoraRow, id: String): Response {
        val file = requireOwner(user, id)
        val name = r.json().optString("name")
        NuvoraDbCore.validateName(name)?.let {
            throw NuvoraApiError(400, it, NuvoraApi.CODE_INVALID_REQUEST)
        }
        if (name == file["name"] as String) return Response.json(JSONObject().put("ok", true))
        if (duplicateFileNameExists(store, file["owner_id"] as String, file["parent_id"] as? String, name)) {
            throw NuvoraApiError(409, "Já existe um item com este nome", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        relocate(file, file["parent_id"] as? String, name, hdRoot())
        return Response.json(JSONObject().put("ok", true))
    }

    /** `POST /api/nuvora/files/{id}/favorite` `{favorite: bool}` (por usuário). */
    private fun favorite(r: Request, user: NuvoraRow, id: String): Response {
        val file = fileRow(id) ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if ((file["trashed_at"] as? Long) != null) {
            throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        if (effectivePermission(file, user) == null) {
            throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        val favorite = r.json().optBoolean("favorite", true)
        val key = "favorite:${userId(user)}:$id"
        if (favorite) {
            store.exec("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", key, "1")
        } else {
            store.exec("DELETE FROM meta WHERE key = ?", key)
        }
        return Response.json(JSONObject().put("ok", true).put("favorite", favorite))
    }

    /**
     * `POST /api/nuvora/files/{id}/trash`: soft-delete (`trashed_at = now`); o
     * arquivo continua no HD no mesmo lugar e continua contando na quota até a
     * exclusão definitiva. Filhos de pasta na lixeira somem da navegação junto
     * com ela (o pai some da lista) e voltam com ela no restore.
     */
    private fun trashItem(user: NuvoraRow, id: String): Response {
        val file = requireOwner(user, id)
        if (!NuvoraFilesCore.canTrash(file["trashed_at"] as? Long)) {
            throw NuvoraApiError(409, "Já está na lixeira", NuvoraApi.CODE_ALREADY_TRASHED)
        }
        val now = System.currentTimeMillis()
        store.exec("UPDATE files SET trashed_at = ?, updated_at = ? WHERE id = ?", now, now, id)
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `POST /api/nuvora/files/{id}/restore`: volta da lixeira; se o pai não
     * existe mais (ou está na lixeira), restaura na raiz. Restaurar nunca é
     * bloqueado: colisão de nome no destino ganha sufixo ` (2)`, ` (3)`…
     */
    private fun restore(user: NuvoraRow, id: String): Response {
        val file = requireOwner(user, id)
        if ((file["trashed_at"] as? Long) == null) {
            throw NuvoraApiError(409, "Não está na lixeira", NuvoraApi.CODE_NOT_IN_TRASH)
        }
        val uid = userId(user)
        val parentId = file["parent_id"] as? String
        val parent = parentId?.let { fileRow(it) }
        val parentExists = parent != null && (parent["trashed_at"] as? Long) == null
        val targetParent = NuvoraFilesCore.restoreParentId(parentId, parentExists)
        var targetName = file["name"] as String
        if (duplicateFileNameExists(store, uid, targetParent, targetName)) {
            var n = 2
            while (duplicateFileNameExists(store, uid, targetParent, "$targetName ($n)")) n++
            targetName = "$targetName ($n)"
        }
        val root = hdRoot()
        if (targetName != file["name"] as String || targetParent != parentId) {
            relocate(file, targetParent, targetName, root)
        }
        store.exec(
            "UPDATE files SET trashed_at = NULL, updated_at = ? WHERE id = ?",
            System.currentTimeMillis(), id,
        )
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `DELETE /api/nuvora/files/{id}`: exclusão permanente, **só** a partir da
     * lixeira (409 caso contrário). Apaga a subárvore do HD e do banco, aborta
     * uploads ativos apontando para ela e devolve os bytes à quota do dono.
     * O disco é apagado antes do banco (precedente da purga da lixeira).
     */
    private fun delete(user: NuvoraRow, id: String): Response {
        val file = requireOwner(user, id)
        if ((file["trashed_at"] as? Long) == null) {
            throw NuvoraApiError(409, "Mova para a lixeira primeiro", NuvoraApi.CODE_NOT_IN_TRASH)
        }
        val root = hdRoot()
        val ownerId = file["owner_id"] as String
        val storagePath = file["storage_path"] as String
        val disk = resolveInsideRoot(root, storagePath)
        if (disk != null) deleteTree(disk)
        val prefixPattern = "${NuvoraDbCore.escapeLike("$storagePath/")}%"
        store.tx { s ->
            val ids = s.query(
                "SELECT id FROM files WHERE owner_id = ? AND " +
                    "(storage_path = ? OR storage_path LIKE ? ESCAPE '\\')",
                ownerId, storagePath, prefixPattern,
            ).mapNotNull { it["id"] as? String }
            if (ids.isNotEmpty()) {
                val placeholders = ids.joinToString(",") { "?" }
                s.exec(
                    "UPDATE uploads SET status = 'aborted' WHERE status = 'active' AND " +
                        "parent_id IN ($placeholders)",
                    *ids.toTypedArray(),
                )
            }
            val bytes = s.scalarLong(
                "SELECT COALESCE(SUM(size_bytes), 0) FROM files WHERE owner_id = ? AND " +
                    "(storage_path = ? OR storage_path LIKE ? ESCAPE '\\')",
                ownerId, storagePath, prefixPattern,
            ) ?: 0L
            s.exec(
                "DELETE FROM files WHERE owner_id = ? AND " +
                    "(storage_path = ? OR storage_path LIKE ? ESCAPE '\\')",
                ownerId, storagePath, prefixPattern,
            )
            if (bytes > 0) {
                s.exec(
                    "UPDATE users SET used_bytes = MAX(0, used_bytes - ?) WHERE id = ?",
                    bytes, ownerId,
                )
            }
        }
        store.exec("DELETE FROM meta WHERE key LIKE ?", "favorite:%:${NuvoraDbCore.escapeLike(id)}")
        return Response.json(JSONObject().put("ok", true))
    }

    // --- lixeira ----------------------------------------------------------------------------

    /** `GET /api/nuvora/trash` (sessão): a lixeira do usuário (o admin vê todas). */
    fun trash(r: Request, user: NuvoraRow): Response {
        val page = NuvoraDbCore.page(r.query["limit"]?.toIntOrNull(), r.query["offset"]?.toLongOrNull())
        val rows = if (user["role"] == NuvoraAuthCore.ROLE_ADMIN) {
            store.query(
                "SELECT $FILE_COLUMNS FROM files WHERE trashed_at IS NOT NULL " +
                    "ORDER BY trashed_at DESC LIMIT ? OFFSET ?",
                page.limit, page.offset,
            )
        } else {
            store.query(
                "SELECT $FILE_COLUMNS FROM files WHERE owner_id = ? AND trashed_at IS NOT NULL " +
                    "ORDER BY trashed_at DESC LIMIT ? OFFSET ?",
                userId(user), page.limit, page.offset,
            )
        }
        return Response.json(JSONObject().put("files", jsonArray(rows.map { fileJson(it, user) })))
    }

    // --- álbuns -----------------------------------------------------------------------------

    /** Despacha as rotas /api/nuvora/albums/...` (o `seg` já vem sem o `albums`). */
    fun handleAlbum(r: Request, user: NuvoraRow, seg: List<String>): Response {
        return when {
            r.method == "GET" && seg.isEmpty() -> listAlbums(user)
            r.method == "POST" && seg.isEmpty() -> createAlbum(r, user)
            r.method == "GET" && seg.size == 1 -> getAlbum(user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "files" -> addAlbumFile(r, user, seg[0])
            r.method == "DELETE" && seg.size == 3 && seg[1] == "files" -> removeAlbumFile(user, seg[0], seg[2])
            r.method == "POST" && seg.size == 2 && seg[1] == "share" -> shareAlbum(r, user, seg[0])
            r.method == "DELETE" && seg.size == 2 && seg[1] == "share" -> unshareAlbum(r, user, seg[0])
            else -> throw NuvoraApiError(404, "endpoint não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
    }

    /** `GET /api/nuvora/albums`: os álbuns do usuário + os compartilhados com ele. */
    private fun listAlbums(user: NuvoraRow): Response {
        val uid = userId(user)
        val own = store.query(
            "SELECT $ALBUM_COLUMNS FROM albums WHERE owner_id = ? ORDER BY name ASC", uid,
        )
        val sharedIds = sharedAlbumIds(uid)
        val shared = if (sharedIds.isEmpty()) emptyList() else store.query(
            "SELECT $ALBUM_COLUMNS FROM albums WHERE id IN (${sharedIds.joinToString(",") { "?" }}) " +
                "ORDER BY name ASC",
            *sharedIds.toTypedArray(),
        )
        val rows = (own + shared).distinctBy { it["id"] }
        return Response.json(JSONObject().put("albums", jsonArray(rows.map { albumJson(it, user) })))
    }

    /** `POST /api/nuvora/albums` `{name}` → `{id}`. */
    private fun createAlbum(r: Request, user: NuvoraRow): Response {
        val name = r.json().optString("name")
        NuvoraDbCore.validateName(name)?.let {
            throw NuvoraApiError(400, it, NuvoraApi.CODE_INVALID_REQUEST)
        }
        val id = auth.newId()
        val now = System.currentTimeMillis()
        store.exec(
            "INSERT INTO albums(id, owner_id, name, cover_file_id, created_at, updated_at) " +
                "VALUES(?, ?, ?, NULL, ?, ?)",
            id, userId(user), name.trim(), now, now,
        )
        return Response.json(JSONObject().put("ok", true).put("id", id), 201)
    }

    /**
     * `GET /api/nuvora/albums/{id}`: o álbum e seus arquivos. Não está na tabela
     * do desenho §2d, mas sem ela o cliente não lê o conteúdo do álbum.
     */
    private fun getAlbum(user: NuvoraRow, id: String): Response {
        val album = requireAlbum(user, id)
        val fileRows = store.query(
            "SELECT f.$FILE_COLUMNS FROM files f JOIN album_files af ON af.file_id = f.id " +
                "WHERE af.album_id = ? AND f.trashed_at IS NULL ORDER BY af.position ASC",
            id,
        )
        return Response.json(
            albumJson(album, user).put("files", jsonArray(fileRows.map { fileJson(it, user) })),
        )
    }

    /**
     * `POST /api/nuvora/albums/{id}/files` `{fileId}`: adiciona foto/vídeo; só
     * o dono do álbum edita, e o arquivo precisa ser legível por ele. A
     * primeira foto vira a capa do álbum.
     */
    private fun addAlbumFile(r: Request, user: NuvoraRow, id: String): Response {
        val album = requireAlbumOwner(user, id)
        val fileId = r.json().optString("fileId")
        val file = fileRow(fileId) ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if ((file["trashed_at"] as? Long) != null) {
            throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        if (effectivePermission(file, user) == null) {
            throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        val existing = store.scalarLong(
            "SELECT COUNT(*) FROM album_files WHERE album_id = ? AND file_id = ?", id, fileId,
        ) ?: 0
        if (existing > 0) {
            throw NuvoraApiError(409, "O arquivo já está no álbum", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        val position = store.scalarLong(
            "SELECT COALESCE(MAX(position), -1) + 1 FROM album_files WHERE album_id = ?", id,
        ) ?: 0
        store.tx { s ->
            s.exec(
                "INSERT INTO album_files(album_id, file_id, position) VALUES(?, ?, ?)",
                id, fileId, position,
            )
            if (album["cover_file_id"] == null) {
                s.exec("UPDATE albums SET cover_file_id = ? WHERE id = ?", fileId, id)
            }
        }
        return Response.json(JSONObject().put("ok", true))
    }

    /** `DELETE /api/nuvora/albums/{id}/files/{fileId}`: tira do álbum (não apaga o arquivo). */
    private fun removeAlbumFile(user: NuvoraRow, id: String, fileId: String): Response {
        requireAlbumOwner(user, id)
        val removed = store.exec(
            "DELETE FROM album_files WHERE album_id = ? AND file_id = ?", id, fileId,
        )
        if (removed == 0) throw NuvoraApiError(404, "O arquivo não está no álbum", NuvoraApi.CODE_NOT_FOUND)
        return Response.json(JSONObject().put("ok", true))
    }

    /**
     * `POST /api/nuvora/albums/{id}/share` `{userId, permission}`: concede
     * acesso ao álbum. Só o dono compartilha. O compartilhamento vive em
     * `meta` (`album_share:<albumId>:<userId>`), porque o `shares.file_id` tem
     * FK para `files(id)` e não aceita um álbum.
     */
    private fun shareAlbum(r: Request, user: NuvoraRow, id: String): Response {
        requireAlbumOwner(user, id)
        val body = r.json()
        val targetId = body.optString("userId")
        val permission = body.optString("permission")
        if (permission != NuvoraAuthCore.PERMISSION_VIEW &&
            permission != NuvoraAuthCore.PERMISSION_DOWNLOAD
        ) {
            throw NuvoraApiError(400, "A permissão deve ser view ou download", NuvoraApi.CODE_INVALID_REQUEST)
        }
        store.query("SELECT id FROM users WHERE id = ?", targetId).firstOrNull()
            ?: throw NuvoraApiError(404, "Usuário não encontrado", NuvoraApi.CODE_NOT_FOUND)
        store.exec(
            "INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)",
            "album_share:$id:$targetId", permission,
        )
        return Response.json(JSONObject().put("ok", true))
    }

    /** `DELETE /api/nuvora/albums/{id}/share` `{userId}`: revoga o acesso ao álbum. */
    private fun unshareAlbum(r: Request, user: NuvoraRow, id: String): Response {
        requireAlbumOwner(user, id)
        val targetId = r.json().optString("userId")
        store.exec("DELETE FROM meta WHERE key = ?", "album_share:$id:$targetId")
        return Response.json(JSONObject().put("ok", true))
    }

    // --- resolução de acesso e disco ---------------------------------------------------------

    /** A raiz Nuvora no HD, ou 507 quando o HD não está presente. */
    private fun hdRoot(): File = setup.hdRoot()
        ?: throw NuvoraApiError(507, "A unidade de armazenamento não está conectada", NuvoraApi.CODE_HD_MISSING)

    private fun userId(user: NuvoraRow) = user["id"] as String

    /** Linha de `files` por id, ou null. */
    private fun fileRow(id: String): NuvoraRow? =
        store.query("SELECT $FILE_COLUMNS FROM files WHERE id = ?", id).firstOrNull()

    /** Linha de `albums` por id, ou null. */
    private fun albumRow(id: String): NuvoraRow? =
        store.query("SELECT $ALBUM_COLUMNS FROM albums WHERE id = ?", id).firstOrNull()

    /**
     * A permissão efetiva de [user] sobre [file]: `"owner"`, `"view"`,
     * `"download"` ou null (sem acesso). Compartilhamento direto ou herdado de
     * uma pasta ancestral compartilhada. O admin sem compartilhamento explícito
     * não tem acesso ([NuvoraAuthCore.canAccess]).
     */
    private fun effectivePermission(file: NuvoraRow, user: NuvoraRow): String? {
        val uid = userId(user)
        val ownerId = file["owner_id"] as? String
        if (ownerId == uid) return PERMISSION_OWNER
        var current: NuvoraRow? = file
        while (current != null) {
            val id = current["id"] as? String ?: break
            val shared = store.query(
                "SELECT permission FROM shares WHERE file_id = ? AND shared_with = ?", id, uid,
            ).firstOrNull()?.get("permission") as? String
            if (shared != null) return shared
            val parentId = current["parent_id"] as? String ?: break
            current = fileRow(parentId)
        }
        return null
    }

    /**
     * O arquivo com permissão de leitura (404 sem acesso ou na lixeira). Para
     * download, `view` não basta: só dono ou `download` (403 — quem já tem
     * acesso de leitura sabe que o arquivo existe).
     */
    private fun requireReadable(user: NuvoraRow, id: String, download: Boolean): NuvoraRow {
        val file = fileRow(id) ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if ((file["trashed_at"] as? Long) != null) {
            throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        val permission = effectivePermission(file, user)
            ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (download && permission != PERMISSION_OWNER &&
            permission != NuvoraAuthCore.PERMISSION_DOWNLOAD
        ) {
            throw NuvoraApiError(403, "Este arquivo é compartilhado só para visualização", NuvoraApi.CODE_FORBIDDEN)
        }
        return file
    }

    /**
     * O arquivo quando [user] é o dono: 404 sem nenhum acesso, 403 quando há
     * acesso de leitura mas a ação é de escrita (só o dono altera).
     */
    private fun requireOwner(user: NuvoraRow, id: String): NuvoraRow {
        val file = fileRow(id) ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        val permission = effectivePermission(file, user)
            ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (permission != PERMISSION_OWNER) {
            throw NuvoraApiError(403, "Só o dono pode fazer isto", NuvoraApi.CODE_FORBIDDEN)
        }
        return file
    }

    /** O álbum com acesso de leitura (dono ou compartilhado), ou 404. */
    private fun requireAlbum(user: NuvoraRow, id: String): NuvoraRow {
        val album = albumRow(id) ?: throw NuvoraApiError(404, "Álbum não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (album["owner_id"] == userId(user)) return album
        val shared = store.query(
            "SELECT value FROM meta WHERE key = ?", "album_share:$id:${userId(user)}",
        ).firstOrNull()?.get("value") as? String
        if (shared == null) throw NuvoraApiError(404, "Álbum não encontrado", NuvoraApi.CODE_NOT_FOUND)
        return album
    }

    /** O álbum quando [user] é o dono (403 quando é compartilhado com ele). */
    private fun requireAlbumOwner(user: NuvoraRow, id: String): NuvoraRow {
        val album = albumRow(id) ?: throw NuvoraApiError(404, "Álbum não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (album["owner_id"] != userId(user)) {
            throw NuvoraApiError(403, "Só o dono do álbum pode fazer isto", NuvoraApi.CODE_FORBIDDEN)
        }
        return album
    }

    /** A pasta-pai de destino de mkdir/move: existe, é pasta, é do usuário e não está na lixeira. */
    private fun resolveParentFolder(parentId: String, uid: String): NuvoraRow {
        val parent = fileRow(parentId)
            ?: throw NuvoraApiError(404, "Pasta pai não encontrada", NuvoraApi.CODE_NOT_FOUND)
        if (parent["kind"] != "folder") {
            throw NuvoraApiError(400, "O pai não é uma pasta", NuvoraApi.CODE_INVALID_REQUEST)
        }
        if (parent["owner_id"] != uid) {
            throw NuvoraApiError(403, "A pasta pai não é sua", NuvoraApi.CODE_FORBIDDEN)
        }
        if ((parent["trashed_at"] as? Long) != null) {
            throw NuvoraApiError(409, "A pasta pai está na lixeira", NuvoraApi.CODE_CONFLICT)
        }
        return parent
    }

    /** Os ancestrais de [id] (da raiz até o pai direto), para o `canMove` do Core. */
    private fun ancestorsOf(id: String): List<String> {
        val ancestors = ArrayList<String>()
        var current = fileRow(id)
        while (current != null) {
            val parentId = current["parent_id"] as? String ?: break
            ancestors += parentId
            current = fileRow(parentId)
        }
        return ancestors
    }

    /**
     * Move/renomeia no disco e no banco (com os descendentes, quando é pasta):
     * o rename no disco vem primeiro e a transação do banco depois; se o banco
     * falhar, o rename é desfeito. O destino é resolvido a partir do
     * `storage_path` do novo pai (ou da raiz da conta).
     */
    private fun relocate(file: NuvoraRow, newParentId: String?, newName: String, root: File) {
        val oldPath = file["storage_path"] as String
        val uid = file["owner_id"] as String
        val newParentPath = if (newParentId == null) userRootPrefix(uid)
            else (fileRow(newParentId)?.get("storage_path") as? String
                ?: throw NuvoraApiError(404, "Pasta pai não encontrada", NuvoraApi.CODE_NOT_FOUND))
        val newPath = NuvoraFilesCore.resolveStoragePath(newParentPath, newName)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        if (newPath == oldPath) return
        val oldDisk = resolveInsideRoot(root, oldPath)
            ?: throw NuvoraApiError(404, "Arquivo não encontrado", NuvoraApi.CODE_NOT_FOUND)
        val newDisk = resolveInsideRoot(root, newPath)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        newDisk.parentFile?.mkdirs()
        if (!oldDisk.renameTo(newDisk)) {
            throw NuvoraApiError(500, "Não foi possível mover o arquivo", NuvoraApi.CODE_INTERNAL)
        }
        try {
            store.tx { s ->
                s.exec(
                    "UPDATE files SET parent_id = ?, name = ?, storage_path = ?, updated_at = ? " +
                        "WHERE id = ?",
                    newParentId, newName, newPath, System.currentTimeMillis(), file["id"],
                )
                if (file["kind"] == "folder") updateDescendantPaths(s, oldPath, newPath)
            }
        } catch (e: Exception) {
            runCatching { newDisk.renameTo(oldDisk) }
            throw e
        }
    }

    /** Reescreve o prefixo do `storage_path` dos descendentes de uma pasta movida. */
    private fun updateDescendantPaths(s: NuvoraStore, oldPrefix: String, newPrefix: String) {
        val pattern = "${NuvoraDbCore.escapeLike("$oldPrefix/")}%"
        val children = s.query(
            "SELECT id, storage_path FROM files WHERE storage_path LIKE ? ESCAPE '\\'", pattern,
        )
        for (child in children) {
            val childPath = child["storage_path"] as? String ?: continue
            // LIKE é case-insensitive para ASCII; o prefixo aqui é case-sensitive.
            if (!childPath.startsWith("$oldPrefix/")) continue
            val id = child["id"] as? String ?: continue
            s.exec(
                "UPDATE files SET storage_path = ? WHERE id = ?",
                newPrefix + childPath.removePrefix(oldPrefix), id,
            )
        }
    }

    /** Busca por nome entre os arquivos próprios e os compartilhados diretamente. */
    private fun searchFiles(uid: String, q: String, page: NuvoraDbCore.Page): List<NuvoraRow> =
        store.query(
            "SELECT $FILE_COLUMNS FROM files WHERE trashed_at IS NULL " +
                "AND (owner_id = ? OR id IN (SELECT file_id FROM shares WHERE shared_with = ?)) " +
                "AND name LIKE ? ESCAPE '\\' ORDER BY name ASC LIMIT ? OFFSET ?",
            uid, uid, NuvoraDbCore.likePattern(q), page.limit, page.offset,
        )

    /** Arquivos favoritados pelo usuário (a lista de ids vem de `meta`). */
    private fun favoriteFiles(uid: String, page: NuvoraDbCore.Page): List<NuvoraRow> {
        val ids = store.query(
            "SELECT key FROM meta WHERE key LIKE ?",
            "favorite:${NuvoraDbCore.escapeLike(uid)}:%",
        ).mapNotNull { (it["key"] as? String)?.substringAfterLast(':') }
        if (ids.isEmpty()) return emptyList()
        val args = ArrayList<Any?>().apply { addAll(ids); add(page.limit); add(page.offset) }
        return store.query(
            "SELECT $FILE_COLUMNS FROM files WHERE id IN (${ids.joinToString(",") { "?" }}) " +
                "AND trashed_at IS NULL ORDER BY name ASC LIMIT ? OFFSET ?",
            *args.toTypedArray(),
        )
    }

    /** Os ids dos álbuns compartilhados com [uid] (chaves `album_share:*:<uid>` em `meta`). */
    private fun sharedAlbumIds(uid: String): List<String> =
        store.query(
            "SELECT key FROM meta WHERE key LIKE ?",
            "album_share:%:${NuvoraDbCore.escapeLike(uid)}",
        ).mapNotNull { (it["key"] as? String)?.split(":")?.getOrNull(1) }

    /** Apaga uma árvore do disco sem seguir symlinks (mesmo padrão do `FileBrowser`). */
    private fun deleteTree(f: File) {
        if (Files.isSymbolicLink(f.toPath())) {
            runCatching { f.delete() }
            return
        }
        if (f.isDirectory) f.listFiles()?.forEach(::deleteTree)
        runCatching { f.delete() }
    }

    /**
     * Envia [f] com ranges (206/416), no mesmo padrão do `FileBrowser.download()`.
     * O `Range` malformado é ignorado (resposta 200 completa) em vez de 500.
     */
    private fun rangeResponse(r: Request, f: File, name: String, mime: String?): Response {
        val size = f.length()
        val inline = r.query["inline"] == "1"
        val type = mime ?: mimeTypeFor(name)
        val playable = type.startsWith("video/") || type.startsWith("audio/")
        val headers = mutableMapOf(
            "Content-Disposition" to (if (inline) "inline" else "attachment") +
                "; filename*=UTF-8''" + encode(name),
            "Accept-Ranges" to "bytes",
            "Content-Security-Policy" to (if (playable) "" else "sandbox; ") +
                "default-src 'none'; img-src 'self'; media-src 'self'; style-src 'unsafe-inline'",
        )
        var start = 0L
        var end = size - 1
        var status = 200
        r.headers["range"]?.let { range ->
            val m = RANGE.matchEntire(range.trim()) ?: return@let
            val (a, b) = m.destructured
            when {
                a.isEmpty() && b.isNotEmpty() -> start = maxOf(0, size - (b.toLongOrNull() ?: return@let))
                a.isNotEmpty() -> {
                    start = a.toLongOrNull() ?: return@let
                    if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: return@let)
                }
                else -> return@let
            }
            if (start > end || start >= size) {
                return Response(416, ByteArray(0), headers = mapOf("Content-Range" to "bytes */$size"))
            }
            status = 206
            headers["Content-Range"] = "bytes $start-$end/$size"
        }
        val count = if (size == 0L) 0 else end - start + 1
        return Response(status, ByteArray(0), type, headers, stream = { out ->
            RandomAccessFile(f, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(1 shl 16)
                var left = count
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }, length = count)
    }

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Um arquivo/pasta como JSON (nunca expõe `storage_path` nem `owner_id`). */
    private fun fileJson(row: NuvoraRow, user: NuvoraRow): JSONObject {
        val id = row["id"] as String
        val uid = userId(user)
        val isOwner = row["owner_id"] == uid
        val sharedByMe = (store.scalarLong(
            "SELECT COUNT(*) FROM shares WHERE file_id = ?", id,
        ) ?: 0) > 0
        val favorite = store.query(
            "SELECT value FROM meta WHERE key = ?", "favorite:$uid:$id",
        ).isNotEmpty()
        return JSONObject()
            .put("id", id)
            .put("name", row["name"])
            .put("kind", row["kind"])
            .put("sizeBytes", row["size_bytes"])
            .put("mime", row["mime"] ?: JSONObject.NULL)
            .put("sha256", row["sha256"] ?: JSONObject.NULL)
            .put("modified", row["updated_at"])
            .put("createdAt", row["created_at"])
            .put("trashedAt", row["trashed_at"] ?: JSONObject.NULL)
            .put("shared", !isOwner || sharedByMe)
            .put("favorite", favorite)
    }

    /** Um álbum como JSON (sem os arquivos; ver [getAlbum]). */
    private fun albumJson(row: NuvoraRow, user: NuvoraRow): JSONObject =
        JSONObject()
            .put("id", row["id"])
            .put("name", row["name"])
            .put("ownerId", row["owner_id"])
            .put("coverFileId", row["cover_file_id"] ?: JSONObject.NULL)
            .put("shared", row["owner_id"] != userId(user))
            .put("createdAt", row["created_at"])
            .put("updatedAt", row["updated_at"])

    companion object {
        /** Permissão efetiva do dono (não é um valor da tabela `shares`). */
        private const val PERMISSION_OWNER = "owner"

        /** Colunas de `files` devolvidas aos handlers (sem `storage_path`). */
        private const val FILE_COLUMNS =
            "id, owner_id, parent_id, name, kind, sha256, size_bytes, mime, " +
                "storage_path, trashed_at, created_at, updated_at"

        /** Colunas de `albums`. */
        private const val ALBUM_COLUMNS =
            "id, owner_id, name, cover_file_id, created_at, updated_at"

        private val RANGE = Regex("""bytes=(\d*)-(\d*)""")
    }
}

package dev.homedroid

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Upload resumível do Nuvora, estilo TUS sem biblioteca (módulo M3 da Fase 2,
 * desenho §2e): `POST /upload/create` → `PATCH` com `Upload-Offset` → `POST
 * /upload/{id}/complete`, com `HEAD` para retomada e `DELETE` para abortar.
 *
 * Regras vindas do desenho:
 * - O servidor é a única fonte de verdade do offset: divergência devolve 409
 *   `OFFSET_MISMATCH` com o offset correto no header `Upload-Offset`, e o
 *   cliente TUS retoma sozinho a partir daí.
 * - O temporário vive no mesmo volume/filesystem do destino final
 *   (`<raiz Nuvora>/.uploads/<uploadId>.part`) — nunca em `cacheDir` — e o
 *   `complete` faz um `renameTo()` atômico (mesmo truque do `FileBrowser.upload()`).
 * - A quota é verificada no `create` (o `used_bytes` só é debitado no
 *   `complete`, mas as sessões ativas contam como reservadas); o espaço livre
 *   é verificado com `File.usableSpace` (507 quando falta espaço, como no
 *   `FileBrowser.upload()`). O limite por arquivo do filesystem (FAT32: 4 GiB - 1)
 *   vem do `mountinfo`, lido aqui sem teste de escrita.
 * - O SHA-256 é calculado **durante** a escrita dos chunks (o digest é
 *   atualizado a cada `write`, sem reler o arquivo). O digest vive em memória
 *   ([digests], um por upload); se o processo reiniciar no meio do upload, o
 *   `complete` recalcula lendo o `.part` uma vez — o resultado é o mesmo, só
 *   mais lento. O `complete` compara com o `sha256_expected` (quando informado):
 *   divergência é 422, apaga o `.part` e aborta a sessão.
 * - Um PATCH por upload por vez: a escrita e a atualização do offset são
 *   serializadas no digest da sessão. O offset no banco só avança após o
 *   `write` retornar sem erro; um chunk cortado no meio deixa o `.part` com
 *   bytes parciais, que a retomada sobrescreve a partir do mesmo offset — e o
 *   digest é descartado nesse caso, para o `complete` recalcular do disco.
 * - HD ausente: `create` e `PATCH` falham com 507 e a sessão fica para
 *   retomada quando o HD voltar. Nunca há fallback para a memória interna.
 * - Dedup é aviso, não compartilhamento de bytes (desenho §2f): o `complete`
 *   devolve `duplicateOf` quando já existe arquivo ativo do mesmo usuário com
 *   o mesmo hash e tamanho; o arquivo novo é criado do mesmo jeito e o cliente
 *   decide se mantém os dois ou apaga o novo.
 */
class NuvoraUpload(
    private val store: NuvoraStore,
    private val auth: NuvoraAuth,
    private val setup: NuvoraSetup,
) {
    /**
     * Digests SHA-256 em andamento, um por upload. Só vivem em memória:
     * [dropDigestsForFinished] esquece os de uploads encerrados (a manutenção
     * chama depois de expirar/abortar). Um digest esquecido não quebra nada —
     * o `complete` recalcula do `.part`.
     */
    private val digests = java.util.concurrent.ConcurrentHashMap<String, MessageDigest>()

    /** Despacha as rotas /api/nuvora/upload/...` (o `seg` já vem sem o `upload`). */
    fun handle(r: Request, user: NuvoraRow, seg: List<String>): Response {
        return when {
            r.method == "POST" && seg == listOf("create") -> create(r, user)
            r.method == "PATCH" && seg.size == 1 -> patch(r, user, seg[0])
            r.method == "HEAD" && seg.size == 1 -> head(user, seg[0])
            r.method == "POST" && seg.size == 2 && seg[1] == "complete" -> complete(user, seg[0])
            r.method == "DELETE" && seg.size == 1 -> abort(user, seg[0])
            else -> throw NuvoraApiError(404, "endpoint não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
    }

    /** Esquece os digests de uploads que já terminaram (chamado pela manutenção). */
    fun dropDigestsForFinished() {
        val finished = store.query(
            "SELECT id FROM uploads WHERE status IN ('complete', 'aborted', 'expired')",
        ).mapNotNull { it["id"] as? String }
        for (id in finished) digests.remove(id)
    }

    /**
     * `POST /api/nuvora/upload/create` `{filename, parentId?, totalBytes, sha256?}`
     * → `{uploadId, offset: 0}`. Valida quota, espaço livre e limite do
     * filesystem antes de criar o `.part` vazio no HD.
     */
    private fun create(r: Request, user: NuvoraRow): Response {
        val body = r.json()
        val filename = body.optString("filename")
        val parentId = body.optString("parentId").takeIf { it.isNotEmpty() }
        val totalBytes = body.optLong("totalBytes")
        val sha256 = body.optString("sha256").takeIf { it.isNotEmpty() }
        NuvoraDbCore.validateName(filename)?.let {
            throw NuvoraApiError(400, it, NuvoraApi.CODE_INVALID_REQUEST)
        }
        if (sha256 != null && !SHA256_HEX.matches(sha256.lowercase())) {
            throw NuvoraApiError(400, "sha256 inválido", NuvoraApi.CODE_INVALID_REQUEST)
        }
        val uid = user["id"] as String
        val parent = parentId?.let { id ->
            store.query("SELECT $UPLOAD_PARENT_COLUMNS FROM files WHERE id = ?", id).firstOrNull()
                ?: throw NuvoraApiError(404, "Pasta pai não encontrada", NuvoraApi.CODE_NOT_FOUND)
        }
        if (parent != null) {
            if (parent["kind"] != "folder") {
                throw NuvoraApiError(400, "O pai não é uma pasta", NuvoraApi.CODE_INVALID_REQUEST)
            }
            if (parent["owner_id"] != uid) {
                throw NuvoraApiError(403, "A pasta pai não é sua", NuvoraApi.CODE_FORBIDDEN)
            }
            if ((parent["trashed_at"] as? Long) != null) {
                throw NuvoraApiError(409, "A pasta pai está na lixeira", NuvoraApi.CODE_CONFLICT)
            }
        }
        val root = setup.hdRoot()
            ?: throw NuvoraApiError(507, "A unidade de armazenamento não está conectada", NuvoraApi.CODE_HD_MISSING)
        val activeUser = store.scalarLong(
            "SELECT COUNT(*) FROM uploads WHERE owner_id = ? AND status = 'active'", uid,
        ) ?: 0
        val activeTotal = store.scalarLong(
            "SELECT COUNT(*) FROM uploads WHERE status = 'active'",
        ) ?: 0
        if (!NuvoraUploadCore.canStartUpload(activeUser.toInt(), activeTotal.toInt())) {
            throw NuvoraApiError(409, "Uploads ativos demais", NuvoraApi.CODE_TOO_MANY_UPLOADS)
        }
        val quotaBytes = (user["quota_bytes"] as? Long) ?: 0L
        val usedBytes = (user["used_bytes"] as? Long) ?: 0L
        val reserved = NuvoraDbCore.sumReserved(
            store.query(
                "SELECT total_bytes FROM uploads WHERE owner_id = ? AND status = 'active'", uid,
            ).mapNotNull { it["total_bytes"] as? Long },
        )
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes, quotaBytes, usedBytes, reserved,
            root.usableSpace, NuvoraUploadCore.maxFileBytesFor(filesystemOf(root)),
        )
        errors.firstOrNull()?.let { throw createError(it) }
        if (duplicateFileNameExists(store, uid, parentId, filename)) {
            throw NuvoraApiError(409, "Já existe um item com este nome", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        val uploadId = auth.newId()
        val uploadsDir = File(root, NuvoraUploadCore.UPLOADS_DIR).apply { mkdirs() }
        val tempFile = File(uploadsDir, NuvoraUploadCore.tempFileName(uploadId))
        if (!runCatching { tempFile.createNewFile() }.getOrDefault(false)) {
            throw NuvoraApiError(500, "Não foi possível iniciar o upload", NuvoraApi.CODE_INTERNAL)
        }
        val now = System.currentTimeMillis()
        try {
            store.exec(
                "INSERT INTO uploads(id, owner_id, filename, parent_id, total_bytes, offset, " +
                    "sha256_expected, temp_path, status, created_at, updated_at, expires_at) " +
                    "VALUES(?, ?, ?, ?, ?, 0, ?, ?, 'active', ?, ?, ?)",
                uploadId, uid, filename, parentId, totalBytes, sha256, tempFile.path,
                now, now, now + NuvoraUploadCore.SESSION_TTL_MS,
            )
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            throw e
        }
        digests[uploadId] = MessageDigest.getInstance("SHA-256")
        return Response.json(
            JSONObject().put("uploadId", uploadId).put("offset", 0).put("totalBytes", totalBytes),
            201,
            mapOf(
                "Upload-Offset" to "0",
                "Upload-Length" to totalBytes.toString(),
                "Tus-Resumable" to "1.0.0",
            ),
        )
    }

    /**
     * `PATCH /api/nuvora/upload/{id}`: chunk binário (`Content-Length`,
     * header `Upload-Offset`). Responde 204 com o novo `Upload-Offset`.
     * `Content-Length` é obrigatório: o `Http.read()` rejeita
     * `Transfer-Encoding: chunked`, então o cliente TUS manda o tamanho.
     */
    private fun patch(r: Request, user: NuvoraRow, uploadId: String): Response {
        val row = loadUpload(uploadId, user)
        val status = row["status"] as? String
        if (status != "active") {
            val code = if (status == "expired") NuvoraApi.CODE_UPLOAD_EXPIRED
                else NuvoraApi.CODE_UPLOAD_NOT_ACTIVE
            throw NuvoraApiError(409, "O upload não está ativo", code)
        }
        val totalBytes = (row["total_bytes"] as? Long) ?: 0L
        val serverOffset = (row["offset"] as? Long) ?: 0L
        val offsetHeader = r.headers["upload-offset"]?.toLongOrNull()
            ?: throw NuvoraApiError(400, "Falta o cabeçalho Upload-Offset", NuvoraApi.CODE_INVALID_OFFSET)
        val chunkLength = r.length
        NuvoraUploadCore.validateChunk(offsetHeader, serverOffset, chunkLength, totalBytes)?.let { code ->
            when (code) {
                NuvoraUploadCore.ERR_OFFSET_MISMATCH -> throw NuvoraApiError(
                    409, "O deslocamento não confere", NuvoraApi.CODE_OFFSET_MISMATCH,
                    mapOf("Upload-Offset" to serverOffset.toString(), "Tus-Resumable" to "1.0.0"),
                )
                NuvoraUploadCore.ERR_CHUNK_BEYOND_TOTAL -> throw NuvoraApiError(
                    413, "O bloco passa do tamanho total", NuvoraApi.CODE_CHUNK_BEYOND_TOTAL,
                )
                NuvoraUploadCore.ERR_INVALID_CHUNK_LENGTH -> throw NuvoraApiError(
                    400, "Tamanho de bloco inválido", NuvoraApi.CODE_INVALID_CHUNK_LENGTH,
                )
                else -> throw NuvoraApiError(
                    400, "Bloco inválido", NuvoraApi.CODE_INVALID_OFFSET,
                )
            }
        }
        val root = setup.hdRoot()
            ?: throw NuvoraApiError(507, "A unidade de armazenamento não está conectada", NuvoraApi.CODE_HD_MISSING)
        val tempFile = File(row["temp_path"] as String)
        if (!isInsideRoot(root, tempFile)) {
            throw NuvoraApiError(409, "Faltam os dados do upload", NuvoraApi.CODE_UPLOAD_CORRUPT)
        }
        if (serverOffset == 0L) {
            tempFile.parentFile?.mkdirs()
            if (!tempFile.exists() && !runCatching { tempFile.createNewFile() }.getOrDefault(false)) {
                throw NuvoraApiError(500, "Não foi possível escrever o upload", NuvoraApi.CODE_INTERNAL)
            }
        } else if (!tempFile.isFile) {
            throw NuvoraApiError(409, "Faltam os dados do upload", NuvoraApi.CODE_UPLOAD_CORRUPT)
        }
        val digest = digests.getOrPut(uploadId) { MessageDigest.getInstance("SHA-256") }
        val newOffset = serverOffset + chunkLength
        synchronized(digest) {
            val complete = try {
                RandomAccessFile(tempFile, "rw").use { raf ->
                    raf.seek(serverOffset)
                    r.bodyTo(DigestOutput(raf, digest))
                }
            } catch (e: java.io.IOException) {
                digests.remove(uploadId)
                if (setup.hdRoot() == null) {
                    throw NuvoraApiError(507, "A unidade de armazenamento não está conectada", NuvoraApi.CODE_HD_MISSING)
                }
                throw NuvoraApiError(400, "O upload foi cortado", NuvoraApi.CODE_INVALID_REQUEST)
            }
            if (!complete) {
                // Chunk parcial: o digest já contou bytes que a retomada vai
                // sobrescrever — descartar e recalcular no `complete`.
                digests.remove(uploadId)
                throw NuvoraApiError(400, "O upload foi cortado", NuvoraApi.CODE_INVALID_REQUEST)
            }
            val updated = store.exec(
                "UPDATE uploads SET offset = ?, updated_at = ? WHERE id = ? AND status = 'active'",
                newOffset, System.currentTimeMillis(), uploadId,
            )
            if (updated == 0) {
                throw NuvoraApiError(409, "O upload não está ativo", NuvoraApi.CODE_UPLOAD_NOT_ACTIVE)
            }
        }
        return Response(
            204, ByteArray(0), "application/json",
            mapOf("Upload-Offset" to newOffset.toString(), "Tus-Resumable" to "1.0.0"),
        )
    }

    /**
     * `HEAD /api/nuvora/upload/{id}`: retomada — devolve `Upload-Offset` e
     * `Upload-Length` sem corpo. Upload encerrado (completo, abortado ou
     * expirado) é 404: o cliente começa outro do zero.
     */
    private fun head(user: NuvoraRow, uploadId: String): Response {
        val row = loadUpload(uploadId, user)
        if ((row["status"] as? String) != "active") {
            throw NuvoraApiError(404, "O upload não está ativo", NuvoraApi.CODE_UPLOAD_NOT_ACTIVE)
        }
        return Response(
            200, ByteArray(0), "application/json",
            mapOf(
                "Upload-Offset" to ((row["offset"] as? Long) ?: 0L).toString(),
                "Upload-Length" to ((row["total_bytes"] as? Long) ?: 0L).toString(),
                "Tus-Resumable" to "1.0.0",
            ),
        )
    }

    /**
     * `POST /api/nuvora/upload/{id}/complete`: verifica SHA-256 (quando
     * informado) e tamanho, publica o arquivo com `renameTo` atômico, debita a
     * quota e insere a linha em `files` — tudo na mesma transação. Devolve
     * `{fileId}` e, quando houver duplicata, `duplicateOf` (aviso).
     */
    private fun complete(user: NuvoraRow, uploadId: String): Response {
        val row = loadUpload(uploadId, user)
        if ((row["status"] as? String) != "active") {
            throw NuvoraApiError(409, "O upload não está ativo", NuvoraApi.CODE_UPLOAD_NOT_ACTIVE)
        }
        val totalBytes = (row["total_bytes"] as? Long) ?: 0L
        val offset = (row["offset"] as? Long) ?: 0L
        if (offset != totalBytes) {
            throw NuvoraApiError(409, "O upload está incompleto", NuvoraApi.CODE_UPLOAD_INCOMPLETE)
        }
        val root = setup.hdRoot()
            ?: throw NuvoraApiError(507, "A unidade de armazenamento não está conectada", NuvoraApi.CODE_HD_MISSING)
        val tempFile = File(row["temp_path"] as String)
        if (!isInsideRoot(root, tempFile) || !tempFile.isFile || tempFile.length() != totalBytes) {
            throw NuvoraApiError(409, "Faltam os dados do upload", NuvoraApi.CODE_UPLOAD_CORRUPT)
        }
        val sha256 = currentSha256(uploadId, tempFile)
        val expected = row["sha256_expected"] as? String
        if (expected != null && !MessageDigest.isEqual(
                sha256.lowercase().toByteArray(), expected.lowercase().toByteArray(),
            )
        ) {
            runCatching { tempFile.delete() }
            store.exec(
                "UPDATE uploads SET status = 'aborted', updated_at = ? WHERE id = ?",
                System.currentTimeMillis(), uploadId,
            )
            digests.remove(uploadId)
            throw NuvoraApiError(422, "O checksum não confere", NuvoraApi.CODE_CHECKSUM_MISMATCH)
        }
        val uid = user["id"] as String
        val filename = row["filename"] as String
        val parentId = row["parent_id"] as? String
        val parent = parentId?.let { id ->
            store.query("SELECT $UPLOAD_PARENT_COLUMNS FROM files WHERE id = ?", id).firstOrNull()
                ?: throw NuvoraApiError(404, "Pasta pai não encontrada", NuvoraApi.CODE_NOT_FOUND)
        }
        if (parent != null) {
            if (parent["kind"] != "folder" || parent["owner_id"] != uid ||
                (parent["trashed_at"] as? Long) != null
            ) {
                throw NuvoraApiError(409, "A pasta pai não está disponível", NuvoraApi.CODE_CONFLICT)
            }
        }
        if (duplicateFileNameExists(store, uid, parentId, filename)) {
            throw NuvoraApiError(409, "Já existe um item com este nome", NuvoraApi.CODE_ALREADY_EXISTS)
        }
        val parentPath = (parent?.get("storage_path") as? String) ?: userRootPrefix(uid)
        val storagePath = NuvoraFilesCore.resolveStoragePath(parentPath, filename)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        val dest = resolveInsideRoot(root, storagePath)
            ?: throw NuvoraApiError(400, "Nome inválido", NuvoraApi.CODE_INVALID_REQUEST)
        dest.parentFile?.mkdirs()
        if (!tempFile.renameTo(dest)) {
            throw NuvoraApiError(500, "Não foi possível salvar o arquivo", NuvoraApi.CODE_INTERNAL)
        }
        val duplicateOf = store.query(
            "SELECT id FROM files WHERE owner_id = ? AND sha256 = ? AND size_bytes = ? " +
                "AND kind = 'file' AND trashed_at IS NULL LIMIT 1",
            uid, sha256, totalBytes,
        ).firstOrNull()?.get("id") as? String
        val fileId = auth.newId()
        val now = System.currentTimeMillis()
        try {
            store.tx { s ->
                s.exec(
                    "INSERT INTO files(id, owner_id, parent_id, name, kind, sha256, size_bytes, " +
                        "mime, storage_path, trashed_at, created_at, updated_at) " +
                        "VALUES(?, ?, ?, ?, 'file', ?, ?, ?, ?, NULL, ?, ?)",
                    fileId, uid, parentId, filename, sha256, totalBytes, mimeTypeFor(filename),
                    storagePath, now, now,
                )
                s.exec("UPDATE users SET used_bytes = used_bytes + ? WHERE id = ?", totalBytes, uid)
                s.exec(
                    "UPDATE uploads SET status = 'complete', updated_at = ? WHERE id = ?",
                    now, uploadId,
                )
            }
        } catch (e: Exception) {
            runCatching { dest.renameTo(tempFile) }
            throw e
        }
        digests.remove(uploadId)
        val json = JSONObject().put("ok", true).put("fileId", fileId)
        if (duplicateOf != null) json.put("duplicateOf", duplicateOf)
        return Response.json(json, 201)
    }

    /**
     * `DELETE /api/nuvora/upload/{id}`: aborta e apaga o `.part`. Idempotente
     * para sessões já abortadas/expiradas; upload já completo não aborta.
     */
    private fun abort(user: NuvoraRow, uploadId: String): Response {
        val row = loadUpload(uploadId, user)
        if ((row["status"] as? String) == "complete") {
            throw NuvoraApiError(409, "O upload já está completo", NuvoraApi.CODE_UPLOAD_NOT_ACTIVE)
        }
        runCatching { File(row["temp_path"] as String).delete() }
        store.exec(
            "UPDATE uploads SET status = 'aborted', updated_at = ? WHERE id = ?",
            System.currentTimeMillis(), uploadId,
        )
        digests.remove(uploadId)
        return Response.json(JSONObject().put("ok", true))
    }

    // --- apoio -----------------------------------------------------------------------------

    /** A sessão de upload do usuário (404 quando não existe ou é de outro usuário). */
    private fun loadUpload(uploadId: String, user: NuvoraRow): NuvoraRow {
        val row = store.query("SELECT $UPLOAD_COLUMNS FROM uploads WHERE id = ?", uploadId).firstOrNull()
            ?: throw NuvoraApiError(404, "Upload não encontrado", NuvoraApi.CODE_NOT_FOUND)
        if (row["owner_id"] != user["id"]) {
            throw NuvoraApiError(404, "Upload não encontrado", NuvoraApi.CODE_NOT_FOUND)
        }
        return row
    }

    /** SHA-256 do `.part`: o digest acumulado, ou recalculado do disco. */
    private fun currentSha256(uploadId: String, tempFile: File): String {
        val digest = digests[uploadId]
        if (digest != null) {
            return synchronized(digest) {
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }
        val fresh = MessageDigest.getInstance("SHA-256")
        FileInputStream(tempFile).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                fresh.update(buf, 0, n)
            }
        }
        return fresh.digest().joinToString("") { "%02x".format(it) }
    }

    /** O erro de validação do `create`, com o status do desenho §5. */
    private fun createError(code: String): NuvoraApiError = when (code) {
        NuvoraUploadCore.ERR_INVALID_TOTAL ->
            NuvoraApiError(400, "Tamanho total inválido", NuvoraApi.CODE_INVALID_TOTAL)
        NuvoraUploadCore.ERR_FILE_TOO_LARGE ->
            NuvoraApiError(413, "O arquivo é grande demais para esta unidade", NuvoraApi.CODE_FILE_TOO_LARGE)
        NuvoraUploadCore.ERR_QUOTA_EXCEEDED ->
            NuvoraApiError(413, "Cota excedida", NuvoraApi.CODE_QUOTA_EXCEEDED)
        NuvoraUploadCore.ERR_NOT_ENOUGH_SPACE ->
            NuvoraApiError(507, "Espaço insuficiente na unidade", NuvoraApi.CODE_NOT_ENOUGH_SPACE)
        else -> NuvoraApiError(400, "Upload inválido", NuvoraApi.CODE_INVALID_REQUEST)
    }

    /**
     * O filesystem do volume que contém [file] (`vfat`, `exfat`, `ntfs`, …),
     * lido de `/proc/self/mountinfo` (só leitura, sem teste de escrita — o
     * mesmo parsing do `NuvoraSetup.filesystemByMountPoint`). Null quando não
     * dá para descobrir; nesse caso não há limite por arquivo.
     */
    private fun filesystemOf(file: File): String? {
        val path = runCatching { file.canonicalFile.path }.getOrDefault(file.absolutePath)
        var best: Pair<String, String>? = null
        runCatching {
            File("/proc/self/mountinfo").useLines { lines ->
                for (line in lines) {
                    val fields = line.split(' ')
                    val separator = fields.indexOf("-")
                    if (separator < 0 || separator + 1 >= fields.size) continue
                    val mountPoint = fields.getOrNull(4) ?: continue
                    val fsType = fields[separator + 1]
                    if ((path == mountPoint || path.startsWith(mountPoint + "/")) &&
                        (best == null || mountPoint.length > best!!.first.length)
                    ) {
                        best = mountPoint to fsType
                    }
                }
            }
        }
        return best?.second
    }

    companion object {
        private val SHA256_HEX = Regex("[0-9a-f]{64}")

        /** Colunas de `uploads` lidas pelos handlers. */
        private const val UPLOAD_COLUMNS =
            "id, owner_id, filename, parent_id, total_bytes, offset, sha256_expected, " +
                "temp_path, status, created_at, updated_at, expires_at"

        /** Colunas da pasta-pai checadas no `create`/`complete`. */
        private const val UPLOAD_PARENT_COLUMNS =
            "id, owner_id, kind, storage_path, trashed_at"
    }
}

/**
 * Um `OutputStream` que escreve na posição atual do [RandomAccessFile] e
 * alimenta o [MessageDigest] com os mesmos bytes — o SHA-256 é calculado
 * durante a escrita, sem reler o arquivo.
 */
private class DigestOutput(
    private val raf: RandomAccessFile,
    private val digest: MessageDigest,
) : java.io.OutputStream() {
    override fun write(b: Int) {
        raf.write(b)
        digest.update(b.toByte())
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        raf.write(b, off, len)
        digest.update(b, off, len)
    }
}

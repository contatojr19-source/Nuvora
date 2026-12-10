package dev.nuvora.mobile

import java.io.File
import java.io.RandomAccessFile

/**
 * Upload de um arquivo local por TUS, em chunks de 1 MB ([TusUploadCore]).
 * O progresso é reportado como bytes já confirmados pelo servidor. Uma
 * divergência de offset (409 com o offset correto) retoma do offset do
 * servidor em vez de falhar. Quem chama decide o `parentId` (null = raiz).
 */
object TusUploader {

    /**
     * Cria a sessão de upload e envia o arquivo inteiro. Devolve o resultado
     * do `complete` (com o `fileId` e o `duplicateOf` quando houver dedup).
     */
    fun upload(
        client: NuvoraClient,
        file: File,
        parentId: String?,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): CompleteUploadResult {
        val session = client.createUpload(file.name, parentId, file.length())
        uploadChunks(client, session.uploadId, file, session.offset, onProgress)
        return client.completeUpload(session.uploadId)
    }

    /**
     * Retoma um upload existente (`uploadId` de uma execução anterior):
     * pergunta o offset ao servidor com `HEAD` e continua daí.
     */
    fun resume(
        client: NuvoraClient,
        uploadId: String,
        file: File,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): CompleteUploadResult {
        val session = client.headUpload(uploadId)
        uploadChunks(client, uploadId, file, session.offset, onProgress)
        return client.completeUpload(uploadId)
    }

    private fun uploadChunks(
        client: NuvoraClient,
        uploadId: String,
        file: File,
        startOffset: Long,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)?,
    ) {
        val total = file.length()
        var offset = startOffset
        RandomAccessFile(file, "r").use { raf ->
            while (offset < total) {
                val length = TusUploadCore.nextChunkLength(total, offset).toInt()
                val chunk = ByteArray(length)
                raf.seek(offset)
                raf.readFully(chunk)
                offset = try {
                    client.uploadChunk(uploadId, offset, chunk)
                } catch (error: NuvoraApiException) {
                    // 409: o servidor diz o offset certo; retoma daí.
                    val serverOffset = error.serverOffset
                    if (error.status == 409 && serverOffset != null) serverOffset else throw error
                }
                onProgress?.invoke(offset, total)
            }
        }
    }
}

package dev.nuvora.mobile

/**
 * Lógica pura do upload resumível (TUS) do lado do cliente: planejamento de
 * chunks e validação do offset do servidor. Zero imports Android.
 *
 * O servidor é a única fonte de verdade do offset: cada `PATCH` pode devolver
 * 409 com o offset correto no header `Upload-Offset`, e o cliente retoma
 * daí (ver [NuvoraApiException.serverOffset]).
 */
object TusUploadCore {

    /** Tamanho de cada chunk de upload: 1 MB. */
    const val CHUNK_SIZE: Long = 1024L * 1024L

    /** Um chunk: o offset onde começa e o tamanho em bytes. */
    data class Chunk(val offset: Long, val length: Long)

    /**
     * Divide `totalBytes` em chunks de [CHUNK_SIZE] (o último pode ser menor).
     * `totalBytes` 0 ou negativo não tem chunks.
     */
    fun planChunks(totalBytes: Long): List<Chunk> {
        if (totalBytes <= 0L) return emptyList()
        val out = ArrayList<Chunk>()
        var offset = 0L
        while (offset < totalBytes) {
            val length = minOf(CHUNK_SIZE, totalBytes - offset)
            out.add(Chunk(offset, length))
            offset += length
        }
        return out
    }

    /**
     * Tamanho do próximo chunk a partir de `offset` (o resto do arquivo, até
     * [CHUNK_SIZE]). 0 quando o upload já está completo.
     */
    fun nextChunkLength(totalBytes: Long, offset: Long): Long {
        if (offset >= totalBytes) return 0L
        return minOf(CHUNK_SIZE, totalBytes - offset)
    }

    /**
     * Valida o offset do servidor contra o esperado pelo cliente: null quando
     * batem; o offset do servidor (o correto, para retomar) quando divergem.
     */
    fun validateOffset(serverOffset: Long, expectedOffset: Long): Long? =
        if (serverOffset == expectedOffset) null else serverOffset

    /** Offset após enviar um chunk de `chunkLength` a partir de `offset`. */
    fun offsetAfterChunk(offset: Long, chunkLength: Long): Long = offset + chunkLength

    /** Verdadeiro quando o upload está completo (`offset >= totalBytes`). */
    fun isComplete(totalBytes: Long, offset: Long): Boolean = offset >= totalBytes
}

package dev.homedroid

/**
 * Lógica pura de arquivos do Nuvora: nomes, resolução de caminhos dentro da raiz,
 * lixeira, move/rename, dedup e tipos de mídia para álbuns e thumbnails.
 *
 * Zero imports Android e zero acesso a disco: [resolveStoragePath] só manipula
 * strings, no mesmo espírito de `DbFiles.resolve()` (que resolve com `File` canônico)
 * e de `FileBrowser.resolve()` (que valida traversal dentro de um `FileRoot`). A
 * camada Android/Store faz a checagem final no disco (inclusive symlinks) antes de
 * abrir qualquer arquivo — este Core é a primeira barreira, não a única.
 *
 * Regras vindas do desenho da Fase 2 (§2d e §2f):
 * - Nomes sem `/`, NUL, `.`/`..`, com no máximo 255 caracteres.
 * - A lixeira é um soft-delete (`files.trashed_at`); o arquivo continua no HD no
 *   mesmo lugar e continua contando na quota até a exclusão definitiva. Restaurar
 *   nunca é bloqueado: se o pai não existe mais, volta para a raiz da conta.
 * - Dedup é por SHA-256 dentro da mesma conta e é só um aviso: nunca revelar a
 *   existência de arquivo de outro usuário.
 * - Álbum é uma coleção de referências, não uma pasta; só fotos geram thumbnail
 *   na Fase 2.
 */
object NuvoraFilesCore {
    /** Maior nome de arquivo/pasta, em caracteres (limite do ext4/FAT). */
    const val MAX_NAME_LENGTH = 255

    /** Retenção padrão da lixeira, em dias, até a exclusão definitiva. */
    const val TRASH_RETENTION_DAYS = 30

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** MIMEs de foto (fotos de câmera/telefone); SVG não entra — não é foto. */
    private val PHOTO_MIMES = setOf(
        "image/jpeg", "image/png", "image/webp",
        "image/heic", "image/heif", "image/avif", "image/gif",
    )

    /**
     * Se [name] vale como nome de arquivo ou pasta: não vazio, até 255 caracteres,
     * sem `/`, sem NUL, sem caracteres de controle e diferente de `.` e `..`.
     */
    fun validateName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.length > MAX_NAME_LENGTH) return false
        if (name == "." || name == "..") return false
        if ('/' in name || '\u0000' in name) return false
        if (name.any { it.code < 0x20 || it.code == 0x7f }) return false
        return true
    }

    /**
     * Junta [rootRelative] com [parts] num caminho relativo dentro da raiz Nuvora,
     * com `/` como separador. Segmentos `.` e vazios são ignorados; `..` só volta
     * dentro do que já foi acrescentado — nunca escapa de [rootRelative]. Devolve
     * null quando o resultado sairia da raiz: `..` a mais, caminho absoluto
     * (começando com `/`) ou NUL em qualquer parte.
     *
     * Sem acesso a disco: symlinks no caminho real são resolvidos pela camada
     * Android antes de abrir o arquivo.
     */
    fun resolveStoragePath(rootRelative: String, vararg parts: String): String? {
        if (rootRelative.isBlank() || '\u0000' in rootRelative) return null
        val base = ArrayList<String>()
        for (seg in rootRelative.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> return null
                seg == ".." -> return null
                else -> base += seg
            }
        }
        val out = base.toMutableList()
        var depth = 0
        for (part in parts) {
            if ('\u0000' in part) return null
            if (part.startsWith("/")) return null
            for (seg in part.split('/')) {
                when {
                    seg.isEmpty() || seg == "." -> {}
                    seg == ".." -> {
                        if (depth == 0) return null
                        out.removeAt(out.lastIndex)
                        depth--
                    }
                    else -> {
                        out += seg
                        depth++
                    }
                }
            }
        }
        return out.joinToString("/")
    }

    /** Se um item pode ir para a lixeira: só se ainda não estiver nela. */
    fun canTrash(trashedAtMs: Long?) = trashedAtMs == null

    /**
     * Se um item da lixeira pode ser restaurado. Restaurar nunca é bloqueado pela
     * falta do pai: [parentExists] só decide o destino — pasta original quando
     * existe, raiz da conta quando não existe (ver [restoreParentId]).
     */
    fun canRestore(trashedAtMs: Long?, parentExists: Boolean) = trashedAtMs != null

    /** Para onde restaurar: a pasta original se ela existe, ou null (raiz da conta). */
    fun restoreParentId(parentId: String?, parentExists: Boolean): String? =
        if (parentExists) parentId else null

    /**
     * Se um item na lixeira desde [trashedAtMs] já passou da retenção de
     * [retentionDays] (padrão 30 dias) e pode ser apagado definitivamente.
     * Item fora da lixeira (null) nunca expira.
     */
    fun isRetentionExpired(trashedAtMs: Long?, nowMs: Long, retentionDays: Int = TRASH_RETENTION_DAYS) =
        trashedAtMs != null && nowMs - trashedAtMs >= retentionDays * DAY_MS

    /**
     * Se [id] é [ancestorId] ou um descendente dele. [ancestorsOfId] é a lista de
     * ancestrais de [id] (da raiz até o pai direto), fornecida pelo chamador — o
     * Core não consulta o banco. O caso `id == ancestorId` conta como verdadeiro
     * porque mover uma pasta para dentro de si mesma também é proibido.
     */
    fun isDescendantOf(id: String, ancestorId: String, ancestorsOfId: List<String>): Boolean =
        id == ancestorId || ancestorId in ancestorsOfId

    /**
     * Se o item [itemId] pode ser movido para [newParentId] (null = raiz da conta).
     * Proibido quando o novo pai é o próprio item ou um descendente dele — isso
     * criaria um ciclo. [ancestorsOfNewParent] é a lista de ancestrais do novo pai.
     */
    fun canMove(itemId: String, newParentId: String?, ancestorsOfNewParent: List<String>): Boolean {
        if (newParentId == null) return true
        return !isDescendantOf(newParentId, itemId, ancestorsOfNewParent)
    }

    /**
     * Se um upload é duplicata de um arquivo que já existe. Só conta dentro da
     * mesma conta: [ownerMatch] false (o arquivo existente é de outro usuário)
     * nunca é duplicata — a busca de hash é sempre filtrada por `owner_id`, para
     * nunca revelar arquivo de terceiros. Arquivo sem hash (null, ex.: pasta)
     * também nunca é duplicata.
     */
    fun checkDuplicate(existingSha: String?, newSha: String, ownerMatch: Boolean): Boolean =
        ownerMatch && newSha.isNotEmpty() && existingSha != null && existingSha == newSha

    /** Se o MIME é de foto — só fotos geram thumbnail na Fase 2. */
    fun isPhotoMime(mime: String?): Boolean = mime?.trim()?.lowercase() in PHOTO_MIMES

    /** Se o MIME é de vídeo (para álbuns; thumbnail de vídeo fica para depois). */
    fun isVideoMime(mime: String?): Boolean =
        mime?.trim()?.lowercase()?.startsWith("video/") == true
}

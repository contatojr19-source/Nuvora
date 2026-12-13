package dev.homedroid

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Orquestração do assistente inicial do Nuvora (módulo M6 da Fase 2, desenho §2g).
 *
 * Camada fina acoplada ao Android: coleta hardware e volumes, testa a escrita no
 * volume escolhido, cria a pasta da raiz Nuvora, grava o `meta` e cria o admin.
 * Toda decisão (diagnóstico, validação do payload e da escolha do HD) vive no
 * [NuvoraSetupCore]; a criação do admin usa [NuvoraAuthCore] diretamente sobre o
 * [NuvoraStore] — nenhuma outra classe de orquestração é necessária.
 *
 * Regras de segurança que esta classe aplica:
 * - a raiz Nuvora é sempre `<unidade>/Nuvora/` na unidade escolhida no setup:
 *   HD USB, cartão SD ou o armazenamento interno do aparelho (aparelhos sem
 *   como conectar HD, como um celular servidor, concluem o setup no interno);
 * - o setup **nunca** formata e nunca apaga nada: só cria a pasta e o marcador
 *   `.nuvora` dentro dela;
 * - o setup só acontece uma vez: com `setup_done=1` em `meta`, [setup] falha.
 */
class NuvoraSetup(private val store: NuvoraStore, ctx: Context) {
    /** Contexto da aplicação (nunca guardar a Activity que chamou o setup). */
    private val appCtx: Context = ctx.applicationContext

    /**
     * Diagnóstico de hardware e volumes para o assistente inicial: modelo, ABI,
     * RAM total e os volumes removíveis encontrados (UUID, rótulo, espaço livre e
     * total, filesystem quando dá para descobrir e o resultado do teste real de
     * escrita). A interpretação (problemas e avisos) é do [NuvoraSetupCore].
     * Não ativa serviços nem toca em disco além do arquivo temporário do teste
     * de escrita, apagado em seguida.
     */
    fun diagnose(): NuvoraSetupCore.DiagnoseResult {
        val activityManager = appCtx.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memInfo)
        val ramMb = memInfo.totalMem / (1024L * 1024L)
        @Suppress("DEPRECATION")
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: Build.CPU_ABI
        val filesystems = filesystemByMountPoint()
        // Todas as unidades são candidatas: HD USB, cartão SD e o
        // armazenamento interno. Sem HD conectado, o interno é a opção
        // sugerida e o setup conclui nele — nada de travar por falta de HD.
        val volumes = candidates().map { candidate ->
            NuvoraSetupCore.VolumeInfo(
                uuid = candidate.uuid,
                label = candidate.label,
                freeBytes = candidate.root.freeSpace,
                totalBytes = candidate.root.totalSpace,
                writable = candidate.writable,
                filesystem = filesystems[candidate.volumeRoot.path]
                    ?: filesystems["/mnt/media_rw/${candidate.uuid}"],
                kind = candidate.kind,
            )
        }
        return NuvoraSetupCore.diagnose(Build.MODEL, abi, ramMb, volumes)
    }

    /** Uma unidade candidata à raiz Nuvora, já com a pasta gravável resolvida. */
    private data class Candidate(
        /** Identificador estável: UUID do volume, ou [INTERNAL_UUID] no interno. */
        val uuid: String,
        val label: String,
        /** `interno`, `sd` ou `usb`. */
        val kind: String,
        /** Raiz do volume como o sistema a monta (ex.: `/storage/emulated/0`). */
        val volumeRoot: File,
        /**
         * Pasta onde a raiz Nuvora seria criada: a raiz do volume quando ela é
         * gravável; senão a pasta do app na unidade (sempre gravável, ex.:
         * interno sem "acesso a todos os arquivos" ou SD em Android antigo).
         */
        val root: File,
        val writable: Boolean,
    )

    private fun candidates(): List<Candidate> = Storage.volumes(appCtx).map { volume ->
        val kind = when {
            volume.primary -> "interno"
            volume.usb -> "usb"
            else -> "sd"
        }
        val uuid = if (volume.primary) INTERNAL_UUID else volume.root.name
        val label = when (kind) {
            "interno" -> "Armazenamento interno"
            "sd" -> volume.label.ifBlank { "Cartão SD" }
            else -> volume.label
        }
        val rootWritable = testWritable(volume.root)
        val root = when {
            rootWritable -> volume.root
            volume.appDir != null -> volume.appDir
            else -> volume.root
        }
        Candidate(
            uuid = uuid,
            label = label,
            kind = kind,
            volumeRoot = volume.root,
            root = root,
            writable = rootWritable || (root != volume.root && testWritable(root)),
        )
    }

    /**
     * Executa o setup inicial e devolve o id do administrador criado.
     *
     * @param name nome de exibição do administrador.
     * @param email e-mail do administrador (normalizado: trim + lowercase).
     * @param password senha do administrador (12–128 caracteres).
     * @param hdUuid UUID do volume escolhido, como devolvido por [diagnose].
     * @param hdRootPath raiz do volume escolhido (ex.: `/storage/1234-ABCD`); a
     *   raiz Nuvora criada é `<hdRootPath>/Nuvora`. Quando vazio, usa a raiz do
     *   volume resolvido pelo [hdUuid]. O caminho é conferido contra o volume
     *   resolvido — um caminho de outro volume é rejeitado.
     *
     * A confirmação de senha (`confirmPassword`) **não** é parâmetro aqui: ela é
     * checada pela camada da API, que recebe os dois campos; aqui o payload é
     * validado com a confirmação igual à senha, só para as demais regras.
     *
     * @throws IllegalStateException quando o setup já foi concluído.
     * @throws IllegalArgumentException quando o payload ou a escolha do HD é
     *   inválida, o e-mail já existe ou o caminho não bate com o volume.
     * @throws IllegalStateException quando não dá para criar a pasta no HD.
     */
    fun setup(name: String, email: String, password: String, hdUuid: String, hdRootPath: String): String {
        check(!isSetupDone()) { "A configuração do Nuvora já foi feita" }
        val errors = NuvoraSetupCore.validateSetupPayload(
            name = name,
            email = email,
            password = password,
            // A confirmação é checada pela API (ver KDoc); aqui só as demais regras.
            confirmPassword = password,
            nameValidator = { candidate ->
                val trimmed = candidate.trim()
                when {
                    trimmed.isEmpty() -> "Digite um nome"
                    trimmed.length > NuvoraAuthCore.MAX_NAME_LENGTH -> "O nome deve ter no máximo 64 caracteres"
                    !NuvoraAuthCore.validateName(candidate) -> "O nome contém caracteres de controle inválidos"
                    else -> null
                }
            },
            emailValidator = { candidate ->
                if (NuvoraAuthCore.validateEmail(candidate)) null else "Digite um endereço de e-mail válido"
            },
            passwordValidator = { candidate ->
                NuvoraAuthCore.validatePassword(candidate, NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH)
                    .firstOrNull()
            },
        )
        require(errors.isEmpty()) { errors.joinToString("; ") }

        val volumes = diagnose().volumes
        NuvoraSetupCore.validateHdSelection(hdUuid, volumes)?.let { error ->
            throw IllegalArgumentException(error)
        }
        val volume = volumes.first { it.uuid.equals(hdUuid.trim(), ignoreCase = true) }
        val volumeRoot = findVolumeRoot(volume.uuid)
            ?: throw IllegalArgumentException("A unidade selecionada não foi encontrada")
        if (hdRootPath.isNotBlank()) {
            val given = File(hdRootPath)
            val givenCanonical = runCatching { given.canonicalFile }.getOrDefault(given.absoluteFile)
            val volumeCanonical = runCatching { volumeRoot.canonicalFile }.getOrDefault(volumeRoot.absoluteFile)
            val sameVolume = givenCanonical == volumeCanonical ||
                given.name.equals(volume.uuid, ignoreCase = true)
            require(sameVolume) { "O caminho da unidade selecionada não confere com a unidade selecionada" }
        }

        val nuvoraRoot = File(volumeRoot, NUVORA_DIR_NAME)
        // Só criar a pasta (e o marcador): nunca formatar, nunca apagar nada.
        check(nuvoraRoot.mkdirs() || nuvoraRoot.isDirectory) {
            "Não foi possível criar a pasta do Nuvora na unidade selecionada"
        }
        runCatching { File(nuvoraRoot, MARKER_FILENAME).createNewFile() }

        // Hash fora da transação: o PBKDF2 (210 mil iterações) não precisa
        // segurar o lock do banco.
        val passwordHash = NuvoraAuthCore.hashPassword(password)
        val now = System.currentTimeMillis()
        val userId = UUID.randomUUID().toString()
        val normalizedEmail = NuvoraAuthCore.normalizeEmail(email)
        store.tx { s ->
            val existing = s.scalarLong("SELECT COUNT(*) FROM users WHERE email = ?", normalizedEmail) ?: 0L
            require(existing == 0L) { "Já existe uma conta com este e-mail" }
            s.exec(
                "INSERT INTO users(id, email, name, role, password_hash, quota_bytes, used_bytes, " +
                    "created_at, updated_at, disabled) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId, normalizedEmail, name.trim(), NuvoraAuthCore.ROLE_ADMIN,
                passwordHash, 0L, 0L, now, now, 0,
            )
            s.exec("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", META_SETUP_DONE, "1")
            s.exec("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", META_HD_UUID, volume.uuid)
            s.exec("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", META_HD_ROOT, nuvoraRoot.path)
            s.exec(
                "INSERT INTO audit(user_id, action, target_type, target_id, detail, ip, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                userId, "setup_complete", "user", userId, null, null, now,
            )
        }
        return userId
    }

    /** `true` quando o setup inicial já foi concluído (`meta.setup_done = 1`). */
    fun isSetupDone(): Boolean = metaValue(META_SETUP_DONE) == "1"

    /**
     * A raiz Nuvora (`<unidade>/Nuvora`), ou null quando o setup não foi feito,
     * a unidade escolhida não está mais presente ou a pasta sumiu.
     */
    fun hdRoot(): File? {
        val storedUuid = metaValue(META_HD_UUID) ?: return null
        val storedRoot = metaValue(META_HD_ROOT) ?: return null
        val root = File(storedRoot)
        if (!root.isDirectory) return null
        // No armazenamento interno a pasta escolhida pode ser a raiz do volume
        // ou a pasta do app, conforme a permissão na época do setup; se ela
        // existe, é a raiz — sem depender de qual das duas é gravável hoje.
        if (storedUuid.equals(INTERNAL_UUID, ignoreCase = true)) return root
        val volumeRoot = findVolumeRoot(storedUuid) ?: return null
        val canonicalRoot = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
        val canonicalVolume = runCatching { volumeRoot.canonicalFile }.getOrDefault(volumeRoot.absoluteFile)
        if (canonicalRoot != canonicalVolume &&
            !canonicalRoot.path.startsWith(canonicalVolume.path + File.separator)
        ) {
            return null
        }
        return root
    }

    /**
     * Teste real de escrita na raiz do volume: cria [NuvoraSetupCore.WRITE_TEST_FILENAME]
     * com 4 KiB, sincroniza e apaga. `false` quando a escrita falha (volume
     * somente leitura, sem permissão, erro de I/O) — o volume não é gravável.
     */
    private fun testWritable(root: File): Boolean {
        val testFile = File(root, NuvoraSetupCore.WRITE_TEST_FILENAME)
        return try {
            FileOutputStream(testFile).use { out ->
                out.write(ByteArray(NuvoraSetupCore.WRITE_TEST_BYTES))
                out.fd.sync()
            }
            runCatching { testFile.delete() }
            true
        } catch (_: IOException) {
            runCatching { testFile.delete() }
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Filesystem por ponto de montagem, lido de `/proc/self/mountinfo`
     * (campo após o `-`: `vfat`, `exfat`, `ntfs`, `fuse`, …). Mapa vazio quando
     * o arquivo não pode ser lido — o filesystem fica desconhecido (null).
     */
    private fun filesystemByMountPoint(): Map<String, String> {
        val filesystems = mutableMapOf<String, String>()
        try {
            File("/proc/self/mountinfo").useLines { lines ->
                for (line in lines) {
                    val fields = line.split(' ')
                    val separator = fields.indexOf("-")
                    if (separator < 0 || separator + 1 >= fields.size) continue
                    val mountPoint = fields.getOrNull(4) ?: continue
                    filesystems[mountPoint] = fields[separator + 1]
                }
            }
        } catch (_: IOException) {
            // Sem acesso ao mountinfo: o filesystem fica desconhecido.
        } catch (_: SecurityException) {
            // Sem acesso ao mountinfo: o filesystem fica desconhecido.
        }
        return filesystems
    }

    /**
     * A pasta gravável da unidade cujo identificador é [uuid] (UUID do volume
     * em `/storage`, ex.: `1234-ABCD`, ou [INTERNAL_UUID]), ou null quando a
     * unidade não está montada. Recalculado a cada chamada.
     */
    private fun findVolumeRoot(uuid: String): File? =
        candidates().firstOrNull { it.uuid.equals(uuid.trim(), ignoreCase = true) }?.root

    /** Um valor da tabela `meta`, ou null quando a chave não existe. */
    private fun metaValue(key: String): String? {
        val rows = store.query("SELECT value FROM meta WHERE key = ?", key)
        return rows.firstOrNull()?.get("value") as? String
    }

    companion object {
        /** Chave em `meta` que marca o setup como concluído (`"1"` = feito). */
        const val META_SETUP_DONE = "setup_done"

        /** Chave em `meta` com o UUID do HD escolhido no setup. */
        const val META_HD_UUID = "hd_uuid"

        /** Chave em `meta` com a raiz Nuvora (`<volume>/Nuvora`). */
        const val META_HD_ROOT = "hd_root"

        /** Identificador da unidade interna em `meta.hd_uuid` e no setup. */
        const val INTERNAL_UUID = "interno"

        /** Nome da pasta da raiz Nuvora dentro da unidade escolhida. */
        const val NUVORA_DIR_NAME = "Nuvora"

        /** Marcador criado pelo setup dentro da raiz Nuvora. */
        const val MARKER_FILENAME = ".nuvora"
    }
}

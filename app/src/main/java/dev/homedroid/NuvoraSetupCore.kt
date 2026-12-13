package dev.homedroid

/**
 * Lógica pura do assistente inicial do Nuvora (módulo M6 da Fase 2, desenho §2g).
 *
 * Zero imports Android: o [NuvoraSetupCore] só recebe dados já coletados (modelo, ABI,
 * RAM, volumes) e só devolve decisões. A coleta em si — Build, StorageManager e o
 * teste real de escrita no volume — vive na camada Android ([NuvoraSetup], outra
 * etapa), que alimenta este Core com os valores.
 *
 * Regras de validação do payload de setup: mesmas regras do desenho §2b, duplicadas
 * aqui de forma mínima para não acoplar este módulo ao `NuvoraAuthCore` (módulo M2,
 * que é a fonte canónica dessas regras). Os validadores podem ser substituídos por
 * parâmetro em [validateSetupPayload] quando o M2 existir, sem tocar neste arquivo.
 */
object NuvoraSetupCore {
    /** Nome do administrador: 1 a 64 caracteres (após trim), como em `AppAuthCore`. */
    const val MAX_NAME_LENGTH = 64

    /** Senha do administrador no setup: 12 a 128 caracteres (desenho §2b). */
    const val MIN_ADMIN_PASSWORD_LENGTH = 12
    const val MAX_PASSWORD_LENGTH = 128

    /** Espaço livre mínimo no HD escolhido para a raiz Nuvora: 1 GiB. */
    const val MIN_HD_FREE_BYTES = 1L * 1024L * 1024L * 1024L

    /** Nome do arquivo temporário do teste de escrita na raiz do volume. */
    const val WRITE_TEST_FILENAME = ".nuvora-write-test"

    /** Tamanho do teste de escrita: 4 KiB bastam para provar que o volume grava. */
    const val WRITE_TEST_BYTES = 4096

    /**
     * Maior arquivo que um volume FAT32 aceita (4 GiB − 1 byte). Volumes FAT32/vFAT
     * recusam arquivos maiores (desenho §4, risco 3); ver [fileSizeLimitFor].
     */
    const val FAT32_MAX_FILE_BYTES = 4_294_967_295L

    /** Um volume de armazenamento candidato a receber a raiz Nuvora. */
    data class VolumeInfo(
        /** UUID do volume, como aparece em `/storage` (ex.: `1234-ABCD`). */
        val uuid: String,
        /** Rótulo de exibição (ex.: `USB drive`, `SanDisk USB`). */
        val label: String,
        /** Bytes livres no volume. */
        val freeBytes: Long,
        /** Capacidade total do volume em bytes. */
        val totalBytes: Long,
        /**
         * True quando o teste real de escrita (criar e apagar [WRITE_TEST_FILENAME]
         * na raiz) passou. Não confundir com o estado de montagem: um volume
         * `mounted_ro` ou com falha de I/O tem `writable = false` aqui.
         */
        val writable: Boolean,
        /** Filesystem do volume (`vfat`, `exfat`, `ntfs`, …), ou null se desconhecido. */
        val filesystem: String?,
        /** Tipo da unidade: `interno`, `sd` ou `usb`. */
        val kind: String = "usb",
    )

    /** Resultado do diagnóstico de hardware e volumes do assistente inicial. */
    data class DiagnoseResult(
        /** Modelo do aparelho (ex.: `MXQ 5G`). */
        val model: String,
        /** ABI do aparelho (ex.: `arm64-v8a`). */
        val abi: String,
        /** RAM total em MiB. */
        val ramMb: Long,
        /** Volumes encontrados (vazios quando nenhum HD foi detectado). */
        val volumes: List<VolumeInfo>,
        /**
         * Problemas e avisos encontrados (lista vazia = pronto para o setup).
         * Inclui tanto bloqueios (sem volume gravável) quanto avisos (FAT32).
         */
        val issues: List<String>,
    )

    /**
     * Limite de tamanho por arquivo do [filesystem], ou null quando não há limite
     * conhecido. Só FAT32/vFAT tem limite (4 GiB − 1 byte); exFAT, NTFS e outros
     * devolvem null.
     */
    fun fileSizeLimitFor(filesystem: String?): Long? =
        when (filesystem?.trim()?.lowercase()) {
            "fat32", "vfat" -> FAT32_MAX_FILE_BYTES
            else -> null
        }

    /** Problemas de um único volume: não gravável, pouco espaço livre, limite FAT32. */
    fun volumeIssues(volume: VolumeInfo): List<String> {
        val issues = mutableListOf<String>()
        if (!volume.writable) issues += "A unidade ${volume.label} não é gravável"
        if (volume.writable && volume.freeBytes < MIN_HD_FREE_BYTES) {
            issues += "A unidade ${volume.label} precisa de pelo menos 1 GB livre"
        }
        if (fileSizeLimitFor(volume.filesystem) != null) {
            issues += "A unidade ${volume.label} é FAT32: os arquivos são limitados a 4 GB"
        }
        return issues
    }

    /**
     * Diagnóstico do assistente inicial a partir de dados já coletados. Não ativa
     * serviços nem toca em disco; só informa (desenho §2g, passo 2).
     */
    fun diagnose(model: String, abi: String, ramMb: Long, volumes: List<VolumeInfo>): DiagnoseResult {
        val issues = mutableListOf<String>()
        if (volumes.isEmpty()) {
            issues += "Nenhuma unidade de armazenamento encontrada neste aparelho"
        } else {
            if (volumes.none { it.writable }) issues += "Nenhuma unidade gravável encontrada"
            for (volume in volumes) issues += volumeIssues(volume)
        }
        // Ordem de apresentação/sugestão: HD USB, cartão SD e por último o
        // armazenamento interno (que é o padrão quando não há HD conectado);
        // dentro do mesmo tipo, unidades graváveis primeiro.
        val ordered = volumes.sortedWith(
            compareBy<VolumeInfo> { kindRank(it.kind) }.thenBy { if (it.writable) 0 else 1 },
        )
        return DiagnoseResult(
            model = model.trim(),
            abi = abi.trim(),
            ramMb = ramMb,
            volumes = ordered,
            issues = issues,
        )
    }

    /** Prioridade de apresentação por tipo de unidade (menor = aparece antes). */
    fun kindRank(kind: String): Int = when (kind) {
        "usb" -> 0
        "sd" -> 1
        "interno" -> 2
        else -> 3
    }

    /** Valida o nome do administrador: 1–64 caracteres, sem caracteres de controle. */
    fun validateName(name: String): String? {
        if (name.any { it.code < 0x20 || it.code == 0x7f }) return "O nome contém caracteres de controle inválidos"
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "Digite um nome"
        if (trimmed.length > MAX_NAME_LENGTH) return "O nome deve ter no máximo 64 caracteres"
        return null
    }

    private val emailRegex = Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$")

    /** Valida o e-mail do administrador (formato mínimo; a unicidade é checada no Store). */
    fun validateEmail(email: String): String? {
        val trimmed = email.trim()
        if (trimmed.isEmpty()) return "Digite um endereço de e-mail"
        if (trimmed.length > 254) return "O endereço de e-mail é longo demais"
        if (trimmed.any { it.code < 0x20 || it.code == 0x7f || it == ' ' }) {
            return "O endereço de e-mail contém caracteres inválidos"
        }
        if (!emailRegex.matches(trimmed)) return "Digite um endereço de e-mail válido"
        val local = trimmed.substringBefore('@')
        val domain = trimmed.substringAfter('@')
        if (local.startsWith('.') || local.endsWith('.') || ".." in trimmed) {
            return "Digite um endereço de e-mail válido"
        }
        if (domain.startsWith('.') || domain.startsWith('-') || domain.endsWith('.') || domain.endsWith('-')) {
            return "Digite um endereço de e-mail válido"
        }
        return null
    }

    /**
     * Valida a senha do administrador: 12–128 caracteres, sem caracteres de controle
     * (desenho §2b; o mínimo de 12 vem de `Dashboard.saveSettings()` e de
     * `AppAuthCore.validateCredentials()`, que usa 8 como mínimo genérico).
     */
    fun validatePassword(password: String): String? {
        if (password.isEmpty()) return "Digite uma senha"
        if (password.length < MIN_ADMIN_PASSWORD_LENGTH) return "Use uma senha de pelo menos 12 caracteres"
        if (password.length > MAX_PASSWORD_LENGTH) return "A senha deve ter no máximo 128 caracteres"
        if (password.any { it.code < 0x20 || it.code == 0x7f }) return "A senha contém caracteres de controle inválidos"
        return null
    }

    /**
     * Valida o payload de criação do administrador (`POST /api/nuvora/setup`).
     * Devolve a lista de erros (vazia = válido), na ordem nome, e-mail, senha,
     * confirmação — sem nunca devolver a senha.
     *
     * Os validadores podem ser substituídos por parâmetro (por exemplo, pelas
     * funções do `NuvoraAuthCore` quando o M2 existir); por omissão usam as regras
     * mínimas duplicadas neste arquivo (ver o KDoc do objeto).
     */
    fun validateSetupPayload(
        name: String,
        email: String,
        password: String,
        confirmPassword: String?,
        nameValidator: ((String) -> String?)? = null,
        emailValidator: ((String) -> String?)? = null,
        passwordValidator: ((String) -> String?)? = null,
    ): List<String> {
        val errors = mutableListOf<String>()
        (nameValidator ?: ::validateName)(name)?.let { errors += it }
        (emailValidator ?: ::validateEmail)(email)?.let { errors += it }
        (passwordValidator ?: ::validatePassword)(password)?.let { errors += it }
        if (confirmPassword == null || password != confirmPassword) errors += "As senhas não conferem"
        return errors
    }

    /**
     * Valida a escolha do HD no setup. Devolve o erro, ou null quando a seleção
     * é válida. O [uuid] é comparado sem diferenciar maiúsculas/minúsculas, como
     * os nomes de volume em `/storage`.
     */
    fun validateHdSelection(uuid: String, volumes: List<VolumeInfo>): String? {
        val trimmed = uuid.trim()
        if (trimmed.isEmpty()) return "Selecione uma unidade"
        val volume = volumes.firstOrNull { it.uuid.equals(trimmed, ignoreCase = true) }
            ?: return "A unidade selecionada não foi encontrada"
        if (!volume.writable) return "A unidade selecionada não é gravável"
        if (volume.freeBytes < MIN_HD_FREE_BYTES) return "A unidade selecionada precisa de pelo menos 1 GB livre"
        return null
    }

    /**
     * True quando [ip] é um endereço da rede local — loopback (`127.0.0.0/8`,
     * `::1`), `10.0.0.0/8`, `172.16.0.0/12` ou `192.168.0.0/16`. O setup remoto
     * é proibido por desenho (desenho §2g, passo 4): o primeiro admin só pode ser
     * criado a partir da rede local. Qualquer outro endereço — incluindo IPs
     * públicos, CGNAT (`100.64.0.0/10`, faixa do Tailscale) e IPv6 global — é
     * rejeitado. Strings malformadas ou nomes de host (ex.: `localhost`) são
     * rejeitadas (fail-closed).
     */
    fun isPrivateLanAddress(ip: String): Boolean {
        val trimmed = ip.trim().substringBefore('%')
        if (trimmed.isEmpty()) return false
        if (':' in trimmed) return isIpv6Loopback(trimmed)
        val octets = trimmed.split('.')
        if (octets.size != 4) return false
        val parts = octets.map { it.toIntOrNull() ?: return false }
        if (parts.any { it !in 0..255 }) return false
        // Rejeita zeros à esquerda ambíguos ("01" não é octeto decimal válido aqui).
        if (octets.any { it.length > 1 && it.startsWith('0') }) return false
        val (a, b) = parts
        return when {
            a == 127 -> true // loopback 127.0.0.0/8
            a == 10 -> true // 10.0.0.0/8
            a == 172 && b in 16..31 -> true // 172.16.0.0/12
            a == 192 && b == 168 -> true // 192.168.0.0/16
            else -> false
        }
    }

    /** Apenas o loopback IPv6 (`::1` e a forma expandida) conta como rede local. */
    private fun isIpv6Loopback(ip: String): Boolean {
        val lower = ip.lowercase()
        return lower == "::1" || lower == "0:0:0:0:0:0:0:1"
    }
}

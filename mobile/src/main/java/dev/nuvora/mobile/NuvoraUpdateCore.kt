package dev.nuvora.mobile

import org.json.JSONObject

/**
 * Aviso de atualização do Nuvora: lógica pura (sem Android) do manifesto de
 * versões, partilhada — cópia idêntica, só muda o pacote — entre o servidor
 * (`:app`) e o celular (`:mobile`). Um teste Node garante que as duas cópias
 * não divergem; ao mexer numa, copie para a outra.
 *
 * O repositório do Nuvora é privado, então a fonte da versão é um manifesto
 * JSON público e gratuito sob controle do dono (ver `docs/atualizacoes.md`):
 *
 * ```json
 * {"servidor":{"versao":"1.3.0","build":13000,"url":"https://…/nuvora-servidor.apk","notas":"…"},
 *  "celular":{"versao":"1.1.0","build":11000,"url":"https://…/nuvora-celular.apk","notas":"…"}}
 * ```
 *
 * Manifesto ausente, ilegível ou entrada inválida = nenhum aviso, sem erro
 * visível: o app segue normal. A URL do APK precisa ser HTTPS; no servidor, o
 * instalador ainda confere pacote e assinatura antes de instalar, então um
 * manifesto adulterado não instala um app de outra chave.
 */
object NuvoraUpdateCore {

    /**
     * Endereço público do manifesto. É a única constante a trocar se o
     * manifesto mudar de hospedagem (nos dois apps). Hoje fica no site que o
     * dono já mantém na Vercel: basta criar `nuvora/versao.json` na raiz
     * daquele repositório (o build copia a pasta para o site publicado).
     */
    const val MANIFEST_URL = "https://jobville-site.vercel.app/nuvora/versao.json"

    /** Verificação automática no máximo uma vez por dia (o manual força). */
    const val CHECK_EVERY_MS = 24 * 3600_000L

    /** "Lembrar depois": o aviso daquela versão some por uma semana. */
    const val SNOOZE_MS = 7 * 24 * 3600_000L

    /** Uma versão publicada no manifesto (servidor ou celular). */
    data class Release(
        val version: String,
        val build: Long,
        val url: String,
        val notes: String,
    )

    /** O manifesto inteiro; cada lado pode faltar ou estar inválido. */
    data class Manifest(val servidor: Release?, val celular: Release?)

    private val VERSION_RE = Regex("""^v?\d+(\.\d+)*(-[0-9A-Za-z.-]+)?$""")

    /** Lê o manifesto; null quando o texto nem é um objeto JSON. */
    fun parseManifest(text: String): Manifest? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return Manifest(
            servidor = parseRelease(root.optJSONObject("servidor")),
            celular = parseRelease(root.optJSONObject("celular")),
        )
    }

    /**
     * Lê uma entrada (`servidor`/`celular`). Inválida — sem versão legível ou
     * sem URL HTTPS do APK — vira null: melhor nenhum aviso do que um aviso
     * com botão de baixar quebrado.
     */
    fun parseRelease(obj: JSONObject?): Release? {
        if (obj == null) return null
        val version = obj.optString("versao").trim().removePrefix("v")
        if (!VERSION_RE.matches(version)) return null
        val url = obj.optString("url").trim()
        if (!url.startsWith("https://") || url.any { it.isWhitespace() }) return null
        val build = obj.optLong("build", 0L).coerceAtLeast(0L)
        val notes = obj.optString("notas").trim().take(2000)
        return Release(version, build, url, notes)
    }

    /**
     * A versão do manifesto é mais nova que a instalada? O `build`
     * (versionCode) manda quando os dois lados o têm; sem ele, compara a
     * versão. Instalada desconhecida (vazia e sem build) nunca avisa.
     */
    fun isNewer(release: Release, installedVersion: String, installedBuild: Long): Boolean {
        if (release.build > 0 && installedBuild > 0) return release.build > installedBuild
        val installed = installedVersion.trim().removePrefix("v")
        if (!VERSION_RE.matches(installed)) return false
        return compareVersions(release.version, installed) > 0
    }

    /** "1.10.0" > "1.9.0"; versão final ganha do seu beta ("1.0.0" > "1.0.0-beta"). */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val (x, y) = parts(a) to parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return if (d > 0) 1 else -1
        }
        val aPre = '-' in a
        val bPre = '-' in b
        return when {
            aPre == bPre -> 0
            aPre -> -1
            else -> 1
        }
    }

    /** Já passou um dia desde a última verificação (ou nunca verificou)? */
    fun shouldCheck(lastCheckedAtMs: Long, nowMs: Long, force: Boolean = false): Boolean =
        force || lastCheckedAtMs <= 0L || nowMs - lastCheckedAtMs >= CHECK_EVERY_MS

    /**
     * O usuário pediu para lembrar depois justamente desta versão, e o prazo
     * ainda não venceu? Uma versão ainda mais nova no manifesto não fica
     * escondida pelo "lembrar depois" da anterior.
     */
    fun isSnoozed(
        release: Release,
        snoozedBuild: Long,
        snoozedVersion: String,
        snoozeUntilMs: Long,
        nowMs: Long,
    ): Boolean {
        if (nowMs >= snoozeUntilMs) return false
        return if (release.build > 0 && snoozedBuild > 0) release.build == snoozedBuild
        else release.version == snoozedVersion
    }

    /** Mostra o aviso? Mais nova que a instalada e fora do "lembrar depois". */
    fun shouldNotify(
        release: Release?,
        installedVersion: String,
        installedBuild: Long,
        snoozedBuild: Long,
        snoozedVersion: String,
        snoozeUntilMs: Long,
        nowMs: Long,
    ): Boolean = release != null &&
        isNewer(release, installedVersion, installedBuild) &&
        !isSnoozed(release, snoozedBuild, snoozedVersion, snoozeUntilMs, nowMs)
}

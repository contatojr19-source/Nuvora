package dev.nuvora.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.net.HttpURLConnection
import java.net.URL

/**
 * Aviso de atualização no app do celular.
 *
 * Ao abrir, lê o manifesto público do dono ([NuvoraUpdateCore.MANIFEST_URL],
 * ver `docs/atualizacoes.md`) em segundo plano — uma vez por abertura do
 * processo — e avisa, com diálogo dispensável, quando há:
 *
 *  1. versão nova do app do celular (`celular` do manifesto), ou
 *  2. servidor conectado desatualizado (`servidor` do manifesto contra a
 *     versão/build que o servidor informa em `GET /api/nuvora/status`).
 *
 * "Baixar" abre o link do APK no navegador; "Lembrar depois" esconde o aviso
 * daquela versão por uma semana (cada lado tem seu próprio prazo). Manifesto
 * ausente, rede fora do ar ou resposta ilegível: nenhum aviso e nenhum erro
 * visível — o app segue normal. Nenhum dado do aparelho ou do usuário vai na
 * verificação, só o nome/versão do app no User-Agent.
 */
object UpdateNotice {

    private const val PREFS = "nuvora_update"

    // Alvos já verificados neste processo ("celular"/"servidor"): a tela de
    // login verifica só o app; depois do login, os arquivos verificam o
    // servidor sem repetir o aviso do app.
    private val checkedTargets = mutableSetOf<String>()

    private data class Notice(
        val target: String, // "celular" ou "servidor" (chave do lembrar depois)
        val release: NuvoraUpdateCore.Release,
        val server: Boolean,
    )

    /**
     * Verifica e, se houver novidade, mostra o(s) aviso(s). [serverStatus]
     * busca a versão do servidor conectado (chamado fora da thread principal;
     * null/erro = só avisa do app do celular). Chamar ao abrir a tela
     * principal; repetições no mesmo processo são ignoradas.
     */
    fun checkOnOpen(activity: Activity, serverStatus: (() -> ServerStatus?)? = null) {
        val targets = synchronized(this) {
            val wanted = if (serverStatus == null) setOf("celular") else setOf("celular", "servidor")
            val fresh = wanted - checkedTargets
            checkedTargets += fresh
            fresh
        }
        if (targets.isEmpty()) return
        val app = activity.applicationContext
        Thread({
            val notices = runCatching { collect(app, targets, serverStatus) }.getOrDefault(emptyList())
            if (notices.isEmpty()) return@Thread
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) showNext(activity, notices)
            }
        }, "nuvora-update-check").apply { isDaemon = true; start() }
    }

    private fun collect(
        app: Context,
        targets: Set<String>,
        serverStatus: (() -> ServerStatus?)?,
    ): List<Notice> {
        val manifest = fetchManifest(app) ?: return emptyList()
        val now = System.currentTimeMillis()
        val notices = mutableListOf<Notice>()

        if ("celular" in targets) {
            val (ownVersion, ownBuild) = installed(app)
            manifest.celular?.takeIf {
                shouldNotify(it, ownVersion, ownBuild, snooze(app, "celular"), now)
            }?.let { notices += Notice("celular", it, server = false) }
        }

        val status = if ("servidor" in targets) {
            runCatching { serverStatus?.invoke() }.getOrNull()
        } else {
            null
        }
        if (status != null) {
            manifest.servidor?.takeIf {
                shouldNotify(it, status.version, status.build, snooze(app, "servidor"), now)
            }?.let { notices += Notice("servidor", it, server = true) }
        }
        return notices
    }

    // Desembrulha o lembrar-depois guardado para o comparador puro.
    private fun shouldNotify(
        release: NuvoraUpdateCore.Release,
        installedVersion: String,
        installedBuild: Long,
        snooze: Triple<Long, String, Long>,
        nowMs: Long,
    ): Boolean = NuvoraUpdateCore.shouldNotify(
        release, installedVersion, installedBuild, snooze.first, snooze.second, snooze.third, nowMs,
    )

    private fun snooze(app: Context, target: String): Triple<Long, String, Long> {
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Triple(
            p.getLong("${target}_snoozed_build", 0L),
            p.getString("${target}_snoozed_version", "").orEmpty(),
            p.getLong("${target}_snooze_until", 0L),
        )
    }

    private fun rememberLater(app: Context, notice: Notice) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("${notice.target}_snoozed_build", notice.release.build)
            .putString("${notice.target}_snoozed_version", notice.release.version)
            .putLong("${notice.target}_snooze_until", System.currentTimeMillis() + NuvoraUpdateCore.SNOOZE_MS)
            .apply()
    }

    private fun showNext(activity: Activity, notices: List<Notice>) {
        val notice = notices.firstOrNull() ?: return
        val rest = notices.drop(1)
        val release = notice.release
        val message = buildString {
            append(
                activity.getString(
                    if (notice.server) R.string.update_server_body else R.string.update_app_body,
                    release.version,
                ),
            )
            if (release.notes.isNotEmpty()) append("\n\n").append(release.notes)
        }
        AlertDialog.Builder(activity)
            .setTitle(if (notice.server) R.string.update_server_title else R.string.update_title)
            .setMessage(message)
            .setPositiveButton(R.string.update_download) { _, _ ->
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url)))
                }
                showNext(activity, rest)
            }
            .setNegativeButton(R.string.update_later) { _, _ ->
                rememberLater(activity.applicationContext, notice)
                showNext(activity, rest)
            }
            .setOnCancelListener { showNext(activity, rest) }
            .show()
    }

    private fun fetchManifest(app: Context): NuvoraUpdateCore.Manifest? = runCatching {
        val conn = URL(NuvoraUpdateCore.MANIFEST_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("User-Agent", "Nuvora/${installed(app).first}")
        conn.setRequestProperty("Accept", "application/json")
        if (conn.responseCode != 200) return@runCatching null
        val text = conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > 256 * 1024) return@runCatching null
            }
            out.toString(Charsets.UTF_8.name())
        }
        NuvoraUpdateCore.parseManifest(text)
    }.getOrNull()

    private fun installed(app: Context): Pair<String, Long> = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val build = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
        info.versionName.orEmpty() to build
    }.getOrDefault("" to 0L)
}

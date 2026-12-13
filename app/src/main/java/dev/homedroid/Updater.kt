package dev.homedroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Atualização do servidor Nuvora a partir do painel e do app.
 *
 * A fonte da versão é o manifesto público do dono ([NuvoraUpdateCore.MANIFEST_URL],
 * ver `docs/atualizacoes.md`) — o repositório é privado, então GitHub Releases
 * não serve ao usuário final. A verificação roda em segundo plano no máximo
 * uma vez por dia (e ao abrir o painel, se já venceu); manifesto ausente ou
 * rede fora do ar não mostra erro nenhum, só mantém o último resultado
 * guardado. "Lembrar depois" esconde o aviso daquela versão por uma semana;
 * em Ajustes a atualização continua visível e instalável.
 *
 * Baixar e instalar reaproveita o instalador que já existia: confere que o
 * APK é o Nuvora, assinado com a mesma chave e sem downgrade, e entrega ao
 * PackageInstaller. O Android pede confirmação no aparelho, exceto no
 * Android 12+ quando foi o próprio Nuvora que instalou a versão atual.
 */
object Updater {
    private const val CHANNEL = "updates"
    private const val NOTIFICATION_ID = 2
    private const val PREFS = "nuvora_update"

    /** idle, downloading, installing (handed to Android), confirm (waiting on the phone), failed. */
    @Volatile var state = "idle"; private set
    @Volatile private var confirmSince = 0L
    @Volatile var error: String? = null; private set
    @Volatile private var done = 0L
    @Volatile private var total = 0L
    @Volatile private var checking = false

    // Último resultado guardado (sobrevive a reiniciar o serviço/aparelho).
    @Volatile private var loaded = false
    @Volatile private var latest: NuvoraUpdateCore.Release? = null
    @Volatile private var checkedAt = 0L
    @Volatile private var snoozedBuild = 0L
    @Volatile private var snoozedVersion = ""
    @Volatile private var snoozeUntil = 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = prefs(ctx)
        checkedAt = p.getLong("checked_at", 0L)
        snoozedBuild = p.getLong("snoozed_build", 0L)
        snoozedVersion = p.getString("snoozed_version", "").orEmpty()
        snoozeUntil = p.getLong("snooze_until", 0L)
        latest = p.getString("latest", null)?.let { saved ->
            runCatching { NuvoraUpdateCore.parseRelease(JSONObject(saved)) }.getOrNull()
        }
    }

    private fun save(ctx: Context) {
        val release = latest
        prefs(ctx).edit()
            .putLong("checked_at", checkedAt)
            .putLong("snoozed_build", snoozedBuild)
            .putString("snoozed_version", snoozedVersion)
            .putLong("snooze_until", snoozeUntil)
            .apply {
                if (release == null) remove("latest") else putString("latest", JSONObject()
                    .put("versao", release.version)
                    .put("build", release.build)
                    .put("url", release.url)
                    .put("notas", release.notes)
                    .toString())
            }
            .apply()
    }

    /**
     * Verifica o manifesto em segundo plano, no máximo uma vez por dia
     * ([force] é o botão "Verificar agora"). Nunca bloqueia quem chama e
     * nunca mostra erro: falha de rede/manifesto só adia a próxima tentativa
     * para o dia seguinte, mantendo o aviso guardado, se houver.
     */
    fun maybeCheckAsync(ctx: Context, force: Boolean = false): Boolean {
        load(ctx)
        synchronized(this) {
            if (checking) return false
            if (!NuvoraUpdateCore.shouldCheck(checkedAt, System.currentTimeMillis(), force)) return false
            checking = true
        }
        val app = ctx.applicationContext
        Thread({
            try {
                val manifest = NuvoraUpdateCore.parseManifest(fetchManifest(app))
                // Manifesto legível manda: sem entrada do servidor, sem aviso.
                // Texto ilegível (página de erro, HTML) mantém o guardado.
                if (manifest != null) latest = manifest.servidor
            } catch (_: Exception) {
                // Silencioso por decisão: sem manifesto/rede, o app segue normal.
            } finally {
                checkedAt = System.currentTimeMillis()
                save(app)
                checking = false
            }
        }, "nuvora-update-check").apply { isDaemon = true; start() }
        return true
    }

    private fun fetchManifest(ctx: Context): String {
        val conn = URL(NuvoraUpdateCore.MANIFEST_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("User-Agent", "Nuvora/${installed(ctx).versionName}")
        conn.setRequestProperty("Accept", "application/json")
        if (conn.responseCode != 200) throw IOException("${conn.responseCode}")
        // Manifesto é um JSON pequeno; teto para não baixar uma página inteira.
        return conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > 256 * 1024) throw IOException("manifesto grande demais")
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    /** "Lembrar depois": esconde o aviso desta versão por uma semana. */
    fun dismiss(ctx: Context) {
        load(ctx)
        val release = latest ?: return
        snoozedBuild = release.build
        snoozedVersion = release.version
        snoozeUntil = System.currentTimeMillis() + NuvoraUpdateCore.SNOOZE_MS
        save(ctx)
    }

    /**
     * A versão nova a avisar no app do servidor, ou null (atualizado, ainda
     * não verificado ou dentro do "lembrar depois"). Dispara a verificação
     * diária em segundo plano; o aviso aparece assim que houver resultado.
     */
    fun pendingNotice(ctx: Context): NuvoraUpdateCore.Release? {
        load(ctx)
        maybeCheckAsync(ctx)
        val current = installed(ctx)
        val release = latest
        return release.takeIf {
            NuvoraUpdateCore.shouldNotify(
                it, current.versionName.orEmpty(), versionCode(current),
                snoozedBuild, snoozedVersion, snoozeUntil, System.currentTimeMillis(),
            )
        }
    }

    fun json(ctx: Context, refresh: Boolean): JSONObject {
        load(ctx)
        maybeCheckAsync(ctx, force = refresh)
        // Dismissing Android's prompt doesn't always report back; don't wait on it forever.
        if (state == "confirm" && System.currentTimeMillis() - confirmSince > 10 * 60_000L) state = "idle"
        val current = installed(ctx)
        val release = latest
        val available = release != null &&
            NuvoraUpdateCore.isNewer(release, current.versionName.orEmpty(), versionCode(current))
        val dismissed = available && release != null && NuvoraUpdateCore.isSnoozed(
            release, snoozedBuild, snoozedVersion, snoozeUntil, System.currentTimeMillis(),
        )
        return JSONObject()
            .put("version", current.versionName)
            .put("versionCode", versionCode(current))
            .put("latest", release?.let {
                JSONObject()
                    .put("version", it.version)
                    .put("build", it.build)
                    .put("name", "Nuvora ${it.version}")
                    .put("notes", it.notes)
                    .put("url", it.url)
                    .put("published", "")
                    .put("apk", it.url)
                    .put("apkName", it.url.substringAfterLast('/').substringBefore('?'))
                    .put("size", 0)
            } ?: JSONObject.NULL)
            .put("available", available)
            .put("dismissed", dismissed)
            .put("checking", checking)
            // Sem erro visível quando o manifesto não responde (decisão do dono).
            .put("checkError", JSONObject.NULL)
            .put("checkedAt", checkedAt / 1000)
            .put("state", state)
            .put("error", error ?: JSONObject.NULL)
            .put("done", done)
            .put("total", total)
            // Without "Install unknown apps", Android shows a settings shortcut in the prompt instead.
            .put("allowed", ctx.packageManager.canRequestPackageInstalls())
            .put("silent", Build.VERSION.SDK_INT >= 31 &&
                ctx.packageManager.getInstallSourceInfo(ctx.packageName).installingPackageName == ctx.packageName)
    }

    private val busy get() = state == "downloading" || state == "installing"

    /** Downloads the manifest's APK and installs it; runs in the background. */
    fun installLatest(ctx: Context): String? {
        load(ctx)
        val url = latest?.url?.takeIf { it.startsWith("https://") }
            ?: return "Nenhuma atualização disponível para baixar"
        return startJob(ctx) { apk ->
            val conn = open(url, ctx)
            total = conn.contentLengthLong.coerceAtLeast(0)
            conn.inputStream.use { input ->
                apk.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                    }
                }
            }
        }
    }

    /** Installs an APK uploaded from the browser. */
    fun installUpload(ctx: Context, r: Request): String? {
        if (r.length <= 0 || r.length > 512L shl 20) return "Envie um APK de até 512 MB"
        total = r.length
        return startJob(ctx, async = false) { apk ->
            apk.outputStream().use { if (!r.bodyTo(it)) throw IOException("upload interrupted") }
            done = r.length
        }
    }

    private fun startJob(ctx: Context, async: Boolean = true, fetch: (File) -> Unit): String? {
        synchronized(this) {
            if (busy) return "Uma atualização já está em andamento"
            state = "downloading"; error = null; done = 0
        }
        val work = {
            try {
                val apk = File(ctx.cacheDir, "update.apk").also { it.delete() }
                fetch(apk)
                state = "installing"
                install(ctx, apk)
            } catch (e: Exception) {
                fail(e.message ?: e.toString())
            }
        }
        if (async) Thread(work, "updater").apply { isDaemon = true; start() } else work()
        return null
    }

    private fun fail(message: String) {
        error = message
        state = "failed"
    }

    private fun install(ctx: Context, apk: File) {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        // Android 10 leaves signingInfo empty for archives unless GET_SIGNATURES is asked for too.
        val info = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES)
            ?: throw IOException("Esse arquivo não é um app Android")
        if (info.packageName != ctx.packageName) throw IOException("Esse APK é ${info.packageName}, não o Nuvora")
        val mine = installed(ctx)
        if (versionCode(info) < versionCode(mine)) {
            throw IOException("Esse APK é uma versão mais antiga (${info.versionName}); o Android não faz downgrade")
        }
        // Android 8 has no signingInfo; GET_SIGNATURES (see installed()) gives the signers there.
        @Suppress("DEPRECATION")
        val theirs = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners ?: info.signatures else info.signatures)
            .orEmpty().map { it.toCharsString() }.toSet()
        @Suppress("DEPRECATION")
        val ours = (if (Build.VERSION.SDK_INT >= 28) mine.signingInfo?.apkContentsSigners else mine.signatures)
            .orEmpty().map { it.toCharsString() }.toSet()
        if (theirs != ours) throw IOException("Esse APK é assinado com outra chave (uma versão de depuração?), então ele não pode atualizar esta instalação")

        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("nuvora.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            // The server comes back after the update even if it doesn't start on boot.
            Config(ctx).resumeAfterUpdate = ServerService.running
            val done = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, UpdateReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(done.intentSender)
        }
        apk.delete()
    }

    // Android 8 has no signingInfo: GET_SIGNATURES gives the same signers there.
    @Suppress("DEPRECATION")
    private fun installed(ctx: Context): PackageInfo = ctx.packageManager.getPackageInfo(ctx.packageName,
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun open(url: String, ctx: Context): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "Nuvora/${installed(ctx).versionName}")
        conn.setRequestProperty("Accept", "application/octet-stream")
        if (conn.responseCode != 200) throw IOException("${conn.responseCode} de ${URL(url).host}")
        return conn
    }

    /** Result of a PackageInstaller session. */
    class UpdateReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    state = "confirm"
                    confirmSince = System.currentTimeMillis()
                    askOnPhone(ctx, confirm)
                }
                PackageInstaller.STATUS_SUCCESS -> state = "idle"
                else -> {
                    Config(ctx).resumeAfterUpdate = false
                    ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                    fail(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "O Android não instalou a atualização")
                }
            }
        }

        /**
         * Android won't let a background app open the prompt itself, so a notification does;
         * if the Nuvora screen is open, the prompt appears straight away.
         */
        private fun askOnPhone(ctx: Context, confirm: Intent) {
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(confirm)
            } catch (_: Exception) {
            }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Atualizações", NotificationManager.IMPORTANCE_HIGH))
            val tap = PendingIntent.getActivity(ctx, 0, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm.notify(
                NOTIFICATION_ID,
                Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("Atualização do Nuvora pronta")
                    .setContentText("Toque para instalar")
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }
}

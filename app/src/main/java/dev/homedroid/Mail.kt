package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * The Mail page's backend (/api/mail): setup wizard answers, the DNS records to add, health checks,
 * mail app settings and accounts for the Stalwart app. The pure parts are in [MailCore]; Stalwart
 * itself is configured by writing files the app's launcher applies (see apps.json) and by running
 * stalwart-cli inside Alpine against the server's local admin port.
 */
class Mail(private val cfg: Config, private val apps: Apps, private val alpine: Alpine) {
    private val dir get() = File(alpine.root, "var/lib/stalwart")
    private val setupDir get() = File(dir, "setup")
    private val cliLock = Any()
    private val pool = Executors.newFixedThreadPool(6) { r -> Thread(r, "mail-check").apply { isDaemon = true } }

    private val app get() = apps.catalog.firstOrNull { it.id == APP }

    fun handle(r: Request, seg: List<String>): Response {
        return try {
            when {
                r.method == "GET" && seg.isEmpty() -> Response.json(status())
                r.method == "POST" && seg == listOf("setup") -> saveSetup(r.json())
                r.method == "GET" && seg == listOf("dns") -> dns()
                r.method == "POST" && seg == listOf("check") -> check()
                r.method == "GET" && seg == listOf("clients") -> clients(r.query["user"].orEmpty())
                r.method == "GET" && seg == listOf("accounts") -> accounts()
                r.method == "POST" && seg == listOf("accounts") -> createAccount(r.json())
                r.method == "POST" && seg.size == 3 && seg[0] == "accounts" && seg[2] == "password" -> resetPassword(seg[1], r.json())
                r.method == "DELETE" && seg.size == 2 && seg[0] == "accounts" -> deleteAccount(seg[1])
                r.method == "POST" && seg == listOf("certificate") -> certificate(r.json())
                else -> Response.error(404, "Endpoint de e-mail não encontrado")
            }
        } catch (e: IllegalArgumentException) {
            Response.error(400, e.message ?: "Entrada inválida")
        } catch (e: IllegalStateException) {
            Response.error(409, e.message ?: "O servidor de e-mail não está pronto")
        }
    }

    // --- state -----------------------------------------------------------------------------------

    private fun installed() = app?.let(apps::isInstalled) == true

    private fun daemon() = ServerService.supervisor?.daemons?.firstOrNull { it.spec.name == APP }

    private fun savedSetup(): MailCore.Setup? = try {
        MailCore.setup(JSONObject(File(setupDir, "setup.json").readText()), null).getOrNull()
    } catch (_: Exception) { null }

    private fun adminUser() = File(dir, "admin-user").takeIf { it.exists() }?.readText()?.trim()
    private fun adminPassword() = File(dir, "admin-password").takeIf { it.exists() }?.readText()?.trim()

    private fun lan() = Device.localIps()

    private fun listening(port: Int, host: String = "127.0.0.1") = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 400); true }
    } catch (_: Exception) { false }

    private fun status(): JSONObject {
        val installed = installed()
        val setup = savedSetup()
        val d = daemon()
        val ready = installed && listening(MailCore.Ports.HTTP)
        val phase = when {
            !installed -> "not_installed"
            setup == null -> "needs_setup"
            ready -> "ready"
            d == null || d.state == Supervisor.State.STOPPED -> "stopped"
            else -> "starting"
        }
        val ports = listOf(
            Triple("SMTP: e-mail de outros servidores", MailCore.Ports.SMTP, "smtp"),
            Triple("Submission (STARTTLS): enviar dos apps de e-mail", MailCore.Ports.SUBMISSION, "smtp"),
            Triple("Submission sobre TLS: enviar dos apps de e-mail", MailCore.Ports.SUBMISSIONS, "smtp"),
            Triple("IMAP sobre TLS: ler e-mail nos apps", MailCore.Ports.IMAPS, "imap"),
            Triple("Administração web, JMAP e configuração automática (HTTP simples)", MailCore.Ports.HTTP, "http"),
        ).map { (name, port, proto) ->
            JSONObject().put("name", name).put("protocol", proto).put("local", port)
                .put("public", MailCore.Ports.PUBLIC.getValue(port)).put("listening", installed && listening(port))
        }
        val ip = lan().firstOrNull()
        return JSONObject()
            .put("installed", installed).put("enabled", app?.let { !cfg.isDisabled(it.id) } ?: false)
            .put("phase", phase)
            .put("state", d?.state?.name?.lowercase() ?: "stopped")
            .put("version", File(alpine.root, "usr/local/share/stalwart.version").takeIf { it.exists() }?.readText()?.trim()?.substringBefore('/') ?: JSONObject.NULL)
            .put("setup", setup?.toJson() ?: JSONObject.NULL)
            .put("admin", adminPassword()?.let { pw ->
                JSONObject().put("user", adminUser()).put("password", pw).put("url", ip?.let { "http://$it:${MailCore.Ports.HTTP}/admin" } ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
            .put("ports", JSONArray(ports))
            .put("lan", JSONArray(lan()))
            .put("modes", modes())
            .put("limits", limits())
            .put("log", JSONArray(d?.log?.tail(30).orEmpty()))
    }

    private fun modes() = JSONArray(listOf(
        JSONObject().put("id", MailCore.MODE_DIRECT).put("title", "Direto da internet da minha casa")
            .put("summary", "Os outros servidores de e-mail conectam ao seu celular pelo roteador. Você redireciona as portas para o celular e sua operadora precisa permitir.")
            .put("needs", JSONArray(listOf(
                "Redirecionamento de portas do roteador: 25 para ${MailCore.Ports.SMTP}, 465 para ${MailCore.Ports.SUBMISSIONS}, 587 para ${MailCore.Ports.SUBMISSION}, 993 para ${MailCore.Ports.IMAPS}",
                "Um endereço IP público (sem NAT de operadora), fixo ou mantido atualizado com DNS dinâmico",
                "Porta 25 aberta nos dois sentidos. A maioria das operadoras domésticas a bloqueia.",
            ))),
        JSONObject().put("id", MailCore.MODE_RELAY).put("title", "Enviar por um relay (smarthost)")
            .put("summary", "O e-mail recebido ainda precisa do seu roteador, mas todo o e-mail enviado passa pelo servidor SMTP de um provedor, o que evita a porta 25 bloqueada e a maioria dos problemas com filtro de spam.")
            .put("needs", JSONArray(listOf(
                "Uma conta em um serviço SMTP: servidor, porta, nome de usuário e senha",
                "O valor de include do SPF que o provedor informar (como spf.provider.com)",
                "Redirecionamento de portas para o e-mail recebido, como na entrega direta",
            ))),
        JSONObject().put("id", MailCore.MODE_RECEIVE_ONLY).put("title", "Só receber, por um servidor pequeno (VPS)")
            .put("summary", "Um servidor barato com endereço público recebe e-mail na porta 25 e encaminha para o celular por um link privado, como Tailscale ou um túnel SSH. Nada precisa ser aberto em casa.")
            .put("needs", JSONArray(listOf(
                "Uma VPS (ou qualquer máquina com endereço público) que encaminha a porta 25 dela para a porta ${MailCore.Ports.SMTP} do celular",
                "O endereço público da VPS como endereço do servidor de e-mail, e o nome dela como nome do host",
                "Um relay também, se você quiser enviar e-mail",
            ))),
    ))

    private fun limits() = JSONArray(listOf(
        "A maioria das operadoras de internet doméstica bloqueia a porta 25. Se bloquearem, a entrega direta não funciona: use um relay para enviar e uma VPS para receber.",
        "Celulares atrás de NAT de operadora (muitas conexões móveis e algumas domésticas) não têm endereço público. Nada consegue alcançá-los de fora sem uma VPS ou um túnel.",
        "O DNS reverso (o registro PTR do seu IP) é definido pela sua operadora, não por você. Sem um que combine com o nome do seu servidor de e-mail, os grandes provedores costumam mandar seu e-mail para o spam.",
        "Um IP doméstico costuma estar em listas de spam. Mesmo com tudo perfeito, e-mails para Gmail, Outlook e outros podem cair no spam. Um relay é a solução confiável.",
        "O e-mail só é recebido enquanto o celular está ligado, carregado e conectado. Os outros servidores tentam por alguns dias, depois desistem e devolvem o e-mail.",
        "Nada aqui tem backup por conta própria. Copie os dados de e-mail para fora do celular com regularidade (veja o guia).",
        "O certificado é autoassinado até você instalar um de verdade. Os apps de e-mail pedem para aceitar uma vez.",
    ).map { JSONObject().put("text", it) })

    // --- setup -----------------------------------------------------------------------------------

    private fun saveSetup(body: JSONObject): Response {
        if (!installed()) return Response.error(409, "Instale primeiro o servidor de e-mail (Stalwart) em Módulos")
        val s = MailCore.setup(body, savedSetup()).getOrElse { return Response.error(400, it.message ?: "Configuração inválida") }
        synchronized(cliLock) {
            setupDir.mkdirs()
            val first = !File(dir, "etc/config.json").exists()
            write(File(setupDir, "setup.json"), s.toJson(maskSecrets = false).toString())
            write(File(setupDir, "plan.ndjson"), MailCore.plan(s))
            // The first start reads this; once the server has its database it is ignored.
            write(File(setupDir, "bootstrap.json"), MailCore.bootstrap(s).toString())
            Jobs.line("E-mail: configurações salvas para ${s.domain}" + if (first) "; o servidor de e-mail está criando o banco de dados dele" else "; aplicando")
            // On the very first setup the launcher is waiting for the files; later it needs a restart.
            if (!first) daemon()?.restart()
        }
        return Response.json(status())
    }

    private fun write(f: File, text: String) {
        f.writeText(text)
        f.setReadable(false, false); f.setReadable(true, true); f.setWritable(true, true)
    }

    // --- DNS ---------------------------------------------------------------------------------------

    private fun dkimKeys(s: MailCore.Setup): List<MailCore.DkimKey> = try {
        domainZone(s.domain)?.let(MailCore::parseDkim).orEmpty()
    } catch (_: Exception) { emptyList() }

    private fun domainZone(domain: String): String? {
        if (!listening(MailCore.Ports.HTTP)) return null
        val ids = jsonLines(cli(listOf("query", "Domain", "--json", "--fields", "name")))
        val id = ids.firstOrNull { it.optString("name") == domain }?.optString("id") ?: return null
        return jsonLines(cli(listOf("get", "Domain", id, "--json"))).firstOrNull()?.optString("dnsZoneFile")
    }

    private fun dns(): Response {
        val s = savedSetup() ?: return Response.error(409, "Responda às perguntas de configuração primeiro")
        val keys = dkimKeys(s)
        val records = MailCore.dnsRecords(s, keys)
        return Response.json(JSONObject()
            .put("domain", s.domain).put("hostname", s.hostname)
            .put("dkimReady", keys.isNotEmpty())
            .put("records", JSONArray(records.map { it.toJson() }))
            .put("zone", records.filter { !it.pending && it.group != "optional" }.joinToString("\n") { it.zoneLine() })
            .put("groups", JSONArray(listOf(
                JSONObject().put("id", "essential").put("title", "Necessário para receber e-mail"),
                JSONObject().put("id", "authentication").put("title", "Necessário para seu e-mail não ser tratado como spam"),
                JSONObject().put("id", "optional").put("title", "Opcional"),
            ))))
    }

    // --- health checks -----------------------------------------------------------------------------

    private class Check(val id: String, val group: String, val title: String, val status: String, val detail: String, val fix: String = "") {
        fun json() = JSONObject().put("id", id).put("group", group).put("title", title).put("status", status).put("detail", detail).put("fix", fix)
    }

    private fun check(): Response {
        val s = savedSetup() ?: return Response.error(409, "Responda às perguntas de configuração primeiro")
        val out = mutableListOf<Check>()
        val d = daemon()
        val running = listening(MailCore.Ports.HTTP)
        out += if (running) Check("server", "server", "O servidor de e-mail está em execução", "ok", "O Stalwart responde na porta ${MailCore.Ports.HTTP}.")
        else Check("server", "server", "O servidor de e-mail está em execução", "fail",
            if (d == null) "O servidor não está em execução." else "O Stalwart ainda não está respondendo (${d.state.name.lowercase()}). A primeira inicialização leva um ou dois minutos.",
            "Confira se o servidor foi iniciado no app Nuvora e se o módulo do servidor de e-mail está ligado. Veja o registro dele para achar erros.")
        for ((port, name) in listOf(MailCore.Ports.SMTP to "SMTP", MailCore.Ports.SUBMISSION to "Submission", MailCore.Ports.SUBMISSIONS to "Submission sobre TLS", MailCore.Ports.IMAPS to "IMAP sobre TLS")) {
            val up = listening(port)
            out += Check("port-$port", "ports", "$name na porta $port (pública ${MailCore.Ports.PUBLIC.getValue(port)})", if (up) "ok" else "fail",
                if (up) "Escutando no celular." else "Nada está escutando.", if (up) "" else "Aguarde o servidor terminar de iniciar, ou veja o registro dele.")
        }
        val tasks = mutableListOf<Callable<List<Check>>>()
        tasks += Callable { tlsCheck(s) }
        tasks += Callable { networkChecks(s) }
        tasks += Callable { dnsChecks(s) }
        for (f in pool.invokeAll(tasks, 40, TimeUnit.SECONDS)) {
            try { out += f.get() } catch (_: Exception) { }
        }
        val counts = out.groupingBy { it.status }.eachCount()
        return Response.json(JSONObject()
            .put("checks", JSONArray(out.map { it.json() }))
            .put("summary", JSONObject().put("ok", counts["ok"] ?: 0).put("warn", counts["warn"] ?: 0).put("fail", counts["fail"] ?: 0))
            .put("note", "Estas verificações rodam a partir do celular. Se a internet consegue alcançá-lo só dá para testar de fora: envie uma mensagem para este domínio da caixa de outro provedor."))
    }

    // Trusting every certificate is deliberate: only the certificate is read, to show its details; no data is sent.
    @android.annotation.SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
    private fun tlsCheck(s: MailCore.Setup): List<Check> {
        val title = "Certificado TLS"
        if (!listening(MailCore.Ports.IMAPS)) return listOf(Check("tls", "tls", title, "fail", "O servidor não está respondendo, então o certificado não pode ser lido."))
        return try {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), null) }
            // Only the certificate is read; nothing is sent over this connection.
            val cert = (ctx.socketFactory.createSocket("127.0.0.1", MailCore.Ports.IMAPS) as SSLSocket).use { sock ->
                sock.soTimeout = 4000
                val params = sock.sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(s.hostname))
                sock.sslParameters = params
                sock.startHandshake()
                sock.session.peerCertificates.first() as X509Certificate
            }
            val self = cert.subjectX500Principal == cert.issuerX500Principal
            val expired = cert.notAfter.time < System.currentTimeMillis()
            val names = cert.subjectAlternativeNames.orEmpty().mapNotNull { it.getOrNull(1) as? String }
            val matches = names.any { n -> n.equals(s.hostname, true) || n.startsWith("*.") && s.hostname.endsWith(n.drop(1)) }
            val until = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cert.notAfter)
            listOf(when {
                expired -> Check("tls", "tls", title, "fail", "O certificado venceu em $until.", "Instale um certificado novo pelo formulário de certificado da página de E-mail.")
                self -> Check("tls", "tls", title, "warn", "Autoassinado. Os apps de e-mail vão pedir para você confiar nele, e os outros servidores de e-mail não conseguem verificá-lo (a maioria aceita).",
                    "Para um certificado confiável, obtenha um para ${s.hostname} em outro lugar (por exemplo, com um desafio DNS) e instale pelo formulário de certificado.")
                !matches -> Check("tls", "tls", title, "warn", "O certificado não é emitido para ${s.hostname} (ele cobre ${names.joinToString().ifEmpty { "outros nomes" }}).", "Instale um para ${s.hostname}.")
                else -> Check("tls", "tls", title, "ok", "Emitido para ${s.hostname}, válido até $until.")
            })
        } catch (e: Exception) {
            listOf(Check("tls", "tls", title, "fail", "Couldn't read the certificate: ${e.message}"))
        }
    }

    private fun networkChecks(s: MailCore.Setup): List<Check> {
        val out = mutableListOf<Check>()
        // Outbound port 25: needed to send directly to other servers.
        if (s.mode == MailCore.MODE_DIRECT) {
            val open = try { Socket().use { it.connect(InetSocketAddress("gmail-smtp-in.l.google.com", 25), 5000); true } } catch (_: Exception) { false }
            out += if (open) Check("out25", "network", "Enviando direto (porta 25 de saída)", "ok", "Esta conexão consegue alcançar outros servidores de e-mail na porta 25.")
            else Check("out25", "network", "Enviando direto (porta 25 de saída)", "fail", "A porta 25 está bloqueada ou inalcançável daqui. A maioria das operadoras domésticas faz isso.",
                "Use \"Enviar por um relay\" na configuração. Receber e-mail ainda pode funcionar.")
        }
        s.relay?.let { r ->
            val up = try { Socket().use { it.connect(InetSocketAddress(r.host, r.port), 5000); true } } catch (_: Exception) { false }
            out += if (up) Check("relay", "network", "Relay ${r.host}:${r.port}", "ok", "O servidor do relay responde.")
            else Check("relay", "network", "Relay ${r.host}:${r.port}", "fail", "Não foi possível conectar ao relay.", "Confira o nome e a porta do servidor. Algumas redes bloqueiam a porta 587; tente 2525 ou 465, se seu provedor oferecer.")
        }
        val ip = publicIp()
        if (ip == null) {
            out += Check("public-ip", "network", "Endereço público", "warn", "Não foi possível descobrir seu endereço IP público (sem internet?).")
            return out
        }
        out += Check("public-ip", "network", "Endereço público", "info", "A internet vê a conexão deste celular como $ip.",
            "Se o endereço WAN do seu roteador for diferente de $ip (ou começar com 100.64 a 100.127), sua operadora compartilha endereços entre clientes (CGNAT) e o e-mail recebido não consegue chegar até você.")
        val hostIps = dohAnswers(s.hostname, "A").orEmpty().map { it.trim() }.filter(MailCore::isIpv4)
        out += when {
            hostIps.isEmpty() && s.mode != MailCore.MODE_RECEIVE_ONLY -> Check("host-ip", "network", "${s.hostname} aponta para esta conexão", "fail", "${s.hostname} ainda não tem endereço no DNS.", "Adicione o registro de endereço da lista de DNS.")
            s.mode == MailCore.MODE_RECEIVE_ONLY -> Check("host-ip", "network", "Endereço de ${s.hostname}", "info", "No modo só receber, ${s.hostname} deve levar à sua VPS: ${hostIps.joinToString().ifEmpty { "ainda não encontrado" }}.")
            ip in hostIps -> Check("host-ip", "network", "${s.hostname} aponta para esta conexão", "ok", "${s.hostname} leva a $ip.")
            else -> Check("host-ip", "network", "${s.hostname} aponta para esta conexão", "fail", "${s.hostname} leva a ${hostIps.joinToString()}, mas esta conexão é $ip.", "Atualize o registro de endereço, ou seu serviço de DNS dinâmico, para $ip.")
        }
        if (s.mode == MailCore.MODE_DIRECT) {
            val ptr = dohAnswers(ip.split('.').reversed().joinToString(".") + ".in-addr.arpa", "PTR").orEmpty().map { it.trim().removeSuffix(".").lowercase() }
            out += when {
                ptr.isEmpty() -> Check("ptr", "network", "DNS reverso (PTR) de $ip", "warn", "Nenhum DNS reverso está definido. Grandes provedores de e-mail podem rejeitar seu e-mail ou jogá-lo no spam.", "Peça à sua operadora para definir o registro PTR de $ip como ${s.hostname}. Só ela pode.")
                s.hostname in ptr -> Check("ptr", "network", "DNS reverso (PTR) de $ip", "ok", "$ip se chama ${s.hostname}.")
                else -> Check("ptr", "network", "DNS reverso (PTR) de $ip", "warn", "$ip se chama ${ptr.joinToString()}, não ${s.hostname}.", "Peça à sua operadora para defini-lo como ${s.hostname}.")
            }
        }
        return out
    }

    private fun dnsChecks(s: MailCore.Setup): List<Check> {
        val records = MailCore.dnsRecords(s, dkimKeys(s))
        val futures = records.map { rec ->
            rec to pool.submit<List<String>?> { dohAnswers(rec.name, rec.type) }
        }
        return futures.map { (rec, f) ->
            val group = "dns"
            val title = "${rec.type} ${rec.name}"
            val optional = rec.group == "optional"
            if (rec.pending) return@map Check("dns-${rec.id}", group, title, if (optional) "info" else "warn", "Ainda não está pronto: ${rec.note}")
            val answers = try { f.get(15, TimeUnit.SECONDS) } catch (_: Exception) { null }
                ?: return@map Check("dns-${rec.id}", group, title, "warn", "Não foi possível consultar isto (sem internet, ou o serviço de DNS não respondeu).")
            when (val state = MailCore.compare(rec, answers)) {
                "ok" -> Check("dns-${rec.id}", group, title, "ok", "Encontrado, e confere.")
                "missing" -> Check("dns-${rec.id}", group, title, if (optional) "info" else "fail", MailCore.hintFor(rec, state), if (optional) "" else "Adicione o registro da lista de DNS.")
                else -> Check("dns-${rec.id}", group, title, "warn", MailCore.hintFor(rec, state), "Compare com o registro sugerido.")
            }
        }
    }

    private fun publicIp(): String? {
        for (url in DdnsCore.IPV4_SOURCES) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 4000
                val text = c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                DdnsCore.parseIp(text, v6 = false)?.let { return it }
            } catch (_: Exception) { }
        }
        return null
    }

    /**
     * Answers for [name] as public DNS sees them, through DNS over HTTPS; null if no service answered,
     * empty if the name or record doesn't exist.
     */
    private fun dohAnswers(name: String, type: String): List<String>? {
        val code = mapOf("A" to 1, "NS" to 2, "CNAME" to 5, "PTR" to 12, "MX" to 15, "TXT" to 16, "AAAA" to 28, "SRV" to 33).getValue(type)
        for (base in listOf("https://cloudflare-dns.com/dns-query", "https://dns.google/resolve")) {
            try {
                val c = URL("$base?name=${URLEncoder.encode(name, "UTF-8")}&type=$type").openConnection() as HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 5000
                c.setRequestProperty("Accept", "application/dns-json")
                if (c.responseCode != 200) continue
                val j = JSONObject(c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
                val answers = j.optJSONArray("Answer") ?: return emptyList()
                return (0 until answers.length()).map { answers.getJSONObject(it) }.filter { it.optInt("type") == code }.map { it.getString("data") }
            } catch (_: Exception) { }
        }
        return null
    }

    // --- mail app settings -------------------------------------------------------------------------------

    private fun clients(user: String): Response {
        val s = savedSetup() ?: return Response.error(409, "Responda às perguntas de configuração primeiro")
        val name = if ('@' in user) user.substringBefore('@') else user
        val email = (MailCore.accountName(name) ?: "you") + "@" + s.domain
        return Response.json(MailCore.clientSettings(s, email, lan().firstOrNull()))
    }

    // --- accounts ----------------------------------------------------------------------------------------------

    /** Runs stalwart-cli against the local server as the admin; the output lines. */
    private fun cli(args: List<String>): List<String> {
        val pw = adminPassword() ?: throw IllegalStateException("O servidor de e-mail ainda não terminou a primeira inicialização")
        val user = adminUser().orEmpty()
        if (!listening(MailCore.Ports.HTTP)) throw IllegalStateException("O servidor de e-mail não está em execução")
        val out = mutableListOf<String>()
        val script = "exec stalwart-cli --no-color " + args.joinToString(" ", transform = MailCore::shellQuote)
        val rc = synchronized(cliLock) {
            alpine.run(script, { out += it }, mapOf("STALWART_URL" to "http://127.0.0.1:${MailCore.Ports.HTTP}", "STALWART_USER" to user, "STALWART_PASSWORD" to pw))
        }
        if (rc != 0) throw IllegalStateException(out.lastOrNull { it.isNotBlank() }?.removePrefix("error: ") ?: "O servidor de e-mail recusou a solicitação")
        return out
    }

    private fun jsonLines(lines: List<String>) = lines.filter { it.startsWith("{") }.mapNotNull { try { JSONObject(it) } catch (_: Exception) { null } }

    private fun accountRows(): List<JSONObject> = jsonLines(cli(listOf("query", "Account", "--json", "--fields", "name,emailAddress")))

    private fun accounts(): Response {
        if (!listening(MailCore.Ports.HTTP)) return Response.error(409, "O servidor de e-mail não está em execução")
        val admin = adminUser()
        val rows = accountRows().map {
            JSONObject().put("id", it.optString("id")).put("name", it.optString("name")).put("email", it.optString("emailAddress"))
                .put("admin", it.optString("emailAddress") == admin)
        }
        return Response.json(JSONObject().put("accounts", JSONArray(rows)))
    }

    private fun createAccount(body: JSONObject): Response {
        val s = savedSetup() ?: return Response.error(409, "Responda às perguntas de configuração primeiro")
        val name = MailCore.accountName(body.optString("name")) ?: return Response.error(400, "Use letras, dígitos, pontos, hífens ou sublinhados no nome, como alice")
        val given = body.optString("password")
        if (given.isNotEmpty() && !MailCore.validPassword(given)) return Response.error(400, "A senha precisa ter de 8 a 128 caracteres")
        val password = given.ifEmpty { MailCore.generatePassword() }
        val domainId = jsonLines(cli(listOf("query", "Domain", "--json", "--fields", "name"))).firstOrNull { it.optString("name") == s.domain }?.optString("id")
            ?: return Response.error(409, "O domínio ${s.domain} ainda não está no servidor de e-mail; aguarde ele terminar de iniciar")
        val account = JSONObject().put("@type", "User").put("name", name).put("domainId", domainId)
            .put("credentials", JSONObject().put("0", JSONObject().put("@type", "Password").put("secret", password)))
        val out = cli(listOf("create", "Account", "--json", account.toString()))
        val id = out.firstNotNullOfOrNull { Regex("Created Account (\\S+)").find(it)?.groupValues?.get(1) }
        return Response.json(JSONObject().put("id", id ?: JSONObject.NULL).put("email", "$name@${s.domain}").put("password", password)
            .put("generated", given.isEmpty()))
    }

    private fun resetPassword(id: String, body: JSONObject): Response {
        if (!Regex("[A-Za-z0-9]{1,32}").matches(id)) return Response.error(400, "Conta inválida")
        val given = body.optString("password")
        if (given.isNotEmpty() && !MailCore.validPassword(given)) return Response.error(400, "A senha precisa ter de 8 a 128 caracteres")
        val password = given.ifEmpty { MailCore.generatePassword() }
        cli(listOf("update", "Account", id, "--json", JSONObject().put("credentials", JSONObject().put("0", JSONObject().put("@type", "Password").put("secret", password))).toString()))
        return Response.json(JSONObject().put("password", password).put("generated", given.isEmpty()))
    }

    private fun deleteAccount(id: String): Response {
        if (!Regex("[A-Za-z0-9]{1,32}").matches(id)) return Response.error(400, "Conta inválida")
        val row = accountRows().firstOrNull { it.optString("id") == id } ?: return Response.error(404, "Conta não encontrada")
        if (row.optString("emailAddress") == adminUser()) return Response.error(409, "A conta de administrador não pode ser apagada aqui")
        cli(listOf("delete", "Account", "--ids", id))
        return Response.ok()
    }

    // --- certificate -----------------------------------------------------------------------------------------------

    private fun certificate(body: JSONObject): Response {
        val (cert, key) = MailCore.certificate(body).getOrElse { return Response.error(400, it.message ?: "Certificado inválido") }
        val f = File(setupDir, "certificate.json")
        try {
            setupDir.mkdirs()
            write(f, JSONObject().put("certificate", JSONObject().put("@type", "Text").put("value", cert))
                .put("privateKey", JSONObject().put("@type", "Text").put("secret", key)).toString())
            val before = jsonLines(cli(listOf("query", "Certificate", "--json"))).map { it.optString("id") }
            val out = cli(listOf("create", "Certificate", "--file", "/var/lib/stalwart/setup/certificate.json"))
            val id = out.firstNotNullOfOrNull { Regex("Created Certificate (\\S+)").find(it)?.groupValues?.get(1) }
                ?: return Response.error(502, "O servidor de e-mail não informou o certificado novo")
            cli(listOf("update", "SystemSettings", "--json", JSONObject().put("defaultCertificateId", id).toString()))
            if (before.isNotEmpty()) runCatching { cli(listOf("delete", "Certificate", "--ids", before.joinToString(","))) }
        } finally { f.delete() }
        // Listeners pick the certificate up on a restart.
        daemon()?.restart()
        return Response.ok()
    }

    companion object {
        private const val APP = "stalwart"
    }
}

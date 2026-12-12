package dev.homedroid

/** Stable JSON names for the shared Path-based icon system (no duplicate drawables), with search keywords. */
object MacroIcons {
    class Entry(val name: String, val icon: Icon, val keywords: String)
    private fun e(name: String, icon: Icon, keywords: String = "") = Entry(name, icon, keywords)
    val list = listOf(
        e("mic", Icon.Mic, "microphone audio record voice microfone audio gravar voz"), e("mic-off", Icon.MicOff, "mute microphone silent mudo microfone silencioso"),
        e("camera", Icon.Camera, "photo picture webcam foto imagem webcam"), e("video", Icon.Video, "film movie record stream filme gravar transmissao"),
        e("image", Icon.Image, "picture photo gallery imagem foto galeria"), e("headphones", Icon.Headphones, "audio listen music fone audio ouvir musica"),
        e("volume-up", Icon.VolumeUp, "louder sound speaker mais alto som alto-falante"), e("volume-down", Icon.VolumeDown, "quieter sound speaker mais baixo som alto-falante"),
        e("volume-mute", Icon.VolumeMute, "silent sound off mudo som desligado"), e("music", Icon.Music, "song note audio musica cancao audio"),
        e("play", Icon.Play, "start media iniciar reproduzir midia"), e("pause", Icon.Pause, "media hold pausar midia"), e("stop", Icon.Stop, "media end square parar midia fim quadrado"),
        e("next", Icon.Next, "skip forward track proxima avancar faixa"), e("previous", Icon.Previous, "back rewind track anterior voltar faixa"),
        e("lock", Icon.Lock, "secure private cadeado seguro privado"), e("key", Icon.Key, "password secret chave senha segredo"), e("fingerprint", Icon.Fingerprint, "biometric identity digital biometria identidade"),
        e("shield", Icon.Shield, "security protect escudo seguranca proteger"), e("screenshot", Icon.Screenshot, "capture screen snip captura tela print"),
        e("browser", Icon.Globe, "web internet chrome firefox navegador web internet"), e("terminal", Icon.Terminal, "console shell command cli console shell comando"),
        e("code", Icon.Code, "develop programming codigo desenvolver programacao"), e("folder", Icon.Folder, "directory files open pasta diretorio arquivos abrir"),
        e("copy", Icon.Copy, "duplicate clipboard copiar duplicar"), e("paste", Icon.Paste, "clipboard insert colar inserir"),
        e("undo", Icon.Undo, "back revert desfazer voltar"), e("redo", Icon.Redo, "forward repeat refazer avancar repetir"), e("edit", Icon.Edit, "pencil write change editar lapis escrever alterar"),
        e("home", Icon.Home, "house start casa inicio"), e("light", Icon.Light, "lamp bulb idea luz lampada ideia"), e("sun", Icon.Sun, "bright day weather sol brilho dia clima"),
        e("moon", Icon.Moon, "night dark sleep lua noite escuro dormir"), e("power", Icon.Power, "shutdown off on energia desligar ligar"), e("bolt", Icon.Bolt, "lightning flash energy fast raio energia rapido"),
        e("plus", Icon.Plus, "add new mais adicionar novo"), e("minus", Icon.Minus, "remove subtract menos remover subtrair"), e("check", Icon.Check, "done ok tick yes pronto ok sim confirmar"),
        e("close", Icon.Close, "cancel x no fechar cancelar nao"), e("keyboard", Icon.Keyboard, "type keys teclado digitar teclas"), e("mouse", Icon.Mouse, "click pointer clique ponteiro"),
        e("gamepad", Icon.Gamepad, "game controller play jogo controle jogar"), e("heart", Icon.Heart, "love like favorite coracao amor favorito"), e("star", Icon.Sparkle, "sparkle favorite magic estrela brilho favorito magia"),
        e("favorite", Icon.Star, "star rating bookmark favorito estrela marcador"), e("search", Icon.Search, "find magnify zoom buscar encontrar lupa zoom"), e("settings", Icon.Settings, "gear options preferences configuracoes engrenagem opcoes preferencias"),
        e("tune", Icon.Tune, "sliders adjust mixer equalizer ajustar controles mixer equalizador"), e("refresh", Icon.Refresh, "reload sync update atualizar recarregar sincronizar"),
        e("download", Icon.Download, "save get baixar salvar"), e("share", Icon.Share, "send export compartilhar enviar exportar"), e("link", Icon.Link, "url chain url corrente"),
        e("clock", Icon.Clock, "time timer watch relogio horario temporizador"), e("calendar", Icon.Calendar, "date schedule event calendario data agenda evento"), e("bell", Icon.Bell, "notification alarm alert sino notificacao alarme alerta"),
        e("mail", Icon.Mail, "email letter message email carta mensagem"), e("chat", Icon.Chat, "message talk discord slack comment conversa mensagem falar comentario"),
        e("phone", Icon.Phone, "mobile call celular telefone chamada"), e("computer", Icon.Dock, "pc desktop monitor screen computador pc monitor tela"), e("server", Icon.Server, "host nas rack servidor"),
        e("cloud", Icon.Cloud, "sync online weather nuvem sincronizar online clima"), e("wifi", Icon.Wifi, "wireless network signal sem fio rede sinal"), e("network", Icon.Network, "lan traffic rede trafego"),
        e("plug", Icon.Plug, "power socket tomada energia"), e("battery", Icon.Battery, "charge energy bateria carga energia"), e("cpu", Icon.Cpu, "processor chip processador chip"),
        e("memory", Icon.Memory, "ram memoria ram"), e("storage", Icon.Storage, "disk drive database armazenamento disco banco"), e("thermometer", Icon.Thermometer, "temperature heat termometro temperatura calor"),
        e("eye", Icon.Eye, "view show visible olho ver mostrar visivel"), e("info", Icon.Info, "help about informacao ajuda sobre"), e("warning", Icon.Warning, "caution danger triangle aviso cuidado perigo triangulo"),
        e("alert", Icon.Alert, "error problem exclamation alerta erro problema exclamacao"), e("trash", Icon.Trash, "delete bin remove lixeira apagar remover"), e("bookmark", Icon.Bookmark, "save tag marcador salvar etiqueta"),
        e("flag", Icon.Flag, "mark report bandeira marcar relatar"), e("pin", Icon.Pin, "location map place alfinete local mapa lugar"), e("cart", Icon.Cart, "shop buy store carrinho comprar loja"),
        e("gift", Icon.Gift, "present reward presente recompensa"), e("swatch", Icon.Swatch, "palette color paint theme paleta cor tinta tema"), e("contrast", Icon.Contrast, "theme dark light contraste tema escuro claro"),
        e("apps", Icon.Apps, "grid launcher windows aplicativos grade"), e("grid", Icon.Keypad, "keypad deck macro grade teclado deck macro"), e("page", Icon.Layers, "layers stack pagina camadas pilha"),
        e("nodes", Icon.Nodes, "graph connect share nos grafo conectar compartilhar"), e("logs", Icon.Logs, "list text lines registros lista texto linhas"), e("open", Icon.OpenExternal, "launch external abrir lancar externo"),
        e("back", Icon.Undo, "return previous voltar anterior"),
    )
    val all = linkedMapOf<String, Icon>().apply { list.forEach { put(it.name, it.icon) } }
    fun get(name: String): Icon = all[name] ?: Icon.Keypad
    /** Case-insensitive match of every word of [query] against the name or keywords; blank lists everything. */
    fun search(query: String): List<Entry> {
        val words = query.lowercase().split(' ', '-').filter { it.isNotBlank() }
        return list.filter { en -> words.all { w -> en.name.contains(w) || en.keywords.contains(w) } }
    }
}

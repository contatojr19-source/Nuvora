package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** The portable v1 model. Validation is strict about types, bounds, IDs and local links. */
object MacroPadsCore {
    val kinds = listOf("hotkey", "key", "text", "media", "open", "launch", "command", "mouse", "sequence", "page", "profile", "back", "http")
    val mediaKeys = listOf("play_pause", "next", "previous", "stop", "volume_up", "volume_down", "mute")
    val localKinds = setOf("page", "profile", "back", "http")
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")
    private val namedKeys = setOf("ctrl", "shift", "alt", "meta", "enter", "tab", "escape", "space", "backspace", "delete", "up", "down", "left", "right", "home", "end", "pageup", "pagedown", "printscreen")
    fun key(value: String) = value in namedKeys || Regex("f([1-9]|1[0-9]|2[0-4])").matches(value) ||
        value.codePointCount(0, value.length) == 1 && !Character.isISOControl(value.codePointAt(0)) && value.codePointAt(0) !in 0xD800..0xDFFF
    private fun string(o: JSONObject, k: String, max: Int, empty: Boolean = false): String {
        val v = o.opt(k)
        require(v is String && v.length <= max && (empty || v.isNotBlank())) { "$k deve ter de ${if (empty) "0" else "1"} a $max caracteres" }
        return v
    }
    private fun integer(o: JSONObject, k: String, range: IntRange, default: Int? = null): Int {
        if (!o.has(k) && default != null) return default
        val n = o.opt(k)
        require(n is Number && n.toDouble().isFinite() && n.toDouble() == n.toInt().toDouble() && n.toInt() in range) { "$k deve ser de ${range.first} a ${range.last}" }
        return n.toInt()
    }
    private fun optionalString(o: JSONObject, k: String, max: Int) { if (o.has(k) && !o.isNull(k)) string(o, k, max, true) }
    private fun bool(o: JSONObject, k: String) { if (o.has(k)) require(o.opt(k) is Boolean) { "$k deve ser true ou false" } }
    private fun id(o: JSONObject, k: String): String = string(o, k, 64).also { require(idPattern.matches(it)) { "$k inválido" } }
    private fun target(o: JSONObject) { if (o.has("computer") && !o.isNull("computer")) id(o, "computer") }
    fun httpUrl(value: String): URI = try { URI(value) } catch (_: java.net.URISyntaxException) {
        throw IllegalArgumentException("Use uma URL HTTP ou HTTPS válida")
    }.also {
        require(it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() && it.userInfo == null) { "Use uma URL http ou https sem credenciais embutidas" }
    }
    fun validateAction(a: JSONObject, depth: Int = 0) {
        require(depth <= 3) { "As sequências podem ser aninhadas em no máximo três níveis" }
        target(a)
        integer(a, "delayMs", 0..10_000, 0)
        when (string(a, "kind", 16)) {
            "hotkey" -> {
                val keys = a.getJSONArray("keys")
                require(keys.length() in 1..8) { "Use de 1 a 8 teclas" }
                val unique = HashSet<String>()
                for (i in 0 until keys.length()) require(keys.get(i) is String && key(keys.getString(i)) && unique.add(keys.getString(i))) { "Tecla de atalho inválida ou repetida" }
            }
            "key" -> { require(key(string(a, "key", 32))) { "Tecla desconhecida" }; integer(a, "repeat", 1..100, 1) }
            "text" -> string(a, "text", 8192, true)
            "media" -> require(string(a, "key", 32) in mediaKeys) { "Tecla de mídia desconhecida" }
            "open" -> string(a, "target", 2048)
            "launch" -> {
                string(a, "path", 2048)
                if (a.has("args")) { val args = a.getJSONArray("args"); require(args.length() <= 32); for (i in 0 until args.length()) require(args.get(i) is String && args.getString(i).length <= 2048) }
            }
            "command" -> { string(a, "command", 8192); bool(a, "shell") }
            "mouse" -> when (string(a, "action", 16)) {
                "click", "right_click" -> Unit
                "move" -> { integer(a, "x", -100000..100000); integer(a, "y", -100000..100000) }
                "scroll" -> integer(a, "dy", -10000..10000)
                else -> errorArgument("Ação de mouse desconhecida")
            }
            "sequence" -> {
                val steps = a.getJSONArray("steps")
                require(steps.length() in 1..32) { "Use de 1 a 32 etapas na sequência" }
                var count = 0
                fun countSteps(obj: JSONObject) { count++; require(count <= 64) { "A sequência é grande demais" }; if (obj.optString("kind") == "sequence") { val s = obj.getJSONArray("steps"); for (i in 0 until s.length()) countSteps(s.getJSONObject(i)) } }
                // Validate depth before counting so malicious deeply nested input cannot recurse unboundedly.
                for (i in 0 until steps.length()) {
                    val step = steps.getJSONObject(i)
                    require(step.optString("kind") !in localKinds && (!step.has("computer") || step.isNull("computer"))) { "As etapas da sequência devem ser ações de computador no mesmo computador" }
                    validateAction(step, depth + 1)
                }
                countSteps(a)
            }
            "page" -> id(a, "page")
            "profile" -> id(a, "profile")
            "back" -> Unit
            "http" -> {
                require(string(a, "method", 8) in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")) { "Método HTTP desconhecido" }
                httpUrl(string(a, "url", 2048)); optionalString(a, "body", 65536)
            }
            else -> errorArgument("Tipo de ação desconhecido")
        }
    }
    private fun errorArgument(message: String): Nothing = throw IllegalArgumentException(message)
    private fun appearance(o: JSONObject, required: Boolean, exists: (String, String) -> Boolean = { _, _ -> true }) {
        if (required || o.has("label")) string(o, "label", 80, true)
        optionalString(o, "icon", 40); optionalString(o, "emoji", 32)
        for (k in listOf("color", "textColor")) if (o.has(k)) require(Regex("#[0-9a-fA-F]{6}").matches(string(o, k, 7))) { "$k deve ser #RRGGBB" }
        MacroLookCore.validateKey(o, exists)
    }
    /** Migrates a v1 deck to the current schema in place, then validates it. [exists] checks asset ids (id, kind). */
    fun validate(model: JSONObject, exists: (String, String) -> Boolean = { _, _ -> true }): JSONObject {
        require(model.toString().length <= 524288) { "O deck passa de 512 KB" }
        MacroLookCore.migrate(model)
        optionalLook(model, exists)
        val profiles = model.getJSONArray("profiles")
        require(profiles.length() in 1..16) { "Use de 1 a 16 perfis" }
        val ids = HashSet<String>(); val profileIds = HashSet<String>()
        val links = mutableListOf<Triple<JSONObject, Set<String>, String>>()
        for (pi in 0 until profiles.length()) {
            val p = profiles.getJSONObject(pi); val pid = id(p, "id")
            require(ids.add(pid)) { "Os IDs devem ser únicos" }; profileIds.add(pid)
            string(p, "name", 80); optionalLook(p, exists)
            val rows = integer(p, "rows", 2..6); val cols = integer(p, "cols", 2..8)
            val pages = p.getJSONArray("pages"); require(pages.length() in 1..16) { "Use de 1 a 16 páginas" }
            val pageIds = HashSet<String>()
            for (pg in 0 until pages.length()) {
                val page = pages.getJSONObject(pg); val pageId = id(page, "id")
                require(ids.add(pageId)) { "Os IDs devem ser únicos" }; pageIds.add(pageId); string(page, "name", 80); optionalLook(page, exists)
                val buttons = page.getJSONArray("buttons"); require(buttons.length() <= rows * cols)
                val positions = HashSet<Int>()
                for (bi in 0 until buttons.length()) {
                    val b = buttons.getJSONObject(bi)
                    require(ids.add(id(b, "id"))) { "Os IDs devem ser únicos" }
                    val row = integer(b, "row", 0 until rows); val col = integer(b, "col", 0 until cols)
                    require(positions.add(row * cols + col)) { "Dois botões ocupam a mesma célula" }
                    appearance(b, true, exists); target(b); bool(b, "disabled")
                    if (b.has("toggle")) appearance(b.getJSONObject("toggle"), false, exists)
                    val a = b.getJSONObject("action"); validateAction(a); links.add(Triple(a, pageIds, pid))
                }
            }
        }
        links.forEach { (a, pages, _) ->
            if (a.optString("kind") == "page") require(a.getString("page") in pages) { "O link de página deve apontar para uma página deste perfil" }
            if (a.optString("kind") == "profile") require(a.getString("profile") in profileIds) { "Link de perfil desconhecido" }
        }
        return model
    }
    private fun optionalLook(o: JSONObject, exists: (String, String) -> Boolean) {
        if (!o.has("look") || o.isNull("look")) return
        MacroLookCore.validate(o.optJSONObject("look") ?: throw IllegalArgumentException("look deve ser um objeto"), exists)
    }
    fun starter(): JSONObject {
        val buttons = JSONArray()
        fun add(label: String, icon: String, a: JSONObject, color: String = "#285A78", disabled: Boolean = false) {
            val i = buttons.length()
            buttons.put(JSONObject().put("id", "b-${i + 1}").put("row", i / 5).put("col", i % 5).put("label", label)
                .put("icon", icon).put("color", color).put("textColor", "#FFFFFF").put("action", a).put("disabled", disabled))
        }
        fun media(k: String) = JSONObject().put("kind", "media").put("key", k)
        fun hotkey(vararg keys: String) = JSONObject().put("kind", "hotkey").put("keys", JSONArray(keys.toList()))
        add("Reproduzir / pausar", "play", media("play_pause")); add("Anterior", "previous", media("previous")); add("Próxima", "next", media("next"))
        add("Silenciar o microfone", "mic-off", hotkey("ctrl", "shift", "m"), "#67509B")
        buttons.getJSONObject(3).put("toggle", JSONObject().put("label", "Ativar o microfone").put("icon", "mic").put("color", "#A53E54"))
        add("Captura de tela", "screenshot", JSONObject().put("kind", "key").put("key", "printscreen"))
        add("Diminuir o volume", "volume-down", media("volume_down")); add("Aumentar o volume", "volume-up", media("volume_up")); add("Mudo", "volume-mute", media("mute"))
        add("Bloquear a tela", "lock", hotkey("meta", "l"), "#67509B")
        add("Navegador", "browser", JSONObject().put("kind", "open").put("target", "https://example.com"))
        add("Copiar", "copy", hotkey("ctrl", "c")); add("Colar", "paste", hotkey("ctrl", "v")); add("Desfazer", "undo", hotkey("ctrl", "z")); add("Refazer", "redo", hotkey("ctrl", "shift", "z"))
        add("Home Assistant", "light", JSONObject().put("kind", "http").put("method", "POST").put("url", "http://homeassistant.local:8123/api/webhook/REPLACE_ME").put("body", ""), "#806331", true)
        return JSONObject().put("version", MacroLookCore.VERSION).put("profiles", JSONArray().put(JSONObject().put("id", "p-default").put("name", "Dia a dia")
            .put("rows", 3).put("cols", 5).put("pages", JSONArray().put(JSONObject().put("id", "pg-1").put("name", "Principal").put("buttons", buttons)))))
    }
}

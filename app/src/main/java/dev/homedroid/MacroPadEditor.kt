package dev.homedroid

import android.content.Context
import android.annotation.SuppressLint
import android.graphics.Color
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Native, draft-only editor. A cancelled sheet never mutates the saved deck. */
// Matches MobileUi's programmatic English UI; labels include user-defined names.
@SuppressLint("SetTextI18n")
internal class MacroPadEditor(
    private val ctx: Context,
    private val ui: MobileUi,
    private val computers: JSONArray,
    private val model: JSONObject,
    private val profile: JSONObject,
    private val assets: MacroAssets,
    private val pickAsset: (kind: String, square: Boolean, then: (String) -> Unit) -> Unit,
) {
    private fun objects(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }
    private fun choice(parent: LinearLayout, title: String, values: List<Pair<String, String>>, initial: String): () -> String {
        var selected = initial
        lateinit var button: TextView
        fun caption() = "$title · ${values.firstOrNull { it.first == selected }?.second ?: selected}"
        button = ui.button(caption(), ButtonKind.Tonal, Icon.ChevronDown) {
            val sheet = ui.sheet(title)
            values.forEach { (value, label) ->
                sheet.body.addView(ui.button(label, if (selected == value) ButtonKind.Filled else ButtonKind.Text) {
                    selected = value; button.text = caption(); sheet.close()
                }, ui.lp(top = 4))
            }
            sheet.done(); sheet.show()
        }
        parent.addView(button, ui.lp(top = 12))
        return { selected }
    }
    private fun color(parent: LinearLayout, title: String, initial: String): () -> String {
        val field = ui.field(parent, title, initial, hint = "#RRGGBB")
        val colors = listOf("#285A78", "#1F6FEB", "#67509B", "#A53E54", "#806331", "#23765A", "#263142", "#FFFFFF")
        val row = ui.row()
        colors.forEach { value ->
            row.addView(TextView(ctx).apply {
                text = "●"; textSize = 28f; gravity = Gravity.CENTER; setTextColor(Color.parseColor(value))
                contentDescription = "$title $value"; isFocusable = true
                background = ui.ripple(ui.shape(ui.p.surfaceHigh, 12), ui.shape(Color.WHITE, 12))
                setOnClickListener { field.edit.setText(value); ui.haptic(this, Haptic.Tick) }
            }, ui.lp(0, ui.dp(48), 1f, start = 2, end = 2))
        }
        parent.addView(row, ui.lp(top = 8))
        return { field.value.trim() }
    }
    private fun icon(parent: LinearLayout, initial: String): () -> String {
        var selected = initial
        lateinit var button: TextView
        button = ui.button("Ícone · $selected", ButtonKind.Tonal, MacroIcons.get(selected)) {
            val sheet = ui.sheet("Escolha um ícone", "${MacroIcons.list.size} ícones de linha que se adaptam às cores da sua tecla")
            val query = ui.field(sheet.body, "Buscar", "", hint = "microfone, volume, jogo, e-mail…")
            val results = ui.column(); sheet.body.addView(results)
            fun draw(text: String) {
                results.removeAllViews()
                val found = MacroIcons.search(text)
                if (found.isEmpty()) results.addView(ui.text("Nenhum ícone combina com \"$text\".", TypeStyle.BodyMedium, ui.p.onSurfaceVariant), ui.lp(top = 16))
                found.chunked(4).forEach { icons ->
                    val row = ui.row()
                    icons.forEach { entry ->
                        row.addView(ui.column().apply {
                            gravity = Gravity.CENTER; setPadding(0, ui.dp(8), 0, ui.dp(8))
                            background = ui.ripple(ui.shape(if (entry.name == selected) ui.p.primaryContainer else ui.p.surfaceHigh, 16), ui.shape(Color.WHITE, 16))
                            addView(ui.icon(entry.icon, ui.p.onSurface, 26))
                            addView(ui.text(entry.name, TypeStyle.LabelSmall).apply { gravity = Gravity.CENTER; maxLines = 1 }, ui.lp(top = 6))
                            contentDescription = entry.name; isFocusable = true; ui.role(this, "android.widget.Button")
                            setOnClickListener { selected = entry.name; button.text = "Icon · ${entry.name}"; sheet.close() }
                        }, ui.lp(0, ui.dp(76), 1f, start = 3, end = 3))
                    }
                    repeat(4 - icons.size) { row.addView(android.view.View(ctx), ui.lp(0, 1, 1f, start = 3, end = 3)) }
                    results.addView(row, ui.lp(top = 6))
                }
            }
            draw("")
            query.edit.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) = draw(s.toString())
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            sheet.done(); sheet.show()
        }
        parent.addView(button, ui.lp(top = 12))
        return { selected }
    }
    /** Custom image icon: picked from the gallery, centre-cropped square and stored locally. Returns the asset id or "". */
    private fun imageIcon(parent: LinearLayout, initial: String): () -> String {
        var selected = initial.takeIf { it.isNotEmpty() && assets.has(it, "image") }.orEmpty()
        lateinit var pick: TextView; lateinit var clear: TextView
        fun refresh() { pick.text = if (selected.isEmpty()) "Ícone de imagem · nenhum" else "Ícone de imagem · personalizado"; clear.visibility = if (selected.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE }
        pick = ui.button("", ButtonKind.Tonal, Icon.Image) { pickAsset("image", true) { id -> selected = id; refresh() } }
        clear = ui.button("Remover o ícone de imagem", ButtonKind.Text, Icon.Close) { selected = ""; refresh() }
        parent.addView(pick, ui.lp(top = 12)); parent.addView(clear); refresh()
        parent.addView(ui.text("Uma imagem substitui o ícone de linha e o emoji. Ela é cortada em quadrado e mantém as próprias cores.", TypeStyle.BodySmall, ui.p.onSurfaceVariant), ui.lp(top = 4))
        return { selected }
    }

    fun show(original: JSONObject?, row: Int, col: Int, commit: (JSONObject?) -> Boolean) {
        val sheet = ui.sheet(if (original == null) "Criar uma tecla" else "Editar a tecla", "Deixe do seu jeito · as mudanças valem ao salvar")
        val draft = original?.let { JSONObject(it.toString()) } ?: JSONObject().put("id", "b-${UUID.randomUUID()}").put("row", row).put("col", col)
        val label = ui.field(sheet.body, "Rótulo", draft.optString("label", "Nova tecla"))
        val selectedIcon = icon(sheet.body, draft.optString("icon", "star"))
        val emoji = ui.field(sheet.body, "Emoji (opcional)", if (draft.isNull("emoji")) "" else draft.optString("emoji"), supporting = "Um emoji substitui o ícone de linha. Limpe para usar o ícone.")
        val image = imageIcon(sheet.body, draft.optString("image"))
        val background = color(sheet.body, "Cor da tecla", draft.optString("color", "#285A78"))
        val foreground = color(sheet.body, "Cor do texto", draft.optString("textColor", "#FFFFFF"))
        val textSize = ui.field(sheet.body, "Tamanho do rótulo · opcional", if (draft.has("textSize")) draft.optInt("textSize").toString() else "", numeric = true, supporting = "6–40 sp. Deixe vazio para ajustar o rótulo automaticamente.")
        val align = choice(sheet.body, "Alinhamento do conteúdo", listOf("" to "Padrão", "center" to "Centro", "start" to "Início", "end" to "Fim"), draft.optString("align"))
        val enabled = choice(sheet.body, "Botão", listOf("yes" to "Ativado", "no" to "Desativado"), if (draft.optBoolean("disabled")) "no" else "yes")
        val action = actionForm(sheet.body, draft.optJSONObject("action") ?: JSONObject().put("kind", "media").put("key", "play_pause"))
        val targets = listOf("" to "Todos os computadores conectados") + objects(computers).map { it.getString("id") to it.getString("name") }
        val existingTarget = draft.optString("computer").takeUnless { draft.isNull("computer") }.orEmpty()
            .ifEmpty { draft.optJSONObject("action")?.let { if (it.isNull("computer")) "" else it.optString("computer") }.orEmpty() }
        val target = choice(sheet.body, "Computador", targets + if (existingTarget.isNotEmpty() && targets.none { it.first == existingTarget }) listOf(existingTarget to "Computador não pareado ($existingTarget)") else emptyList(), existingTarget)
        val toggle = draft.optJSONObject("toggle")
        val hasToggle = choice(sheet.body, "Alternar a aparência", listOf("no" to "Desligado", "yes" to "Depois de toques bem-sucedidos"), if (toggle == null) "no" else "yes")
        val toggleLabel = ui.field(sheet.body, "Rótulo ao alternar", toggle?.optString("label").orEmpty())
        val toggleIcon = icon(sheet.body, toggle?.optString("icon") ?: "check")
        val toggleColor = color(sheet.body, "Cor ao alternar", toggle?.optString("color") ?: "#23765A")
        sheet.body.addView(ui.text("A alternância de aparência é um retorno local, não o estado real de mudo ou reprodução do computador.", TypeStyle.BodySmall, ui.p.onSurfaceVariant), ui.lp(top = 12))
        if (original != null) sheet.body.addView(ui.button("Remover a tecla", ButtonKind.DangerText, Icon.Trash) {
            val confirm = ui.sheet("Remover esta tecla?", original.optString("label"))
            confirm.actions("Remover", ButtonKind.Danger) { if (commit(null)) { sheet.close(); true } else false }; confirm.show()
        }, ui.lp(top = 16))
        sheet.actions("Salvar a tecla") {
            val a = action().apply { remove("computer") }
            draft.put("label", label.value).put("icon", selectedIcon()).put("emoji", emoji.value.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                .put("color", background()).put("textColor", foreground()).put("action", a)
                .put("computer", target().takeIf { it.isNotEmpty() } ?: JSONObject.NULL).put("disabled", enabled() == "no")
            image().let { if (it.isEmpty()) draft.remove("image") else draft.put("image", it) }
            textSize.value.trim().let { if (it.isEmpty()) draft.remove("textSize") else draft.put("textSize", it.toIntOrNull() ?: throw IllegalArgumentException("O tamanho do rótulo deve ser de 6 a 40")) }
            align().let { if (it.isEmpty()) draft.remove("align") else draft.put("align", it) }
            if (hasToggle() == "yes") draft.put("toggle", (toggle?.let { JSONObject(it.toString()) } ?: JSONObject()).put("label", toggleLabel.value).put("icon", toggleIcon()).put("color", toggleColor()))
            else draft.remove("toggle")
            MacroPadsCore.validateAction(a)
            commit(draft)
        }
        sheet.show()
    }

    private val names = mapOf("hotkey" to "Atalho de teclado", "key" to "Tecla única", "text" to "Digitar texto", "media" to "Controle de mídia",
        "open" to "Abrir URL, arquivo ou pasta", "launch" to "Abrir um app", "command" to "Executar um comando", "mouse" to "Entrada do mouse",
        "sequence" to "Sequência de ações", "page" to "Ir para a página", "profile" to "Trocar de perfil", "back" to "Página anterior", "http" to "Solicitação HTTP a partir do celular")

    /** Each form returns its draft; nested sequence sheets use the very same friendly forms. */
    private fun actionForm(parent: LinearLayout, initial: JSONObject, depth: Int = 0): () -> JSONObject {
        var kind = initial.getString("kind")
        val form = ui.column()
        var read: () -> JSONObject = { initial }
        lateinit var picker: TextView
        fun draw(seed: JSONObject) { form.removeAllViews(); read = fields(form, seed, depth) }
        picker = ui.button("Action · ${names[kind]}", ButtonKind.Tonal, Icon.Bolt) {
            val sheet = ui.sheet("O que esta tecla deve fazer?")
            MacroPadsCore.kinds.filter { (depth == 0 || it !in MacroPadsCore.localKinds) && (depth < 3 || it != "sequence") }.forEach { next ->
                sheet.body.addView(ui.button(names.getValue(next), ButtonKind.Text) {
                    if (kind != next) { kind = next; picker.text = "Action · ${names[kind]}"; draw(JSONObject().put("kind", kind)) }
                    sheet.close()
                }, ui.lp(top = 4))
            }
            sheet.done(); sheet.show()
        }
        parent.addView(picker, ui.lp(top = 20)); parent.addView(form)
        draw(initial)
        return { read().also { MacroPadsCore.validateAction(it, depth) } }
    }
    private fun fields(parent: LinearLayout, a: JSONObject, depth: Int): () -> JSONObject {
        val kind = a.getString("kind")
        fun base() = JSONObject().put("kind", kind)
        fun field(title: String, key: String, default: String = "", multiline: Boolean = false) =
            ui.field(parent, title, a.optString(key, default), multiline = multiline)
        when (kind) {
            "hotkey" -> {
                val keys = a.optJSONArray("keys") ?: JSONArray()
                val selected = (0 until keys.length()).map { keys.getString(it) }.toMutableSet()
                val mods = listOf("ctrl", "shift", "alt", "meta")
                parent.addView(ui.text("Modificadores do atalho", TypeStyle.LabelLarge), ui.lp(top = 16))
                val row = ui.row()
                mods.forEach { mod ->
                    lateinit var chip: TextView
                    fun label() = (if (mod in selected) "✓ " else "") + mod
                    chip = ui.chip(label()) { if (!selected.add(mod)) selected.remove(mod); chip.text = label(); chip.isSelected = mod in selected }
                    chip.isSelected = mod in selected; row.addView(chip, ui.lp(0, -2, 1f, end = 4))
                }
                parent.addView(row, ui.lp(top = 8))
                val key = ui.field(parent, "Tecla", selected.filter { it !in mods }.joinToString(","), supporting = "Por exemplo m, enter, f5 ou printscreen. Separe teclas extras com vírgulas.")
                return { base().put("keys", JSONArray(mods.filter { it in selected } + key.value.split(',').map { it.trim() }.filter { it.isNotEmpty() })) }
            }
            "key" -> {
                val key = field("Nome da tecla", "key", "enter"); val repeat = field("Repetir · 1–100", "repeat", "1")
                return { base().put("key", key.value.trim()).put("repeat", repeat.value.toInt()) }
            }
            "media" -> {
                val media = choice(parent, "Tecla de mídia", MacroPadsCore.mediaKeys.map { it to it.replace('_', ' ') }, a.optString("key", "play_pause"))
                return { base().put("key", media()) }
            }
            "text" -> { val text = field("Texto para digitar", "text", multiline = true); return { base().put("text", text.value) } }
            "open" -> { val target = field("URL, arquivo ou pasta", "target"); return { base().put("target", target.value) } }
            "launch" -> {
                val path = field("Caminho do aplicativo no computador", "path")
                val args = a.optJSONArray("args") ?: JSONArray()
                val arguments = ui.field(parent, "Argumentos · um por linha", (0 until args.length()).joinToString("\n") { args.getString(it) }, multiline = true)
                return { base().put("path", path.value).put("args", JSONArray(if (arguments.value.isEmpty()) emptyList<String>() else arguments.value.lines())) }
            }
            "command" -> {
                parent.addView(ui.text("O computador precisa ativar Permitir comandos antes de esta ação poder rodar.", TypeStyle.BodySmall, ui.p.onSurfaceVariant), ui.lp(top = 12))
                val command = field("Comando", "command", multiline = true)
                val shell = choice(parent, "Executar pelo shell", listOf("no" to "Não", "yes" to "Sim"), if (a.optBoolean("shell")) "yes" else "no")
                return { base().put("command", command.value).put("shell", shell() == "yes") }
            }
            "mouse" -> {
                val action = choice(parent, "Ação do mouse", listOf("click", "right_click", "move", "scroll").map { it to it.replace('_', ' ') }, a.optString("action", "click"))
                val x = field("X · para mover", "x", "0"); val y = field("Y · para mover", "y", "0"); val dy = field("Quantidade de rolagem", "dy", "1")
                return { base().put("action", action()).apply {
                    if (action() == "move") { put("x", x.value.toInt()); put("y", y.value.toInt()) }
                    if (action() == "scroll") put("dy", dy.value.toInt())
                } }
            }
            "page", "profile" -> {
                val entries = if (kind == "page") profile.getJSONArray("pages") else model.getJSONArray("profiles")
                val values = objects(entries).map { it.getString("id") to it.getString("name") }
                val selected = choice(parent, "Destino", values, a.optString(kind, values.first().first))
                return { base().put(kind, selected()) }
            }
            "back" -> {
                parent.addView(ui.text("Volta para a página ou o perfil anterior visitado com uma tecla de navegação.", TypeStyle.BodySmall), ui.lp(top = 12))
                return ::base
            }
            "http" -> {
                val method = choice(parent, "Método HTTP", listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD").map { it to it }, a.optString("method", "POST"))
                val url = field("URL HTTP ou HTTPS", "url"); val body = field("Corpo (JSON opcional)", "body", multiline = true)
                return { base().put("method", method()).put("url", url.value.trim()).put("body", body.value) }
            }
            "sequence" -> {
                val steps = objects(a.optJSONArray("steps") ?: JSONArray()).map { JSONObject(it.toString()) }.toMutableList()
                val list = ui.column(); parent.addView(list)
                lateinit var redraw: () -> Unit
                fun edit(index: Int?) {
                    val sheet = ui.sheet(if (index == null) "Adicionar etapa da sequência" else "Editar a etapa ${index + 1}")
                    val original = index?.let { steps[it] } ?: JSONObject().put("kind", "key").put("key", "enter")
                    val delay = ui.field(sheet.body, "Espera antes da etapa · milissegundos", original.optInt("delayMs", 0).toString(), numeric = true)
                    val action = actionForm(sheet.body, original, depth + 1)
                    sheet.actions("Salvar a etapa") {
                        val updated = action().put("delayMs", delay.value.toInt()); MacroPadsCore.validateAction(updated, depth + 1)
                        if (index == null) { require(steps.size < 32) { "Use no máximo 32 etapas" }; steps.add(updated) } else steps[index] = updated
                        redraw(); true
                    }; sheet.show()
                }
                redraw = {
                    list.removeAllViews()
                    steps.forEachIndexed { index, step ->
                        val row = ui.row()
                        row.addView(ui.button("${index + 1}. ${names[step.getString("kind")]} · ${step.optInt("delayMs")} ms", ButtonKind.Tonal) { edit(index) }, ui.lp(0, -2, 1f))
                        row.addView(ui.iconButton(Icon.ChevronDown, "Mover a etapa para baixo") { if (index < steps.lastIndex) { val next = steps.removeAt(index); steps.add(index + 1, next); redraw() } })
                        row.addView(ui.iconButton(Icon.Trash, "Remover a etapa") { steps.removeAt(index); redraw() })
                        list.addView(row, ui.lp(top = 8))
                    }
                }
                redraw()
                parent.addView(ui.button("Adicionar etapa", ButtonKind.Text, Icon.Plus) { edit(null) }, ui.lp(top = 8))
                return { base().put("steps", JSONArray(steps)) }
            }
            else -> error("Tipo de ação desconhecido")
        }
    }
}

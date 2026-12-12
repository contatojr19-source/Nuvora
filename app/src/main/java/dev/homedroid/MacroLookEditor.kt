package dev.homedroid

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Appearance sheet for the deck, a profile or a page. Every change is written to the in-memory deck
 * and reported through [changed] so the deck behind the sheet previews it live; nothing is saved
 * until the caller's primary action, and cancelling restores the original.
 */
@SuppressLint("SetTextI18n")
internal class MacroLookEditor(
    private val ui: MobileUi,
    private val model: JSONObject,
    private val profile: JSONObject,
    private val page: JSONObject,
    private val pickAsset: (kind: String, square: Boolean, then: (String) -> Unit) -> Unit,
    private val changed: () -> Unit,
) {
    private var scope = 0
    private lateinit var body: LinearLayout
    private fun owner(): JSONObject = when (scope) { 1 -> profile; 2 -> page; else -> model }
    private fun look(): JSONObject = owner().optJSONObject("look") ?: JSONObject().also { owner().put("look", it) }
    private fun group(name: String): JSONObject = look().optJSONObject(name) ?: JSONObject().also { look().put(name, it) }

    /** Sets (or, for null, clears) one option; empty groups disappear, and any hand edit clears the theme tag. */
    private fun set(group: String, key: String, value: Any?, rebuild: Boolean = false) {
        val g = group(group)
        if (value == null) g.remove(key) else g.put(key, value)
        if (g.length() == 0) look().remove(group)
        look().remove("theme")
        if (look().length() == 0) owner().remove("look")
        changed(); if (rebuild) build()
    }
    private fun get(group: String, key: String): Any? = owner().optJSONObject("look")?.optJSONObject(group)?.opt(key)?.takeIf { it != JSONObject.NULL }
    private fun num(group: String, key: String, default: Int) = (get(group, key) as? Number)?.toInt() ?: default

    fun show(onSave: (JSONObject) -> Boolean, onCancel: () -> Unit) {
        val sheet = ui.sheet("Aparência do deck", "As mudanças aparecem ao vivo atrás desta folha")
        body = sheet.body
        sheet.onClosed = onCancel
        build()
        sheet.actions("Salvar o visual") { onSave(model) }
        sheet.show()
    }

    private fun heading(text: String) = body.addView(ui.text(text, TypeStyle.TitleSmall, ui.p.primary), ui.lp(top = 24))
    private fun note(text: String) = body.addView(ui.text(text, TypeStyle.BodySmall, ui.p.onSurfaceVariant), ui.lp(top = 6))

    private fun slider(title: String, group: String, key: String, min: Int, max: Int, default: Int, unit: String) {
        val value = num(group, key, default)
        val label = ui.text("$title · $value$unit", TypeStyle.LabelLarge, ui.p.onSurfaceVariant)
        body.addView(label, ui.lp(top = 14, start = 4))
        body.addView(SeekBar(ui.activity).apply {
            this.max = max - min; progress = value - min
            progressTintList = ColorStateList.valueOf(ui.p.primary); thumbTintList = ColorStateList.valueOf(ui.p.primary)
            contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    label.text = "$title · ${p + min}$unit"; set(group, key, p + min)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }, ui.lp(-1, ui.dp(40)))
    }

    private fun colorField(title: String, group: String, key: String, fallback: String?, help: String? = null, onSet: (String?) -> Unit = { set(group, key, it) }) {
        val initial = (get(group, key) as? String) ?: fallback.orEmpty()
        val field = ui.field(body, title, initial, hint = "#RRGGBB", supporting = help)
        field.edit.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val v = s.toString().trim()
                if (v.isEmpty()) { field.error(null); onSet(null) }
                else if (Regex("#[0-9a-fA-F]{6}").matches(v)) { field.error(null); onSet(v) }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val row = ui.row()
        listOf("#000000", "#101418", "#1B2230", "#285A78", "#67509B", "#A53E54", "#23765A", "#F1E7D0", "#FFFFFF").forEach { c ->
            row.addView(TextView(ui.activity).apply {
                text = "●"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(Color.parseColor(c)); contentDescription = "$title $c"; isFocusable = true
                background = ui.ripple(ui.shape(ui.p.surfaceHigh, 12), ui.shape(Color.WHITE, 12))
                setOnClickListener { field.edit.setText(c) }
            }, ui.lp(0, ui.dp(44), 1f, start = 1, end = 1))
        }
        body.addView(row, ui.lp(top = 6))
    }

    private fun choiceButton(title: String, options: List<Pair<String, String>>, group: String, key: String, default: String, rebuild: Boolean = false, then: ((String) -> Unit)? = null) {
        val current = (get(group, key) as? String) ?: default
        body.addView(ui.button("$title · ${options.firstOrNull { it.first == current }?.second ?: current}", ButtonKind.Tonal, Icon.ChevronDown) {
            ui.choose(title, options.map { it.second to null }, options.indexOfFirst { it.first == current }) { i ->
                val v = options[i].first
                if (then != null) then(v) else set(group, key, v, rebuild = true)
            }
        }, ui.lp(top = 12))
    }

    private fun build() {
        body.removeAllViews()
        body.addView(ui.segmented(listOf("Deck", "Perfil", "Página"), scope) { scope = it; build() }.view, ui.lp(top = 8))
        note(when (scope) { 1 -> "Vale para \"${profile.optString("name")}\" e substitui o visual do deck."; 2 -> "Vale só para a página \"${page.optString("name")}\"."; else -> "O visual padrão de cada perfil e página." })

        heading("Temas")
        val themes = ui.row()
        MacroLookCore.themes.forEach { t ->
            themes.addView(ui.chip(t.name) {
                owner().put("look", JSONObject(t.look.toString())); changed(); build()
            }, ui.lp(-2, -2, end = 6))
        }
        body.addView(android.widget.HorizontalScrollView(ui.activity).apply { isHorizontalScrollBarEnabled = false; addView(themes) })
        val tag = owner().optJSONObject("look")?.optString("theme").orEmpty()
        note(if (tag.isNotEmpty()) "Tema: ${MacroLookCore.theme(tag)?.name ?: tag}. Mexer em qualquer opção abaixo torna o visual personalizado." else "Escolha um tema e depois ajuste o que quiser abaixo.")
        body.addView(ui.button("Voltar ao padrão do app", ButtonKind.DangerText, Icon.Refresh) { owner().remove("look"); changed(); build() }, ui.lp(top = 4))

        heading("Fundo")
        val types = listOf("app", "color", "gradient", "image", "oled")
        val type = (get("bg", "type") as? String) ?: "app"
        body.addView(ui.segmented(listOf("App", "Cor", "Degradê", "Imagem", "OLED"), types.indexOf(type).coerceAtLeast(0)) { i ->
            when (types[i]) {
                "app" -> { look().remove("bg"); look().remove("theme"); if (look().length() == 0) owner().remove("look"); changed() }
                "color" -> { set("bg", "type", "color"); if (get("bg", "color") == null) set("bg", "color", "#101418") }
                "gradient" -> { set("bg", "type", "gradient"); if (get("bg", "colors") == null) set("bg", "colors", JSONArray(listOf("#1B2230", "#0E121A"))) }
                "image" -> set("bg", "type", "image")
                else -> set("bg", "type", "oled")
            }
            build()
        }.view, ui.lp(top = 8))
        when (type) {
            "color" -> colorField("Cor do fundo", "bg", "color", "#101418")
            "gradient" -> {
                val stops = (get("bg", "colors") as? JSONArray)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: listOf("#1B2230", "#0E121A")
                fun write(list: List<String?>) { val v = list.filterNotNull(); if (v.size >= 2) set("bg", "colors", JSONArray(v)) }
                val edit = stops.toMutableList<String?>().also { while (it.size < 3) it.add(null) }
                for (i in 0 until 3) colorField(if (i < 2) "Color ${i + 1}" else "Cor 3 (opcional)", "bg", "colors", edit[i]) { v -> edit[i] = v; write(edit) }
                choiceButton("Ângulo", (0 until 8).map { (it * 45).toString() to "${it * 45}°" }, "bg", "angle", "135", then = { set("bg", "angle", it.toInt()); build() })
            }
            "image" -> {
                val image = get("bg", "image") as? String
                body.addView(ui.button(if (image == null) "Escolher imagem da galeria" else "Trocar a imagem", ButtonKind.Tonal, Icon.Image) {
                    pickAsset("image", false) { id -> set("bg", "image", id, rebuild = true) }
                }, ui.lp(top = 12))
                if (image != null) {
                    slider("Desfoque", "bg", "blur", 0, 25, 0, "")
                    slider("Escurecer", "bg", "dim", 0, 90, 0, "%")
                } else note("A imagem é ajustada para caber e fica guardada neste celular.")
            }
        }

        heading("Fonte")
        val families = listOf("system" to "Sistema", "sans" to "Sem serifa", "serif" to "Com serifa", "mono" to "Monoespaçada", "rounded" to "Arredondada", "condensed" to "Condensada", "custom" to "Meu arquivo de fonte…")
        choiceButton("Família", families, "font", "family", "system", then = { v ->
            if (v == "custom") pickAsset("font", false) { id -> look().remove("theme"); group("font").put("family", "custom").put("custom", id); changed(); build() }
            else { group("font").remove("custom"); set("font", "family", v, rebuild = true) }
        })
        if (get("font", "family") == "custom") note("Arquivo de fonte personalizado em uso. Escolha \"Meu arquivo de fonte…\" de novo para substituí-lo.")
        choiceButton("Peso", listOf(300, 400, 500, 600, 700, 800, 900).map { it.toString() to when (it) { 300 -> "Leve"; 400 -> "Regular"; 500 -> "Médio"; 600 -> "Seminegrito"; 700 -> "Negrito"; 800 -> "Extra negrito"; else -> "Preto" } },
            "font", "weight", "500", then = { set("font", "weight", it.toInt(), rebuild = true) })
        slider("Tamanho do texto", "font", "scale", 50, 200, 100, "%")
        choiceButton("Posição do rótulo", listOf("below" to "Abaixo do ícone", "inside" to "Ao lado do ícone", "none" to "Oculto"), "font", "position", "below")
        colorField("Cor do texto", "font", "color", null, "Deixe vazio para usar a cor de texto de cada tecla.")
        body.addView(ui.switchRow(null, "Rótulos em maiúsculas", null, get("font", "upper") == true) { set("font", "upper", if (it) true else null) }.row.view, ui.lp(top = 8))

        heading("Teclas")
        slider("Raio dos cantos", "key", "radius", 0, 40, 20, " dp")
        slider("Espaçamento", "key", "gap", 0, 24, 6, " dp")
        slider("Borda", "key", "border", 0, 6, 1, " dp")
        colorField("Cor da borda", "key", "borderColor", null, "Deixe vazio para uma cor de borda automática.")
        slider("Brilho", "key", "glow", 0, 100, 0, "%")
        slider("Sombra", "key", "shadow", 0, 100, 0, "%")
        colorField("Cor da tecla", "key", "color", null, "Deixe vazio para usar a cor de cada tecla.")
        body.addView(ui.switchRow(null, "Degradê nas teclas", null, get("key", "gradient") != false) { set("key", "gradient", if (it) null else false) }.row.view, ui.lp(top = 8))

        heading("Ícones")
        slider("Tamanho do ícone", "icon", "size", 16, 64, 30, " dp")
        colorField("Cor do ícone", "icon", "tint", null, "Deixe vazio para acompanhar a cor do rótulo. Ícones de imagem nunca são tingidos.")
    }
}

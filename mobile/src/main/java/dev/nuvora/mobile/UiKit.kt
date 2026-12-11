package dev.nuvora.mobile

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Kit visual do app: uma cara só para todas as telas — azul Nuvora,
 * fundo cinza claro, cartões brancos com cantos arredondados, botões
 * primários azuis e fantasminha, espaçamento de 16 dp. Tudo por código
 * (GradientDrawable), sem XML de layout e sem libs novas.
 *
 * Regras: nada de cor fora daqui; toda tela usa [screenColumn] como raiz,
 * [toolbar] no topo, [card] para agrupar e [primaryButton]/[ghostButton]
 * para as ações. Texto sempre via `R.string` nas telas, nunca literal.
 */
object UiKit {

    // --- paleta ---------------------------------------------------------------

    /** Azul Nuvora. */
    const val BLUE = 0xFF1A65AB.toInt()
    const val BLUE_DARK = 0xFF14517F.toInt()
    const val BLUE_SOFT = 0xFFE3EEF7.toInt()
    const val BACKGROUND = 0xFFF2F6FA.toInt()
    const val CARD = 0xFFFFFFFF.toInt()
    const val TEXT = 0xFF1A2A3A.toInt()
    const val TEXT_SECONDARY = 0xFF6B7A8A.toInt()
    const val DIVIDER = 0xFFE1E8EF.toInt()
    const val OK = 0xFF2E7D32.toInt()
    const val DANGER = 0xFFC62828.toInt()

    /** Espaçamento padrão entre blocos. */
    const val GAP_DP = 16
    const val RADIUS_DP = 12
    const val CARD_RADIUS_DP = 14

    /** dp → px na densidade do aparelho. */
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    // --- fundos -----------------------------------------------------------------

    /** Retângulo arredondado de uma cor só (cartão, campo, chip). */
    fun roundedBackground(
        context: Context,
        color: Int,
        radiusDp: Int = RADIUS_DP,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(color)
        if (strokeColor != null) setStroke(dp(context, strokeWidthDp), strokeColor)
    }

    /** Mesmo fundo, mais escuro enquanto pressionado. */
    private fun pressableBackground(
        context: Context,
        normal: Int,
        pressed: Int,
        radiusDp: Int = RADIUS_DP,
        strokeColor: Int? = null,
    ): Drawable {
        val states = StateListDrawable()
        states.addState(
            intArrayOf(android.R.attr.state_pressed),
            roundedBackground(context, pressed, radiusDp, strokeColor),
        )
        states.addState(
            intArrayOf(),
            roundedBackground(context, normal, radiusDp, strokeColor),
        )
        return states
    }

    // --- raiz e estrutura ---------------------------------------------------------

    /** Raiz rolável de uma tela: fundo cinza claro + coluna com padding 16 dp. */
    fun screenColumn(context: Context): Pair<ScrollView, LinearLayout> {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, GAP_DP), dp(context, GAP_DP), dp(context, GAP_DP), dp(context, GAP_DP))
        }
        val scroll = ScrollView(context).apply {
            setBackgroundColor(BACKGROUND)
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        return scroll to column
    }

    /** Raiz sem rolagem (ex.: lista que ocupa a tela): fundo cinza claro. */
    fun screenRoot(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(BACKGROUND)
    }

    /** Barra do topo: título grande + subtítulo opcional, com divisor embaixo. */
    fun toolbar(context: Context, title: String, subtitle: String? = null): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            setPadding(dp(context, GAP_DP), dp(context, GAP_DP), dp(context, GAP_DP), dp(context, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        bar.addView(TextView(context).apply {
            text = title
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT)
        })
        if (subtitle != null) {
            bar.addView(TextView(context).apply {
                text = subtitle
                textSize = 13f
                setTextColor(TEXT_SECONDARY)
                setPadding(0, dp(context, 2), 0, 0)
            })
        }
        bar.addView(divider(context))
        return bar
    }

    /** Título pequeno de seção (ex.: "Servidor", "Backup"), em maiúsculas suaves. */
    fun sectionTitle(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        setTextColor(TEXT_SECONDARY)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.setMargins(0, dp(context, 8), 0, dp(context, 8))
        layoutParams = params
    }

    /** Linha fina de separação. */
    fun divider(context: Context): View = View(context).apply {
        setBackgroundColor(DIVIDER)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, 1),
        )
        params.setMargins(0, dp(context, 8), 0, 0)
        layoutParams = params
    }

    /** Espaço vertical vazio de `heightDp`. */
    fun spacer(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, heightDp),
        )
    }

    /** Cartão branco com cantos arredondados e padding de 16 dp. */
    fun card(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBackground(context, CARD, CARD_RADIUS_DP)
        setPadding(dp(context, GAP_DP), dp(context, GAP_DP), dp(context, GAP_DP), dp(context, GAP_DP))
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.setMargins(0, 0, 0, dp(context, 12))
        layoutParams = params
    }

    /** Fundo de cartão para linhas de lista (o cartão é a própria linha). */
    fun cardBackground(context: Context): Drawable =
        roundedBackground(context, CARD, CARD_RADIUS_DP)

    /** Rótulo + valor em duas linhas (ex.: endereço local e seu valor). */
    fun keyValue(context: Context, label: String, value: String): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        box.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        })
        box.addView(TextView(context).apply {
            text = value
            textSize = 15f
            setTextColor(TEXT)
            setPadding(0, dp(context, 2), 0, dp(context, 10))
        })
        return box
    }

    // --- botões ---------------------------------------------------------------------

    /** Botão primário: azul, texto branco, cantos arredondados, altura 48 dp. */
    fun primaryButton(context: Context, text: String): Button = Button(context).apply {
        this.text = text
        textSize = 16f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.WHITE)
        isAllCaps = false
        background = pressableBackground(context, BLUE, BLUE_DARK)
        setPadding(dp(context, GAP_DP), dp(context, 12), dp(context, GAP_DP), dp(context, 12))
        minimumHeight = dp(context, 48)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { setMargins(0, 0, 0, dp(context, 8)) }
    }

    /** Botão fantasminha: fundo branco, texto azul, borda azul fina. */
    fun ghostButton(context: Context, text: String): Button = Button(context).apply {
        this.text = text
        textSize = 15f
        setTextColor(BLUE)
        isAllCaps = false
        background = pressableBackground(context, CARD, BLUE_SOFT, strokeColor = BLUE)
        setPadding(dp(context, GAP_DP), dp(context, 10), dp(context, GAP_DP), dp(context, 10))
        minimumHeight = dp(context, 48)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { setMargins(0, 0, 0, dp(context, 8)) }
    }

    /** Botão de perigo (ex.: sair de todos os aparelhos): texto vermelho, borda vermelha. */
    fun dangerButton(context: Context, text: String): Button = Button(context).apply {
        this.text = text
        textSize = 15f
        setTextColor(DANGER)
        isAllCaps = false
        background = pressableBackground(context, CARD, 0xFFFDECEA.toInt(), strokeColor = DANGER)
        setPadding(dp(context, GAP_DP), dp(context, 10), dp(context, GAP_DP), dp(context, 10))
        minimumHeight = dp(context, 48)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { setMargins(0, 0, 0, dp(context, 8)) }
    }

    /** Link discreto (texto azul, sem fundo): ex.: "Escanear QR". */
    fun textLink(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 15f
        setTextColor(BLUE)
        setPadding(dp(context, 4), dp(context, 10), dp(context, 4), dp(context, 10))
    }

    // --- chips (abas) ---------------------------------------------------------------

    /** Linha rolável de chips (abas): ex.: Todos / Favoritos / Recentes / Lixeira. */
    fun chipRow(context: Context): Pair<HorizontalScrollView, LinearLayout> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(context, GAP_DP), dp(context, 8), dp(context, GAP_DP), dp(context, 8))
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        return scroll to row
    }

    /** Chip de aba: azul e branco quando selecionado, branco com borda quando não. */
    fun chip(context: Context, text: String, selected: Boolean): Button = Button(context).apply {
        this.text = text
        textSize = 14f
        setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        isAllCaps = false
        styleChip(context, this, selected)
        setPadding(dp(context, GAP_DP), dp(context, 8), dp(context, GAP_DP), dp(context, 8))
        minimumHeight = dp(context, 36)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.setMargins(0, 0, dp(context, 8), 0)
        layoutParams = params
    }

    /** Reaplica o estilo de um chip quando a seleção muda. */
    fun styleChip(context: Context, button: Button, selected: Boolean) {
        if (selected) {
            button.setTextColor(Color.WHITE)
            button.background = pressableBackground(context, BLUE, BLUE_DARK, radiusDp = 20)
        } else {
            button.setTextColor(TEXT)
            button.background = pressableBackground(
                context, CARD, BLUE_SOFT, radiusDp = 20, strokeColor = DIVIDER,
            )
        }
    }

    // --- campos ---------------------------------------------------------------------

    /** Campo de texto: fundo branco, cantos arredondados, texto escuro. */
    fun textField(context: Context, hint: String): EditText = EditText(context).apply {
        this.hint = hint
        textSize = 16f
        setTextColor(TEXT)
        setHintTextColor(TEXT_SECONDARY)
        background = roundedBackground(context, CARD, RADIUS_DP, strokeColor = DIVIDER)
        setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        setSingleLine()
    }

    /** Campo de e-mail (teclado de e-mail) e de senha, já com o inputType certo. */
    fun emailField(context: Context, hint: String): EditText = textField(context, hint).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
    }

    fun passwordField(context: Context, hint: String): EditText = textField(context, hint).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    /** Rótulo pequeno + campo, com respiro embaixo. */
    fun labeled(context: Context, label: String, field: View): LinearLayout {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(TEXT_SECONDARY)
            setPadding(0, 0, 0, dp(context, 6))
        })
        box.addView(field)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.setMargins(0, 0, 0, dp(context, GAP_DP))
        box.layoutParams = params
        return box
    }

    /** Logo "Nuvora" grande em azul + subtítulo cinza. */
    fun logo(context: Context, subtitle: String): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 24), 0, dp(context, 24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        box.addView(TextView(context).apply {
            text = "Nuvora"
            textSize = 34f
            setTypeface(null, Typeface.BOLD)
            setTextColor(BLUE)
        })
        box.addView(TextView(context).apply {
            text = subtitle
            textSize = 15f
            setTextColor(TEXT_SECONDARY)
            setPadding(0, dp(context, 4), 0, 0)
        })
        return box
    }

    /** Texto de estado/mensagem (ex.: "Carregando…", erros): cinza, 14 sp. */
    fun statusText(context: Context): TextView = TextView(context).apply {
        textSize = 14f
        setTextColor(TEXT_SECONDARY)
        setPadding(0, dp(context, 4), 0, dp(context, 4))
    }

    /** Título de tela dentro de um cartão (ex.: nome do arquivo no visualizador). */
    fun cardTitle(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 18f
        setTypeface(null, Typeface.BOLD)
        setTextColor(TEXT)
    }
}

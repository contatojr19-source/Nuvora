package dev.nuvora.mobile

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/**
 * Tela provisória do Mobile APK: só mostra o nome do app, para o módulo
 * `:mobile` compilar. A UI real (login, arquivos, backup, admin) substitui
 * esta activity na etapa de UI.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this)
        view.text = getString(R.string.mobile_placeholder)
        view.textSize = 24f
        view.gravity = Gravity.CENTER
        setContentView(view)
    }
}

package dev.nuvora.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Entrada do app: login com endereço do servidor + e-mail + senha.
 * O endereço é validado com `status()` (tem que responder como Nuvora) e o
 * login guarda só o token no [SessionStore] — a senha nunca é guardada.
 * Com sessão salva, pula direto para os arquivos. O pareamento por QR é só
 * opção extra: ler com app externo ou colar o link de pareamento.
 */
class MainActivity : Activity() {

    private lateinit var addressField: EditText
    private lateinit var emailField: EditText
    private lateinit var passwordField: EditText
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SessionStore(this).load() != null) {
            openFiles()
            return
        }
        buildUi()
        handlePairIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handlePairIntent(it) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        val title = TextView(this).apply {
            text = getString(R.string.login_title)
            textSize = 24f
        }
        root.addView(title)
        statusView = TextView(this).apply { text = "" }
        root.addView(statusView)

        addressField = EditText(this).apply {
            hint = getString(R.string.server_address_hint)
            setSingleLine()
        }
        root.addView(labeled(getString(R.string.server_address), addressField))
        emailField = EditText(this).apply {
            hint = getString(R.string.email)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine()
        }
        root.addView(labeled(getString(R.string.email), emailField))
        passwordField = EditText(this).apply {
            hint = getString(R.string.password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        root.addView(labeled(getString(R.string.password), passwordField))

        val signIn = Button(this).apply {
            text = getString(R.string.sign_in)
            setOnClickListener { doSignIn() }
        }
        root.addView(signIn)
        val scan = Button(this).apply {
            text = getString(R.string.scan_qr)
            setOnClickListener { scanQr() }
        }
        root.addView(scan)
        val paste = Button(this).apply {
            text = getString(R.string.paste_pair_link)
            setOnClickListener { pastePairLink() }
        }
        root.addView(paste)
        setContentView(root)
    }

    private fun labeled(label: String, field: View): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply { text = label })
        box.addView(field)
        return box
    }

    /** Deep link `nuvora://pair?u=...&t=...` (QR): valida e preenche o endereço. */
    private fun handlePairIntent(intent: Intent) {
        val data = intent.data?.toString() ?: return
        val info = PairingCore.parsePairUri(data) ?: PairingCore.parsePairLink(data) ?: run {
            Toast.makeText(this, R.string.invalid_pair_link, Toast.LENGTH_LONG).show()
            return
        }
        validatePairing(info)
    }

    private fun validatePairing(info: PairingCore.PairingInfo) {
        statusView.text = getString(R.string.loading)
        Thread {
            try {
                val client = NuvoraClient(info.baseUrl, UrlConnectionTransport(info.baseUrl))
                val validation = client.validatePairing(info.token)
                runOnUiThread {
                    if (!::addressField.isInitialized) return@runOnUiThread
                    addressField.setText(info.baseUrl)
                    statusView.text = if (validation.ok) {
                        getString(R.string.pairing_ok, validation.serverName)
                    } else {
                        getString(R.string.invalid_pair_link)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    statusView.text = ClientHelper.friendlyError(this, error)
                }
            }
        }.start()
    }

    private fun doSignIn() {
        val rawAddress = addressField.text.toString().trim()
        val baseUrl = PairingCore.normalizeBaseUrl(rawAddress)
        if (baseUrl == null) {
            Toast.makeText(this, R.string.error_invalid_address, Toast.LENGTH_LONG).show()
            return
        }
        val email = emailField.text.toString().trim()
        val password = passwordField.text.toString()
        if (!email.contains('@') || password.isEmpty()) {
            Toast.makeText(this, R.string.error_invalid_credentials, Toast.LENGTH_LONG).show()
            return
        }
        statusView.text = getString(R.string.loading)
        Thread {
            try {
                val client = NuvoraClient(baseUrl, UrlConnectionTransport(baseUrl))
                val status = client.status()
                if (status.serverName.isEmpty()) throw IllegalStateException("not-nuvora")
                if (!status.setupDone) throw IllegalStateException("setup-not-done")
                val user = client.login(email, password)
                ClientHelper.saveSession(this, baseUrl, client, user)
                runOnUiThread { openFiles() }
            } catch (error: Exception) {
                runOnUiThread {
                    statusView.text = when (error.message) {
                        "not-nuvora" -> getString(R.string.error_not_nuvora)
                        "setup-not-done" -> getString(R.string.error_setup_not_done)
                        else -> ClientHelper.friendlyError(this, error)
                    }
                }
            }
        }.start()
    }

    /** QR via app de leitura externo (Intent ZXing); sem scanner, orienta a digitar. */
    private fun scanQr() {
        val intent = Intent(SCAN_ACTION).apply {
            putExtra("SCAN_MODE", "QR_CODE_MODE")
        }
        try {
            startActivityForResult(intent, REQUEST_SCAN_QR)
        } catch (error: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_scanner, Toast.LENGTH_LONG).show()
        }
    }

    private fun pastePairLink() {
        val field = EditText(this).apply {
            hint = getString(R.string.paste_link_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.paste_pair_link)
            .setView(field)
            .setPositiveButton(R.string.ok) { _, _ ->
                val text = field.text.toString().trim()
                val info = PairingCore.parsePairUri(text) ?: PairingCore.parsePairLink(text)
                if (info == null) {
                    Toast.makeText(this, R.string.invalid_pair_link, Toast.LENGTH_LONG).show()
                } else {
                    validatePairing(info)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCAN_QR || resultCode != RESULT_OK) return
        val scanned = data?.getStringExtra("SCAN_RESULT")?.trim() ?: return
        val info = PairingCore.parsePairUri(scanned) ?: PairingCore.parsePairLink(scanned)
        if (info == null) {
            Toast.makeText(this, R.string.invalid_pair_link, Toast.LENGTH_LONG).show()
        } else {
            validatePairing(info)
        }
    }

    private fun openFiles() {
        startActivity(Intent(this, FilesActivity::class.java))
        finish()
    }

    companion object {
        private const val SCAN_ACTION = "com.google.zxing.client.android.SCAN"
        private const val REQUEST_SCAN_QR = 1
    }
}

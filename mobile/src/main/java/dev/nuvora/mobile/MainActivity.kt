package dev.nuvora.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Entrada do app: login com endereço do servidor + e-mail + senha.
 * Dois campos de endereço: o da rede local (obrigatório) e o remoto
 * opcional (Funnel do Tailscale). O login testa o local primeiro e cai
 * para o remoto quando o local não responde; a tela diz qual respondeu.
 * Com sessão salva, resolve o endereço (local, depois remoto) e pula
 * direto para os arquivos. O pareamento por QR é só opção extra: ler com
 * app externo ou colar o link de pareamento. A senha nunca é guardada —
 * só o token, no [SessionStore].
 */
class MainActivity : Activity() {

    private lateinit var localField: EditText
    private lateinit var remoteField: EditText
    private lateinit var emailField: EditText
    private lateinit var passwordField: EditText
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SessionStore(this).load() != null) {
            showResolving()
            resolveSavedSession()
            return
        }
        buildUi()
        handlePairIntent(intent)
        // Aviso de nova versão do app do celular (silencioso se não houver).
        UpdateNotice.checkOnOpen(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handlePairIntent(it) }
    }

    /** Tela curta de espera enquanto o endereço salvo é resolvido. */
    private fun showResolving() {
        val (scroll, column) = UiKit.screenColumn(this)
        column.addView(UiKit.logo(this, getString(R.string.app_subtitle)))
        statusView = UiKit.statusText(this).apply { text = getString(R.string.loading) }
        column.addView(statusView)
        setContentView(scroll)
    }

    /** Resolve o endereço salvo (local, depois remoto) e abre os arquivos. */
    private fun resolveSavedSession() {
        Thread {
            try {
                val resolved = ClientHelper.resolveConnection(this)
                if (resolved != null) ClientHelper.saveLastWorking(this, resolved.which)
            } catch (error: Exception) {
                // Sem rede na abertura: abre mesmo assim com o último endereço.
            }
            runOnUiThread { openFiles() }
        }.start()
    }

    private fun buildUi() {
        val (scroll, root) = UiKit.screenColumn(this)
        root.addView(UiKit.logo(this, getString(R.string.app_subtitle)))
        val card = UiKit.card(this)
        statusView = UiKit.statusText(this)
        card.addView(statusView)

        val session = SessionStore(this).load()
        localField = UiKit.textField(this, getString(R.string.local_address_hint)).apply {
            setText(session?.localUrl ?: "")
        }
        card.addView(UiKit.labeled(this, getString(R.string.local_address), localField))
        remoteField = UiKit.textField(this, getString(R.string.remote_address_hint)).apply {
            setText(session?.remoteUrl ?: "")
        }
        card.addView(UiKit.labeled(this, getString(R.string.remote_address), remoteField))
        emailField = UiKit.emailField(this, getString(R.string.email))
        card.addView(UiKit.labeled(this, getString(R.string.email), emailField))
        passwordField = UiKit.passwordField(this, getString(R.string.password))
        card.addView(UiKit.labeled(this, getString(R.string.password), passwordField))

        card.addView(UiKit.primaryButton(this, getString(R.string.sign_in)).apply {
            setOnClickListener { doSignIn() }
        })
        card.addView(UiKit.ghostButton(this, getString(R.string.test_connection)).apply {
            setOnClickListener { testConnection() }
        })
        root.addView(card)

        val links = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        links.addView(UiKit.textLink(this, getString(R.string.scan_qr)).apply {
            setOnClickListener { scanQr() }
        })
        links.addView(UiKit.textLink(this, getString(R.string.paste_pair_link)).apply {
            setOnClickListener { pastePairLink() }
        })
        root.addView(links)
        setContentView(scroll)
    }

    /** Testa os dois endereços e diz qual respondeu (sem fazer login). */
    private fun testConnection() {
        val local = RemoteAccessCore.normalizeAddress(localField.text.toString())
        val remote = RemoteAccessCore.normalizeAddress(remoteField.text.toString())
        if (local == null && remote == null) {
            Toast.makeText(this, R.string.error_invalid_local_address, Toast.LENGTH_LONG).show()
            return
        }
        statusView.text = getString(R.string.testing)
        Thread {
            val resolved = ClientHelper.resolveConnection(local, remote, null)
            runOnUiThread {
                statusView.text = when (resolved?.which) {
                    RemoteAccessCore.LAST_WORKING_LOCAL -> getString(R.string.connected_via_local)
                    RemoteAccessCore.LAST_WORKING_REMOTE -> getString(R.string.connected_via_remote)
                    else -> getString(R.string.no_address_responded)
                }
            }
        }.start()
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
                    if (!::localField.isInitialized) return@runOnUiThread
                    val field = if (RemoteAccessCore.isLocalAddress(info.baseUrl)) localField else remoteField
                    field.setText(info.baseUrl)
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
        val local = RemoteAccessCore.normalizeAddress(localField.text.toString())
        if (local == null) {
            Toast.makeText(this, R.string.error_invalid_local_address, Toast.LENGTH_LONG).show()
            return
        }
        val remote = RemoteAccessCore.normalizeAddress(remoteField.text.toString())
        val email = emailField.text.toString().trim()
        val password = passwordField.text.toString()
        if (!email.contains('@') || password.isEmpty()) {
            Toast.makeText(this, R.string.error_invalid_credentials, Toast.LENGTH_LONG).show()
            return
        }
        statusView.text = getString(R.string.loading)
        Thread {
            try {
                // Local primeiro, remoto depois; guarda qual respondeu.
                val resolved = ClientHelper.resolveConnection(local, remote, null)
                    ?: throw IllegalStateException("no-address")
                val baseUrl = resolved.baseUrl
                val client = NuvoraClient(baseUrl, UrlConnectionTransport(baseUrl))
                val status = client.status()
                if (status.serverName.isEmpty()) throw IllegalStateException("not-nuvora")
                if (!status.setupDone) throw IllegalStateException("setup-not-done")
                val user = client.login(email, password)
                ClientHelper.saveSession(this, local, remote, resolved.which, client, user)
                runOnUiThread { openFiles() }
            } catch (error: Exception) {
                runOnUiThread {
                    statusView.text = when (error.message) {
                        "no-address" -> getString(R.string.no_address_responded)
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
        val field = UiKit.textField(this, getString(R.string.paste_link_hint))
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

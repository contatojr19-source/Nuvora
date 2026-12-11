package dev.nuvora.mobile

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Acesso remoto: mostra o endereço local, o endereço remoto, o modo de
 * publicação atual, a URL pública (quando houver) e o estado do Tailscale,
 * com botões para testar cada endereço. O modo de publicação e o estado do
 * Tailscale só aparecem para o admin (`GET /api/nuvora/remote-access` é
 * admin); os demais usuários veem os endereços e os testes.
 * Ativar o Funnel é feito na [AdminActivity] (só admin).
 */
class RemoteAccessActivity : Activity() {

    private lateinit var client: NuvoraClient
    private lateinit var statusView: TextView
    private lateinit var modeView: TextView
    private lateinit var publicUrlView: TextView
    private lateinit var tailscaleView: TextView
    private lateinit var loginButton: Button
    private var authUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = ClientHelper.clientFor(this)
        if (loaded == null) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        client = loaded
        buildUi()
        refresh()
    }

    private fun buildUi() {
        val (scroll, root) = UiKit.screenColumn(this)
        root.addView(UiKit.toolbar(this, getString(R.string.remote_access), getString(R.string.remote_access_desc)))

        val session = SessionStore(this).load()
        val addressesCard = UiKit.card(this)
        addressesCard.addView(
            UiKit.keyValue(
                this,
                getString(R.string.local_address),
                session?.localUrl ?: getString(R.string.not_set),
            ),
        )
        addressesCard.addView(
            UiKit.keyValue(
                this,
                getString(R.string.remote_address),
                session?.remoteUrl ?: getString(R.string.not_set),
            ),
        )
        root.addView(addressesCard)

        val publishCard = UiKit.card(this)
        modeView = UiKit.statusText(this)
        publishCard.addView(modeView)
        publicUrlView = UiKit.statusText(this)
        publishCard.addView(publicUrlView)
        tailscaleView = UiKit.statusText(this)
        publishCard.addView(tailscaleView)
        loginButton = UiKit.ghostButton(this, getString(R.string.open_tailscale_login)).apply {
            visibility = View.GONE
            setOnClickListener {
                val url = authUrl ?: return@setOnClickListener
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
        publishCard.addView(loginButton)
        root.addView(publishCard)

        val testRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        testRow.addView(UiKit.ghostButton(this, getString(R.string.test_local)).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, UiKit.dp(this@RemoteAccessActivity, 8), 0)
            }
            setOnClickListener { testAddress(local = true) }
        })
        testRow.addView(UiKit.ghostButton(this, getString(R.string.test_remote)).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(UiKit.dp(this@RemoteAccessActivity, 8), 0, 0, 0)
            }
            setOnClickListener { testAddress(local = false) }
        })
        root.addView(testRow)

        statusView = UiKit.statusText(this)
        root.addView(statusView)
        setContentView(scroll)
    }

    /** Testa um dos endereços guardados e diz se ele respondeu. */
    private fun testAddress(local: Boolean) {
        val session = SessionStore(this).load()
        val url = if (local) session?.localUrl else session?.remoteUrl
        if (url.isNullOrBlank()) {
            statusView.text = getString(R.string.not_set)
            return
        }
        statusView.text = getString(R.string.testing)
        Thread {
            val ok = ClientHelper.probeAddress(url)
            runOnUiThread {
                val label = if (local) {
                    getString(R.string.local_address)
                } else {
                    getString(R.string.remote_address)
                }
                statusView.text = if (ok) {
                    getString(R.string.test_ok, label)
                } else {
                    getString(R.string.test_failed, label)
                }
            }
        }.start()
    }

    /** Lê o estado do acesso remoto; sem ser admin, mostra só os endereços. */
    private fun refresh() {
        modeView.text = getString(R.string.loading)
        Thread {
            try {
                val status = client.getRemoteAccess()
                runOnUiThread { showStatus(status) }
            } catch (error: Exception) {
                runOnUiThread {
                    if (error is NuvoraApiException && (error.status == 401 || error.status == 403)) {
                        modeView.text = getString(R.string.admin_only_remote)
                        publicUrlView.text = ""
                        tailscaleView.text = ""
                    } else {
                        Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show()
                        modeView.text = ""
                    }
                }
            }
        }.start()
    }

    private fun showStatus(status: RemoteAccessStatus) {
        val modeLabel = when (status.serve) {
            "tailnet" -> getString(R.string.mode_tailnet)
            "funnel" -> getString(R.string.mode_funnel)
            else -> getString(R.string.mode_off)
        }
        modeView.text = getString(R.string.remote_access_mode, modeLabel)
        val publicUrl = RemoteAccessCore.publicUrlOf(status)
        publicUrlView.text = if (publicUrl != null) {
            getString(R.string.public_url_label, publicUrl)
        } else {
            getString(R.string.public_url_none)
        }
        tailscaleView.text = if (status.tailscaleEnabled) {
            getString(R.string.tailscale_state, status.state)
        } else {
            getString(R.string.tailscale_state, getString(R.string.mode_off))
        }
        authUrl = status.authUrl
        loginButton.visibility = if (status.loginRequired && status.authUrl != null) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (status.loginRequired) {
            statusView.text = getString(R.string.tailscale_login_required)
        }
    }
}

package dev.nuvora.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * Administração remota (só admin): usuários (editar quota/papel/desabilitar,
 * excluir — o servidor protege o último admin), convites (criar, mostrar o
 * link UMA vez na tela, revogar), sessões ativas (revogar), auditoria e
 * acesso remoto (ativar o Funnel e ver a URL pública).
 */
class AdminActivity : Activity() {

    private enum class Section { USERS, INVITES, SESSIONS, AUDIT }

    private lateinit var client: NuvoraClient
    private lateinit var listView: ListView
    private lateinit var newInviteButton: Button
    private lateinit var remoteStatusView: TextView
    private lateinit var remoteLoginButton: Button
    private val chipButtons = LinkedHashMap<Section, Button>()
    private var section = Section.USERS
    private var rows: List<String> = emptyList()
    private var users: List<NuvoraUser> = emptyList()
    private var invites: List<Invite> = emptyList()
    private var sessions: List<NuvoraSession> = emptyList()
    private var remoteAuthUrl: String? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = (convertView as? TextView) ?: TextView(this@AdminActivity).apply {
                background = UiKit.cardBackground(this@AdminActivity)
                setPadding(
                    UiKit.dp(this@AdminActivity, 16),
                    UiKit.dp(this@AdminActivity, 14),
                    UiKit.dp(this@AdminActivity, 16),
                    UiKit.dp(this@AdminActivity, 14),
                )
                textSize = 15f
                setTextColor(UiKit.TEXT)
            }
            view.text = rows[position]
            return view
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = ClientHelper.clientFor(this)
        val user = ClientHelper.currentUser(this)
        if (loaded == null || user?.isAdmin != true) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        client = loaded
        buildUi()
        refresh()
        refreshRemoteStatus()
    }

    /** Mostra o estado atual do acesso remoto ao abrir a tela. */
    private fun refreshRemoteStatus() {
        remoteStatusView.text = getString(R.string.loading)
        Thread {
            try {
                val status = client.getRemoteAccess()
                runOnUiThread { showRemoteStatus(status, enabled = false) }
            } catch (error: Exception) {
                runOnUiThread {
                    remoteStatusView.text = ClientHelper.friendlyError(this, error)
                }
            }
        }.start()
    }

    private fun buildUi() {
        val root = UiKit.screenRoot(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.CARD)
            setPadding(UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8))
        }
        header.addView(TextView(this).apply {
            text = getString(R.string.admin)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.TEXT)
        })
        root.addView(header)
        root.addView(UiKit.divider(this))

        val (chipScroll, tabs) = UiKit.chipRow(this)
        for ((labelRes, target) in listOf(
            R.string.users to Section.USERS,
            R.string.invites to Section.INVITES,
            R.string.sessions to Section.SESSIONS,
            R.string.audit to Section.AUDIT,
        )) {
            val chip = UiKit.chip(this, getString(labelRes), target == section).apply {
                setOnClickListener { section = target; refresh() }
            }
            chipButtons[target] = chip
            tabs.addView(chip)
        }
        root.addView(chipScroll)

        val remoteCard = UiKit.card(this).apply {
            val params = layoutParams as LinearLayout.LayoutParams
            params.setMargins(UiKit.dp(this@AdminActivity, 16), 0, UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 12))
            layoutParams = params
        }
        remoteCard.addView(TextView(this).apply {
            text = getString(R.string.remote_access)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.TEXT)
            setPadding(0, 0, 0, UiKit.dp(this@AdminActivity, 8))
        })
        remoteStatusView = UiKit.statusText(this)
        remoteCard.addView(remoteStatusView)
        remoteCard.addView(UiKit.primaryButton(this, getString(R.string.enable_remote_access)).apply {
            setOnClickListener { enableRemoteAccess() }
        })
        remoteLoginButton = UiKit.ghostButton(this, getString(R.string.open_tailscale_login)).apply {
            visibility = View.GONE
            setOnClickListener {
                val url = remoteAuthUrl ?: return@setOnClickListener
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
        remoteCard.addView(remoteLoginButton)
        root.addView(remoteCard)

        newInviteButton = UiKit.ghostButton(this, getString(R.string.create_invite)).apply {
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            params.setMargins(UiKit.dp(this@AdminActivity, 16), 0, UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8))
            layoutParams = params
            setOnClickListener { createInviteDialog() }
        }
        root.addView(newInviteButton)
        listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            adapter = this@AdminActivity.adapter
            divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            dividerHeight = UiKit.dp(this@AdminActivity, 8)
            setPadding(
                UiKit.dp(this@AdminActivity, 16),
                UiKit.dp(this@AdminActivity, 4),
                UiKit.dp(this@AdminActivity, 16),
                UiKit.dp(this@AdminActivity, 8),
            )
            clipToPadding = false
            setOnItemClickListener { _, _, position, _ -> onRowClick(position) }
        }
        root.addView(listView)
        setContentView(root)
    }

    /**
     * Ativa o acesso remoto (`POST /api/nuvora/remote-access` com
     * `serve=funnel`): mostra a URL pública e, quando o Tailscale precisa
     * de login, o link para abrir no navegador.
     */
    private fun enableRemoteAccess() {
        remoteStatusView.text = getString(R.string.loading)
        Thread {
            try {
                val status = client.setRemoteAccess("funnel")
                runOnUiThread { showRemoteStatus(status, enabled = true) }
            } catch (error: Exception) {
                runOnUiThread {
                    remoteStatusView.text = ClientHelper.friendlyError(this, error)
                }
            }
        }.start()
    }

    private fun showRemoteStatus(status: RemoteAccessStatus, enabled: Boolean) {
        val publicUrl = RemoteAccessCore.publicUrlOf(status)
        remoteStatusView.text = if (publicUrl != null) {
            if (enabled) {
                getString(R.string.remote_access_enabled, publicUrl)
            } else {
                getString(R.string.public_url_label, publicUrl)
            }
        } else if (status.loginRequired) {
            getString(R.string.tailscale_login_required)
        } else {
            getString(R.string.public_url_none)
        }
        remoteAuthUrl = status.authUrl
        remoteLoginButton.visibility = if (status.loginRequired && status.authUrl != null) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun refresh() {
        newInviteButton.visibility = if (section == Section.INVITES) View.VISIBLE else View.GONE
        for ((target, chip) in chipButtons) {
            val selected = target == section
            UiKit.styleChip(this, chip, selected)
            chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        Thread {
            try {
                when (section) {
                    Section.USERS -> {
                        users = client.listUsers()
                        showRows(users.map { user ->
                            val quota = if (user.hasUnlimitedQuota) {
                                getString(R.string.quota_unlimited, ClientHelper.formatBytes(user.usedBytes))
                            } else {
                                getString(
                                    R.string.quota_used,
                                    ClientHelper.formatBytes(user.usedBytes),
                                    ClientHelper.formatBytes(user.quotaBytes),
                                )
                            }
                            "${user.name} — ${user.email} (${user.role}) — $quota" +
                                if (user.disabled) " — " + getString(R.string.disabled) else ""
                        })
                    }
                    Section.INVITES -> {
                        invites = client.listInvites()
                        showRows(invites.map { invite ->
                            val state = if (invite.isUsed) getString(R.string.invite_used)
                            else getString(R.string.invite_pending)
                            "${invite.email} (${invite.role}) — $state"
                        })
                    }
                    Section.SESSIONS -> {
                        sessions = client.listSessions()
                        showRows(sessions.map { session ->
                            val who = session.userEmail ?: session.userId
                            "$who — ${session.ip ?: ""} — ${ClientHelper.formatDate(session.createdAt)}"
                        })
                    }
                    Section.AUDIT -> {
                        val events = client.audit(50)
                        showRows(events.map { event ->
                            "${event.action} — ${event.detail ?: ""} — ${ClientHelper.formatDate(event.createdAt)}"
                        })
                    }
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun showRows(newRows: List<String>) {
        runOnUiThread {
            rows = newRows
            adapter.notifyDataSetChanged()
            if (rows.isEmpty()) {
                Toast.makeText(
                    this,
                    when (section) {
                        Section.USERS -> R.string.no_users
                        Section.INVITES -> R.string.no_invites
                        Section.SESSIONS -> R.string.no_sessions
                        Section.AUDIT -> R.string.no_audit_events
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun onRowClick(position: Int) {
        when (section) {
            Section.USERS -> if (position < users.size) editUserDialog(users[position])
            Section.INVITES -> if (position < invites.size) revokeInviteDialog(invites[position])
            Section.SESSIONS -> if (position < sessions.size) revokeSessionDialog(sessions[position])
            Section.AUDIT -> Unit
        }
    }

    private fun runAdminOp(op: () -> Unit) {
        Thread {
            try {
                op()
                runOnUiThread { refresh() }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun editUserDialog(user: NuvoraUser) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8), UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8))
        }
        val nameField = UiKit.textField(this, getString(R.string.user_name)).apply { setText(user.name) }
        val quotaField = UiKit.textField(this, getString(R.string.quota_mb)).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(if (user.quotaBytes == 0L) "0" else (user.quotaBytes / 1024L / 1024L).toString())
        }
        val disabledBox = CheckBox(this).apply {
            text = getString(R.string.disabled)
            isChecked = user.disabled
        }
        box.addView(UiKit.labeled(this, getString(R.string.user_name), nameField))
        box.addView(UiKit.labeled(this, getString(R.string.quota_mb), quotaField))
        box.addView(disabledBox)
        var role = user.role
        AlertDialog.Builder(this)
            .setTitle(user.email)
            .setView(box)
            .setSingleChoiceItems(
                arrayOf(getString(R.string.role_member), getString(R.string.role_admin)),
                if (role == "admin") 1 else 0,
            ) { _, which -> role = if (which == 1) "admin" else "member" }
            .setPositiveButton(R.string.save) { _, _ ->
                val quotaMb = quotaField.text.toString().toLongOrNull()
                runAdminOp {
                    client.updateUser(
                        user.id,
                        UserUpdate(
                            name = nameField.text.toString().trim().takeIf { it.isNotEmpty() },
                            quotaBytes = quotaMb?.times(1024L * 1024L),
                            role = role,
                            disabled = disabledBox.isChecked,
                        ),
                    )
                }
            }
            .setNeutralButton(R.string.delete_user) { _, _ -> deleteUserDialog(user) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteUserDialog(user: NuvoraUser) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_user)
            .setMessage(getString(R.string.delete_user_confirm, user.email))
            .setPositiveButton(R.string.delete_user) { _, _ ->
                runAdminOp { client.deleteUser(user.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun createInviteDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8), UiKit.dp(this@AdminActivity, 16), UiKit.dp(this@AdminActivity, 8))
        }
        val emailField = UiKit.emailField(this, getString(R.string.email))
        val quotaField = UiKit.textField(this, getString(R.string.quota_mb)).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("0")
        }
        box.addView(UiKit.labeled(this, getString(R.string.email), emailField))
        box.addView(UiKit.labeled(this, getString(R.string.quota_mb), quotaField))
        var role = "member"
        AlertDialog.Builder(this)
            .setTitle(R.string.create_invite)
            .setView(box)
            .setSingleChoiceItems(
                arrayOf(getString(R.string.role_member), getString(R.string.role_admin)),
                0,
            ) { _, which -> role = if (which == 1) "admin" else "member" }
            .setPositiveButton(R.string.create) { _, _ ->
                val email = emailField.text.toString().trim()
                val quotaMb = quotaField.text.toString().toLongOrNull() ?: 0L
                Thread {
                    try {
                        val invite = client.createInvite(
                            email,
                            role,
                            if (quotaMb == 0L) null else quotaMb * 1024L * 1024L,
                        )
                        runOnUiThread {
                            // O link/token só aparece aqui, uma vez.
                            AlertDialog.Builder(this)
                                .setTitle(R.string.create_invite)
                                .setMessage(getString(R.string.invite_created, invite.link ?: invite.id))
                                .setPositiveButton(R.string.ok, null)
                                .show()
                            refresh()
                        }
                    } catch (error: Exception) {
                        runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
                    }
                }.start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun revokeInviteDialog(invite: Invite) {
        AlertDialog.Builder(this)
            .setTitle(R.string.revoke)
            .setMessage(getString(R.string.revoke_confirm, invite.email))
            .setPositiveButton(R.string.revoke) { _, _ ->
                runAdminOp { client.deleteInvite(invite.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun revokeSessionDialog(session: NuvoraSession) {
        AlertDialog.Builder(this)
            .setTitle(R.string.revoke)
            .setMessage(getString(R.string.revoke_confirm, session.userEmail ?: session.userId))
            .setPositiveButton(R.string.revoke) { _, _ ->
                runAdminOp { client.revokeSession(session.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

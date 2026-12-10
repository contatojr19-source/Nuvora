package dev.nuvora.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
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
 * link UMA vez na tela, revogar), sessões ativas (revogar) e auditoria.
 */
class AdminActivity : Activity() {

    private enum class Section { USERS, INVITES, SESSIONS, AUDIT }

    private lateinit var client: NuvoraClient
    private lateinit var listView: ListView
    private lateinit var newInviteButton: Button
    private var section = Section.USERS
    private var rows: List<String> = emptyList()
    private var users: List<NuvoraUser> = emptyList()
    private var invites: List<Invite> = emptyList()
    private var sessions: List<NuvoraSession> = emptyList()

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = (convertView as? TextView) ?: TextView(this@AdminActivity).apply {
                setPadding(16, 20, 16, 20)
                textSize = 15f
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
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply {
            text = getString(R.string.admin)
            textSize = 24f
            setPadding(16, 16, 16, 8)
        })
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((labelRes, target) in listOf(
            R.string.users to Section.USERS,
            R.string.invites to Section.INVITES,
            R.string.sessions to Section.SESSIONS,
            R.string.audit to Section.AUDIT,
        )) {
            tabs.addView(Button(this).apply {
                text = getString(labelRes)
                setOnClickListener { section = target; refresh() }
            })
        }
        root.addView(tabs)
        newInviteButton = Button(this).apply {
            text = getString(R.string.create_invite)
            setOnClickListener { createInviteDialog() }
        }
        root.addView(newInviteButton)
        listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            adapter = this@AdminActivity.adapter
            setOnItemClickListener { _, _, position, _ -> onRowClick(position) }
        }
        root.addView(listView)
        setContentView(root)
    }

    private fun refresh() {
        newInviteButton.visibility = if (section == Section.INVITES) View.VISIBLE else View.GONE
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
            setPadding(32, 16, 32, 16)
        }
        val nameField = EditText(this).apply { setText(user.name) }
        val quotaField = EditText(this).apply {
            hint = getString(R.string.quota_mb)
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(if (user.quotaBytes == 0L) "0" else (user.quotaBytes / 1024L / 1024L).toString())
        }
        val disabledBox = CheckBox(this).apply {
            text = getString(R.string.disabled)
            isChecked = user.disabled
        }
        box.addView(TextView(this).apply { text = getString(R.string.user_name) })
        box.addView(nameField)
        box.addView(TextView(this).apply { text = getString(R.string.quota_mb) })
        box.addView(quotaField)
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
            setPadding(32, 16, 32, 16)
        }
        val emailField = EditText(this).apply {
            hint = getString(R.string.email)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val quotaField = EditText(this).apply {
            hint = getString(R.string.quota_mb)
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("0")
        }
        box.addView(emailField)
        box.addView(quotaField)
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

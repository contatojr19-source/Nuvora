package dev.nuvora.mobile

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Ajustes: backup automático (liga/desliga, só no Wi-Fi, fazer agora),
 * informações do servidor, acesso remoto, uso de armazenamento, troca de
 * senha e logout (só desta sessão ou de todos os aparelhos).
 */
class SettingsActivity : Activity() {

    private lateinit var client: NuvoraClient
    private lateinit var serverView: TextView
    private lateinit var storageView: TextView
    private lateinit var backupBox: CheckBox
    private lateinit var wifiBox: CheckBox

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
        refreshInfo()
    }

    private fun buildUi() {
        val (scroll, root) = UiKit.screenColumn(this)
        root.addView(UiKit.toolbar(this, getString(R.string.settings)))

        root.addView(UiKit.sectionTitle(this, getString(R.string.section_server)))
        val serverCard = UiKit.card(this)
        serverView = UiKit.statusText(this)
        serverCard.addView(serverView)
        storageView = UiKit.statusText(this)
        serverCard.addView(storageView)
        serverCard.addView(UiKit.ghostButton(this, getString(R.string.remote_access)).apply {
            setOnClickListener { startActivity(Intent(this@SettingsActivity, RemoteAccessActivity::class.java)) }
        })
        val remoteDesc = TextView(this).apply {
            text = getString(R.string.remote_access_desc)
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
        }
        serverCard.addView(remoteDesc)
        root.addView(serverCard)

        root.addView(UiKit.sectionTitle(this, getString(R.string.section_backup)))
        val backupCard = UiKit.card(this)
        val store = BackupStore(this)
        backupBox = CheckBox(this).apply {
            text = getString(R.string.backup_enable)
            isChecked = store.backupEnabled
            setOnCheckedChangeListener { _, checked ->
                if (checked && !hasMediaPermission()) {
                    requestPermissions(mediaPermissions(), REQUEST_MEDIA)
                    return@setOnCheckedChangeListener
                }
                applyBackupEnabled(checked)
            }
        }
        backupCard.addView(backupBox)
        wifiBox = CheckBox(this).apply {
            text = getString(R.string.backup_wifi_only)
            isChecked = store.wifiOnly
            setOnCheckedChangeListener { _, checked ->
                BackupStore(this@SettingsActivity).wifiOnly = checked
                BackupScheduler.schedule(this@SettingsActivity)
            }
        }
        backupCard.addView(wifiBox)
        backupCard.addView(UiKit.primaryButton(this, getString(R.string.backup_now)).apply {
            setOnClickListener {
                if (!hasMediaPermission()) {
                    requestPermissions(mediaPermissions(), REQUEST_MEDIA)
                    return@setOnClickListener
                }
                BackupScheduler.runNow(this@SettingsActivity)
                Toast.makeText(this@SettingsActivity, R.string.backup_started, Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(backupCard)

        root.addView(UiKit.sectionTitle(this, getString(R.string.section_account)))
        val accountCard = UiKit.card(this)
        accountCard.addView(UiKit.ghostButton(this, getString(R.string.change_password)).apply {
            setOnClickListener { changePasswordDialog() }
        })
        accountCard.addView(UiKit.ghostButton(this, getString(R.string.sign_out)).apply {
            setOnClickListener { signOut(all = false) }
        })
        accountCard.addView(UiKit.dangerButton(this, getString(R.string.sign_out_all)).apply {
            setOnClickListener { signOut(all = true) }
        })
        root.addView(accountCard)
        setContentView(scroll)
    }

    private fun applyBackupEnabled(enabled: Boolean) {
        BackupStore(this).backupEnabled = enabled
        if (enabled) {
            BackupScheduler.schedule(this)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFY)
            }
        } else {
            BackupScheduler.cancel(this)
        }
    }

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasMediaPermission(): Boolean =
        mediaPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MEDIA) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                backupBox.isChecked = true
                applyBackupEnabled(true)
            } else {
                backupBox.isChecked = false
                Toast.makeText(this, R.string.backup_permission_needed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshInfo() {
        Thread {
            try {
                val status = client.status()
                val storage = client.storage()
                runOnUiThread {
                    serverView.text = getString(R.string.server_info, status.serverName, status.version)
                    storageView.text = getString(
                        R.string.quota_used,
                        ClientHelper.formatBytes(storage.usedBytes),
                        ClientHelper.formatBytes(storage.totalBytes),
                    )
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun changePasswordDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@SettingsActivity, 16), UiKit.dp(this@SettingsActivity, 8), UiKit.dp(this@SettingsActivity, 16), UiKit.dp(this@SettingsActivity, 8))
        }
        val current = UiKit.passwordField(this, getString(R.string.current_password))
        val next = UiKit.passwordField(this, getString(R.string.new_password))
        val confirm = UiKit.passwordField(this, getString(R.string.confirm_password))
        box.addView(UiKit.labeled(this, getString(R.string.current_password), current))
        box.addView(UiKit.labeled(this, getString(R.string.new_password), next))
        box.addView(UiKit.labeled(this, getString(R.string.confirm_password), confirm))
        AlertDialog.Builder(this)
            .setTitle(R.string.change_password)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                Thread {
                    try {
                        val user = client.changePassword(
                            current.text.toString(),
                            next.text.toString(),
                            confirm.text.toString(),
                        )
                        val session = SessionStore(this).load()
                        if (session != null) ClientHelper.saveSession(this, session.baseUrl, client, user)
                        runOnUiThread { Toast.makeText(this, R.string.password_changed, Toast.LENGTH_SHORT).show() }
                    } catch (error: Exception) {
                        runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
                    }
                }.start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun signOut(all: Boolean) {
        Thread {
            try {
                if (all) client.logoutAll() else client.logout()
            } catch (error: Exception) {
                // Logout local vale mesmo sem rede: a sessão morre no aparelho.
            }
            SessionStore(this).clear()
            BackupScheduler.cancel(this)
            runOnUiThread {
                Toast.makeText(this, R.string.signed_out, Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }.start()
    }

    companion object {
        private const val REQUEST_MEDIA = 3
        private const val REQUEST_NOTIFY = 4
    }
}

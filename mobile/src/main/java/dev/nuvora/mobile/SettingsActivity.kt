package dev.nuvora.mobile

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Ajustes: backup automático (liga/desliga, só no Wi-Fi, fazer agora),
 * informações do servidor, uso de armazenamento, troca de senha e logout
 * (só desta sessão ou de todos os aparelhos).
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.settings)
            textSize = 24f
        })
        serverView = TextView(this)
        root.addView(serverView)
        storageView = TextView(this)
        root.addView(storageView)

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
        root.addView(backupBox)
        wifiBox = CheckBox(this).apply {
            text = getString(R.string.backup_wifi_only)
            isChecked = store.wifiOnly
            setOnCheckedChangeListener { _, checked ->
                BackupStore(this@SettingsActivity).wifiOnly = checked
                BackupScheduler.schedule(this@SettingsActivity)
            }
        }
        root.addView(wifiBox)
        root.addView(Button(this).apply {
            text = getString(R.string.backup_now)
            setOnClickListener {
                if (!hasMediaPermission()) {
                    requestPermissions(mediaPermissions(), REQUEST_MEDIA)
                    return@setOnClickListener
                }
                BackupScheduler.runNow(this@SettingsActivity)
                Toast.makeText(this@SettingsActivity, R.string.backup_started, Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.change_password)
            setOnClickListener { changePasswordDialog() }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.sign_out)
            setOnClickListener { signOut(all = false) }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.sign_out_all)
            setOnClickListener { signOut(all = true) }
        })
        setContentView(root)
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
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val current = EditText(this).apply {
            hint = getString(R.string.current_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val next = EditText(this).apply {
            hint = getString(R.string.new_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val confirm = EditText(this).apply {
            hint = getString(R.string.confirm_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(current)
        box.addView(next)
        box.addView(confirm)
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

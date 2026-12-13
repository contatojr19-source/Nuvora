package dev.nuvora.mobile

import android.app.AlertDialog
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.io.File
import java.io.FileOutputStream

/**
 * Arquivos do Nuvora: lista a raiz e as pastas, busca, favoritos, recentes
 * e lixeira (`GET /api/nuvora/trash`); criar pasta, renomear, mover para a
 * lixeira, restaurar, excluir para sempre e favoritar. Foto abre o
 * visualizador; vídeo baixa e reproduz no visualizador. O botão de envio
 * usa o seletor do sistema e sobe por TUS com progresso. Miniaturas são
 * geradas localmente a partir dos bytes baixados (a API não tem thumbnail).
 * As abas são chips (Todos / Favoritos / Recentes / Lixeira) e cada arquivo
 * é um cartão com miniatura, nome e descrição.
 */
class FilesActivity : ComponentActivity() {

    private enum class Mode { BROWSE, SEARCH, FAVORITES, RECENT, TRASH }

    private lateinit var client: NuvoraClient
    private lateinit var titleView: TextView
    private lateinit var quotaView: TextView
    private lateinit var listView: ListView
    private lateinit var searchField: EditText
    private val chipButtons = LinkedHashMap<Mode, Button>()

    private var mode = Mode.BROWSE
    private var files: List<NuvoraFile> = emptyList()
    private val folderStack = ArrayDeque<String?>()
    private val folderTitles = ArrayDeque<String>()
    private val thumbs = HashMap<String, Bitmap>()
    private val thumbLoading = HashSet<String>()

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = files.size
        override fun getItem(position: Int): Any = files[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val file = files[position]
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@FilesActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                background = UiKit.cardBackground(this@FilesActivity)
                setPadding(
                    UiKit.dp(this@FilesActivity, 12),
                    UiKit.dp(this@FilesActivity, 12),
                    UiKit.dp(this@FilesActivity, 12),
                    UiKit.dp(this@FilesActivity, 12),
                )
            }
            row.removeAllViews()
            val thumb = thumbs[file.id]
            val thumbView = ImageView(this@FilesActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    UiKit.dp(this@FilesActivity, 56),
                    UiKit.dp(this@FilesActivity, 56),
                )
                if (thumb != null) {
                    setImageBitmap(thumb)
                } else {
                    setBackgroundColor(UiKit.BLUE_SOFT)
                }
            }
            row.addView(thumbView)
            val texts = LinearLayout(this@FilesActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(UiKit.dp(this@FilesActivity, 12), 0, 0, 0)
            }
            texts.addView(TextView(this@FilesActivity).apply {
                text = file.name
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(UiKit.TEXT)
            })
            texts.addView(TextView(this@FilesActivity).apply {
                text = describe(file)
                textSize = 13f
                setTextColor(UiKit.TEXT_SECONDARY)
            })
            row.addView(texts)
            if (file.isImage()) loadThumb(file)
            return row
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = ClientHelper.clientFor(this)
        if (loaded == null) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        client = loaded
        // Voltar do sistema (botão e gesto): o onBackPressed() depreciado não é mais
        // chamado para gestos a partir da API 33 (lint GestureBackNavigation). O
        // dispatcher funciona em todas as APIs (minSdk 26) e usa o predictive back
        // na 33+; ver navigateUp().
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!navigateUp()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        buildUi()
        refresh()
        refreshQuota()
        // Aviso de atualização: app do celular e servidor conectado.
        UpdateNotice.checkOnOpen(this) { runCatching { client.status() }.getOrNull() }
    }

    private fun buildUi() {
        val root = UiKit.screenRoot(this)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.CARD)
            setPadding(UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 8))
        }
        titleView = TextView(this).apply {
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.TEXT)
        }
        header.addView(titleView)
        quotaView = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@FilesActivity, 2), 0, 0)
        }
        header.addView(quotaView)
        root.addView(header)
        root.addView(UiKit.divider(this))

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 12), UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 4))
        }
        searchField = UiKit.textField(this, getString(R.string.search_hint)).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchRow.addView(searchField)
        val searchButton = UiKit.ghostButton(this, getString(R.string.search)).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(UiKit.dp(this@FilesActivity, 8), 0, 0, 0) }
            setOnClickListener {
                mode = Mode.SEARCH
                refresh()
            }
        }
        searchRow.addView(searchButton)
        root.addView(searchRow)

        val (chipScroll, modesRow) = UiKit.chipRow(this)
        for ((labelRes, target) in listOf(
            R.string.tab_all to Mode.BROWSE,
            R.string.tab_favorites to Mode.FAVORITES,
            R.string.tab_recent to Mode.RECENT,
            R.string.tab_trash to Mode.TRASH,
        )) {
            val chip = UiKit.chip(this, getString(labelRes), target == mode).apply {
                setOnClickListener {
                    mode = target
                    if (target == Mode.BROWSE) {
                        folderStack.clear()
                        folderTitles.clear()
                    }
                    refresh()
                }
            }
            chipButtons[target] = chip
            modesRow.addView(chip)
        }
        root.addView(chipScroll)

        listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            adapter = this@FilesActivity.adapter
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = UiKit.dp(this@FilesActivity, 8)
            setPadding(
                UiKit.dp(this@FilesActivity, 16),
                UiKit.dp(this@FilesActivity, 4),
                UiKit.dp(this@FilesActivity, 16),
                UiKit.dp(this@FilesActivity, 8),
            )
            clipToPadding = false
            setOnItemClickListener { _, _, position, _ -> openFile(files[position]) }
            setOnItemLongClickListener { _, _, position, _ ->
                showActions(files[position])
                true
            }
        }
        root.addView(listView)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiKit.CARD)
            setPadding(UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 12), UiKit.dp(this@FilesActivity, 16), UiKit.dp(this@FilesActivity, 12))
        }
        bottom.addView(UiKit.primaryButton(this, getString(R.string.upload)).apply {
            layoutParams = bottomButtonParams()
            setOnClickListener { pickFiles() }
        })
        bottom.addView(UiKit.ghostButton(this, getString(R.string.create_folder)).apply {
            layoutParams = bottomButtonParams()
            setOnClickListener { createFolderDialog() }
        })
        bottom.addView(UiKit.ghostButton(this, getString(R.string.settings)).apply {
            layoutParams = bottomButtonParams()
            setOnClickListener { startActivity(Intent(this@FilesActivity, SettingsActivity::class.java)) }
        })
        val user = ClientHelper.currentUser(this)
        if (user?.isAdmin == true) {
            bottom.addView(UiKit.ghostButton(this, getString(R.string.admin)).apply {
                layoutParams = bottomButtonParams()
                setOnClickListener { startActivity(Intent(this@FilesActivity, AdminActivity::class.java)) }
            })
        }
        root.addView(bottom)
        setContentView(root)
    }

    /** Botões da barra inferior dividem a largura em partes iguais. */
    private fun bottomButtonParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(UiKit.dp(this@FilesActivity, 4), 0, UiKit.dp(this@FilesActivity, 4), 0)
        }

    private fun describe(file: NuvoraFile): String {
        val kind = when {
            file.isFolder -> getString(R.string.folder)
            file.isImage() -> getString(R.string.photo)
            file.isVideo() -> getString(R.string.video)
            else -> file.mime ?: ""
        }
        val size = if (file.isFolder) "" else " — " + ClientHelper.formatBytes(file.sizeBytes)
        val star = if (file.favorite) " ★" else ""
        return kind + size + star
    }

    private fun currentParentId(): String? = folderStack.lastOrNull()

    private fun refresh() {
        titleView.text = when (mode) {
            Mode.BROWSE -> folderTitles.lastOrNull() ?: getString(R.string.files_title)
            Mode.SEARCH -> getString(R.string.search)
            Mode.FAVORITES -> getString(R.string.tab_favorites)
            Mode.RECENT -> getString(R.string.tab_recent)
            Mode.TRASH -> getString(R.string.tab_trash)
        }
        for ((target, chip) in chipButtons) {
            val selected = target == mode
            UiKit.styleChip(this, chip, selected)
            chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        Thread {
            try {
                val result = when (mode) {
                    Mode.BROWSE -> client.listFiles(parentId = currentParentId())
                    Mode.SEARCH -> client.listFiles(query = searchField.text.toString())
                    Mode.FAVORITES -> client.listFiles(favorites = true)
                    Mode.RECENT -> client.listFiles(recent = true)
                    Mode.TRASH -> FileList(client.listTrash(), null)
                }
                runOnUiThread {
                    files = result.files
                    thumbs.clear()
                    thumbLoading.clear()
                    adapter.notifyDataSetChanged()
                    if (files.isEmpty()) {
                        Toast.makeText(
                            this,
                            if (mode == Mode.TRASH) R.string.trash_empty else R.string.folder_empty,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun refreshQuota() {
        Thread {
            try {
                val storage = client.storage()
                runOnUiThread {
                    quotaView.text = getString(
                        R.string.quota_used,
                        ClientHelper.formatBytes(storage.usedBytes),
                        ClientHelper.formatBytes(storage.totalBytes),
                    )
                }
            } catch (error: Exception) {
                // Quota é informativa: falha silenciosa.
            }
        }.start()
    }

    private fun openFile(file: NuvoraFile) {
        if (file.isFolder) {
            folderStack.addLast(file.id)
            folderTitles.addLast(file.name)
            mode = Mode.BROWSE
            refresh()
            return
        }
        val intent = Intent(this, PhotoViewerActivity::class.java).apply {
            putExtra(PhotoViewerActivity.EXTRA_FILE_ID, file.id)
            putExtra(PhotoViewerActivity.EXTRA_NAME, file.name)
            putExtra(PhotoViewerActivity.EXTRA_MIME, file.mime ?: "")
        }
        startActivity(intent)
    }

    /**
     * Volta um nível: sai do modo atual para a navegação, ou sobe uma pasta.
     * Retorna false quando já está na raiz — aí o sistema fecha a tela.
     */
    private fun navigateUp(): Boolean {
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE
            refresh()
            return true
        }
        if (folderStack.isNotEmpty()) {
            folderStack.removeLast()
            folderTitles.removeLast()
            refresh()
            return true
        }
        return false
    }

    private fun showActions(file: NuvoraFile) {
        val items = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (mode != Mode.TRASH) {
            items.add(getString(R.string.rename))
            actions.add { renameDialog(file) }
            items.add(getString(R.string.move_to_trash))
            actions.add { runFileOp { client.trash(file.id) } }
            items.add(if (file.favorite) getString(R.string.unfavorite) else getString(R.string.favorite))
            actions.add { runFileOp { client.favorite(file.id, !file.favorite) } }
        } else {
            items.add(getString(R.string.restore))
            actions.add { runFileOp { client.restore(file.id) } }
            items.add(getString(R.string.delete_forever))
            actions.add { deleteForeverDialog(file) }
        }
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runFileOp(op: () -> Unit) {
        Thread {
            try {
                op()
                runOnUiThread { refresh() }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun createFolderDialog() {
        val field = UiKit.textField(this, getString(R.string.folder_name))
        AlertDialog.Builder(this)
            .setTitle(R.string.create_folder)
            .setView(field)
            .setPositiveButton(R.string.create) { _, _ ->
                val name = field.text.toString().trim()
                if (name.isNotEmpty()) runFileOp { client.mkdir(currentParentId(), name) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renameDialog(file: NuvoraFile) {
        val field = UiKit.textField(this, "").apply { setText(file.name) }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(field)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = field.text.toString().trim()
                if (name.isNotEmpty() && name != file.name) runFileOp { client.rename(file.id, name) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteForeverDialog(file: NuvoraFile) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_forever)
            .setMessage(getString(R.string.delete_confirm, file.name))
            .setPositiveButton(R.string.delete_forever) { _, _ -> runFileOp { client.delete(file.id) } }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Seletor do sistema: várias fotos e vídeos de uma vez. */
    private fun pickFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(intent, REQUEST_PICK_FILES)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK_FILES || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        }
        data.data?.let { uris.add(it) }
        for (uri in uris) uploadPicked(uri)
    }

    private fun uploadPicked(uri: Uri) {
        Thread {
            try {
                val temp = copyToTempFile(uri) ?: return@Thread
                val parentId = if (mode == Mode.BROWSE) currentParentId() else null
                val result = TusUploader.upload(client, temp, parentId) { sent, total ->
                    runOnUiThread {
                        titleView.text = getString(
                            R.string.uploading,
                            temp.name,
                            (sent * 100 / total).toInt(),
                        )
                    }
                }
                temp.delete()
                runOnUiThread {
                    if (result.duplicateOf != null) {
                        Toast.makeText(this, R.string.upload_duplicate, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, R.string.upload_done, Toast.LENGTH_SHORT).show()
                    }
                    refresh()
                    refreshQuota()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        getString(R.string.upload_failed, ClientHelper.friendlyError(this, error)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    /** Copia o conteúdo escolhido para um arquivo temporário (o TUS precisa de File). */
    private fun copyToTempFile(uri: Uri): File? {
        val name = queryDisplayName(uri) ?: "upload"
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val temp = File(cacheDir, "upload-$safeName")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { output -> input.copyTo(output) }
        } ?: return null
        return temp
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            } else null
        } catch (error: Exception) {
            null
        } finally {
            cursor?.close()
        }
    }

    /** Miniatura local: usa o cache ou baixa o arquivo e gera a partir dele. */
    private fun loadThumb(file: NuvoraFile) {
        val cached = ThumbnailHelper.cachedThumb(this, file.id)
        if (cached != null) {
            thumbs[file.id] = cached
            return
        }
        if (!thumbLoading.add(file.id)) return
        Thread {
            try {
                val target = File(cacheDir, "thumb-src-" + file.id.replace(Regex("[^A-Za-z0-9_-]"), "_"))
                if (!target.exists()) {
                    client.download(file.id).stream.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                }
                val thumb = ThumbnailHelper.generateThumb(this, file.id, target)
                runOnUiThread {
                    if (thumb != null) {
                        thumbs[file.id] = thumb
                        adapter.notifyDataSetChanged()
                    }
                }
            } catch (error: Exception) {
                // Sem miniatura: a linha continua com o nome do arquivo.
            } finally {
                thumbLoading.remove(file.id)
            }
        }.start()
    }

    private fun NuvoraFile.isImage(): Boolean = (mime ?: "").startsWith("image/")
    private fun NuvoraFile.isVideo(): Boolean = (mime ?: "").startsWith("video/")

    companion object {
        private const val REQUEST_PICK_FILES = 2
    }
}

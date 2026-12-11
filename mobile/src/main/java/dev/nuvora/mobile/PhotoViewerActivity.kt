package dev.nuvora.mobile

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import java.io.FileOutputStream

/**
 * Visualizador: baixa o arquivo para o `cacheDir` (o download devolve
 * stream, sem carregar o arquivo em RAM) e exibe — foto com downscale,
 * vídeo com `VideoView` a partir do arquivo em cache.
 */
class PhotoViewerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val client = ClientHelper.clientFor(this)
        val fileId = intent.getStringExtra(EXTRA_FILE_ID)
        val name = intent.getStringExtra(EXTRA_NAME) ?: ""
        val mime = intent.getStringExtra(EXTRA_MIME) ?: ""
        if (client == null || fileId == null) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        val root = UiKit.screenRoot(this)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.CARD)
            setPadding(UiKit.dp(this@PhotoViewerActivity, 16), UiKit.dp(this@PhotoViewerActivity, 16), UiKit.dp(this@PhotoViewerActivity, 16), UiKit.dp(this@PhotoViewerActivity, 8))
        }
        val title = TextView(this).apply {
            text = name
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(UiKit.TEXT)
        }
        header.addView(title)
        val status = TextView(this).apply {
            text = getString(R.string.loading)
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@PhotoViewerActivity, 2), 0, 0)
        }
        header.addView(status)
        root.addView(header)
        root.addView(UiKit.divider(this))
        setContentView(root)

        Thread {
            try {
                val target = File(cacheDir, "view-" + fileId.replace(Regex("[^A-Za-z0-9_-]"), "_"))
                if (!target.exists()) {
                    client.download(fileId).stream.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                }
                runOnUiThread {
                    status.text = ""
                    if (mime.startsWith("image/")) {
                        val bitmap = ThumbnailHelper.decodeDownscaled(target, ThumbnailHelper.VIEWER_SIZE_PX)
                        if (bitmap == null) {
                            Toast.makeText(this, R.string.photo_viewer_error, Toast.LENGTH_LONG).show()
                            finish()
                            return@runOnUiThread
                        }
                        val card = UiKit.card(this).apply {
                            setPadding(0, 0, 0, 0)
                        }
                        card.addView(ImageView(this).apply {
                            setImageBitmap(bitmap)
                            adjustViewBounds = true
                        })
                        root.addView(card)
                    } else {
                        val video = VideoView(this).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.MATCH_PARENT,
                            )
                            setVideoPath(target.absolutePath)
                            setMediaController(MediaController(this@PhotoViewerActivity))
                        }
                        root.addView(video)
                        video.setOnPreparedListener { it.start() }
                        video.setOnErrorListener { _, _, _ ->
                            Toast.makeText(this, R.string.photo_viewer_error, Toast.LENGTH_LONG).show()
                            true
                        }
                        video.requestFocus()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(this, ClientHelper.friendlyError(this, error), Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    companion object {
        const val EXTRA_FILE_ID = "file_id"
        const val EXTRA_NAME = "name"
        const val EXTRA_MIME = "mime"
    }
}

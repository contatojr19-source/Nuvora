package dev.nuvora.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/**
 * Miniaturas locais: a API não oferece endpoint de thumbnail, então o app
 * gera a miniatura a partir dos bytes baixados e a guarda no `cacheDir`.
 * O downscale usa `inSampleSize` para nunca carregar a imagem inteira em RAM.
 */
object ThumbnailHelper {

    /** Lado máximo da miniatura, em px. */
    const val THUMB_SIZE_PX = 256

    /** Lado máximo da imagem exibida no visualizador, em px. */
    const val VIEWER_SIZE_PX = 2048

    /** Arquivo da miniatura em cache para o arquivo [fileId]. */
    fun thumbFile(context: Context, fileId: String): File {
        val dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
        return File(dir, fileId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".jpg")
    }

    /** A miniatura em cache, ou null quando ainda não foi gerada. */
    fun cachedThumb(context: Context, fileId: String): Bitmap? {
        val file = thumbFile(context, fileId)
        if (!file.exists()) return null
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    /**
     * Gera a miniatura a partir do arquivo [sourceFile] (já baixado) e a
     * guarda em cache. Devolve a miniatura, ou null quando não é imagem.
     */
    fun generateThumb(context: Context, fileId: String, sourceFile: File): Bitmap? {
        val bitmap = decodeDownscaled(sourceFile, THUMB_SIZE_PX) ?: return null
        runCatching {
            FileOutputStream(thumbFile(context, fileId)).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
        }
        return bitmap
    }

    /**
     * Decodifica a imagem com downscale para caber em [maxSidePx] por lado.
     * Null quando o arquivo não é uma imagem legível.
     */
    fun decodeDownscaled(file: File, maxSidePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sampleSize = 1
        while (width / sampleSize > maxSidePx || height / sampleSize > maxSidePx) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }
}

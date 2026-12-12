package dev.homedroid

import android.content.Context
import org.json.JSONObject

/** Camera IDs are stable on a device. Capture settings are independent of browser sessions. */
class CameraPreferences(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("ipcam", Context.MODE_PRIVATE)
    var monitorId: String?
        get() = prefs.getString("monitor", null)
        set(value) { prefs.edit().putString("monitor", value).apply() }
    var quotaMb: Int
        get() = prefs.getInt("quotaMb", 2048)
        set(value) { require(value in 128..102400) { "O armazenamento deve ficar entre 128 e 102400 MB" }; prefs.edit().putInt("quotaMb", value).apply() }

    fun get(id: String) = CameraOptions.parse(JSONObject(prefs.getString("camera:$id", "{}")!!))
    fun save(id: String, body: JSONObject): CameraOptions {
        val options = CameraOptions.parse(body)
        prefs.edit().putString("camera:$id", options.json().toString()).apply()
        return options
    }
}

data class CameraOptions(
    val resolution: Int = 480, val fps: Int = 5, val rotation: Int = 0,
    val mode: String = "motion", val sensitivity: Int = 10,
    val quietSeconds: Int = 10, val clipSeconds: Int = 60,
) {
    fun json() = JSONObject().put("resolution", resolution).put("fps", fps).put("rotation", rotation)
        .put("mode", mode).put("sensitivity", sensitivity).put("quietSeconds", quietSeconds).put("clipSeconds", clipSeconds)
    companion object {
        fun parse(o: JSONObject): CameraOptions {
            val v = CameraOptions(o.optInt("resolution", 480), o.optInt("fps", 5), o.optInt("rotation", 0),
                o.optString("mode", "motion"), o.optInt("sensitivity", 10), o.optInt("quietSeconds", 10), o.optInt("clipSeconds", 60))
            require(v.resolution in setOf(240, 480, 720, 1080)) { "Escolha 240p, 480p, 720p ou 1080p" }
            require(v.fps in setOf(2, 5, 10, 15, 30)) { "Escolha 2, 5, 10, 15 ou 30 FPS" }
            require(v.rotation in setOf(0, 90, 180, 270)) { "Escolha uma rotação de 0, 90, 180 ou 270 graus" }
            require(v.mode in setOf("motion", "watch")) { "Escolha gravação por movimento ou só monitoramento" }
            require(v.sensitivity in 1..50) { "O limite de movimento deve ser de 1 a 50 por cento" }
            require(v.quietSeconds in 2..120) { "O período de silêncio deve ser de 2 a 120 segundos" }
            require(v.clipSeconds in 5..1800) { "A duração máxima do clipe deve ser de 5 a 1800 segundos" }
            return v
        }
    }
}

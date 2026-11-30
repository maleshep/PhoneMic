package io.github.maleshep.phonemic

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/** Live status shared by the mic service and the screen. */
object MicState {
    @Volatile var status = "idle" // idle, connecting, live, muted
    @Volatile var message = ""
    @Volatile var pc = ""
    @Volatile var level = 0f
    @Volatile var pingMs = -1
    @Volatile var bufferMs = -1
    @Volatile var startedAt = 0L

    var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun changed() {
        main.post { listener?.invoke() }
    }

    fun json(): JSONObject = JSONObject()
        .put("status", status)
        .put("message", message)
        .put("pc", pc)
        .put("level", level.toDouble())
        .put("ping", pingMs)
        .put("buffer", bufferMs)
        .put("startedAt", startedAt)
}

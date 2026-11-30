package io.github.maleshep.phonemic

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Records the mic and streams it to the PC. It runs as a foreground service,
 * so it keeps going with the screen off or while another app is open.
 */
class MicService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var client: OkHttpClient? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var running = false
    @Volatile private var muted = false
    @Volatile private var reopenMic = false
    @Volatile private var gain = 1f
    private var recorderThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var retries = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (!running) begin()
            MUTE -> if (running) setMuted(!muted)
            SETTINGS -> {
                gain = settingGain(this)
                if (intent.getBooleanExtra(REOPEN, false)) reopenMic = true
            }
            STOP -> finish("")
        }
        if (!running) stopSelf()
        return START_NOT_STICKY // never restart the mic without the user asking
    }

    @SuppressLint("WakelockTimeout")
    private fun begin() {
        val pairing = Pairing.load(this) ?: return
        createChannel()
        try {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (error: Exception) {
            MicState.message = "Android would not start the mic: ${error.message}"
            MicState.changed()
            return
        }
        running = true
        muted = false
        retries = 0
        gain = settingGain(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonemic:mic").apply { acquire() }
        @Suppress("DEPRECATION")
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonemic:wifi").apply { acquire() }

        MicState.startedAt = System.currentTimeMillis()
        update("connecting", "Looking for your PC on this Wi-Fi.")
        client = pinnedClient(pairing.fingerprint)
        connect(pairing)
        recorderThread = thread(name = "phonemic-record") { record() }
        main.post(pinger)
    }

    private fun connect(pairing: Pairing) {
        if (!running) return
        val request = Request.Builder().url("https://${pairing.host}:${pairing.port}/ws").build()
        socket = client?.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("token", pairing.token).put("rate", RATE).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val body = runCatching { JSONObject(text) }.getOrNull() ?: return
                main.post {
                    if (!running || socket !== webSocket) return@post
                    when (body.optString("type")) {
                        "ready" -> {
                            ready = true
                            retries = 0
                            MicState.pc = body.optString("pc")
                            Pairing.learnName(this@MicService, pairing.fingerprint, MicState.pc)
                            if (muted) webSocket.send("""{"type":"mute"}""") // tell the PC after reconnecting
                            update(if (muted) "muted" else "live", "")
                        }
                        "pong" -> {
                            MicState.pingMs = (SystemClock.elapsedRealtime() - body.optLong("t")).toInt()
                            MicState.bufferMs = body.optInt("buffer", -1)
                            MicState.changed()
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                main.post { lost(webSocket, pairing, code, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { lost(webSocket, pairing, 0, t) }
            }
        })
    }

    private fun lost(webSocket: WebSocket, pairing: Pairing, code: Int, error: Throwable?) {
        if (!running || socket !== webSocket) return
        socket = null
        ready = false
        MicState.pingMs = -1
        MicState.bufferMs = -1
        when (code) {
            4001 -> return finish("Pairing was rejected. Scan the QR code again.")
            4002 -> return finish("Another device took over the mic.")
            4003 -> return finish("Your PC could not open its audio device. Check the PC window.")
        }
        retries++
        val wrongPc = generateSequence(error) { it.cause }.any { it.message?.contains("not the paired PC") == true }
        update(
            "connecting",
            when {
                wrongPc -> "The PC at this address has a different key. Scan the QR code again."
                retries > 3 -> "Still trying. Is PhoneMic running on your PC? If its address changed, scan again."
                else -> "Reconnecting to your PC…"
            },
        )
        main.postDelayed({ if (running && socket == null) connect(pairing) }, minOf(500L * retries, 3000L))
    }

    @SuppressLint("MissingPermission") // the screen asks for the permission before starting us
    private fun openRecorder(): Pair<AudioRecord, List<AudioEffect>> {
        val noise = setting(this, "noise")
        val echo = setting(this, "echo")
        val auto = setting(this, "auto")
        // VOICE_COMMUNICATION is tuned for calls; VOICE_RECOGNITION is the clean signal for speech-to-text.
        val source = if (echo) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, BLOCK * 2 * 4),
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "The microphone is not available" }
        val id = recorder.audioSessionId
        val effects = listOfNotNull(
            NoiseSuppressor.create(id)?.also { it.enabled = noise },
            AcousticEchoCanceler.create(id)?.also { it.enabled = echo },
            AutomaticGainControl.create(id)?.also { it.enabled = auto },
        )
        recorder.startRecording()
        return recorder to effects
    }

    private fun record() {
        val samples = ShortArray(BLOCK)
        var recorder: AudioRecord? = null
        var effects: List<AudioEffect> = emptyList()
        var blocks = 0
        try {
            while (running) {
                if (recorder == null || reopenMic) {
                    reopenMic = false
                    effects.forEach { it.release() }
                    recorder?.release()
                    recorder = null
                    val opened = openRecorder()
                    recorder = opened.first
                    effects = opened.second
                }
                val count = recorder.read(samples, 0, BLOCK)
                check(count >= 0) { "The microphone stopped (code $count)" }

                var sum = 0.0
                val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until count) {
                    val value = if (muted) 0 else (samples[i] * gain).toInt().coerceIn(-32768, 32767)
                    sum += abs(value).toDouble() * abs(value)
                    bytes.putShort(value.toShort())
                }

                val ws = socket
                // Drop audio rather than let delay pile up when Wi-Fi stalls.
                if (!muted && ready && ws != null && ws.queueSize() < 32_000) {
                    ws.send(bytes.array().toByteString())
                }

                if (++blocks % 3 == 0) { // about 16 meter updates a second
                    val rms = if (count > 0) sqrt(sum / count) / 32768.0 else 0.0
                    MicState.level = minOf(1.0, sqrt(rms) * 1.6).toFloat()
                    MicState.changed()
                }
            }
        } catch (error: Exception) {
            main.post { finish(error.message ?: "The microphone stopped.") }
        } finally {
            effects.forEach { it.release() }
            recorder?.release()
        }
    }

    private val pinger = object : Runnable {
        override fun run() {
            if (!running) return
            if (ready) socket?.send(JSONObject().put("type", "ping").put("t", SystemClock.elapsedRealtime()).toString())
            main.postDelayed(this, 1000)
        }
    }

    private fun setMuted(value: Boolean) {
        muted = value
        if (ready) {
            if (value) socket?.send("""{"type":"mute"}""")
            update(if (value) "muted" else "live", "")
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
    }

    private fun update(status: String, message: String) {
        MicState.status = status
        MicState.message = message
        MicState.changed()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
    }

    private fun finish(reason: String) {
        release()
        MicState.message = reason
        MicState.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        running = false
        ready = false
        main.removeCallbacksAndMessages(null)
        recorderThread?.join(500)
        recorderThread = null
        socket?.close(1000, null)
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
        MicState.status = "idle"
        MicState.level = 0f
        MicState.pingMs = -1
        MicState.bufferMs = -1
        MicState.startedAt = 0
    }

    override fun onDestroy() {
        if (running) release()
        MicState.changed()
        super.onDestroy()
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Microphone", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): Notification {
        fun action(name: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, MicService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            MicState.status == "connecting" -> "Connecting to your PC…"
            muted -> "Muted"
            else -> "Your mic is live"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior_compat()
            .addAction(Notification.Action.Builder(null, if (muted) "Unmute" else "Mute", action(MUTE, 1)).build())
            .addAction(Notification.Action.Builder(null, "Stop", action(STOP, 2)).build())
            .build()
    }

    private fun Notification.Builder.setForegroundServiceBehavior_compat(): Notification.Builder {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return this
    }

    companion object {
        const val START = "start"
        const val STOP = "stop"
        const val MUTE = "mute"
        const val SETTINGS = "settings"
        const val REOPEN = "reopen"
        private const val CHANNEL = "mic"
        private const val NOTIFICATION = 1
        private const val RATE = 48000
        private const val BLOCK = RATE / 50 // 20 ms

        // Noise suppression and auto volume start on. Echo cancellation starts off: a phone
        // mic away from the PC speakers rarely needs it, and speech-to-text likes a cleaner signal.
        fun setting(context: Context, key: String) = Pairing.prefs(context).getBoolean(key, key != "echo")

        fun gainPercent(context: Context) = Pairing.prefs(context).getInt("gain", 100)

        private fun settingGain(context: Context) = gainPercent(context) / 100f

        fun send(context: Context, action: String, reopen: Boolean = false) {
            val intent = Intent(context, MicService::class.java).setAction(action).putExtra(REOPEN, reopen)
            if (action == START) context.startForegroundService(intent) else context.startService(intent)
        }
    }
}

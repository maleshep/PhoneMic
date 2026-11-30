package io.github.maleshep.phonemic

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject

/** Shows the bundled interface and connects its buttons to the native mic and updater. */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var updater: Updater
    private var pageReady = false
    private var notice = ""

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(Manifest.permission.RECORD_AUDIO)) {
            MicService.send(this, MicService.START)
        } else {
            say("Mic permission is off. Allow it in Settings > Apps > PhoneMic > Permissions.")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updater = Updater(applicationContext) { runOnUiThread { push() } }

        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web = WebView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            addJavascriptInterface(Bridge(), "Native")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    assets.shouldInterceptRequest(request.url)

                // Only the bundled page may load here, because it can control the mic.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            }
        }
        val frame = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            addView(web)
        }
        setContentView(frame)
        // Android 15 draws apps edge to edge, so keep the page clear of the system bars and keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(frame) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/ui/index.html")
    }

    override fun onStart() {
        super.onStart()
        MicState.listener = { push() }
        updater.refresh(force = false)
        push()
    }

    override fun onStop() {
        MicState.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    private fun push() {
        if (!pageReady) return
        val state = JSONObject()
            .put("mic", MicState.json())
            .put("update", updater.json())
            .put("paired", Pairing.load(this)?.host ?: JSONObject.NULL)
            .put("notice", notice)
            .put("version", BuildConfig.VERSION_NAME)
            .put(
                "settings",
                JSONObject()
                    .put("noise", MicService.setting(this, "noise"))
                    .put("echo", MicService.setting(this, "echo"))
                    .put("auto", MicService.setting(this, "auto"))
                    .put("gain", MicService.gainPercent(this)),
            )
        web.evaluateJavascript("window.PhoneMic.render($state)", null)
    }

    private fun say(text: String) {
        notice = text
        push()
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun startMic() {
        say("")
        MicState.message = ""
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filterNot { granted(it) }
        // Only the mic is required; ask about notifications the first time, along with it.
        if (granted(Manifest.permission.RECORD_AUDIO)) MicService.send(this, MicService.START)
        else permissions.launch(missing.toTypedArray())
    }

    private fun pair(link: String) {
        val pairing = Pairing.parse(link)
        if (pairing == null) {
            say("That isn't a PhoneMic code. Scan the QR code in the PhoneMic window on your PC.")
            return
        }
        if (MicState.status != "idle") MicService.send(this, MicService.STOP)
        pairing.save(this)
        MicState.message = ""
        say("")
    }

    /** Called from the page on a background thread, so every method hops to the UI thread. */
    inner class Bridge {
        @JavascriptInterface
        fun ready() = runOnUiThread {
            pageReady = true
            push()
        }

        @JavascriptInterface
        fun toggle() = runOnUiThread {
            web.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            when (MicState.status) {
                "idle" -> startMic()
                "connecting" -> MicService.send(this@MainActivity, MicService.STOP)
                else -> MicService.send(this@MainActivity, MicService.MUTE)
            }
        }

        @JavascriptInterface
        fun stop() = runOnUiThread { MicService.send(this@MainActivity, MicService.STOP) }

        @JavascriptInterface
        fun setSwitch(key: String, value: Boolean) = runOnUiThread {
            if (key in setOf("noise", "echo", "auto")) {
                Pairing.prefs(this@MainActivity).edit().putBoolean(key, value).apply()
                if (MicState.status != "idle") MicService.send(this@MainActivity, MicService.SETTINGS, reopen = true)
                push()
            }
        }

        @JavascriptInterface
        fun setGain(percent: Int) = runOnUiThread {
            Pairing.prefs(this@MainActivity).edit().putInt("gain", percent.coerceIn(0, 300)).apply()
            if (MicState.status != "idle") MicService.send(this@MainActivity, MicService.SETTINGS)
        }

        @JavascriptInterface
        fun scan() = runOnUiThread {
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(this@MainActivity, options).startScan()
                .addOnSuccessListener { pair(it.rawValue.orEmpty()) }
                .addOnFailureListener { say("The scanner could not open (${it.message}). Paste the link instead.") }
        }

        @JavascriptInterface
        fun pairLink(link: String) = runOnUiThread { pair(link) }

        @JavascriptInterface
        fun forget() = runOnUiThread {
            if (MicState.status != "idle") MicService.send(this@MainActivity, MicService.STOP)
            Pairing.forget(this@MainActivity)
            MicState.message = ""
            say("")
        }

        @JavascriptInterface
        fun checkUpdate() = runOnUiThread { updater.refresh(force = true) }

        @JavascriptInterface
        fun installUpdate() = runOnUiThread {
            if (!updater.install()) say("Turn on \"Allow from this source\", come back, and tap Install again.")
        }
    }
}

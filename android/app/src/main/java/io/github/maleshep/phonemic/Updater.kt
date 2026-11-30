package io.github.maleshep.phonemic

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Checks the latest GitHub release, downloads its APK in the background and hands it to
 * Android's installer. Android only installs it if it is signed with the same key as this app.
 */
class Updater(private val context: Context, private val onChange: () -> Unit) {

    @Volatile var state = "none" // none, checking, current, downloading, ready, failed
    @Volatile var version = ""
    @Volatile var progress = 0
    @Volatile private var apk: File? = null
    @Volatile private var busy = false
    private var lastCheck = 0L
    private val client = OkHttpClient() // normal certificate checks, unlike the PC connection

    fun json(): JSONObject = JSONObject().put("state", state).put("version", version).put("progress", progress)

    fun refresh(force: Boolean) {
        val now = System.currentTimeMillis()
        if (busy || (!force && now - lastCheck < 15 * 60_000)) return
        busy = true
        lastCheck = now
        thread(name = "phonemic-update") {
            try {
                if (state != "ready") set("checking")
                fetch()
            } catch (error: Exception) {
                lastCheck = 0
                if (state != "ready") set("failed")
            } finally {
                busy = false
            }
        }
    }

    private fun fetch() {
        val request = Request.Builder()
            .url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PhoneMic-Android")
            .build()
        val release = client.newCall(request).execute().use { response ->
            if (response.code == 404) return set("current") // no release yet
            check(response.isSuccessful) { "GitHub answered ${response.code}" }
            JSONObject(response.body!!.string())
        }
        val latest = release.getString("tag_name").removePrefix("v")
        if (!isNewer(latest, BuildConfig.VERSION_NAME)) return set("current")

        val assets = release.getJSONArray("assets")
        val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .first { it.getString("name").endsWith(".apk") }
        val url = asset.getString("browser_download_url")
        check(url.startsWith("https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/", ignoreCase = true))
        val digest = asset.optString("digest").removePrefix("sha256:")

        val folder = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(folder, "PhoneMic-$latest.apk")
        version = latest
        if (!target.exists()) {
            folder.listFiles()?.forEach { it.delete() }
            progress = 0
            set("downloading")
            download(url, File(folder, "download.tmp"), target, digest)
        }
        apk = target
        set("ready")
    }

    private fun download(url: String, partial: File, target: File, digest: String) {
        val request = Request.Builder().url(url).header("User-Agent", "PhoneMic-Android").build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Download failed (${response.code})" }
            val body = response.body!!
            val total = body.contentLength()
            val hash = MessageDigest.getInstance("SHA-256")
            var done = 0L
            body.byteStream().use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        hash.update(buffer, 0, count)
                        done += count
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != progress) {
                            progress = percent
                            onChange()
                        }
                    }
                }
            }
            val actual = hash.digest().joinToString("") { "%02x".format(it) }
            check(digest.isEmpty() || digest.equals(actual, ignoreCase = true)) { "Download was damaged" }
            check(partial.renameTo(target))
        }
    }

    /**
     * Returns true if the installer opened; false if Android first needs the "install apps" switch.
     * Takes the visible activity: Android crashes an app that opens a screen from its app-wide context.
     */
    fun install(activity: Activity): Boolean {
        val file = apk?.takeIf { it.exists() } ?: return true
        if (!activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
            )
            return false
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
        return true
    }

    private fun set(value: String) {
        state = value
        onChange()
    }

    private fun isNewer(latest: String, installed: String): Boolean {
        fun parts(v: String) = v.split(".").map { it.toIntOrNull() ?: 0 }
        val a = parts(latest)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val difference = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (difference != 0) return difference > 0
        }
        return false
    }
}

package io.github.maleshep.phonemic

import android.content.Context
import android.net.Uri

/** What the QR code on the PC carries: its address, a secret token and its key fingerprint. */
data class Pairing(val host: String, val port: Int, val token: String, val fingerprint: String) {

    fun save(context: Context) {
        prefs(context).edit()
            .putString("host", host).putInt("port", port)
            .putString("token", token).putString("fingerprint", fingerprint)
            .apply()
    }

    companion object {
        fun prefs(context: Context) = context.getSharedPreferences("phonemic", Context.MODE_PRIVATE)

        fun load(context: Context): Pairing? {
            val p = prefs(context)
            return Pairing(
                p.getString("host", null) ?: return null,
                p.getInt("port", 8443),
                p.getString("token", null) ?: return null,
                p.getString("fingerprint", null) ?: return null,
            )
        }

        fun forget(context: Context) {
            prefs(context).edit().remove("host").remove("port").remove("token").remove("fingerprint").apply()
        }

        /** Parses https://192.168.1.5:8443/#t=TOKEN&f=SHA256HEX, or returns null. */
        fun parse(link: String): Pairing? {
            val uri = Uri.parse(link.trim())
            if (uri.scheme != "https") return null
            val host = uri.host ?: return null
            // The PC is always on the local network, so refuse anything that isn't a private IPv4 address.
            if (!isPrivateAddress(host)) return null
            val fields = (uri.encodedFragment ?: return null).split("&")
                .mapNotNull { it.split("=", limit = 2).takeIf { pair -> pair.size == 2 } }
                .associate { it[0] to it[1] }
            val token = fields["t"]?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{16,128}")) } ?: return null
            val fingerprint = fields["f"]?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
            return Pairing(host, if (uri.port > 0) uri.port else 443, token, fingerprint)
        }

        private fun isPrivateAddress(host: String): Boolean {
            val parts = host.split(".").map { it.toIntOrNull() ?: return false }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            val (a, b) = parts
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }
    }
}

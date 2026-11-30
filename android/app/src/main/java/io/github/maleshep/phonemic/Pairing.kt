package io.github.maleshep.phonemic

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * A paired computer: its address, secret token and key fingerprint (from its QR code).
 * The fingerprint identifies the computer, so scanning it again only updates its address.
 */
data class Pairing(
    val host: String,
    val port: Int,
    val token: String,
    val fingerprint: String,
    val name: String = "", // chosen by the user
    val pc: String = "", // the computer's own name, learned on first connection
) {
    val label get() = name.ifEmpty { pc.ifEmpty { host } }

    private fun toJson() = JSONObject()
        .put("host", host).put("port", port).put("token", token)
        .put("fingerprint", fingerprint).put("name", name).put("pc", pc)

    companion object {
        fun prefs(context: Context) = context.getSharedPreferences("phonemic", Context.MODE_PRIVATE)

        fun all(context: Context): List<Pairing> {
            val p = prefs(context)
            val saved = p.getString("computers", null)
            if (saved != null) {
                val list = JSONArray(saved)
                return (0 until list.length()).map { fromJson(list.getJSONObject(it)) }
            }
            // Version 1.0 remembered a single computer. Keep it paired after updating.
            val old = Pairing(
                p.getString("host", null) ?: return emptyList(),
                p.getInt("port", 8443),
                p.getString("token", null) ?: return emptyList(),
                p.getString("fingerprint", null) ?: return emptyList(),
            )
            write(context, listOf(old), old.fingerprint)
            return listOf(old)
        }

        /** The computer the mic button connects to. */
        fun load(context: Context): Pairing? {
            val list = all(context)
            val selected = prefs(context).getString("selected", null)
            return list.find { it.fingerprint == selected } ?: list.firstOrNull()
        }

        /** Adds a scanned computer (or refreshes it) and selects it. */
        fun add(context: Context, scanned: Pairing) {
            val list = all(context)
            val known = list.find { it.fingerprint == scanned.fingerprint }
            val entry = scanned.copy(name = known?.name.orEmpty(), pc = known?.pc.orEmpty())
            val updated = if (known == null) list + entry else list.map { if (it === known) entry else it }
            write(context, updated, entry.fingerprint)
        }

        fun select(context: Context, fingerprint: String) {
            val list = all(context)
            if (list.any { it.fingerprint == fingerprint }) write(context, list, fingerprint)
        }

        fun rename(context: Context, name: String) {
            val current = load(context) ?: return
            val clean = name.trim().take(24)
            // Saving the computer's own name unchanged shouldn't pin it as a custom one.
            val custom = if (clean == current.pc || clean == current.host) "" else clean
            change(context, current.fingerprint) { it.copy(name = custom) }
        }

        fun learnName(context: Context, fingerprint: String, pc: String) {
            change(context, fingerprint) { it.copy(pc = pc.take(40)) }
        }

        fun removeSelected(context: Context) {
            val current = load(context) ?: return
            val rest = all(context).filter { it.fingerprint != current.fingerprint }
            write(context, rest, rest.firstOrNull()?.fingerprint)
        }

        private fun change(context: Context, fingerprint: String, edit: (Pairing) -> Pairing) {
            val updated = all(context).map { if (it.fingerprint == fingerprint) edit(it) else it }
            write(context, updated, load(context)?.fingerprint)
        }

        private fun write(context: Context, list: List<Pairing>, selected: String?) {
            prefs(context).edit()
                .putString("computers", JSONArray(list.map { it.toJson() }).toString())
                .putString("selected", selected)
                .remove("host").remove("port").remove("token").remove("fingerprint")
                .apply()
        }

        private fun fromJson(j: JSONObject) = Pairing(
            j.getString("host"), j.getInt("port"), j.getString("token"), j.getString("fingerprint"),
            j.optString("name"), j.optString("pc"),
        )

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

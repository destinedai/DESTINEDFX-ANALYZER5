package com.example.data.broker

import java.net.URI
import java.net.URLDecoder

/**
 * One validated Telegram account-picker deep link:
 * destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server
 *
 * This is only a pending account selection. It carries no credential and
 * never signs in by itself: the Bot login screen prefills broker/mode/server
 * (login from the saved slot, password blank) and the selected profile only
 * follows after a verified sign-in, exactly like a manual picker tap.
 */
data class PendingAccountSelection(
    val broker: String,
    val mode: String,
    val server: String,
) {
    val profile: String get() = "${broker}_${mode}"
}

object AccountDeepLinkParser {
    private val brokers = setOf("FBS", "EXNESS", "HFM", "DERIV")
    private val modes = setOf("DEMO", "LIVE")
    private val allowedKeys = setOf("broker", "mode", "server")

    // Same exact-server shape the login screen and sign-in client accept:
    // letters, digits, dot, underscore and hyphen, no spaces, no :port.
    private val serverPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    fun parse(raw: String): PendingAccountSelection? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 512) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("destinedfx", ignoreCase = true)) return null
        if (!uri.host.equals("account", ignoreCase = true)) return null
        // No user-info, port, path or fragment smuggling: the link is
        // exactly scheme://account?broker=..&mode=..&server=..
        if (uri.userInfo != null || uri.port != -1) return null
        if (!uri.path.isNullOrEmpty() && uri.path != "/") return null
        if (uri.fragment != null) return null

        val params = queryParams(uri.rawQuery) ?: return null
        // Strict allowlist: a login/password/token (or any other) parameter
        // rejects the whole link instead of being silently carried along.
        if (params.keys != allowedKeys) return null

        val broker = params.getValue("broker").trim().uppercase()
        if (broker !in brokers) return null
        val mode = params.getValue("mode").trim().uppercase()
        if (mode !in modes) return null
        val server = params.getValue("server").trim()
        if (!serverPattern.matches(server)) return null
        return PendingAccountSelection(broker, mode, server)
    }

    /** Null on a malformed pair or a duplicate key; values are URL-decoded. */
    private fun queryParams(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return null
        val params = mutableMapOf<String, String>()
        for (part in raw.split('&')) {
            val index = part.indexOf('=')
            if (index <= 0) return null
            val key = decode(part.substring(0, index)).trim().lowercase()
            if (key.isBlank() || key in params) return null
            params[key] = decode(part.substring(index + 1))
        }
        return params
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, Charsets.UTF_8.name()) }.getOrDefault(value)
}

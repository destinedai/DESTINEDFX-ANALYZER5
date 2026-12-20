package com.example.data.trade

import com.example.data.codespaces.isLightningBridgeOrigin
import java.net.URI
import java.net.URLDecoder

/** One owner-supplied Lightning pairing link. The token is never logged. */
data class LightningPairingLink(
    val origin: String,
    val token: String,
    val broker: String,
    val mode: String,
    val login: String,
    val server: String,
    val raw: String,
) {
    val profile: String get() = "${broker}_${mode}"
}

object LightningPairingLinkParser {
    private val deepLink = Regex("destinedfx://[^\\s]+", RegexOption.IGNORE_CASE)
    private val httpsLink = Regex("https://[^\\s]+", RegexOption.IGNORE_CASE)

    fun parse(raw: String): LightningPairingLink? {
        val text = raw.trim()
        if (text.isBlank()) return null
        val candidate = deepLink.find(text)?.value
            ?: httpsLink.find(text)?.value
            ?: text
        val uri = runCatching { URI(candidate.trim().trimEnd(')', ']', ',', ';', '·')) }.getOrNull()
            ?: return null
        val params = queryParams(uri.rawQuery)
        val url = when {
            uri.scheme.equals("destinedfx", true) &&
                uri.host.equals("pair", true) -> params["url"].orEmpty()
            uri.scheme.equals("destinedfx", true) &&
                uri.host.equals("bridge", true) -> params["url"].orEmpty()
            uri.scheme.equals("https", true) -> candidate
            else -> return null
        }
        val origin = MT5RemoteBridgeClient.validServiceOrigin(url) ?: return null
        if (!isLightningBridgeOrigin(origin)) return null
        val broker = params["broker"].orEmpty().trim().uppercase()
            .takeIf { it in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") }.orEmpty()
        val mode = params["mode"].orEmpty().trim().uppercase()
            .takeIf { it == "DEMO" || it == "LIVE" }.orEmpty()
        val login = params["login"].orEmpty().trim().takeIf { it.matches(Regex("[0-9]{1,20}")) }.orEmpty()
        val server = params["server"].orEmpty().trim()
        val token = params["token"].orEmpty().ifBlank { params["pairing_token"].orEmpty() }.trim()
        return LightningPairingLink(origin, token, broker, mode, login, server, candidate)
    }

    private fun queryParams(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            val index = part.indexOf('=')
            if (index <= 0) return@mapNotNull null
            val key = decode(part.substring(0, index))
            val value = decode(part.substring(index + 1))
            key.takeIf { it.isNotBlank() }?.let { it to value }
        }.toMap()
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, Charsets.UTF_8.name()) }.getOrDefault(value)
}

package com.example.data.trade

import com.example.security.SecretsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Resolves the newest online DERIV DEMO Lightning Bridge through the Render
 * directory. The APK never needs a pasted URL or token: it creates a one-time
 * discovery session and claims the host token for that session.
 */
class LightningDiscoveryClient(
    private val secrets: SecretsManager,
    private val supportOrigin: String = MT5RemoteBridgeClient.renderSupportOrigin(),
    broker: String = "DERIV",
    mode: String = "DEMO",
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    data class DiscoveredBridge(
        val bridgeId: String,
        val url: String,
        val token: String,
        val broker: String,
        val mode: String,
        val login: String,
        val server: String,
        val connected: Boolean,
        val tradeAllowed: Boolean,
        val heartbeat: String,
    )

    data class Result(
        val bridge: DiscoveredBridge?,
        val message: String,
        val supportOnline: Boolean = false,
    )

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val requestedBroker = broker.trim().uppercase()
    private val requestedMode = mode.trim().uppercase()

    suspend fun discover(): Result = withContext(Dispatchers.IO) {
        val base = supportOrigin.trimEnd('/')
        if (!base.startsWith("https://")) {
            return@withContext Result(null, "Discovery directory is not configured.", false)
        }
        val deviceId = secrets.getOrCreateMT5BridgeDeviceId()
        if (deviceId.isBlank()) {
            return@withContext Result(null, "Secure device identity is unavailable.", false)
        }
        try {
            val registry = runCatching {
                getJson("$base/bridge/discovery/registry?broker=$requestedBroker&mode=$requestedMode")
            }.getOrNull()
            val selected = registry?.optJSONObject("selected")
            if (registry == null || selected == null || registry.optString("status").uppercase() != "ONLINE") {
                // Older Render deployments expose only the legacy /bridge/discovery
                // snapshot. It still proves the Lightning Bridge is online; the
                // app then uses the public auto-pair endpoint.
                legacyDiscovery(base)?.let { return@withContext it }
                return@withContext Result(null, "Terminal offline. Waiting for Lightning to register.", true)
            }
            val bridgeId = selected.optString("bridge_id")
            val broker = selected.optString("broker").uppercase()
            val mode = selected.optString("mode").uppercase()
            val url = selected.optString("url").trimEnd('/')
            if (bridgeId.isBlank() || broker != requestedBroker || mode != requestedMode ||
                !selected.optBoolean("connected") || !selected.optBoolean("trade_allowed") ||
                !MT5RemoteBridgeClient.isLightningBridgeOrigin(url)
            ) {
                return@withContext Result(null, "The registered terminal is not a ready $requestedBroker $requestedMode Bridge.", true)
            }
            val session = postJson("$base/bridge/discovery/session", JSONObject().put("device_id", deviceId))
                ?: return@withContext Result(null, "Discovery session could not be created.", true)
            val sessionId = session.optString("session_id")
            val nonce = session.optString("nonce")
            if (sessionId.isBlank() || nonce.isBlank()) {
                return@withContext Result(null, "Discovery session was incomplete.", true)
            }
            val claim = postJson("$base/bridge/discovery/claim", JSONObject()
                .put("session_id", sessionId)
                .put("nonce", nonce)
                .put("bridge_id", bridgeId))
                ?: return@withContext Result(null, "Discovery claim returned no data.", true)
            val token = claim.optString("token")
            val claimedUrl = claim.optString("url").trimEnd('/')
            if (token.isBlank() || !MT5RemoteBridgeClient.isLightningBridgeOrigin(claimedUrl)) {
                return@withContext Result(null, "Discovery claim did not return a usable Bridge.", true)
            }
            Result(DiscoveredBridge(
                bridgeId = bridgeId,
                url = claimedUrl,
                token = token,
                broker = claim.optString("broker").uppercase().ifBlank { requestedBroker },
                mode = claim.optString("mode").uppercase().ifBlank { requestedMode },
                login = claim.optString("login"),
                server = claim.optString("server"),
                connected = claim.optBoolean("connected"),
                tradeAllowed = claim.optBoolean("trade_allowed"),
                heartbeat = claim.optString("heartbeat"),
            ), "Lightning Bridge found.", true)
        } catch (error: Exception) {
            Result(null, error.message?.take(160)?.takeIf { it.isNotBlank() }
                ?: "Discovery directory is unreachable.", false)
        }
    }

    private fun legacyDiscovery(base: String): Result? {
        val legacy = runCatching { getJson("$base/bridge/discovery") }.getOrNull() ?: return null
        val url = legacy.optString("main_bridge_url").trimEnd('/')
        if (legacy.optString("status").uppercase() != "ONLINE" ||
            !MT5RemoteBridgeClient.isLightningBridgeOrigin(url)
        ) return null
        return Result(DiscoveredBridge(
            bridgeId = "legacy:${url.hashCode()}",
            url = url,
            token = "",
            broker = requestedBroker,
            mode = requestedMode,
            login = "",
            server = "",
            connected = true,
            tradeAllowed = true,
            heartbeat = legacy.optString("last_heartbeat"),
        ), "Lightning terminal found.", true)
    }

    private fun getJson(url: String): JSONObject? {
        val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Discovery HTTP ${response.code}.")
            return JSONObject(response.body?.string().orEmpty())
        }
    }

    private fun postJson(url: String, body: JSONObject): JSONObject? {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(jsonType))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Discovery HTTP ${response.code}.")
            return JSONObject(response.body?.string().orEmpty())
        }
    }
}

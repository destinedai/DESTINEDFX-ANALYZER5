package com.example.data.trade

import com.example.security.SecretsManager
import com.example.data.codespaces.isCodespacesForwardedBridgeOrigin
import com.example.data.codespaces.isLightningBridgeOrigin
import com.example.data.codespaces.isApprovedBridgeOrigin
import com.example.data.broker.ModeArmingPolicy
import com.example.data.broker.ModeAccountIdentity
import com.example.data.broker.ModePath
import com.example.data.broker.AccountMode
import com.example.data.broker.HostProfile
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.broker.ModeReadOnlyVerification
import com.destinedfx.core.strategy.StrategyRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.InetAddress
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

private object Mt5ServerCatalogCache {
    private data class Entry(val savedAtMs: Long, val servers: List<String>)
    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<List<String>>>()
    private const val TTL_MS = 5 * 60 * 1000L

    suspend fun getOrLoad(key: String, loader: suspend () -> List<String>): List<String> {
        val now = System.currentTimeMillis()
        entries[key]?.let { cached ->
            if (now - cached.savedAtMs in 0..TTL_MS) return cached.servers
            entries.remove(key, cached)
        }
        val pending = kotlinx.coroutines.CompletableDeferred<List<String>>()
        val existing = inFlight.putIfAbsent(key, pending)
        if (existing != null) return existing.await()
        try {
            val loaded = loader()
            entries[key] = Entry(System.currentTimeMillis(), loaded)
            if (entries.size > 96) {
                entries.entries.removeIf { System.currentTimeMillis() - it.value.savedAtMs > TTL_MS }
            }
            pending.complete(loaded)
            return loaded
        } catch (failure: Throwable) {
            pending.completeExceptionally(failure)
            throw failure
        } finally {
            inFlight.remove(key, pending)
        }
    }

    fun normalize(value: String): String =
        value.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)
}

/** Android account-bound control client for a remote MT5 terminal and its managed EA. */
data class VerifiedBrokerQuote(
    val symbol: String,
    val bid: Double,
    val ask: Double,
    val digits: Int,
    val timestampMs: Long,
    val ageMs: Long,
    val source: String = "MT5_TERMINAL"
)

/** Parses only finite, two-sided, fresh quotes returned by the account-bound terminal heartbeat. */
internal fun parseVerifiedBrokerQuotes(
    rows: org.json.JSONArray?,
    nowMs: Long,
    maxAgeMs: Long = 15_000L
): List<VerifiedBrokerQuote>? {
    if (rows == null) return null
    if (nowMs <= 0L || maxAgeMs <= 0L) return emptyList()
    val accepted = mutableListOf<VerifiedBrokerQuote>()
    val seen = mutableSetOf<String>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val symbol = row.optString("symbol").trim()
        val bid = row.optDouble("bid", Double.NaN)
        val ask = row.optDouble("ask", Double.NaN)
        val digits = row.optInt("digits", 5)
        val timestampMs = row.optLong("timestamp_ms", 0L)
        val rawAgeMs = nowMs - timestampMs
        val ageMs = rawAgeMs.coerceAtLeast(0L)
        val key = symbol.uppercase(java.util.Locale.ROOT)
        if (symbol.isBlank() || symbol.any { it.code < 32 || it.code == 127 } ||
            !bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask < bid ||
            digits !in 0..12 || timestampMs <= 0L || rawAgeMs < -3_000L ||
            rawAgeMs > maxAgeMs || !seen.add(key)) {
            continue
        }
        accepted += VerifiedBrokerQuote(symbol, bid, ask, digits, timestampMs, ageMs)
    }
    return accepted
}

/** A closed broker-terminal OHLC bar; never constructed from an external chart feed. */
data class VerifiedBrokerCandle(
    val symbol: String,
    val timeframe: String,
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val complete: Boolean = true,
    val source: String = "MT5_TERMINAL"
)

internal fun parseVerifiedBrokerCandles(
    rows: org.json.JSONArray?,
    nowMs: Long
): List<VerifiedBrokerCandle>? {
    if (rows == null) return null
    if (nowMs <= 0L) return emptyList()
    val supported = setOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1")
    val accepted = mutableListOf<VerifiedBrokerCandle>()
    val seen = mutableSetOf<String>()
    for (index in 0 until minOf(rows.length(), 1_000)) {
        val row = rows.optJSONObject(index) ?: continue
        val symbol = row.optString("symbol").trim()
        val timeframe = row.optString("timeframe").trim().uppercase(Locale.ROOT)
        val timestampMs = row.optLong("timestamp_ms", 0L)
        val open = row.optDouble("open", Double.NaN)
        val high = row.optDouble("high", Double.NaN)
        val low = row.optDouble("low", Double.NaN)
        val close = row.optDouble("close", Double.NaN)
        val volume = row.optDouble("volume", Double.NaN)
        val key = "$symbol|$timeframe|$timestampMs".uppercase(Locale.ROOT)
        if (symbol.isBlank() || symbol.any { it.code < 32 || it.code == 127 } ||
            timeframe !in supported || timestampMs <= 0L || timestampMs > nowMs + 3_000L ||
            !open.isFinite() || !high.isFinite() || !low.isFinite() || !close.isFinite() ||
            !volume.isFinite() || open <= 0.0 || high <= 0.0 || low <= 0.0 || close <= 0.0 ||
            volume < 0.0 || high < maxOf(open, close, low) || low > minOf(open, close, high) ||
            !row.optBoolean("complete", false) || !seen.add(key)) {
            continue
        }
        accepted += VerifiedBrokerCandle(symbol, timeframe, timestampMs, open, high, low, close, volume)
    }
    return accepted.sortedWith(compareBy<VerifiedBrokerCandle> { it.symbol.uppercase(Locale.ROOT) }
        .thenBy { it.timeframe }.thenBy { it.timestampMs })
}

/**
 * Missing or unknown isolation metadata must never be interpreted as a usable terminal host.
 * WORKER_ATTESTATION_REQUIRED is a known non-Linux worker path; BLOCKED and unknown values fail closed.
 */
internal fun isManagedTerminalIsolationStatusAccepted(isolationStatus: String): Boolean =
    isolationStatus.trim().uppercase(Locale.ROOT) in
        setOf("VERIFIED", "WORKER_ATTESTATION_REQUIRED")

internal data class VerifiedBrokerChartSelection(val symbol: String, val timeframe: String)

internal fun parseVerifiedBrokerChartSelection(symbol: String?, timeframe: String?): VerifiedBrokerChartSelection {
    val cleanSymbol = symbol?.trim()?.takeIf { it.length <= 32 && Regex("[A-Za-z0-9._#-]{1,32}").matches(it) }.orEmpty()
    val supported = setOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1")
    val cleanTimeframe = timeframe?.trim()?.uppercase(Locale.ROOT)?.takeIf { it in supported }.orEmpty()
    return VerifiedBrokerChartSelection(cleanSymbol, cleanTimeframe)
}

/** Exact POST /v1/app/login payload. Broker/mode come from the selected slot, never hardcoded. */
internal fun mt5LoginPayload(
    login: String,
    server: String,
    password: String,
    accessType: String,
    brokerBrand: String,
    consent: Boolean,
    accountMode: String,
    credentialGeneration: String,
    costModel: String = "OBSERVED_ROUND_TURN",
    commissionPerLot: Double = 0.0,
    costEvidence: String = "",
): JSONObject = JSONObject()
    .put("login", login.trim())
    .put("server", server.trim())
    .put("password", password)
    .put("access_type", accessType)
    .put("broker_brand", brokerBrand)
    .put("consent", consent)
    .put("account_mode", accountMode)
    .put("credential_generation", credentialGeneration)
    .put("cost_model", costModel)
    .put("commission_per_lot", commissionPerLot)
    .put("cost_evidence", costEvidence)

internal fun mt5ExactServerShape(server: String): Boolean =
    Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(server.trim())

internal fun mt5ServerCatalogRequestPath(broker: String, mode: String, query: String): String {
    val cleanBroker = broker.trim()
    require(cleanBroker.length in 2..64 && Regex("[A-Za-z0-9][A-Za-z0-9 .&_-]{1,63}").matches(cleanBroker)) {
        "Type a broker name to search the installed MT5 catalogue."
    }
    val encodedBroker = java.net.URLEncoder.encode(cleanBroker, "UTF-8")
    val encodedMode = java.net.URLEncoder.encode(mode.trim().uppercase(Locale.ROOT), "UTF-8")
    val encodedQuery = java.net.URLEncoder.encode(query.trim(), "UTF-8")
    return "/v1/mt5/server-catalog?broker=$encodedBroker&mode=$encodedMode&q=$encodedQuery"
}

/** Mask credential-shaped detail out of a terminal/bridge error before it
 * is shown or logged: long digit runs (login IDs) become bullets and only
 * plain error characters survive. Server names are not secret and stay. */
internal fun maskedMt5ErrorDetail(raw: String, maxLength: Int = 140): String =
    raw.replace(Regex("[^A-Za-z0-9 _.:/*-]"), " ")
        .replace(Regex("\\d{5,}"), "••••")
        .replace(Regex("\\s+"), " ").trim().take(maxLength)

/**
 * Exact connect-attempt error from the managed worker job (e.g.
 * SERVER_NOT_FOUND when the exact server/mode is wrong for the
 * account), as "CODE: masked detail". Null when the bridge
 * reported no job error. This is what stops a failed attempt being
 * dressed up as a generic reconnect or a fake success.
 */
internal fun mt5ManagedJobError(errorCode: String?, errorMessage: String?): String? {
    val code = errorCode.orEmpty().trim().uppercase()
        .takeIf { it.matches(Regex("[A-Z0-9_]{3,64}")) } ?: return null
    val detail = maskedMt5ErrorDetail(errorMessage.orEmpty())
    return if (detail.isBlank() || detail.equals(code, true)) code else "$code: $detail"
}

class MT5RemoteBridgeClient(
    private val secrets: SecretsManager,
    profile: String,
    private val sensitiveActionAuthorized: () -> Boolean = { false },
    accountMode: String,
    brokerBrand: String,
    private val modeArmingPolicy: ModeArmingPolicy? = null,
    private val managementIdentityAssertionProvider: (suspend () -> String)? = null
) : MT5ManagedAccountGateway {
    override suspend fun registerManagedAccount(login: MT5ManagedAccountLogin): Snapshot {
        require(login.brokerBrand == brokerBrand && login.accountMode == accountMode) {
            "Managed login request does not match this broker-qualified profile."
        }
        return registerManagedAccount(
            login = login.login,
            password = login.password,
            server = login.server,
            accessType = login.accessType,
            consent = true,
            savePasswordLocally = login.savePasswordLocally,
            ownerBootstrapCode = login.ownerBootstrapCode
        )
    }

    /** Public liveness metadata is readable before pairing; do not call authenticated /state to learn host type. */
    override suspend fun hostProfile(): HostProfile = hostLifecycle().hostProfile

    /** Reads the Codespaces hard lifetime independently from its resettable idle timeout. */
    suspend fun hostLifecycle(): HostLifecycle = withContext(Dispatchers.IO) {
        val base = validateBaseUrl(baseUrl()) ?: throw IllegalStateException("CONFIGURATION_REQUIRED")
        val req = Request.Builder().url(base + "/health").header("Accept", "application/json")
            .apply { addOptionalAccessHeaders(this) }.get().build()
        http.newCall(req).execute().use { response ->
            val body = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrElse { JSONObject() }
            if (!response.isSuccessful || body.optString("status") != "ok") {
                throw BridgeHttpException(response.code, "HOST_STATUS_UNAVAILABLE")
            }
            val hostProfile = when (body.optString("host_profile").uppercase()) {
                "PERSISTENT" -> HostProfile.PERSISTENT
                "EPHEMERAL" -> HostProfile.EPHEMERAL
                else -> HostProfile.EPHEMERAL
            }
            HostLifecycle(
                hostProfile = hostProfile,
                lifecycleStatus = body.optString("host_lifecycle_status", "UNKNOWN"),
                maxLifetimeSeconds = body.optLong("max_lifetime_seconds").takeIf { it > 0L },
                warningSeconds = body.optLong("host_warning_seconds", 3600L).coerceAtLeast(0L),
                emergencyStopLeadSeconds = body.optLong("host_emergency_stop_lead_seconds", 600L).coerceAtLeast(0L),
                expiryAtEpochSeconds = body.optLong("host_expiry_at_epoch_seconds").takeIf { it > 0L },
                remainingSeconds = if (body.has("host_remaining_seconds") && !body.isNull("host_remaining_seconds"))
                    body.optLong("host_remaining_seconds").coerceAtLeast(0L) else null,
                shutdownPending = body.optBoolean("host_shutdown_pending", false)
            )
        }
    }

    /** Legacy mode-keyed storage namespace; neutral identity migration is still pending. */
    val profile: String = profile.trim().uppercase().also {
        require(it.matches(Regex("[A-Z0-9_-]{1,80}"))) { "Invalid broker account profile key." }
    }
    /** Legacy connection hint required by callers; only fresh terminal reports establish account mode. */
    val accountMode: String = accountMode.trim().uppercase().also {
        require(it == "DEMO" || it == "LIVE") { "Account mode must be DEMO or LIVE." }
    }
    val brokerBrand: String = brokerBrand.trim().uppercase().also {
        require(it in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS")) { "Unsupported MT5 broker brand." }
    }
    init { require(this.profile == "${this.brokerBrand}_${this.accountMode}") { "MT5 profile must be the explicit broker/mode slot." } }
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS)
        .addInterceptor(BridgeGateway.interceptor).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    @Volatile private var mainDiscoveryOnline: Boolean = false

    /**
     * Sign-in submitted but not yet proven connected. Held in memory
     * only: the saved slot (login/server/password/generation) is
     * persisted only when state() observes a connected, identity-
     * matched snapshot for this exact login/server/mode. A queued or
     * failed first sign-in therefore never overwrites the saved slot.
     */
    private class PendingVerifiedProfile(
        val login: String,
        val server: String,
        val accessType: String,
        val password: String,
        val savePasswordLocally: Boolean,
        val previousLogin: String,
        val previousServer: String,
        val previousGeneration: String,
        val nextGeneration: String,
        val modePath: ModePath,
    )
    @Volatile private var pendingVerifiedProfile: PendingVerifiedProfile? = null

    /** Bounded seed outcome from the last login POST (code only). */
    @Volatile private var lastCatalogueSeedReason: String = ""

    private fun persistPendingProfile(pending: PendingVerifiedProfile) {
        check(secrets.saveManagedMT5AccountProfile(
            profile, pending.login, pending.server, pending.accessType,
            pending.password, pending.savePasswordLocally,
        )) {
            "MT5 verified this login, but the account could not be saved on this phone. Tap SIGN IN again."
        }
        if (pending.previousGeneration.isNotBlank() &&
            pending.previousGeneration != pending.nextGeneration
        ) {
            if (accountMode == "DEMO" && pending.previousLogin.isNotBlank() &&
                pending.previousServer.isNotBlank()
            ) {
                secrets.clearPathDemoAcceptance(
                    ModeAccountIdentity(
                        pending.modePath, brokerBrand, pending.previousLogin,
                        pending.previousServer, AccountMode.DEMO,
                        pending.previousGeneration,
                    )
                )
            }
            modeArmingPolicy?.onCredentialChanged(
                pending.modePath, brokerBrand,
                pending.previousLogin.ifBlank { pending.login },
            )
        }
        if (pending.previousLogin.isNotBlank() && pending.previousLogin != pending.login) {
            modeArmingPolicy?.onAccountSwitch(pending.modePath, brokerBrand, pending.login)
        }
    }

    data class BridgeDiscovery(
        val status: String,
        val mainBridgeUrl: String = "",
        val lastHeartbeat: String = "",
        val codespaceName: String = "",
        val autoWakeStatus: String = "",
        val message: String = "",
        val supportOnline: Boolean = false
    )

    data class Pairing(val pairingId: String, val code: String, val expiresAt: String)
    data class DemoAcceptance(
        val acceptanceId: String,
        val pairingId: String,
        val identity: ModeAccountIdentity,
        val acceptedAtMs: Long,
        val expiresAtMs: Long,
        val evidenceDigest: String
    )
    data class LiveChallenge(val pairingId: String, val challengeId: String, val typedConfirmation: String, val expiresAt: String)
    data class ServiceReadiness(
        val httpReachable: Boolean, val httpStatus: Int?, val serviceStatus: String,
        val database: String, val managedExecution: String, val errorCode: String = "",
        val perUserTerminalIsolation: String = "unknown",
        val hostProfile: String = "UNKNOWN",
        val backupStatus: String = "NOT_VERIFIED",
        val isolatedSlots: Int = 0,
        val maxIsolatedSlots: Int = 0,
        val bridgeRole: String = "UNKNOWN",
        val liveExecutionConfigured: Boolean = false,
        val liveExecutionEnabled: Boolean = false
    ) {
        /**
         * /health/ready reports infrastructure, not account readiness.
         * Linux returns 200 when persistent isolated-slot infrastructure is ready.
         * Windows compatibility returns 503 NO_VERIFIED_TERMINAL_PAIRING until a
         * real account heartbeat exists; that response still does not verify a pairing.
         */
        val hostRuntimeReady: Boolean
            get() = httpReachable && (
                (httpStatus == 200 && serviceStatus.equals("ready", ignoreCase = true)) ||
                    (httpStatus == 503 && errorCode == "NO_VERIFIED_TERMINAL_PAIRING")
            )
    }
    data class HostLifecycle(
        val hostProfile: HostProfile,
        val lifecycleStatus: String,
        val maxLifetimeSeconds: Long?,
        val warningSeconds: Long,
        val emergencyStopLeadSeconds: Long,
        val expiryAtEpochSeconds: Long?,
        val remainingSeconds: Long?,
        val shutdownPending: Boolean
    )
    data class CommandResult(
        val requestId: String, val queued: Boolean, val detail: String = "", val rejected: Boolean = false,
        val serverCommandId: String = "", val status: String = "",
        val targetTickets: List<String> = emptyList()
    )
    data class CloseAllConfirmation(val token: String, val expiresAt: String, val tickets: List<String>)
    data class Snapshot(
        val hostProfile: HostProfile = HostProfile.EPHEMERAL,
        val managedState: String, val workerStatus: String = "UNKNOWN", val accessType: String, val profileMode: String,
        val connected: Boolean, val terminalOnline: Boolean, val heartbeatFresh: Boolean,
        val state: String, val account: String, val actualLogin: String, val actualServer: String,
        val actualAccountMode: String, val liveAuthorized: Boolean, val tradeAllowed: Boolean,
        val terminalConnected: Boolean, val accountVerified: Boolean, val brokerIdentityVerified: Boolean,
        val currency: String, val balance: Double?, val equity: Double?,
        val margin: Double?, val freeMargin: Double?, val marginLevel: Double?, val leverage: Int?,
        val positions: List<JSONObject>?, val activeOrders: List<JSONObject>?, val closedDeals: List<JSONObject>?,
        val snapshotsValid: Boolean, val lastSignal: JSONObject?, val newsVerdict: JSONObject?, val raw: JSONObject,
        val brokerQuotes: List<VerifiedBrokerQuote>? = null,
        val brokerCandles: List<VerifiedBrokerCandle>? = null,
        val actualCompany: String = "",
        val connectionWarning: String = "MT5 terminal state is not verified.",
        val connectionErrorCode: String = "",
        val profitToday: Double? = null,
        val activeChartSymbol: String = "",
        val activeChartTimeframe: String = "M15",
        /** Terminal-reported scan-only state (EA configuration/claim). */
        val scanOnly: Boolean = false,
        /**
         * Identity-verified terminal connection without the positive-
         * balance requirement: a zero-balance Live account is connected
         * for scan-only proof even though execution stays blocked.
         */
        val identityConnected: Boolean = false,
        /** Bounded catalogue-seed outcome code from the login POST, if any. */
        val catalogueSeedReason: String = ""
    )

    // Saved origin is always the automatically discovered Codespaces Main URL.
    // BuildConfig.MT5_MANAGED_SERVICE_URL is Render Support and is used only for discovery.
    private fun configuredServiceUrl(): String =
        validateBaseUrl(secrets.getManagedMT5ServiceUrl()).orEmpty()
    fun baseUrl(): String = configuredServiceUrl().trimEnd('/')
    /**
     * Pairing token under ANY broker/mode slot: one shared terminal, so
     * reachability must not depend on which profile signs in first
     * (FBS Live first sign-in previously hard-probed DNS while a paired
     * Deriv Demo skipped the probe on the same endpoint).
     */
    fun hasAnyProfilePairing(): Boolean =
        listOf("DERIV", "FBS", "EXNESS", "HFM", "XS").any { brand ->
            listOf("DEMO", "LIVE").any { mode ->
                secrets.getMT5BridgeAccountAppToken("${brand}_$mode").isNotBlank()
            }
        }
    private fun savedLightningPairingReady(): Boolean =
        isLightningBridgeOrigin(configuredServiceUrl()) && hasAnyProfilePairing()
    fun managedConfigured(): Boolean =
        validateBaseUrl(configuredServiceUrl()) != null &&
            (mainDiscoveryOnline || savedLightningPairingReady())

    /** Last reachability stage (DNS/TIMEOUT/CONNECT/HTTP/OFFLINE) for exact sign-in errors. */
    @Volatile var lastBridgeReachabilityStage: String = ""
        private set

    private fun probeHealth(origin: String): JSONObject? = try {
        val request = Request.Builder().url(origin.trimEnd('/') + "/health")
            .header("Accept", "application/json").get().build()
        // Fresh client per probe: a pooled connection / cached resolver
        // result from a transient DNS failure must not strand sign-in.
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .addInterceptor(BridgeGateway.interceptor).build()
            .newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    lastBridgeReachabilityStage = ""
                    JSONObject(response.body?.string().orEmpty())
                } else {
                    lastBridgeReachabilityStage = "HTTP ${response.code}"
                    null
                }
            }
    } catch (error: Exception) {
        lastBridgeReachabilityStage = bridgeReachabilityStage(error)
        null
    }

    /**
     * Keeps a saved Lightning URL only when it still answers /health. A moved
     * studio is silently resolved through the Render directory and saved again.
     */
    private suspend fun ensureReachableLightningBridge(
        forceRediscovery: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val current = validServiceOrigin(secrets.getManagedMT5ServiceUrl())
        // Fast path: a saved Tailscale Funnel origin with a pairing token
        // is trusted without a /health probe round trip on every sign-in.
        // If that origin is stale the sign-in fails transiently and the
        // existing one-retry path re-enters with forceRediscovery=true,
        // which probes and rediscovers through Render as before.
        if (!forceRediscovery && current != null && isSavedFunnelOrigin(current) && hasAnyProfilePairing()) {
            return@withContext true
        }
        if (current != null && isLightningBridgeOrigin(current) &&
            probeHealth(current)?.optString("status") == "ok") return@withContext true
        repeat(3) { attempt ->
            val discovery = runCatching { refreshMainBridgeDiscovery() }.getOrNull()
            val candidate = validServiceOrigin(discovery?.mainBridgeUrl.orEmpty())
                ?: validServiceOrigin(secrets.getManagedMT5ServiceUrl())
            if (discovery?.status == "ONLINE" && candidate != null &&
                isLightningBridgeOrigin(candidate) && probeHealth(candidate)?.optString("status") == "ok") {
                return@withContext true
            }
            // A phone-side DNS failure for the public Funnel hostname is
            // usually transient (resolver/private-DNS hiccup): rediscover
            // through Render and reprobe with backoff before failing.
            if (attempt < 2) delay(if (attempt == 0) 750L else 2_000L)
        }
        false
    }

    /**
     * Replaces a pairing token that may have appeared in a screenshot. The
     * Bridge keeps the previous token only for its short grace window.
     */
    suspend fun rotateLightningPairingToken(): String? {
        if (!isLightningBridgeOrigin(baseUrl())) return null
        val body = request("POST", "/v1/pairing/rotate", JSONObject())
        val token = body.optString("pairing_token")
        if (token.isNotBlank()) secrets.saveMT5BridgeAccountAppToken(profile, token)
        return token.takeIf { it.isNotBlank() }
    }

    suspend fun refreshMainBridgeDiscovery(): BridgeDiscovery = withContext(Dispatchers.IO) {
        // v1.0.15 shipped with an empty MT5_MANAGED_SERVICE_URL variable, so discovery returned
        // before any network call. Fall back to the deployed Render Support relay from render.yaml.
        val support = renderSupportOrigin()
        var discoveryAnswered = false
        try {
            val discoveryRequest = Request.Builder().url("$support/bridge/discovery")
                .header("Accept", "application/json").get().build()
            // Render free tier cold start measured 18.1 s on 2026-12-27, far
            // beyond the normal 5 s call timeout: discovery is the first
            // hop of sign-in, so it gets the same 45 s wake budget as
            // wakeRenderSupport() instead of failing BRIDGE_UNREACHABLE.
            val discoveryBody = wakeClient().newCall(discoveryRequest).execute().use { response ->
                JSONObject(response.body?.string().orEmpty()).also {
                    if (!response.isSuccessful) throw IllegalStateException("Render Support discovery returned HTTP ${response.code}.")
                }
            }
            discoveryAnswered = true
            val status = discoveryBody.optString("status", "OFFLINE").uppercase()
            val lastHeartbeat = discoveryBody.optString("last_heartbeat")
            val codespaceName = discoveryBody.optString("codespace_name")
            val autoWake = discoveryBody.optString("auto_wake_status")
            val mainUrl = discoveryBody.optString("main_bridge_url")
            val lightningOrigin = isLightningBridgeOrigin(mainUrl)
            if (status != "ONLINE" || mainUrl.isBlank() || (codespaceName.isBlank() && !lightningOrigin)) {
                mainDiscoveryOnline = false
                return@withContext BridgeDiscovery(
                    "OFFLINE", lastHeartbeat = lastHeartbeat, codespaceName = codespaceName,
                    autoWakeStatus = autoWake,
                    message = discoveryBody.optString("message", "Main Bridge OFFLINE - Auto-wake in progress"),
                    supportOnline = true
                )
            }
            val origin = validServiceOrigin(mainUrl)
                ?: throw IllegalStateException("Render Support returned an invalid Main Bridge origin.")
            val host = URI(origin).host.orEmpty()
            val lightning = isLightningBridgeOrigin(origin)
            if (!lightning) {
                require(isCodespacesForwardedBridgeOrigin(origin) &&
                    host.startsWith("$codespaceName-8000.", ignoreCase = true)) {
                    "Discovered Main URL does not match the registered host identity."
                }
            }
            val healthRequest = Request.Builder().url("$origin/health")
                .header("Accept", "application/json").apply { addOptionalAccessHeaders(this) }.get().build()
            http.newCall(healthRequest).execute().use { response ->
                val health = JSONObject(response.body?.string().orEmpty())
                val identityOk = if (lightning) {
                    // LIVE stays blocked on a Lightning DEMO host; the pairing vault
                    // and role prove this is the real Main Bridge.
                    (health.optString("pairing_vault") == "READY" || health.optString("auto_pairing") == "ENABLED")
                } else {
                    health.optBoolean("live_execution_configured", false) &&
                        health.optBoolean("live_execution_enabled", false) &&
                        health.optString("expected_forwarded_host").equals(host, ignoreCase = true)
                }
                require(response.isSuccessful && health.optString("status") == "ok" &&
                    health.optString("bridge_role") == "MAIN" && identityOk) {
                    "Discovered Main Bridge failed role and host verification."
                }
            }
            check(secrets.saveManagedMT5ServiceUrl(origin)) {
                "Discovered Main URL could not be stored in encrypted Android settings."
            }
            mainDiscoveryOnline = true
            BridgeDiscovery("ONLINE", origin, lastHeartbeat, codespaceName, autoWake,
                if (lightning) "Main Bridge ONLINE via Lightning AI" else "Main Bridge ONLINE via GitHub host",
                supportOnline = true)
        } catch (error: Exception) {
            // Record the exact stage: discovery answering ONLINE while the
            // Main health probe fails DNS is a phone-resolver failure, not
            // a dead bridge -- the sign-in error must say so.
            lastBridgeReachabilityStage = bridgeReachabilityStage(error)
            mainDiscoveryOnline = false
            BridgeDiscovery("OFFLINE", autoWakeStatus = "AUTO_WAKE_IN_PROGRESS",
                message = "Main Bridge is not ready yet. DestinedFX will check again automatically.",
                supportOnline = discoveryAnswered)
        }
    }
    data class AutoPairing(val bridgeUrl: String, val pairingToken: String, val expiresAt: String)

    /** True when this origin is a Lightning AI Studio public Bridge. */
    fun isLightningBridge(origin: String = baseUrl()): Boolean = isLightningBridgeOrigin(origin)

    /**
     * Fetch the host pairing token from GET /v1/pairing/auto and save it.
     * The Bridge rotates the token on restart, so one retry covers a rotation
     * that happened while the app was offline. HTTPS and a real token are still
     * required; nothing is bypassed.
     */
    suspend fun autoPairLightning(origin: String = baseUrl()): AutoPairing = withContext(Dispatchers.IO) {
        val target = validServiceOrigin(origin)
            ?: throw IllegalStateException("Enter a valid public HTTPS Bridge URL first.")
        require(isLightningBridgeOrigin(target)) {
            "Auto-pair is for a Lightning AI Studio Bridge URL."
        }
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                val request = Request.Builder().url("$target/v1/pairing/auto")
                    .header("Accept", "application/json")
                    .apply { addOptionalAccessHeaders(this) }
                    .get().build()
                http.newCall(request).execute().use { response ->
                    val body = runCatching { JSONObject(response.body?.string().orEmpty()) }
                        .getOrElse { JSONObject() }
                    if (!response.isSuccessful) {
                        val code = body.optJSONObject("detail")?.optString("code").orEmpty()
                        throw BridgeHttpException(response.code,
                            code.ifBlank { "Bridge auto-pair failed (HTTP ${response.code})." })
                    }
                    val token = body.optString("pairing_token")
                    require(body.optBoolean("paired", false) && token.isNotBlank()) {
                        "Bridge did not return a pairing token."
                    }
                    val reported = body.optString("bridge_url").trimEnd('/')
                    require(reported.isBlank() || reported.equals(target, ignoreCase = true)) {
                        "Bridge reported a different public URL."
                    }
                    check(secrets.saveManagedMT5ServiceUrl(target)) {
                        "The Bridge URL could not be saved in secure storage."
                    }
                    check(secrets.saveMT5BridgeAccountAppToken(profile, token)) {
                        "The pairing token could not be saved in secure storage."
                    }
                    mainDiscoveryOnline = true
                    return@withContext AutoPairing(target, token, body.optString("expires_at"))
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                lastError = error
                if (attempt == 0) delay(1_500L)
            }
        }
        throw (lastError as? IOException)?.let { wrapBridgeTransport("/v1/pairing/auto", it) }
            ?: lastError ?: IllegalStateException("Bridge auto-pair failed.")
    }

    /**
     * Accept the token embedded in the owner's READY link. This is the same
     * host token auto-pair would issue; it marks the saved Lightning origin
     * online without contacting Render or GitHub.
     */
    fun acceptSavedLightningPairing(origin: String, token: String) {
        val target = validServiceOrigin(origin)
            ?: throw IllegalStateException("The Lightning link must contain a public HTTPS Bridge URL.")
        require(isLightningBridgeOrigin(target)) {
            "Only a Lightning AI Studio Bridge link is accepted here."
        }
        require(token.isNotBlank()) { "The Lightning READY link did not contain a pairing token." }
        check(secrets.saveManagedMT5ServiceUrl(target)) {
            "The Lightning Bridge URL could not be saved in secure storage."
        }
        check(secrets.saveMT5BridgeAccountAppToken(profile, token)) {
            "The Lightning pairing token could not be saved in secure storage."
        }
        mainDiscoveryOnline = true
    }

    /**
     * One tap, no typing: find the Bridge, then pair.
     * Order: the saved Lightning URL, then the discovery relay, then the
     * Lightning host the app already knows. The token comes from
     * GET /v1/pairing/auto over HTTPS, so nothing is copied by hand.
     */
    suspend fun autoConnect(): AutoPairing = withContext(Dispatchers.IO) {
        val saved = baseUrl()
        if (isLightningBridgeOrigin(saved)) return@withContext autoPairLightning(saved)
        val discovery = refreshMainBridgeDiscovery()
        val discovered = discovery.mainBridgeUrl.trimEnd('/')
        if (isLightningBridgeOrigin(discovered)) return@withContext autoPairLightning(discovered)
        throw IllegalStateException(
            "No Lightning Bridge found yet. Run ./drive.sh on the studio, then tap CONNECT again."
        )
    }

    data class HostHealth(val url: String, val httpStatus: Int?, val latencyMs: Long, val error: String)

    /**
     * Wakes a sleeping Render free-tier instance. A cold start measured 17.1 s on 2026-12-06,
     * far beyond the normal 5 s call timeout, so this probe alone uses a 45 s budget.
     */
    /** Cold-start budget for Render Support requests (see wakeRenderSupport). */
    private fun wakeClient(): OkHttpClient = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS).build()

    suspend fun wakeRenderSupport(): HostHealth = withContext(Dispatchers.IO) {
        val url = renderSupportOrigin() + "/health"
        val started = System.currentTimeMillis()
        val client = wakeClient()
        try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").get().build())
                .execute().use { response ->
                    HostHealth(url, response.code, System.currentTimeMillis() - started,
                        if (response.isSuccessful) "" else "HTTP ${response.code}")
                }
        } catch (error: Exception) {
            HostHealth(url, null, System.currentTimeMillis() - started, describeHostError(error))
        }
    }

    override fun hasPairing(): Boolean = secrets.getMT5BridgeAccountAppToken(profile).isNotBlank()
    /** Pre-login configuration check. Unlike /health/ready, this does not require a paired terminal heartbeat. */
    suspend fun checkServiceConfiguration(): ServiceReadiness = withContext(Dispatchers.IO) {
        val base = validateBaseUrl(baseUrl()) ?: return@withContext ServiceReadiness(false, null, "CONFIGURATION_REQUIRED", "unknown", "unknown")
        val req = Request.Builder().url(base + "/health/config").header("Accept", "application/json")
            .apply { addOptionalAccessHeaders(this) }.get().build()
        try {
            http.newCall(req).execute().use { response ->
                val body = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrElse { JSONObject() }
                val detail = body.optJSONObject("detail")
                ServiceReadiness(
                    httpReachable = true,
                    httpStatus = response.code,
                    serviceStatus = body.optString("status", if (response.isSuccessful) "unknown" else "not_configured"),
                    database = body.optString("database", "unknown"),
                    managedExecution = body.optString("managed_execution", "unknown"),
                    errorCode = detail?.optString("code").orEmpty(),
                    perUserTerminalIsolation = body.optString("per_user_terminal_isolation", "unknown"),
                    hostProfile = body.optString("host_profile", "UNKNOWN"),
                    backupStatus = body.optJSONObject("backup")?.optString("status", "NOT_VERIFIED") ?: "NOT_VERIFIED",
                    isolatedSlots = body.optInt("isolated_slots", 0),
                    maxIsolatedSlots = body.optInt("max_isolated_slots", 0),
                    bridgeRole = body.optString("bridge_role", "UNKNOWN").uppercase(),
                    liveExecutionConfigured = body.optBoolean("live_execution_configured", false),
                    liveExecutionEnabled = body.optBoolean("live_execution_enabled", false)
                )
            }
        } catch (e: BridgeGatewayException) {
            ServiceReadiness(false, null, e.failure.name, "unknown", "unknown", e.failure.name)
        } catch (_: Exception) {
            ServiceReadiness(false, null, "unreachable", "unknown", "unknown")
        }
    }

    /** Probes service readiness independently of any paired account or terminal. HTTP 200 alone is not trading readiness. */
    suspend fun checkServiceReadiness(): ServiceReadiness = withContext(Dispatchers.IO) {
        val base = validateBaseUrl(baseUrl()) ?: return@withContext ServiceReadiness(false, null, "CONFIGURATION_REQUIRED", "unknown", "unknown")
        val req = Request.Builder().url(base + "/health/ready").header("Accept", "application/json")
            .apply { addOptionalAccessHeaders(this) }.get().build()
        try {
            http.newCall(req).execute().use { response ->
                val body = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrElse { JSONObject() }
                val detail = body.optJSONObject("detail")
                ServiceReadiness(
                    httpReachable = true, httpStatus = response.code,
                    serviceStatus = body.optString("status", if (response.isSuccessful) "unknown" else "not_ready"),
                    database = body.optString("database", "unknown"),
                    managedExecution = body.optString("managed_execution", "unknown"),
                    errorCode = detail?.optString("code").orEmpty(),
                    perUserTerminalIsolation = body.optString("per_user_terminal_isolation", "unknown"),
                    hostProfile = body.optString("host_profile", "UNKNOWN"),
                    isolatedSlots = body.optInt("isolated_slots", 0),
                    maxIsolatedSlots = body.optInt("max_isolated_slots", 0)
                )
            }
        } catch (e: BridgeGatewayException) {
            ServiceReadiness(false, null, e.failure.name, "unknown", "unknown", e.failure.name)
        } catch (_: Exception) { ServiceReadiness(false, null, "unreachable", "unknown", "unknown") }
    }

    /** Registers the credential identity; terminal-reported mode is resolved by the bridge after claim. */
    suspend fun registerManagedAccount(
        login: String,
        password: String,
        server: String,
        accessType: String,
        consent: Boolean,
        savePasswordLocally: Boolean = false,
        costModel: String = "OBSERVED_ROUND_TURN",
        commissionPerLot: Double = 0.0,
        costEvidence: String = "",
        ownerBootstrapCode: String = "",
        forceBridgeRediscovery: Boolean = false
    ): Snapshot {
        check(secrets.isSecureStorageAvailable) { "Secure storage is unavailable; managed account registration was not attempted." }
        require(accessType == "MASTER" || accessType == "INVESTOR")
        require(brokerBrand in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS")) { "Unsupported MT5 broker brand." }
        // FBS demo/live sign in through this same path as every other
        // broker, entirely inside the app: the bridge seeds its merged
        // server list itself before the attempt, and if the exact
        // server/mode is wrong the bridge job error is surfaced exactly
        // instead of a fake success. No external file or upload step.
        require(consent) { "Explicit consent is required before sending broker credentials." }
        require(login.trim().matches(Regex("[0-9]{1,20}"))) { "Account login must contain digits only." }
        val exactServer = server.trim()
        require(server == exactServer && Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(exactServer)) {
            "Exact broker server is required; spaces and :port suffixes are not allowed."
        }
        require(password.isNotBlank()) { "Broker password is required." }
        // Platform gate, before any network/password use: the terminal is
        // MT5, so an MT4-only server (e.g. FBS-Real-5) can never sign in.
        require(!Mt5ServerCatalog.isMt4OnlyServer(brokerBrand, exactServer)) {
            "PLATFORM_MT4_UNSUPPORTED: $exactServer is an MT4 server and the " +
                "DestinedFX terminal is MT5; an MT4 account cannot sign in here. " +
                if (accountMode == "DEMO") {
                    "Use an MT5 demo account and its exact server. Password was not sent."
                } else {
                    "Use an MT5 live account and its exact server. Password was not sent."
                }
        }

        // Never bypass the Bridge login POST just because the terminal is
        // already authorized: that skipped password verification (wrong
        // password appeared to sign in) and never updated the expected
        // login/server keys state() identity-matches against, so a stale
        // saved login left connected=false forever ("Reconnecting...").
        // The Bridge verifies the password first, then returns 409
        // PAIRING_TERMINAL_ALREADY_ACTIVE for the same account, handled
        // below by returning the verified active snapshot.
        val configuredOrigin = baseUrl()
        val lightningCandidate = configuredOrigin.isBlank() || isLightningBridgeOrigin(configuredOrigin) || configuredOrigin.equals(RENDER_SUPPORT_DEFAULT_ORIGIN, true)
        val lightningHost = if (lightningCandidate) {
            ensureReachableLightningBridge(forceBridgeRediscovery).also {
                if (!it) throw IllegalStateException(
                    "BRIDGE_UNREACHABLE: sign-in service " +
                        (lastBridgeReachabilityStage.ifBlank { "OFFLINE" }) +
                        " at health/discovery stage for $brokerBrand $accountMode $exactServer; " +
                        "password was not sent"
                )
            }
        } else false
        // Render is discovery-only and cannot issue management assertions;
        // tunnel/Lightning hosts authenticate with the host-issued pairing
        // token, so only fetch an assertion for non-lightning hosts.
        val managementIdentityAssertion = if (lightningHost) "" else
            runCatching { managementIdentityAssertionProvider?.invoke().orEmpty() }.getOrDefault("")
        if (!lightningHost) {
            require(managedConfigured()) { "CONFIGURATION_REQUIRED" }
            require(managementIdentityAssertion.length >= 100) {
                "MANAGEMENT_SIGN_IN_REQUIRED: sign in to the DestinedFX management account before registering broker credentials."
            }
            val serviceConfiguration = checkServiceConfiguration()
            require(
                serviceConfiguration.httpReachable && serviceConfiguration.httpStatus == 200 &&
                    serviceConfiguration.serviceStatus == "configured" &&
                    serviceConfiguration.database == "ok" && serviceConfiguration.managedExecution == "configured"
            ) { "SERVICE_CONFIGURATION_NOT_READY: the managed bridge database and execution configuration must be ready before broker credentials are submitted." }
            require(isManagedTerminalIsolationStatusAccepted(serviceConfiguration.perUserTerminalIsolation)) {
                "PER_USER_TERMINAL_ISOLATION_REQUIRED: this host has not attested an accepted per-user MT5 terminal-isolation path. Broker credentials were not submitted."
            }
        }
        require(costModel in setOf("OBSERVED_ROUND_TURN", "CONFIGURED_ROUND_TURN", "CONFIGURED_PER_SIDE", "ZERO_COMMISSION_SPREAD_ONLY")) { "Invalid transaction cost model." }
        require(commissionPerLot.isFinite() && commissionPerLot >= 0.0) { "Commission must be finite and non-negative." }
        val evidence = costEvidence.trim()
        require(evidence.length <= 512 && evidence.none { it.code < 32 || it.code == 127 }) { "Cost evidence reference contains invalid characters." }
        when (costModel) {
            "OBSERVED_ROUND_TURN" -> require(commissionPerLot == 0.0 && evidence.isEmpty()) { "Observed mode uses broker deal history and must not include a configured commission." }
            "ZERO_COMMISSION_SPREAD_ONLY" -> require(commissionPerLot == 0.0 && evidence.length >= 8) { "Zero-commission mode requires a broker pricing reference; the EA will calculate spread and slippage costs live." }
        else -> require(commissionPerLot > 0.0 && evidence.length >= 8) { "Configured commission requires a positive account-currency amount per standard lot and a broker pricing reference." }
        }
        val previousLogin = secrets.getManagedMT5AccountLogin(profile)
        val previousServer = secrets.getManagedMT5AccountServer(profile)
        val previousGeneration = secrets.getManagedMT5CredentialGeneration(profile)
        // Do NOT persist the typed profile yet: a wrong password previously
        // overwrote the saved slot, its saved password and its credential
        // generation (and cleared demo acceptance / live arming) before the
        // terminal verified anything, so session restore and Trade Review
        // then expected an account that never signed in. The generation is
        // computed without saving; the slot is written only after the
        // Bridge verifies this exact login below, before state() so its
        // identity match reads the verified login/server.
        val nextGeneration = secrets.managedMT5CredentialGeneration(login.trim(), exactServer, password)
        val modePath = when (brokerBrand) {
            "FBS" -> ModePath.FBS_MT5
            "EXNESS" -> ModePath.EXNESS_MT5
            "HFM" -> ModePath.HFM_MT5
            "DERIV" -> ModePath.DERIV_MT5
            "XS" -> ModePath.XS_MT5
            else -> throw IllegalStateException("Unsupported MT5 broker brand")
        }
        // A fresh attempt supersedes any unproven pending profile from
        // an earlier attempt on this client.
        pendingVerifiedProfile = null
        val pendingProfile = PendingVerifiedProfile(
            login = login.trim(), server = exactServer, accessType = accessType,
            password = password, savePasswordLocally = savePasswordLocally,
            previousLogin = previousLogin, previousServer = previousServer,
            previousGeneration = previousGeneration, nextGeneration = nextGeneration,
            modePath = modePath,
        )
        if (secrets.getMT5BridgeAccountAppToken(profile).isNotBlank() &&
            !secrets.isMT5BridgeAutoPaired(profile) &&
            !isLightningBridgeOrigin(baseUrl())) {
            // Migrate older temporary/manual pairings without holding the login
            // screen open while an offline worker is being restarted. Queue cleanup
            // once, and permit auto-pair only after the Bridge confirms process death.
            val revocation = request("GET", "/v1/app/pairing/revocation-status")
            val status = revocation.optString("status", "UNKNOWN").uppercase()
            when (status) {
                "REVOKED" -> {
                    require(revocation.optBoolean("terminal_stopped", false)) {
                        "PAIRING_MIGRATION_UNVERIFIED: previous MT5 terminal shutdown was not confirmed."
                    }
                    secrets.clearMT5BridgeAccountAppToken(profile)
                    secrets.clearMT5BridgeAccountPendingCommand(profile)
                    secrets.clearMT5BridgeAccountSafetyStop(profile)
                }
                "NOT_REQUESTED" -> {
                    val queued = request("DELETE", "/v1/app/pairing")
                    require(queued.optString("job_id").isNotBlank() && queued.optBoolean("deprovision_queued")) {
                        "PAIRING_MIGRATION_FAILED: the previous MT5 terminal shutdown could not be queued."
                    }
                    throw IllegalStateException(
                        "PAIRING_MIGRATION_PENDING: the previous MT5 terminal is being safely logged out. " +
                            "Connect again after the worker confirms it is stopped; no pairing code is required."
                    )
                }
                "QUEUED", "LEASED", "PROVISIONING", "AUTHENTICATING" ->
                    throw IllegalStateException(
                        "PAIRING_MIGRATION_PENDING: the previous MT5 terminal is still shutting down. " +
                            "Connect again when cleanup finishes; no pairing code is required."
                    )
                "FAILED" ->
                    throw IllegalStateException(
                        "PAIRING_MIGRATION_FAILED: the previous MT5 terminal could not be safely stopped. " +
                            "Do not connect another account until worker cleanup is verified."
                    )
                else -> throw IllegalStateException(
                    "PAIRING_MIGRATION_STATUS_UNKNOWN: the previous MT5 terminal shutdown could not be verified."
                )
            }
        }
        if (secrets.getMT5BridgeAccountAppToken(profile).isBlank()) {
            if (isLightningBridgeOrigin(baseUrl())) {
                autoPairLightning(baseUrl())
            } else {
                val deviceId = secrets.getOrCreateMT5BridgeDeviceId()
                require(deviceId.matches(Regex("[a-fA-F0-9-]{36}"))) {
                    "A secure device identity is unavailable; automatic Bridge pairing was not attempted."
                }
                autoPairWithIdentity(deviceId, managementIdentityAssertion)
            }
        }
        val payload = mt5LoginPayload(
            login = login, server = exactServer, password = password,
            accessType = accessType, brokerBrand = brokerBrand, consent = consent,
            accountMode = accountMode, credentialGeneration = nextGeneration,
            costModel = costModel, commissionPerLot = commissionPerLot, costEvidence = evidence,
        )
        suspend fun postLogin() {
            val body = request("POST", "/v1/app/login", payload,
                managementIdentityAssertion = managementIdentityAssertion)
            lastCatalogueSeedReason = body.optJSONObject("catalogue_seed")
                ?.optString("reason").orEmpty().trim().uppercase()
                .takeIf { it.matches(Regex("[A-Z0-9_]{3,64}")) }.orEmpty()
        }
        fun activeJobMatches(snapshot: Snapshot?): Boolean {
            val managed = snapshot?.raw?.optJSONObject("managed_execution")
            return snapshot != null && activeJobMatchesIdentity(
                workerStatus = snapshot.workerStatus,
                managedBrand = managed?.optString("broker_brand").orEmpty(),
                managedMode = managed?.optString("account_mode").orEmpty(),
                requestedLogin = managed?.optString("requested_login").orEmpty(),
                requestedServer = managed?.optString("requested_server").orEmpty(),
                brand = brokerBrand, mode = accountMode,
                login = login.trim(), server = exactServer,
            )
        }
        fun decisionFor(active: Snapshot?) = activeAccountSwitchDecision(
            activeLogin = active?.actualLogin.orEmpty(),
            activeServer = active?.actualServer.orEmpty(),
            activeMode = active?.actualAccountMode.orEmpty(),
            typedLogin = login.trim(), typedServer = exactServer,
            typedMode = accountMode,
            botState = active?.state.orEmpty(),
            positionCount = active?.positions?.size,
            orderCount = active?.activeOrders?.size,
            terminalOnline = active?.terminalOnline == true,
            heartbeatFresh = active?.heartbeatFresh == true,
        )
        fun blocked(active: Snapshot?, decision: ActiveAccountSwitchDecision) =
            IllegalStateException(
                activeAccountBlockedMessage(
                    decision = decision,
                    activeLogin = active?.actualLogin.orEmpty(),
                    activeServer = active?.actualServer.orEmpty(),
                    activeMode = active?.actualAccountMode.orEmpty(),
                    activeCompany = active?.actualCompany.orEmpty(),
                    botState = active?.state.orEmpty(),
                    positionCount = active?.positions?.size,
                    orderCount = active?.activeOrders?.size,
                    brokerBrand = brokerBrand, accountMode = accountMode,
                    server = exactServer,
                )
            )
        suspend fun switchOutActive(active: Snapshot) {
            if (active.actualAccountMode == "LIVE") {
                runCatching { clearLiveAuthorization(force = true) }
            }
            revoke()
            if (isLightningBridgeOrigin(baseUrl())) {
                autoPairLightning(baseUrl())
            } else {
                val deviceId = secrets.getOrCreateMT5BridgeDeviceId()
                require(deviceId.matches(Regex("[a-fA-F0-9-]{36}"))) {
                    "A secure device identity is unavailable; automatic Bridge pairing was not attempted."
                }
                autoPairWithIdentity(deviceId, managementIdentityAssertion)
            }
        }
        // Preflight before any password is transmitted: if a different
        // account is active and cannot be safely switched, fail here with
        // its identity; if flat/stopped, sign it out first, then POST once.
        if (hasPairing()) {
            val active = runCatching { state() }.getOrNull()
            val managed = active?.raw?.optJSONObject("managed_execution")
            val requestedSameAccount = managed != null &&
                managed.optString("broker_brand").equals(brokerBrand, true) &&
                managed.optString("account_mode").equals(accountMode, true) &&
                managed.optString("requested_login") == login.trim() &&
                managed.optString("requested_server") == exactServer
            val activeDifferent = active != null && !requestedSameAccount &&
                (active.actualLogin.isNotBlank() &&
                    (active.actualLogin != login.trim() ||
                        active.actualServer != exactServer ||
                        active.actualAccountMode != accountMode) ||
                    (active.actualLogin.isBlank() &&
                        active.workerStatus.uppercase() in setOf(
                            "QUEUED", "AWAITING_ATTESTATION", "LEASED",
                            "PROVISIONING", "AUTHENTICATING", "READY")))
            if (activeDifferent && active != null) {
                val decision = decisionFor(active)
                if (decision == ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE) {
                    switchOutActive(active)
                } else {
                    throw blocked(active, decision)
                }
            }
        }
        // Arm the pending profile immediately before the password POST
        // (after preflight, so an already-active account cannot persist
        // before password verification): if the POST response is lost to
        // a transport close after the bridge queued the job, state()
        // polling can still persist the slot when this exact account
        // connects. Definitive HTTP failures clear it below.
        pendingVerifiedProfile = pendingProfile
        try {
            postLogin()
        } catch (failure: BridgeTransportException) {
            // The login POST may have reached the bridge before the
            // connection closed. Never blindly re-POST the password:
            // if a queued/active job for this exact identity exists,
            // adopt its snapshot and let the caller poll it; otherwise
            // surface the coded transport failure for a guarded retry.
            val active = runCatching { state() }.getOrNull()
            if (activeJobMatches(active)) return active!!
            throw failure
        } catch (failure: BridgeHttpException) {
            if (failure.status == 409 && failure.safeDescription == "PAIRING_TERMINAL_ALREADY_ACTIVE") {
                val active = runCatching { state() }.getOrNull()
                if (active != null && active.actualLogin == login.trim() && active.actualServer == exactServer &&
                    active.terminalOnline && active.heartbeatFresh && active.terminalConnected &&
                    active.actualAccountMode == accountMode
                ) {
                    // Bridge verified the password for the already-active,
                    // connected account: persist, then re-read so identity
                    // matches.
                    persistPendingProfile(pendingProfile)
                    pendingVerifiedProfile = null
                    return state()
                }
                // One shared terminal: signing in to a different account is
                // an explicit switch request. When the active account is
                // verified flat and the bot is stopped, sign it out
                // (verified terminal shutdown), re-pair and retry once --
                // for every broker/mode, so Demo is never trapped by a
                // stale Live (or other-broker) session. Running bot, open
                // positions/orders or unknown state fail closed below with
                // the active identity and the on-screen sign-out action.
                val decision = decisionFor(active)
                if (decision == ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE && active != null) {
                    switchOutActive(active)
                    try {
                        postLogin()
                    } catch (retryFailure: BridgeTransportException) {
                        val retried = runCatching { state() }.getOrNull()
                        if (activeJobMatches(retried)) return retried!!
                        throw retryFailure
                    } catch (retryFailure: BridgeHttpException) {
                        pendingVerifiedProfile = null
                        throw retryFailure
                    }
                } else {
                    pendingVerifiedProfile = null
                    throw blocked(active, decision)
                }
            } else {
                pendingVerifiedProfile = null
                throw failure
            }
        }
        // Queued/accepted is not proof: persist the slot only when
        // state() observes this exact account connected (see
        // pendingVerifiedProfile). Until then the saved slot is untouched.
        return state()
    }

    suspend fun pair(ownerBootstrapCode: String = "", managementIdentityAssertion: String = ""): Pairing {
        check(secrets.isSecureStorageAvailable) { "Secure storage is unavailable; pairing request was not sent." }
        require(managementIdentityAssertion.length >= 100) {
            "MANAGEMENT_SIGN_IN_REQUIRED: a signed management identity assertion is required for MT5 pairing."
        }
        var bootstrap = ownerBootstrapCode.trim()
        require(bootstrap.length <= 200 && bootstrap.none { it.code < 32 || it.code == 127 }) {
            "Invalid owner bootstrap code."
        }
        // Public Codespaces mode requires a one-use owner code. Obtain it over HTTPS using
        // the same short-lived signed management identity; do not ask users to copy codes
        // from a Codespaces terminal or persist the code on the device.
        if (bootstrap.isBlank()) {
            val host = request("GET", "/health", includeAppAuthorization = false)
            if (host.optBoolean("public_exposure", false)) {
                val issued = request(
                    "POST", "/v1/owner/bootstrap-code", JSONObject(),
                    managementIdentityAssertion = managementIdentityAssertion,
                    includeAppAuthorization = false
                )
                bootstrap = issued.optString("owner_bootstrap_code")
                require(bootstrap.isNotBlank()) { "Bridge did not issue a one-time pairing bootstrap code." }
            }
        }
        val body = request(
            "POST", "/v1/pairings", JSONObject(),
            ownerBootstrapCode = bootstrap.takeIf { it.isNotEmpty() },
            managementIdentityAssertion = managementIdentityAssertion.takeIf { it.isNotBlank() }
        )
        val code = body.optString("pairing_code"); val token = body.optString("app_token")
        require(code.isNotBlank() && token.isNotBlank()) { "Bridge returned an incomplete pairing response." }
        val pairingId = body.optString("pairing_id")
        require(pairingId.isNotBlank()) { "Bridge returned an incomplete pairing identity." }
        val expiresAt = body.optString("expires_at")
        val expiresAtMillis = parseServerTimeMillis(expiresAt)
        require(expiresAtMillis > 0L) { "Bridge returned an invalid pairing-code expiry." }
        val verification = request(
            "POST",
            "/v1/app/pairing/verify",
            JSONObject().put("pairing_code", code),
            includeAppAuthorization = true,
            appTokenOverride = token
        )
        require(verification.optString("pairing_id") == pairingId &&
            verification.optString("pairing_code_status") == "AVAILABLE" &&
            parseServerTimeMillis(verification.optString("expires_at")) == expiresAtMillis &&
            verification.optBoolean("app_token_authenticated", false)
        ) { "Bridge pairing response did not pass code/token verification." }
        check(secrets.saveMT5BridgePairingCredentials(profile, code, token, expiresAtMillis)) {
            "Bridge pairing credentials could not be durably stored in encrypted preferences."
        }
        return Pairing(pairingId, code, expiresAt)
    }

    /** Obtain a permanent server-owned pairing through the saved signed Management session. */
    suspend fun autoPair(deviceId: String): Pairing {
        check(secrets.isSecureStorageAvailable) { "Secure storage is unavailable; automatic pairing was not attempted." }
        val identity = managementIdentityAssertionProvider?.invoke().orEmpty()
        require(identity.length in 100..8192) {
            "MANAGEMENT_SIGN_IN_REQUIRED: an active saved Management session is required for secure automatic pairing."
        }
        return autoPairWithIdentity(deviceId, identity)
    }

    private suspend fun autoPairWithIdentity(deviceId: String, identity: String): Pairing {
        require(deviceId.matches(Regex("[a-fA-F0-9-]{36}"))) { "A secure device identity is unavailable." }
        val body = request(
            "POST", "/v1/app/auto-pair",
            JSONObject().put("broker_brand", brokerBrand)
                .put("account_mode", accountMode)
                .put("device_id", deviceId.lowercase()),
            managementIdentityAssertion = identity,
            includeAppAuthorization = false,
            allowAutoPairRefresh = false
        )
        val code = body.optString("pairing_code")
        val appToken = body.optString("app_token")
        val pairingId = body.optString("pairing_id")
        val expiresAt = body.optString("expires_at")
        val expiresAtMillis = parseServerTimeMillis(expiresAt)
        require(body.optBoolean("permanent", false) && pairingId.isNotBlank() &&
            code.matches(Regex("[A-Za-z0-9_-]{16,200}")) &&
            appToken.matches(Regex("[A-Za-z0-9_-]{32,200}")) && expiresAtMillis > 0L) {
            "Bridge returned an invalid automatic pairing response."
        }
        val verification = request(
            "POST", "/v1/app/pairing/verify", JSONObject().put("pairing_code", code),
            includeAppAuthorization = true, appTokenOverride = appToken,
            allowAutoPairRefresh = false
        )
        require(verification.optString("pairing_id") == pairingId &&
            verification.optString("pairing_code_status").uppercase() in setOf("AVAILABLE", "CLAIMED") &&
            parseServerTimeMillis(verification.optString("expires_at")) == expiresAtMillis &&
            verification.optBoolean("app_token_authenticated", false)) {
            "Bridge automatic identity did not pass app/terminal pairing verification."
        }
        check(secrets.saveMT5BridgeAutoPairingCredentials(profile, code, appToken, expiresAtMillis)) {
            "Automatic Bridge identity could not be saved in encrypted Android storage."
        }
        return Pairing(pairingId, code, expiresAt)
    }

    fun pairingCodeExpired(): Boolean {
        val expiry = secrets.getMT5BridgeAccountPairingExpiresAtMillis(profile)
        return expiry > 0L && expiry <= System.currentTimeMillis()
    }

    suspend fun liveAccount(): JSONObject = request("GET", "/account/live")

    override suspend fun state(): Snapshot {
        val obj = request("GET", "/v1/app/state")
        val account = obj.optJSONObject("account")
        val managed = obj.optJSONObject("managed_execution")
        val age = obj.optLong("heartbeat_age_seconds", Long.MAX_VALUE)
        val staleAfter = obj.optLong("heartbeat_stale_seconds", 15L)
        val online = obj.optBoolean("terminal_online", false)
        val freshness = age >= 0 && age <= staleAfter && online
        val terminalConnected = obj.optBoolean("terminal_connected", false)
        val actualLogin = account?.optString("login").orEmpty()
        val actualServer = account?.optString("server").orEmpty()
        val actualCompany = account?.optString("company").orEmpty()
        val actualMode = account?.optString("account_mode").orEmpty().uppercase()
        val balance = account?.let { finite(it, "balance") }
        val equity = account?.let { finite(it, "equity") }
        val margin = account?.let { finite(it, "margin") }
        val freeMargin = account?.let { finite(it, "free_margin") }
        val profitToday = account?.let { finite(it, "profit_today") }
        val financialSnapshotValid = balance != null && balance > 0.0 && equity != null && equity > 0.0 &&
            margin != null && freeMargin != null
        var expectedLogin = secrets.getManagedMT5AccountLogin(profile)
        var expectedServer = secrets.getManagedMT5AccountServer(profile)
        val managedBrand = managed?.optString("broker_brand").orEmpty().uppercase()
        val managedLogin = managed?.optString("requested_login").orEmpty()
        val managedServer = managed?.optString("requested_server").orEmpty()
        val managedMode = managed?.optString("account_mode").orEmpty().uppercase()
        var localIdentityMatches = expectedLogin.isNotBlank() && actualLogin == expectedLogin &&
            expectedServer.isNotBlank() && actualServer == expectedServer &&
            managedLogin == expectedLogin && managedServer == expectedServer &&
            managedBrand == brokerBrand && managedMode == accountMode && actualCompany.isNotBlank()
        val brokerIdentityVerified = managed?.optBoolean(
            "broker_identity_verified", obj.optBoolean("broker_identity_verified", false)
        ) == true
        // Persist-before-proof fix: a submitted sign-in writes the saved
        // slot only now, on a connected identity-matched snapshot for
        // the exact pending login/server/mode. Balance may be zero (an
        // unfunded Live account is still terminal-proven identity; its
        // execution gates stay closed separately).
        val pending = pendingVerifiedProfile
        if (pending != null && online && freshness && terminalConnected &&
            actualLogin == pending.login && actualServer == pending.server &&
            actualMode == accountMode && brokerIdentityVerified &&
            obj.optBoolean("account_identity_verified", false) &&
            managedLogin == pending.login && managedServer == pending.server &&
            managedBrand == brokerBrand && managedMode == accountMode &&
            balance != null && balance >= 0.0 && equity != null && equity >= 0.0
        ) {
            persistPendingProfile(pending)
            pendingVerifiedProfile = null
            expectedLogin = pending.login
            expectedServer = pending.server
            localIdentityMatches = actualCompany.isNotBlank()
        }
        val verified = obj.optBoolean("account_identity_verified", false) && localIdentityMatches &&
            actualMode in setOf("DEMO", "LIVE") && actualMode == accountMode
        val zeroBalanceWarning = zeroBalanceDisconnectedMessage(balance, equity)
        val accountBalanceUnavailable = balance == null || balance <= 0.0 || equity == null || equity <= 0.0
        val suppressFinancialDisplay = zeroBalanceWarning != null || accountBalanceUnavailable
        val managedJobError = mt5ManagedJobError(
            managed?.optString("error_code"), managed?.optString("error_message"),
        )
        val managedState = managed?.let { it.optString("status", it.optString("state", "")) }.orEmpty().uppercase()
        val workerStatus = managed?.optString("worker_status", "UNKNOWN").orEmpty().uppercase()
        // A queued/authenticating job has no readable terminal identity
        // yet: it must never render as a profile mismatch (which told
        // the user to sign out the account they were signing in to).
        // Transient heartbeat/offline job codes during authentication
        // are stage noise, not a terminal verdict; definitive codes
        // (credentials/server/disabled) still surface exactly.
        val signInInProgress = signInInProgress(workerStatus, managedState)
        val effectiveJobError = if (signInInProgress &&
            managedJobError?.substringBefore(":") in setOf(
                "TERMINAL_HEARTBEAT_STALE", "MT5_HEARTBEAT_STALE",
                "MT5_TERMINAL_OFFLINE", "TERMINAL_OFFLINE", "EA_OFFLINE",
            )
        ) null else managedJobError
        val verifiedConnected = online && freshness && terminalConnected && verified &&
            brokerIdentityVerified && localIdentityMatches && actualMode == accountMode
        val connectionErrorCode = obj.optJSONObject("connection_error")?.optString("code")
            ?.takeIf { it.isNotBlank() }
            ?: if (!verifiedConnected && effectiveJobError != null)
                effectiveJobError.substringBefore(":")
            else if (online && terminalConnected && verified && brokerIdentityVerified && accountBalanceUnavailable)
                "ACCOUNT_BALANCE_UNAVAILABLE" else ""
        val connectionWarning = when {
            // Exact terminal job error first (masked): e.g. an FBS attempt
            // whose server is missing from the terminal server list must
            // say so, not hide behind a generic mismatch/offline note.
            !verifiedConnected && effectiveJobError != null -> effectiveJobError
            signInInProgress && !verifiedConnected ->
                "MT5_SIGN_IN_IN_PROGRESS: terminal sign-in is still in progress."
            !localIdentityMatches -> "MT5_ACCOUNT_PROFILE_MISMATCH: selected login/server differs from broker-reported identity."
            !brokerIdentityVerified -> "MT5_BROKER_IDENTITY_UNVERIFIED: broker company/server identity did not pass validation."
            !online -> "MT5_TERMINAL_OFFLINE: no fresh authenticated MT5 heartbeat."
            !freshness -> "MT5_HEARTBEAT_STALE: terminal heartbeat is outside the accepted freshness window."
            !terminalConnected -> "MT5_TERMINAL_DISCONNECTED: terminal reports disconnected."
            !verified -> "MT5_ACCOUNT_IDENTITY_UNVERIFIED: broker account identity is not verified."
            connectionErrorCode == "ACCOUNT_BALANCE_UNAVAILABLE" ->
                "ACCOUNT_BALANCE_UNAVAILABLE: broker balance/equity is missing or non-positive; verified quotes may remain visible, but trading is blocked."
            !financialSnapshotValid ->
                "ACCOUNT_FINANCIAL_SNAPSHOT_UNAVAILABLE: balance, equity, margin or free margin is incomplete; trading is blocked."
            else -> ""
        }
        val displayBalance = balance.takeUnless { suppressFinancialDisplay }
        val displayEquity = equity.takeUnless { suppressFinancialDisplay }
        val displayMargin = margin.takeUnless { suppressFinancialDisplay }
        val displayFreeMargin = freeMargin.takeUnless { suppressFinancialDisplay }
        val displayMarginLevel = account?.takeUnless { suppressFinancialDisplay }?.let { finite(it, "margin_level") }
        val displayLeverage = account?.takeUnless { suppressFinancialDisplay }?.let { finiteInt(it, "leverage") }
        fun array(key: String): List<JSONObject>? {
            val a = obj.optJSONArray(key) ?: return null
            val out = mutableListOf<JSONObject>()
            for (i in 0 until a.length()) {
                val item = a.opt(i)
                if (item !is JSONObject) return null
                out += item
            }
            return out
        }
        val brokerQuotes = parseVerifiedBrokerQuotes(
            obj.optJSONArray("broker_quotes"),
            System.currentTimeMillis(),
            obj.optLong("broker_quote_stale_ms", 15_000L).coerceIn(1L, 15_000L)
        )
        val brokerCandles = parseVerifiedBrokerCandles(obj.optJSONArray("broker_candles"), System.currentTimeMillis())
        val chartSelection = parseVerifiedBrokerChartSelection(obj.optString("active_chart_symbol"), obj.optString("active_chart_timeframe"))
        val access = managed?.optString("access_type", "").orEmpty().uppercase()
        val mode = managed?.optString("account_mode", "").orEmpty().uppercase()
        val hostProfile = when (obj.optString("BRIDGE_HOST_PROFILE", obj.optString("host_profile")).uppercase()) {
            "PERSISTENT" -> HostProfile.PERSISTENT
            "EPHEMERAL" -> HostProfile.EPHEMERAL
            else -> HostProfile.EPHEMERAL
        }
        return Snapshot(
            hostProfile, managedState, workerStatus, access, mode,
            online && freshness && terminalConnected && verified && brokerIdentityVerified &&
                localIdentityMatches && actualMode == accountMode,
            online, freshness,
            when {
                !online -> "OFFLINE"
                !freshness -> "STALE"
                !terminalConnected -> "DISCONNECTED"
                else -> obj.optString("ea_state", "OFFLINE").uppercase()
            },
            listOf(actualLogin, actualServer).filter { it.isNotBlank() }.joinToString(" @ "), actualLogin, actualServer,
            actualMode, managed?.optBoolean("live_authorized", false) == true &&
                online && freshness && terminalConnected && verified && brokerIdentityVerified &&
                localIdentityMatches && financialSnapshotValid,
            obj.optBoolean("trade_allowed", false) && online && freshness && terminalConnected &&
                verified && brokerIdentityVerified && localIdentityMatches && financialSnapshotValid,
            terminalConnected, verified, brokerIdentityVerified,
            account?.optString("currency").orEmpty().takeUnless { suppressFinancialDisplay }.orEmpty(),
            displayBalance, displayEquity, displayMargin, displayFreeMargin, displayMarginLevel, displayLeverage,
            array("open_positions"), array("active_orders"), array("closed_deals"),
            obj.has("open_positions") && !obj.isNull("open_positions") && obj.has("active_orders") && !obj.isNull("active_orders") && obj.has("closed_deals") && !obj.isNull("closed_deals") && array("open_positions") != null && array("active_orders") != null && array("closed_deals") != null,
            obj.optJSONObject("last_signal"), obj.optJSONObject("news_verdict"), obj, brokerQuotes, brokerCandles,
            actualCompany, connectionWarning, connectionErrorCode, profitToday,
            activeChartSymbol = chartSelection.symbol,
            activeChartTimeframe = chartSelection.timeframe.ifBlank { "M15" },
            scanOnly = obj.optJSONObject("configuration")?.optBoolean("scan_only", false) == true,
            identityConnected = online && freshness && terminalConnected && verified &&
                brokerIdentityVerified && localIdentityMatches && actualMode == accountMode,
            catalogueSeedReason = lastCatalogueSeedReason
        )
    }

    /** Small authenticated status surface used by the Lightning pairing gate. */
    suspend fun mt5Status(): JSONObject = request("GET", "/mt5/status")

    /** Owner-only preflight; no stop is queued until GitHub confirms the Codespaces action. */
    suspend fun prepareHostStop(): JSONObject {
        val identity = managementIdentityAssertionProvider?.invoke()
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Sign in to the DestinedFX management account before stopping the host.")
        return request(
            "POST",
            "/v1/app/host/shutdown-safe",
            JSONObject(),
            managementIdentityAssertion = identity
        )
    }

    /** Revokes a GitHub App user token through the owner-configured Bridge secret proxy. */
    suspend fun revokeCodespacesGitHubAuthorization(accessToken: String): JSONObject {
        require(accessToken.startsWith("ghu_") && accessToken.length <= 4096) {
            "A GitHub App user access token is required for revocation."
        }
        val identity = managementIdentityAssertionProvider?.invoke()
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Sign in to the DestinedFX management account before revoking GitHub access.")
        return request(
            "POST",
            "/v1/app/github/revoke",
            JSONObject().put("access_token", accessToken),
            managementIdentityAssertion = identity
        )
    }

    suspend fun cancelHostStop(): JSONObject {
        val identity = managementIdentityAssertionProvider?.invoke()
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Sign in to the DestinedFX management account before cancelling host shutdown.")
        return request(
            "POST",
            "/v1/app/host/cancel-stop",
            JSONObject(),
            managementIdentityAssertion = identity
        )
    }

    suspend fun hostStatus(): JSONObject = request("GET", "/v1/app/host/status")

    /** Real worker, job, attestation and heartbeat state. No secret is returned. */
    suspend fun workerStatus(): JSONObject = request("GET", "/v1/app/worker/status")

    /** Real delivery log for this pairing. Never a simulated history. */
    suspend fun notificationHistory(limit: Int = 50): JSONObject =
        request("GET", "/v1/app/notifications/history?limit=${limit.coerceIn(1, 200)}")

    /** Sends one real test notification and returns the provider status. */
    suspend fun sendTestNotification(): JSONObject =
        request("POST", "/v1/app/notifications/test", JSONObject())

    /** Search exact MT5 server names for any broker, from the host catalogue. */
    suspend fun searchMt5Servers(broker: String, mode: String = "", query: String = ""): JSONObject {
        val cleanBroker = broker.trim()
        require(cleanBroker.length in 2..64) { "Type a broker name to search servers." }
        val cleanMode = mode.trim().uppercase(Locale.ROOT).ifBlank { "DEMO" }
        return request("GET", mt5ServerCatalogRequestPath(cleanBroker, cleanMode, query))
    }

    /** All saved MT5 accounts for this phone. Passwords are never returned. */
    suspend fun savedAccounts(): JSONObject = request("GET", "/v1/app/accounts")

    /** Save one more MT5 account. The password is sent once and kept encrypted. */
    suspend fun addSavedAccount(
        login: String,
        server: String,
        password: String,
        brokerBrand: String,
        accountMode: String,
        nickname: String = "",
    ): JSONObject = request(
        "POST", "/v1/app/accounts",
        JSONObject().put("login", login).put("server", server).put("password", password)
            .put("broker_brand", brokerBrand).put("account_mode", accountMode)
            .put("nickname", nickname)
    )

    /** Edit a saved account. Leave password blank to keep the saved one. */
    suspend fun editSavedAccount(
        accountId: String,
        brokerBrand: String? = null,
        accountMode: String? = null,
        nickname: String? = null,
        password: String? = null,
    ): JSONObject {
        val body = JSONObject()
        brokerBrand?.let { body.put("broker_brand", it) }
        accountMode?.let { body.put("account_mode", it) }
        nickname?.let { body.put("nickname", it) }
        password?.takeIf { it.isNotEmpty() }?.let { body.put("password", it) }
        return request("PATCH", "/v1/app/accounts/$accountId", body)
    }

    suspend fun deleteSavedAccount(accountId: String): JSONObject =
        request("DELETE", "/v1/app/accounts/$accountId")

    /** 1-tap switch: MT5 restarts with this saved account. No password typing. */
    suspend fun switchSavedAccount(accountId: String): JSONObject =
        request("POST", "/v1/app/accounts/$accountId/switch")

    /** Real MT5 log proof for one saved account, after a switch. No password. */
    suspend fun mt5LoginProof(accountId: String): JSONObject =
        request(
            "GET",
            "/v1/app/mt5/login-proof?account_id=" + java.net.URLEncoder.encode(accountId, "UTF-8")
        )

    /** Stored broker servers for this broker and mode. */
    suspend fun servers(brokerBrand: String, accountMode: String, query: String = ""): JSONObject {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        return request(
            "GET",
            "/v1/app/servers?broker_brand=$brokerBrand&account_mode=$accountMode&q=$encoded"
        )
    }

    suspend fun createServer(
        brokerBrand: String,
        server: String,
        company: String,
        accountMode: String,
    ): JSONObject = request(
        "POST", "/v1/app/servers",
        JSONObject().put("broker_brand", brokerBrand).put("server", server)
            .put("company", company).put("account_mode", accountMode)
    )

    suspend fun updateServer(
        serverId: String,
        server: String,
        company: String,
        accountMode: String,
        enabled: Boolean,
    ): JSONObject = request(
        "PATCH", "/v1/app/servers/$serverId",
        JSONObject().put("server", server).put("company", company)
            .put("account_mode", accountMode).put("enabled", enabled)
    )

    suspend fun deleteServer(serverId: String): JSONObject =
        request("DELETE", "/v1/app/servers/$serverId")

    suspend fun syncServers(brokerBrand: String, accountMode: String): JSONObject = request(
        "POST", "/v1/app/servers/sync",
        JSONObject().put("broker_brand", brokerBrand).put("account_mode", accountMode)
    )

    suspend fun serverEvents(limit: Int = 50): JSONObject =
        request("GET", "/v1/app/servers/events?limit=${limit.coerceIn(1, 200)}")

    /**
     * Marks authenticated, explicit phone activity for the Codespaces idle supervisor.
     * Passive state/health polling must never call this endpoint.
     */
    suspend fun touchHostActivity() {
        if (!hasPairing()) return
        // request() attaches this profile's app bearer token by default.
        request("POST", "/v1/app/host/activity", JSONObject())
    }

    /**
     * Ask the Lightning host to boot MT5, auto-login the saved account and
     * attach the EA. No order is submitted; START is a separate command.
     */
    suspend fun startManagedMt5Host(brokerBrand: String, accountMode: String): JSONObject =
        request("POST", "/v1/app/host/mt5/start",
            JSONObject().put("broker", brokerBrand).put("mode", accountMode))

    data class TradePage(val cursor: Int, val watermark: Double, val trades: List<JSONObject>)

    suspend fun tradeHistory(cursor: Int = 0, updatedAfter: Double = 0.0): TradePage {
        val body = request("GET", "/v1/app/trades?cursor=$cursor&updated_after=$updatedAfter&limit=200")
        val rows = body.optJSONArray("trades") ?: return TradePage(body.optInt("cursor", cursor), body.optDouble("watermark", updatedAfter), emptyList())
        val out = mutableListOf<JSONObject>()
        for (i in 0 until rows.length()) rows.optJSONObject(i)?.let(out::add)
        return TradePage(body.optInt("cursor", cursor), body.optDouble("watermark", updatedAfter), out)
    }

    /** Creates one profile-scoped idempotency key; UNKNOWN is retained for reconciliation, never retried here. */
    suspend fun command(requestId: String, action: String, config: JSONObject = JSONObject()): CommandResult {
        require(action in setOf("START", "STOP", "PAUSE", "RESUME", "EMERGENCY_STOP", "SET_ANALYZER_CHART") + COMMAND_TRADE_ACTIONS)
        touchHostActivity()
        require(runCatching { UUID.fromString(requestId) }.isSuccess) { "request_id must be a UUID" }
        // Signed-in dashboard session is the authorization: START/STOP/trade
        // must never demand signing in again. LIVE keeps its explicit
        // real-trade confirmation gate below.
        if (action == "EMERGENCY_STOP") {
            val policy = modeArmingPolicy
                ?: return CommandResult(requestId, false, "MODE_POLICY_NOT_CONFIGURED: cannot confirm local disarming", rejected = true)
            policy.emergencyStop()
        }
        if (action in COMMAND_TRADE_ACTIONS) {
            val fresh = try { state() } catch (e: Exception) {
                return CommandResult(requestId, false, safeMessage(e), rejected = (e as? BridgeHttpException)?.status?.let { it in 400..499 } == true)
            }
            val reason = tradeActionFailure(fresh, action, config)
            if (reason != null) return CommandResult(requestId, false, reason, rejected = true)
        } else if (action == "SET_ANALYZER_CHART") {
            val symbol = config.optString("symbol").trim()
            val timeframe = config.optString("timeframe").trim().uppercase(Locale.ROOT)
            if (symbol.isBlank() || symbol.length > 64 || timeframe !in setOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1")) {
                return CommandResult(requestId, false, "Analyzer symbol or timeframe is invalid.", rejected = true)
            }
            val fresh = try { state() } catch (e: Exception) {
                return CommandResult(requestId, false, safeMessage(e), rejected = (e as? BridgeHttpException)?.status?.let { it in 400..499 } == true)
            }
            if (!fresh.connected || !fresh.terminalConnected || !fresh.terminalOnline || !fresh.heartbeatFresh || !fresh.brokerIdentityVerified) {
                return CommandResult(requestId, false, "MT5 market feed is not connected or its heartbeat is stale.", rejected = true)
            }
            if (fresh.brokerQuotes.orEmpty().none { it.symbol.equals(symbol, ignoreCase = true) }) {
                return CommandResult(requestId, false, "That instrument has no fresh quote from the connected MT5 Market Watch.", rejected = true)
            }
        } else if (action in setOf("START", "RESUME", "PAUSE")) {
            val fresh = try { state() } catch (e: Exception) {
                return CommandResult(requestId, false, safeMessage(e), rejected = (e as? BridgeHttpException)?.status?.let { it in 400..499 } == true)
            }
            val startOrResume = action == "START" || action == "RESUME"
            val scanOnly = config.optBoolean("scan_only", false)
            var reason = gateFailure(
                fresh,
                requireLiveAuthorization = action != "PAUSE" && !(accountMode == "LIVE" && startOrResume),
                scanOnly = scanOnly && startOrResume
            )
            if (reason != null) return CommandResult(requestId, false, reason, rejected = true)
            if (startOrResume) {
                if (accountMode == "LIVE" && !fresh.liveAuthorized && !scanOnly) {
                    return CommandResult(
                        requestId,
                        false,
                        "LIVE_CONFIRMATION_REQUIRED: press CONFIRM REAL TRADE for this authenticated REAL MT5 account before starting Auto Trade",
                        rejected = true
                    )
                }
                // Reuse the fresh snapshot above: a second state() round
                // trip only added latency before the POST. Both gates
                // still run, now against the same fresh evidence.
                reason = gateFailure(fresh, requireLiveAuthorization = !scanOnly, scanOnly = scanOnly)
                if (reason != null) return CommandResult(requestId, false, reason, rejected = true)
                val identity = modeIdentity(fresh)
                if (!identity.isValid() || identity.mode.name != accountMode || identity.broker != brokerBrand ||
                    identity.accountId != secrets.getManagedMT5AccountLogin(profile) ||
                    identity.server != secrets.getManagedMT5AccountServer(profile)) {
                    return CommandResult(requestId, false, "MODE_ARMING_BLOCKED: selected MT5 mode/account identity does not match fresh terminal evidence", rejected = true)
                }
                val evidence = ModeReadOnlyVerification(
                    identity = identity,
                    checkedAtMs = System.currentTimeMillis(),
                    authenticatedSession = fresh.connected && fresh.terminalConnected,
                    freshAccountData = fresh.snapshotsValid,
                    freshQuote = false,
                    freshHeartbeat = fresh.heartbeatFresh,
                    accountIdentityMatched = fresh.accountVerified && fresh.brokerIdentityVerified &&
                        fresh.actualLogin == secrets.getManagedMT5AccountLogin(profile) &&
                        fresh.actualServer == secrets.getManagedMT5AccountServer(profile) &&
                        fresh.actualAccountMode == accountMode
                )
                if (accountMode == "DEMO" && !scanOnly) {
                    val policy = modeArmingPolicy
                        ?: return CommandResult(requestId, false, "MODE_POLICY_NOT_CONFIGURED: trading start is blocked", rejected = true)
                    // Scan-only START is exempt above: it places no order
                    // (EA-enforced), so unproven DEMO brokers can scan/prove.
                    // Pressing START on a signed-in, fresh, identity-verified DEMO
                    // dashboard is the owner acceptance. Record it against this
                    // exact account/generation; it was previously never saved
                    // anywhere in the MT5 flow, so START always blocked itself.
                    var acceptance = secrets.getPathDemoAcceptance(identity)
                    if (acceptance == null && identity.isValid() &&
                        identity.credentialGeneration == secrets.getManagedMT5CredentialGeneration(profile) &&
                        evidence.authenticatedSession && evidence.freshAccountData &&
                        evidence.freshHeartbeat && evidence.accountIdentityMatched) {
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                            .digest((identity.fingerprint() + "\u0000DEMO_START_ACCEPTANCE").toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it) }
                        if (secrets.savePathDemoAcceptance(identity, digest)) {
                            acceptance = secrets.getPathDemoAcceptance(identity)
                        }
                    }
                    val decision = policy.demoDecision(identity, evidence, acceptance,
                        secrets.getManagedMT5CredentialGeneration(profile))
                    if (!decision.allowed) {
                        return CommandResult(requestId, false, "MODE_ARMING_BLOCKED: " + decision.reason, rejected = true)
                    }
                } else if (!fresh.liveAuthorized && !scanOnly) {
                    return CommandResult(requestId, false, "LIVE_CONFIRMATION_REQUIRED", rejected = true)
                }
            }
        }
        if (action == "START") {
            if (config.optString("strategy") !in StrategyRegistry.managedStrategyIds) return CommandResult(requestId, false, "START requires a registered managed strategy.", rejected = true)
            val risk = config.optDouble("risk_percent", Double.NaN)
            if (!isValidRiskPercent(risk)) return CommandResult(requestId, false, "Risk must be finite and in (0, 0.5] percent.", rejected = true)
            val daily = config.optDouble("max_daily_loss_percent", 1.0)
            if (!isValidDailyLossPercent(daily)) return CommandResult(requestId, false, "Daily loss must be finite, positive, and no greater than 1 percent.", rejected = true)
        }
        return try {
            val reply = request("POST", "/v1/app/commands", commandPayload(requestId, action, config))
            val serverId = exactIdentifier(reply, "id").orEmpty()
            val status = reply.optString("status").uppercase()
            val accepted = serverId.isNotBlank() && status in setOf("QUEUED", "ACKNOWLEDGED")
            val serverTickets = if (action in TRADE_ACTIONS) exactIdentifierList(reply.optJSONObject("config")?.optJSONArray("tickets")) else emptyList()
            val requestedTickets = exactIdentifierList(config.optJSONArray("tickets"))
            val targetMismatch = action in TRADE_ACTIONS && (
                serverTickets.isNullOrEmpty() ||
                    (action != "CANCEL_EA_PENDING" &&
                        (requestedTickets == null || serverTickets.toSet() != requestedTickets.toSet()))
                )
            val detail = when {
                !accepted -> "No complete command acknowledgement; reconcile this request ID before recovery."
                targetMismatch -> "Command was accepted but its returned target list is missing or differs from the request. Keep UNKNOWN and reconcile the terminal per-ticket results; do not resend."
                else -> ""
            }
            CommandResult(requestId, accepted && !targetMismatch, detail,
                rejected = false, serverCommandId = serverId, status = status, targetTickets = serverTickets.orEmpty())
        } catch (e: Exception) {
            CommandResult(requestId, false, safeMessage(e), rejected = (e as? BridgeHttpException)?.status?.let { it in 400..499 } == true)
        }
    }

    /** Obtain the server's short-lived, one-use token only after a fresh account/profile check. */
    suspend fun requestCloseAllConfirmation(): CloseAllConfirmation {
        val fresh = state()
        val reason = gateFailure(fresh, requireLiveAuthorization = false)
        require(reason == null) { reason ?: "Close-all is blocked until the verified snapshot is ready." }
        require(fresh.snapshotsValid && fresh.positions?.isNotEmpty() == true && fresh.positions.all { exactIdentifier(it, "position_id") != null }) {
            "A fresh complete position snapshot with exact identifiers is required before close-all confirmation."
        }
        val ticketIds = positionIdList(fresh) ?: throw IllegalStateException("Fresh position identifiers are incomplete or ambiguous.")
        val reply = request("POST", "/v1/app/close-all-confirmation", JSONObject().put("confirm_close_all", true))
        val token = reply.optString("confirmation_token").ifBlank { reply.optString("token") }
        require(token.isNotBlank()) { "Bridge returned no close-all confirmation token." }
        return CloseAllConfirmation(token, reply.optString("expires_at"), ticketIds)
    }

    private fun positionRows(snapshot: Snapshot): List<JSONObject>? {
        val parsed = snapshot.positions
        if (!parsed.isNullOrEmpty()) return parsed
        val array = snapshot.raw.optJSONArray("open_positions") ?: snapshot.raw.optJSONArray("positions")
            ?: return parsed
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun tradeActionFailure(snapshot: Snapshot, action: String, config: JSONObject): String? {
        val profileFailure = gateFailure(snapshot, requireLiveAuthorization = action in (OPENING_ACTIONS + POSITION_MANAGEMENT_ACTIONS) && accountMode == "LIVE")
        if (profileFailure != null) return profileFailure
        if (!snapshot.snapshotsValid || snapshot.positions == null || snapshot.activeOrders == null) return "Fresh, complete position and pending-order snapshots are required."
        val login = config.optString("account_login")
        val server = config.optString("account_server")
        val mode = config.optString("account_mode").uppercase()
        if (login != snapshot.actualLogin || server != snapshot.actualServer || mode != accountMode) return "Command account/environment does not match the verified selected profile."
        val tickets = config.optJSONArray("tickets")
        fun ticketsOrFailure(): List<String>? {
            tickets ?: return null
            val out = mutableListOf<String>()
            for (i in 0 until tickets.length()) {
                val raw = tickets.opt(i)
                if (raw !is String) return null
                val ticket = canonicalTicket(raw) ?: return null
                out += ticket
            }
            return out.takeIf { it.isNotEmpty() && it.distinct().size == it.size }
        }
        return when (action) {
            "TIGHTEN_POSITION_SL" -> {
                val ticket = config.optString("ticket")
                val newStop = config.optDouble("new_stop_loss", Double.NaN)
                val expectedStop = config.optDouble("expected_stop_loss", Double.NaN)
                val position = positionRows(snapshot)?.singleOrNull { exactIdentifier(it, "ticket") == ticket }
                    ?: return "The exact MT5 position ticket is no longer present."
                val symbol = position.optString("symbol")
                val direction = position.optString("direction").uppercase()
                val currentStop = position.optDouble("stop_loss", Double.NaN)
                val quote = snapshot.brokerQuotes?.singleOrNull { it.symbol == symbol }
                    ?: return "A fresh quote for the selected position symbol is unavailable."
                val tolerance = Math.pow(10.0, -quote.digits.toDouble()) * 0.51
                if (!newStop.isFinite() || newStop <= 0.0 || !expectedStop.isFinite() ||
                    !currentStop.isFinite() || kotlin.math.abs(currentStop - expectedStop) > tolerance) {
                    return "The selected position SL changed or the new SL is invalid; refresh the position."
                }
                if (quote.ageMs !in 0..15_000L || quote.timestampMs <= 0L) return "A fresh broker quote is required before editing a stop."
                val tighter = when (direction) {
                    "BUY" -> (expectedStop <= 0.0 || newStop > expectedStop + tolerance) && newStop < quote.bid
                    "SELL" -> (expectedStop <= 0.0 || newStop < expectedStop - tolerance) && newStop > quote.ask
                    else -> false
                }
                if (!tighter) return "Only a strictly tighter stop-loss is allowed; widening/removing stops is blocked."
                null
            }
            "PLACE_MARKET_ORDER" -> {
                val symbol = config.optString("symbol")
                val side = config.optString("side").uppercase()
                val risk = config.optDouble("risk_percent", Double.NaN)
                val sl = config.optDouble("stop_loss", Double.NaN)
                val tp = config.optDouble("take_profit", Double.NaN)
                val quote = snapshot.brokerQuotes?.singleOrNull { it.symbol == symbol }
                    ?: return "The exact selected symbol has no fresh quote from this MT5 terminal."
                val configured = snapshot.raw.optJSONObject("configuration")?.optJSONArray("symbols")
                val newsSymbol = configured?.takeIf { it.length() > 0 }?.optString(0).orEmpty()
                if (symbol.isBlank() || symbol != newsSymbol) return "This EA heartbeat has a fresh news verdict only for its first configured symbol."
                if (quote.ageMs !in 0..15_000L || quote.timestampMs <= 0L) return "A fresh MT5 broker quote is required."
                if (side !in setOf("BUY", "SELL") || !risk.isFinite() || risk <= 0.0 || risk > 0.5 ||
                    !sl.isFinite() || !tp.isFinite() || sl <= 0.0 || tp <= 0.0) return "Order side, risk or protective prices are invalid."
                val cap = snapshot.raw.optJSONObject("risk_controls")?.optDouble("risk_percent", Double.NaN) ?: Double.NaN
                if (!cap.isFinite() || risk > cap + 1e-9) return "Requested risk exceeds the current EA-configured per-trade risk cap."
                val controls = snapshot.raw.optJSONObject("risk_controls")
                    ?: return "Fresh EA daily-risk telemetry is unavailable."
                if (!controls.optBoolean("authorized", false) || !controls.optBoolean("daily_loss_clear", false) ||
                    !controls.optBoolean("risk_caps_clear", false)) return "Fresh EA daily-risk telemetry is not clear."
                val maxPositions = controls.optInt("max_concurrent_positions", 0)
                if (snapshot.positions.orEmpty().size >= maxPositions) return "The configured maximum concurrent-position limit is reached."
                val news = snapshot.newsVerdict
                if (news?.optString("status") != "CLEAR") return "Fresh CLEAR economic-calendar evidence is required."
                val priceOk = if (side == "BUY") sl < quote.ask && quote.ask < tp else tp < quote.bid && quote.bid < sl
                if (!priceOk) return "Stop-loss and take-profit must be on the correct sides of the current broker quote."
                null
            }
            "CANCEL_PENDING_SELECTED" -> {
                val selected = ticketsOrFailure()
                when {
                    selected == null || selected.size != 1 -> "Exactly one canonical pending-order ticket is required."
                    snapshot.activeOrders.none { exactIdentifier(it, "ticket") == selected.single() } -> "Selected pending order is not present in the fresh broker snapshot."
                    else -> null
                }
            }
            "CANCEL_EA_PENDING" -> if (managedOrderTicketList(snapshot).isNullOrEmpty())
                "No complete fresh EA pending-order snapshot is available." else null
            "CLOSE_POSITION_SELECTED" -> {
                val selected = ticketsOrFailure()
                when {
                    selected == null || selected.size != 1 -> "Exactly one canonical position identifier is required."
                    snapshot.positions.none { exactIdentifier(it, "position_id") == selected.single() } -> "Selected position identifier is not present in the fresh broker snapshot."
                    else -> null
                }
            }
            "CLOSE_ALL" -> {
                val selected = ticketsOrFailure()
                val current = snapshot.positions.mapNotNull { exactIdentifier(it, "position_id") }
                when {
                    selected == null || selected.isEmpty() -> "Close-all requires exact position identifiers from a fresh snapshot."
                    selected.toSet() != current.toSet() || current.size != snapshot.positions.size -> "Close-all position list no longer matches the fresh broker snapshot."
                    config.optString("confirmation").isBlank() -> "A fresh one-use close-all confirmation token is required."
                    else -> null
                }
            }
            else -> "Unsupported trade action."
        }
    }

    private fun modeIdentity(snapshot: Snapshot): ModeAccountIdentity {
        val path = when (brokerBrand) {
            "FBS" -> ModePath.FBS_MT5
            "EXNESS" -> ModePath.EXNESS_MT5
            "HFM" -> ModePath.HFM_MT5
            "DERIV" -> ModePath.DERIV_MT5
            "XS" -> ModePath.XS_MT5
            else -> throw IllegalStateException("Unsupported MT5 broker brand")
        }
        return ModeAccountIdentity(
            path = path, broker = brokerBrand, accountId = snapshot.actualLogin, server = snapshot.actualServer,
            mode = if (accountMode == "DEMO") AccountMode.DEMO else AccountMode.LIVE,
            credentialGeneration = secrets.getManagedMT5CredentialGeneration(profile)
        )
    }

    /** Returns the pairing identity reported by the Bridge for this exact broker/mode slot. */
    suspend fun pairingId(): String {
        val id = state().raw.optString("pairing_id")
        require(id.isNotBlank()) { "Bridge did not return this profile's pairing identity." }
        return id
    }

    /** Records validated, broker-specific DEMO PASS evidence at the Bridge for this exact DEMO pairing. */
    suspend fun acceptDemo(evidenceDigest: String, evidenceDocument: String): DemoAcceptance {
        require(accountMode == "DEMO") { "DEMO acceptance can only be recorded by the DEMO profile." }
        require(sensitiveActionAuthorized()) { "REAUTHENTICATION_REQUIRED: authenticate before accepting this DEMO profile." }
        require(evidenceDocument.isNotBlank() && evidenceDocument.toByteArray(Charsets.UTF_8).size in 1..65536) {
            "The original DEMO PASS document is required and must be at most 64 KiB."
        }
        val documentDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(evidenceDocument.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        require(evidenceDigest.equals(documentDigest, ignoreCase = true)) {
            "The DEMO PASS document changed after its original file digest was calculated."
        }
        val fresh = state()
        require(fresh.managedState == "READY" && fresh.workerStatus == "READY" &&
            fresh.accountVerified && fresh.brokerIdentityVerified && fresh.heartbeatFresh &&
            fresh.actualAccountMode == "DEMO" && fresh.accessType == "MASTER"
        ) { "DEMO_ACCEPTANCE_BLOCKED: a fresh identity-matched MASTER DEMO terminal is required." }
        val managementIdentity = managementIdentityAssertionProvider?.invoke().orEmpty()
        require(managementIdentity.length >= 100) {
            "MANAGEMENT_SIGN_IN_REQUIRED: sign in again before accepting this DEMO profile."
        }
        val result = request("POST", "/v1/app/demo-acceptance", JSONObject()
            .put("confirm_demo", true)
            .put("evidence_document", evidenceDocument),
            managementIdentityAssertion = managementIdentity)
        val accepted = requireNotNull(demoAcceptance()) {
            "Bridge DEMO acceptance could not be read back after it was recorded."
        }
        require(accepted.acceptanceId == result.optString("acceptance_id") &&
            accepted.identity.accountId == fresh.actualLogin &&
            accepted.identity.server == fresh.actualServer &&
            accepted.identity.credentialGeneration == secrets.getManagedMT5CredentialGeneration(profile) &&
            accepted.evidenceDigest.equals(evidenceDigest, ignoreCase = true)
        ) { "Bridge DEMO acceptance did not match the exact current account, credential generation and PASS digest." }
        return accepted
    }

    /** Reads and validates the current server-side acceptance for this exact DEMO pairing. */
    suspend fun demoAcceptance(): DemoAcceptance? {
        require(accountMode == "DEMO") { "DEMO acceptance can only be read from a DEMO profile." }
        val result = request("GET", "/v1/app/demo-acceptance")
        if (!result.optBoolean("accepted", false)) return null
        val pairingId = result.optString("pairing_id")
        val acceptanceId = result.optString("id")
        val brand = result.optString("broker_brand").uppercase()
        val login = result.optString("login")
        val server = result.optString("server")
        val mode = result.optString("account_mode").uppercase()
        val generation = result.optString("credential_generation")
        val digest = result.optString("pass_evidence_digest").lowercase()
        val acceptedAt = parseServerTimeMillis(result.optString("accepted_at"))
        val expiresAt = parseServerTimeMillis(result.optString("expires_at"))
        val path = modePath(brand) ?: return null
        val identity = ModeAccountIdentity(
            path, brand, login, server, AccountMode.DEMO, generation
        )
        if (pairingId.isBlank() || acceptanceId.isBlank() || mode != "DEMO" ||
            !identity.isValid() || acceptedAt <= 0L || expiresAt <= System.currentTimeMillis() ||
            !digest.matches(Regex("[0-9a-f]{64}")) ||
            brand != brokerBrand || generation != secrets.getManagedMT5CredentialGeneration(profile) ||
            login != secrets.getManagedMT5AccountLogin(profile) ||
            server != secrets.getManagedMT5AccountServer(profile)
        ) return null
        return DemoAcceptance(acceptanceId, pairingId, identity, acceptedAt, expiresAt, digest)
    }

    /**
     * Links this LIVE pairing to a different DEMO pairing. The Bridge independently checks
     * signed tenant ownership, broker, both account identities and DEMO worker/credential generations.
     */
    suspend fun associateDemoProfile(
        demoPairingId: String,
        acceptance: DemoAcceptance
    ): com.example.data.broker.VerifiedDemoProfileAssociation {
        require(accountMode == "LIVE") { "DEMO association must be initiated from the LIVE profile." }
        require(sensitiveActionAuthorized()) { "REAUTHENTICATION_REQUIRED: authenticate before linking account profiles." }
        require(demoPairingId.isNotBlank() && acceptance.pairingId == demoPairingId &&
            acceptance.identity.mode == AccountMode.DEMO &&
            acceptance.identity.broker.equals(brokerBrand, ignoreCase = true) &&
            acceptance.expiresAtMs > System.currentTimeMillis()
        ) { "DEMO_PROFILE_ASSOCIATION_INVALID: the DEMO acceptance does not match the selected broker profile." }
        val fresh = state()
        require(fresh.managedState == "READY" && fresh.workerStatus == "READY" &&
            fresh.accountVerified && fresh.brokerIdentityVerified && fresh.heartbeatFresh &&
            fresh.actualAccountMode == "LIVE" && fresh.accessType == "MASTER"
        ) { "LIVE_PROFILE_NOT_READY: fresh identity-matched MASTER LIVE terminal evidence is required." }
        val livePairingId = fresh.raw.optString("pairing_id")
        require(livePairingId.isNotBlank() && livePairingId != demoPairingId) {
            "DEMO and LIVE must be independently paired profiles."
        }
        val managementIdentity = managementIdentityAssertionProvider?.invoke().orEmpty()
        require(managementIdentity.length >= 100) {
            "MANAGEMENT_SIGN_IN_REQUIRED: sign in again before linking DEMO and LIVE profiles."
        }
        val result = request("POST", "/v1/app/live-profile-association", JSONObject()
            .put("demo_pairing_id", demoPairingId)
            .put("demo_acceptance_id", acceptance.acceptanceId)
            .put("confirm_association", true),
            managementIdentityAssertion = managementIdentity)
        val associatedAt = parseServerTimeMillis(result.optString("associated_at"))
        val expiresAt = parseServerTimeMillis(result.optString("expires_at"))
        val proof = com.example.data.broker.VerifiedDemoProfileAssociation(
            demoIdentity = acceptance.identity,
            liveIdentity = modeIdentity(fresh),
            demoPairingId = result.optString("demo_pairing_id"),
            livePairingId = result.optString("live_pairing_id"),
            associatedAtMs = associatedAt,
            expiresAtMs = expiresAt,
            evidenceDigest = result.optString("evidence_digest").lowercase()
        )
        val localAcceptance = com.example.data.broker.ModeDemoAcceptance(
            acceptance.identity, acceptance.acceptedAtMs, acceptance.evidenceDigest
        )
        require(result.optBoolean("associated", false) &&
            proof.demoPairingId == demoPairingId && proof.livePairingId == livePairingId &&
            result.optString("demo_acceptance_id") == acceptance.acceptanceId &&
            result.optString("broker_brand").equals(brokerBrand, ignoreCase = true) &&
            result.optString("demo_login") == acceptance.identity.accountId &&
            result.optString("demo_server") == acceptance.identity.server &&
            result.optString("demo_credential_generation") == acceptance.identity.credentialGeneration &&
            result.optString("live_login") == fresh.actualLogin &&
            result.optString("live_server") == fresh.actualServer &&
            result.optString("live_credential_generation") == secrets.getManagedMT5CredentialGeneration(profile) &&
            proof.matches(localAcceptance, modeIdentity(fresh), System.currentTimeMillis())
        ) { "Bridge rejected or returned an inconsistent DEMO-to-LIVE profile association." }
        return proof
    }

    /**
     * Readable server labels only. Genuine MT5 server catalogues are
     * obfuscated, so this normally returns empty even when a catalogue
     * is installed; the exact server is typed from the broker account
     * and sign-in proves it. Never invent labels here.
     */
    suspend fun searchServerCatalog(mode: String, query: String): List<String> {
        val requestedMode = mode.trim().uppercase(Locale.ROOT)
        val cleanQuery = query.trim()
        require(requestedMode == accountMode && requestedMode in setOf("DEMO", "LIVE")) {
            "Server search mode must match the selected broker profile."
        }
        val normalizedQuery = Mt5ServerCatalogCache.normalize(cleanQuery)
        if (normalizedQuery.length < 2 || cleanQuery.length > 96) return emptyList()
        val prefix = normalizedQuery.take(2)
        val cacheKey = "${baseUrl()}|${requestedMode}|${prefix}"
        val cachedRows = Mt5ServerCatalogCache.getOrLoad(cacheKey) {
            val catalogPath = mt5ServerCatalogRequestPath(prefix, requestedMode, prefix)
            val result = request("GET", catalogPath, includeAppAuthorization = false)
            val rows = result.optJSONArray("servers") ?: return@getOrLoad emptyList()
            val found = LinkedHashMap<String, String>()
            for (index in 0 until rows.length()) {
                val label = rows.optString(index).trim()
                if (!label.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{2,95}"))) continue
                val normalized = Mt5ServerCatalogCache.normalize(label)
                val demoLabel = listOf("DEMO", "TRIAL", "CONTEST", "PRACTICE").any { it in normalized }
                val liveLabel = "REAL" in normalized || "LIVE" in normalized
                val modeMatches = if (requestedMode == "DEMO") demoLabel && !liveLabel else liveLabel && !demoLabel
                if (modeMatches) found.putIfAbsent(label.uppercase(Locale.ROOT), label)
            }
            found.values.sortedBy { it.uppercase(Locale.ROOT) }
        }
        return cachedRows.filter { Mt5ServerCatalogCache.normalize(it).contains(normalizedQuery) }
    }

    private fun modePath(brand: String): ModePath? = when (brand.uppercase()) {
        "FBS" -> ModePath.FBS_MT5
        "EXNESS" -> ModePath.EXNESS_MT5
        "HFM" -> ModePath.HFM_MT5
        "DERIV" -> ModePath.DERIV_MT5
        else -> null
    }

    private fun parseServerTimeMillis(value: String): Long {
        val match = Regex("""^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$""")
            .matchEntire(value.trim()) ?: return 0L
        val fraction = match.groupValues[2]
        val millis = if (fraction.isBlank()) "" else "." + fraction.padEnd(3, '0').take(3)
        val normalized = match.groupValues[1] + millis + match.groupValues[3]
        val pattern = if (millis.isEmpty()) "yyyy-MM-dd'T'HH:mm:ssXXX" else "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
        return runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(normalized)?.time ?: 0L
        }.getOrDefault(0L)
    }

    suspend fun liveChallenge(): LiveChallenge {
        require(accountMode == "LIVE") { "LIVE authorization is available only for the LIVE profile." }
        val fresh = state()
        val reason = gateFailure(fresh, requireLiveAuthorization = false)
        require(reason == null) { reason ?: "LIVE profile is not ready." }
        val result = request("POST", "/v1/app/live-challenge")
        val pairingId = result.optString("pairing_id")
        val challengeId = result.optString("challenge_id")
        val phrase = result.optString("typed_confirmation")
        val expiresAt = result.optString("expires_at")
        require(pairingId.isNotBlank() && challengeId.isNotBlank() && phrase.isNotBlank() && expiresAt.isNotBlank()) {
            "Bridge returned an incomplete LIVE challenge."
        }
        return LiveChallenge(pairingId, challengeId, phrase, expiresAt)
    }

    suspend fun authorizeLiveSession(
        challengeId: String,
        typedConfirmation: String,
        stepUpAssertion: String = ""
    ): String {
        require(accountMode == "LIVE") { "LIVE authorization is available only for the LIVE profile." }
        require(challengeId.isNotBlank() && typedConfirmation == "CONFIRM REAL TRADE") {
            "Confirm REAL trade on the authenticated LIVE MT5 account."
        }
        val result = request("POST", "/v1/app/live-authorization", JSONObject()
            .put("challenge_id", challengeId)
            .put("typed_confirmation", typedConfirmation))
        return result.optString("expires_at").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Bridge returned no LIVE lease expiry.")
    }

    suspend fun clearLiveAuthorization(force: Boolean = false) {
        // force: the ACTIVE terminal account is LIVE even though the
        // selected slot is DEMO (switching away from Live) -- disarm it
        // before sign-out so no Live session survives the switch.
        if ((force || accountMode == "LIVE") && hasPairing()) {
            request("DELETE", "/v1/app/live-authorization")
        }
    }

    suspend fun isRevocationPending(): Boolean =
        request("GET", "/v1/app/pairing/revocation-status").optString("status", "NOT_REQUESTED") != "NOT_REQUESTED"

    /**
     * The host pairing token is one shared token copied under whichever
     * profile signed in; revoking must clear every copy or other slots
     * stay "paired" to a revoked pairing and restore keeps trying it.
     */
    private fun clearAllProfilePairingCopies() {
        for (brand in listOf("DERIV", "FBS", "EXNESS", "HFM", "XS")) {
            for (mode in listOf("DEMO", "LIVE")) {
                val slot = "${brand}_$mode"
                secrets.clearMT5BridgeAccountAppToken(slot)
                secrets.clearMT5BridgeAccountPendingCommand(slot)
                secrets.clearMT5BridgeAccountSafetyStop(slot)
            }
        }
    }

    suspend fun revoke() {
        var status = request("GET", "/v1/app/pairing/revocation-status")
            .optString("status", "NOT_REQUESTED")
        if (status == "REVOKED") {
            clearAllProfilePairingCopies()
            return
        }
        if (status !in setOf("QUEUED", "LEASED", "PROVISIONING", "AUTHENTICATING")) {
            val queued = request("DELETE", "/v1/app/pairing")
            require(queued.optString("job_id").isNotBlank() && queued.optBoolean("deprovision_queued")) {
                "Bridge did not confirm that MT5 terminal shutdown was queued."
            }
        }
        repeat(180) {
            val current = request("GET", "/v1/app/pairing/revocation-status")
            status = current.optString("status", "UNKNOWN")
            when (status) {
                "REVOKED" -> {
                    require(current.optBoolean("terminal_stopped", false)) {
                        "Worker reported revocation without confirming MT5 terminal shutdown."
                    }
                    clearAllProfilePairingCopies()
                    return
                }
                "FAILED" -> throw IllegalStateException(
                    "MT5 terminal logout could not be verified. Keep the old profile selected; do not sign in to another account."
                )
            }
            delay(1_000L)
        }
        throw IllegalStateException(
            "MT5 terminal shutdown is still awaiting worker confirmation. The old profile remains locked; another account cannot be selected yet."
        )
    }

    private fun gateFailure(snapshot: Snapshot, requireLiveAuthorization: Boolean, scanOnly: Boolean = false): String? {
        val expectedLogin = secrets.getManagedMT5AccountLogin(profile)
        val expectedServer = secrets.getManagedMT5AccountServer(profile)
        return when {
            accountMode !in setOf("DEMO", "LIVE") -> "Selected account mode is not DEMO or LIVE."
            snapshot.profileMode != accountMode -> "Selected $brokerBrand $accountMode profile does not match the server-managed account mode."
            snapshot.accessType != "MASTER" -> "INVESTOR access is read-only and cannot execute trading commands."
            !snapshot.accountVerified -> "Broker-reported account identity is not verified by the bridge."
            !snapshot.brokerIdentityVerified -> "BROKER IDENTITY UNCONFIRMED: terminal company/server do not match the selected broker."
            snapshot.actualAccountMode != accountMode -> "Connected terminal reports ${snapshot.actualAccountMode.ifBlank { "UNVERIFIED" }} mode, not $accountMode."
            expectedLogin.isBlank() || snapshot.actualLogin != expectedLogin -> "Connected terminal login does not exactly match the selected $brokerBrand $accountMode account."
            expectedServer.isBlank() || snapshot.actualServer != expectedServer -> "Connected terminal server does not exactly match the selected $brokerBrand $accountMode account."
            !snapshot.heartbeatFresh -> "Authenticated terminal heartbeat is missing or stale."
            !snapshot.terminalConnected -> "MT5 terminal is not connected."
            // Scan-only places no order: trade permission / positive
            // balance (folded into tradeAllowed) must not block proof.
            !scanOnly && !snapshot.tradeAllowed -> "Broker or terminal trade permission is unavailable."
            snapshot.managedState != "READY" -> "Managed service and terminal are not READY."
            snapshot.state !in setOf("READY", "RUNNING", "PAUSED", "STOPPED") -> "EA reports ${snapshot.state}; execution is blocked until it is reconciled."
            accountMode == "LIVE" && requireLiveAuthorization && !snapshot.liveAuthorized -> "Current explicit LIVE authorization is missing or expired."
            else -> null
        }
    }

    private suspend fun request(method: String, path: String, body: JSONObject? = null, ownerBootstrapCode: String? = null, managementIdentityAssertion: String? = null, includeAppAuthorization: Boolean = true, appTokenOverride: String? = null, allowAutoPairRefresh: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        if (!mainDiscoveryOnline && !savedLightningPairingReady()) {
            throw IllegalStateException("MAIN_BRIDGE_OFFLINE: no saved Lightning pairing is available.")
        }
        val base = validateBaseUrl(baseUrl()) ?: throw IllegalStateException(if (!managedConfigured()) "MAIN_BRIDGE_OFFLINE" else "Managed Main Bridge URL is invalid; HTTPS is required.")
        val builder = Request.Builder().url(base.trimEnd('/') + path).header("Accept", "application/json")
        addOptionalAccessHeaders(builder)
        addOwnerBootstrapHeader(builder, method, path, ownerBootstrapCode)
        addManagementIdentityHeader(builder, method, path, managementIdentityAssertion)
        if (includeAppAuthorization) {
            (appTokenOverride ?: secrets.getMT5BridgeAccountAppToken(profile))
                .takeIf(String::isNotBlank)?.let { builder.header("Authorization", "Bearer $it") }
        }
        when (method) { "GET" -> builder.get(); "DELETE" -> builder.delete(); else -> builder.method(method, (body ?: JSONObject()).toString().toRequestBody(jsonType)) }
        val callTimeout = callTimeoutSecondsFor(method, path)
        val callClient = if (callTimeout == 5L) http else http.newBuilder()
            .connectTimeout(minOf(callTimeout, 10L), TimeUnit.SECONDS)
            .readTimeout(callTimeout, TimeUnit.SECONDS)
            .writeTimeout(callTimeout, TimeUnit.SECONDS)
            .callTimeout(callTimeout, TimeUnit.SECONDS).build()
        try {
        callClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty().take(256 * 1024)
            if (!response.isSuccessful) {
                if (response.code == 401 && includeAppAuthorization && appTokenOverride == null &&
                    allowAutoPairRefresh && path !in setOf("/v1/app/auto-pair", "/v1/app/pairing/verify")) {
                    if (isLightningBridgeOrigin(baseUrl())) {
                        runCatching { autoPairLightning(baseUrl()) }.onSuccess {
                            return@withContext request(
                                method, path, body, ownerBootstrapCode, managementIdentityAssertion,
                                includeAppAuthorization, appTokenOverride, allowAutoPairRefresh = false
                            )
                        }
                    }
                    if (secrets.isMT5BridgeAutoPaired(profile)) {
                        val identity = runCatching { managementIdentityAssertionProvider?.invoke().orEmpty() }.getOrDefault("")
                        val deviceId = secrets.getOrCreateMT5BridgeDeviceId()
                        if (identity.length in 100..8192 && deviceId.isNotBlank()) {
                            autoPairWithIdentity(deviceId, identity)
                            return@withContext request(
                                method, path, body, ownerBootstrapCode, managementIdentityAssertion,
                                includeAppAuthorization, appTokenOverride, allowAutoPairRefresh = false
                            )
                        }
                    }
                }
                val detail = runCatching {
                    val value = JSONObject(text).opt("detail")
                    if (value is JSONObject) value.optString("code", "") else value?.toString().orEmpty()
                }.getOrDefault("")
                val normalizedDetail = when (detail) {
                    "Owner bootstrap code required" -> "OWNER_BOOTSTRAP_REQUIRED"
                    "Management identity required", "MANAGEMENT_IDENTITY_REQUIRED", "MANAGEMENT_IDENTITY_NOT_CONFIGURED", "MANAGEMENT_IDENTITY_INVALID" -> "MANAGEMENT_SIGN_IN_REQUIRED"
                    else -> detail
                }
                val safe = normalizedDetail.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) } ?: "Bridge request failed (${response.code})."
                throw BridgeHttpException(response.code, safe, base.trimEnd('/') + path)
            }
            if (text.isBlank()) JSONObject() else try { JSONObject(text) } catch (_: Exception) { throw IllegalStateException("Bridge returned invalid JSON.") }
        }
        } catch (failure: IOException) {
            // Never leak a raw transport IOException ("connection
            // closed") to the UI, where it rendered as "MT5 said: ...".
            // Wrap it coded + stage-tagged; gateway failures keep
            // their own exact code.
            throw wrapBridgeTransport(path, failure)
        }
    }

    private fun validateBaseUrl(raw: String): String? {
        return validServiceOrigin(raw)
    }
    private fun addOptionalAccessHeaders(builder: Request.Builder) {
        val clientId = secrets.getCloudflareAccessClientId()
        val clientSecret = secrets.getCloudflareAccessClientSecret()
        require(clientId.isBlank() == clientSecret.isBlank()) { "Cloudflare Access service-token ID and secret must be configured together." }
        if (clientId.isNotBlank()) {
            builder.header("CF-Access-Client-Id", clientId)
            builder.header("CF-Access-Client-Secret", clientSecret)
        }
    }
    private fun finite(obj: JSONObject, key: String): Double? = obj.optDouble(key).takeIf { it.isFinite() }
    private fun finiteInt(obj: JSONObject, key: String): Int? = obj.optInt(key).takeIf { it > 0 }
    private fun safeMessage(e: Exception) = (e as? BridgeHttpException)?.safeDescription ?: "No confirmed response; reconcile the same request before any recovery."
    class BridgeHttpException(
        val status: Int,
        val safeDescription: String,
        val endpoint: String = ""
    ) : Exception(safeDescription)

    /**
     * Coded, stage-tagged transport failure (connection closed/reset,
     * EOF, SSL, socket): the bridge/terminal never answered, so this
     * is never an "MT5 said" terminal verdict.
     */
    class BridgeTransportException(
        val stage: String,
        cause: IOException,
    ) : IOException(
        "BRIDGE_TRANSPORT_CLOSED: stage=$stage " +
            "cause=${cause::class.java.simpleName} " +
            maskedMt5ErrorDetail(cause.message.orEmpty(), maxLength = 100),
        cause,
    )

    // Class-level (not companion) so callers/tests can name
    // MT5RemoteBridgeClient.ActiveAccountSwitchDecision; a type nested in
    // a companion object is not accessible through the outer class.
    enum class ActiveAccountSwitchDecision {
        SAME_ACCOUNT, AUTO_SWITCH_SAFE, BLOCKED_BOT_RUNNING,
        BLOCKED_OPEN_POSITIONS, BLOCKED_UNKNOWN_STATE,
    }

    companion object {
        /** Deployed Render Support relay (render.yaml DESTINEDFX_RENDER_SUPPORT_URL). Discovery only. */
        const val RENDER_SUPPORT_DEFAULT_ORIGIN = "https://destinedfx-managed-bridge.onrender.com"

        fun renderSupportOrigin(configured: String = com.example.BuildConfig.MT5_MANAGED_SERVICE_URL): String =
            validServiceOrigin(configured) ?: RENDER_SUPPORT_DEFAULT_ORIGIN

        /**
         * Per-request call budget. POST /v1/app/commands waits on the
         * bridge for the EA file-bridge ack (up to ~10 s) inside the
         * bridge's 15 s route timeout, so the app must allow 20 s.
         * POST /v1/app/login seeds the server catalogue and verifies
         * credentials before queueing, and GET /v1/app/state ingests
         * the trade ledger: both outgrew the fast 5 s budget (a 5 s
         * login/state cut surfaced as "connection closed"), so login
         * gets 20 s and state 15 s. Every other route keeps 5 s so a
         * dead host still fails quickly.
         */
        internal fun callTimeoutSecondsFor(method: String, path: String): Long {
            val route = path.substringBefore('?')
            return when {
                method.equals("POST", ignoreCase = true) &&
                    route == "/v1/app/commands" -> 20L
                method.equals("POST", ignoreCase = true) &&
                    route == "/v1/app/login" -> 20L
                method.equals("GET", ignoreCase = true) &&
                    route == "/v1/app/state" -> 15L
                else -> 5L
            }
        }

        /** Stage tag for a transport failure, from the route only. */
        internal fun bridgeTransportStageForPath(path: String): String =
            when (path.substringBefore('?')) {
                "/v1/app/login" -> "LOGIN"
                "/v1/app/state" -> "STATE"
                "/v1/app/commands" -> "COMMAND"
                "/v1/pairing/auto", "/v1/app/auto-pair" -> "AUTO_PAIR"
                else -> "REQUEST"
            }

        /** Wrap a raw transport IOException coded; already-coded
         * transport/gateway failures pass through unchanged. */
        internal fun wrapBridgeTransport(path: String, failure: IOException): IOException =
            when (failure) {
                is BridgeTransportException, is BridgeGatewayException -> failure
                else -> BridgeTransportException(bridgeTransportStageForPath(path), failure)
            }

        /** True while a sign-in job is queued/authenticating: identity
         * is not readable yet and must never render as a mismatch. */
        internal fun signInInProgress(workerStatus: String, managedState: String): Boolean {
            val inProgress = setOf(
                "QUEUED", "AWAITING_ATTESTATION", "LEASED",
                "PROVISIONING", "AUTHENTICATING",
            )
            return workerStatus.uppercase() in inProgress ||
                managedState.uppercase() in inProgress
        }

        /**
         * Guard before any login re-POST after a transport close: a
         * queued/active job for this exact identity means the first
         * POST reached the bridge, so the password must not be resent
         * (that only earns a duplicate/409).
         */
        internal fun activeJobMatchesIdentity(
            workerStatus: String,
            managedBrand: String,
            managedMode: String,
            requestedLogin: String,
            requestedServer: String,
            brand: String,
            mode: String,
            login: String,
            server: String,
        ): Boolean =
            workerStatus.uppercase() in setOf(
                "QUEUED", "AWAITING_ATTESTATION", "LEASED",
                "PROVISIONING", "AUTHENTICATING", "READY",
            ) &&
                managedBrand.equals(brand, ignoreCase = true) &&
                managedMode.equals(mode, ignoreCase = true) &&
                requestedLogin == login.trim() &&
                requestedServer == server.trim()

        /** Saved Tailscale Funnel origin (stable *.ts.net HTTPS host). */
        internal fun isSavedFunnelOrigin(raw: String): Boolean = try {
            val uri = URI(raw.trim()).normalize()
            val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
            uri.scheme.equals("https", ignoreCase = true) && host.endsWith(".ts.net") &&
                isLightningBridgeOrigin(raw)
        } catch (_: Exception) {
            false
        }

        /** Public helper for the Bot screen: is this a Lightning Bridge URL? */
        fun isLightningBridgeOrigin(raw: String): Boolean =
            com.example.data.codespaces.isLightningBridgeOrigin(raw)

        /**
         * Shared switch policy for every broker/mode/server on the one
         * shared terminal. Auto-switch (sign out active, sign in typed)
         * only when the active account is a different account, verified
         * online/fresh, bot STOPPED and provably flat. Anything unknown
         * fails closed; the UI then offers SIGN OUT ACTIVE ACCOUNT.
         */
        internal fun activeAccountSwitchDecision(
            activeLogin: String, activeServer: String, activeMode: String,
            typedLogin: String, typedServer: String, typedMode: String,
            botState: String, positionCount: Int?, orderCount: Int?,
            terminalOnline: Boolean, heartbeatFresh: Boolean,
        ): ActiveAccountSwitchDecision {
            if (activeLogin.isNotBlank() && activeLogin == typedLogin &&
                activeServer == typedServer && activeMode == typedMode
            ) return ActiveAccountSwitchDecision.SAME_ACCOUNT
            if (!terminalOnline || !heartbeatFresh || activeLogin.isBlank() ||
                positionCount == null || orderCount == null
            ) return ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE
            if (botState.uppercase() in setOf("RUNNING", "PAUSED")) {
                return ActiveAccountSwitchDecision.BLOCKED_BOT_RUNNING
            }
            if (positionCount > 0 || orderCount > 0) {
                return ActiveAccountSwitchDecision.BLOCKED_OPEN_POSITIONS
            }
            return ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE
        }

        internal fun maskedLogin(login: String): String =
            if (login.length <= 3) "***" else "***" + login.takeLast(3)

        internal fun activeAccountBlockedMessage(
            decision: ActiveAccountSwitchDecision,
            activeLogin: String, activeServer: String, activeMode: String,
            activeCompany: String, botState: String,
            positionCount: Int?, orderCount: Int?,
            brokerBrand: String, accountMode: String, server: String,
        ): String {
            val activeModeName = when (activeMode.uppercase()) {
                "LIVE" -> "Live"; "DEMO" -> "Demo"; else -> "unknown mode"
            }
            val identity = listOf(
                activeCompany.takeIf { it.isNotBlank() },
                activeModeName,
                activeServer.takeIf { it.isNotBlank() },
                activeLogin.takeIf { it.isNotBlank() }?.let { "login ${maskedLogin(it)}" },
            ).filterNotNull().joinToString(" ")
            val reason = when (decision) {
                ActiveAccountSwitchDecision.BLOCKED_BOT_RUNNING ->
                    "the bot is ${botState.uppercase().ifBlank { "RUNNING" }} on that account"
                ActiveAccountSwitchDecision.BLOCKED_OPEN_POSITIONS ->
                    "that account has ${positionCount ?: 0} open position(s) and " +
                        "${orderCount ?: 0} pending order(s)"
                else -> "its live state could not be verified flat and stopped"
            }
            return "PAIRING_TERMINAL_ALREADY_ACTIVE: another MT5 account is active" +
                (if (identity.isNotBlank()) " ($identity)" else "") +
                " and $reason, so $brokerBrand $accountMode $server was not signed in. " +
                "Tap SIGN OUT ACTIVE ACCOUNT on this screen, then tap SIGN IN again. " +
                "Open positions stay at the broker with their SL/TP."
        }

        /** Exact transport stage for sign-in errors; never a raw hostname. */
        internal fun bridgeReachabilityStage(error: Throwable): String = when (error) {
            is UnknownHostException -> "DNS"
            is SocketTimeoutException, is InterruptedIOException -> "TIMEOUT"
            is ConnectException -> "CONNECT"
            is BridgeTransportException -> "TRANSPORT_CLOSED_${error.stage}"
            is EOFException, is SSLException, is SocketException -> "TRANSPORT_CLOSED"
            is BridgeHttpException -> "HTTP ${error.status}"
            else -> "OFFLINE"
        }

        fun describeHostError(error: Throwable): String = when (error) {
            is SocketTimeoutException, is InterruptedIOException -> "timeout"
            is UnknownHostException -> "DNS"
            is ConnectException -> "connection refused"
            is BridgeHttpException -> "HTTP ${error.status}"
            else -> error.message?.replace(Regex("[\\r\\n|]+"), " ")?.take(160)
                ?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        }

        internal fun addOwnerBootstrapHeader(
            builder: Request.Builder,
            method: String,
            path: String,
            ownerBootstrapCode: String?
        ) {
            if (ownerBootstrapCode != null) {
                require(method == "POST" && path == "/v1/pairings") {
                    "Owner bootstrap is permitted only for initial pairing."
                }
                builder.header("X-Owner-Bootstrap", ownerBootstrapCode)
            }
        }

        internal fun addManagementIdentityHeader(
            builder: Request.Builder,
            method: String,
            path: String,
            assertion: String?
        ) {
            if (assertion.isNullOrBlank()) return
            require(method == "POST" && path in setOf(
                "/v1/pairings",
                "/v1/app/auto-pair",
                "/v1/owner/bootstrap-code",
                "/v1/app/managed-account",
                "/v1/app/login",
                "/v1/app/demo-acceptance",
                "/v1/app/live-profile-association"
            )) { "Management identity assertions are permitted only for pairing and owner-controlled profile changes." }
            require(assertion.length in 100..8192 &&
                assertion.matches(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))) {
                "A valid signed management identity assertion is required."
            }
            builder.header("X-Management-Identity", assertion)
        }

        internal val TRADE_ACTIONS = setOf("CANCEL_PENDING_SELECTED", "CANCEL_EA_PENDING", "CLOSE_POSITION_SELECTED", "CLOSE_ALL")
        internal val OPENING_ACTIONS = setOf("PLACE_MARKET_ORDER")
        internal val POSITION_MANAGEMENT_ACTIONS = setOf("TIGHTEN_POSITION_SL")
        internal val COMMAND_TRADE_ACTIONS = TRADE_ACTIONS + OPENING_ACTIONS + POSITION_MANAGEMENT_ACTIONS
        private val MAX_UINT64 = BigInteger("18446744073709551615")

        /** Parses a non-empty unique list of canonical ticket strings; malformed/float IDs are rejected. */
        internal fun exactIdentifierList(array: org.json.JSONArray?): List<String>? {
            if (array == null || array.length() == 0) return null
            val ids = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val raw = array.opt(i)
                if (raw !is String) return null
                val id = canonicalTicket(raw) ?: return null
                ids += id
            }
            return ids.takeIf { it.distinct().size == it.size }
        }

        /** Only JSON strings or integral JSON integer objects are trusted; floating-point IDs are rejected. */
        internal fun exactIdentifier(obj: JSONObject, key: String): String? = canonicalTicket(obj.opt(key))

        internal fun canonicalTicket(value: Any?): String? {
            val text = when (value) {
                is String -> value
                is Byte, is Short, is Int, is Long -> value.toString()
                is BigInteger -> value.toString()
                else -> return null
            }
            if (!text.matches(Regex("[1-9][0-9]{0,19}"))) return null
            val integer = runCatching { BigInteger(text) }.getOrNull() ?: return null
            return text.takeIf { integer.signum() > 0 && integer <= MAX_UINT64 }
        }

        internal fun serverCommandId(obj: JSONObject): String? = exactIdentifier(obj, "id")

        internal fun positionStopTightenConfig(
            snapshot: Snapshot,
            ticket: String,
            newStopLoss: Double
        ): JSONObject {
            require(snapshot.snapshotsValid && snapshot.heartbeatFresh && snapshot.terminalConnected &&
                snapshot.accountVerified && snapshot.brokerIdentityVerified && snapshot.tradeAllowed &&
                snapshot.managedState == "READY" && snapshot.accessType == "MASTER") {
                "A fresh verified MASTER MT5 snapshot is required before editing position protection."
            }
            if (snapshot.actualAccountMode == "LIVE") require(snapshot.liveAuthorized) {
                "A current account-bound LIVE lease is required before editing a real-money position stop."
            }
            require(ticket.matches(Regex("[1-9][0-9]{0,19}")) && newStopLoss.isFinite() && newStopLoss > 0.0) {
                "A canonical position ticket and finite positive stop price are required."
            }
            val rawPositions = snapshot.raw.optJSONArray("open_positions") ?: snapshot.raw.optJSONArray("positions")
            val positions = if (rawPositions != null) {
                (0 until rawPositions.length()).mapNotNull { rawPositions.optJSONObject(it) }
            } else snapshot.positions.orEmpty()
            val position = positions.singleOrNull { exactIdentifier(it, "ticket") == ticket }
                ?: throw IllegalStateException("The exact MT5 position ticket is no longer present.")
            val symbol = position.optString("symbol")
            val direction = position.optString("direction").uppercase()
            val currentStop = position.optDouble("stop_loss", Double.NaN)
            require(currentStop.isFinite() && currentStop >= 0.0 && symbol.isNotBlank() && direction in setOf("BUY", "SELL"))
            val quote = snapshot.brokerQuotes?.singleOrNull { it.symbol == symbol }
                ?: throw IllegalStateException("A verified quote for the selected position symbol is unavailable.")
            require(quote.ageMs in 0..15_000L && quote.timestampMs > 0L)
            val tolerance = Math.pow(10.0, -quote.digits.toDouble()) * 0.51
            val tighter = when (direction) {
                "BUY" -> (currentStop <= 0.0 || newStopLoss > currentStop + tolerance) && newStopLoss < quote.bid
                "SELL" -> (currentStop <= 0.0 || newStopLoss < currentStop - tolerance) && newStopLoss > quote.ask
                else -> false
            }
            require(tighter) { "Only a strictly tighter stop-loss is allowed; widening/removing stops is blocked." }
            return JSONObject()
                .put("account_login", snapshot.actualLogin)
                .put("account_server", snapshot.actualServer)
                .put("account_mode", snapshot.actualAccountMode)
                .put("ticket", ticket)
                .put("position_id", exactIdentifier(position, "position_id"))
                .put("symbol", symbol)
                .put("direction", direction)
                .put("expected_stop_loss", currentStop)
                .put("new_stop_loss", newStopLoss)
                .put("expected_bid", quote.bid)
                .put("expected_ask", quote.ask)
                .put("quote_timestamp_ms", quote.timestampMs)
        }

        /** Unique terminal-symbol resolution for a requested order symbol. */
        internal fun resolveRequestedOrderSymbol(
            requestedSymbol: String,
            candidates: List<String>
        ): String {
            val requested = requestedSymbol.trim()
            if (requested.isBlank()) {
                // Legacy callers with no requested symbol keep the first
                // configured symbol; every real caller passes one.
                return candidates.firstOrNull()
                    ?: throw IllegalStateException("The EA has no configured broker symbol.")
            }
            val exact = candidates.filter { it.equals(requested, ignoreCase = true) }
            if (exact.size == 1) return exact.single()
            require(exact.isEmpty()) {
                "Requested symbol $requested is ambiguous on this terminal. Order not sent."
            }
            fun normalize(value: String) =
                value.uppercase().filter { it.isLetterOrDigit() }
            val aliases = mapOf(
                "US30" to listOf("US30", "DJ30", "US30USD", "WS30", "WALLSTREET30", "DOW30"),
                "US100" to listOf("US100", "NAS100", "USTEC", "US100USD", "NASDAQ100", "USTECH100"),
                "SPX500" to listOf("SPX500", "US500", "SPX500USD", "USSP500", "SP500"),
                "XAUUSD" to listOf("XAUUSD", "GOLD", "XAUUSDUSD"),
                "XAGUSD" to listOf("XAGUSD", "SILVER"),
                "BTCUSD" to listOf("BTCUSD", "BTCUSDUSD", "XBTUSD"),
                "ETHUSD" to listOf("ETHUSD", "ETHUSDUSD"),
            )
            val requestedNorm = normalize(requested)
            val aliasSet = aliases[requestedNorm]
                ?: aliases.values.firstOrNull { requestedNorm in it }
                ?: listOf(requestedNorm)
            val matches = candidates.filter { candidate ->
                val norm = normalize(candidate)
                aliasSet.any { alias -> norm.startsWith(alias) }
            }.distinct()
            require(matches.size == 1) {
                if (matches.isEmpty()) {
                    "Requested symbol $requested is not resolved on this terminal. Order not sent."
                } else {
                    "Requested symbol $requested matches multiple terminal symbols " +
                        "(${matches.joinToString(", ")}). Order not sent."
                }
            }
            return matches.single()
        }

        internal fun marketOrderConfig(
            snapshot: Snapshot,
            side: String,
            stopLoss: Double,
            takeProfit: Double,
            riskPercent: Double,
            requestedVolume: Double,
            requestedSymbol: String = ""
        ): JSONObject {
            require(snapshot.snapshotsValid && snapshot.heartbeatFresh && snapshot.terminalConnected &&
                snapshot.accountVerified && snapshot.brokerIdentityVerified && snapshot.tradeAllowed &&
                snapshot.managedState == "READY" && snapshot.accessType == "MASTER") {
                "A fresh verified MASTER MT5 terminal snapshot is required before an order."
            }
            if (snapshot.actualAccountMode == "LIVE") require(snapshot.liveAuthorized) {
                "A current account-bound LIVE lease is required before a real-money order."
            }
            val normalizedSide = side.trim().uppercase()
            require(normalizedSide in setOf("BUY", "SELL"))
            require(riskPercent.isFinite() && riskPercent > 0.0 && riskPercent <= 0.5) // locked spec
            require(stopLoss.isFinite() && takeProfit.isFinite() && stopLoss > 0.0 && takeProfit > 0.0)
            // File-bridge state carries no configuration object; default cap
            // matches the smart-AUTO max volume the EA enforces itself.
            val effectiveMaxVolume = snapshot.raw.optJSONObject("configuration")
                ?.optDouble("effective_max_volume", Double.NaN)?.takeIf { it.isFinite() } ?: 5.0
            require(requestedVolume.isFinite() && requestedVolume >= 0.01) {
                "Requested order volume must be at least 0.01 lots."
            }
            require(effectiveMaxVolume.isFinite() && effectiveMaxVolume >= 0.01 &&
                requestedVolume <= effectiveMaxVolume + 1e-9) {
                "Requested volume exceeds the current EA effective volume ceiling or its telemetry is unavailable."
            }
            // The requested symbol decides the order symbol, never the
            // first configured one: resolve it uniquely against the
            // terminal-configured symbols + verified quotes (exact match
            // wins; a single suffixed/alias variant resolves; none or
            // ambiguous fails closed with no order sent).
            val configuredSymbols = snapshot.raw.optJSONObject("configuration")
                ?.optJSONArray("symbols")
                ?.let { array -> (0 until array.length()).map { array.optString(it) } }
                .orEmpty()
                .filter { it.isNotBlank() && it.uppercase() != "AUTO" }
            val candidates = (configuredSymbols +
                snapshot.brokerQuotes.orEmpty().map { it.symbol }).distinct()
            val symbol = resolveRequestedOrderSymbol(requestedSymbol, candidates)
            val quote = snapshot.brokerQuotes?.singleOrNull { it.symbol == symbol }
                ?: throw IllegalStateException("Requested symbol $symbol has no verified MT5 broker quote. Order not sent.")
            require(quote.ageMs in 0..15_000L && quote.timestampMs > 0L)
            val priceOk = if (normalizedSide == "BUY") stopLoss < quote.ask && quote.ask < takeProfit
                else takeProfit < quote.bid && quote.bid < stopLoss
            require(priceOk) { "Protective prices must be on the correct sides of the latest broker quote." }
            val controls = snapshot.raw.optJSONObject("risk_controls")
            if (controls != null && controls.length() > 0) {
                val cap = controls.optDouble("risk_percent", Double.NaN)
                if (cap.isFinite()) require(riskPercent <= cap + 1e-9) {
                    "Requested risk exceeds the current EA-configured per-trade risk cap."
                }
            }
            // File-bridge news verdict is UNKNOWN (calendar via EA gate);
            // LIVE stays fail-closed, DEMO manual order may proceed.
            require(snapshot.newsVerdict?.optString("status") == "CLEAR" ||
                snapshot.actualAccountMode == "DEMO") {
                "Fresh CLEAR economic-calendar evidence is required."
            }
            return JSONObject()
                .put("account_login", snapshot.actualLogin)
                .put("account_server", snapshot.actualServer)
                .put("account_mode", snapshot.actualAccountMode)
                .put("symbol", symbol)
                .put("side", normalizedSide)
                .put("risk_percent", riskPercent)
                .put("requested_volume", requestedVolume)
                .put("stop_loss", stopLoss)
                .put("take_profit", takeProfit)
                .put("expected_bid", quote.bid)
                .put("expected_ask", quote.ask)
                .put("quote_timestamp_ms", quote.timestampMs)
        }

        internal fun actionConfig(snapshot: Snapshot, action: String, tickets: List<String> = emptyList(), confirmationToken: String = ""): JSONObject {
            require(action in TRADE_ACTIONS)
            val config = JSONObject()
                .put("account_login", snapshot.actualLogin)
                .put("account_server", snapshot.actualServer)
                .put("account_mode", snapshot.actualAccountMode)
            when (action) {
                "CANCEL_PENDING_SELECTED", "CLOSE_POSITION_SELECTED", "CLOSE_ALL" -> {
                    require(tickets.isNotEmpty() && tickets.all { canonicalTicket(it) == it } && tickets.distinct().size == tickets.size)
                    config.put("tickets", org.json.JSONArray(tickets))
                }
                "CANCEL_EA_PENDING" -> Unit
            }
            if (action == "CLOSE_ALL") {
                require(confirmationToken.isNotBlank()) { "A one-use close-all confirmation token is required." }
                config.put("confirmation", confirmationToken)
            }
            return config
        }

        internal fun positionIdList(snapshot: Snapshot): List<String>? {
            val positions = snapshot.positions ?: return null
            val identifiers = positions.map { exactIdentifier(it, "position_id") ?: return null }
            return identifiers.takeIf { it.distinct().size == it.size }
        }

        internal fun orderTicketList(snapshot: Snapshot): List<String>? {
            val orders = snapshot.activeOrders ?: return null
            val tickets = orders.map { exactIdentifier(it, "ticket") ?: return null }
            return tickets.takeIf { it.distinct().size == it.size }
        }

        internal fun managedOrderTicketList(snapshot: Snapshot): List<String>? {
            val orders = snapshot.activeOrders ?: return null
            if (orders.isEmpty() || orders.any { !it.has("managed_by_ea") || it.opt("managed_by_ea") !is Boolean }) return null
            val tickets = orders.filter { it.optBoolean("managed_by_ea") }.map { exactIdentifier(it, "ticket") ?: return null }
            return tickets.takeIf { it.isNotEmpty() && it.distinct().size == it.size }
        }

        internal fun connectionFailureMessage(error: Exception): String {
            val bridgeError = error as? BridgeHttpException
            if (bridgeError != null) {
                return when {
                    bridgeError.safeDescription == "MANAGEMENT_SIGN_IN_REQUIRED" ->
                        "Management API sign-in is required. The account pairing and terminal state remain unverified."
                    bridgeError.safeDescription == "OWNER_BOOTSTRAP_REQUIRED" ->
                        "Owner bootstrap authorization is required. No pairing or terminal connection is verified."
                    bridgeError.status == 401 ->
                        "Bridge identity could not be refreshed automatically; the saved Management session may need attention. Terminal state remains unverified."
                    bridgeError.status == 403 ->
                        "The selected account is not authorized. Verify the account pairing; terminal state remains unverified."
                    bridgeError.status == 429 ->
                        "Bridge is busy. DestinedFX will retry the connection check automatically."
                    bridgeError.status in 400..499 ->
                        "Bridge could not verify this account connection. Pairing and terminal state remain unverified."
                    else ->
                        "Bridge service returned an error. Pairing and terminal state remain unverified."
                }
            }
            if (error is BridgeGatewayException) {
                return when (error.failure) {
                    BridgeGatewayFailure.BRIDGE_URL_CHANGED ->
                        "Main address changed. DestinedFX is rediscovering it automatically."
                    BridgeGatewayFailure.BRIDGE_NEEDS_BROWSER_APPROVAL ->
                        "Open the Main Bridge once in your phone browser to approve access, then return to DestinedFX."
                }
            }
            return when (error) {
                is SocketTimeoutException, is InterruptedIOException ->
                    "Bridge is taking longer to respond. DestinedFX will retry; no account connection is confirmed."
                is UnknownHostException ->
                    "Main could not be reached. DestinedFX will rediscover its address and retry."
                is ConnectException ->
                    "Main is not ready yet. Connection and terminal state remain unverified."
                is BridgeTransportException, is EOFException, is SSLException, is SocketException ->
                    "Connection closed before the bridge answered. DestinedFX will retry; no account connection is confirmed."
                else ->
                    "Bridge connection check failed. Pairing and terminal state remain unverified."
            }
        }

        internal fun zeroBalanceDisconnectedMessage(balance: Double?, equity: Double?): String? =
            if (balance == 0.0 && equity == 0.0) "Balance unavailable - DISCONNECTED" else null

        internal fun canManageSnapshot(selectedProfile: String, expectedLogin: String, expectedServer: String, snapshot: Snapshot): Boolean =
            selectedProfile.uppercase() in setOf("DEMO", "LIVE") &&
                snapshot.balance != null && snapshot.balance > 0.0 &&
                snapshot.equity != null && snapshot.equity > 0.0 &&
                snapshot.connected && snapshot.terminalOnline && snapshot.heartbeatFresh &&
                snapshot.terminalConnected && snapshot.tradeAllowed && snapshot.accountVerified && snapshot.brokerIdentityVerified && snapshot.managedState == "READY" &&
                snapshot.accessType == "MASTER" && snapshot.profileMode == selectedProfile.uppercase() &&
                snapshot.actualAccountMode == selectedProfile.uppercase() && expectedLogin.isNotBlank() && snapshot.actualLogin == expectedLogin &&
                expectedServer.isNotBlank() && snapshot.actualServer == expectedServer && snapshot.actualCompany.isNotBlank() && snapshot.snapshotsValid &&
                positionIdList(snapshot) != null && orderTicketList(snapshot) != null

        internal fun effectConfirmed(action: String, snapshot: Snapshot, tickets: List<String>): Boolean {
            if (!snapshot.snapshotsValid || !snapshot.heartbeatFresh) return false
            return when (action) {
                "CANCEL_PENDING_SELECTED", "CANCEL_EA_PENDING" -> snapshot.activeOrders?.none { exactIdentifier(it, "ticket")?.let { id -> id in tickets } == true } == true
                "CLOSE_POSITION_SELECTED", "CLOSE_ALL" -> snapshot.positions?.none { exactIdentifier(it, "position_id")?.let { id -> id in tickets } == true } == true
                else -> false
            }
        }

        internal fun resolveServiceOrigin(
            override: String,
            buildValue: String,
            locked: Boolean = false,
            allowCodespacesDiscovery: Boolean = false
        ): String = if (locked) {
            validServiceOrigin(buildValue)?.takeIf { it.isNotBlank() }
                ?: if (allowCodespacesDiscovery) {
                    validServiceOrigin(override)?.takeIf(::isApprovedBridgeOrigin).orEmpty()
                } else {
                    ""
                }
        } else {
            validServiceOrigin(override).takeIf { override.isNotBlank() }
                ?: validServiceOrigin(buildValue).orEmpty()
        }

        internal fun initialServiceUrl(
            savedValue: String,
            buildValue: String,
            locked: Boolean = false,
            allowCodespacesDiscovery: Boolean = false
        ): String = if (locked) {
            if (allowCodespacesDiscovery) {
                validServiceOrigin(savedValue)?.takeIf(::isApprovedBridgeOrigin)
                    ?: validServiceOrigin(buildValue).orEmpty()
            } else {
                validServiceOrigin(buildValue).orEmpty()
            }
        } else {
            savedValue.ifBlank { buildValue.takeUnless { it == "__CONFIGURATION_REQUIRED__" }.orEmpty() }
        }

        internal fun validServiceOrigin(raw: String): String? {
            return try {
                val uri = URI(raw.trim()).normalize()
                val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
                val scheme = uri.scheme?.lowercase() ?: return null
                val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
                val placeholder = host in setOf("example.com", "example.net", "testserver", "bridge.example", "localhost") || host.endsWith(".example") || host.endsWith(".localhost") || host.endsWith(".test") || host.endsWith(".invalid") || host.startsWith("your-") || host.startsWith("placeholder") || host.contains("example")
                val port = uri.port
                if (uri.userInfo != null || uri.query != null || uri.fragment != null || uri.path.orEmpty().trimEnd('/').isNotEmpty()) return null
                if (placeholder || scheme != "https" && !(scheme == "http" && loopback)) return null
                if (port == 0 || port !in -1..65535 || scheme == "https" && loopback) return null
                val literal = if (host.matches(Regex("^[0-9a-fA-F:.%]+$"))) runCatching { InetAddress.getByName(host) }.getOrNull() else null
                if (literal == null && (host.contains(":") || host.matches(Regex("^[0-9.]+$")))) return null
                if (literal != null && !isPublicIpLiteral(host, literal)) return null
                val serializedHost = if (host.contains(":")) "[$host]" else host
                "$scheme://$serializedHost" + if (port >= 0) ":$port" else ""
            } catch (_: Exception) { null }
        }

        private fun isPublicIpLiteral(raw: String, address: InetAddress): Boolean {
            if (raw.contains('%') || address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return false
            val ipv4 = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)$").matchEntire(raw)
            if (ipv4 != null) {
                val o = ipv4.groupValues.drop(1).map { it.toIntOrNull() ?: -1 }
                if (o.any { it !in 0..255 }) return false
                val first = o[0]; val second = o[1]; val third = o[2]
                return first !in setOf(0, 10, 127, 169, 224) &&
                    !(first == 100 && second in 64..127) && !(first == 172 && second in 16..31) &&
                    !(first == 192 && (second == 168 || (second == 0 && third in setOf(0, 2)))) &&
                    !(first == 198 && second in 18..19) && !(first == 198 && second == 51 && third == 100) &&
                    !(first == 203 && second == 0 && third == 113)
            }
            val lower = raw.lowercase()
            return !lower.startsWith("::ffff:") && !lower.startsWith("2001:db8:") &&
                !lower.startsWith("fc") && !lower.startsWith("fd")
        }

        internal fun canStart(
            selectedProfile: String, managedState: String, accessType: String, actualMode: String,
            expectedLogin: String, actualLogin: String, expectedServer: String, actualServer: String,
            eaState: String,
            heartbeatFresh: Boolean, terminalConnected: Boolean, tradeAllowed: Boolean,
            accountVerified: Boolean, liveAuthorized: Boolean, newsClear: Boolean
        ): Boolean = selectedProfile.uppercase() in setOf("DEMO", "LIVE") &&
            (selectedProfile.equals("DEMO", true) || liveAuthorized) &&
            managedState.equals("READY", true) && accessType.equals("MASTER", true) &&
            actualMode.equals(selectedProfile, true) && expectedLogin.isNotBlank() && actualLogin == expectedLogin &&
            expectedServer.isNotBlank() && actualServer == expectedServer && heartbeatFresh && terminalConnected &&
            tradeAllowed && accountVerified && newsClear && eaState.uppercase() in setOf("READY", "RUNNING", "PAUSED", "STOPPED") && selectedProfile.uppercase() in setOf("DEMO", "LIVE")

        /** Null means a relevant closed deal is incomplete or has an invalid timestamp. */
        internal fun recentClosedDealNetPnl(deals: List<JSONObject>, nowMillis: Long): Double? {
            val cutoff = nowMillis - 7L * 24L * 60L * 60L * 1000L
            var total = 0.0
            for (deal in deals) {
                val closedAt = parseIsoTimestampMillis(deal.optString("closed_at")) ?: return null
                if (closedAt < cutoff) continue
                var dealNet = 0.0
                for (key in listOf("profit", "commission", "swap", "fees")) {
                    if (!deal.has(key) || deal.isNull(key)) return null
                    val value = deal.optDouble(key, Double.NaN)
                    if (!value.isFinite()) return null
                    dealNet += value
                    if (!dealNet.isFinite()) return null
                }
                total += dealNet
                if (!total.isFinite()) return null
            }
            return total
        }

        private fun parseIsoTimestampMillis(raw: String): Long? {
            val match = Regex("""^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$""").matchEntire(raw.trim()) ?: return null
            val fraction = match.groupValues[2]
            val millis = if (fraction.isBlank()) "" else "." + fraction.padEnd(3, '0').take(3)
            val normalized = match.groupValues[1] + millis + match.groupValues[3]
            val pattern = if (millis.isEmpty()) "yyyy-MM-dd'T'HH:mm:ssXXX" else "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
            return runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(normalized)?.time
            }.getOrNull()
        }

        internal fun isValidRiskPercent(value: Double): Boolean = value.isFinite() && value > 0.0 && value <= 0.5 // locked spec
        internal fun isValidDailyLossPercent(value: Double): Boolean = value.isFinite() && value > 0.0 && value <= 1.0 // locked spec

        internal fun commandPayload(requestId: String, action: String, config: JSONObject = JSONObject()): JSONObject {
            require(runCatching { UUID.fromString(requestId) }.isSuccess) { "request_id must be a UUID" }
            require(action in setOf("START", "STOP", "PAUSE", "RESUME", "EMERGENCY_STOP") + COMMAND_TRADE_ACTIONS)
            if (action in POSITION_MANAGEMENT_ACTIONS) {
                require(config.optString("account_login").isNotBlank() && config.optString("account_server").isNotBlank() && config.optString("account_mode") in setOf("DEMO", "LIVE"))
                require(config.optString("ticket").matches(Regex("[1-9][0-9]{0,19}")))
                require(config.optString("position_id").matches(Regex("[1-9][0-9]{0,19}")))
                require(config.optString("symbol").matches(Regex("[A-Za-z0-9._-]{1,64}")) && config.optString("direction") in setOf("BUY", "SELL"))
                val oldStop = config.optDouble("expected_stop_loss", Double.NaN)
                val newStop = config.optDouble("new_stop_loss", Double.NaN)
                val bid = config.optDouble("expected_bid", Double.NaN)
                val ask = config.optDouble("expected_ask", Double.NaN)
                require(oldStop.isFinite() && oldStop >= 0.0 && newStop.isFinite() && newStop > 0.0)
                require(bid.isFinite() && ask.isFinite() && bid > 0.0 && ask >= bid && config.optLong("quote_timestamp_ms", 0L) > 0L)
                require(config.optJSONArray("tickets") == null && !config.has("take_profit"))
            }
            if (action in OPENING_ACTIONS) {
                require(config.optString("account_login").isNotBlank() && config.optString("account_server").isNotBlank() && config.optString("account_mode") in setOf("DEMO", "LIVE"))
                require(config.optString("symbol").matches(Regex("[A-Za-z0-9._-]{1,32}")) && config.optString("side") in setOf("BUY", "SELL"))
                val risk = config.optDouble("risk_percent", Double.NaN)
                val sl = config.optDouble("stop_loss", Double.NaN)
                val tp = config.optDouble("take_profit", Double.NaN)
                val bid = config.optDouble("expected_bid", Double.NaN)
                val ask = config.optDouble("expected_ask", Double.NaN)
                require(risk.isFinite() && risk > 0.0 && risk <= 0.5 && sl.isFinite() && tp.isFinite() && bid.isFinite() && ask.isFinite())
                require(sl > 0.0 && tp > 0.0 && bid > 0.0 && ask >= bid && config.optLong("quote_timestamp_ms", 0L) > 0L)
                require(config.optJSONArray("tickets") == null)
            }
            if (action in TRADE_ACTIONS) {
                require(config.optString("account_login").isNotBlank() && config.optString("account_server").isNotBlank() && config.optString("account_mode") in setOf("DEMO", "LIVE"))
                val tickets = config.optJSONArray("tickets")
                when (action) {
                    "CANCEL_PENDING_SELECTED", "CLOSE_POSITION_SELECTED" -> require(tickets != null && tickets.length() == 1 && tickets.opt(0) is String && canonicalTicket(tickets.opt(0)) != null) { "Exactly one canonical string ticket is required." }
                    "CLOSE_ALL" -> require(tickets != null && tickets.length() > 0 && config.optString("confirmation").isNotBlank()) { "Close-all requires position tickets and a one-use confirmation token." }
                    "CANCEL_EA_PENDING" -> require(tickets == null) { "EA pending cancellation uses the server's fresh heartbeat order snapshot." }
                }
                if (tickets != null) for (i in 0 until tickets.length()) require(tickets.opt(i) is String && canonicalTicket(tickets.opt(i)) != null) { "Tickets must be canonical positive uint64 decimal strings." }
            }
            return JSONObject().put("request_id", requestId).put("action", action).put("config", config)
        }
    }
}

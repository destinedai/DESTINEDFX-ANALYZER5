package com.example.data.market

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

data class BiquoteTick(
    val symbol: String,
    val bid: Double,
    val ask: Double,
    val mid: Double,
    val spread: Double,
    val timestampMs: Long,
    val receivedAtMs: Long,
    val marketState: String,
    val stale: Boolean,
    val quoteAgeSeconds: Double,
    val dayDiffPercent: Double?,
    val high: Double?,
    val low: Double?,
    val direction: String
) {
    /**
     * Effective quote age combines the provider-reported age at receipt with elapsed local time.
     * The provider event timestamp remains available separately as timestampMs.
     */
    fun ageMs(nowMs: Long = System.currentTimeMillis()): Long {
        val providerAgeSeconds = quoteAgeSeconds.coerceAtLeast(0.0)
        val providerAgeMs = if (!providerAgeSeconds.isFinite() ||
            providerAgeSeconds >= Long.MAX_VALUE.toDouble() / 1_000.0) {
            Long.MAX_VALUE
        } else {
            (providerAgeSeconds * 1_000.0).toLong()
        }
        val receivedAgeMs = receivedAgoMs(nowMs)
        return if (Long.MAX_VALUE - providerAgeMs < receivedAgeMs) {
            Long.MAX_VALUE
        } else {
            providerAgeMs + receivedAgeMs
        }
    }

    /**
     * Freshness uses the provider's age plus local receive time, not server-vs-phone timestamp
     * comparison. Small local clock skew is tolerated, but cannot reset an already old quote.
     */
    fun isLive(nowMs: Long = System.currentTimeMillis()): Boolean =
        !stale && marketState.equals("open", true) &&
            receivedAtMs > 0L && nowMs - receivedAtMs in -LIVE_SKEW_MS..LIVE_WINDOW_MS &&
            ageMs(nowMs) < LIVE_WINDOW_MS &&
            bid.isFinite() && ask.isFinite() && bid > 0.0 && ask > 0.0

    fun receivedAgoMs(nowMs: Long = System.currentTimeMillis()): Long = max(0L, nowMs - receivedAtMs)

    companion object {
        const val LIVE_WINDOW_MS = 10_000L
        private const val LIVE_SKEW_MS = 1_000L
    }
}

/** Real stream counters observed by this process; nothing here is estimated. */
data class BiquoteStreamStats(
    val hubConnected: Boolean = false,
    val handshakeRttMs: Long? = null,
    val lastTickAtMs: Long = 0L,
    val ticksLast60s: Int = 0,
    val reconnects: Int = 0,
) {
    val ticksPerSecond: Double get() = ticksLast60s / 60.0
}

data class BiquoteCandle(
    val symbol: String,
    val interval: String,
    val openTimeMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val tickVolume: Long,
    val isOpen: Boolean
) {
    val complete: Boolean get() = !isOpen
}

/**
 * Anonymous read-only Biquote client. It uses the configured Bridge proxy first and the
 * documented public Biquote REST API directly if the Bridge is unavailable. No API key,
 * signup, broker login, or MT5 session is required.
 */
class BiquoteService(
    bridgeBaseUrl: String = "",
    private val directBaseUrl: String = DEFAULT_BASE_URL,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .build()
) {
    private val bridgeOrigin = bridgeBaseUrl.trim().trimEnd('/')
    private val directOrigin = directBaseUrl.trim().trimEnd('/')
    private val candleCache = ConcurrentHashMap<String, List<BiquoteCandle>>()

    suspend fun getLatest(symbols: List<String>): List<BiquoteTick> = withContext(Dispatchers.IO) {
        val requested = symbols.map(::normalizeSymbol).distinct()
        val clean = if (requested.size == 1) (DEFAULT_SYMBOLS + requested).distinct() else requested
        if (clean.isEmpty()) return@withContext emptyList()
        val now = System.currentTimeMillis()
        val cached = clean.mapNotNull { quoteCache[it] }
        if (cached.size == clean.size && cached.all { now - it.receivedAtMs < QUOTE_CACHE_TTL_MS }) {
            return@withContext cached
        }
        val bridged = if (bridgeOrigin.isNotBlank()) {
            runCatching { requestLatest("$bridgeOrigin/api/biquote/latest", clean) }.getOrNull()
        } else null
        val parsed = bridged?.takeIf { it.isNotEmpty() } ?: runCatching {
            requestLatest("$directOrigin/api/latest", clean)
        }.getOrNull().orEmpty()
        parsed.forEach { quoteCache[it.symbol] = it }
        clean.mapNotNull { quoteCache[it] }
    }

    suspend fun getLatest(symbol: String): BiquoteTick? =
        getLatest(listOf(symbol)).firstOrNull { it.symbol == normalizeSymbol(symbol) }

    fun cachedLatest(symbols: List<String> = DEFAULT_SYMBOLS): List<BiquoteTick> =
        symbols.mapNotNull { raw -> runCatching { quoteCache[normalizeSymbol(raw)] }.getOrNull() }

    suspend fun getCandles(symbol: String, interval: String, limit: Int = 300): List<BiquoteCandle> =
        withContext(Dispatchers.IO) {
            val cleanSymbol = normalizeSymbol(symbol)
            val cleanInterval = normalizeInterval(interval)
            val safeLimit = limit.coerceIn(1, 1000)
            val cacheKey = "$cleanSymbol|$cleanInterval"
            val bridgeUrl = "$bridgeOrigin/api/biquote/ohlc"
            val bridged = if (bridgeOrigin.isNotBlank()) {
                runCatching { requestCandles(bridgeUrl, cleanSymbol, cleanInterval, safeLimit) }.getOrNull()
            } else null
            val bridgedParsed = bridged?.let { parseCandles(it, cleanSymbol, cleanInterval) }.orEmpty()
            val parsed = bridgedParsed.ifEmpty {
                runCatching {
                    requestCandles(
                        "$directOrigin/api/$cleanSymbol/ohlc",
                        cleanSymbol,
                        cleanInterval,
                        safeLimit,
                        direct = true
                    ).let { parseCandles(it, cleanSymbol, cleanInterval) }
                }.getOrNull().orEmpty()
            }
            if (parsed.isNotEmpty()) candleCache[cacheKey] = parsed
            parsed.ifEmpty { candleCache[cacheKey].orEmpty() }
        }

    /**
     * Connects to the documented SignalR hub. While the hub is connecting or reconnecting,
     * one batch /api/latest request per second supplies the fallback ticks. Polling stops as
     * soon as the SignalR handshake succeeds. Reconnect delay grows to 30 seconds.
     */
    fun connectTickHub(symbols: List<String>, onTick: (BiquoteTick) -> Unit): Job {
        val clean = symbols.map(::normalizeSymbol).distinct()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return scope.launch {
            var backoffMs = 1_000L
            while (isActive) {
                val connected = AtomicBoolean(false)
                val lastHubTickAtMs = java.util.concurrent.atomic.AtomicLong(0L)
                val closed = CompletableDeferred<Unit>()
                var socket: WebSocket? = null
                val request = Request.Builder().url("$directOrigin/hubs/tick").build()
                val handshakeSentAtMs = java.util.concurrent.atomic.AtomicLong(0L)
                socket = http.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        handshakeSentAtMs.set(System.currentTimeMillis())
                        webSocket.send("{\"protocol\":\"json\",\"version\":1}\u001e")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        text.split('\u001e').filter { it.isNotBlank() }.forEach { frame ->
                            val message = runCatching { JSONObject(frame) }.getOrNull() ?: return@forEach
                            if (!message.has("type")) {
                                if (!connected.get()) {
                                    webSocket.send(
                                        JSONObject().put("type", 1).put("invocationId", "1")
                                            .put("target", "Subscribe")
                                            .put("arguments", JSONArray().put(JSONArray(clean)))
                                            .toString() + "\u001e"
                                    )
                                    connected.set(true)
                                    val rtt = System.currentTimeMillis() - handshakeSentAtMs.get()
                                    updateStream { it.copy(hubConnected = true, handshakeRttMs = rtt.coerceAtLeast(0L)) }
                                }
                                return@forEach
                            }
                            // SignalR keep-alive: answer server pings so the one socket stays open.
                            if (message.optInt("type") == 6) {
                                webSocket.send("{\"type\":6}\u001e")
                                return@forEach
                            }
                            if (message.optInt("type") == 1 &&
                                message.optString("target").equals("ReceiveTick", true)) {
                                val args = message.optJSONArray("arguments")
                                val tickJson = args?.optJSONObject(0) ?: return@forEach
                                val now = System.currentTimeMillis()
                                lastHubTickAtMs.set(now)
                                parseTick(tickJson, now)?.let { tick ->
                                    quoteCache[tick.symbol] = tick
                                    recordTick(now)
                                    onTick(tick)
                                }
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closed.complete(Unit)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closed.complete(Unit)
                    }
                })
                val pollJob = launch {
                    while (isActive) {
                        if (!connected.get() ||
                            System.currentTimeMillis() - lastHubTickAtMs.get() >= HUB_FALLBACK_AFTER_MS) {
                            getLatest(clean).forEach(onTick)
                        }
                        delay(1_000L)
                    }
                }
                val handshakeTimeout = launch {
                    delay(7_000L)
                    if (!connected.get()) {
                        socket?.cancel()
                        closed.complete(Unit)
                    }
                }
                closed.await()
                handshakeTimeout.cancel()
                pollJob.cancelAndJoin()
                socket?.cancel()
                updateStream { it.copy(hubConnected = false, reconnects = it.reconnects + 1) }
                // Background resume: 1 s, 2 s, 4 s ... capped at 8 s. The UI keeps the cached
                // prices and the REST fallback keeps them fresh, so nothing flickers meanwhile.
                if (connected.get()) backoffMs = 1_000L
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(8_000L)
            }
        }
    }

    private fun requestLatest(url: String, symbols: List<String>): List<BiquoteTick> {
        val builder = url.toHttpUrl().newBuilder()
        symbols.forEach { builder.addQueryParameter("symbols", it) }
        val raw = executeBody(Request.Builder().url(builder.build()).get().build())
        val receivedAt = System.currentTimeMillis()
        return if (raw.trimStart().startsWith("[")) parseTicks(JSONArray(raw), receivedAt)
        else parseTicks(JSONObject(raw), receivedAt)
    }

    private fun requestCandles(
        baseUrl: String,
        symbol: String,
        interval: String,
        limit: Int,
        direct: Boolean = false
    ): JSONObject {
        val builder = baseUrl.toHttpUrl().newBuilder()
        if (direct) {
            builder.addQueryParameter("interval", interval)
                .addQueryParameter("limit", limit.toString())
        } else {
            builder.addQueryParameter("symbol", symbol)
                .addQueryParameter("interval", interval)
                .addQueryParameter("limit", limit.toString())
        }
        return executeJsonObject(Request.Builder().url(builder.build()).get().build())
    }

    private fun executeJson(request: Request): JSONArray {
        val raw = executeBody(request)
        return JSONArray(raw)
    }

    private fun executeJsonObject(request: Request): JSONObject {
        val raw = executeBody(request)
        return JSONObject(raw)
    }

    private fun executeBody(request: Request): String =
        http.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("Market-data HTTP ${response.code}")
            if (raw.isBlank()) throw IOException("Market-data response is empty")
            raw
        }

    private fun parseTicks(payload: JSONArray, receivedAtMs: Long): List<BiquoteTick> =
        buildList {
            for (i in 0 until payload.length()) {
                val row = payload.optJSONObject(i) ?: continue
                parseTick(row, receivedAtMs)?.let(::add)
            }
        }

    private fun parseTicks(payload: JSONObject, receivedAtMs: Long): List<BiquoteTick> {
        val rows = sequenceOf("items", "data", "quotes", "ticks")
            .mapNotNull { payload.optJSONArray(it) }.firstOrNull()
        if (rows != null) return parseTicks(rows, receivedAtMs)
        if (payload.has("symbol") &&
            sequenceOf("bid", "mid", "price", "last", "lastPrice").any(payload::has)) {
            return listOfNotNull(parseTick(payload, receivedAtMs))
        }
        val out = mutableListOf<BiquoteTick>()
        val keys = payload.keys()
        while (keys.hasNext()) {
            val row = payload.optJSONObject(keys.next()) ?: continue
            parseTick(row, receivedAtMs)?.let(out::add)
        }
        return out
    }

    private fun parseTick(row: JSONObject, receivedAtMs: Long): BiquoteTick? {
        val symbol = runCatching { normalizeSymbol(row.optString("symbol")) }.getOrNull() ?: return null
        val marketState = row.optString("marketState", "open").ifBlank { "open" }
        val closed = marketState.equals("closed", true)
        val rawBid = row.optDouble("bid", Double.NaN)
        val rawAsk = row.optDouble("ask", Double.NaN)
        val hasTwoSidedQuote = rawBid.isFinite() && rawAsk.isFinite() &&
            rawBid > 0.0 && rawAsk >= rawBid
        val lastPrice = sequenceOf("mid", "price", "last", "lastPrice")
            .map { row.optDouble(it, Double.NaN) }
            .firstOrNull { it.isFinite() && it > 0.0 }
        val mid = lastPrice ?: if (hasTwoSidedQuote) (rawBid + rawAsk) / 2.0 else Double.NaN
        if (!mid.isFinite() || mid <= 0.0 || (!hasTwoSidedQuote && !closed)) return null
        val bid = if (hasTwoSidedQuote) rawBid else mid
        val ask = if (hasTwoSidedQuote) rawAsk else mid
        val timestampText = row.optString("timestamp").ifBlank { row.optString("lastQuoteAt").ifBlank { row.optString("time") } }
        val timestamp = parseTimestampMs(timestampText)
        // Provider freshness metadata is authoritative for both REST and SignalR ticks.
        // Receive time is used for local display liveness, never to replace missing provider age.
        // Missing or malformed metadata must never be silently upgraded to a live quote.
        val ageSecondsValue = (row.opt("quoteAgeSeconds") as? Number)?.toDouble()
        val validAge = ageSecondsValue != null && ageSecondsValue.isFinite() && ageSecondsValue >= 0.0
        val ageSeconds = if (validAge) ageSecondsValue!! else 0.0
        val providerStale = row.opt("stale") as? Boolean
        val stale = providerStale != false || !validAge ||
            ageSecondsValue!! >= BiquoteTick.LIVE_WINDOW_MS / 1_000.0 ||
            timestamp <= 0L || !hasTwoSidedQuote
        return BiquoteTick(
            symbol = symbol,
            bid = bid,
            ask = ask,
            mid = mid,
            spread = if (hasTwoSidedQuote) {
                row.optDouble("spread", ask - bid).takeIf { it.isFinite() && it >= 0.0 } ?: (ask - bid)
            } else 0.0,
            timestampMs = timestamp,
            receivedAtMs = receivedAtMs,
            marketState = marketState,
            stale = stale,
            quoteAgeSeconds = ageSeconds,
            dayDiffPercent = row.optDouble("dayDiffPercent", Double.NaN).takeIf { it.isFinite() },
            high = row.optDouble("high", Double.NaN).takeIf { it.isFinite() && it > 0.0 },
            low = row.optDouble("low", Double.NaN).takeIf { it.isFinite() && it > 0.0 },
            direction = row.optString("direction", "FLAT")
        )
    }

    private fun parseTimestampMs(raw: String): Long {
        val value = raw.trim()
        val numeric = value.toLongOrNull()
        if (numeric != null) {
            // Only positive epoch-second timestamps are scaled. Negative/malformed values
            // remain invalid instead of overflowing during multiplication.
            return if (numeric in 1 until 10_000_000_000L) numeric * 1_000L else numeric
        }
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)
    }

    private fun parseCandles(payload: JSONObject, symbol: String, interval: String): List<BiquoteCandle> {
        val bars = payload.optJSONArray("bars") ?: return emptyList()
        return buildList {
            for (i in 0 until bars.length()) {
                val row = bars.optJSONObject(i) ?: continue
                val timestamp = runCatching { Instant.parse(row.optString("openTime")).toEpochMilli() }.getOrDefault(0L)
                val open = row.optDouble("open", Double.NaN)
                val high = row.optDouble("high", Double.NaN)
                val low = row.optDouble("low", Double.NaN)
                val close = row.optDouble("close", Double.NaN)
                if (timestamp <= 0L || listOf(open, high, low, close).any { !it.isFinite() || it <= 0.0 } ||
                    high < maxOf(open, close, low) || low > minOf(open, close)) continue
                add(
                    BiquoteCandle(
                        symbol, interval, timestamp, open, high, low, close,
                        row.optDouble("volume", 0.0).coerceAtLeast(0.0),
                        row.optLong("tickVolume", 0L).coerceAtLeast(0L),
                        row.optBoolean("isOpen", false)
                    )
                )
            }
        }.sortedBy { it.openTimeMs }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://biquote.io"
        private const val QUOTE_CACHE_TTL_MS = 500L
        private const val HUB_FALLBACK_AFTER_MS = 1_500L
        private val quoteCache = ConcurrentHashMap<String, BiquoteTick>()
        private val tickTimes = java.util.concurrent.ConcurrentLinkedDeque<Long>()
        private val _streamStats = kotlinx.coroutines.flow.MutableStateFlow(BiquoteStreamStats())
        val streamStats: kotlinx.coroutines.flow.StateFlow<BiquoteStreamStats> = _streamStats

        internal fun recordTick(nowMs: Long) {
            tickTimes.addLast(nowMs)
            while ((tickTimes.peekFirst() ?: nowMs) < nowMs - 60_000L) tickTimes.pollFirst()
            _streamStats.value = _streamStats.value.copy(lastTickAtMs = nowMs, ticksLast60s = tickTimes.size)
        }

        internal fun updateStream(transform: (BiquoteStreamStats) -> BiquoteStreamStats) {
            _streamStats.value = transform(_streamStats.value)
        }
        val DEFAULT_SYMBOLS = listOf(
            "EURUSD", "XAUUSD", "GBPUSD", "USDJPY", "AUDUSD",
            "BTCUSD", "ETHUSD", "US30", "US100"
        )

        fun normalizeSymbol(raw: String): String {
            var value = raw.trim().uppercase(Locale.ROOT)
            if (value.startsWith("OANDA:")) value = value.removePrefix("OANDA:")
            if (value.startsWith("FX:")) value = value.removePrefix("FX:")
            value = value.replace("/", "").replace(" ", "")
            if (value == "US30USD") value = "US30"
            require(value.matches(Regex("[A-Z0-9._]{1,32}"))) { "Invalid market symbol" }
            return value
        }

        fun normalizeInterval(raw: String): String = when (raw.trim().uppercase(Locale.ROOT)) {
            "M1", "1M", "1" -> "1m"
            "M5", "5M", "5" -> "5m"
            "M15", "15M", "15" -> "15m"
            "M30", "30M", "30" -> "30m"
            "H1", "1H", "60" -> "1h"
            "H4", "4H", "240" -> "4h"
            "D1", "1D", "D" -> "1d"
            // The documented OHLC API supports M1 through D1 only.
            else -> throw IllegalArgumentException("Unsupported candle interval")
        }
    }
}

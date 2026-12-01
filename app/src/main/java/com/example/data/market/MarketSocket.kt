package com.example.data.market

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

const val BIQUOTE_MAX_TICK_AGE_MS = 5_000L
val BIQUOTE_SYMBOLS = listOf(
    // Forex majors
    "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
    // Forex crosses
    "EURGBP", "EURJPY", "EURCHF", "EURAUD", "EURCAD", "GBPEUR", "GBPJPY",
    "GBPCHF", "GBPAUD", "GBPCAD", "AUDJPY", "AUDCHF", "AUDCAD", "CADJPY",
    "CHFJPY", "NZDJPY", "NZDCHF", "NZDCAD", "EURNZD", "GBPNZD", "AUDNZD",
    // Exotics
    "USDNGN", "USDZAR", "USDMXN", "USDTRY", "USDBRL", "USDINR", "USDKES", "USDGHS",
    // Metals
    "XAUUSD", "XAGUSD", "XPTUSD", "XPDUSD",
    // Indices
    "US30", "US100", "US500", "UK100", "DE40", "JP225", "AU200",
    // Energy
    "USOIL", "UKOIL", "NGAS",
    // Crypto
    "BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
)
private val BIQUOTE_TIMEFRAMES_MS = linkedMapOf(
    "M1" to 60_000L, "M5" to 300_000L, "M15" to 900_000L,
    "M30" to 1_800_000L, "H1" to 3_600_000L,
    "H4" to 14_400_000L, "D1" to 86_400_000L
)

data class MarketSocketQuote(val symbol: String, val bid: Double, val ask: Double, val timestampMs: Long) {
    val mid: Double get() = (bid + ask) / 2.0
    val spread: Double get() = ask - bid
}

private fun parseBiquoteTimestamp(value: Any?): Long {
    if (value is Number) {
        val stamp = value.toLong()
        return if (stamp in 1..99_999_999_999L) stamp * 1000L else stamp
    }
    val raw = value?.toString()?.trim().orEmpty()
    if (raw.isBlank()) return 0L
    raw.toLongOrNull()?.let { stamp ->
        return if (stamp in 1..99_999_999_999L) stamp * 1000L else stamp
    }
    val match = Regex("""^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$""")
        .matchEntire(raw) ?: return 0L
    val fraction = match.groupValues[2].padEnd(3, '0').take(3)
    val normalized = "${match.groupValues[1]}.$fraction${match.groupValues[3]}"
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse(normalized)?.time ?: 0L
    }.getOrDefault(0L)
}

internal fun parseBiquoteTick(row: JSONObject, nowMs: Long): MarketSocketQuote? {
    val symbol = row.optString("symbol").ifBlank { row.optString("name") }.trim().uppercase(Locale.ROOT)
    if (symbol !in BIQUOTE_SYMBOLS || row.optBoolean("stale", false) ||
        row.optString("marketState").equals("closed", ignoreCase = true)) return null
    val mid = row.optDouble("mid", Double.NaN)
    val bid = row.optDouble("bid", mid)
    val ask = row.optDouble("ask", mid)
    val timestamp = parseBiquoteTimestamp(
        row.opt("timestamp_ms") ?: row.opt("timestamp") ?: row.opt("lastQuoteAt") ?: row.opt("time")
    )
    val age = nowMs - timestamp
    if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask < bid ||
        timestamp <= 0L || age !in 0..BIQUOTE_MAX_TICK_AGE_MS) return null
    return MarketSocketQuote(symbol, bid, ask, timestamp)
}

/** Direct SignalR client. One connection carries all 56 instruments. */
class MarketSocket {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
    private val wsHttp = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _quotes = MutableStateFlow<Map<String, MarketSocketQuote>>(emptyMap())
    val quotes: StateFlow<Map<String, MarketSocketQuote>> = _quotes.asStateFlow()
    private val _status = MutableStateFlow("DISCONNECTED")
    val status: StateFlow<String> = _status.asStateFlow()
    private val candleLock = Any()
    private val candles = mutableMapOf<Pair<String, String>, ArrayDeque<MarketEngineCandle>>()
    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var connectionJob: Job? = null
    @Volatile private var cleanerJob: Job? = null
    @Volatile private var closed = false

    @Synchronized
    fun connect() {
        if (connectionJob?.isActive == true) return
        closed = false
        _status.value = "CONNECTING"
        cleanerJob = scope.launch {
            while (isActive) {
                delay(250L)
                val now = System.currentTimeMillis()
                val fresh = _quotes.value.filterValues { now - it.timestampMs in 0..BIQUOTE_MAX_TICK_AGE_MS }
                if (fresh != _quotes.value) _quotes.value = fresh
                if (fresh.isEmpty() && _status.value == "LIVE") _status.value = "STALE"
                else if (fresh.isNotEmpty()) _status.value = "LIVE"
            }
        }
        connectionJob = scope.launch { runConnectionLoop() }
    }

    private suspend fun runConnectionLoop() {
        var backoffMs = 1_000L
        while (currentCoroutineContext().isActive && !closed) {
            try {
                val health = withContext(Dispatchers.IO) {
                    requestJson("https://biquote.io/health")
                } as? JSONObject ?: error("BIQUOTE_HEALTH_RESPONSE_INVALID")
                check(health.optString("status").equals("healthy", ignoreCase = true)) {
                    "BIQUOTE_HEALTH_NOT_HEALTHY"
                }
                val redis = health.optJSONObject("redis")?.optBoolean("connected")
                val signalr = health.optJSONObject("signalR")?.optInt("connectionCount")
                Log.i("DestinedFXMarket", "feed health=healthy redis=$redis signalr=$signalr")

                val rest = withContext(Dispatchers.IO) {
                    requestJson(
                        "https://biquote.io/api/latest?" +
                            BIQUOTE_SYMBOLS.joinToString("&") { "symbols=$it" }
                    )
                }
                val restRows = rows(rest)
                var acceptedRest = 0
                restRows.forEach { row ->
                    val tick = parseBiquoteTick(row, System.currentTimeMillis())
                    if (tick != null) {
                        acceptedRest += 1
                        acceptTick(tick)
                    }
                }
                Log.i("DestinedFXMarket", "market source succeeded: BIQUOTE REST fresh=" + acceptedRest + "/" + BIQUOTE_SYMBOLS.size)

                val negotiate = withContext(Dispatchers.IO) {
                    requestJson("https://biquote.io/hubs/tick/negotiate?negotiateVersion=1", method = "POST")
                } as? JSONObject ?: error("BIQUOTE_SIGNALR_NEGOTIATE_INVALID")
                val token = negotiate.optString("connectionToken").ifBlank { negotiate.optString("connectionId") }
                check(token.isNotBlank()) { "BIQUOTE_SIGNALR_CONNECTION_TOKEN_MISSING" }
                _status.value = "CONNECTING"
                openSignalR(token)
                backoffMs = 1_000L
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("DestinedFXMarket", "feed connection error: ${failure.message ?: failure.javaClass.simpleName}")
                _status.value = if (_quotes.value.isEmpty()) "CONNECTION ERROR" else "STALE"
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
            }
        }
    }

    private fun requestJson(url: String, method: String = "GET"): Any {
        val body = if (method == "POST") ByteArray(0).toRequestBody(null) else null
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "DestinedFX/1.0 market-feed")
            .method(method, body).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) {
                "BIQUOTE_HTTP_${response.code} $url ${text.take(300)}"
            }
            require(text.length <= 2_000_000) { "BIQUOTE_RESPONSE_TOO_LARGE" }
            return JSONTokener(text).nextValue()
        }
    }

    private fun rows(payload: Any): List<JSONObject> {
        if (payload is JSONArray) return (0 until payload.length()).mapNotNull { payload.optJSONObject(it) }
        if (payload is JSONObject) {
            listOf("items", "data", "ticks", "quotes", "results").forEach { key ->
                val value = payload.opt(key)
                if (value is JSONArray) return (0 until value.length()).mapNotNull { value.optJSONObject(it) }
                if (value is JSONObject) return value.keys().asSequence().mapNotNull { value.optJSONObject(it) }.toList()
            }
            return payload.keys().asSequence().mapNotNull { payload.optJSONObject(it) }.toList()
        }
        return emptyList()
    }

    private suspend fun openSignalR(token: String) {
        val done = CompletableDeferred<Unit>()
        var pingJob: Job? = null
        val encodedToken = java.net.URLEncoder.encode(token, "UTF-8")
        val request = Request.Builder()
            .url("wss://biquote.io/hubs/tick?id=$encodedToken")
            .header("Origin", "https://biquote.io")
            .build()
        val webSocket = wsHttp.newWebSocket(request, object : WebSocketListener() {
            private var handshakeComplete = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send("""{"protocol":"json","version":1}""" + "\u001e")) {
                    done.completeExceptionally(IllegalStateException("BIQUOTE_SIGNALR_HANDSHAKE_SEND_FAILED"))
                    return
                }
                pingJob = scope.launch {
                    while (isActive) {
                        delay(15_000L)
                        if (!webSocket.send("""{"type":6}""" + "\u001e")) break
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    text.split('\u001e').filter { it.isNotBlank() }.forEach { record ->
                        val message = JSONObject(record)
                        if (!handshakeComplete) {
                            if (message.has("error")) {
                                done.completeExceptionally(
                                    IllegalStateException("BIQUOTE_SIGNALR_HANDSHAKE_FAILED: ${message.optString("error")}")
                                )
                                webSocket.cancel()
                                return
                            }
                            handshakeComplete = true
                            val symbols = JSONArray()
                            BIQUOTE_SYMBOLS.forEach(symbols::put)
                            val invocation = JSONObject()
                                .put("type", 1)
                                .put("invocationId", "1")
                                .put("target", "Subscribe")
                                .put("arguments", JSONArray().put(symbols))
                            check(webSocket.send(invocation.toString() + "\u001e")) {
                                "BIQUOTE_SIGNALR_SUBSCRIBE_SEND_FAILED"
                            }
                            _status.value = if (_quotes.value.isEmpty()) "CONNECTED" else "LIVE"
                            return@forEach
                        }
                        when (message.optInt("type")) {
                            1 -> if (message.optString("target") == "ReceiveTick") {
                                val arguments = message.optJSONArray("arguments") ?: JSONArray()
                                for (index in 0 until arguments.length()) {
                                    val row = arguments.optJSONObject(index) ?: continue
                                    parseBiquoteTick(row, System.currentTimeMillis())?.let(::acceptTick)
                                }
                            }
                            3 -> if (message.has("error")) {
                                done.completeExceptionally(
                                    IllegalStateException("BIQUOTE_SIGNALR_INVOKE_FAILED: ${message.optString("error")}")
                                )
                                webSocket.cancel()
                                return
                            }
                            7 -> {
                                done.completeExceptionally(
                                    IllegalStateException("BIQUOTE_SIGNALR_CLOSED: ${message.optString("error")}")
                                )
                                webSocket.cancel()
                                return
                            }
                        }
                    }
                } catch (failure: Exception) {
                    done.completeExceptionally(failure)
                    webSocket.cancel()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                pingJob?.cancel()
                done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                pingJob?.cancel()
                done.completeExceptionally(t)
            }
        })
        activeSocket = webSocket
        try {
            done.await()
        } finally {
            pingJob?.cancel()
            if (activeSocket === webSocket) activeSocket = null
            webSocket.cancel()
        }
    }

    private fun acceptTick(quote: MarketSocketQuote) {
        NativeMarketCore.rememberQuote(quote)
        synchronized(candleLock) {
            BIQUOTE_TIMEFRAMES_MS.forEach { (timeframe, duration) ->
                val key = quote.symbol to timeframe
                val bucket = quote.timestampMs - (quote.timestampMs % duration)
                val series = candles.getOrPut(key) { ArrayDeque() }
                val last = series.peekLast()
                if (last == null || last.timestampMs != bucket) {
                    series.addLast(MarketEngineCandle(
                        timestampMs = bucket, open = quote.mid, high = quote.mid,
                        low = quote.mid, close = quote.mid, volume = 0.0, complete = false
                    ))
                    while (series.size > 500) series.removeFirst()
                } else {
                    series.removeLast()
                    series.addLast(last.copy(
                        high = maxOf(last.high, quote.mid), low = minOf(last.low, quote.mid), close = quote.mid
                    ))
                }
            }
        }
        _quotes.value = _quotes.value + (quote.symbol to quote)
        _status.value = "LIVE"
    }

    fun snapshot(symbol: String, timeframe: String): MarketEngineSnapshot? {
        val cleanSymbol = symbol.trim().uppercase(Locale.ROOT)
        val cleanTimeframe = timeframe.trim().uppercase(Locale.ROOT)
        if (cleanSymbol !in BIQUOTE_SYMBOLS || cleanTimeframe !in BIQUOTE_TIMEFRAMES_MS) return null
        val quote = _quotes.value[cleanSymbol] ?: return null
        val nativeQuote = NativeMarketCore.cachedQuote(cleanSymbol)
            ?.takeIf { it.timestampMs >= quote.timestampMs }
        val cachedQuote = nativeQuote?.let {
            MarketSocketQuote(cleanSymbol, it.bid, it.ask, it.timestampMs)
        } ?: quote
        val nowMs = System.currentTimeMillis()
        val ageMs = nowMs - cachedQuote.timestampMs
        if (ageMs !in 0..BIQUOTE_MAX_TICK_AGE_MS) return null
        val quoteIdentity = "$cleanSymbol|$cleanTimeframe|${cachedQuote.timestampMs}|" +
            "${java.lang.Double.toHexString(cachedQuote.bid)}|${java.lang.Double.toHexString(cachedQuote.ask)}"
        val quoteId = java.security.MessageDigest.getInstance("SHA-256")
            .digest(quoteIdentity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val series = synchronized(candleLock) { candles[cleanSymbol to cleanTimeframe]?.toList().orEmpty() }
        val recent = series.takeLast(20)
        val closes = series.map { it.close }
        val nativeFeatures = NativeMarketCore.fastFeatures(series)
        return MarketEngineSnapshot(
            symbol = cleanSymbol, timeframe = cleanTimeframe,
            bid = cachedQuote.bid, ask = cachedQuote.ask, mid = cachedQuote.mid, markPrice = cachedQuote.mid,
            spread = cachedQuote.spread, timestampMs = cachedQuote.timestampMs, ageMs = ageMs,
            source = "BIQUOTE", quoteId = quoteId, brokerSynced = false, candles = series,
            support = recent.minOfOrNull { it.low },
            resistance = recent.maxOfOrNull { it.high },
            ema20 = nativeFeatures?.ema20 ?: calculateEma(closes, 20),
            rsi14 = nativeFeatures?.rsi14 ?: calculateRsi(closes, 14),
            tickSize = when {
                cleanSymbol == "XAUUSD" || cleanSymbol == "XAGUSD" -> 0.01
                cleanSymbol.endsWith("JPY") -> 0.001
                else -> 0.00001
            },
            observedAtMs = nowMs
        )
    }

    private fun calculateEma(values: List<Double>, period: Int): Double? {
        if (values.size < period) return null
        val alpha = 2.0 / (period + 1.0)
        var ema = values.take(period).average()
        values.drop(period).forEach { ema = alpha * it + (1.0 - alpha) * ema }
        return ema
    }

    private fun calculateRsi(values: List<Double>, period: Int): Double? {
        if (values.size <= period) return null
        val changes = values.zipWithNext { left, right -> right - left }.takeLast(period)
        val gains = changes.sumOf { maxOf(it, 0.0) } / period
        val losses = changes.sumOf { maxOf(-it, 0.0) } / period
        return if (losses == 0.0) {
            if (gains > 0.0) 100.0 else 50.0
        } else 100.0 - (100.0 / (1.0 + gains / losses))
    }

    fun close() {
        closed = true
        connectionJob?.cancel()
        cleanerJob?.cancel()
        activeSocket?.close(1000, "Analyzer closed")
        activeSocket = null
        scope.cancel()
        _quotes.value = emptyMap()
        _status.value = "DISCONNECTED"
        http.dispatcher.executorService.shutdown()
        wsHttp.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        wsHttp.connectionPool.evictAll()
    }
}

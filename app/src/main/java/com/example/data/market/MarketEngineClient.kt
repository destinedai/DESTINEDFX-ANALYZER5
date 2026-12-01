package com.example.data.market

import com.example.BuildConfig
import com.example.security.SecretsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MarketEngineCandle(
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val complete: Boolean
)

data class MarketEngineSnapshot(
    val symbol: String,
    val timeframe: String,
    val bid: Double,
    val ask: Double,
    val mid: Double,
    val markPrice: Double,
    val spread: Double,
    val timestampMs: Long,
    val ageMs: Long,
    val source: String,
    val quoteId: String,
    val candles: List<MarketEngineCandle>,
    val support: Double?,
    val resistance: Double?,
    val ema20: Double?,
    val rsi14: Double?,
    val tickSize: Double,
    val observedAtMs: Long = System.currentTimeMillis()
) {
    val isLive: Boolean get() = ageMs in 0..5_000L &&
        System.currentTimeMillis() - observedAtMs in 0..5_000L
}

data class MarketEngineVerdict(
    val symbol: String,
    val timeframe: String,
    val direction: String,
    val state: String,
    val confidenceScore: Int,
    val entry: Double?,
    val stopLoss: Double?,
    val takeProfit: Double?,
    val takeProfit2: Double?,
    val rewardToRisk: Double?,
    val reason: String,
    val evidence: List<String>,
    val priceUsed: Double,
    val chartPrice: Double,
    val timestampMs: Long,
    val analyzedAtMs: Long,
    val tickAgeMs: Long,
    val executable: Boolean,
    val quoteId: String = "",
    val strategyId: String = "smc-confluence-1.0.0"
)

internal val byQuoteAnalyzerSymbols = setOf(
    "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
    "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
    "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
    "XAUUSD", "XAGUSD",
    "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
)

data class CalibrationProgress(
    val symbol: String,
    val completedBars: Int,
    val minimumBars: Int,
    val minimumDirectionalTrades: Int,
    val minimumWilsonLowerBound: Int,
    val longTrades: Int,
    val shortTrades: Int,
    val longWilsonLowerBound: Int,
    val shortWilsonLowerBound: Int,
    val calibratedDirections: Set<String>,
    val backtestStatus: String
) {
    val progressPercent: Int get() {
        val bars = (completedBars.toFloat() / minimumBars.coerceAtLeast(1)).coerceIn(0f, 1f)
        val trades = (maxOf(longTrades, shortTrades).toFloat() /
            minimumDirectionalTrades.coerceAtLeast(1)).coerceIn(0f, 1f)
        val bound = (maxOf(longWilsonLowerBound, shortWilsonLowerBound).toFloat() /
            minimumWilsonLowerBound.coerceAtLeast(1)).coerceIn(0f, 1f)
        return (minOf(bars, trades, bound) * 100f).toInt()
    }
}

internal fun parseCalibrationProgress(json: JSONObject): CalibrationProgress? {
    val symbol = json.optString("symbol").uppercase(Locale.ROOT)
    if (symbol !in setOf("EURUSD", "XAUUSD", "BTCUSD")) return null
    val directions = json.optJSONObject("by_direction") ?: JSONObject()
    val long = directions.optJSONObject("LONG") ?: JSONObject()
    val short = directions.optJSONObject("SHORT") ?: JSONObject()
    val calibrated = json.optJSONArray("calibrated_directions") ?: JSONArray()
    val calibratedSet = buildSet {
        for (i in 0 until calibrated.length()) {
            calibrated.optString(i).uppercase(Locale.ROOT).takeIf { it in setOf("LONG", "SHORT") }?.let(::add)
        }
    }
    return CalibrationProgress(
        symbol = symbol,
        completedBars = json.optInt("completed_bars", 0).coerceAtLeast(0),
        minimumBars = json.optInt("minimum_bars_for_backtest", 80).coerceAtLeast(1),
        minimumDirectionalTrades = json.optInt("minimum_directional_trades", 20).coerceAtLeast(1),
        minimumWilsonLowerBound = json.optInt("minimum_calibrated_confidence", 70).coerceIn(1, 100),
        longTrades = long.optInt("trades", 0).coerceAtLeast(0),
        shortTrades = short.optInt("trades", 0).coerceAtLeast(0),
        longWilsonLowerBound = long.optInt("confidence_score", 0).coerceIn(0, 100),
        shortWilsonLowerBound = short.optInt("confidence_score", 0).coerceIn(0, 100),
        calibratedDirections = calibratedSet,
        backtestStatus = json.optString("backtest_status", "INSUFFICIENT_HISTORY").take(64)
    )
}

internal fun parseMarketEngineSnapshot(

    json: JSONObject,
    observedAtMs: Long = System.currentTimeMillis()
): MarketEngineSnapshot? {
    if (json.optString("type") != "market" || json.optString("status") != "LIVE" ||
        !json.optBoolean("source_hidden", false)) return null
    val symbol = json.optString("symbol").uppercase(Locale.ROOT)
    val timeframe = json.optString("timeframe").uppercase(Locale.ROOT)
    if (symbol !in byQuoteAnalyzerSymbols ||
        timeframe !in setOf("M1", "M2", "M5", "M15", "M30", "H1", "H4", "D1")) return null
    val bid = json.optDouble("bid", Double.NaN)
    val ask = json.optDouble("ask", Double.NaN)
    val mid = json.optDouble("mid", Double.NaN)
    val mark = json.optDouble("mark_price", Double.NaN)
    val timestamp = json.optLong("timestamp_ms", 0L)
    val age = json.optLong("age_ms", Long.MAX_VALUE)
    val tickSize = json.optDouble("tick_size", Double.NaN)
    val source = json.optString("source")
    val quoteId = json.optString("quote_id")
    if (!bid.isFinite() || !ask.isFinite() || !mid.isFinite() || !mark.isFinite() ||
        bid <= 0.0 || ask < bid || mid <= 0.0 || timestamp <= 0L ||
        age !in 0..5_000L || source != "BIQUOTE" ||
        !quoteId.matches(Regex("[0-9a-f]{64}")) || !tickSize.isFinite() || tickSize <= 0.0) return null
    val rows = json.optJSONArray("candles") ?: JSONArray()
    val candles = buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val candle = MarketEngineCandle(
                timestampMs = row.optLong("timestamp_ms", 0L),
                open = row.optDouble("open", Double.NaN),
                high = row.optDouble("high", Double.NaN),
                low = row.optDouble("low", Double.NaN),
                close = row.optDouble("close", Double.NaN),
                volume = row.optDouble("volume", 0.0),
                complete = row.optBoolean("complete", false)
            )
            if (candle.timestampMs > 0L &&
                listOf(candle.open, candle.high, candle.low, candle.close, candle.volume).all { it.isFinite() } &&
                minOf(candle.open, candle.high, candle.low, candle.close) > 0.0 &&
                candle.high >= maxOf(candle.open, candle.close, candle.low) &&
                candle.low <= minOf(candle.open, candle.close, candle.high) && candle.volume >= 0.0) {
                add(candle)
            }
        }
    }
    return MarketEngineSnapshot(
        symbol = symbol, timeframe = timeframe, bid = bid, ask = ask, mid = mid,
        markPrice = mark, spread = json.optDouble("spread", ask - bid),
        timestampMs = timestamp, ageMs = age, source = source, quoteId = quoteId,
        candles = candles, support = json.optDouble("support", Double.NaN).takeIf { it.isFinite() && it > 0 },
        resistance = json.optDouble("resistance", Double.NaN).takeIf { it.isFinite() && it > 0 },
        ema20 = json.optDouble("ema20", Double.NaN).takeIf { it.isFinite() && it > 0 },
        rsi14 = json.optDouble("rsi14", Double.NaN).takeIf { it.isFinite() && it in 0.0..100.0 },
        tickSize = tickSize, observedAtMs = observedAtMs
    )
}

internal fun parseMarketEngineVerdict(json: JSONObject): MarketEngineVerdict? {
    val symbol = json.optString("symbol").uppercase(Locale.ROOT)
    val timeframe = json.optString("timeframe").uppercase(Locale.ROOT)
    if (symbol !in byQuoteAnalyzerSymbols ||
        timeframe !in setOf("M1", "M2", "M5", "M15", "M30", "H1", "H4", "D1")) return null
    val direction = json.optString("direction", "WAIT").uppercase(Locale.ROOT)
    if (direction !in setOf("LONG", "SHORT", "WAIT")) return null
    val priceUsed = json.optDouble("price_used", Double.NaN)
    val chartPrice = json.optDouble("chart_price", Double.NaN)
    val tickAge = json.optLong("tick_age_ms", Long.MAX_VALUE)
    val timestamp = json.optLong("timestamp_ms", 0L)
    val quoteId = json.optString("quote_id")
    val strategyId = json.optString("strategy_id")
    if (!priceUsed.isFinite() || priceUsed <= 0.0 || !chartPrice.isFinite() ||
        chartPrice != priceUsed || tickAge !in 0..5_000L || timestamp <= 0L ||
        json.optString("quote_source") != "BIQUOTE" ||
        !quoteId.matches(Regex("[0-9a-f]{64}")) || strategyId.isBlank()) return null
    val evidenceJson = json.optJSONArray("evidence") ?: JSONArray()
    val evidence = buildList {
        for (index in 0 until evidenceJson.length()) {
            evidenceJson.optString(index).takeIf { it.isNotBlank() }?.let(::add)
        }
    }
    return MarketEngineVerdict(
        symbol = symbol, timeframe = timeframe, direction = direction,
        state = json.optString("state", "WAIT"),
        confidenceScore = json.optInt("confidence_score", 0).coerceIn(0, 100),
        entry = json.optDouble("entry", Double.NaN).takeIf { it.isFinite() && it > 0 },
        stopLoss = json.optDouble("stop_loss", Double.NaN).takeIf { it.isFinite() && it > 0 },
        takeProfit = json.optDouble("take_profit", Double.NaN).takeIf { it.isFinite() && it > 0 },
        takeProfit2 = json.optDouble("take_profit_2", Double.NaN).takeIf { it.isFinite() && it > 0 },
        rewardToRisk = json.optDouble("reward_to_risk", Double.NaN).takeIf { it.isFinite() && it > 0 },
        reason = json.optString("reason", "No confirmed setup").take(180),
        evidence = evidence, priceUsed = priceUsed, chartPrice = chartPrice,
        timestampMs = timestamp,
        analyzedAtMs = json.optLong("analyzed_at_ms", 0L), tickAgeMs = tickAge,
        executable = json.optBoolean("executable", true),
        quoteId = quoteId,
        strategyId = strategyId
    )
}

/** App-side transport to the user's Bridge. No upstream venue URLs or credentials live here. */
class MarketEngineClient(private val secrets: SecretsManager) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
    private val wsHttp = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val _snapshot = MutableStateFlow<MarketEngineSnapshot?>(null)
    val snapshot: StateFlow<MarketEngineSnapshot?> = _snapshot.asStateFlow()
    private val _status = MutableStateFlow("DISCONNECTED")
    val status: StateFlow<String> = _status.asStateFlow()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var activeKey: String = ""

    private fun serviceOrigin(): String {
        val saved = secrets.getMarketEngineServiceUrl().trim().trimEnd('/')
        val configured = BuildConfig.MARKET_ENGINE_SERVICE_URL.trim().takeUnless {
            it.isBlank() || it == "__CONFIGURATION_REQUIRED__"
        }.orEmpty()
        val raw = saved.ifBlank { configured }.trim().trimEnd('/')
        val uri = runCatching { URI(raw) }.getOrNull()
        require(uri != null && uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.query == null && uri.fragment == null &&
            uri.path.orEmpty().isBlank()) { "MARKET_ENGINE_NOT_CONFIGURED" }
        return raw
    }

    @Synchronized
    fun connect(symbol: String, timeframe: String) {
        val cleanSymbol = symbol.trim().uppercase(Locale.ROOT)
        val cleanTimeframe = timeframe.trim().uppercase(Locale.ROOT)
        val key = "$cleanSymbol|$cleanTimeframe"
        if (activeKey == key && socket != null) return
        disconnect()
        activeKey = key
        _snapshot.value = null
        _status.value = "CONNECTING"
        val origin = runCatching { serviceOrigin() }.getOrElse {
            _status.value = "SERVICE NOT CONFIGURED"
            return
        }
        val encodedSymbol = java.net.URLEncoder.encode(cleanSymbol, "UTF-8")
        val encodedTimeframe = java.net.URLEncoder.encode(cleanTimeframe, "UTF-8")
        val wsOrigin = origin.replaceFirst("https://", "wss://")
        val request = Request.Builder()
            .url("$wsOrigin/v1/market/stream?symbol=$encodedSymbol&timeframe=$encodedTimeframe")
            .header("Accept", "application/json")
            .header("X-Tunnel-Skip-AntiPhishing-Page", "true")
            .apply { secrets.getOrCreateSessionId("analyzer_session").takeIf { it.isNotBlank() }?.let { header("X-DestinedFX-Session", it) } }
            .apply {
                val accessId = secrets.getCloudflareAccessClientId()
                val accessSecret = secrets.getCloudflareAccessClientSecret()
                if (accessId.isNotBlank() && accessSecret.isNotBlank()) {
                    header("CF-Access-Client-Id", accessId)
                    header("CF-Access-Client-Secret", accessSecret)
                }
            }
            .build()
        socket = wsHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (activeKey == key) _status.value = "CONNECTED"
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeKey != key) return
                runCatching {
                    val json = JSONObject(text)
                    val parsed = parseMarketEngineSnapshot(json)
                    if (parsed != null) {
                        _snapshot.value = parsed
                        _status.value = "LIVE"
                    } else if (json.optString("type") == "heartbeat") {
                        if (json.optLong("age_ms", Long.MAX_VALUE) > 5_000L) {
                            _status.value = "STALE"
                        }
                    }
                }.onFailure { _status.value = "DATA INVALID" }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Market JSON is UTF-8 text; binary frames are ignored.
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeKey == key) {
                    socket = null
                    _status.value = "DISCONNECTED"
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeKey == key) {
                    socket = null
                    _status.value = "CONNECTION ERROR"
                }
            }
        })
    }

    suspend fun analyze(snapshot: MarketEngineSnapshot, strategyId: String): MarketEngineVerdict =
        withContext(Dispatchers.IO) {
            require(snapshot.source == "BIQUOTE" && snapshot.isLive) {
                "STALE - ByQuote tick is older than five seconds. No analysis requested."
            }
            require(strategyId.isNotBlank() && strategyId.length <= 64) { "INVALID_STRATEGY" }
            val origin = serviceOrigin()
            val payload = JSONObject()
                .put("request_id", UUID.randomUUID().toString())
                .put("symbol", snapshot.symbol)
                .put("timeframe", snapshot.timeframe)
                .put("strategy_id", strategyId)
                .put("quote_id", snapshot.quoteId)
                .put("quote_bid", snapshot.bid)
                .put("quote_ask", snapshot.ask)
                .put("quote_timestamp_ms", snapshot.timestampMs)
            val request = Request.Builder()
                .url("$origin/v1/market/analyze")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .apply { secrets.getOrCreateSessionId("analyzer_session").takeIf { it.isNotBlank() }?.let { header("X-DestinedFX-Session", it) } }
                .apply {
                    val accessId = secrets.getCloudflareAccessClientId()
                    val accessSecret = secrets.getCloudflareAccessClientSecret()
                    if (accessId.isNotBlank() && accessSecret.isNotBlank()) {
                        header("CF-Access-Client-Id", accessId)
                        header("CF-Access-Client-Secret", accessSecret)
                    }
                }
                .post(payload.toString().toRequestBody(jsonType))
                .build()
            val fastAnalysisHttp = http.newBuilder()
                .callTimeout(900, TimeUnit.MILLISECONDS)
                .build()
            fastAnalysisHttp.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                check(response.isSuccessful) { "ANALYSIS_HTTP_" + response.code }
                val verdict = parseMarketEngineVerdict(JSONObject(body))
                    ?: throw IllegalStateException("ANALYSIS_RESPONSE_INVALID")
                check(verdict.symbol == snapshot.symbol && verdict.timeframe == snapshot.timeframe &&
                    verdict.strategyId == strategyId && verdict.quoteId == snapshot.quoteId &&
                    verdict.timestampMs == snapshot.timestampMs &&
                    verdict.priceUsed == snapshot.mid && verdict.chartPrice == snapshot.mid) {
                    "ANALYSIS_BYQUOTE_TICK_MISMATCH"
                }
                verdict
            }
        }

    /** Public aggregate calibration only; never reads or forwards any Bot pairing token. */
    suspend fun calibrationStatus(symbol: String): CalibrationProgress =
        withContext(Dispatchers.IO) {
            val clean = symbol.trim().uppercase(Locale.ROOT)
            require(clean in setOf("EURUSD", "XAUUSD", "BTCUSD")) {
                "CALIBRATION_NOT_COLLECTED_FOR_SYMBOL"
            }
            val origin = serviceOrigin()
            val request = Request.Builder()
                .url("$origin/v1/market/calibration-status?symbol=$clean")
                .header("Accept", "application/json")
                .apply { secrets.getOrCreateSessionId("analyzer_session").takeIf { it.isNotBlank() }?.let { header("X-DestinedFX-Session", it) } }
                .apply {
                    val accessId = secrets.getCloudflareAccessClientId()
                    val accessSecret = secrets.getCloudflareAccessClientSecret()
                    if (accessId.isNotBlank() && accessSecret.isNotBlank()) {
                        header("CF-Access-Client-Id", accessId)
                        header("CF-Access-Client-Secret", accessSecret)
                    }
                }
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                check(response.isSuccessful) { "CALIBRATION_HTTP_" + response.code }
                parseCalibrationProgress(JSONObject(body))
                    ?: throw IllegalStateException("CALIBRATION_RESPONSE_INVALID")
            }
        }

    @Synchronized
    fun disconnect() {
        activeKey = ""
        socket?.close(1000, "screen closed")
        socket = null
        _snapshot.value = null
        _status.value = "DISCONNECTED"
    }

    fun close() {
        disconnect()
        http.dispatcher.executorService.shutdown()
        wsHttp.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        wsHttp.connectionPool.evictAll()
    }
}

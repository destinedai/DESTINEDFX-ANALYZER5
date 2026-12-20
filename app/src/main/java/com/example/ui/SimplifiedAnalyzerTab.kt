package com.example.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.MarketTicker
import com.example.ui.theme.CardBorder
import com.example.ui.theme.ChartBackground
import com.example.ui.theme.ChartGrid
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.MT5Blue
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.sqrt

private val analyzerTimeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1", "MN")

private data class ChartDrawing(
    val type: String,
    val start: Offset,
    val end: Offset,
)

private val analyzerPairs = listOf(
    "EURUSD", "GBPUSD", "USDJPY", "XAUUSD", "BTCUSD", "ETHUSD", "AUDUSD", "US30", "US100"
)

internal fun analyzerHigherTimeframe(timeframe: String): String = when (timeframe.uppercase(Locale.ROOT)) {
    "M1" -> "M5"
    "M5" -> "M15"
    "M15" -> "M30"
    "M30" -> "H1"
    "H1" -> "H4"
    "H4" -> "D1"
    "D1" -> "W1"
    "W1" -> "MN"
    "MN" -> "MN"
    else -> "H1"
}

/**
 * Active FX sessions from the real UTC clock: Sydney 21-06, Tokyo 00-09, London 07-16,
 * New York 12-21. FX/metals close Fri 21:00 UTC to Sun 21:00 UTC; crypto trades 24/7.
 */
internal fun analyzerSession(nowMs: Long, symbol: String = ""): String {
    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = nowMs }
    val hour = cal.get(Calendar.HOUR_OF_DAY)
    val day = cal.get(Calendar.DAY_OF_WEEK)
    val crypto = symbol.startsWith("BTC", true) || symbol.startsWith("ETH", true)
    val weekendClosed = day == Calendar.SATURDAY ||
        (day == Calendar.FRIDAY && hour >= 21) ||
        (day == Calendar.SUNDAY && hour < 21)
    if (weekendClosed) return if (crypto) "Crypto 24/7" else "Closed (weekend)"
    val active = buildList {
        if (hour >= 21 || hour < 6) add("Sydney")
        if (hour < 9) add("Tokyo")
        if (hour in 7..15) add("London")
        if (hour in 12..20) add("New York")
    }
    return active.joinToString(" + ").ifEmpty { "Off-session" }
}

internal fun mergeAnalyzerBars(existing: List<AnalyzerBar>, fresh: List<AnalyzerBar>): List<AnalyzerBar> {
    if (fresh.isEmpty()) return existing
    val byKey = LinkedHashMap<String, AnalyzerBar>(existing.size + fresh.size)
    existing.forEach { byKey["${it.timeframe}:${it.timestampMs}"] = it }
    fresh.forEach { byKey["${it.timeframe}:${it.timestampMs}"] = it }
    return byKey.values.sortedBy { it.timestampMs }
}

private fun analyzerDigits(symbol: String): Int = when {
    symbol.contains("JPY", true) -> 3
    symbol.startsWith("XAU", true) -> 2
    symbol.startsWith("BTC", true) || symbol.startsWith("ETH", true) -> 2
    symbol in setOf("US30", "US100") -> 1
    else -> 5
}

private fun analyzerPipSize(symbol: String): Double = when {
    symbol.contains("JPY", true) -> 0.01
    symbol.startsWith("XAU", true) -> 0.1
    symbol.startsWith("XAG", true) -> 0.01
    symbol in setOf("US30", "US100") -> 1.0
    symbol.startsWith("BTC", true) || symbol.startsWith("ETH", true) -> 1.0
    else -> 0.0001
}

internal fun formatAnalyzerTerminalPrice(value: Double, digits: Int): String =
    String.format(Locale.US, "%.${digits.coerceIn(0, 12)}f", value)

private fun analyzerFormat(value: Double?, symbol: String): String =
    value?.takeIf { it.isFinite() && it > 0.0 }?.let { formatAnalyzerTerminalPrice(it, analyzerDigits(symbol)) } ?: "—"

private fun analyzerIsLive(ticker: MarketTicker?, nowMs: Long): Boolean =
    ticker != null && ticker.isLive && ticker.price.isFinite() && ticker.price > 0.0 &&
        nowMs - ticker.lastUpdateMillis in -3_000L..20_000L

private fun analyzerMarketState(ticker: MarketTicker?): String =
    ticker?.marketState?.lowercase(Locale.ROOT).orEmpty()

/**
 * One public-feed quote for a plain symbol such as XAUUSD. The public map uses canonical
 * slash names, so both forms are tried. A broker quote never enters this lookup.
 */
private fun analyzerPublicQuote(map: Map<String, MarketTicker>, symbol: String): MarketTicker? {
    val plain = symbol.uppercase(Locale.ROOT).replace("/", "")
    val slash = if (plain.length >= 6) plain.take(3) + "/" + plain.substring(3) else plain
    return map[plain] ?: map[slash] ?: map.entries.firstOrNull {
        it.key.uppercase(Locale.ROOT).replace("/", "") == plain
    }?.value
}

internal data class AnalyzerPlan(
    val signal: String,
    val bias: String,
    val currentPrice: Double?,
    val entry: Double?,
    val stopLoss: Double?,
    val takeProfit1: Double?,
    val takeProfit2: Double?,
    val rewardRisk: String,
    val confidence: Int,
    val lines: List<String>,
    val reason: String,
    val planReason: String = reason,
)

/** Builds the analyser plan from real math only. No setup means WAIT with the reason. */
internal fun buildAnalyzerPlan(insight: MT5AnalyzerInsight, symbol: String, price: Double?): AnalyzerPlan {
    val digits = analyzerDigits(symbol)
    val entry = price?.takeIf { it.isFinite() && it > 0.0 }
    val signal = when {
        entry == null -> "WAIT"
        insight.trend == "BUY" || insight.trend == "SELL" -> insight.trend
        else -> "WAIT"
    }
    // A WAIT still gets reference levels so the screen is not just a confidence number.
    // They are labelled REFERENCE and cannot be traded until the signal is actionable.
    val referenceLong = insight.trend != "SELL"
    val atr = insight.atr?.takeIf { it.isFinite() && it > 0.0 }
    val fallbackRisk = entry?.let { px -> (px * 0.005).coerceAtLeast(0.0000001) }
    val stop = insight.stopLoss?.takeIf { it.isFinite() && it > 0.0 }
        ?: entry?.let { px ->
            val distance = atr?.times(1.5) ?: fallbackRisk ?: 0.0
            if (referenceLong) px - distance else px + distance
        }?.takeIf { it.isFinite() && it > 0.0 }
    val risk = if (entry != null && stop != null) kotlin.math.abs(entry - stop) else null
    val validRisk = risk?.takeIf { it.isFinite() && it > 0.0 }
    val tp1 = if (entry != null && validRisk != null) {
        if (!referenceLong) entry - validRisk else entry + validRisk
    } else null
    val tp2 = if (entry != null && validRisk != null) {
        if (!referenceLong) entry - validRisk * 2.0 else entry + validRisk * 2.0
    } else null
    val rr = if (validRisk != null && tp2 != null && entry != null) {
        String.format(Locale.US, "1 : %.1f", kotlin.math.abs(tp2 - entry) / validRisk)
    } else "—"

    val ema20 = insight.ema20
    val ema50 = insight.ema50
    val rsi = insight.rsi
    val macd = insight.macd
    val macdSignal = insight.macdSignal
    val lines = buildList {
        if (entry != null && ema20 != null && ema50 != null) {
            val above = entry > ema20 && ema20 > ema50
            val below = entry < ema20 && ema20 < ema50
            add(
                when {
                    above -> "Price ${formatAnalyzerTerminalPrice(entry, digits)} is above EMA20 " +
                        "${analyzerFormat(ema20, symbol)} and EMA50 ${analyzerFormat(ema50, symbol)}."
                    below -> "Price ${formatAnalyzerTerminalPrice(entry, digits)} is below EMA20 " +
                        "${analyzerFormat(ema20, symbol)} and EMA50 ${analyzerFormat(ema50, symbol)}."
                    else -> "Price ${formatAnalyzerTerminalPrice(entry, digits)} is between EMA20 " +
                        "${analyzerFormat(ema20, symbol)} and EMA50 ${analyzerFormat(ema50, symbol)}."
                }
            )
        } else {
            add("Not enough completed bars for the EMA trend yet.")
        }
        if (rsi != null && macd != null && macdSignal != null) {
            val bias = when {
                rsi >= 60.0 -> "strong"
                rsi >= 53.0 -> "bullish"
                rsi <= 40.0 -> "weak"
                rsi <= 47.0 -> "bearish"
                else -> "flat"
            }
            add(
                "RSI is ${String.format(Locale.US, "%.1f", rsi)} ($bias). MACD is " +
                    (if (macd - macdSignal >= 0.0) "above its signal line." else "below its signal line.")
            )
        } else {
            add("RSI and MACD are not ready on this timeframe.")
        }
        add("Higher timeframe ${insight.higherTimeframe}: structure ${insight.structure}, market ${insight.marketState}.")
        if (signal == "WAIT") {
            add("No clear setup: ${insight.reason}")
            if (entry != null && stop != null && validRisk != null) {
                add(
                    "Reference levels only (NOT a trade): Entry ${analyzerFormat(entry, symbol)}, SL ${analyzerFormat(stop, symbol)}, " +
                        "TP1 ${analyzerFormat(tp1, symbol)}, TP2 ${analyzerFormat(tp2, symbol)} (R:R $rr). " +
                        "These are shown so you can see the math. Do not trade them while the blocker above is active."
                )
            }
        } else {
            add(
                "Support ${analyzerFormat(insight.support, symbol)}, resistance " +
                    "${analyzerFormat(insight.resistance, symbol)}. Stop goes beyond the swing " +
                    (if (signal == "BUY") "low." else "high.")
            )
        }
        if (signal != "WAIT") {
            add(
                "Entry ${analyzerFormat(entry, symbol)}, SL ${analyzerFormat(stop, symbol)}, " +
                    "TP1 ${analyzerFormat(tp1, symbol)}, TP2 ${analyzerFormat(tp2, symbol)} (R:R $rr)."
            )
        }
    }

    val planReason = when {
        signal != "WAIT" -> insight.reason
        entry == null -> "NO TRADE — WAIT [BLOCKER: no live price]: Analyzer has no fresh live price for $symbol, so no entry can be taken. Insight trend was ${insight.trend} at confidence ${insight.confidence}%. Wait for a live price, then tap again. ${insight.reason}"
        stop == null || validRisk == null -> "NO TRADE — WAIT [BLOCKER: no valid stop]: Trend was ${insight.trend} at confidence ${insight.confidence}%, but no valid stop-loss could be built from structure/ATR for $symbol. Without a valid stop there is no trade. ${insight.reason}"
        insight.trend == "NEUTRAL" -> insight.reason
        else -> insight.reason
    }
    return AnalyzerPlan(
        signal = signal,
        bias = when (insight.trend) {
            "BUY" -> "BULLISH"
            "SELL" -> "BEARISH"
            else -> "NEUTRAL"
        },
        currentPrice = entry,
        entry = entry,
        stopLoss = stop,
        takeProfit1 = tp1,
        takeProfit2 = tp2,
        rewardRisk = rr,
        // The score is real for a rejected setup too, so a WAIT never shows a blind 0%.
        confidence = insight.confidence,
        lines = lines,
        reason = insight.reason,
        planReason = planReason,
    )
}

// ---------------------------------------------------------------------------------------------
// Saved analysis storage: phone storage only, JSON, no network.
// ---------------------------------------------------------------------------------------------

private const val ANALYZER_CACHE_PREFS = "destinedfx_analyzer_cache"
private const val ANALYZER_CACHE_KEY = "last"

internal data class CachedAnalyzer(
    val symbol: String,
    val timeframe: String,
    val plan: AnalyzerPlan,
    val savedAtMs: Long,
)

internal fun saveAnalyzerCache(context: Context, plan: AnalyzerPlan, symbol: String, timeframe: String, price: Double?, savedAtMs: Long) {
    val payload = JSONObject()
        .put("symbol", symbol)
        .put("timeframe", timeframe)
        .put("saved_at", savedAtMs)
        .put("signal", plan.signal)
        .put("bias", plan.bias)
        .put("current_price", plan.currentPrice ?: price ?: 0.0)
        .put("entry", plan.entry ?: 0.0)
        .put("sl", plan.stopLoss ?: 0.0)
        .put("tp1", plan.takeProfit1 ?: 0.0)
        .put("tp2", plan.takeProfit2 ?: 0.0)
        .put("rr", plan.rewardRisk)
        .put("confidence", plan.confidence)
        .put("reason", plan.reason)
        .put("plan_reason", plan.planReason)
        .put("lines", JSONArray(plan.lines))
    context.getSharedPreferences(ANALYZER_CACHE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(ANALYZER_CACHE_KEY, payload.toString()).apply()
}

internal fun loadAnalyzerCache(context: Context): CachedAnalyzer? {
    val raw = context.getSharedPreferences(ANALYZER_CACHE_PREFS, Context.MODE_PRIVATE)
        .getString(ANALYZER_CACHE_KEY, null) ?: return null
    return runCatching {
        val item = JSONObject(raw)
        val symbol = item.optString("symbol").ifBlank { return null }
        val timeframe = item.optString("timeframe").ifBlank { return null }
        val entry = item.optDouble("entry", 0.0).takeIf { it > 0.0 }
        if (entry == null) return null
        val linesArray = item.optJSONArray("lines")
        val lines = (0 until (linesArray?.length() ?: 0)).mapNotNull { linesArray?.optString(it) }
        CachedAnalyzer(
            symbol = symbol,
            timeframe = timeframe,
            plan = AnalyzerPlan(
                signal = item.optString("signal", "WAIT"),
                bias = item.optString("bias", "NEUTRAL"),
                currentPrice = item.optDouble("current_price", entry).takeIf { it > 0.0 } ?: entry,
                entry = entry,
                stopLoss = item.optDouble("sl", 0.0).takeIf { it > 0.0 },
                takeProfit1 = item.optDouble("tp1", 0.0).takeIf { it > 0.0 },
                takeProfit2 = item.optDouble("tp2", 0.0).takeIf { it > 0.0 },
                rewardRisk = item.optString("rr", "—"),
                confidence = item.optInt("confidence", 0),
                lines = lines,
                reason = item.optString("reason"),
                planReason = item.optString("plan_reason", item.optString("reason")),
            ),
            savedAtMs = item.optLong("saved_at", 0L),
        )
    }.getOrNull()
}

private const val SAVED_ANALYSES_PREFS = "destinedfx_saved_analyses"
private const val SAVED_ANALYSES_KEY = "items"

internal data class SavedAnalysis(
    val id: String,
    val symbol: String,
    val timeframe: String,
    val signal: String,
    val currentPrice: Double,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit1: Double,
    val takeProfit2: Double,
    val rewardRisk: String,
    val confidence: Int,
    val reason: String,
    val createdAtMs: Long,
)

internal fun loadSavedAnalyses(context: Context): List<SavedAnalysis> {
    val raw = context.getSharedPreferences(SAVED_ANALYSES_PREFS, Context.MODE_PRIVATE)
        .getString(SAVED_ANALYSES_KEY, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            SavedAnalysis(
                id = item.optString("id"),
                symbol = item.optString("symbol"),
                timeframe = item.optString("timeframe"),
                signal = item.optString("signal"),
                currentPrice = item.optDouble("current_price", item.optDouble("entry", 0.0)),
                entry = item.optDouble("entry", 0.0),
                stopLoss = item.optDouble("sl", 0.0),
                takeProfit1 = item.optDouble("tp1", 0.0),
                takeProfit2 = item.optDouble("tp2", 0.0),
                rewardRisk = item.optString("rr"),
                confidence = item.optInt("confidence", 0),
                reason = item.optString("reason"),
                createdAtMs = item.optLong("created", 0L),
            )
        }
    }.getOrDefault(emptyList())
}

internal fun persistSavedAnalyses(context: Context, items: List<SavedAnalysis>) {
    val array = JSONArray()
    items.forEach { item ->
        array.put(
            JSONObject()
                .put("id", item.id)
                .put("symbol", item.symbol)
                .put("timeframe", item.timeframe)
                .put("signal", item.signal)
                .put("current_price", item.currentPrice)
                .put("entry", item.entry)
                .put("sl", item.stopLoss)
                .put("tp1", item.takeProfit1)
                .put("tp2", item.takeProfit2)
                .put("rr", item.rewardRisk)
                .put("confidence", item.confidence)
                .put("reason", item.reason)
                .put("created", item.createdAtMs)
        )
    }
    context.getSharedPreferences(SAVED_ANALYSES_PREFS, Context.MODE_PRIVATE)
        .edit().putString(SAVED_ANALYSES_KEY, array.toString()).apply()
}

private fun savedAnalysisTime(millis: Long): String =
    SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(Date(millis))

// ---------------------------------------------------------------------------------------------
// Analyzer screen
// ---------------------------------------------------------------------------------------------

@Composable
fun SimplifiedAnalyzerTab(
    viewModel: DestinedFXViewModel,
    onExportAnalysis: () -> Unit = {},
    onOpenLogin: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Broker MT5 quote first when logged in, public live feed otherwise. Both flow
    // through viewModel.tickers so Analyzer, Quotes and Trade use the same price.
    val marketTickers by viewModel.tickers.collectAsStateWithLifecycle()
    val analyzerBroker by viewModel.selectedAnalyzerMt5BrokerBrand.collectAsStateWithLifecycle()
    val analyzerMode by viewModel.selectedAnalyzerMt5Mode.collectAsStateWithLifecycle()
    val mt5Snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val livePairs = remember(mt5Snapshot) {
        (mt5Snapshot?.brokerQuotes.orEmpty().map { it.symbol } + analyzerPairs)
            .filter { it.isNotBlank() }.distinct()
    }

    val selectedPair by viewModel.selectedTicker.collectAsStateWithLifecycle()
    val topTimeframe by viewModel.selectedTimeframe.collectAsStateWithLifecycle()
    val cachedAnalyzer = remember { loadAnalyzerCache(context) }
    // A tap on a Quotes row selects the pair here, and the chart loads that pair.
    var symbol by remember {
        mutableStateOf(cachedAnalyzer?.symbol ?: selectedPair.replace("/", "").uppercase(Locale.ROOT))
    }
    var timeframe by remember { mutableStateOf(cachedAnalyzer?.timeframe ?: topTimeframe) }
    var bars by remember { mutableStateOf<List<AnalyzerBar>>(emptyList()) }
    var plan by remember { mutableStateOf(cachedAnalyzer?.plan) }
    var cacheShownAtMs by remember { mutableStateOf(cachedAnalyzer?.savedAtMs ?: 0L) }
    LaunchedEffect(selectedPair) {
        val pair = selectedPair.replace("/", "").uppercase(Locale.ROOT)
        if (pair.isNotBlank() && pair != symbol) {
            symbol = pair
            plan = null
        }
    }
    LaunchedEffect(topTimeframe) {
        if (topTimeframe != timeframe) {
            timeframe = topTimeframe
            plan = null
        }
    }
    var analyzing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var savedItems by remember { mutableStateOf(loadSavedAnalyses(context)) }
    var openSaved by remember { mutableStateOf<SavedAnalysis?>(null) }
    var ticketSide by remember { mutableStateOf("") }
    var ticketVolume by remember { mutableStateOf("0.01") }
    var ticketSl by remember { mutableStateOf("") }
    var ticketTp by remember { mutableStateOf("") }
    var ticketSending by remember { mutableStateOf(false) }
    var ticketError by remember { mutableStateOf<String?>(null) }
    var chartStyle by remember { mutableStateOf("CANDLE") }
    var indicators by remember { mutableStateOf(setOf("MA20")) }
    val executionAvailable = viewModel.analyzerExecutionAvailable()

    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val ticker = analyzerPublicQuote(marketTickers, symbol)
    val live = analyzerIsLive(ticker, nowMs)
    val bid = ticker?.bid?.takeIf { it.isFinite() && it > 0.0 }
    val ask = ticker?.ask?.takeIf { it.isFinite() && it > 0.0 }
    val mid = when {
        bid != null && ask != null -> (bid + ask) / 2.0
        ticker?.price?.let { it.isFinite() && it > 0.0 } == true -> ticker!!.price
        else -> null
    }
    val displayedPrice = mid ?: bid ?: ask
    val marketClosed = analyzerMarketState(ticker) == "closed"
    val higher = analyzerHigherTimeframe(timeframe)
    var waitingSinceMs by remember { mutableStateOf(0L) }
    LaunchedEffect(live, bars.size, displayedPrice) {
        if (live && bars.isNotEmpty() && displayedPrice != null) waitingSinceMs = 0L
        else if (waitingSinceMs == 0L) waitingSinceMs = System.currentTimeMillis()
    }
    val profile = "${analyzerBroker}_${analyzerMode}"
    val secretPresent = if (viewModel.isPreview) false else
        viewModel.app.secretsManager.getManagedMT5AccountLogin(profile).isNotBlank()
    val bridgeConfigured = if (viewModel.isPreview) false else
        viewModel.app.secretsManager.getManagedMT5ServiceUrl().isNotBlank()
    val feedReason = when {
        bridgeConfigured.not() -> "Bridge offline"
        secretPresent.not() -> "No secret for $analyzerBroker $analyzerMode"
        mt5Snapshot == null -> "Bridge offline"
        mt5Snapshot?.terminalOnline != true -> "Terminal not running"
        else -> "Bridge offline"
    }
    val showFeedReason = !live || bars.isEmpty() || displayedPrice == null
    val waitingTooLong = waitingSinceMs > 0L && nowMs - waitingSinceMs > 10_000L

    LaunchedEffect(symbol, timeframe) {
        bars = emptyList()
        while (true) {
            val primary = viewModel.ensureChartCandles(symbol, timeframe)
            val higherBars = if (higher != timeframe) viewModel.ensureChartCandles(symbol, higher) else emptyList()
            val fresh = primary.filter { it.complete }.map {
                AnalyzerBar(timeframe, it.timestamp, it.open, it.high, it.low, it.close, true)
            } + higherBars.filter { it.complete }.map {
                AnalyzerBar(higher, it.timestamp, it.open, it.high, it.low, it.close, true)
            }
            if (fresh.isNotEmpty()) bars = mergeAnalyzerBars(bars, fresh).takeLast(600)
            delay(15_000L)
        }
    }

    fun analyzeNow() {
        if (analyzing) return
        analyzing = true
        message = null
        scope.launch {
            val started = SystemClock.uptimeMillis()
            try {
                val price = displayedPrice
                if (price == null || marketClosed) {
                    val insight = MT5AnalyzerMath.analyze(null, bars, timeframe)
                    plan = buildAnalyzerPlan(insight, symbol, null)
                    saveAnalyzerCache(context, plan!!, symbol, timeframe, price, System.currentTimeMillis())
                    message = if (marketClosed) "Market is closed. The last real price is shown." else
                        "Waiting for live feed..."
                } else {
                    var readyBars = bars
                    if (readyBars.isEmpty()) {
                        val primary = viewModel.ensureChartCandles(symbol, timeframe)
                        val higherBars = if (higher != timeframe) viewModel.ensureChartCandles(symbol, higher) else emptyList()
                        readyBars = primary.filter { it.complete }.map {
                            AnalyzerBar(timeframe, it.timestamp, it.open, it.high, it.low, it.close, true)
                        } + higherBars.filter { it.complete }.map {
                            AnalyzerBar(higher, it.timestamp, it.open, it.high, it.low, it.close, true)
                        }
                        if (readyBars.isNotEmpty()) bars = mergeAnalyzerBars(bars, readyBars).takeLast(600)
                    }
                    val insight = withContext(Dispatchers.Default) {
                        MT5AnalyzerMath.analyze(price, readyBars, timeframe)
                    }
                    plan = buildAnalyzerPlan(insight, symbol, price)
                    saveAnalyzerCache(context, plan!!, symbol, timeframe, price, System.currentTimeMillis())
                }
                com.example.autobot.AutoBotRuntime.timing(
                    "Analyzer $symbol $timeframe",
                    SystemClock.uptimeMillis() - started,
                    com.example.autobot.AutoBotRuntime.WARM_BUDGET_MS,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = "Analysis could not run: ${failure.message ?: "unknown error"}"
            } finally {
                analyzing = false
            }
        }
    }

    // Live data must produce a decision without a second tap. Run once per
    // symbol/timeframe when a fresh quote and completed bars exist.
    var autoRanKey by remember { mutableStateOf("") }
    LaunchedEffect(symbol, timeframe, live, bars.size, displayedPrice, marketClosed) {
        val key = "$symbol|$timeframe"
        if (live && !marketClosed && bars.size >= 21 && plan == null && !analyzing && autoRanKey != key) {
            autoRanKey = key
            analyzeNow()
        }
    }

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("mt5_analyzer"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Pair selector
        Column(
            Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp))
                .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("BROKER", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = {
                        bars = emptyList()
                        plan = null
                        message = "Reconnecting to $analyzerBroker $analyzerMode..."
                        viewModel.refreshMarketData(symbol, timeframe)
                        scope.launch {
                            delay(1_500L)
                            message = if (live) "Reconnect requested. Live feed refreshed." else feedReason
                        }
                    },
                    modifier = Modifier.testTag("analyzer_reconnect"),
                ) { Text("REFRESH / RECONNECT", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black) }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("FBS", "DERIV", "HFM", "EXNESS", "XS").forEach { brand ->
                    val active = brand == analyzerBroker
                    Text(
                        brand,
                        color = if (active) TextPrimary else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.Black else FontWeight.Medium,
                        modifier = Modifier
                            .background(if (active) MT5Blue else DarkSurfaceVariant, RoundedCornerShape(4.dp))
                            .clickable {
                                if (brand != analyzerBroker) {
                                    viewModel.selectAnalyzerMt5AccountProfile(brand, analyzerMode)
                                    bars = emptyList()
                                    plan = null
                                    message = "Broker changed to $brand $analyzerMode. Reloading feed."
                                    viewModel.refreshMarketData(symbol, timeframe)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("analyzer_broker_$brand")
                    )
                }
                listOf("DEMO", "LIVE").forEach { mode ->
                    val active = mode == analyzerMode
                    Text(
                        mode,
                        color = if (active) TextPrimary else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.Black else FontWeight.Medium,
                        modifier = Modifier
                            .background(if (active) (if (mode == "LIVE") LossRed else MT5Blue) else DarkSurfaceVariant, RoundedCornerShape(4.dp))
                            .clickable {
                                if (mode != analyzerMode) {
                                    viewModel.selectAnalyzerMt5AccountProfile(analyzerBroker, mode)
                                    bars = emptyList()
                                    plan = null
                                    message = "Mode changed to $mode. Reloading feed."
                                    viewModel.refreshMarketData(symbol, timeframe)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("analyzer_mode_$mode")
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("PAIR", "PAIRE", "PAR"), color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(1f))
                Box(Modifier.size(6.dp).background(if (live) ProfitGreen else WarningAmber, CircleShape))
                Spacer(Modifier.width(5.dp))
                Text(
                    when {
                        marketClosed -> tr("Market Closed", "Marché fermé", "Mercado cerrado")
                        live -> tr("LIVE", "LIVE", "LIVE")
                        displayedPrice != null -> tr("Waiting for tick", "Attente d'un tick", "Esperando tick")
                        else -> tr("Waiting for live feed...", "Attente du flux...", "Esperando datos...")
                    },
                    color = when {
                        marketClosed -> TextMuted
                        live -> ProfitGreen
                        else -> WarningAmber
                    },
                    fontSize = 10.sp, fontWeight = FontWeight.Bold
                )
            }
            if (showFeedReason && waitingTooLong) {
                Text(
                    feedReason,
                    color = LossRed,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag("analyzer_feed_reason"),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                livePairs.forEach { pair ->
                    val active = pair == symbol
                    Text(
                        pair,
                        color = if (active) TextPrimary else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Black else FontWeight.Medium,
                        modifier = Modifier
                            .background(if (active) MT5Blue else DarkSurfaceVariant, RoundedCornerShape(4.dp))
                            .clickable {
                                if (pair != symbol) {
                                    symbol = pair
                                    plan = null
                                    viewModel.selectTicker(
                                        if (pair.matches(Regex("[A-Z]{6}"))) pair.take(3) + "/" + pair.substring(3) else pair
                                    )
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("analyzer_pair_$pair")
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                analyzerTimeframes.forEach { tf ->
                    val active = tf == timeframe
                    Text(
                        tf,
                        color = if (active) TextPrimary else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier
                            .background(if (active) MT5Blue else DarkSurfaceVariant, RoundedCornerShape(4.dp))
                            .clickable { if (tf != timeframe) { timeframe = tf; plan = null; viewModel.selectTimeframe(tf) } }
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                            .testTag("analyzer_tf_$tf")
                    )
                }
            }
            // Live public price
            Text(tr("CURRENT PRICE", "PRIX ACTUEL", "PRECIO ACTUAL"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    displayedPrice?.let { formatQuotePrice(it, symbol) } ?: "—",
                    color = if (live) TextPrimary else TextSecondary,
                    fontSize = 26.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.testTag("analyzer_live_price")
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(tr("Bid", "Achat", "Compra") + " ${bid?.let { formatQuotePrice(it, symbol) } ?: "—"}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Ask", "Vente", "Venta") + " ${ask?.let { formatQuotePrice(it, symbol) } ?: "—"}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "Spread " + (if (bid != null && ask != null) String.format(Locale.US, "%.1f", (ask - bid) / analyzerPipSize(symbol)) else "—"),
                    color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
            }
            if (!live) {
                val lastAt = ticker?.lastUpdateMillis?.takeIf { it > 0L }
                    ?: cacheShownAtMs.takeIf { it > 0L }
                Text(
                    "Last price" + (lastAt?.let { " • " + SimpleDateFormat("dd MMM HH:mm:ss", Locale.US).format(Date(it)) } ?: "") +
                        " — refreshing silently",
                    color = WarningAmber, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.testTag("analyzer_stale_price"),
                )
            }
        }

        // 2. Big ANALYZE button
        Button(
            onClick = { analyzeNow() },
            enabled = !analyzing,
            modifier = Modifier.fillMaxWidth().height(56.dp).testTag("analyzer_analyze_button"),
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground)
        ) {
            if (analyzing) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = DarkBackground)
                Spacer(Modifier.width(8.dp))
                Text(tr("ANALYZING...", "ANALYSE...", "ANALIZANDO..."), fontWeight = FontWeight.Black)
            } else {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(tr("ANALYZE", "ANALYSER", "ANALIZAR"), fontWeight = FontWeight.Black, fontSize = 16.sp)
            }
        }

        message?.let { Text(it, color = WarningAmber, fontSize = 11.sp) }

        // 3. Result
        plan?.let { result ->
            val signalColor = when (result.signal) {
                "BUY" -> MT5Blue
                "SELL" -> LossRed
                else -> TextSecondary
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, CardBorder, RoundedCornerShape(6.dp))
                    .testTag("analyzer_result_card")
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (result.signal == "WAIT") tr("NO TRADE", "PAS DE TRADE", "SIN OPERACIÓN") else result.signal,
                            color = signalColor, fontSize = 26.sp, fontWeight = FontWeight.Black,
                            modifier = Modifier.testTag("analyzer_signal"))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            (if (result.signal == "WAIT") "WAIT · " else "") + "$symbol · $timeframe",
                            color = TextSecondary, fontSize = 12.sp
                        )
                        Spacer(Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            Text("BIAS", color = TextMuted, fontSize = 9.sp)
                            Text(result.bias, color = when (result.bias) {
                                "BULLISH" -> ProfitGreen
                                "BEARISH" -> LossRed
                                else -> WarningAmber
                            }, fontSize = 12.sp, fontWeight = FontWeight.Black,
                                modifier = Modifier.testTag("analyzer_bias"))
                            Text(tr("CONFIDENCE", "CONFIANCE", "CONFIANZA"), color = TextMuted, fontSize = 9.sp)
                            Text("${result.confidence}%", color = TextPrimary, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("analyzer_confidence"))
                        }
                    }
                    if (result.signal == "WAIT") {
                        Text(
                            tr("REFERENCE LEVELS — NOT AN ORDER", "NIVEAUX DE RÉFÉRENCE — PAS UN ORDRE", "NIVELES DE REFERENCIA — NO ES UNA ORDEN"),
                            color = WarningAmber,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Row(Modifier.fillMaxWidth()) {
                        AnalyzerLevel(tr("CURRENT PRICE", "PRIX ACTUEL", "PRECIO ACTUAL"),
                            analyzerFormat(result.currentPrice, symbol), TextPrimary, Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AnalyzerLevel(if (result.signal == "WAIT") tr("ENTRY (REF)", "ENTRÉE (RÉF)", "ENTRADA (REF)") else tr("ENTRY", "ENTRÉE", "ENTRADA"),
                            analyzerFormat(result.entry, symbol), TextPrimary, Modifier.weight(1f))
                        AnalyzerLevel(if (result.signal == "WAIT") "SL (REF)" else "SL",
                            analyzerFormat(result.stopLoss, symbol), LossRed, Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AnalyzerLevel(if (result.signal == "WAIT") "TP1 (REF)" else "TP1",
                            analyzerFormat(result.takeProfit1, symbol), ProfitGreen, Modifier.weight(1f))
                        AnalyzerLevel(if (result.signal == "WAIT") "TP2 (REF)" else "TP2",
                            analyzerFormat(result.takeProfit2, symbol), ProfitGreen, Modifier.weight(1f))
                        AnalyzerLevel(if (result.signal == "WAIT") "R:R (REF)" else "R:R",
                            result.rewardRisk, ElectricCyan, Modifier.weight(1f))
                    }
                    if (result.signal == "WAIT") {
                        Text(result.planReason, color = LossRed, fontSize = 11.sp, lineHeight = 15.sp,
                            modifier = Modifier.testTag("analyzer_blocker_reason"))
                        Text(tr("Reference levels show the math from current price and ATR. They are not tradeable until the blocker above clears.", "Les niveaux de référence viennent du prix actuel et de l'ATR. Ils ne sont pas négociables tant que le blocage reste actif.", "Los niveles de referencia usan el precio actual y el ATR. No son operables mientras el bloqueo siga activo."), color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp)
                    }
                    Text(tr("REASON", "RAISON", "RAZÓN"), color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                    Text(result.reason, color = TextSecondary, fontSize = 11.sp, lineHeight = 15.sp,
                        modifier = Modifier.testTag("analyzer_reason"))
                    Text(tr("WHY", "POURQUOI", "POR QUÉ"), color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                    result.lines.take(5).forEach { line ->
                        Text("• $line", color = TextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                ticketSide = "BUY"
                                ticketVolume = "0.01"
                                ticketSl = analyzerFormat(result.stopLoss, symbol)
                                ticketTp = analyzerFormat(result.takeProfit1, symbol)
                                ticketError = null
                            },
                            enabled = result.signal != "WAIT" && executionAvailable && !ticketSending,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("analyzer_buy_ticket"),
                            colors = ButtonDefaults.buttonColors(containerColor = MT5Blue, contentColor = TextPrimary)
                        ) { Text(tr("BUY", "ACHETER", "COMPRAR"), fontWeight = FontWeight.Black) }
                        Button(
                            onClick = {
                                ticketSide = "SELL"
                                ticketVolume = "0.01"
                                ticketSl = analyzerFormat(result.stopLoss, symbol)
                                ticketTp = analyzerFormat(result.takeProfit1, symbol)
                                ticketError = null
                            },
                            enabled = result.signal != "WAIT" && executionAvailable && !ticketSending,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("analyzer_sell_ticket"),
                            colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = TextPrimary)
                        ) { Text(tr("SELL", "VENDRE", "VENDER"), fontWeight = FontWeight.Black) }
                    }
                    val referenceSide = if (result.entry != null && result.stopLoss != null &&
                        result.stopLoss!! < result.entry!!
                    ) "BUY" else "SELL"
                    Button(
                        onClick = {
                            ticketSide = referenceSide
                            ticketVolume = "0.01"
                            ticketSl = analyzerFormat(result.stopLoss, symbol)
                            ticketTp = analyzerFormat(result.takeProfit1, symbol)
                            ticketError = null
                        },
                        enabled = result.entry != null && result.stopLoss != null &&
                            result.takeProfit1 != null && !ticketSending,
                        modifier = Modifier.fillMaxWidth().height(42.dp)
                            .testTag("analyzer_use_reference_ticket"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DarkSurfaceVariant,
                            contentColor = ElectricCyan,
                        ),
                    ) {
                        Text(
                            tr("USE REFERENCE AS TRADE", "UTILISER LA RÉFÉRENCE", "USAR REFERENCIA"),
                            fontWeight = FontWeight.Black,
                            fontSize = 11.sp,
                        )
                    }
                    if (!executionAvailable) {
                        Text(
                            tr(
                                "Login to MT5 to enable the order ticket. No order is sent without a verified account.",
                                "Connectez-vous à MT5 pour activer le ticket. Aucun ordre sans compte vérifié.",
                                "Inicia sesión en MT5 para activar la orden. Sin cuenta verificada no se envía nada.",
                            ),
                            color = WarningAmber, fontSize = 9.sp, lineHeight = 13.sp,
                        )
                    }
                    Button(
                        onClick = {
                            val record = SavedAnalysis(
                                id = java.util.UUID.randomUUID().toString(),
                                symbol = symbol,
                                timeframe = timeframe,
                                signal = result.signal,
                                currentPrice = result.currentPrice ?: displayedPrice ?: 0.0,
                                entry = result.entry ?: displayedPrice ?: 0.0,
                                stopLoss = result.stopLoss ?: 0.0,
                                takeProfit1 = result.takeProfit1 ?: 0.0,
                                takeProfit2 = result.takeProfit2 ?: 0.0,
                                rewardRisk = result.rewardRisk,
                                confidence = result.confidence,
                                reason = result.planReason + " | " + result.lines.joinToString(" | "),
                                createdAtMs = System.currentTimeMillis(),
                            )
                            savedItems = (listOf(record) + savedItems).take(100)
                            persistSavedAnalyses(context, savedItems)
                            message = "Analysis saved on this phone."
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp).testTag("analyzer_save_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = MT5Blue, contentColor = TextPrimary)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr("SAVE ANALYSIS", "ENREGISTRER L'ANALYSE", "GUARDAR ANÁLISIS"), fontWeight = FontWeight.Black)
                    }
                }
            }
        }

        // 4. Chart controls and chart from the same broker-first bars
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("CANDLE", "LINE", "BARS").forEach { style ->
                FilterChip(
                    selected = chartStyle == style,
                    onClick = { chartStyle = style },
                    label = { Text(tr(when (style) { "CANDLE" -> "CANDLES"; "BARS" -> "BARS"; else -> "LINE" }, when (style) { "CANDLE" -> "BOUGIES"; "BARS" -> "BARRES"; else -> "LIGNE" }, when (style) { "CANDLE" -> "VELAS"; "BARS" -> "BARRAS"; else -> "LÍNEA" }), fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                    modifier = Modifier.testTag("chart_style_$style")
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("MA20", "MA50", "BOLLINGER", "RSI14", "MACD", "STOCH").forEach { name ->
                FilterChip(
                    selected = name in indicators,
                    onClick = {
                        indicators = if (name in indicators) indicators - name else indicators + name
                    },
                    label = { Text(name, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                    modifier = Modifier.testTag("indicator_$name")
                )
            }
        }
        Box(
            Modifier.fillMaxWidth().height(220.dp).background(ChartBackground, RoundedCornerShape(6.dp))
                .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).testTag("mt5_chart")
        ) {
            AnalyzerCandlestickChart(
                candles = bars,
                symbol = symbol,
                timeframe = timeframe,
                livePrice = displayedPrice,
                levels = plan,
                chartStyle = chartStyle,
                overlays = indicators,
                modifier = Modifier.fillMaxSize()
            )
            Text(
                "$symbol, $timeframe · " + tr(when (chartStyle) { "CANDLE" -> "CANDLES"; "BARS" -> "BARS"; else -> "LINE" }, when (chartStyle) { "CANDLE" -> "BOUGIES"; "BARS" -> "BARRES"; else -> "LIGNE" }, when (chartStyle) { "CANDLE" -> "VELAS"; "BARS" -> "BARRAS"; else -> "LÍNEA" }), color = TextSecondary, fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
            )
        }
        if (indicators.isNotEmpty()) {
            AnalyzerIndicatorPanel(bars, indicators)
        }

        // 5. Saved analysis list
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkSurface),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier.fillMaxWidth().testTag("analyzer_saved_list")
        ) {
            Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("SAVED ANALYSIS", "ANALYSES ENREGISTRÉES", "ANÁLISIS GUARDADOS") + " (${savedItems.size})", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black)
                if (savedItems.isEmpty()) {
                    Text(tr("No saved analysis yet. Press ANALYZE, then SAVE ANALYSIS.", "Aucune analyse. Appuyez sur ANALYSER puis ENREGISTRER.", "Sin análisis. Pulsa ANALIZAR y GUARDAR."), color = TextSecondary, fontSize = 11.sp)
                } else {
                    savedItems.forEach { item ->
                        Row(
                            Modifier.fillMaxWidth().clickable { openSaved = item }
                                .padding(vertical = 4.dp).testTag("saved_analysis_${item.id}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                item.signal,
                                color = when (item.signal) {
                                    "BUY" -> MT5Blue
                                    "SELL" -> LossRed
                                    else -> TextSecondary
                                },
                                fontSize = 12.sp, fontWeight = FontWeight.Black, modifier = Modifier.width(46.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text("${item.symbol} · ${item.timeframe}", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(savedAnalysisTime(item.createdAtMs), color = TextMuted, fontSize = 9.sp)
                            }
                            IconButton(
                                onClick = {
                                    savedItems = savedItems.filterNot { it.id == item.id }
                                    persistSavedAnalyses(context, savedItems)
                                },
                                modifier = Modifier.testTag("saved_analysis_delete_${item.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = LossRed, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    openSaved?.let { item ->
        AlertDialog(
            onDismissRequest = { openSaved = null },
            confirmButton = { TextButton(onClick = { openSaved = null }) { Text(tr("CLOSE", "FERMER", "CERRAR")) } },
            title = { Text("${item.symbol} · ${item.timeframe} · ${item.signal}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr("Current price", "Prix actuel", "Precio actual") + " ${analyzerFormat(item.currentPrice, item.symbol)}", fontSize = 12.sp)
                    Text(tr("Entry", "Entrée", "Entrada") + " ${analyzerFormat(item.entry, item.symbol)}", fontSize = 12.sp)
                    Text("SL ${analyzerFormat(item.stopLoss, item.symbol)}", fontSize = 12.sp)
                    Text("TP1 ${analyzerFormat(item.takeProfit1, item.symbol)}", fontSize = 12.sp)
                    Text("TP2 ${analyzerFormat(item.takeProfit2, item.symbol)}", fontSize = 12.sp)
                    Text("R:R ${item.rewardRisk} · " + tr("Confidence", "Confiance", "Confianza") + " ${item.confidence}%", fontSize = 12.sp)
                    Text(savedAnalysisTime(item.createdAtMs), fontSize = 11.sp)
                    Text(item.reason.replace(" | ", "\n"), fontSize = 11.sp)
                }
            }
        )
    }

    if (ticketSide.isNotBlank()) {
        val entry = displayedPrice
        val sl = ticketSl.trim().toDoubleOrNull()
        val tp = ticketTp.trim().toDoubleOrNull()
        val volume = ticketVolume.trim().toDoubleOrNull()
        val risk = if (entry != null && sl != null) abs(entry - sl) else null
        val reward = if (entry != null && tp != null) abs(tp - entry) else null
        val rr = if (risk != null && reward != null && risk > 0.0) reward / risk else null
        val valid = entry != null && sl != null && tp != null && volume != null &&
            volume > 0.0 && sl > 0.0 && tp > 0.0 &&
            if (ticketSide == "BUY") sl < entry && entry < tp else tp < entry && entry < sl
        AlertDialog(
            onDismissRequest = { if (!ticketSending) ticketSide = "" },
            title = { Text("${ticketSide} $symbol · $timeframe", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr("Market execution. The Bridge checks the exact MT5 quote, SL/TP, margin and risk before sending.", "Exécution au marché. Le Bridge vérifie la cotation MT5, le SL/TP, la marge et le risque.", "Ejecución a mercado. El Bridge verifica la cotización MT5, SL/TP, margen y riesgo."),
                        fontSize = 10.sp, color = TextSecondary, lineHeight = 14.sp)
                    Text("Entry: ${entry?.let { analyzerFormat(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    OutlinedTextField(
                        value = ticketVolume,
                        onValueChange = { ticketVolume = it },
                        label = { Text(tr("Volume / lot", "Volume / lot", "Volumen / lote")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().testTag("ticket_volume")
                    )
                    OutlinedTextField(
                        value = ticketSl,
                        onValueChange = { ticketSl = it },
                        label = { Text(tr("Stop Loss", "Stop Loss", "Stop Loss")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().testTag("ticket_sl")
                    )
                    OutlinedTextField(
                        value = ticketTp,
                        onValueChange = { ticketTp = it },
                        label = { Text(tr("Take Profit", "Take Profit", "Take Profit")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().testTag("ticket_tp")
                    )
                    Text(tr("Risk / reward", "Risque / rendement", "Riesgo / beneficio") + ": ${rr?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Pending orders (Buy Limit, Sell Limit, Buy Stop, Sell Stop, Stop Limit) are on the Trade tab board.", "Les ordres en attente sont dans l'onglet Trade.", "Las órdenes pendientes están en la pestaña Trade."),
                        fontSize = 9.sp, color = WarningAmber, lineHeight = 13.sp)
                    ticketError?.let { Text(it, color = LossRed, fontSize = 10.sp, lineHeight = 14.sp) }
                    if (!valid) {
                        Text(tr("Enter a positive lot and put SL/TP on the correct side of the current price.", "Entrez un lot positif et placez SL/TP du bon côté du prix.", "Introduce un lote positivo y coloca SL/TP del lado correcto."),
                            color = WarningAmber, fontSize = 9.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = valid && !ticketSending && executionAvailable,
                    onClick = {
                        if (!valid || entry == null || sl == null || tp == null || volume == null) return@TextButton
                        scope.launch {
                            ticketSending = true
                            ticketError = null
                            try {
                                val result = viewModel.placeAnalyzerMarketOrder(symbol, ticketSide, volume, sl, tp)
                                message = result
                                ticketSide = ""
                            } catch (failure: Exception) {
                                ticketError = failure.message ?: "Order failed"
                            } finally {
                                ticketSending = false
                            }
                        }
                    }
                ) { Text(if (ticketSending) "SENDING..." else "CONFIRM & SEND") }
            },
            dismissButton = {
                TextButton(enabled = !ticketSending, onClick = { ticketSide = "" }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) }
            }
        )
    }
}

@Composable
private fun AnalyzerLevel(label: String, value: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Column(modifier.background(DarkSurfaceVariant, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 5.dp)) {
        Text(label, color = TextMuted, fontSize = 9.sp)
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

private fun smaSeries(values: List<Double>, period: Int): List<Double?> {
    if (period <= 0) return values.map { null }
    var sum = 0.0
    return values.indices.map { index ->
        sum += values[index]
        if (index >= period) sum -= values[index - period]
        if (index >= period - 1) sum / period else null
    }
}

private fun bollingerSeries(values: List<Double>, period: Int, multiplier: Double): List<Pair<Double?, Double?>> {
    val means = smaSeries(values, period)
    return values.indices.map { index ->
        val mean = means[index]
        if (mean == null || index < period - 1) null to null
        else {
            val slice = values.subList(index - period + 1, index + 1)
            val variance = slice.sumOf { (it - mean) * (it - mean) } / period
            val deviation = sqrt(variance)
            (mean + multiplier * deviation) to (mean - multiplier * deviation)
        }
    }
}

private fun rsiLast(values: List<Double>, period: Int = 14): Double? {
    if (values.size <= period) return null
    var gain = 0.0
    var loss = 0.0
    for (index in 1..period) {
        val delta = values[index] - values[index - 1]
        if (delta >= 0.0) gain += delta else loss -= delta
    }
    var averageGain = gain / period
    var averageLoss = loss / period
    for (index in period + 1 until values.size) {
        val delta = values[index] - values[index - 1]
        averageGain = (averageGain * (period - 1) + maxOf(delta, 0.0)) / period
        averageLoss = (averageLoss * (period - 1) + maxOf(-delta, 0.0)) / period
    }
    return if (averageLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + averageGain / averageLoss)
}

private fun rsiSeries(values: List<Double>, period: Int = 14): List<Double?> {
    if (values.size <= period) return values.map { null }
    val result = MutableList<Double?>(values.size) { null }
    var gain = 0.0
    var loss = 0.0
    for (index in 1..period) {
        val delta = values[index] - values[index - 1]
        if (delta >= 0.0) gain += delta else loss -= delta
    }
    var averageGain = gain / period
    var averageLoss = loss / period
    result[period] = if (averageLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + averageGain / averageLoss)
    for (index in period + 1 until values.size) {
        val delta = values[index] - values[index - 1]
        averageGain = (averageGain * (period - 1) + maxOf(delta, 0.0)) / period
        averageLoss = (averageLoss * (period - 1) + maxOf(-delta, 0.0)) / period
        result[index] = if (averageLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + averageGain / averageLoss)
    }
    return result
}

private fun macdSeries(values: List<Double>): List<Double?> {
    if (values.size < 26) return values.map { null }
    val fast = emaSeries(values, 12)
    val slow = emaSeries(values, 26)
    return fast.indices.map { index ->
        val f = fast[index]
        val s = slow[index]
        if (f != null && s != null) f - s else null
    }
}

private fun stochasticSeries(bars: List<AnalyzerBar>, period: Int = 14): List<Double?> {
    if (bars.size < period) return bars.map { null }
    return bars.indices.map { index ->
        if (index < period - 1) null else {
            val slice = bars.subList(index - period + 1, index + 1)
            val high = slice.maxOf { it.high }
            val low = slice.minOf { it.low }
            if (!high.isFinite() || !low.isFinite() || high <= low) null
            else (slice.last().close - low) / (high - low) * 100.0
        }
    }
}

private fun emaSeries(values: List<Double>, period: Int): List<Double?> {
    if (values.isEmpty()) return emptyList()
    val multiplier = 2.0 / (period + 1.0)
    var previous = values.first()
    return values.indices.map { index ->
        previous = if (index == 0) values[0] else values[index] * multiplier + previous * (1.0 - multiplier)
        if (index >= period - 1) previous else null
    }
}

private fun macdLast(values: List<Double>): Triple<Double?, Double?, Double?> {
    if (values.size < 26) return Triple(null, null, null)
    val fast = emaSeries(values, 12)
    val slow = emaSeries(values, 26)
    val macd = fast.indices.map { index ->
        val f = fast[index]
        val s = slow[index]
        if (f != null && s != null) f - s else null
    }
    val signal = emaSeries(macd.map { it ?: 0.0 }, 9)
    val last = macd.lastOrNull { it != null }
    val signalLast = signal.lastOrNull { it != null }
    return Triple(last, signalLast, if (last != null && signalLast != null) last - signalLast else null)
}

private fun stochasticLast(bars: List<AnalyzerBar>, period: Int = 14): Double? {
    if (bars.size < period) return null
    val slice = bars.takeLast(period)
    val high = slice.maxOf { it.high }
    val low = slice.minOf { it.low }
    if (!high.isFinite() || !low.isFinite() || high <= low) return null
    return (slice.last().close - low) / (high - low) * 100.0
}

@Composable
private fun AnalyzerIndicatorPanel(bars: List<AnalyzerBar>, selected: Set<String>) {
    val values = remember(bars, selected) {
        val closes = bars.filter { it.complete }.map { it.close }
        val ma20 = smaSeries(closes, 20).lastOrNull { it != null }
        val ma50 = smaSeries(closes, 50).lastOrNull { it != null }
        val bands = bollingerSeries(closes, 20, 2.0).lastOrNull()
        val macd = macdLast(closes)
        mapOf(
            "MA20" to ma20?.let { String.format(Locale.US, "%.5f", it) },
            "MA50" to ma50?.let { String.format(Locale.US, "%.5f", it) },
            "BOLLINGER" to bands?.let { (upper, lower) ->
                if (upper != null && lower != null) String.format(Locale.US, "%.5f / %.5f", upper, lower) else null
            },
            "RSI14" to rsiLast(closes)?.let { String.format(Locale.US, "%.1f", it) },
            "MACD" to macd.third?.let { String.format(Locale.US, "%.5f", it) },
            "STOCH" to stochasticLast(bars)?.let { String.format(Locale.US, "%.1f", it) },
        )
    }
    val series = remember(bars) {
        val closes = bars.filter { it.complete }.map { it.close }
        mapOf(
            "RSI14" to rsiSeries(closes, 14),
            "MACD" to macdSeries(closes),
            "STOCH" to stochasticSeries(bars, 14),
        )
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.fillMaxWidth().testTag("analyzer_indicators")
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr("INDICATORS", "INDICATEURS", "INDICADORES"), color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black)
            selected.forEach { name ->
                Text(
                    "$name: ${values[name] ?: tr("not enough bars", "pas assez de bougies", "velas insuficientes")}",
                    color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
                series[name]?.let { points ->
                    if (points.any { it != null }) {
                        IndicatorSparkline(
                            points = points,
                            color = when (name) {
                                "RSI14" -> ElectricCyan
                                "MACD" -> WarningAmber
                                else -> ProfitGreen
                            },
                            modifier = Modifier.fillMaxWidth().height(28.dp).padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IndicatorSparkline(points: List<Double?>, color: Color, modifier: Modifier = Modifier) {
    val values = points.filterNotNull()
    if (values.size < 2) return
    val min = values.min()
    val max = values.max()
    val range = (max - min).takeIf { it.isFinite() && it > 0.0 } ?: 1.0
    Canvas(modifier) {
        val path = Path()
        var started = false
        points.forEachIndexed { index, value ->
            if (value == null || !value.isFinite()) return@forEachIndexed
            val x = size.width * index / (points.size - 1).coerceAtLeast(1)
            val y = size.height - ((value - min) / range * size.height).toFloat()
            if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
        }
        drawPath(path, color, style = Stroke(width = 1.4.dp.toPx()))
    }
}

@Composable
private fun AnalyzerCandlestickChart(
    candles: List<AnalyzerBar>,
    symbol: String,
    timeframe: String,
    livePrice: Double?,
    levels: AnalyzerPlan? = null,
    chartStyle: String = "CANDLE",
    overlays: Set<String> = emptySet(),
    modifier: Modifier = Modifier
) {
    val allBars = remember(candles, symbol, timeframe) {
        candles.filter { it.timeframe.equals(timeframe, true) && it.complete }
            .sortedBy { it.timestampMs }
    }
    var crosshair by remember(symbol, timeframe) { mutableStateOf<Offset?>(null) }
    var zoom by remember(symbol, timeframe) { mutableFloatStateOf(1f) }
    var panBars by remember(symbol, timeframe) { mutableFloatStateOf(0f) }
    var drawingMode by remember(symbol, timeframe) { mutableStateOf("") }
    var drawings by remember(symbol, timeframe) { mutableStateOf(listOf<ChartDrawing>()) }
    var draftStart by remember(symbol, timeframe) { mutableStateOf<Offset?>(null) }
    var draftEnd by remember(symbol, timeframe) { mutableStateOf<Offset?>(null) }
    val digits = analyzerDigits(symbol)
    val labelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 24f
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }
    val windowSize = (70 / zoom).toInt().coerceIn(8, 140)
    val maxStart = (allBars.size - windowSize).coerceAtLeast(0)
    val start = (maxStart + panBars.toInt()).coerceIn(0, maxStart)
    val visible = if (allBars.isEmpty()) emptyList() else allBars.subList(start, (start + windowSize).coerceAtMost(allBars.size))

    Box(modifier, contentAlignment = Alignment.Center) {
        if (visible.size < 2) {
            Text(tr("Waiting for chart bars...", "Attente des bougies...", "Esperando velas..."), color = TextSecondary, fontSize = 12.sp)
        } else {
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(symbol, timeframe) {
                        detectTapGestures(onTap = { point ->
                            if (drawingMode == "ERASE") {
                                drawings = drawings.dropLast(1)
                            } else {
                                crosshair = if (crosshair == null) point else null
                            }
                        })
                    }
                    .pointerInput(symbol, timeframe, drawingMode, allBars.size) {
                        if (drawingMode.isNotBlank() && drawingMode != "ERASE") {
                            detectDragGestures(
                                onDragStart = { point -> draftStart = point; draftEnd = point },
                                onDrag = { change, _ -> draftEnd = change.position },
                                onDragEnd = {
                                    val a = draftStart
                                    val b = draftEnd
                                    if (a != null && b != null && drawingMode.isNotBlank()) {
                                        drawings = drawings + ChartDrawing(drawingMode, a, b)
                                    }
                                    draftStart = null
                                    draftEnd = null
                                },
                            )
                        } else {
                            detectTransformGestures { _, pan, zoomChange, _ ->
                                zoom = (zoom * zoomChange).coerceIn(0.5f, 5f)
                                panBars = (panBars + pan.x / 18f).coerceIn(-maxStart.toFloat(), maxStart.toFloat())
                            }
                        }
                    }
            ) {
                val axisWidth = 64.dp.toPx()
                val top = 24.dp.toPx()
                val bottom = size.height - 8.dp.toPx()
                val plotWidth = size.width - axisWidth
                val plotHeight = bottom - top
                val levelValues = listOfNotNull(
                    levels?.entry, levels?.stopLoss, levels?.takeProfit1, levels?.takeProfit2
                )
                val prices = visible.flatMap { listOf(it.high, it.low) } + listOfNotNull(livePrice) + levelValues
                val rawLow = prices.min()
                val rawHigh = prices.max()
                val rawRange = (rawHigh - rawLow).takeIf { it.isFinite() && it > 0.0 } ?: (rawHigh * 0.001)
                val low = rawLow - rawRange * 0.06
                val high = rawHigh + rawRange * 0.06
                val range = (high - low).coerceAtLeast(1e-12)
                fun y(priceValue: Double): Float = (top + (high - priceValue) / range * plotHeight).toFloat()
                fun priceAt(yPos: Float): Double = high - ((yPos - top) / plotHeight) * range
                val native = drawContext.canvas.nativeCanvas
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))

                labelPaint.color = TextSecondary.toArgb()
                for (i in 0..6) {
                    val gy = top + plotHeight * i / 6f
                    drawLine(ChartGrid, Offset(0f, gy), Offset(plotWidth, gy), strokeWidth = 1f, pathEffect = dash)
                    native.drawText(formatAnalyzerTerminalPrice(priceAt(gy), digits), plotWidth + 6.dp.toPx(), gy + 9f, labelPaint)
                }
                for (i in 1..5) {
                    val gx = plotWidth * i / 6f
                    drawLine(ChartGrid, Offset(gx, top), Offset(gx, bottom), strokeWidth = 1f, pathEffect = dash)
                }
                drawLine(ChartGrid, Offset(plotWidth, 0f), Offset(plotWidth, size.height), strokeWidth = 1f)

                val slot = plotWidth / visible.size.toFloat()
                val bodyWidth = (slot * 0.62f).coerceAtLeast(2f)
                val wickWidth = 1.dp.toPx()
                when (chartStyle) {
                    "LINE" -> {
                        val path = Path()
                        visible.forEachIndexed { index, candle ->
                            val x = (index + 0.5f) * slot
                            val py = y(candle.close)
                            if (index == 0) path.moveTo(x, py) else path.lineTo(x, py)
                        }
                        drawPath(path, ElectricCyan, style = Stroke(width = 1.6.dp.toPx()))
                    }
                    "BARS" -> {
                        visible.forEachIndexed { index, candle ->
                            val x = (index + 0.5f) * slot
                            val color = if (candle.close >= candle.open) ProfitGreen else LossRed
                            drawLine(color, Offset(x, y(candle.high)), Offset(x, y(candle.low)), strokeWidth = 1.4.dp.toPx())
                            drawLine(color, Offset(x - bodyWidth / 2f, y(candle.open)), Offset(x, y(candle.open)), strokeWidth = 1.4.dp.toPx())
                            drawLine(color, Offset(x, y(candle.close)), Offset(x + bodyWidth / 2f, y(candle.close)), strokeWidth = 1.4.dp.toPx())
                        }
                    }
                    else -> {
                        visible.forEachIndexed { index, candle ->
                            val x = (index + 0.5f) * slot
                            val color = if (candle.close >= candle.open) ProfitGreen else LossRed
                            drawLine(color, Offset(x, y(candle.high)), Offset(x, y(candle.low)), strokeWidth = wickWidth)
                            val bodyTop = minOf(y(candle.open), y(candle.close))
                            val bodyHeight = kotlin.math.abs(y(candle.open) - y(candle.close)).coerceAtLeast(1.5.dp.toPx())
                            drawRect(color, Offset(x - bodyWidth / 2f, bodyTop), Size(bodyWidth, bodyHeight))
                        }
                    }
                }
                val closes = visible.map { it.close }
                fun overlayPath(series: List<Double?>): Path {
                    val path = Path()
                    var started = false
                    series.forEachIndexed { index, value ->
                        if (value == null || !value.isFinite()) return@forEachIndexed
                        val x = (index + 0.5f) * slot
                        val py = y(value)
                        if (!started) { path.moveTo(x, py); started = true } else path.lineTo(x, py)
                    }
                    return path
                }
                if ("MA20" in overlays) {
                    drawPath(overlayPath(smaSeries(closes, 20)), WarningAmber, style = Stroke(width = 1.2.dp.toPx()))
                }
                if ("MA50" in overlays) {
                    drawPath(overlayPath(smaSeries(closes, 50)), ElectricCyan, style = Stroke(width = 1.2.dp.toPx()))
                }
                if ("BOLLINGER" in overlays) {
                    val bands = bollingerSeries(closes, 20, 2.0)
                    drawPath(overlayPath(bands.map { it.first }), TextSecondary, style = Stroke(width = 0.9.dp.toPx()))
                    drawPath(overlayPath(bands.map { it.second }), TextSecondary, style = Stroke(width = 0.9.dp.toPx()))
                }

                fun drawLevel(priceValue: Double?, color: Color, label: String) {
                    val value = priceValue?.takeIf { it.isFinite() && it > 0.0 } ?: return
                    val py = y(value)
                    drawLine(color, Offset(0f, py), Offset(plotWidth, py), strokeWidth = 1.2.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f)))
                    drawRect(DarkSurface.copy(alpha = 0.82f), Offset(2.dp.toPx(), py - 12.dp.toPx()),
                        Size(78.dp.toPx(), 14.dp.toPx()))
                    labelPaint.color = color.toArgb()
                    native.drawText(label, 5.dp.toPx(), py - 2.dp.toPx(), labelPaint)
                }
                drawLevel(levels?.entry, ElectricCyan, "ENTRY")
                drawLevel(levels?.stopLoss, LossRed, "SL")
                drawLevel(levels?.takeProfit1, ProfitGreen, "TP1")
                drawLevel(levels?.takeProfit2, ProfitGreen, "TP2")

                livePrice?.let { price ->
                    val py = y(price)
                    drawLine(MT5Blue, Offset(0f, py), Offset(plotWidth, py), strokeWidth = 1.dp.toPx())
                    drawRect(MT5Blue, Offset(plotWidth, py - 11.dp.toPx()), Size(axisWidth, 22.dp.toPx()))
                    labelPaint.color = TextPrimary.toArgb()
                    native.drawText(formatAnalyzerTerminalPrice(price, digits), plotWidth + 6.dp.toPx(), py + 9f, labelPaint)
                }

                fun drawOne(drawing: ChartDrawing) {
                    val a = drawing.start
                    val b = drawing.end
                    when (drawing.type) {
                        "HORIZ" -> drawLine(ElectricCyan, Offset(0f, a.y), Offset(plotWidth, a.y), strokeWidth = 1.4.dp.toPx())
                        "VERT" -> drawLine(ElectricCyan, Offset(a.x, top), Offset(a.x, bottom), strokeWidth = 1.4.dp.toPx())
                        else -> drawLine(ElectricCyan, a, b, strokeWidth = 1.4.dp.toPx())
                    }
                }
                drawings.forEach { drawOne(it) }
                val draftA = draftStart
                val draftB = draftEnd
                if (draftA != null && draftB != null) drawOne(ChartDrawing(drawingMode, draftA, draftB))

                crosshair?.let { point ->
                    val cx = point.x.coerceIn(0f, plotWidth)
                    val cy = point.y.coerceIn(top, bottom)
                    drawLine(TextSecondary, Offset(cx, top), Offset(cx, bottom), strokeWidth = 1f)
                    drawLine(TextSecondary, Offset(0f, cy), Offset(plotWidth, cy), strokeWidth = 1f)
                    drawRect(DarkSurfaceVariant, Offset(plotWidth, cy - 11.dp.toPx()), Size(axisWidth, 22.dp.toPx()))
                    labelPaint.color = TextPrimary.toArgb()
                    native.drawText(formatAnalyzerTerminalPrice(priceAt(cy), digits), plotWidth + 6.dp.toPx(), cy + 9f, labelPaint)
                    val index = ((cx / slot).toInt()).coerceIn(0, visible.lastIndex)
                    val bar = visible[index]
                    val time = SimpleDateFormat("dd MMM HH:mm", Locale.US).format(Date(bar.timestampMs))
                    labelPaint.color = TextPrimary.toArgb()
                    native.drawText(
                        "O ${formatAnalyzerTerminalPrice(bar.open, digits)}  H ${formatAnalyzerTerminalPrice(bar.high, digits)}  " +
                            "L ${formatAnalyzerTerminalPrice(bar.low, digits)}  C ${formatAnalyzerTerminalPrice(bar.close, digits)}  $time",
                        8.dp.toPx(), 16.dp.toPx(), labelPaint,
                    )
                }
            }
            Row(
                Modifier.align(Alignment.TopStart).padding(4.dp)
                    .background(DarkSurfaceVariant.copy(alpha = 0.88f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    "TREND" to tr("TREND", "TENDANCE", "TENDENCIA"),
                    "HORIZ" to tr("HORIZ", "HORIZ.", "HORIZ."),
                    "VERT" to tr("VERT", "VERT.", "VERT."),
                    "ERASE" to tr("ERASE", "EFFACER", "BORRAR"),
                ).forEach { (mode, label) ->
                    Text(
                        label,
                        color = if (drawingMode == mode) DarkBackground else ElectricCyan,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Black,
                        modifier = Modifier.background(
                            if (drawingMode == mode) ElectricCyan else Color.Transparent,
                            RoundedCornerShape(3.dp),
                        ).clickable { drawingMode = if (drawingMode == mode) "" else mode }
                            .padding(horizontal = 4.dp, vertical = 3.dp)
                            .testTag("chart_draw_$mode"),
                    )
                }
                Text(
                    tr("CLEAR", "EFFACER TOUT", "LIMPIAR"),
                    color = WarningAmber, fontSize = 8.sp, fontWeight = FontWeight.Black,
                    modifier = Modifier.clickable { drawings = emptyList() }
                        .padding(horizontal = 4.dp, vertical = 3.dp)
                        .testTag("chart_draw_clear"),
                )
                Text(
                    "+", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Black,
                    modifier = Modifier.clickable { zoom = (zoom * 1.25f).coerceAtMost(5f) }
                        .padding(horizontal = 4.dp).testTag("chart_zoom_in"),
                )
                Text(
                    "−", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Black,
                    modifier = Modifier.clickable { zoom = (zoom / 1.25f).coerceAtLeast(0.5f) }
                        .padding(horizontal = 4.dp).testTag("chart_zoom_out"),
                )
            }
        }
    }
}

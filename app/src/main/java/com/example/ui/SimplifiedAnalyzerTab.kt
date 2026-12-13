package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.market.BiquoteTick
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

private val analyzerTimeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "MN")

private fun analyzerHigherTimeframe(timeframe: String): String = when (timeframe.uppercase(Locale.ROOT)) {
    "M1" -> "M5"
    "M5" -> "M15"
    "M15" -> "H1"
    "M30" -> "H4"
    "H1" -> "H4"
    "H4" -> "D1"
    "D1" -> "MN"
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

/** Day range as % of mid from the real streamed high/low; null when the feed has no range. */
internal fun analyzerVolatility(tick: BiquoteTick?): Pair<String, Double>? {
    val t = tick ?: return null
    val high = t.high ?: return null
    val low = t.low ?: return null
    if (!(high.isFinite() && low.isFinite() && t.mid > 0.0 && high > low && low > 0.0)) return null
    val pct = (high - low) / t.mid * 100.0
    val label = when {
        pct >= 2.0 -> "HIGH"
        pct >= 0.6 -> "MEDIUM"
        else -> "LOW"
    }
    return label to pct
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

private fun analyzerInterval(timeframe: String): String = when (timeframe.uppercase(Locale.ROOT)) {
    "M1" -> "1m"
    "M5" -> "5m"
    "M15" -> "15m"
    "M30" -> "30m"
    "H1" -> "1h"
    "H4" -> "4h"
    "D1" -> "1d"
    "MN" -> "1M"
    else -> "15m"
}

@Composable
fun SimplifiedAnalyzerTab(
    viewModel: DestinedFXViewModel,
    onExportAnalysis: () -> Unit = {},
    onOpenLogin: () -> Unit = {}
) {
    val secrets = viewModel.app.secretsManager
    // The configured Bridge origin is used only as an anonymous data proxy; no MT5 account
    // profile, credentials, login state, balance, or execution snapshot is read for prices.
    val bridgeOrigin = remember(secrets) {
        secrets.getManagedMT5ServiceUrl().trim().ifBlank {
            com.example.BuildConfig.MT5_MANAGED_SERVICE_URL
                .takeUnless { it.isBlank() || it == "__CONFIGURATION_REQUIRED__" }.orEmpty()
        }
    }
    val biquote = remember(bridgeOrigin) { com.example.data.market.BiquoteService(bridgeOrigin) }
    val tickUiScope = androidx.compose.runtime.rememberCoroutineScope()
    val symbols = remember { listOf("EURUSD", "XAUUSD", "GBPUSD", "USDJPY", "AUDUSD", "BTCUSD", "ETHUSD", "US30", "US100") }
    var selectedSymbol by remember { mutableStateOf("XAUUSD") }
    var selectedTimeframe by remember { mutableStateOf("M15") }
    val vmTickers by viewModel.tickers.collectAsStateWithLifecycle()
    // MT5-terminal ticks only. The map is rebuilt from the ViewModel flow on every heartbeat.
    val quotes: Map<String, BiquoteTick> = remember(vmTickers) {
        vmTickers.values.filter { it.bid != null && it.ask != null && it.bid!! > 0.0 && it.ask!! >= it.bid!! }
            .associateBy { com.example.data.market.BiquoteService.normalizeSymbol(it.symbol) }
            .mapValues { (_, t) ->
                BiquoteTick(
                    symbol = com.example.data.market.BiquoteService.normalizeSymbol(t.symbol),
                    bid = t.bid!!, ask = t.ask!!, mid = t.price,
                    spread = t.ask!! - t.bid!!,
                    timestampMs = t.lastUpdateMillis, receivedAtMs = t.lastUpdateMillis,
                    marketState = t.marketState, stale = !t.isLive,
                    quoteAgeSeconds = 0L, dayDiffPercent = null,
                    high = null, low = null, direction = ""
                )
            }
    }
    var candles by remember { mutableStateOf<List<AnalyzerBar>>(emptyList()) }
    var clockNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var analyzing by remember { mutableStateOf(false) }
    var analysisRevision by remember { mutableStateOf(0L) }

    val streamStats by com.example.data.market.BiquoteService.streamStats.collectAsStateWithLifecycle()
    val candleMemory = remember { mutableMapOf<String, List<AnalyzerBar>>() }

    // v1.0.17: live ticks arrive through viewModel.tickers (MT5 terminal heartbeat).
    // Tick colour flash below still works off the broker bid movement.

    // One full history load per symbol/timeframe, then small incremental merges. Switching back to
    // a timeframe already seen is instant from memory, so the chart never blanks while it refreshes.
    LaunchedEffect(selectedSymbol, selectedTimeframe) {
        // Charts in v1.0.18 show real bars from the broker terminal after login, or from the
        // public live feed when there is no login. No bar is ever invented.
        var fullyLoaded = false
        while (true) {
            val tfKey = if (selectedTimeframe == "60") "H1" else selectedTimeframe
            // Broker terminal candles win. Without a login the public live feed supplies the
            // same bars (see DestinedFXViewModel.ensureChartCandles).
            val bars = viewModel.ensureChartCandles(selectedSymbol, tfKey)
            val fresh = bars
                .filter { it.complete }
                .map { AnalyzerBar(tfKey, it.timestamp, it.open, it.high, it.low, it.close, true) }
            if (fresh.isNotEmpty()) {
                val higher = analyzerHigherTimeframe(selectedTimeframe)
                val higherRows = if (higher != selectedTimeframe) {
                    viewModel.ensureChartCandles(selectedSymbol, higher)
                        .filter { it.complete }
                        .map { AnalyzerBar(higher, it.timestamp, it.open, it.high, it.low, it.close, true) }
                } else emptyList()
                val merged = mergeAnalyzerBars(candles, fresh + higherRows)
                if (merged.isNotEmpty() && merged != candles) {
                    candles = merged.takeLast(800)
                    candleMemory["$selectedSymbol|$selectedTimeframe"] = candles
                }
                fullyLoaded = true
            }
            analyzing = !fullyLoaded
            delay(if (fullyLoaded) 15_000L else 2_000L)
            analyzing = false
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            clockNowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val quote = quotes[selectedSymbol]
    val priceAvailable = quote != null && quote.bid > 0.0 && quote.ask > 0.0 && quote.mid > 0.0
    val quoteLive = quote?.isLive(clockNowMs) == true
    val marketClosed = quote?.marketState.equals("closed", true)
    val displayDigits = analyzerDigits(selectedSymbol)
    val availableCandles = candles.filter { it.complete && it.timestampMs > 0L }
    val signalPrice = quote?.mid?.takeIf { quoteLive && !marketClosed }
    val insight = remember(signalPrice, availableCandles, selectedTimeframe, analysisRevision, quote?.marketState) {
        if (marketClosed) MT5AnalyzerInsight(reason = "Market Closed · last price shown.")
        else MT5AnalyzerMath.analyze(signalPrice, availableCandles, selectedTimeframe)
    }
    val levelsValid = signalPrice != null &&
        insight.support?.let { it.isFinite() && it > 0.0 } == true &&
        insight.resistance?.let { it.isFinite() && it >= (insight.support ?: Double.POSITIVE_INFINITY) } == true &&
        insight.stopLoss?.let { it.isFinite() && it > 0.0 } == true &&
        insight.takeProfit?.let { it.isFinite() && it > 0.0 } == true
    val signalLabel = when {
        !quoteLive || marketClosed -> "WAIT"
        insight.trend == "BUY" || insight.trend == "SELL" -> insight.trend
        else -> "WAIT"
    }
    val updatedAgoSeconds = quote?.receivedAgoMs(clockNowMs)?.div(1000L)
    val statusText = when {
        marketClosed -> "Market Closed"
        quoteLive -> "LIVE • Updated ${updatedAgoSeconds ?: 0}s ago"
        priceAvailable -> "Waiting for tick ${updatedAgoSeconds ?: 0}s"
        else -> "Connecting..."
    }
    val statusColor = when {
        marketClosed -> TextMuted
        quoteLive -> ProfitGreen
        else -> WarningAmber
    }

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("mt5_analyzer"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Mt5MarketWatch(
            symbols = symbols,
            quotes = quotes,
            selectedSymbol = selectedSymbol,
            nowMs = clockNowMs,
            statusText = statusText,
            statusColor = statusColor,
            onSelect = { selectedSymbol = it }
        )


        Mt5PairBadges(selectedSymbol, quote, clockNowMs)

        Mt5TimeframeStrip(selectedTimeframe, analyzing) { selectedTimeframe = it }

        Mt5SignalCard(
            symbol = selectedSymbol,
            signal = signalLabel,
            confidence = if (quoteLive && !marketClosed) insight.confidence else 0,
            reason = when {
                marketClosed -> "Market Closed · last price shown"
                !quoteLive -> "Waiting for a fresh tick"
                else -> insight.reason
            },
            entry = signalPrice.takeIf { levelsValid },
            stopLoss = insight.stopLoss.takeIf { levelsValid },
            takeProfit = insight.takeProfit.takeIf { levelsValid }
        )

        Mt5IndicatorsCard(insight, selectedSymbol)

        Box(
            Modifier.fillMaxWidth().height(300.dp).background(ChartBackground, RoundedCornerShape(6.dp))
                .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).testTag("mt5_chart")
        ) {
            AnalyzerBrokerCandlestickChart(
                availableCandles, selectedSymbol, selectedTimeframe,
                livePrice = quote?.mid?.takeIf { priceAvailable },
                support = insight.support.takeIf { levelsValid },
                resistance = insight.resistance.takeIf { levelsValid },
                modifier = Modifier.fillMaxSize()
            )
            Text(
                "$selectedSymbol, $selectedTimeframe", color = TextSecondary, fontSize = 11.sp,
                fontFamily = FontFamily.Monospace, modifier = Modifier.padding(8.dp)
            )
        }

        EconomicCalendarCard(selectedSymbol)
    }
}

internal fun formatAnalyzerTerminalPrice(value: Double, digits: Int): String =
    String.format(Locale.US, "%.${digits.coerceIn(0, 12)}f", value)

@Composable
private fun Mt5ConnectionQuality(stats: com.example.data.market.BiquoteStreamStats, nowMs: Long) {
    val lastTickAgo = if (stats.lastTickAtMs > 0L) ((nowMs - stats.lastTickAtMs).coerceAtLeast(0L) / 1000L) else null
    Row(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp).testTag("mt5_connection_quality"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(7.dp).background(if (stats.hubConnected) ProfitGreen else WarningAmber, CircleShape))
        Text(if (stats.hubConnected) "Stream" else "REST", color = TextSecondary, fontSize = 11.sp)
        Text("Ping ${stats.handshakeRttMs?.let { "${it}ms" } ?: "—"}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Text(String.format(Locale.US, "%.1f ticks/s", stats.ticksPerSecond), color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Text("Last ${lastTickAgo?.let { "${it}s" } ?: "—"}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Mt5PairBadges(symbol: String, quote: BiquoteTick?, nowMs: Long) {
    val spreadPoints = quote?.spread?.takeIf { it.isFinite() && it >= 0.0 }?.div(analyzerPipSize(symbol))
    val volatility = analyzerVolatility(quote)
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("mt5_pair_badges"),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Mt5Badge("Spread", spreadPoints?.let { String.format(Locale.US, "%.1f", it) } ?: "—", TextPrimary)
        Mt5Badge("Session", analyzerSession(nowMs, symbol), ElectricCyan)
        Mt5Badge(
            "Volatility",
            volatility?.let { (label, pct) -> String.format(Locale.US, "%s %.2f%%", label, pct) } ?: "—",
            when (volatility?.first) {
                "HIGH" -> LossRed
                "MEDIUM" -> WarningAmber
                "LOW" -> ProfitGreen
                else -> TextMuted
            }
        )
    }
}

@Composable
private fun Mt5Badge(label: String, value: String, color: Color) {
    Row(
        Modifier.background(DarkSurfaceVariant, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = TextMuted, fontSize = 10.sp)
        Text(value, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Mt5MarketWatch(
    symbols: List<String>,
    quotes: Map<String, BiquoteTick>,
    selectedSymbol: String,
    nowMs: Long,
    statusText: String,
    statusColor: Color,
    onSelect: (String) -> Unit
) {
    Column(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp))
            .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).testTag("mt5_market_watch")
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Quotes", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(7.dp).background(statusColor, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(statusText, color = statusColor, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
        Row(Modifier.fillMaxWidth().background(DarkSurfaceVariant).padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text("Symbol", color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(1.1f))
            Text("Bid", color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("Ask", color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("Spread", color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(0.6f))
            Text("Chg%", color = TextMuted, fontSize = 10.sp, modifier = Modifier.weight(0.7f))
        }
        symbols.forEach { symbol ->
            Mt5QuoteRow(symbol, quotes[symbol], symbol == selectedSymbol, nowMs) { onSelect(symbol) }
        }
    }
}

@Composable
private fun Mt5QuoteRow(symbol: String, quote: BiquoteTick?, selected: Boolean, nowMs: Long, onClick: () -> Unit) {
    val digits = analyzerDigits(symbol)
    var previousBid by remember(symbol) { mutableStateOf(quote?.bid) }
    var tickColor by remember(symbol) { mutableStateOf(TextPrimary) }
    LaunchedEffect(quote?.bid) {
        val next = quote?.bid
        val prev = previousBid
        if (next != null && prev != null && next != prev) {
            tickColor = if (next > prev) MT5Blue else LossRed
        }
        previousBid = next
    }
    val bid = quote?.bid?.takeIf { it.isFinite() && it > 0.0 }
    val ask = quote?.ask?.takeIf { it.isFinite() && it > 0.0 }
    val closed = quote?.marketState.equals("closed", true)
    val priceColor = when {
        bid == null || closed -> TextMuted
        quote?.isLive(nowMs) != true -> TextSecondary
        else -> tickColor
    }
    val spreadPoints = quote?.spread?.takeIf { it.isFinite() && it >= 0.0 }?.div(analyzerPipSize(symbol))
    val change = quote?.dayDiffPercent?.takeIf { it.isFinite() }
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) MT5Blue.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("mt5_quote_$symbol"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(symbol, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.1f))
        Text(
            bid?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—", color = priceColor,
            fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)
        )
        Text(
            ask?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—", color = priceColor,
            fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)
        )
        Text(
            spreadPoints?.let { String.format(Locale.US, "%.1f", it) } ?: "—", color = TextSecondary,
            fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(0.6f)
        )
        Text(
            change?.let { String.format(Locale.US, "%+.2f", it) } ?: "—",
            color = when {
                change == null -> TextMuted
                change >= 0 -> MT5Blue
                else -> LossRed
            },
            fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(0.7f)
        )
    }
}

@Composable
private fun Mt5TimeframeStrip(selected: String, analyzing: Boolean, onSelect: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp)).padding(4.dp)
            .horizontalScroll(rememberScrollState()).testTag("mt5_timeframes"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        analyzerTimeframes.forEach { tf ->
            val active = tf == selected
            Text(
                tf,
                color = TextPrimary.copy(alpha = if (active) 1f else 0.65f),
                fontSize = 13.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier
                    .background(if (active) MT5Blue else Color.Transparent, RoundedCornerShape(4.dp))
                    .clickable { onSelect(tf) }
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("mt5_tf_$tf")
            )
        }
        Spacer(Modifier.width(8.dp))
        if (analyzing) Text("Analyzing...", color = TextMuted, fontSize = 10.sp)
    }
}

@Composable
private fun Mt5SignalCard(
    symbol: String,
    signal: String,
    confidence: Int,
    reason: String,
    entry: Double?,
    stopLoss: Double?,
    takeProfit: Double?
) {
    val signalColor = when (signal) {
        "BUY" -> MT5Blue
        "SELL" -> LossRed
        else -> TextSecondary
    }
    Column(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp))
            .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).padding(12.dp).testTag("mt5_signal_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(signal, color = signalColor, fontSize = 22.sp, fontWeight = FontWeight.Black)
            Spacer(Modifier.width(10.dp))
            Text(symbol, color = TextSecondary, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(
                "$confidence%", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
        Text(reason, color = TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Mt5LevelChip("Entry", entry, symbol, TextPrimary, Modifier.weight(1f))
            Mt5LevelChip("S/L", stopLoss, symbol, LossRed, Modifier.weight(1f))
            Mt5LevelChip("T/P", takeProfit, symbol, ProfitGreen, Modifier.weight(1f))
        }
    }
}

@Composable
private fun Mt5IndicatorsCard(insight: MT5AnalyzerInsight, symbol: String) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("mt5_indicators"),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Mt5Badge(
            "RSI",
            insight.rsi?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
            when {
                insight.rsi == null -> TextMuted
                insight.rsi >= 70.0 -> LossRed
                insight.rsi <= 30.0 -> ProfitGreen
                else -> TextPrimary
            }
        )
        Mt5Badge("EMA20", insight.ema20?.let { formatPrice(it, symbol) } ?: "—", TextPrimary)
        Mt5Badge("EMA50", insight.ema50?.let { formatPrice(it, symbol) } ?: "—", TextPrimary)
        Mt5Badge(
            "MACD",
            insight.macd?.let { String.format(Locale.US, "%.5f", it) } ?: "—",
            when {
                insight.macd == null -> TextMuted
                insight.macd >= 0.0 -> ProfitGreen
                else -> LossRed
            }
        )
        Mt5Badge("STRUCT", insight.structure, TextSecondary)
        Mt5Badge("STATE", insight.marketState, if (insight.marketState == "RANGING" || insight.marketState == "COOLING") WarningAmber else ElectricCyan)
        Mt5Badge("HTF", insight.higherTimeframe, ElectricCyan)
        Mt5Badge("SESSION", insight.session, TextSecondary)
    }
}

@Composable
private fun Mt5LevelChip(label: String, value: Double?, symbol: String, color: Color, modifier: Modifier) {
    Column(modifier.background(DarkSurfaceVariant, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 5.dp)) {
        Text(label, color = TextMuted, fontSize = 10.sp)
        Text(
            value?.let { formatPrice(it, symbol) } ?: "—", color = color, fontSize = 13.sp,
            fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun AnalyzerBrokerCandlestickChart(
    candles: List<AnalyzerBar>,
    symbol: String,
    timeframe: String,
    livePrice: Double?,
    support: Double?,
    resistance: Double?,
    modifier: Modifier = Modifier
) {
    val visible = remember(candles, symbol, timeframe) {
        candles.filter { it.timeframe.equals(timeframe, true) && it.complete }
            .sortedBy { it.timestampMs }
            .takeLast(70)
    }
    var crosshair by remember(symbol, timeframe) { mutableStateOf<Offset?>(null) }
    val digits = analyzerDigits(symbol)
    val labelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 26f
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (visible.size < 2) {
            Text("Loading chart...", color = TextSecondary, fontSize = 12.sp)
        } else {
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(symbol, timeframe) {
                        detectTapGestures(onTap = { crosshair = if (crosshair == null) it else null })
                    }
                    .pointerInput(symbol, timeframe) {
                        detectDragGestures(
                            onDragStart = { crosshair = it },
                            onDrag = { change, _ -> crosshair = change.position }
                        )
                    }
            ) {
                val axisWidth = 64.dp.toPx()
                val top = 24.dp.toPx()
                val bottom = size.height - 8.dp.toPx()
                val plotWidth = size.width - axisWidth
                val plotHeight = bottom - top
                val prices = visible.flatMap { listOf(it.high, it.low) } + listOfNotNull(livePrice)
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

                val levelDash = PathEffect.dashPathEffect(floatArrayOf(12f, 8f))
                support?.let {
                    drawLine(ProfitGreen.copy(alpha = 0.5f), Offset(0f, y(it)), Offset(plotWidth, y(it)), 1.5f, pathEffect = levelDash)
                }
                resistance?.let {
                    drawLine(LossRed.copy(alpha = 0.5f), Offset(0f, y(it)), Offset(plotWidth, y(it)), 1.5f, pathEffect = levelDash)
                }

                val slot = plotWidth / visible.size.toFloat()
                val bodyWidth = (slot * 0.62f).coerceAtLeast(2f)
                val wickWidth = 1.dp.toPx()
                visible.forEachIndexed { index, candle ->
                    val x = (index + 0.5f) * slot
                    val color = if (candle.close >= candle.open) ProfitGreen else LossRed
                    drawLine(color, Offset(x, y(candle.high)), Offset(x, y(candle.low)), strokeWidth = wickWidth)
                    val bodyTop = minOf(y(candle.open), y(candle.close))
                    val bodyHeight = kotlin.math.abs(y(candle.open) - y(candle.close)).coerceAtLeast(1.5.dp.toPx())
                    drawRect(color, Offset(x - bodyWidth / 2f, bodyTop), Size(bodyWidth, bodyHeight))
                }

                livePrice?.let { price ->
                    val py = y(price)
                    drawLine(MT5Blue, Offset(0f, py), Offset(plotWidth, py), strokeWidth = 1.dp.toPx())
                    drawRect(MT5Blue, Offset(plotWidth, py - 11.dp.toPx()), Size(axisWidth, 22.dp.toPx()))
                    labelPaint.color = TextPrimary.toArgb()
                    native.drawText(formatAnalyzerTerminalPrice(price, digits), plotWidth + 6.dp.toPx(), py + 9f, labelPaint)
                }

                crosshair?.let { point ->
                    val cx = point.x.coerceIn(0f, plotWidth)
                    val cy = point.y.coerceIn(top, bottom)
                    drawLine(TextSecondary, Offset(cx, top), Offset(cx, bottom), strokeWidth = 1f)
                    drawLine(TextSecondary, Offset(0f, cy), Offset(plotWidth, cy), strokeWidth = 1f)
                    drawRect(DarkSurfaceVariant, Offset(plotWidth, cy - 11.dp.toPx()), Size(axisWidth, 22.dp.toPx()))
                    labelPaint.color = TextPrimary.toArgb()
                    native.drawText(formatAnalyzerTerminalPrice(priceAt(cy), digits), plotWidth + 6.dp.toPx(), cy + 9f, labelPaint)
                }
            }
        }
    }
}


private val analyzerCalendarCurrencies = setOf(
    "USD", "EUR", "GBP", "JPY", "CHF", "CAD", "AUD", "NZD", "SEK", "NOK",
    "DKK", "SGD", "HKD", "CNH", "CNY", "MXN", "ZAR", "TRY", "PLN", "HUF", "CZK"
)

private data class AnalyzerEconomicEvent(
    val title: String,
    val currency: String,
    val impact: String,
    val timeMillis: Long
)

private const val ANALYZER_CALENDAR_URL = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"
private const val ANALYZER_CALENDAR_PREFS = "destinedfx_economic_calendar"
private const val ANALYZER_CALENDAR_PAYLOAD = "weekly_payload"
private const val ANALYZER_CALENDAR_UPDATED = "last_updated"
private const val ANALYZER_CALENDAR_REFRESH_MS = 15 * 60 * 1000L

private fun downloadAnalyzerCalendar(): String {
    val connection = (URL(ANALYZER_CALENDAR_URL).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12_000
        readTimeout = 12_000
        setRequestProperty("Accept", "application/json")
        setRequestProperty("User-Agent", "DestinedFX-Android")
    }
    return try {
        val status = connection.responseCode
        if (status !in 200..299) throw IllegalStateException("Calendar HTTP $status")
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } finally {
        connection.disconnect()
    }
}

private fun parseAnalyzerCalendar(raw: String): List<AnalyzerEconomicEvent> {
    val json = JSONArray(raw)
    val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { isLenient = false }
    return buildList {
        for (index in 0 until json.length()) {
            val item = json.optJSONObject(index) ?: continue
            val title = item.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val currency = item.optString("country").uppercase(Locale.ROOT)
            val impact = item.optString("impact").ifBlank { "Low" }
            val dateText = item.optString("date")
            val time = runCatching { parser.parse(dateText)?.time }.getOrNull() ?: continue
            add(AnalyzerEconomicEvent(title, currency, impact, time))
        }
    }.sortedBy { it.timeMillis }
}

private fun analyzerCurrenciesForSymbol(symbol: String): Set<String> {
    val compact = symbol.trim().uppercase(Locale.ROOT).substringAfterLast(':').substringBefore('.')
        .filter { it in 'A'..'Z' }
    if (compact.length < 6) return emptySet()
    val base = compact.take(3)
    val quote = compact.drop(3).take(3)
    if (base == "XAU" || base == "XAG") return setOf(quote).filter { it in analyzerCalendarCurrencies }.toSet()
    return setOf(base, quote).filter { it in analyzerCalendarCurrencies }.toSet()
}

private fun analyzerLocalDateKey(timeMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date(timeMillis))

private fun analyzerLocalTime(timeMillis: Long, pattern: String = "HH:mm"): String =
    SimpleDateFormat(pattern, Locale.getDefault()).apply { timeZone = TimeZone.getDefault() }.format(Date(timeMillis))

private fun analyzerCountdown(targetMillis: Long, nowMillis: Long): String {
    val remaining = (targetMillis - nowMillis).coerceAtLeast(0L)
    val hours = TimeUnit.MILLISECONDS.toHours(remaining)
    val minutes = TimeUnit.MILLISECONDS.toMinutes(remaining) % 60
    return when {
        hours > 0 -> "in ${hours}h ${minutes}m"
        minutes > 0 -> "in ${minutes}m"
        else -> "in less than 1m"
    }
}

@Composable
private fun EconomicCalendarCard(symbol: String) {
    val context = LocalContext.current
    val preferences = remember(context) {
        context.getSharedPreferences(ANALYZER_CALENDAR_PREFS, android.content.Context.MODE_PRIVATE)
    }
    var events by remember { mutableStateOf(emptyList<AnalyzerEconomicEvent>()) }
    var lastUpdated by remember { mutableStateOf(0L) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(preferences) {
        preferences.getString(ANALYZER_CALENDAR_PAYLOAD, null)?.let { cached ->
            events = runCatching { parseAnalyzerCalendar(cached) }.getOrDefault(emptyList())
            lastUpdated = preferences.getLong(ANALYZER_CALENDAR_UPDATED, 0L)
        }
        while (true) {
            try {
                val downloaded = withContext(Dispatchers.IO) {
                    val raw = downloadAnalyzerCalendar()
                    raw to parseAnalyzerCalendar(raw)
                }
                events = downloaded.second
                lastUpdated = System.currentTimeMillis()
                preferences.edit()
                    .putString(ANALYZER_CALENDAR_PAYLOAD, downloaded.first)
                    .putLong(ANALYZER_CALENDAR_UPDATED, lastUpdated)
                    .apply()
            } catch (_: Exception) {
                // Keep the last successful calendar in memory and in the local cache.
            }
            delay(ANALYZER_CALENDAR_REFRESH_MS)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(30_000L)
        }
    }

    val currencies = remember(symbol) { analyzerCurrenciesForSymbol(symbol) }
    val todayKey = remember(nowMillis) { analyzerLocalDateKey(nowMillis) }
    val tomorrowKey = remember(nowMillis) {
        val tomorrow = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, 1)
        }
        analyzerLocalDateKey(tomorrow.timeInMillis)
    }
    val visibleEvents = remember(events, currencies, todayKey, tomorrowKey) {
        events.filter { event ->
            event.currency in currencies &&
                (analyzerLocalDateKey(event.timeMillis) == todayKey ||
                    analyzerLocalDateKey(event.timeMillis) == tomorrowKey)
        }.sortedBy { it.timeMillis }
    }
    val nextEvent = visibleEvents.firstOrNull { it.timeMillis > nowMillis }

    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("ECONOMIC CALENDAR", color = ElectricCyan, fontSize = 11.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Black)
            if (nextEvent != null) {
                Text("NEXT: ${nextEvent.title} · ${analyzerCountdown(nextEvent.timeMillis, nowMillis)}",
                    color = TextPrimary, fontSize = 12.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            }
            if (visibleEvents.isEmpty()) {
                Text(
                    if (lastUpdated > 0L) "No events scheduled for these currencies today or tomorrow."
                    else "Calendar data unavailable.",
                    color = TextSecondary, fontSize = 12.sp
                )
            } else {
                var lastDisplayedDate: String? = null
                visibleEvents.forEach { event ->
                    val eventDateKey = analyzerLocalDateKey(event.timeMillis)
                    if (eventDateKey != lastDisplayedDate) {
                        Text(if (eventDateKey == todayKey) "TODAY" else "TOMORROW",
                            color = ElectricCyan, fontSize = 9.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        lastDisplayedDate = eventDateKey
                    }
                    val impactColor = when (event.impact.uppercase(Locale.ROOT)) {
                        "HIGH" -> LossRed
                        "MEDIUM" -> WarningAmber
                        else -> TextSecondary
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text(analyzerLocalTime(event.timeMillis), color = TextSecondary, fontSize = 10.sp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(event.title, color = TextPrimary, fontSize = 11.sp)
                            Text(event.currency, color = TextSecondary, fontSize = 9.sp)
                        }
                        Text(event.impact.uppercase(Locale.ROOT), color = impactColor, fontSize = 9.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    }
                }
            }
            if (lastUpdated > 0L) {
                Text("Last updated: ${analyzerLocalTime(lastUpdated, "dd MMM, HH:mm")}",
                    color = TextSecondary, fontSize = 9.sp)
            }
        }
    }
}

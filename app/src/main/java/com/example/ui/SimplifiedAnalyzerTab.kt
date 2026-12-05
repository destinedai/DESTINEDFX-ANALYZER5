package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.destinedfx.core.broker.DerivInstrumentResolver
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.market.BiquoteService
import com.example.ui.AnalyzerBar
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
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

private fun analyzerHigherTimeframe(timeframe: String): String = when (timeframe.uppercase(Locale.ROOT)) {
    "M1" -> "M5"
    "M5" -> "M15"
    "M15" -> "H1"
    "H1" -> "H4"
    "M30" -> "H4"
    "H4" -> "D1"
    else -> "H1"
}

private fun analyzerDigits(symbol: String): Int = when {
    symbol.contains("JPY", true) -> 3
    symbol.startsWith("XAU", true) -> 2
    symbol.startsWith("BTC", true) || symbol.startsWith("ETH", true) -> 2
    symbol in setOf("US30", "US100", "DE30") -> 1
    else -> 5
}

private fun analyzerPipSize(symbol: String): Double = when {
    symbol.contains("JPY", true) -> 0.01
    symbol.startsWith("XAU", true) -> 0.1
    symbol.startsWith("XAG", true) -> 0.01
    symbol in setOf("US30", "US100", "DE30") -> 1.0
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
    else -> "15m"
}

@Composable
fun SimplifiedAnalyzerTab(viewModel: DestinedFXViewModel, onExportAnalysis: () -> Unit = {}) {
    val secrets = viewModel.app.secretsManager
    // The configured Bridge origin is used only as an anonymous data proxy; no MT5 account
    // profile, credentials, login state, balance, or execution snapshot is read here.
    val bridgeOrigin = remember(secrets) {
        secrets.getManagedMT5ServiceUrl().trim().ifBlank {
            com.example.BuildConfig.MT5_MANAGED_SERVICE_URL
                .takeUnless { it.isBlank() || it == "__CONFIGURATION_REQUIRED__" }.orEmpty()
        }
    }
    val biquote = remember(bridgeOrigin) { com.example.data.market.BiquoteService(bridgeOrigin) }
    val tickUiScope = androidx.compose.runtime.rememberCoroutineScope()
    val symbols = remember { com.example.data.market.BiquoteService.DEFAULT_SYMBOLS }
    var selectedSymbol by remember { mutableStateOf("XAUUSD") }
    var selectedTimeframe by remember { mutableStateOf("M15") }
    var symbolMenuExpanded by remember { mutableStateOf(false) }
    var timeframeMenuExpanded by remember { mutableStateOf(false) }
    var quotes by remember { mutableStateOf<Map<String, com.example.data.market.BiquoteTick>>(emptyMap()) }
    var candles by remember { mutableStateOf<List<AnalyzerBar>>(emptyList()) }
    var clockNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var analyzing by remember { mutableStateOf(false) }
    var analysisRevision by remember { mutableStateOf(0L) }

    LaunchedEffect(biquote, symbols) {
        val stream = biquote.connectTickHub(symbols) { tick ->
            tickUiScope.launch {
                quotes = quotes + (tick.symbol to tick)
                analysisRevision += 1L
            }
        }
        try {
            stream.join()
        } finally {
            stream.cancel()
        }
    }

    LaunchedEffect(biquote, selectedSymbol, selectedTimeframe) {
        val higher = analyzerHigherTimeframe(selectedTimeframe)
        while (true) {
            analyzing = true
            try {
                val lowerRows = biquote.getCandles(selectedSymbol, analyzerInterval(selectedTimeframe), 300)
                    .filter { it.complete }
                    .map { AnalyzerBar(selectedTimeframe, it.openTimeMs, it.open, it.high, it.low, it.close, true) }
                val higherRows = if (higher == selectedTimeframe) emptyList() else {
                    biquote.getCandles(selectedSymbol, analyzerInterval(higher), 300)
                        .filter { it.complete }
                        .map { AnalyzerBar(higher, it.openTimeMs, it.open, it.high, it.low, it.close, true) }
                }
                val rows = (lowerRows + higherRows).sortedBy { it.timestampMs }
                if (rows.isNotEmpty()) candles = rows
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the last complete candle series; the quote stream continues independently.
            } finally {
                analyzing = false
            }
            delay(5_000L)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            clockNowMs = System.currentTimeMillis()
            delay(500L)
        }
    }

    val quote = quotes[selectedSymbol]
    val priceAvailable = quote != null && quote.bid > 0.0 && quote.ask > 0.0 && quote.mid > 0.0
    val quoteLive = quote?.isLive(clockNowMs) == true
    val marketClosed = quote?.marketState.equals("closed", true)
    val displayDigits = analyzerDigits(selectedSymbol)
    val displayedPrice = quote?.mid?.takeIf { priceAvailable }
    val spreadPips = quote?.spread?.takeIf { it.isFinite() && it >= 0.0 }
        ?.div(analyzerPipSize(selectedSymbol))
    val higherTimeframe = analyzerHigherTimeframe(selectedTimeframe)
    val availableCandles = candles.filter { it.complete && it.timestampMs > 0L }
    val signalPrice = quote?.mid?.takeIf { quoteLive && !marketClosed }
    val insight = remember(signalPrice, availableCandles, selectedTimeframe, analysisRevision, quote?.marketState) {
        if (marketClosed) MT5AnalyzerInsight(reason = "Market session closed · last available price shown.")
        else MT5AnalyzerMath.analyze(signalPrice, availableCandles, selectedTimeframe)
    }
    val levelsValid = signalPrice != null &&
        insight.support?.let { it.isFinite() && it > 0.0 } == true &&
        insight.resistance?.let { it.isFinite() && it >= (insight.support ?: Double.POSITIVE_INFINITY) } == true &&
        insight.stopLoss?.let { it.isFinite() && it > 0.0 } == true &&
        insight.takeProfit?.let { it.isFinite() && it > 0.0 } == true
    val statusText = when {
        marketClosed -> "Market Closed"
        quoteLive -> "Live"
        else -> "Reconnecting..."
    }
    val statusColor = when {
        marketClosed -> Color.Gray
        quoteLive -> ProfitGreen
        else -> WarningAmber
    }

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        Text(selectedSymbol, color = TextPrimary, fontSize = 21.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Black,
                            modifier = Modifier.clickable { symbolMenuExpanded = true })
                        DropdownMenu(expanded = symbolMenuExpanded, onDismissRequest = { symbolMenuExpanded = false }) {
                            symbols.forEach { option ->
                                DropdownMenuItem(text = { Text(option) }, onClick = {
                                    selectedSymbol = option
                                    symbolMenuExpanded = false
                                })
                            }
                        }
                    }
                    Text(selectedTimeframe, color = ElectricCyan, fontSize = 13.sp,
                        modifier = Modifier.clickable { timeframeMenuExpanded = true })
                    DropdownMenu(expanded = timeframeMenuExpanded, onDismissRequest = { timeframeMenuExpanded = false }) {
                        listOf("M1", "M5", "M15", "H1", "H4").forEach { option ->
                            DropdownMenuItem(text = { Text(option) }, onClick = {
                                selectedTimeframe = option
                                timeframeMenuExpanded = false
                            })
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(9.dp).background(statusColor, CircleShape))
                    Text(statusText, color = statusColor, fontSize = 10.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                }
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("LIVE PRICE", color = TextSecondary, fontSize = 9.sp)
                        Text(displayedPrice?.let { formatAnalyzerTerminalPrice(it, displayDigits) } ?: "—",
                            color = if (marketClosed) Color.Gray else TextPrimary, fontSize = 27.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Black)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("BID / ASK", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (priceAvailable && quote != null)
                                "${formatAnalyzerTerminalPrice(quote.bid, displayDigits)} / ${formatAnalyzerTerminalPrice(quote.ask, displayDigits)}"
                            else "—",
                            color = if (marketClosed) Color.Gray else TextPrimary, fontSize = 13.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Spread  ${spreadPips?.let { String.format(Locale.US, "%.1f pips", it) } ?: "—"}",
                        color = TextSecondary, fontSize = 10.sp)
                    Text("Change  ${quote?.dayDiffPercent?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"}",
                        color = TextSecondary, fontSize = 10.sp)
                }
                Text(
                    "Time  ${quote?.timestampMs?.takeIf { it > 0L }?.let {
                        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(it))
                    } ?: "—"}",
                    color = TextSecondary, fontSize = 10.sp
                )
                if (analyzing) Text("Analyzing...", color = ElectricCyan, fontSize = 10.sp)
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
            Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("CHART", color = ElectricCyan, fontSize = 10.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Black)
                AnalyzerBrokerCandlestickChart(availableCandles, selectedSymbol, selectedTimeframe,
                    Modifier.fillMaxWidth().height(270.dp))
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("SIGNAL", color = ElectricCyan, fontSize = 11.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Black)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        when {
                            !quoteLive || marketClosed -> "WAIT"
                            insight.trend == "NEUTRAL" -> "WAIT"
                            else -> insight.trend
                        },
                        color = when {
                            !quoteLive || marketClosed -> WarningAmber
                            insight.trend == "BUY" -> ProfitGreen
                            insight.trend == "SELL" -> LossRed
                            else -> WarningAmber
                        },
                        fontSize = 27.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Black)
                    Spacer(Modifier.weight(1f))
                    Text("${if (quoteLive && !marketClosed) insight.confidence else 0}%",
                        color = TextPrimary, fontSize = 21.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                }
                Text(
                    when {
                        marketClosed -> "Market session closed · last available price retained"
                        !quoteLive -> "Waiting for a fresh price update"
                        else -> insight.reason
                    },
                    color = TextSecondary, fontSize = 12.sp)
                Text("${insight.higherTimeframe}  ·  ${insight.lowerTimeframe}",
                    color = TextPrimary, fontSize = 11.sp)
                Text("${insight.structure}  ·  ${insight.marketState}",
                    color = TextSecondary, fontSize = 11.sp)
                if (levelsValid && quoteLive && !marketClosed) {
                    Divider(color = Color(0xFF30394A))
                    AnalyzerLevelValue("Support", insight.support, selectedSymbol)
                    AnalyzerLevelValue("Resistance", insight.resistance, selectedSymbol)
                    AnalyzerLevelValue("SL", insight.stopLoss, selectedSymbol)
                    AnalyzerLevelValue("TP", insight.takeProfit, selectedSymbol)
                }
            }
        }

        EconomicCalendarCard(selectedSymbol)
    }
}

private fun formatAnalyzerTerminalPrice(value: Double, digits: Int): String =
    String.format(Locale.US, "%.${digits.coerceIn(0, 12)}f", value)


@Composable
private fun AnalyzerTradingViewWidget(
    symbol: String,
    timeframe: String,
    modifier: Modifier = Modifier
) {
    val rawCompact = symbol.trim().uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    val knownInstruments = listOf(
        "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
        "EURGBP", "EURJPY", "GBPJPY", "XAUUSD", "XAGUSD", "BTCUSD"
    )
    val compact = knownInstruments.firstOrNull { rawCompact.startsWith(it) || rawCompact.endsWith(it) }
        ?: rawCompact
    val tradingViewSymbol = when (compact) {
        "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
        "EURGBP", "EURJPY", "GBPJPY" -> "OANDA:$compact"
        "XAUUSD" -> "OANDA:XAUUSD"
        "XAGUSD" -> "OANDA:XAGUSD"
        "BTCUSD" -> "COINBASE:BTCUSD"
        else -> ""
    }
    val interval = when (timeframe.uppercase(Locale.ROOT)) {
        "M1" -> "1"; "M5" -> "5"; "M15" -> "15"; "M30" -> "30"
        "H1" -> "60"; "H4" -> "240"; "D1" -> "D"; "W1" -> "W"; else -> "15"
    }
    if (tradingViewSymbol.isBlank()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text("TradingView symbol mapping is unavailable for $symbol.", color = WarningAmber, fontSize = 11.sp)
        }
        return
    }
    val config = remember(tradingViewSymbol, interval) {
        org.json.JSONObject()
            .put("autosize", true)
            .put("symbol", tradingViewSymbol)
            .put("interval", interval)
            .put("timezone", "Etc/UTC")
            .put("theme", "dark")
            .put("style", "1")
            .put("locale", "en")
            .put("allow_symbol_change", false)
            .put("calendar", false)
            .put("details", true)
            .put("hide_side_toolbar", false)
            .put("hide_top_toolbar", false)
            .put("hide_legend", false)
            .put("save_image", false)
            .put("support_host", "https://www.tradingview.com")
            .toString()
    }
    val html = remember(config) {
        """
        <!doctype html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
        <style>html,body,.tradingview-widget-container{margin:0;width:100%;height:100%;background:#10151d;overflow:hidden}
        .tradingview-widget-container__widget{width:100%;height:100%}</style>
        </head><body>
        <div class="tradingview-widget-container">
          <div class="tradingview-widget-container__widget"></div>
          <script type="text/javascript" src="https://s3.tradingview.com/external-embedding/embed-widget-advanced-chart.js" async>
            $config
          </script>
        </div></body></html>
        """.trimIndent()
    }
    AndroidView(
        factory = { ctx -> AnalyzerTradingViewPool.acquire(ctx, html) },
        update = { web ->
            if (web.tag != html) {
                web.tag = html
                web.loadDataWithBaseURL("https://www.tradingview.com/", html, "text/html", "UTF-8", null)
            }
        },
        onRelease = { web -> AnalyzerTradingViewPool.release(web) },
        modifier = modifier
    )
}

@Composable
private fun AnalyzerBrokerCandlestickChart(
    candles: List<AnalyzerBar>,
    symbol: String,
    timeframe: String,
    modifier: Modifier = Modifier
) {
    val visible = remember(candles, symbol, timeframe) {
        candles.filter { it.timeframe.equals(timeframe, true) && it.complete }
            .sortedBy { it.timestampMs }
            .takeLast(60)
    }
    Box(modifier.background(Color(0xFF171B27)), contentAlignment = Alignment.Center) {
        if (visible.size < 2) {
            Text("Loading chart...", color = TextSecondary, fontSize = 12.sp)
        } else {
            Canvas(Modifier.fillMaxSize().padding(12.dp)) {
                val rawLow = visible.minOf { it.low }
                val rawHigh = visible.maxOf { it.high }
                val rawRange = (rawHigh - rawLow).takeIf { it.isFinite() && it > 0.0 } ?: (rawHigh * 0.001)
                val low = rawLow - rawRange * 0.05
                val high = rawHigh + rawRange * 0.05
                val range = (high - low).coerceAtLeast(1e-12)
                fun y(priceValue: Double): Float = ((high - priceValue) / range * size.height.toDouble()).toFloat()
                val slot = size.width / visible.size.toFloat()
                val bodyWidth = (slot * 0.58f).coerceAtLeast(2f)
                val wickWidth = 1.dp.toPx()
                visible.forEachIndexed { index, candle ->
                    val x = (index + 0.5f) * slot
                    val wickColor = if (candle.close >= candle.open) ProfitGreen else LossRed
                    drawLine(wickColor, Offset(x, y(candle.high)), Offset(x, y(candle.low)), strokeWidth = wickWidth)
                    val bodyTop = minOf(y(candle.open), y(candle.close))
                    val bodyHeight = kotlin.math.abs(y(candle.open) - y(candle.close)).coerceAtLeast(2.dp.toPx())
                    drawRect(wickColor, Offset(x - bodyWidth / 2f, bodyTop), Size(bodyWidth, bodyHeight))
                }
            }
        }
    }
}

@Composable
private fun AnalyzerLevelValue(label: String, value: Double?, symbol: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TextSecondary, fontSize = 12.sp)
        Text(value?.let { formatPrice(it, symbol) } ?: "—", color = TextPrimary, fontSize = 13.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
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
package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RectangleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.MyApplication
import com.example.data.market.BIQUOTE_SYMBOLS
import com.example.data.market.MarketEngineClient
import com.example.data.market.MarketEngineSnapshot
import com.example.data.market.MarketEngineVerdict
import com.example.data.market.MarketSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

private val TerminalBackground = Color(0xFF0A0A0A)
private val TerminalPanel = Color(0xFF111111)
private val TerminalLine = Color(0xFF333333)
private val TerminalMuted = Color(0xFF929292)
private val TerminalText = Color(0xFFECECEC)
private val TerminalGreen = Color(0xFF00FF7F)
private val TerminalRed = Color(0xFFFF2D2D)
private val TerminalAmber = Color(0xFFFFB800)
@Suppress("UNUSED_PARAMETER")
@Composable
fun SimplifiedAnalyzerTab(viewModel: DestinedFXViewModel, onExportAnalysis: () -> Unit = {}) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as MyApplication
    val client = remember(app) { MarketEngineClient(app.secretsManager) }
    val feed = remember { MarketSocket() }
    val quotes by feed.quotes.collectAsStateWithLifecycle()
    val connectionStatus by feed.status.collectAsStateWithLifecycle()
    var symbol by remember { mutableStateOf("EURUSD") }
    var timeframe by remember { mutableStateOf("M15") }
    val snapshot = remember(quotes, symbol, timeframe) { feed.snapshot(symbol, timeframe) }
    var verdict by remember { mutableStateOf<MarketEngineVerdict?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var analysisError by remember { mutableStateOf<String?>(null) }
    var previousPrice by remember { mutableStateOf<Double?>(null) }
    var priceDirection by remember { mutableStateOf(0) }
    var clockText by remember { mutableStateOf("--:--:-- WAT") }
    val scope = rememberCoroutineScope()
    val feedRows = remember(quotes) { quotes.values.sortedByDescending { it.timestampMs }.take(18) }

    LaunchedEffect(Unit) { feed.connect() }
    LaunchedEffect(symbol, timeframe) {
        verdict = null
        analysisError = null
        previousPrice = null
        priceDirection = 0
    }
    LaunchedEffect(Unit) {
        val formatter = SimpleDateFormat("HH:mm:ss 'WAT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Africa/Lagos")
        }
        while (true) {
            clockText = formatter.format(Date())
            delay(1_000L)
        }
    }
    LaunchedEffect(snapshot?.timestampMs) {
        val current = snapshot?.mid ?: return@LaunchedEffect
        val previous = previousPrice
        priceDirection = when {
            previous == null || current == previous -> 0
            current > previous -> 1
            else -> -1
        }
        previousPrice = current
    }
    DisposableEffect(client, feed) {
        onDispose {
            feed.close()
            client.close()
        }
    }

    val live = snapshot?.isLive == true && connectionStatus == "LIVE"
    val priceColor by animateColorAsState(
        when (priceDirection) {
            1 -> TerminalGreen
            -1 -> TerminalRed
            else -> TerminalText
        },
        label = "terminal-price"
    )

    Column(
        Modifier.fillMaxSize().background(TerminalBackground).padding(horizontal = 6.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().height(27.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("DESTINEDFX  /  LAGOS DEALING FLOOR", color = TerminalText,
                fontSize = 10.sp, fontWeight = FontWeight.Black, letterSpacing = 1.0.sp,
                fontFamily = FontFamily.Monospace)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(clockText, color = TerminalMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text(if (live) "LIVE" else connectionLabel(connectionStatus),
                    color = if (live) TerminalGreen else TerminalAmber,
                    fontSize = 9.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
            }
        }

        TickerTape(quotes, symbol) { symbol = it }

        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            if (maxWidth >= 760.dp) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    SymbolWatch(quotes, symbol, { symbol = it }, Modifier.width(158.dp).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        PriceBoard(symbol, snapshot, live, priceColor, analyzing, verdict != null) {
                            if (!analyzing && live) {
                                analyzing = true
                                analysisError = null
                                scope.launch {
                                    try {
                                        verdict = client.analyze(symbol, timeframe)
                                    } catch (failure: Exception) {
                                        analysisError = failure.message?.take(120) ?: "Analysis unavailable"
                                    } finally {
                                        analyzing = false
                                    }
                                }
                            }
                        }
                        ChartPanel(symbol, timeframe, snapshot, { timeframe = it },
                            Modifier.weight(1f).fillMaxWidth())
                        TopOfBook(symbol, snapshot)
                        verdict?.let { VerdictPanel(it, symbol) }
                        analysisError?.let { Text(it, color = TerminalAmber, fontSize = 10.sp, maxLines = 2) }
                    }
                    MarketFeedLog(feedRows, Modifier.width(205.dp).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        SymbolWatch(quotes, symbol, { symbol = it }, Modifier.width(104.dp).fillMaxHeight())
                        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            PriceBoard(symbol, snapshot, live, priceColor, analyzing, verdict != null) {
                                if (!analyzing && live) {
                                    analyzing = true
                                    analysisError = null
                                    scope.launch {
                                        try {
                                            verdict = client.analyze(symbol, timeframe)
                                        } catch (failure: Exception) {
                                            analysisError = failure.message?.take(120) ?: "Analysis unavailable"
                                        } finally {
                                            analyzing = false
                                        }
                                    }
                                }
                            }
                            ChartPanel(symbol, timeframe, snapshot, { timeframe = it },
                                Modifier.fillMaxWidth().height(255.dp))
                            TopOfBook(symbol, snapshot)
                            verdict?.let { VerdictPanel(it, symbol) }
                            analysisError?.let { Text(it, color = TerminalAmber, fontSize = 10.sp, maxLines = 2) }
                        }
                    }
                    MarketFeedLog(feedRows, Modifier.fillMaxWidth().height(122.dp))
                }
            }
        }

        if (!live && snapshot == null) {
            Text(connectionHint(connectionStatus), color = TerminalMuted, fontSize = 9.sp,
                fontFamily = FontFamily.Monospace, modifier = Modifier.padding(start = 2.dp))
        }
    }
}

@Composable
private fun TerminalPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier.background(TerminalPanel).border(1.dp, TerminalLine, RectangleShape).padding(6.dp),
        content = content
    )
}

@Composable
private fun TickerTape(
    quotes: Map<String, com.example.data.market.MarketSocketQuote>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().height(42.dp).background(TerminalPanel)
            .border(1.dp, TerminalLine, RectangleShape)
            .horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BIQUOTE_SYMBOLS.forEach { item ->
            val quote = quotes[item]
            Column(Modifier.clickable { onSelect(item) }.padding(horizontal = 7.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(item, color = if (selected == item) TerminalAmber else TerminalMuted,
                    fontSize = 8.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                Text(quote?.let { formatTerminalPrice(it.mid, item) } ?: "—",
                    color = if (quote == null) TerminalMuted else TerminalText,
                    fontSize = 9.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun SymbolWatch(
    quotes: Map<String, com.example.data.market.MarketSocketQuote>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    TerminalPanel(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("MARKET WATCH", color = TerminalText, fontSize = 8.sp, fontWeight = FontWeight.Black)
            Text("${BIQUOTE_SYMBOLS.size}", color = TerminalAmber, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("SYMBOL", color = TerminalMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold)
            Text("MID", color = TerminalMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            items(BIQUOTE_SYMBOLS, key = { it }) { item ->
                val quote = quotes[item]
                val active = selected == item
                Column(
                    Modifier.fillMaxWidth().clickable { onSelect(item) }
                        .background(if (active) Color(0xFF202020) else TerminalPanel)
                        .border(1.dp, if (active) TerminalAmber else TerminalPanel, RectangleShape)
                        .padding(horizontal = 3.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(item, color = if (active) TerminalAmber else TerminalText,
                        fontSize = 8.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, maxLines = 1)
                    Text(quote?.let { formatTerminalPrice(it.mid, item) } ?: "—",
                        color = if (quote == null) TerminalMuted else TerminalText,
                        fontSize = 8.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun PriceBoard(
    symbol: String, snapshot: MarketEngineSnapshot?, live: Boolean, priceColor: Color,
    analyzing: Boolean, hasVerdict: Boolean, onAnalyze: () -> Unit
) {
    TerminalPanel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(symbol, color = TerminalText, fontSize = 13.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace, letterSpacing = 0.7.sp)
                Text(if (live) "LIVE / FRESH QUOTE" else "AWAITING FRESH TICK",
                    modifier = Modifier.testTag("market-live-status"),
                    color = if (live) TerminalGreen else TerminalAmber,
                    fontSize = 7.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("MID / LAST", color = TerminalMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold)
                Text(if (live) formatTerminalPrice(snapshot!!.mid, symbol) else "—",
                    modifier = Modifier.testTag("market-live-price"),
                    color = priceColor, fontSize = 22.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace, letterSpacing = (-0.7).sp)
                Text(if (live) "AGE ${snapshot!!.ageMs}ms" else "NO FRESH TICK",
                    color = if (live) TerminalGreen else TerminalMuted,
                    fontSize = 7.sp, fontFamily = FontFamily.Monospace)
            }
            Button(
                onClick = onAnalyze, enabled = live && !analyzing,
                modifier = Modifier.height(34.dp).border(1.dp, TerminalAmber, RectangleShape),
                shape = RectangleShape,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TerminalBackground, contentColor = TerminalAmber,
                    disabledContainerColor = Color(0xFF202020), disabledContentColor = TerminalMuted
                )
            ) {
                Text(if (analyzing) "RUNNING" else if (hasVerdict) "RE-RUN" else "ANALYZE",
                    fontSize = 9.sp, fontWeight = FontWeight.Black, letterSpacing = 0.5.sp)
            }
        }
    }
}

@Composable
private fun ChartPanel(
    symbol: String, timeframe: String, snapshot: MarketEngineSnapshot?,
    onTimeframe: (String) -> Unit, modifier: Modifier = Modifier
) {
    TerminalPanel(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("$symbol  /  CANDLE CHART", color = TerminalText, fontSize = 9.sp,
                fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
            Text("OHLC / EMA20 / RSI14", color = TerminalMuted, fontSize = 7.sp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            listOf("M5", "M15", "H1", "H4", "D1").forEach { item ->
                val active = timeframe == item
                Box(Modifier.clickable { onTimeframe(item) }
                    .background(if (active) Color(0xFF242424) else TerminalPanel)
                    .border(1.dp, if (active) TerminalAmber else TerminalLine, RectangleShape)
                    .padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(item, color = if (active) TerminalAmber else TerminalMuted,
                        fontSize = 8.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
            }
        }
        MarketCandlestickChart(snapshot, Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("S " + (snapshot?.support?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                color = TerminalGreen, fontSize = 7.sp, fontFamily = FontFamily.Monospace)
            Text("EMA " + (snapshot?.ema20?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                color = TerminalAmber, fontSize = 7.sp, fontFamily = FontFamily.Monospace)
            Text("R " + (snapshot?.resistance?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                color = TerminalRed, fontSize = 7.sp, fontFamily = FontFamily.Monospace)
            Text("RSI " + (snapshot?.rsi14?.let { "%.1f".format(Locale.US, it) } ?: "—"),
                color = TerminalMuted, fontSize = 7.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun TopOfBook(symbol: String, snapshot: MarketEngineSnapshot?) {
    TerminalPanel {
        Text("TOP OF BOOK  /  LEVEL 1", color = TerminalMuted, fontSize = 8.sp,
            fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("BID", color = TerminalGreen, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text(snapshot?.let { formatTerminalPrice(it.bid, symbol) } ?: "—",
                    color = TerminalGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
            Column {
                Text("ASK", color = TerminalRed, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text(snapshot?.let { formatTerminalPrice(it.ask, symbol) } ?: "—",
                    color = TerminalRed, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("SPREAD", color = TerminalAmber, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text(snapshot?.let { formatTerminalPrice(it.spread, symbol) } ?: "—",
                    color = TerminalAmber, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun MarketFeedLog(
    rows: List<com.example.data.market.MarketSocketQuote>,
    modifier: Modifier = Modifier
) {
    TerminalPanel(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("LIVE FEED LOG", color = TerminalText, fontSize = 8.sp, fontWeight = FontWeight.Black)
            Text("WAT", color = TerminalAmber, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.height(4.dp))
        if (rows.isEmpty()) {
            Text("WAITING FOR MARKET EVENTS", color = TerminalMuted, fontSize = 8.sp,
                fontFamily = FontFamily.Monospace)
        } else {
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(rows, key = { it.symbol }) { quote ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${formatFeedTime(quote.timestampMs)}  ${quote.symbol}",
                                color = TerminalMuted, fontSize = 7.sp,
                                fontFamily = FontFamily.Monospace, maxLines = 1)
                            Text(formatTerminalPrice(quote.mid, quote.symbol),
                                color = TerminalText, fontSize = 8.sp,
                                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        }
                        Text("TICK", color = TerminalGreen, fontSize = 7.sp, fontFamily = FontFamily.Monospace)
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(TerminalLine))
                }
            }
        }
    }
}

private fun formatFeedTime(timestampMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("Africa/Lagos")
    }.format(Date(timestampMs))

private fun connectionLabel(status: String): String = when (status) {
    "STALE" -> "RECONNECTING"
    "SERVICE NOT CONFIGURED" -> "ENGINE NOT CONFIGURED"
    "CONNECTION ERROR" -> "CONNECTION ERROR"
    else -> "CONNECTING"
}

private fun connectionHint(status: String): String = when (status) {
    "SERVICE NOT CONFIGURED" -> "Connecting to the live market feed. No stale price is displayed."
    "STALE" -> "No tick is fresh within 5000ms. Waiting for the feed to recover."
    "CONNECTION ERROR" -> "The live market connection could not be established. Reconnecting."
    else -> "Connecting to the live market engine…"
}

@Composable
private fun MarketCandlestickChart(snapshot: MarketEngineSnapshot?, modifier: Modifier = Modifier) {
    val candles = snapshot?.candles.orEmpty().takeLast(75)
    Canvas(modifier.background(TerminalBackground)) {
        drawRect(TerminalBackground)
        val left = 8.dp.toPx()
        val right = size.width - 8.dp.toPx()
        val top = 8.dp.toPx()
        val bottom = size.height - 8.dp.toPx()
        val plotWidth = (right - left).coerceAtLeast(1f)
        val plotHeight = (bottom - top).coerceAtLeast(1f)
        repeat(5) { index ->
            val y = top + plotHeight * index / 4f
            drawLine(TerminalLine, Offset(left, y), Offset(right, y), strokeWidth = 1.dp.toPx())
        }
        if (candles.isEmpty()) return@Canvas
        val minValue = candles.minOf { it.low }
        val maxValue = candles.maxOf { it.high }
        val range = (maxValue - minValue).coerceAtLeast((snapshot?.tickSize ?: 0.00001) * 10.0)
        fun y(price: Double) = bottom - (((price - minValue) / range).toFloat() * plotHeight)
        val slot = plotWidth / candles.size
        val bodyWidth = (slot * 0.56f).coerceIn(1.5.dp.toPx(), 8.dp.toPx())
        snapshot?.support?.takeIf { it in minValue..maxValue }?.let { level ->
            drawLine(TerminalGreen, Offset(left, y(level)), Offset(right, y(level)),
                strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 5f)))
        }
        snapshot?.resistance?.takeIf { it in minValue..maxValue }?.let { level ->
            drawLine(TerminalRed, Offset(left, y(level)), Offset(right, y(level)),
                strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 5f)))
        }
        snapshot?.ema20?.takeIf { it in minValue..maxValue }?.let { level ->
            drawLine(TerminalAmber, Offset(left, y(level)), Offset(right, y(level)),
                strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 4f)))
        }
        candles.forEachIndexed { index, candle ->
            val centerX = left + slot * (index + 0.5f)
            val color = if (candle.close >= candle.open) TerminalGreen else TerminalRed
            drawLine(color, Offset(centerX, y(candle.high)), Offset(centerX, y(candle.low)),
                strokeWidth = 1.dp.toPx(), cap = StrokeCap.Square)
            val bodyTop = min(y(candle.open), y(candle.close))
            val bodyBottom = max(y(candle.open), y(candle.close))
            drawRect(color, Offset(centerX - bodyWidth / 2f, bodyTop),
                Size(bodyWidth, max(bodyBottom - bodyTop, 1.5.dp.toPx())))
        }
        snapshot?.mid?.takeIf { it in minValue..maxValue }?.let { current ->
            drawLine(TerminalText, Offset(left, y(current)), Offset(right, y(current)),
                strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
        }
    }
}

@Composable
private fun VerdictPanel(verdict: MarketEngineVerdict, symbol: String) {
    val directionColor = when (verdict.direction) {
        "LONG" -> TerminalGreen
        "SHORT" -> TerminalRed
        else -> TerminalAmber
    }
    Column(
        Modifier.fillMaxWidth().background(TerminalPanel)
            .border(1.dp, TerminalLine, RectangleShape).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("VERDICT", color = TerminalMuted, fontSize = 9.sp, fontWeight = FontWeight.Black)
            Text(verdict.direction, color = directionColor, fontSize = 20.sp, fontWeight = FontWeight.Black)
            Text("RULE SCORE NOT CALIBRATED", color = TerminalMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().height(5.dp).background(TerminalLine)) {
            Box(Modifier.fillMaxWidth(verdict.confidenceScore.coerceIn(0, 100) / 100f)
                .height(5.dp).background(directionColor))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            LevelCell("ENTRY", verdict.entry?.let { formatTerminalPrice(it, symbol) } ?: "—", Modifier.weight(1f))
            LevelCell("SL", verdict.stopLoss?.let { formatTerminalPrice(it, symbol) } ?: "—", Modifier.weight(1f))
            LevelCell("TP1", verdict.takeProfit?.let { formatTerminalPrice(it, symbol) } ?: "—", Modifier.weight(1f))
            LevelCell("TP2", verdict.takeProfit2?.let { formatTerminalPrice(it, symbol) } ?: "—", Modifier.weight(1f))
        }
        Text(verdict.evidence.take(2).joinToString(" · ").ifBlank { verdict.reason.take(120) },
            color = TerminalText, fontSize = 10.sp, maxLines = 1)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("R:R " + (verdict.rewardToRisk?.let { "%.1f".format(Locale.US, it) } ?: "—"),
                color = TerminalMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            Text("USED " + formatTerminalPrice(verdict.priceUsed, symbol),
                color = TerminalMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            Text("AGE " + verdict.tickAgeMs + "ms", color = TerminalMuted, fontSize = 9.sp,
                fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun LevelCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier.background(TerminalBackground)
            .border(1.dp, TerminalLine, RectangleShape).padding(horizontal = 5.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(label, color = TerminalMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = TerminalText, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace, maxLines = 1)
    }
}

private fun formatTerminalPrice(value: Double, symbol: String): String {
    val decimals = when (symbol.uppercase(Locale.ROOT)) {
        "USDJPY" -> 3
        "XAUUSD", "XAGUSD" -> 2
        else -> 5
    }
    return ("%." + decimals + "f").format(Locale.US, value)
}

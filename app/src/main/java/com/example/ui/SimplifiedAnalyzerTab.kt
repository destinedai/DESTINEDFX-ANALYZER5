package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.MyApplication
import com.example.data.market.MarketEngineClient
import com.example.data.market.MarketSocket
import com.example.data.market.BIQUOTE_SYMBOLS
import com.example.data.market.MarketEngineSnapshot
import com.example.data.market.MarketEngineVerdict
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

private val TerminalBackground = Color(0xFF0A0E14)
private val TerminalPanel = Color(0xFF101720)
private val TerminalLine = Color(0xFF283340)
private val TerminalMuted = Color(0xFF82909E)
private val TerminalText = Color(0xFFE8EDF2)
private val TerminalGreen = Color(0xFF20C77A)
private val TerminalRed = Color(0xFFFF5D68)
private val TerminalAmber = Color(0xFFE6B75A)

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
    var clockText by remember { mutableStateOf("--:--:-- UTC") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { feed.connect() }
    LaunchedEffect(symbol, timeframe) {
        verdict = null
        analysisError = null
        previousPrice = null
        priceDirection = 0
    }
    LaunchedEffect(Unit) {
        val formatter = SimpleDateFormat("HH:mm:ss 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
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
        when (priceDirection) { 1 -> TerminalGreen; -1 -> TerminalRed; else -> TerminalText },
        label = "terminal-price"
    )

    Column(
        Modifier.fillMaxSize().background(TerminalBackground)
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("DESTINEDFX  /  ANALYZER", color = TerminalMuted, fontSize = 10.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(6.dp).clip(RoundedCornerShape(50)).background(
                    if (live) TerminalGreen else TerminalMuted
                ))
                Text(
                    if (live) "LIVE" else connectionLabel(connectionStatus),
                    color = if (live) TerminalGreen else TerminalMuted,
                    fontSize = 9.sp, fontWeight = FontWeight.Bold
                )
            }
        }

        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(TerminalPanel)
                .border(1.dp, TerminalLine, RoundedCornerShape(8.dp)).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BIQUOTE_SYMBOLS.forEach { item ->
                    TextButton(
                        onClick = { symbol = item },
                        modifier = Modifier.height(33.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text(item, color = if (symbol == item) TerminalText else TerminalMuted,
                            fontSize = 9.sp, fontWeight = if (symbol == item) FontWeight.Black else FontWeight.Medium)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf("M5", "M15", "H1", "H4", "D1").forEach { item ->
                    val selected = timeframe == item
                    Box(Modifier.clip(RoundedCornerShape(5.dp))
                        .background(if (selected) Color(0xFF25303B) else Color.Transparent)
                        .border(1.dp, if (selected) TerminalMuted else TerminalLine, RoundedCornerShape(5.dp))) {
                        TextButton(
                            onClick = { timeframe = item }, modifier = Modifier.height(29.dp),
                            contentPadding = PaddingValues(horizontal = 11.dp, vertical = 0.dp)
                        ) {
                            Text(item, color = if (selected) TerminalText else TerminalMuted,
                                fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(clockText, color = TerminalMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(if (live) "LIVE" else connectionLabel(connectionStatus),
                        modifier = Modifier.testTag("market-live-status"),
                        color = if (live) TerminalGreen else TerminalAmber, fontSize = 9.sp,
                        fontWeight = FontWeight.Black, letterSpacing = 1.2.sp)
                    Text(
                        if (live) formatTerminalPrice(snapshot!!.mid, symbol) else "—",
                        modifier = Modifier.testTag("market-live-price"),
                        color = priceColor, fontSize = 32.sp, fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace, letterSpacing = (-1).sp
                    )
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("SPREAD", color = TerminalMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (live) formatTerminalPrice(snapshot!!.spread, symbol) else "—",
                        color = TerminalText, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(if (live) "AGE " + snapshot!!.ageMs + "ms" else "NO FRESH TICK",
                        color = if (live) TerminalGreen else TerminalMuted,
                        fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                }
            }
            Button(
                onClick = {
                    if (!analyzing && live) {
                        analyzing = true
                        analysisError = null
                        scope.launch {
                            try {
                                verdict = client.analyze(symbol, timeframe)
                            } catch (failure: Exception) {
                                analysisError = failure.message?.take(100) ?: "Analysis unavailable"
                            } finally {
                                analyzing = false
                            }
                        }
                    }
                },
                enabled = live && !analyzing,
                modifier = Modifier.fillMaxWidth().height(47.dp),
                shape = RoundedCornerShape(6.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFF1F4F7), contentColor = Color(0xFF0A0E14),
                    disabledContainerColor = Color(0xFF27313B), disabledContentColor = TerminalMuted
                )
            ) {
                Text(
                    if (analyzing) "ANALYZING…" else if (verdict != null) "RE-ANALYZE" else "ANALYZE",
                    fontSize = 13.sp, fontWeight = FontWeight.Black, letterSpacing = 1.2.sp
                )
            }
        }

        Column(
            Modifier.fillMaxWidth().height(330.dp)
                .clip(RoundedCornerShape(8.dp)).background(TerminalPanel)
                .border(1.dp, TerminalLine, RoundedCornerShape(8.dp)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(symbol + "  ·  " + timeframe, color = TerminalText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("OHLC  /  EMA20  /  RSI14", color = TerminalMuted, fontSize = 9.sp)
            }
            MarketCandlestickChart(snapshot, Modifier.fillMaxWidth().weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("S " + (snapshot?.support?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                    color = TerminalGreen, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text("EMA " + (snapshot?.ema20?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                    color = TerminalAmber, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text("R " + (snapshot?.resistance?.let { formatTerminalPrice(it, symbol) } ?: "—"),
                    color = TerminalRed, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text("RSI " + (snapshot?.rsi14?.let { "%.1f".format(Locale.US, it) } ?: "—"),
                    color = TerminalMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }
        }

        verdict?.let { VerdictPanel(it, symbol) }
        analysisError?.let { Text(it, color = TerminalAmber, fontSize = 10.sp, maxLines = 2) }
        if (!live && verdict == null) {
            Text(connectionHint(connectionStatus), color = TerminalMuted, fontSize = 10.sp)
        }
    }
}

private fun connectionLabel(status: String): String = when (status) {
    "STALE" -> "RECONNECTING"
    "SERVICE NOT CONFIGURED" -> "ENGINE NOT CONFIGURED"
    "CONNECTION ERROR" -> "CONNECTION ERROR"
    else -> "CONNECTING"
}

private fun connectionHint(status: String): String = when (status) {
    "SERVICE NOT CONFIGURED" -> "Connecting to the live market feed. No stale price is displayed."
    "STALE" -> "No tick is fresh within 1500ms. Waiting for the feed to recover."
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
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(TerminalPanel)
            .border(1.dp, TerminalLine, RoundedCornerShape(8.dp)).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("VERDICT", color = TerminalMuted, fontSize = 9.sp, fontWeight = FontWeight.Black)
            Text(verdict.direction, color = directionColor, fontSize = 20.sp, fontWeight = FontWeight.Black)
            Text("RULE SCORE NOT CALIBRATED", color = TerminalMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(5.dp)).background(TerminalLine)) {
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
        modifier.clip(RoundedCornerShape(5.dp)).background(TerminalBackground)
            .border(1.dp, TerminalLine, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 6.dp),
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

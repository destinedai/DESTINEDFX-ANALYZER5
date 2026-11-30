package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.market.MarketEngineSnapshot
import com.example.data.market.MarketEngineClient
import com.example.data.market.MarketEngineVerdict
import com.example.data.market.MarketSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

private val analyzerPairs = listOf("EURUSD", "GBPUSD", "USDJPY", "XAUUSD", "BTCUSD")
private val analyzerTimeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuperiorAnalyzerDashboard(viewModel: DestinedFXViewModel) {
    val app = viewModel.app
    val engine = remember(app) { MarketEngineClient(app.secretsManager) }
    val feed = remember { MarketSocket() }
    val quotes by feed.quotes.collectAsStateWithLifecycle()
    val feedStatus by feed.status.collectAsStateWithLifecycle()
    val hostStatus by app.hostAutoConnectStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var symbol by remember { mutableStateOf("EURUSD") }
    var timeframe by remember { mutableStateOf("M15") }
    var pairMenuExpanded by remember { mutableStateOf(false) }
    var verdict by remember { mutableStateOf<MarketEngineVerdict?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("Tap ANALYZE to check the live market.") }

    val snapshot = remember(quotes, symbol, timeframe) {
        feed.snapshot(symbol, timeframe)?.takeIf { it.isLive }
    }
    val side = when {
        verdict?.executable == true && verdict?.direction == "LONG" -> "BUY"
        verdict?.executable == true && verdict?.direction == "SHORT" -> "SELL"
        else -> "WAIT"
    }

    LaunchedEffect(Unit) {
        feed.connect()
    }
    LaunchedEffect(symbol, timeframe, hostStatus) {
        engine.disconnect()
        verdict = null
        reason = "Tap ANALYZE to check the live market."
        if (hostStatus == "CONNECTED") {
            engine.connect(symbol, timeframe)
        }
    }
    DisposableEffect(engine, feed) {
        onDispose {
            engine.close()
            feed.close()
        }
    }

    suspend fun analyzeSelectedMarket() {
        if (analyzing) return
        analyzing = true
        verdict = null
        reason = "Checking fresh market data and the selected timeframe…"
        try {
            val liveQuote = quotes[symbol]?.takeIf {
                System.currentTimeMillis() - it.timestampMs in 0..5_000L
            }
            check(liveQuote != null) { "Live quote unavailable for $symbol. No signal was generated." }
            check(hostStatus == "CONNECTED") { "Analysis engine is not connected. No signal was generated." }

            val result = engine.analyze(symbol, timeframe)
            check(result.symbol == symbol && result.timeframe == timeframe) {
                "The engine returned a different pair or timeframe. Result rejected."
            }
            verdict = result
            reason = result.reason
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            verdict = null
            reason = failure.message?.take(140) ?: "Live analysis unavailable. No signal was generated."
        } finally {
            analyzing = false
        }
    }

    Column(
        modifier = Modifier.fillMaxSize()
            .background(Color(0xFFF7F8FA))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box {
            OutlinedButton(
                onClick = { pairMenuExpanded = true },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF172033))
            ) {
                Text(
                    if (symbol == "XAUUSD") "XAUUSD  ·  GOLD" else symbol,
                    modifier = Modifier.weight(1f),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text("⌄", fontSize = 18.sp)
            }
            DropdownMenu(
                expanded = pairMenuExpanded,
                onDismissRequest = { pairMenuExpanded = false },
                modifier = Modifier.fillMaxWidth(0.9f)
            ) {
                analyzerPairs.forEach { pair ->
                    DropdownMenuItem(
                        text = {
                            Text(if (pair == "XAUUSD") "XAUUSD · GOLD" else pair)
                        },
                        onClick = {
                            symbol = pair
                            pairMenuExpanded = false
                            verdict = null
                        }
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("CHART", color = Color(0xFF697487), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Text(
                        snapshot?.let { formatAnalyzerPrice(it.mid, symbol) } ?: "—",
                        color = Color(0xFF172033), fontSize = 12.sp, fontWeight = FontWeight.SemiBold
                    )
                }
                MiniMarketChart(snapshot)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    analyzerTimeframes.forEach { selected ->
                        FilterChip(
                            selected = timeframe == selected,
                            onClick = {
                                timeframe = selected
                                verdict = null
                            },
                            label = { Text(selected, fontWeight = FontWeight.SemiBold, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF172033),
                                selectedLabelColor = Color.White,
                                containerColor = Color(0xFFF0F2F5),
                                labelColor = Color(0xFF455064)
                            )
                        )
                    }
                }
            }
        }

        Button(
            onClick = { scope.launch { analyzeSelectedMarket() } },
            enabled = !analyzing,
            modifier = Modifier.fillMaxWidth().height(58.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF172033),
                contentColor = Color.White,
                disabledContainerColor = Color(0xFF9AA3B2)
            )
        ) {
            if (analyzing) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
            }
            Text("ANALYZE", fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }

        AnalysisResultCard(
            symbol = symbol,
            timeframe = timeframe,
            side = side,
            confidence = if (side == "WAIT") 0 else verdict?.confidenceScore ?: 0,
            verdict = verdict,
            reason = reason
        )
    }
}

@Composable
private fun MiniMarketChart(snapshot: MarketEngineSnapshot?) {
    val candles = snapshot?.candles?.takeLast(60).orEmpty()
    Canvas(
        modifier = Modifier.fillMaxWidth().height(150.dp)
            .background(Color(0xFFFBFCFD), RoundedCornerShape(9.dp))
    ) {
        if (candles.size < 2) return@Canvas
        val high = candles.maxOf { it.high }
        val low = candles.minOf { it.low }
        val range = (high - low).takeIf { it > 0.0 } ?: return@Canvas
        val pad = 8f
        val chartHeight = size.height - pad * 2
        val chartWidth = size.width - pad * 2
        val first = candles.first().close
        val last = candles.last().close
        val lineColor = if (last >= first) Color(0xFF15966A) else Color(0xFFD44C4C)
        val path = Path()
        candles.forEachIndexed { index, candle ->
            val x = pad + chartWidth * index / (candles.size - 1).toFloat()
            val y = pad + ((high - candle.close) / range).toFloat() * chartHeight
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = lineColor, style = Stroke(width = 2.4f))
        repeat(3) { index ->
            val y = pad + chartHeight * (index + 1) / 4f
            drawLine(Color(0xFFE9EDF2), Offset(pad, y), Offset(size.width - pad, y), 1f)
        }
    }
}

@Composable
private fun AnalysisResultCard(
    symbol: String,
    timeframe: String,
    side: String,
    confidence: Int,
    verdict: MarketEngineVerdict?,
    reason: String
) {
    val tint = when (side) {
        "BUY" -> Color(0xFF14865D)
        "SELL" -> Color(0xFFCC4141)
        else -> Color(0xFF7C8492)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("$symbol · $timeframe", color = Color(0xFF697487), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Column(horizontalAlignment = Alignment.End) {
                    Text(side, color = tint, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                    Text("$confidence% confidence", color = Color(0xFF697487), fontSize = 11.sp)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ResultLevel("ENTRY", verdict?.entry?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                ResultLevel("SL", verdict?.stopLoss?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                ResultLevel("TP1", verdict?.takeProfit?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                ResultLevel("TP2", verdict?.takeProfit2?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
            }
            Text(
                reason.take(140),
                color = Color(0xFF455064),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ResultLevel(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = Color(0xFF8791A1), fontSize = 9.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Color(0xFF172033), fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

private fun formatAnalyzerPrice(value: Double, symbol: String): String {
    val digits = when {
        symbol.endsWith("JPY") -> 3
        symbol in setOf("XAUUSD", "XAGUSD", "XPTUSD", "XPDUSD") -> 2
        symbol in setOf("BTCUSD", "ETHUSD", "US30", "US100", "US500", "USOIL", "UKOIL") -> 2
        else -> 5
    }
    return String.format(Locale.US, "%." + digits + "f", value)
}

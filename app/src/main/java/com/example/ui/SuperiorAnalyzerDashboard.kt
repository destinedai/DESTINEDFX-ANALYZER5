package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import com.example.data.market.MarketEngineCandle
import com.example.data.market.MarketEngineSnapshot
import com.example.data.market.MarketEngineVerdict
import com.example.data.market.parseMarketEngineVerdict
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.trade.VerifiedBrokerQuote
import com.example.data.trade.brokerQuoteTickId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import kotlin.math.abs

internal fun isFreshMt5AnalyzerQuote(identityVerified: Boolean, source: String?, quoteAgeMs: Long): Boolean =
    identityVerified && source == "MT5_TERMINAL" && quoteAgeMs in 0..5_000L

internal fun formatAnalyzerQuoteTimestamp(timestampMs: Long): String {
    require(timestampMs > 0L) { "Invalid MT5 quote timestamp" }
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(timestampMs))
}

internal val analyzerPairs = listOf("EURUSD", "GOLD", "BTCUSD", "US30")
internal val analyzerTimeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuperiorAnalyzerDashboard(viewModel: DestinedFXViewModel) {
    val app = viewModel.app
    val brokerBrand by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val accountMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    val profile = "${brokerBrand}_${accountMode}"
    val client = remember(app, profile, brokerBrand, accountMode) {
        MT5RemoteBridgeClient(
            secrets = app.secretsManager,
            profile = profile,
            accountMode = accountMode,
            brokerBrand = brokerBrand,
            modeArmingPolicy = app.modeArmingPolicy,
            managementIdentityAssertionProvider = { viewModel.issueBridgeIdentityAssertion() },
            sessionName = "analyzer_session",
            storageProfileKey = profile
        )
    }
    val hostStatus by app.hostAutoConnectStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var terminalSnapshot by remember(client) { mutableStateOf<MT5RemoteBridgeClient.Snapshot?>(null) }
    var connectionMessage by remember(client) { mutableStateOf("Waiting for the verified MT5 terminal…") }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var symbol by remember { mutableStateOf("EURUSD") }
    var timeframe by remember { mutableStateOf("M15") }
    var pairMenuExpanded by remember { mutableStateOf(false) }
    var verdict by remember { mutableStateOf<MarketEngineVerdict?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("Choose a pair and tap ANALYZE when its MT5 price is fresh.") }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    LaunchedEffect(client) {
        var nextWakeAttemptMs = 0L
        while (true) {
            val startedAt = System.currentTimeMillis()
            if (app.hostAutoConnectStatus.value !in setOf("CONNECTED", "CONNECTING") &&
                startedAt >= nextWakeAttemptMs) {
                nextWakeAttemptMs = startedAt + 15_000L
                launch { runCatching { app.connectHostFromApp() } }
            }
            try {
                val fresh = client.state()
                terminalSnapshot = fresh
                connectionMessage = when {
                    !fresh.accountVerified -> "MT5 account identity is not verified."
                    !fresh.brokerIdentityVerified -> "Broker identity is not verified."
                    !fresh.terminalOnline || !fresh.terminalConnected -> "MT5 terminal is offline."
                    else -> "MT5 terminal connected."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                connectionMessage = failure.message?.take(120) ?: "MT5 snapshot unavailable."
            }
            delay(1_000L)
        }
    }

    val identityVerified = terminalSnapshot?.let {
        it.accountVerified && it.brokerIdentityVerified && it.terminalOnline &&
            it.terminalConnected && it.heartbeatFresh
    } == true
    val symbolCanonical = if (symbol == "GOLD") "XAUUSD" else symbol
    val aliasSet = if (symbol == "GOLD") setOf("GOLD", "XAUUSD") else setOf(symbolCanonical)
    val matchingQuotes = terminalSnapshot?.brokerQuotes.orEmpty()
        .filter { quoteRow ->
            val brokerSymbol = quoteRow.symbol.uppercase(Locale.ROOT)
            aliasSet.any { alias -> brokerSymbol == alias || brokerSymbol.startsWith(alias) }
        }
    val preferredQuoteSymbol = if (symbol == "GOLD") "XAUUSD" else symbolCanonical
    val quote = matchingQuotes.firstOrNull { it.symbol.equals(preferredQuoteSymbol, true) }
        ?: matchingQuotes.singleOrNull()
    val quoteAgeMs = quote?.let { nowMs - it.timestampMs } ?: Long.MAX_VALUE
    val quoteFresh = isFreshMt5AnalyzerQuote(identityVerified, quote?.source, quoteAgeMs)
    val candles = if (identityVerified && quote != null) {
        terminalSnapshot?.brokerCandles.orEmpty()
            .filter { it.symbol.equals(quote.symbol, ignoreCase = true) && it.timeframe == timeframe && it.complete }
            .sortedBy { it.timestampMs }
    } else emptyList()
    val chartSnapshot = quote?.let {
        val chartCandles = candles.takeLast(500).map { row ->
            MarketEngineCandle(row.timestampMs, row.open, row.high, row.low, row.close, row.volume, row.complete)
        }
        MarketEngineSnapshot(
            symbol = symbolCanonical,
            timeframe = timeframe,
            bid = it.bid,
            ask = it.ask,
            mid = (it.bid + it.ask) / 2.0,
            markPrice = (it.bid + it.ask) / 2.0,
            spread = it.ask - it.bid,
            timestampMs = it.timestampMs,
            ageMs = quoteAgeMs.coerceAtLeast(0L),
            brokerSynced = true,
            candles = chartCandles,
            support = chartCandles.minOfOrNull { candle -> candle.low },
            resistance = chartCandles.maxOfOrNull { candle -> candle.high },
            ema20 = null,
            rsi14 = null,
            tickSize = Math.pow(10.0, -it.digits.toDouble()),
            observedAtMs = nowMs
        )
    }
    val side = when (verdict?.direction) {
        "LONG" -> "BUY"
        "SHORT" -> "SELL"
        else -> "WAIT"
    }
    val quoteLabel = when {
        !identityVerified -> "MT5 NOT VERIFIED"
        quote == null -> "STALE - RECONNECTING"
        quoteAgeMs !in 0..5_000L -> "STALE - RECONNECTING"
        else -> "Live - ${quoteAgeMs / 1_000L} sec ago"
    }
    val displayedPrice = quote?.takeIf { quoteFresh }?.let {
        String.format(Locale.US, "%.${it.digits}f", it.bid)
    } ?: "—"

    suspend fun analyzeSelectedMarket() {
        if (analyzing) return
        analyzing = true
        verdict = null
        reason = "Checking the exact displayed MT5 tick and ${timeframe} candles…"
        try {
            check(identityVerified) { "A fresh identity-verified MT5 account is required. No signal generated." }
            val displayedQuote = requireNotNull(quote) { "STALE - Reconnecting. No signal generated." }
            check(quoteAgeMs in 0..5_000L && displayedQuote.source == "MT5_TERMINAL") {
                "STALE - Reconnecting. No signal generated."
            }
            check(candles.size >= 80) {
                "WAIT - MT5 has only ${candles.size} completed ${timeframe} bars; 80 are required."
            }
            val expectedQuoteId = brokerQuoteTickId(displayedQuote)
            val response = client.analyzeBrokerMarket(symbolCanonical, timeframe, displayedQuote)
            check(response.optString("quote_id") == expectedQuoteId) {
                "The Bridge returned a different broker tick identity. Refresh before retrying."
            }
            val result = parseMarketEngineVerdict(response)
                ?: error("MT5 analysis response failed validation.")
            val displayedBid = displayedQuote.bid
            val priceTolerance = Math.pow(10.0, -displayedQuote.digits.toDouble()) / 2.0
            check(result.symbol == symbolCanonical && result.timeframe == timeframe) {
                "The analysis pair/timeframe differs from the displayed selection."
            }
            check(result.timestampMs == displayedQuote.timestampMs &&
                result.quoteId == expectedQuoteId &&
                abs(result.priceUsed - displayedBid) <= priceTolerance) {
                "Broker price changed between display and analysis. Refresh before retrying."
            }
            verdict = result
            reason = result.reason
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            verdict = null
            reason = failure.message?.take(160) ?: "Verified broker analysis unavailable."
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
                Text(symbol, modifier = Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text("⌄", fontSize = 18.sp)
            }
            DropdownMenu(expanded = pairMenuExpanded, onDismissRequest = { pairMenuExpanded = false }) {
                analyzerPairs.forEach { pair ->
                    DropdownMenuItem(text = { Text(pair) }, onClick = {
                        symbol = pair
                        pairMenuExpanded = false
                        verdict = null
                        reason = "Waiting for the selected MT5 quote and candles."
                    })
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
                    Text("MT5 BROKER BID", color = Color(0xFF697487), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Text(quoteLabel, color = if (quoteFresh) Color(0xFF14865D) else Color(0xFFCC4141),
                        fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                Text(displayedPrice, color = Color(0xFF172033), fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    if (quote != null) "Bid ${quote.bid}  ·  Ask ${quote.ask}  ·  ${quote.symbol}  ·  ${formatAnalyzerQuoteTimestamp(quote.timestampMs)}" else connectionMessage,
                    color = Color(0xFF697487), fontSize = 10.sp
                )
                MiniMarketChart(chartSnapshot)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    analyzerTimeframes.forEach { selected ->
                        FilterChip(
                            selected = timeframe == selected,
                            onClick = {
                                timeframe = selected
                                verdict = null
                                reason = "Waiting for ${selected} MT5 bars."
                            },
                            label = { Text(selected, fontWeight = FontWeight.SemiBold, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF172033), selectedLabelColor = Color.White,
                                containerColor = Color(0xFFF0F2F5), labelColor = Color(0xFF455064)
                            )
                        )
                    }
                }
                Text("${candles.size} completed ${timeframe} bars · source MT5_TERMINAL · session Analyzer",
                    color = Color(0xFF697487), fontSize = 10.sp)
            }
        }

        Button(
            onClick = { scope.launch { analyzeSelectedMarket() } },
            enabled = !analyzing && quoteFresh && candles.size >= 80,
            modifier = Modifier.fillMaxWidth().height(58.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF172033), contentColor = Color.White,
                disabledContainerColor = Color(0xFF9AA3B2)
            )
        ) {
            if (analyzing) {
                CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
            }
            Text("ANALYZE", fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
        AnalysisResultCard(
            symbol = symbol, timeframe = timeframe, side = side,
            confidence = if (side == "WAIT") 0 else verdict?.confidenceScore ?: 0,
            verdict = verdict, reason = reason
        )
        Text(
            if (hostStatus == "CONNECTED") "Engine session ready"
            else "Engine waking in background · ${hostStatus.replace('_', ' ')}",
            color = Color(0xFF7B8493), fontSize = 9.sp
        )
    }
}

@Composable
private fun MiniMarketChart(snapshot: MarketEngineSnapshot?) {
    val candles = snapshot?.candles?.takeLast(80).orEmpty()
    Canvas(Modifier.fillMaxWidth().height(150.dp).background(Color(0xFFFBFCFD), RoundedCornerShape(9.dp))) {
        if (candles.size < 2) return@Canvas
        val high = candles.maxOf { it.high }
        val low = candles.minOf { it.low }
        val range = (high - low).takeIf { it > 0.0 } ?: return@Canvas
        val pad = 8f
        val chartHeight = size.height - pad * 2
        val chartWidth = size.width - pad * 2
        val path = Path()
        candles.forEachIndexed { index, candle ->
            val x = pad + chartWidth * index / (candles.size - 1).toFloat()
            val y = pad + ((high - candle.close) / range).toFloat() * chartHeight
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val color = if (candles.last().close >= candles.first().close) Color(0xFF15966A) else Color(0xFFD44C4C)
        drawPath(path, color = color, style = Stroke(width = 2.4f))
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
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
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
            Text(reason.take(140), color = Color(0xFF455064), fontSize = 12.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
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
        symbol in setOf("XAUUSD", "GOLD", "XAGUSD", "XPTUSD", "XPDUSD") -> 2
        symbol in setOf("BTCUSD", "ETHUSD", "US30", "US100", "US500", "USOIL", "UKOIL") -> 2
        else -> 5
    }
    return String.format(Locale.US, "%.${digits}f", value)
}

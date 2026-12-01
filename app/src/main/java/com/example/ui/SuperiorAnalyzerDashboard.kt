package com.example.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.destinedfx.core.strategy.StrategyRegistry
import com.example.data.market.MarketEngineClient
import com.example.data.market.MarketEngineSnapshot
import com.example.data.market.MarketEngineVerdict
import com.example.ui.chart.TradingViewDisplayOnlyChart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal val analyzerPairGroups = linkedMapOf(
    "MAJOR" to listOf("EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD"),
    "MINOR" to listOf(
        "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
        "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF"
    ),
    "METALS" to listOf("GOLD", "SILVER"),
    "CRYPTO" to listOf("BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD")
)
internal val analyzerPairs = analyzerPairGroups.values.flatten()
internal val analyzerTimeframes = listOf("M1", "M2", "M5", "M15", "M30", "H1", "H4")

internal fun analyzerCanonicalSymbol(symbol: String): String =
    when (symbol.trim().uppercase(Locale.ROOT)) {
        "GOLD" -> "XAUUSD"
        "SILVER" -> "XAGUSD"
        else -> symbol.trim().uppercase(Locale.ROOT)
    }

internal fun isFreshByQuoteTick(source: String?, quoteAgeMs: Long, receiveAgeMs: Long): Boolean =
    source == "BIQUOTE" && quoteAgeMs in 0..5_000L && receiveAgeMs in 0..5_000L

internal fun formatByQuoteTimestamp(timestampMs: Long): String {
    require(timestampMs > 0L) { "Invalid ByQuote timestamp" }
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(timestampMs))
}

private val AnalyzerBackground = Color(0xFF100D19)
private val AnalyzerSurface = Color(0xFF1B1528)
private val AnalyzerBorder = Color(0xFF40304F)
private val AnalyzerGold = Color(0xFFD7B35A)
private val AnalyzerPurple = Color(0xFF9A78D8)
private val AnalyzerText = Color(0xFFF4F0FA)
private val AnalyzerMuted = Color(0xFFAAA0B8)
private val AnalyzerGreen = Color(0xFF55C99A)
private val AnalyzerRed = Color(0xFFFF727B)

@Composable
fun SuperiorAnalyzerDashboard(viewModel: DestinedFXViewModel) {
    val app = viewModel.app
    val client = remember(app) { MarketEngineClient(app.secretsManager) }
    val streamSnapshot by client.snapshot.collectAsStateWithLifecycle()
    val streamStatus by client.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val strategies = remember { StrategyRegistry.allStrategies.filter { it.pythonVersion != null } }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var symbol by remember { mutableStateOf("EURUSD") }
    var timeframe by remember { mutableStateOf("M15") }
    var strategyId by remember { mutableStateOf("smc-confluence-1.0.0") }
    var pairMenuExpanded by remember { mutableStateOf(false) }
    var verdict by remember { mutableStateOf<MarketEngineVerdict?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("Select a strategy and analyze a fresh ByQuote tick.") }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(250L)
        }
    }
    LaunchedEffect(client, symbol, timeframe, viewModel.isPreview) {
        verdict = null
        if (viewModel.isPreview) {
            reason = "PREVIEW · live ByQuote streaming disabled."
            client.disconnect()
        } else {
            reason = "Waiting for ByQuote."
            client.connect(analyzerCanonicalSymbol(symbol), timeframe)
        }
    }
    DisposableEffect(client) {
        onDispose { client.close() }
    }

    val canonicalSymbol = analyzerCanonicalSymbol(symbol)
    val selectedTick = streamSnapshot?.takeIf {
        it.symbol == canonicalSymbol && it.timeframe == timeframe
    }
    val quoteAgeMs = selectedTick?.let { nowMs - it.timestampMs } ?: Long.MAX_VALUE
    val receiveAgeMs = selectedTick?.let { nowMs - it.observedAtMs } ?: Long.MAX_VALUE
    val quoteFresh = selectedTick != null &&
        isFreshByQuoteTick(selectedTick.source, quoteAgeMs, receiveAgeMs)
    val displayedTick = selectedTick?.takeIf { quoteFresh }
    val displayedPrice = displayedTick?.let { formatAnalyzerPrice(it.mid, canonicalSymbol) } ?: "—"
    val selectedStrategy = strategies.firstOrNull { it.id == strategyId }
    val side = when (verdict?.direction) {
        "LONG" -> "BUY"
        "SHORT" -> "SELL"
        else -> "WAIT"
    }

    suspend fun analyzeSelectedTick() {
        if (analyzing) return
        val exactTick = displayedTick
        if (exactTick == null || !isFreshByQuoteTick(
                exactTick.source, nowMs - exactTick.timestampMs, nowMs - exactTick.observedAtMs
            )) {
            verdict = null
            reason = "STALE · ByQuote tick older than five seconds. No analysis requested."
            return
        }
        analyzing = true
        verdict = null
        reason = "Analyzing the selected strategy…"
        try {
            val result = client.analyze(exactTick, strategyId)
            check(result.symbol == exactTick.symbol &&
                result.timeframe == exactTick.timeframe &&
                result.strategyId == strategyId &&
                result.quoteId == exactTick.quoteId &&
                result.timestampMs == exactTick.timestampMs &&
                result.priceUsed == exactTick.mid &&
                result.chartPrice == exactTick.mid) {
                "ByQuote tick or selected strategy changed. Refresh and retry."
            }
            verdict = result
            reason = result.reason
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            verdict = null
            reason = failure.message?.take(140) ?: "ByQuote analysis unavailable."
        } finally {
            analyzing = false
        }
    }

    Column(
        modifier = Modifier.fillMaxSize()
            .background(AnalyzerBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("DESTINEDFX", color = AnalyzerGold, fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold, letterSpacing = 1.7.sp)
                Text("ANALYZER", color = AnalyzerText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Text("BYQUOTE ONLY", color = AnalyzerGold, fontSize = 9.sp,
                fontWeight = FontWeight.Bold, letterSpacing = .8.sp)
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                OutlinedButton(
                    onClick = { pairMenuExpanded = true },
                    modifier = Modifier.fillMaxWidth().height(44.dp).testTag("analyzer_pair_selector"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AnalyzerText)
                ) {
                    Text(symbol, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("⌄", color = AnalyzerGold)
                }
                DropdownMenu(expanded = pairMenuExpanded, onDismissRequest = { pairMenuExpanded = false }) {
                    analyzerPairGroups.forEach { (category, pairs) ->
                        Text(category, color = AnalyzerGold, fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp))
                        pairs.forEach { pair ->
                            DropdownMenuItem(
                                modifier = Modifier.testTag("analyzer_pair_$pair"),
                                text = { Text(pair) },
                                onClick = {
                                    symbol = pair
                                    pairMenuExpanded = false
                                    verdict = null
                                    reason = "Waiting for ByQuote."
                                }
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.weight(1.7f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                analyzerTimeframes.forEach { frame ->
                    FilterChip(
                        selected = timeframe == frame,
                        onClick = {
                            timeframe = frame
                            verdict = null
                            reason = "Waiting for $frame ByQuote data."
                        },
                        label = { Text(frame, fontSize = 10.sp, fontWeight = FontWeight.Bold) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AnalyzerGold,
                            selectedLabelColor = AnalyzerBackground,
                            containerColor = AnalyzerSurface,
                            labelColor = AnalyzerMuted
                        )
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth().height(246.dp),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = AnalyzerSurface)
        ) {
            Column(Modifier.fillMaxSize()) {
                Text("TRADINGVIEW · DISPLAY ONLY", modifier = Modifier.padding(start = 11.dp, top = 7.dp),
                    color = AnalyzerPurple, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = .6.sp)
                TradingViewDisplayOnlyChart(
                    symbol = symbol,
                    timeframe = timeframe,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(11.dp),
            colors = CardDefaults.cardColors(containerColor = AnalyzerSurface),
            border = androidx.compose.foundation.BorderStroke(1.dp, AnalyzerBorder)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("BYQUOTE LIVE", color = AnalyzerMuted, fontSize = 9.sp,
                        fontWeight = FontWeight.Bold, letterSpacing = .7.sp)
                    Text(displayedPrice, modifier = Modifier.testTag("market-live-price"),
                        color = AnalyzerText, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        displayedTick?.let {
                            "BID ${it.bid} · ASK ${it.ask} · ${formatByQuoteTimestamp(it.timestampMs)}"
                        } ?: "STALE · ${streamStatus.replace('_', ' ')}",
                        color = AnalyzerMuted, fontSize = 8.sp
                    )
                }
                Text(if (quoteFresh) "LIVE" else "STALE",
                    modifier = Modifier.testTag("market-live-status"),
                    color = if (quoteFresh) AnalyzerGreen else AnalyzerRed,
                    fontWeight = FontWeight.Bold, fontSize = 10.sp)
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(11.dp),
            colors = CardDefaults.cardColors(containerColor = AnalyzerSurface),
            border = androidx.compose.foundation.BorderStroke(1.dp, AnalyzerBorder)
        ) {
            Column(Modifier.fillMaxWidth().padding(11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("STRATEGY LIBRARY", color = AnalyzerGold, fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold, letterSpacing = .7.sp)
                    Text(selectedStrategy?.name ?: "Select", color = AnalyzerPurple,
                        fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    strategies.forEach { strategy ->
                        FilterChip(
                            selected = strategyId == strategy.id,
                            onClick = {
                                strategyId = strategy.id
                                verdict = null
                                reason = "Strategy selected. Analyze the current ByQuote tick."
                            },
                            label = { Text(strategy.name, fontSize = 9.sp, maxLines = 1) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AnalyzerPurple,
                                selectedLabelColor = AnalyzerText,
                                containerColor = AnalyzerBackground,
                                labelColor = AnalyzerMuted
                            )
                        )
                    }
                }
                Button(
                    onClick = { scope.launch { analyzeSelectedTick() } },
                    enabled = !analyzing && quoteFresh,
                    modifier = Modifier.fillMaxWidth().height(49.dp).testTag("analyzer_analyze"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AnalyzerGold,
                        contentColor = AnalyzerBackground,
                        disabledContainerColor = AnalyzerBorder,
                        disabledContentColor = AnalyzerMuted
                    )
                ) {
                    if (analyzing) {
                        CircularProgressIndicator(
                            color = AnalyzerBackground,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("ANALYZE", fontSize = 14.sp, fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp)
                }
            }
        }

        AnalyzerResultCard(
            symbol = symbol,
            timeframe = timeframe,
            side = side,
            verdict = verdict,
            reason = reason
        )
    }
}

@Composable
private fun AnalyzerResultCard(
    symbol: String,
    timeframe: String,
    side: String,
    verdict: MarketEngineVerdict?,
    reason: String
) {
    val tint = when (side) {
        "BUY" -> AnalyzerGreen
        "SELL" -> AnalyzerRed
        else -> AnalyzerMuted
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(11.dp),
        colors = CardDefaults.cardColors(containerColor = AnalyzerSurface),
        border = androidx.compose.foundation.BorderStroke(1.dp, AnalyzerBorder)
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("$symbol · $timeframe", color = AnalyzerMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                Text(side, color = tint, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                AnalyzerLevel("ENTRY", verdict?.entry?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                AnalyzerLevel("SL", verdict?.stopLoss?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                AnalyzerLevel("TP", verdict?.takeProfit?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
            }
            Text(reason.take(120), color = AnalyzerMuted, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun AnalyzerLevel(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = AnalyzerMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = AnalyzerText, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

private fun formatAnalyzerPrice(value: Double, symbol: String): String {
    val digits = when {
        symbol.endsWith("JPY") -> 3
        symbol in setOf("XAUUSD", "GOLD", "XAGUSD", "SILVER") -> 2
        symbol in setOf("BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD") -> 2
        else -> 5
    }
    return String.format(Locale.US, "%.${digits}f", value)
}

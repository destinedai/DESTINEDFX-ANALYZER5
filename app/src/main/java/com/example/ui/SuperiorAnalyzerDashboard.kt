package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.MyApplication
import com.example.data.AnalysisEntity
import com.example.data.codespaces.CodespacesLifecycleClient
import com.example.data.codespaces.deviceFlowPollIntervalSeconds
import com.example.data.codespaces.nextDeviceFlowPollIntervalSeconds
import com.example.data.market.CalibrationProgress
import com.example.data.market.MarketEngineClient
import com.example.data.market.MarketEngineVerdict
import com.example.data.market.MarketSocket
import com.example.data.market.MarketSocketQuote
import com.example.data.trade.TradeEntity
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private data class AnalyzerMarketCategory(val title: String, val symbols: List<String>)

private val analyzerCategories = listOf(
    AnalyzerMarketCategory("Forex Major", listOf("EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD")),
    AnalyzerMarketCategory("Forex Minor", listOf("EURGBP", "EURJPY", "EURCHF", "EURAUD", "EURCAD", "GBPJPY", "AUDJPY")),
    AnalyzerMarketCategory("Crypto", listOf("BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "LTCUSD")),
    AnalyzerMarketCategory("Metals", listOf("XAUUSD", "XAGUSD", "XPTUSD", "XPDUSD")),
    AnalyzerMarketCategory("Indices", listOf("US30", "US100", "US500", "UK100", "DE40", "JP225", "AU200")),
    AnalyzerMarketCategory("Oil", listOf("USOIL", "UKOIL", "NGAS"))
)
private val analyzerTimeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4")
private val calibratedAnalyzerSymbols = setOf("EURUSD", "XAUUSD", "BTCUSD")
private val serverAnalyzableSymbols = setOf("EURUSD", "GBPUSD", "USDJPY", "XAUUSD", "BTCUSD")

@Composable
fun SuperiorAnalyzerDashboard(
    viewModel: DestinedFXViewModel,
    onExportAnalysis: () -> Unit = {}
) {
    val app = viewModel.app
    val client = remember(app) { MarketEngineClient(app.secretsManager) }
    val feed = remember { MarketSocket() }
    val quotes by feed.quotes.collectAsStateWithLifecycle()
    val feedStatus by feed.status.collectAsStateWithLifecycle()
    val hostStatus by app.hostAutoConnectStatus.collectAsStateWithLifecycle()
    val hostMessage by app.hostAutoConnectMessage.collectAsStateWithLifecycle()
    val history by viewModel.analysisHistory.collectAsStateWithLifecycle()
    val trades by viewModel.tradeHistory.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val github = remember(app) { CodespacesLifecycleClient(app.secretsManager) }

    var categoryIndex by remember { mutableIntStateOf(0) }
    var symbol by remember { mutableStateOf("EURUSD") }
    var timeframe by remember { mutableStateOf("M15") }
    var verdict by remember { mutableStateOf<MarketEngineVerdict?>(null) }
    var analyzing by remember { mutableStateOf(false) }
    var analysisError by remember { mutableStateOf<String?>(null) }
    var analysisElapsedMs by remember { mutableStateOf<Long?>(null) }
    var hasAnalyzed by remember { mutableStateOf(false) }
    var calibration by remember { mutableStateOf<CalibrationProgress?>(null) }
    var calibrationError by remember { mutableStateOf<String?>(null) }
    var deviceAuthorization by remember { mutableStateOf<CodespacesLifecycleClient.DeviceAuthorization?>(null) }
    var hostLoginBusy by remember { mutableStateOf(false) }
    var hostLoginMessage by remember { mutableStateOf("") }
    var githubClientIdDraft by remember {
        mutableStateOf(app.secretsManager.getCodespacesGitHubClientId())
    }
    val githubClientIdMissing = com.example.BuildConfig.CODESPACES_GITHUB_CLIENT_ID.isBlank() &&
        githubClientIdDraft.isBlank()

    val quote = quotes[symbol]?.takeIf {
        System.currentTimeMillis() - it.timestampMs in 0..5_000L
    }
    val side = when {
        verdict?.executable == true && verdict?.direction == "LONG" -> "BUY"
        verdict?.executable == true && verdict?.direction == "SHORT" -> "SELL"
        else -> "WAIT"
    }
    val sideColor = when (side) {
        "BUY" -> Color(0xFF1FA971)
        "SELL" -> Color(0xFFE05252)
        else -> Color(0xFF858B98)
    }

    suspend fun executeAnalysis() {
        if (analyzing) return
        if (hostStatus != "CONNECTED") {
            analysisError = "Host session is not connected. Reconnect the saved session inside this screen."
            verdict = null
            return
        }
        if (symbol !in serverAnalyzableSymbols) {
            analysisError = "Verified analysis for $symbol is not enabled on the server yet. No signal was invented."
            verdict = null
            hasAnalyzed = false
            return
        }
        analyzing = true
        analysisError = null
        val started = System.currentTimeMillis()
        try {
            val result = client.analyze(symbol, timeframe)
            check(result.symbol == symbol && result.timeframe == timeframe) {
                "Server returned a different symbol or timeframe; result rejected."
            }
            verdict = result
            hasAnalyzed = true
            analysisElapsedMs = System.currentTimeMillis() - started
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            verdict = null
            analysisError = failure.message?.take(150) ?: "Analysis could not be verified."
        } finally {
            analyzing = false
        }
    }

    LaunchedEffect(Unit) { feed.connect() }
    LaunchedEffect(symbol, timeframe, hostStatus) {
        client.connect(symbol, timeframe)
        verdict = null
        hasAnalyzed = false
    }
    LaunchedEffect(symbol, hostStatus) {
        calibration = null
        calibrationError = null
        if (symbol !in calibratedAnalyzerSymbols || hostStatus != "CONNECTED") {
            if (symbol !in calibratedAnalyzerSymbols) {
                calibrationError = "Current M15 collector tracks EURUSD, XAUUSD and BTCUSD only."
            }
            return@LaunchedEffect
        }
        while (isActive) {
            try {
                calibration = client.calibrationStatus(symbol)
                calibrationError = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                calibrationError = failure.message?.take(120) ?: "Calibration status unavailable."
            }
            delay(5_000L)
        }
    }
    LaunchedEffect(hasAnalyzed, symbol, timeframe, hostStatus) {
        if (!hasAnalyzed || hostStatus != "CONNECTED") return@LaunchedEffect
        while (isActive) {
            delay(5_000L)
            executeAnalysis()
        }
    }
    LaunchedEffect(deviceAuthorization?.deviceCode) {
        val authorization = deviceAuthorization ?: return@LaunchedEffect
        val expiresAt = System.currentTimeMillis() + authorization.expiresInSeconds * 1_000L
        var interval = deviceFlowPollIntervalSeconds(authorization.intervalSeconds, authorization.expiresInSeconds)
        while (System.currentTimeMillis() < expiresAt) {
            delay(interval * 1_000L)
            if (deviceAuthorization?.deviceCode != authorization.deviceCode) return@LaunchedEffect
            try {
                val result = github.checkDeviceAuthorization(authorization.deviceCode)
                hostLoginMessage = result.message
                if (result.authorized) {
                    deviceAuthorization = null
                    hostLoginBusy = true
                    try {
                        app.connectHostFromApp()
                        hostLoginMessage = "Host is connected. Analyzer is ready."
                    } catch (failure: Exception) {
                        hostLoginMessage = failure.message ?: "Host wake was not confirmed."
                    } finally {
                        hostLoginBusy = false
                    }
                    return@LaunchedEffect
                }
                if (result.slowDown) {
                    interval = nextDeviceFlowPollIntervalSeconds(interval, authorization.expiresInSeconds)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                hostLoginMessage = failure.message ?: "GitHub sign-in did not complete."
                deviceAuthorization = null
                return@LaunchedEffect
            }
        }
        if (deviceAuthorization?.deviceCode == authorization.deviceCode) {
            deviceAuthorization = null
            hostLoginMessage = "Sign-in expired. Tap to Login Again."
        }
    }
    DisposableEffect(client, feed) {
        onDispose {
            client.close()
            feed.close()
        }
    }

    Column(
        Modifier.fillMaxSize().background(Color(0xFF0B1019)).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("DESTINEDFX ANALYZER", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Black)
                Text("MARKET STRUCTURE · LIVE QUOTES · VERIFIED SIGNALS",
                    color = Color(0xFF8DA1B9), fontSize = 8.sp, fontWeight = FontWeight.Bold)
            }
            Surface(color = if (feedStatus == "LIVE") Color(0xFF123B2E) else Color(0xFF282D38),
                shape = RoundedCornerShape(50)) {
                Text(if (feedStatus == "LIVE") "FEED LIVE" else feedStatus,
                    color = if (feedStatus == "LIVE") Color(0xFF58D7A4) else Color(0xFFADB6C5),
                    fontSize = 8.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
            }
        }

        HostSessionPanel(
            status = hostStatus,
            message = hostMessage,
            clientIdMissing = githubClientIdMissing,
            clientIdDraft = githubClientIdDraft,
            onClientIdDraft = { githubClientIdDraft = it },
            onSaveClientId = {
                val saved = app.secretsManager.saveCodespacesGitHubClientId(githubClientIdDraft)
                hostLoginMessage = if (saved) "GitHub App Client ID saved securely." else "Enter a valid public GitHub App Client ID."
            },
            loginMessage = hostLoginMessage,
            deviceAuthorization = deviceAuthorization,
            busy = hostLoginBusy,
            onLogin = {
                scope.launch {
                    hostLoginBusy = true
                    try {
                        val request = github.beginDeviceAuthorization()
                        deviceAuthorization = request
                        hostLoginMessage = "Approve the one-time GitHub code. Host wake starts automatically after approval."
                        runCatching { uriHandler.openUri(request.verificationUri) }
                            .onFailure { hostLoginMessage = "Open GitHub device approval to sign in; the app will check automatically." }
                    } catch (failure: Exception) {
                        hostLoginMessage = failure.message ?: "Sign-in could not start."
                    } finally {
                        hostLoginBusy = false
                    }
                }
            }
        )

        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("MARKET", color = Color(0xFF8DA1B9), fontSize = 9.sp, fontWeight = FontWeight.Black)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                analyzerCategories.forEachIndexed { index, category ->
                    FilterChip(
                        selected = categoryIndex == index,
                        onClick = {
                            categoryIndex = index
                            symbol = category.symbols.first()
                            verdict = null
                            hasAnalyzed = false
                        },
                        label = { Text(category.title, fontSize = 9.sp) }
                    )
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                analyzerCategories[categoryIndex].symbols.forEach { pair ->
                    FilterChip(
                        selected = symbol == pair,
                        onClick = {
                            symbol = pair
                            verdict = null
                            hasAnalyzed = false
                        },
                        label = { Text(pair, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("TIMEFRAME", color = Color(0xFF8DA1B9), fontSize = 9.sp, fontWeight = FontWeight.Black)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                analyzerTimeframes.forEach { item ->
                    FilterChip(
                        selected = timeframe == item,
                        onClick = {
                            timeframe = item
                            verdict = null
                            hasAnalyzed = false
                        },
                        label = { Text(item, fontWeight = FontWeight.Bold, fontSize = 10.sp) }
                    )
                }
            }
        }

        Button(
            onClick = { scope.launch { executeAnalysis() } },
            enabled = !analyzing && hostStatus == "CONNECTED",
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF14B8A6),
                contentColor = Color(0xFF07131B),
                disabledContainerColor = Color(0xFF27313E),
                disabledContentColor = Color(0xFF8B95A5)
            )
        ) {
            if (analyzing) CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp,
                modifier = Modifier.height(20.dp).width(20.dp))
            else Text("ANALYZE", fontWeight = FontWeight.Black, fontSize = 18.sp, letterSpacing = 1.5.sp)
        }

        SignalResultCard(
            symbol = symbol, timeframe = timeframe, quote = quote,
            verdict = verdict, side = side, tint = sideColor,
            analyzing = analyzing, analysisError = analysisError,
            elapsedMs = analysisElapsedMs
        )

        TradeReviewPanel(history = history, trades = trades, calibration = calibration,
            calibrationError = calibrationError, onExport = onExportAnalysis)
    }
}

@Composable
private fun HostSessionPanel(
    status: String,
    message: String,
    clientIdMissing: Boolean,
    clientIdDraft: String,
    onClientIdDraft: (String) -> Unit,
    onSaveClientId: () -> Unit,
    loginMessage: String,
    deviceAuthorization: CodespacesLifecycleClient.DeviceAuthorization?,
    busy: Boolean,
    onLogin: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF141D2A)),
        shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("HOST / CORE", color = Color.White, fontWeight = FontWeight.Black, fontSize = 10.sp)
                Text(if (status == "CONNECTED") "CONNECTED" else status.replace('_', ' '),
                    color = if (status == "CONNECTED") Color(0xFF55D7A2) else Color(0xFFFFC16B),
                    fontSize = 9.sp, fontWeight = FontWeight.Black)
            }
            Text(message.ifBlank { "Connecting to the saved DestinedFX host…" },
                color = Color(0xFF9EADBF), fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (clientIdMissing && deviceAuthorization == null) {
                OutlinedTextField(
                    value = clientIdDraft,
                    onValueChange = onClientIdDraft,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("GitHub App public Client ID") }
                )
                Button(onClick = onSaveClientId, modifier = Modifier.fillMaxWidth()) {
                    Text("SAVE SIGN-IN SETUP")
                }
            }
            if (deviceAuthorization != null) {
                Text("One-time GitHub approval code: ${deviceAuthorization.userCode}",
                    color = Color.White, fontWeight = FontWeight.Black, fontSize = 14.sp)
                Text("Approve this device once. The app checks authorization and then wakes the host.",
                    color = Color(0xFF9EADBF), fontSize = 8.sp)
            } else if (status != "CONNECTED" && status != "CONNECTING") {
                Button(enabled = !busy && !clientIdMissing, onClick = onLogin, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF345F88))) {
                    Text(if (status == "SESSION_EXPIRED") "TAP TO LOGIN AGAIN" else "CONNECT HOST ONCE",
                        fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
            } else if (busy || status == "CONNECTING") {
                CircularProgressIndicator(strokeWidth = 2.dp,
                    modifier = Modifier.height(18.dp).width(18.dp))
            }
            if (loginMessage.isNotBlank()) {
                Text(loginMessage, color = Color(0xFFFFC16B), fontSize = 8.sp)
            }
        }
    }
}

@Composable
private fun SignalResultCard(
    symbol: String,
    timeframe: String,
    quote: MarketSocketQuote?,
    verdict: MarketEngineVerdict?,
    side: String,
    tint: Color,
    analyzing: Boolean,
    analysisError: String?,
    elapsedMs: Long?
) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF141D2A)),
        shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("$symbol · $timeframe", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Black)
                    Text("CURRENT PRICE  ${quote?.let { formatAnalyzerPrice(it.mid, symbol) } ?: "—"}",
                        color = Color(0xFF9EADBF), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(side, color = tint, fontSize = 24.sp, fontWeight = FontWeight.Black)
                    val confidence = if (side == "WAIT") 0 else verdict?.confidenceScore ?: 0
                    Text("$confidence% CONFIDENCE", color = tint, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                PriceLevel("SPREAD", quote?.let { formatAnalyzerPrice(it.spread, symbol) } ?: "—")
                PriceLevel("ENTRY", verdict?.entry?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                PriceLevel("SL", verdict?.stopLoss?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                PriceLevel("TP1", verdict?.takeProfit?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
                PriceLevel("TP2", verdict?.takeProfit2?.takeIf { side != "WAIT" }?.let { formatAnalyzerPrice(it, symbol) } ?: "—")
            }
            Text(
                when {
                    analyzing -> "Verifying the selected $timeframe market setup…"
                    analysisError != null -> analysisError
                    verdict == null -> "Tap ANALYZE. BUY/SELL stays blocked until empirical calibration passes."
                    else -> verdict.reason
                },
                color = if (analysisError != null) Color(0xFFFFC16B) else Color(0xFFCED8E5),
                fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("LIVE SPREAD · TICK AGE ${quote?.let { (System.currentTimeMillis() - it.timestampMs).coerceAtLeast(0L).toString() + "ms" } ?: "—"}",
                    color = Color(0xFF8494A8), fontSize = 8.sp)
                Text(elapsedMs?.let { "ANALYSIS ${it}ms" } ?: "SERVER RESULT ONLY",
                    color = Color(0xFF8494A8), fontSize = 8.sp)
            }
        }
    }
}

@Composable
private fun PriceLevel(label: String, value: String) {
    Column(
        modifier = Modifier.background(Color(0xFF0B131E), RoundedCornerShape(7.dp))
            .border(1.dp, Color(0xFF263447), RoundedCornerShape(7.dp))
            .padding(horizontal = 6.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(label, color = Color(0xFF8293A8), fontSize = 7.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TradeReviewPanel(
    history: List<AnalysisEntity>,
    trades: List<TradeEntity>,
    calibration: CalibrationProgress?,
    calibrationError: String?,
    onExport: () -> Unit
) {
    val midnight = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    val resolved = trades.filter { it.status.equals("CLOSED", ignoreCase = true) }
    val closedToday = resolved.filter { (it.closeTimestamp ?: it.timestamp) >= midnight }
    val dailyPnl = closedToday.sumOf { it.plAmount }
    val sample = resolved.sortedByDescending { it.closeTimestamp ?: it.timestamp }.take(20)
    val winRate = if (sample.isEmpty()) null else sample.count { it.plAmount > 0.0 }.toDouble() * 100.0 / sample.size
    val openCount = trades.count { it.status.equals("OPEN", ignoreCase = true) }

    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF111A27)),
        shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("TRADE REVIEW", color = Color.White, fontWeight = FontWeight.Black, fontSize = 11.sp)
                OutlinedButton(onClick = onExport,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("EXPORT", fontSize = 8.sp)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricCell("OPEN TRADES", openCount.toString())
                MetricCell("DAILY P/L", String.format(Locale.US, "%.2f", dailyPnl))
                MetricCell("WIN RATE", winRate?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—")
                MetricCell("CLOSED", resolved.size.toString())
            }
            Text("M15 CALIBRATION · BUY/SELL LOCK", color = Color(0xFF91A4BA),
                fontSize = 8.sp, fontWeight = FontWeight.Black)
            if (calibration != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Completed bars", color = Color(0xFFB9C5D4), fontSize = 9.sp)
                    Text("${calibration.completedBars}/${calibration.minimumBars}",
                        color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
                Box(Modifier.fillMaxWidth().height(6.dp)
                    .background(Color(0xFF263447), RoundedCornerShape(4.dp))) {
                    Box(Modifier.fillMaxWidth(
                        calibration.completedBars.toFloat().div(calibration.minimumBars.coerceAtLeast(1)).coerceIn(0f, 1f)
                    ).height(6.dp).background(Color(0xFF14B8A6), RoundedCornerShape(4.dp)))
                }
                Text("LONG  ${calibration.longTrades}/${calibration.minimumDirectionalTrades} trades · Wilson ${calibration.longWilsonLowerBound}/${calibration.minimumWilsonLowerBound}",
                    color = Color(0xFFB9C5D4), fontSize = 8.sp)
                Text("SHORT ${calibration.shortTrades}/${calibration.minimumDirectionalTrades} trades · Wilson ${calibration.shortWilsonLowerBound}/${calibration.minimumWilsonLowerBound}",
                    color = Color(0xFFB9C5D4), fontSize = 8.sp)
                Text("Progress ${calibration.progressPercent}% · ${calibration.backtestStatus}",
                    color = if (calibration.calibratedDirections.isNotEmpty()) Color(0xFF55D7A2) else Color(0xFFFFC16B),
                    fontSize = 8.sp, fontWeight = FontWeight.Bold)
            } else {
                Text(calibrationError ?: "Waiting for public M15 calibration counters.",
                    color = Color(0xFFFFC16B), fontSize = 8.sp)
            }
            Text("LAST SIGNALS", color = Color(0xFF91A4BA), fontSize = 8.sp, fontWeight = FontWeight.Black)
            if (history.isEmpty()) {
                Text("No saved signals in the local journal yet.", color = Color(0xFF8392A6), fontSize = 9.sp)
            } else {
                history.take(20).forEach { signal ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${signal.symbol} · ${signal.timeframe}", color = Color.White, fontSize = 9.sp)
                        Text(signal.signal, color = when (signal.signal.uppercase()) {
                            "BUY" -> Color(0xFF55D7A2)
                            "SELL" -> Color(0xFFE05252)
                            else -> Color(0xFF9AA4B2)
                        }, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Text("Metrics use the on-device trade journal; broker account P/L is never guessed.",
                color = Color(0xFF77889E), fontSize = 7.sp)
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Color(0xFF8191A5), fontSize = 7.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Black)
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

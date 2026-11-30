package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.market.CalibrationProgress
import com.example.data.market.MarketEngineClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Calendar
import java.util.Locale

@Composable
fun TradeReviewScreen(viewModel: DestinedFXViewModel) {
    val app = viewModel.app
    val client = remember(app) { MarketEngineClient(app.secretsManager) }
    val history by viewModel.analysisHistory.collectAsStateWithLifecycle()
    val trades by viewModel.tradeHistory.collectAsStateWithLifecycle()
    val hostStatus by app.hostAutoConnectStatus.collectAsStateWithLifecycle()
    val mt5Snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val mockProof = remember { DestinedFXProofHarness.runMock() }
    val mockPassed = mockProof.count { it.passed }
    var calibration by remember { mutableStateOf<Map<String, CalibrationProgress>>(emptyMap()) }

    LaunchedEffect(Unit) { viewModel.startSelectedMt5AnalyzerBridgeMonitor() }

    LaunchedEffect(hostStatus) {
        if (hostStatus != "CONNECTED") {
            calibration = emptyMap()
            return@LaunchedEffect
        }
        while (isActive) {
            val refreshed = mutableMapOf<String, CalibrationProgress>()
            listOf("EURUSD", "XAUUSD", "BTCUSD").forEach { symbol ->
                try {
                    refreshed[symbol] = client.calibrationStatus(symbol)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Missing verified data stays absent; no estimates are substituted.
                }
            }
            calibration = refreshed
            delay(5_000L)
        }
    }
    DisposableEffect(client) {
        onDispose { client.close() }
    }

    val midnight = remember {
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    val resolved = trades.filter { it.status.equals("CLOSED", ignoreCase = true) }
    val closedToday = resolved.filter { (it.closeTimestamp ?: it.timestamp) >= midnight }
    val dailyPnl = closedToday.sumOf { it.plAmount }
    val lastTwenty = resolved.sortedByDescending { it.closeTimestamp ?: it.timestamp }.take(20)
    val winRate = if (lastTwenty.isEmpty()) null
        else lastTwenty.count { it.plAmount > 0.0 } * 100.0 / lastTwenty.size
    val mt5Fresh = mt5Snapshot?.let {
        it.connected && it.terminalConnected && it.heartbeatFresh && it.snapshotsValid
    } == true
    val mt5Open = if (mt5Fresh) mt5Snapshot?.positions.orEmpty().filter {
        it.optBoolean("managed_by_ea", false)
    } else emptyList()
    val realMt5Verified = mt5Snapshot?.let {
        it.connected && it.accountVerified && it.brokerIdentityVerified && it.terminalConnected &&
            it.heartbeatFresh && it.snapshotsValid && it.balance != null && it.equity != null &&
            it.margin != null && it.marginLevel != null && it.freeMargin != null
    } == true
    val realHeartbeatAt = mt5Snapshot?.raw?.optString("last_heartbeat_at")?.takeIf { it.isNotBlank() }

    Column(
        Modifier.fillMaxSize().background(Color(0xFFF7F8FA))
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PROOF REPORT", color = Color(0xFF172033), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("MOCK PROOF PASS · $mockPassed/10",
                    color = if (mockPassed == 10) Color(0xFF16875D) else Color(0xFFCC4141),
                    fontSize = 12.sp, fontWeight = FontWeight.Bold)
                mockProof.forEach { proof ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${proof.number}. ${proof.name}", color = Color(0xFF455064), fontSize = 10.sp,
                            modifier = Modifier.weight(1f))
                        Text(if (proof.passed) "PASS" else "FAIL",
                            color = if (proof.passed) Color(0xFF16875D) else Color(0xFFCC4141),
                            fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Text(if (realMt5Verified) "REAL MT5 VERIFIED" else "REAL NOT CONNECTED YET - MOCK PASS",
                    color = if (realMt5Verified) Color(0xFF16875D) else Color(0xFF8A93A1),
                    fontSize = 11.sp, fontWeight = FontWeight.Bold)
                if (realMt5Verified) {
                    Text("Balance ${mt5Snapshot?.currency} ${mt5Snapshot?.balance} · Equity ${mt5Snapshot?.equity}",
                        color = Color(0xFF455064), fontSize = 10.sp)
                    Text("Margin ${mt5Snapshot?.margin} · Margin Level ${mt5Snapshot?.marginLevel}% · Free Margin ${mt5Snapshot?.freeMargin}",
                        color = Color(0xFF455064), fontSize = 10.sp)
                    Text("Heartbeat: ${realHeartbeatAt ?: "timestamp unavailable"}",
                        color = Color(0xFF667286), fontSize = 9.sp)
                }
                Text("MOCK is simulated only. REAL values appear only from a fresh identity-verified MT5 heartbeat.",
                    color = Color(0xFF8A93A1), fontSize = 9.sp)
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("TRADE REVIEW", color = Color(0xFF172033), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    ReviewMetric("OPEN MT5", if (mt5Fresh) mt5Open.size.toString() else "—")
                    ReviewMetric("DAILY P/L", if (resolved.isNotEmpty()) String.format(Locale.US, "%.2f", dailyPnl) else "—")
                    ReviewMetric("WIN RATE", winRate?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—")
                    ReviewMetric("CLOSED", resolved.size.toString())
                }
                if (mt5Fresh) {
                    Text(
                        "Live MT5 · " + mt5Snapshot?.currency.orEmpty() +
                            " · Balance " + (mt5Snapshot?.balance?.toString() ?: "—") +
                            " · Equity " + (mt5Snapshot?.equity?.toString() ?: "—"),
                        color = Color(0xFF667286), fontSize = 10.sp
                    )
                } else {
                    Text("Account metrics appear after a fresh, identity-verified MT5 heartbeat.",
                        color = Color(0xFF8A93A1), fontSize = 10.sp)
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("CALIBRATION", color = Color(0xFF172033), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text("M15 · 80 completed bars · 20 resolved trades · 70% 95% Wilson lower bound",
                    color = Color(0xFF667286), fontSize = 10.sp)
                listOf("EURUSD", "XAUUSD", "BTCUSD").forEach { symbol ->
                    val item = calibration[symbol]
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(if (symbol == "XAUUSD") "XAUUSD / GOLD" else symbol,
                                color = Color(0xFF172033), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(item?.let { it.completedBars.toString() + "/" + it.minimumBars + " bars" } ?: "—",
                                color = Color(0xFF667286), fontSize = 10.sp)
                        }
                        val fraction = ((item?.completedBars ?: 0).toFloat() /
                            (item?.minimumBars ?: 80).coerceAtLeast(1)).coerceIn(0f, 1f)
                        Box(Modifier.fillMaxWidth().height(5.dp)
                            .background(Color(0xFFE8ECF1), RoundedCornerShape(4.dp))) {
                            Box(Modifier.fillMaxWidth(fraction).height(5.dp)
                                .background(Color(0xFF23845E), RoundedCornerShape(4.dp)))
                        }
                        Text(
                            item?.let {
                                "BUY " + it.longTrades + "/20 · Wilson " + it.longWilsonLowerBound +
                                    "%   SELL " + it.shortTrades + "/20 · Wilson " + it.shortWilsonLowerBound + "%"
                            } ?: "Waiting for verified calibration data.",
                            color = Color(0xFF667286), fontSize = 9.sp
                        )
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("LAST 20 SIGNALS", color = Color(0xFF172033), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (history.isEmpty()) {
                    Text("No saved signals yet.", color = Color(0xFF8A93A1), fontSize = 11.sp)
                } else {
                    history.take(20).forEach { signal ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(signal.symbol + " · " + signal.timeframe,
                                    color = Color(0xFF172033), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                Text(signal.signal, color = when (signal.signal.uppercase()) {
                                    "BUY" -> Color(0xFF16875D)
                                    "SELL" -> Color(0xFFCC4141)
                                    else -> Color(0xFF7C8492)
                                }, fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("RECENT CLOSED TRADES", color = Color(0xFF172033), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (lastTwenty.isEmpty()) {
                    Text("No resolved trades in the local trade journal.", color = Color(0xFF8A93A1), fontSize = 11.sp)
                } else {
                    lastTwenty.forEach { trade ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(trade.symbol + " · " + trade.positionType,
                                color = Color(0xFF172033), fontSize = 11.sp)
                            Text(String.format(Locale.US, "%.2f", trade.plAmount),
                                color = if (trade.plAmount >= 0.0) Color(0xFF16875D) else Color(0xFFCC4141),
                                fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewMetric(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = Color(0xFF8A93A1), fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Color(0xFF172033), fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

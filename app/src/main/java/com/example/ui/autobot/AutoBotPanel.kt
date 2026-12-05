package com.example.ui.autobot

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.destinedfx.core.autobot.AccountMode
import com.destinedfx.core.autobot.AutoBotUniverse
import com.destinedfx.core.autobot.AutoTraderEngine
import com.destinedfx.core.autobot.BotLogEntry
import com.destinedfx.core.autobot.BridgeMode
import com.destinedfx.core.autobot.LogFilter
import com.destinedfx.core.autobot.LogKind
import com.destinedfx.core.autobot.LogTone
import com.destinedfx.core.autobot.SessionSnapshot
import com.destinedfx.core.autobot.SignalAction
import com.example.autobot.AutoBotRuntime
import com.example.ui.theme.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

val GoldWaiting = Color(0xFFF0B90B)

/** LIVE MT5 | SIMULATED switch shown at the top of the Bot and Trade Review tabs. */
@Composable
fun BridgeModeSwitch(modifier: Modifier = Modifier) {
    val mode by AutoBotRuntime.bridgeMode.collectAsStateWithLifecycle()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(DarkSurface)
            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        BridgeMode.entries.forEach { m ->
            val selected = m == mode
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) ElectricCyan else Color.Transparent)
                    .clickableNoRipple { AutoBotRuntime.setBridgeMode(m) }
                    .padding(vertical = 8.dp)
                    .testTag("bridge_mode_${m.name.lowercase()}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (m == BridgeMode.LIVE) "LIVE MT5" else "SIMULATED (no real money)",
                    color = if (selected) TextPrimary else TextSecondary,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
fun AutoBotPanel() {
    val snap by AutoBotRuntime.snapshot.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(DarkBackground).testTag("autobot_panel"),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { BridgeModeSwitch() }
        if (snap.activeMode == null) {
            item { SimulatedLoginCard(snap) }
        } else {
            item { StartStopButton(snap) }
            item { DashboardCard(snap) }
            item { LogCard(snap.log, snap.nowMillis) }
            item { SettingsSummaryCard() }
        }
    }
}

@Composable
private fun SimulatedLoginCard(snap: SessionSnapshot) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(snap.detectedMode ?: AccountMode.DEMO) }
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(mode) { server = if (mode == AccountMode.DEMO) "Deriv-Demo" else "Deriv-Server" }

    Section("Login to SIMULATED MT5") {
        Text(
            "Use any MT5 account NUMBER (digits, not email) and a trading password of 6+ characters. " +
                "Pick the server for your account type. No real money is used.",
            color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AccountMode.entries.forEach { m ->
                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.name) },
                    modifier = Modifier.testTag("sim_mode_${m.name.lowercase()}"))
            }
        }
        OutlinedTextField(login, { login = it.filter(Char::isDigit) }, label = { Text("Account number") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("sim_login"))
        OutlinedTextField(password, { password = it }, label = { Text("Trading password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("sim_password"))
        OutlinedTextField(server, { server = it }, label = { Text("Server") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("sim_server"))
        snap.loginError?.let { err ->
            Text(err.userMessage, color = LossRed, fontSize = 13.sp, modifier = Modifier.testTag("sim_login_error"))
            snap.detectedMode?.let { detected ->
                if (detected != mode) TextButton(onClick = { mode = detected }) { Text("Switch to ${detected.name} with one tap") }
            }
        }
        snap.loginJournal.takeLast(3).forEach { Text(it, color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
        Button(
            onClick = {
                busy = true
                scope.launch { AutoBotRuntime.login(login, password, server, mode); busy = false }
            },
            enabled = !busy && login.isNotBlank() && password.isNotBlank() && server.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("sim_login_button"),
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan),
        ) { Text(if (busy) "Logging in..." else "Login ${mode.name}") }
    }
}

@Composable
private fun StartStopButton(snap: SessionSnapshot) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = snap.dashboard.running
    Button(
        onClick = { scope.launch { if (running) AutoBotRuntime.stop() else AutoBotRuntime.start(context) } },
        modifier = Modifier.fillMaxWidth().height(56.dp).testTag(if (running) "stop_auto_bot" else "start_auto_bot"),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (running) LossRed else ProfitGreen),
    ) {
        Icon(if (running) Icons.Default.Stop else Icons.Default.PlayArrow, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(if (running) "STOP AUTO BOT" else "START AUTO BOT", fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

@Composable
private fun DashboardCard(snap: SessionSnapshot) {
    val d = snap.dashboard
    val scope = rememberCoroutineScope()
    Section("Bot Dashboard") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(9.dp).clip(CircleShape).background(if (d.connected) ProfitGreen else LossRed))
            Text(
                if (d.connected) "Connected to SIMULATED MT5 - ${snap.activeMode?.name} #${snap.login} @ ${snap.server}"
                else "MT5 disconnected - bot paused",
                color = TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f).testTag("connection_status"),
            )
            TextButton(onClick = { scope.launch { AutoBotRuntime.logout() } }, enabled = !d.running) { Text("Logout") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("Balance", d.balance?.let { "$" + AutoTraderEngine.money(it) } ?: "MT5 reconnecting...", Modifier.weight(1f), tag = "balance_value")
            Stat("Equity", d.equity?.let { "$" + AutoTraderEngine.money(it) } ?: "-", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("Scanning now", if (d.running) d.scanningNow ?: "-" else "Idle", Modifier.weight(1f), tag = "scanning_now")
            Stat("Last scan", d.lastScanAtMillis?.let { "${((snap.nowMillis - it) / 1000).coerceAtLeast(0)}s ago" } ?: "Not yet", Modifier.weight(1f), tag = "last_scan")
        }
        val sig = d.lastSignal
        Stat(
            "Last signal",
            sig?.let { "${it.action} ${it.symbol} ${it.confidence}% - ${it.reason}" } ?: "Waiting for first scan",
            Modifier.fillMaxWidth(),
            tint = when (sig?.action) { SignalAction.BUY -> ProfitGreen; SignalAction.SELL -> LossRed; else -> GoldWaiting },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("Trades", d.tradesToday.toString(), Modifier.weight(1f), tag = "trades_today")
            Stat("Wins", d.winsToday.toString(), Modifier.weight(1f), tint = ProfitGreen)
            Stat("Losses", d.lossesToday.toString(), Modifier.weight(1f), tint = LossRed)
            Stat("Win rate", "${d.winRatePercent}%", Modifier.weight(1f))
        }
        Stat(
            "Today's profit", signedMoney(d.todayProfit), Modifier.fillMaxWidth(),
            tint = if (d.todayProfit >= 0) ProfitGreen else LossRed, tag = "today_profit",
        )
        if (d.openPositions.isNotEmpty()) {
            Text("Open positions (${d.openPositions.size}/2)", color = TextSecondary, fontSize = 12.sp)
            d.openPositions.forEach { p ->
                Text(
                    "#${p.ticket} ${p.side} ${p.symbol} ${p.volume} @ ${fmt(p.entry)}  SL ${fmt(p.stopLoss)}  TP ${fmt(p.takeProfit)}",
                    color = TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                )
            }
        }
        d.pausedUntilMillis?.let {
            Text("Paused - 3 losses cooldown, resumes in ${((it - snap.nowMillis) / 60_000).coerceAtLeast(0)} min", color = GoldWaiting, fontSize = 13.sp)
        }
        d.stopReason?.let { if (!d.running) Text("Last stop: $it", color = TextMuted, fontSize = 12.sp) }
    }
}

@Composable
private fun LogCard(log: List<BotLogEntry>, now: Long) {
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    val shown = remember(log, filter) {
        log.filter {
            when (filter) {
                LogFilter.ALL -> true
                LogFilter.OPENS -> it.kind == LogKind.OPEN
                LogFilter.CLOSES -> it.kind == LogKind.CLOSE
                LogFilter.SKIPS -> it.kind == LogKind.SKIP
            }
        }.take(60)
    }
    val time = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    Section("Bot Log") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LogFilter.entries.forEach { f ->
                FilterChip(selected = filter == f, onClick = { filter = f },
                    label = { Text(f.name.lowercase().replaceFirstChar { it.uppercase() }, fontSize = 12.sp) },
                    modifier = Modifier.testTag("log_filter_${f.name.lowercase()}"))
            }
        }
        if (shown.isEmpty()) Text("Nothing logged yet for this filter", color = TextMuted, fontSize = 13.sp)
        shown.forEach { e ->
            Text(
                "${time.format(Date(e.timeMillis))}  ${e.text}",
                color = when (e.tone) {
                    LogTone.PROFIT -> ProfitGreen
                    LogTone.LOSS -> LossRed
                    LogTone.WAITING -> GoldWaiting
                    LogTone.SCANNING -> ElectricCyan
                },
                fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp,
            )
        }
    }
}

@Composable
private fun SettingsSummaryCard() {
    Section("Bot Settings") {
        val rows = listOf(
            "Symbols" to AutoBotUniverse.symbols.joinToString(", "),
            "Lot" to "0.01 (max 1% risk per trade)",
            "Max trades / day" to "5",
            "Max open" to "2",
            "TP / SL" to "Auto from ATR, Risk:Reward 1:2",
            "Min confidence" to "75%",
            "Scan interval" to "Every 5s across all symbols",
            "Trailing stop" to "ON",
            "Daily loss stop" to "5%",
            "Daily profit stop" to "10%",
            "Cooldown" to "30 min after 3 losses in a row",
        )
        rows.forEach { (k, v) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(k, color = TextSecondary, fontSize = 13.sp, modifier = Modifier.width(120.dp))
                Text(v, color = TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkSurface)
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        content()
    }
}

@Composable
internal fun Stat(label: String, value: String, modifier: Modifier = Modifier, tint: Color = TextPrimary, tag: String? = null) {
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(DarkSurfaceVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(label, color = TextSecondary, fontSize = 11.sp)
        Text(value, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
    }
}

internal fun signedMoney(v: Double): String = (if (v >= 0) "+$" else "-$") + AutoTraderEngine.money(abs(v))
internal fun fmt(v: Double): String = if (abs(v) >= 100) String.format(Locale.US, "%.2f", v) else String.format(Locale.US, "%.5f", v)

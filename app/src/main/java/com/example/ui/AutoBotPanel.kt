package com.example.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import java.util.Locale

/** Bot tab -> Trade (MT5) -> Bot Control card: one START/STOP AUTO BOT button and live dashboard. */
@Composable
fun AutoBotPanel(controller: AutoBotController, mt5Ready: Boolean) {
    val state by controller.state.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000L); now = System.currentTimeMillis() } }

    Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("auto_bot_control_card")) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("AUTO BOT CONTROL", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
            if (state.running) {
                Button(onClick = controller::stop, modifier = Modifier.fillMaxWidth().height(64.dp).testTag("auto_bot_stop"),
                    colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = TextPrimary),
                    shape = RoundedCornerShape(12.dp)) {
                    Text("\u25A0  STOP AUTO BOT", fontWeight = FontWeight.Black, fontSize = 18.sp)
                }
            } else {
                Button(onClick = controller::start, enabled = mt5Ready,
                    modifier = Modifier.fillMaxWidth().height(64.dp).testTag("auto_bot_start"),
                    colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground),
                    shape = RoundedCornerShape(12.dp)) {
                    Text("\u25B6  START AUTO BOT", fontWeight = FontWeight.Black, fontSize = 18.sp)
                }
                if (!mt5Ready) Text("Login to MT5 to start Auto Bot", color = LossRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }

            ConnectionRow(state)
            Text(
                when {
                    !state.running -> "STOPPED"
                    state.status.startsWith("Waiting") && state.lastScanMs > 0 ->
                        "Waiting for good setup - Confidence too low on all pairs - Last scan ${((now - state.lastScanMs) / 1000).coerceAtLeast(0)}s ago"
                    else -> state.status
                },
                color = if (state.running) ProfitGreen else TextSecondary, fontWeight = FontWeight.Bold, fontSize = 13.sp, lineHeight = 18.sp
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ScanningTile(state, Modifier.weight(1f))
                StatTile("LAST SIGNAL", state.lastSignal, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("TRADES TODAY", "${state.tradesToday}/${state.settings.maxTradesPerDay}", Modifier.weight(1f))
                StatTile("WINS / LOSSES", "${state.winsToday} / ${state.lossesToday}", Modifier.weight(1f))
                StatTile("WIN RATE", state.winRateToday?.let { "$it%" } ?: "—", Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("PROFIT TODAY", state.profitToday?.let { money(it, state.currency) } ?: "—", Modifier.weight(1f),
                    color = state.profitToday?.let { if (it >= 0) ProfitGreen else LossRed } ?: TextPrimary)
                StatTile("BALANCE", state.balance?.let { money(it, state.currency) } ?: "—", Modifier.weight(1f))
                StatTile("EQUITY", state.equity?.let { money(it, state.currency) } ?: "—", Modifier.weight(1f))
            }

            TextButton(onClick = { showSettings = !showSettings }, modifier = Modifier.testTag("auto_bot_settings_toggle")) {
                Text(if (showSettings) "HIDE BOT SETTINGS" else "BOT SETTINGS", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 11.sp)
            }
            if (showSettings) AutoBotSettingsEditor(state.settings, controller::updateSettings)

            Text("LIVE BOT LOG", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp)
            Column(
                Modifier.fillMaxWidth().background(DarkBackground, RoundedCornerShape(8.dp)).padding(10.dp).testTag("auto_bot_log"),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (state.log.isEmpty()) {
                    Text("No Auto Bot activity yet.", color = TextSecondary, fontSize = 11.sp)
                } else {
                    state.log.take(40).forEach { entry ->
                        Text("${AutoBotController.formatTime(entry.timeMs)}  ${entry.message}",
                            color = logColor(entry.message), fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionRow(state: AutoBotUiState) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.semantics { contentDescription = if (state.connected) "Live MT5 connected" else "MT5 not connected" }) {
        Box(Modifier.size(10.dp).background(if (state.connected) ProfitGreen else LossRed, CircleShape))
        Column {
            Text(if (state.connected) "Live MT5 Connected${state.pingMs?.let { " · ${it} ms" }.orEmpty()}" else "MT5 not connected",
                color = if (state.connected) ProfitGreen else LossRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Text(state.connectionLine, color = TextSecondary, fontSize = 10.sp, lineHeight = 14.sp)
        }
    }
}

@Composable
private fun ScanningTile(state: AutoBotUiState, modifier: Modifier) {
    val pulse by rememberInfiniteTransition(label = "scan").animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "scanAlpha"
    )
    val label = when {
        !state.running -> "—"
        state.scanningSymbol.isNotBlank() -> "${state.scanningSymbol}..."
        else -> "Next cycle"
    }
    StatTile("SCANNING NOW", label, modifier.alpha(if (state.running && state.scanningSymbol.isNotBlank()) pulse else 1f), color = ElectricCyan)
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier, color: androidx.compose.ui.graphics.Color = TextPrimary) {
    Column(modifier.background(DarkSurfaceVariant, RoundedCornerShape(8.dp)).padding(8.dp)) {
        Text(label, color = TextSecondary, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.Black, maxLines = 2)
    }
}

@Composable
private fun AutoBotSettingsEditor(settings: AutoBotSettings, onChange: (AutoBotSettings) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("auto_bot_settings"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Stepper("Confidence threshold", "${settings.confidenceThreshold}%",
            { onChange(settings.copy(confidenceThreshold = settings.confidenceThreshold - 5)) },
            { onChange(settings.copy(confidenceThreshold = settings.confidenceThreshold + 5)) })
        Toggle("Fixed lot (off = 1% risk sizing)", settings.useFixedLot) { onChange(settings.copy(useFixedLot = it)) }
        if (settings.useFixedLot) {
            Stepper("Fixed lot", "%.2f".format(Locale.US, settings.fixedLot),
                { onChange(settings.copy(fixedLot = settings.fixedLot - 0.01)) },
                { onChange(settings.copy(fixedLot = settings.fixedLot + 0.01)) })
        }
        Stepper("Risk per trade", "%.1f%%".format(Locale.US, settings.riskPercent),
            { onChange(settings.copy(riskPercent = settings.riskPercent - 0.1)) },
            { onChange(settings.copy(riskPercent = settings.riskPercent + 0.1)) })
        Stepper("Max open trades", "${settings.maxOpenTrades}",
            { onChange(settings.copy(maxOpenTrades = settings.maxOpenTrades - 1)) },
            { onChange(settings.copy(maxOpenTrades = settings.maxOpenTrades + 1)) })
        Stepper("Max trades per day", "${settings.maxTradesPerDay}",
            { onChange(settings.copy(maxTradesPerDay = settings.maxTradesPerDay - 1)) },
            { onChange(settings.copy(maxTradesPerDay = settings.maxTradesPerDay + 1)) })
        Stepper("Daily max loss", "%.1f%%".format(Locale.US, settings.dailyLossPercent),
            { onChange(settings.copy(dailyLossPercent = settings.dailyLossPercent - 0.5)) },
            { onChange(settings.copy(dailyLossPercent = settings.dailyLossPercent + 0.5)) })
        Stepper("Daily profit target", "%.1f%%".format(Locale.US, settings.dailyProfitPercent),
            { onChange(settings.copy(dailyProfitPercent = settings.dailyProfitPercent - 0.5)) },
            { onChange(settings.copy(dailyProfitPercent = settings.dailyProfitPercent + 0.5)) })
        Toggle("Session filter (London + New York)", settings.sessionFilter) { onChange(settings.copy(sessionFilter = it)) }
        Toggle("Allow hedging (2 trades same symbol)", settings.allowHedging) { onChange(settings.copy(allowHedging = it)) }
        Toggle("Trailing stop (BE at 1R, lock 50% at 2R)", settings.trailingStop) { onChange(settings.copy(trailingStop = it)) }
        Toggle("Close after 4h if small/losing", settings.closeAfter4h) { onChange(settings.copy(closeAfter4h = it)) }
        Text("Margin check: skips any trade that would leave margin level below 200%.", color = TextSecondary, fontSize = 10.sp)
    }
}

@Composable
private fun Stepper(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TextPrimary, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onMinus) { Text("-", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 16.sp) }
        Text(value, color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 13.sp)
        TextButton(onClick = onPlus) { Text("+", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 16.sp) }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TextPrimary, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun money(value: Double, currency: String) = "%.2f %s".format(Locale.US, value, currency).trim()

private fun logColor(message: String) = when {
    message.contains("OPENED") -> ElectricCyan
    message.contains("Closed on TP") || message.contains("profit target") -> ProfitGreen
    message.contains("Closed on SL") || message.contains("disconnected") || message.contains("loss") || message.contains("failed") -> LossRed
    else -> TextSecondary
}

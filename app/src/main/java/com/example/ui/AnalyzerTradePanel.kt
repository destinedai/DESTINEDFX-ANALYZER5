package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.market.BiquoteTick
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.CardBorder
import com.example.ui.theme.ChartBackground
import com.example.ui.theme.ChartGrid
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.MT5Blue
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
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

private fun parseAnalyzerPrice(text: String): Double? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

@Composable
internal fun Mt5TradePanel(
    viewModel: DestinedFXViewModel,
    symbol: String,
    quote: BiquoteTick?,
    digits: Int,
    tradable: Boolean,
    suggestedStop: Double?,
    suggestedTake: Double?,
    suggestedSide: String,
    onOpenLogin: () -> Unit
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    var lot by remember { mutableStateOf(0.01) }
    var slText by remember(symbol) { mutableStateOf("") }
    var tpText by remember(symbol) { mutableStateOf("") }
    var pendingSide by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var resultOk by remember { mutableStateOf(true) }
    val loggedIn = remember(snapshot) { viewModel.analyzerExecutionAvailable() }
    val autoBotState by viewModel.autoBot.state.collectAsStateWithLifecycle()
    val autoBotRunning = autoBotState.running

    LaunchedEffect(symbol, suggestedStop, suggestedTake) {
        if (slText.isBlank()) suggestedStop?.let { slText = formatAnalyzerTerminalPrice(it, digits) }
        if (tpText.isBlank()) suggestedTake?.let { tpText = formatAnalyzerTerminalPrice(it, digits) }
    }

    Column(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(6.dp))
            .border(1.dp, CardBorder, RoundedCornerShape(6.dp)).padding(12.dp).testTag("mt5_trade_panel"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("New Order", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text("Market Execution", color = TextMuted, fontSize = 11.sp)
        }

        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Volume", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Mt5StepButton("-0.1") { lot = ((lot - 0.1) * 100).toLong().coerceAtLeast(1L) / 100.0 }
            Mt5StepButton("-0.01") { lot = ((lot - 0.01) * 100 + 0.5).toLong().coerceAtLeast(1L) / 100.0 }
            Text(
                String.format(Locale.US, "%.2f", lot), color = TextPrimary, fontSize = 16.sp,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("mt5_lot_value")
            )
            Mt5StepButton("+0.01") { lot = (((lot + 0.01) * 100 + 0.5).toLong().coerceAtMost(10_000L)) / 100.0 }
            Mt5StepButton("+0.1") { lot = (((lot + 0.1) * 100 + 0.5).toLong().coerceAtMost(10_000L)) / 100.0 }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Mt5PriceField("Stop Loss", slText, Modifier.weight(1f)) { slText = it }
            Mt5PriceField("Take Profit", tpText, Modifier.weight(1f)) { tpText = it }
        }
        if (suggestedStop != null && suggestedTake != null) {
            Text(
                "Use signal S/L & T/P", color = MT5Blue, fontSize = 12.sp,
                modifier = Modifier.clickable {
                    slText = formatAnalyzerTerminalPrice(suggestedStop, digits)
                    tpText = formatAnalyzerTerminalPrice(suggestedTake, digits)
                }
            )
        }

        if (autoBotRunning) {
            Text("Auto Bot is running - manual trading is paused. Stop Auto Bot to trade manually.",
                color = WarningAmber, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Mt5SideButton(
                label = "SELL", price = quote?.bid, digits = digits, color = LossRed,
                highlighted = suggestedSide == "SELL", enabled = !busy && quote != null && !autoBotRunning,
                modifier = Modifier.weight(1f).testTag("mt5_sell_button")
            ) { if (loggedIn) pendingSide = "SELL" else onOpenLogin() }
            Mt5SideButton(
                label = "BUY", price = quote?.ask, digits = digits, color = MT5Blue,
                highlighted = suggestedSide == "BUY", enabled = !busy && quote != null && !autoBotRunning,
                modifier = Modifier.weight(1f).testTag("mt5_buy_button")
            ) { if (loggedIn) pendingSide = "BUY" else onOpenLogin() }
        }

        when {
            !loggedIn -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Login to MT5 to trade", color = TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onOpenLogin) { Text("Login", color = MT5Blue) }
            }
            busy -> Text("Sending order...", color = TextSecondary, fontSize = 12.sp)
            resultText != null -> Text(
                resultText.orEmpty(), color = if (resultOk) ProfitGreen else LossRed, fontSize = 12.sp,
                modifier = Modifier.testTag("mt5_order_result")
            )
        }

        if (loggedIn) Mt5PositionsList(snapshot, busy) { ticket ->
            busy = true
            scope.launch {
                val outcome = runCatching { viewModel.closeAnalyzerPosition(ticket) }
                resultOk = outcome.isSuccess
                resultText = outcome.getOrElse { it.message ?: "Close failed" }
                busy = false
            }
        }
    }

    pendingSide?.let { side ->
        val sl = parseAnalyzerPrice(slText)
        val tp = parseAnalyzerPrice(tpText)
        val price = if (side == "BUY") quote?.ask else quote?.bid
        val levelsOk = sl != null && tp != null && price != null &&
            (if (side == "BUY") sl < price && price < tp else tp < price && price < sl)
        AlertDialog(
            onDismissRequest = { pendingSide = null },
            containerColor = DarkSurface,
            title = { Text("$side $symbol", color = if (side == "BUY") MT5Blue else LossRed, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Volume ${String.format(Locale.US, "%.2f", lot)} lots at market", color = TextPrimary)
                    Text("Price ${price?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—"}", color = TextSecondary)
                    Text(
                        "S/L ${sl?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—"}  ·  " +
                            "T/P ${tp?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—"}",
                        color = TextSecondary
                    )
                    if (!tradable) Text("Market not live. Order disabled.", color = WarningAmber)
                    else if (!levelsOk) Text("S/L and T/P must be on the correct sides of the price.", color = WarningAmber)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = tradable && levelsOk,
                    onClick = {
                        pendingSide = null
                        val stop = sl ?: return@TextButton
                        val take = tp ?: return@TextButton
                        busy = true
                        resultText = null
                        scope.launch {
                            val outcome = runCatching {
                                viewModel.placeAnalyzerMarketOrder(symbol, side, lot, stop, take)
                            }
                            resultOk = outcome.isSuccess
                            resultText = outcome.getOrElse { it.message ?: "Order not sent" }
                            busy = false
                        }
                    }
                ) { Text("Confirm", color = if (tradable && levelsOk) MT5Blue else TextMuted, fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { pendingSide = null }) { Text("Cancel", color = TextSecondary) } }
        )
    }
}

@Composable
private fun Mt5StepButton(label: String, onClick: () -> Unit) {
    Text(
        label, color = TextSecondary, fontSize = 11.sp,
        modifier = Modifier.background(DarkSurfaceVariant, RoundedCornerShape(4.dp))
            .clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 5.dp)
    )
}

@Composable
private fun Mt5PriceField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { next -> onChange(next.filter { it.isDigit() || it == '.' || it == ',' }.take(16)) },
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        textStyle = androidx.compose.ui.text.TextStyle(color = TextPrimary, fontSize = 14.sp, fontFamily = FontFamily.Monospace),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MT5Blue, unfocusedBorderColor = CardBorder,
            focusedLabelColor = MT5Blue, unfocusedLabelColor = TextSecondary, cursorColor = MT5Blue
        ),
        modifier = modifier
    )
}

@Composable
private fun Mt5SideButton(
    label: String,
    price: Double?,
    digits: Int,
    color: Color,
    highlighted: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier
            .background(if (enabled) color else color.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
            .border(
                if (highlighted) 2.dp else 0.dp,
                if (highlighted) TextPrimary.copy(alpha = 0.7f) else Color.Transparent,
                RoundedCornerShape(6.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Black)
        Text(
            price?.let { formatAnalyzerTerminalPrice(it, digits) } ?: "—", color = TextPrimary,
            fontSize = 13.sp, fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun Mt5PositionsList(
    snapshot: MT5RemoteBridgeClient.Snapshot?,
    busy: Boolean,
    onClose: (String) -> Unit
) {
    val positions = snapshot?.positions
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.testTag("mt5_positions")) {
        androidx.compose.material3.HorizontalDivider(color = CardBorder)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Positions", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            if (snapshot != null && !(snapshot.connected && snapshot.heartbeatFresh)) {
                Text("MT5 reconnecting...", color = WarningAmber, fontSize = 11.sp)
            } else {
                val balance = snapshot?.balance
                val equity = snapshot?.equity
                if (balance != null && equity != null) {
                    Text(
                        "Bal ${String.format(Locale.US, "%.2f", balance)}  Eq ${String.format(Locale.US, "%.2f", equity)}",
                        color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
        when {
            positions == null -> Text("Waiting for MT5 positions...", color = TextMuted, fontSize = 12.sp)
            positions.isEmpty() -> Text("No open positions", color = TextMuted, fontSize = 12.sp)
            else -> positions.forEach { row ->
                val ticket = row.optString("ticket")
                val side = row.optString("direction").ifBlank { row.optString("type") }.uppercase(Locale.ROOT)
                val profit = row.optDouble("profit", Double.NaN)
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${row.optString("symbol")}  ${side.lowercase(Locale.ROOT)} ${row.optDouble("volume", 0.0)}",
                            color = if (side.contains("BUY")) MT5Blue else LossRed, fontSize = 12.sp, fontWeight = FontWeight.Bold
                        )
                        Text("#$ticket", color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                    Text(
                        if (profit.isFinite()) String.format(Locale.US, "%+.2f", profit) else "—",
                        color = when {
                            !profit.isFinite() -> TextMuted
                            profit >= 0 -> MT5Blue
                            else -> LossRed
                        },
                        fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Close", color = TextPrimary, fontSize = 12.sp,
                        modifier = Modifier.background(DarkSurfaceVariant, RoundedCornerShape(4.dp))
                            .clickable(enabled = !busy && ticket.isNotBlank()) { onClose(ticket) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

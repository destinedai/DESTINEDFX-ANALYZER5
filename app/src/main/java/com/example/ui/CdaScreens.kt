package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber

private data class CdaBroker(val brand: String, val label: String, val serverHint: String)

private val cdaBrokers = listOf(
    CdaBroker("FBS", "FBS", "FBS-Real / FBS-Demo"),
    CdaBroker("DERIV", "Deriv", "Deriv-Server / Deriv-Demo"),
    CdaBroker("HFM", "HFM", "HFMarketsGlobal-Live / Demo"),
    CdaBroker("XS", "XS", "XS live / demo server"),
    CdaBroker("EXNESS", "Exness", "Exness-Real / Trial"),
)

@Composable
fun CdaHomeTab(
    viewModel: DestinedFXViewModel,
    onOpenBrokers: () -> Unit,
    onOpenTrade: () -> Unit,
) {
    val snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val broker by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val mode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    val botActive by viewModel.botActive.collectAsStateWithLifecycle()
    val connected = snapshot?.terminalConnected == true && snapshot?.heartbeatFresh == true
    val quotes = snapshot?.brokerQuotes?.size ?: 0
    val candles = snapshot?.brokerCandles?.size ?: 0
    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("DESTINEDFX", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace, letterSpacing = 2.sp)
        Text("CDA CONTROL", color = TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Black)
        Text("Broker, feed and bot in one place.", color = TextSecondary, fontSize = 12.sp)

        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
            border = BorderStroke(1.dp, if (connected) ProfitGreen.copy(alpha = 0.6f) else WarningAmber.copy(alpha = 0.6f)),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(
                        if (connected) Icons.Default.CheckCircle else Icons.Default.Sync,
                        contentDescription = null,
                        tint = if (connected) ProfitGreen else WarningAmber,
                        modifier = Modifier.size(24.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(if (connected) "LIVE FEED ONLINE" else "FEED WAITING", color = if (connected) ProfitGreen else WarningAmber,
                            fontSize = 12.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                        Text("$broker · $mode", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Black)
                    }
                    Text(if (botActive) "RUNNING" else "STOPPED", color = if (botActive) ProfitGreen else TextMuted,
                        fontSize = 10.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                }
                HorizontalDivider(color = CardBorder)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    CdaMetric("LOGIN", snapshot?.actualLogin.orEmpty().ifBlank { "—" }, Modifier.weight(1f))
                    CdaMetric("SERVER", snapshot?.actualServer.orEmpty().ifBlank { "—" }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    CdaMetric("QUOTES", quotes.toString(), Modifier.weight(1f))
                    CdaMetric("CANDLES", candles.toString(), Modifier.weight(1f))
                    CdaMetric("EQUITY", snapshot?.equity?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "—", Modifier.weight(1f))
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onOpenTrade,
                modifier = Modifier.weight(1f).height(58.dp).testTag("cda_start"),
                colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.Black)
                Spacer(Modifier.size(4.dp))
                Text("START", color = Color.Black, fontWeight = FontWeight.Black)
            }
            Button(
                onClick = onOpenTrade,
                modifier = Modifier.weight(1f).height(58.dp).testTag("cda_stop"),
                colors = ButtonDefaults.buttonColors(containerColor = LossRed),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, tint = Color.White)
                Spacer(Modifier.size(4.dp))
                Text("STOP", color = Color.White, fontWeight = FontWeight.Black)
            }
            OutlinedButton(
                onClick = onOpenTrade,
                modifier = Modifier.weight(1f).height(58.dp).testTag("cda_continue"),
                border = BorderStroke(1.dp, ElectricCyan),
                shape = RoundedCornerShape(14.dp),
            ) { Text("CONTINUE", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 11.sp) }
        }
        Text("START / STOP / CONTINUE open the Trade controls for this account. No order is sent by this screen.",
            color = TextMuted, fontSize = 9.sp, lineHeight = 12.sp)

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("BROKERS", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            Text("MANAGE", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black,
                modifier = Modifier.testTag("cda_manage_brokers").clickable(onClick = onOpenBrokers))
        }
        cdaBrokers.forEach { item ->
            val selected = item.brand == broker
            Card(
                Modifier.fillMaxWidth().clickable(onClick = onOpenBrokers),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = if (selected) DarkSurfaceVariant else DarkSurface),
                border = BorderStroke(1.dp, if (selected) ElectricCyan.copy(alpha = 0.7f) else CardBorder),
            ) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.label, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Black)
                        Text(item.serverHint, color = TextMuted, fontSize = 10.sp)
                    }
                    Text(if (selected) "$mode" else "OPEN", color = if (selected) ElectricCyan else TextSecondary,
                        fontSize = 10.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun CdaMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.background(DarkSurface, RoundedCornerShape(10.dp)).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
        Text(value, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Black, maxLines = 1)
    }
}

@Composable
fun CdaBrokersTab(
    viewModel: DestinedFXViewModel,
    onOpenTrade: () -> Unit,
) {
    val selectedBrand by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val selectedMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    var pendingMessage by remember { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("DESTINEDFX", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace, letterSpacing = 2.sp)
        Text("BROKERS", color = TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Black)
        Text("Choose DEMO first. LIVE stays scan-only until you confirm in Trade.", color = TextSecondary, fontSize = 11.sp)
        pendingMessage?.let { Text(it, color = WarningAmber, fontSize = 10.sp) }
        cdaBrokers.forEach { item ->
            var mode by remember(item.brand, selectedBrand, selectedMode) {
                mutableStateOf(if (item.brand == selectedBrand) selectedMode else "DEMO")
            }
            val isSelected = item.brand == selectedBrand
            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = if (isSelected) DarkSurfaceVariant else DarkSurface),
                border = BorderStroke(1.dp, if (isSelected) ElectricCyan.copy(alpha = 0.65f) else CardBorder),
            ) {
                Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.label, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Black)
                            Text("MT5 terminal", color = TextMuted, fontSize = 10.sp)
                        }
                        if (isSelected) Text("SELECTED", color = ElectricCyan, fontSize = 9.sp,
                            fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("DEMO", "LIVE").forEach { option ->
                            val active = mode == option
                            val color = if (option == "LIVE") LossRed else ElectricCyan
                            Text(
                                option,
                                color = if (active) Color.White else TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Black,
                                modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                                    .background(if (active) color else DarkSurface, RoundedCornerShape(10.dp))
                                    .clickable { mode = option }
                                    .padding(vertical = 11.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (viewModel.selectMt5AccountProfile(item.brand, mode)) {
                                onOpenTrade()
                            } else {
                                pendingMessage = "${item.label} $mode is locked by an active pairing. Stop the current account first."
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("cda_connect_${item.brand.lowercase()}_${mode.lowercase()}"),
                        colors = ButtonDefaults.buttonColors(containerColor = if (mode == "LIVE") LossRed else ElectricCyan),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("CONNECT ${item.label.uppercase()} $mode", color = if (mode == "LIVE") Color.White else Color.Black,
                            fontWeight = FontWeight.Black, fontSize = 11.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
fun CdaSettingsTab(viewModel: DestinedFXViewModel) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val broker by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val mode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("DESTINEDFX", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace, letterSpacing = 2.sp)
        Text("SETTINGS", color = TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Black)
        Text("Appearance, language, alerts and connection details.", color = TextSecondary, fontSize = 12.sp)

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
            border = BorderStroke(1.dp, CardBorder)) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("APPEARANCE", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("System", "Dark", "Light").forEach { item ->
                        val active = themeMode == item
                        Text(item, color = if (active) Color.Black else TextSecondary, fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            modifier = Modifier.weight(1f).background(if (active) ElectricCyan else DarkSurface, RoundedCornerShape(9.dp))
                                .clickable { viewModel.setThemeMode(item) }.padding(vertical = 10.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
                HorizontalDivider(color = CardBorder)
                Text("LANGUAGE", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace)
                LanguageButton()
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface),
            border = BorderStroke(1.dp, CardBorder)) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("REAL-TIME ALERTS", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace)
                Text("Price, entry, SL and TP alerts are sent when the feed changes. No order is sent by an alert.",
                    color = TextSecondary, fontSize = 10.sp, lineHeight = 14.sp)
                OutlinedButton(onClick = { viewModel.sendTestNotification() },
                    modifier = Modifier.fillMaxWidth().testTag("cda_test_notification"),
                    border = BorderStroke(1.dp, ElectricCyan), shape = RoundedCornerShape(10.dp)) {
                    Text("SEND TEST NOTIFICATION", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
            }
        }

        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface),
            border = BorderStroke(1.dp, CardBorder)) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("CONNECTION", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace)
                CdaMetric("PROFILE", "$broker · $mode")
                CdaMetric("TERMINAL", if (snapshot?.terminalConnected == true) "ONLINE" else "WAITING")
                CdaMetric("SERVER", snapshot?.actualServer.orEmpty().ifBlank { "—" })
                CdaMetric("VERSION", com.example.BuildConfig.VERSION_NAME)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

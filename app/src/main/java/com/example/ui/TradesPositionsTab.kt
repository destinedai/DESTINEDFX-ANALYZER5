package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.Position
import com.example.domain.model.PositionStatus
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.launch

private data class PositionRow(
    val id: String,
    val symbol: String,
    val direction: String,
    val lotSize: Double,
    val profit: Double
)

/**
 * Trades workspace: open positions with live profit-and-loss and one-tap close,
 * sourced from the connected broker gateway. When no broker is connected, the tab
 * shows a calm empty state and the analyzer keeps working independently.
 */
@Composable
fun TradesPositionsTab(viewModel: DestinedFXViewModel) {
    val gateway = viewModel.activeBrokerGateway.collectAsStateWithLifecycle().value
    val positions by gateway.openPositions.collectAsStateWithLifecycle()
    val connectionStatus by gateway.connectionStatus.collectAsStateWithLifecycle()
    val currency = gateway.accountMetrics.value?.currency.orEmpty()
    val scope = rememberCoroutineScope()
    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    val openRows: List<PositionRow> = positions
        .filter { it.status == PositionStatus.OPEN }
        .map { PositionRow(it.id, it.symbol, it.direction.name, it.lotSize, it.currentProfit) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(DarkBackground),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("POSITIONS", fontSize = 9.sp, color = ElectricCyan,
                    fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                Text("Trades", fontSize = 26.sp, color = TextPrimary, fontWeight = FontWeight.Black)
                Text("Open positions from the connected broker. Close sends one request to the terminal.",
                    fontSize = 11.sp, color = TextSecondary)
            }
        }
        item {
            Text(
                text = when (connectionStatus) {
                    com.example.data.broker.BrokerConnectionStatus.CONNECTED -> "Broker connected"
                    com.example.data.broker.BrokerConnectionStatus.CONNECTING,
                    com.example.data.broker.BrokerConnectionStatus.RECONNECTING -> "MT5 reconnecting..."
                    else -> "No broker connected · analyzer and live prices keep working"
                },
                fontSize = 10.sp,
                color = when (connectionStatus) {
                    com.example.data.broker.BrokerConnectionStatus.CONNECTED -> ProfitGreen
                    com.example.data.broker.BrokerConnectionStatus.CONNECTING,
                    com.example.data.broker.BrokerConnectionStatus.RECONNECTING -> WarningAmber
                    else -> TextSecondary
                },
                fontWeight = FontWeight.Bold
            )
        }
        if (openRows.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = DarkSurface),
                    border = BorderStroke(1.dp, CardBorder),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No open positions", color = TextPrimary, fontWeight = FontWeight.Bold)
                        Text("Positions appear here when the bot or a manual entry fills a trade on the connected broker.",
                            color = TextSecondary, fontSize = 11.sp)
                    }
                }
            }
        } else {
            items(openRows.size, key = { openRows[it].id }) { index ->
                val row = openRows[index]
                PositionRowCard(row, currency, busyId, message) { closedId ->
                    busyId = closedId
                    scope.launch {
                        message = gateway.closePosition(closedId).fold(
                            onSuccess = { closed ->
                                if (closed) "Ticket $closedId closed." else "Close not confirmed for ticket $closedId."
                            },
                            onFailure = { "Close failed for ticket $closedId. Check the terminal connection." }
                        )
                        busyId = null
                        kotlinx.coroutines.delay(4_000L)
                        message = null
                    }
                }
            }
        }
    }
}

@Composable
private fun PositionRowCard(
    row: PositionRow,
    currency: String,
    busyId: String?,
    message: String?,
    onClose: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        border = BorderStroke(1.dp, CardBorder),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (row.direction.contains("LONG", true)) ProfitGreen.copy(alpha = 0.14f)
                        else LossRed.copy(alpha = 0.14f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.ReceiptLong, contentDescription = null,
                    tint = if (row.direction.contains("LONG", true)) ProfitGreen else LossRed,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${row.direction.uppercase()} ${row.symbol}", color = TextPrimary,
                    fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text("Ticket ${row.id} · ${row.lotSize} lots", color = TextSecondary, fontSize = 10.sp)
                if (busyId == row.id) Text("Closing...", color = WarningAmber, fontSize = 9.sp)
                else if (message != null && busyId == null) Text(message, color = WarningAmber, fontSize = 9.sp, maxLines = 2)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = String.format(java.util.Locale.US, "%+.2f", row.profit),
                    color = if (row.profit >= 0.0) ProfitGreen else LossRed,
                    fontWeight = FontWeight.Black, fontSize = 13.sp
                )
                Text(currency, color = TextSecondary, fontSize = 9.sp)
                Button(
                    enabled = busyId == null,
                    onClick = { onClose(row.id) },
                    colors = ButtonDefaults.buttonColors(containerColor = LossRed)
                ) { Text("Close", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

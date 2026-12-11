package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.GoldPrimary
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** One trade row for today, built only from MT5 bridge positions and closed deals. */
data class TradeReviewRow(
    val ticket: String,
    val time: String,
    val symbol: String,
    val direction: String,
    val lot: Double?,
    val entry: Double?,
    val exitOrCurrent: Double?,
    val profit: Double,
    val open: Boolean,
    val closedAtEpochSec: Long?,
)

data class TradeReviewSummary(
    val rows: List<TradeReviewRow>,
    val closedProfit: Double,
    val openProfit: Double,
    val wins: Int,
    val losses: Int,
    val biggestWin: Double?,
    val biggestLoss: Double?,
    val equityPoints: List<Double>,
) {
    val totalProfit: Double get() = closedProfit + openProfit
    val totalTrades: Int get() = rows.size
    val closedCount: Int get() = wins + losses
    val winRate: Double? get() = if (closedCount == 0) null else wins * 100.0 / closedCount
}

object TradeReviewCalculator {
    private fun JSONObject.doubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key).takeIf { it.isFinite() } else null

    private fun parseEpoch(iso: String): Long? =
        runCatching { Instant.parse(iso).epochSecond }.getOrNull()

    fun isToday(iso: String, today: LocalDate): Boolean {
        val epoch = parseEpoch(iso) ?: return false
        return Instant.ofEpochSecond(epoch).atZone(ZoneOffset.UTC).toLocalDate() == today
    }

    fun summarize(
        positions: List<JSONObject>,
        closedDeals: List<JSONObject>,
        today: LocalDate = LocalDate.now(ZoneOffset.UTC),
    ): TradeReviewSummary = summarizeInternal(positions, closedDeals, today)

    /** Every closed deal the terminal reported, for the date filter in Trade Review. */
    fun summarizeAll(
        positions: List<JSONObject>,
        closedDeals: List<JSONObject>,
    ): TradeReviewSummary = summarizeInternal(positions, closedDeals, null)

    /** Recompute totals for the rows that survive the pair/result/date filters. */
    fun summarizeRows(rows: List<TradeReviewRow>): TradeReviewSummary {
        val open = rows.filter { it.open }
        val closed = rows.filter { !it.open }
        val closedProfit = closed.sumOf { it.profit }
        val openProfit = open.sumOf { it.profit }
        val winsList = closed.filter { it.profit > 0.0 }
        val lossList = closed.filter { it.profit < 0.0 }
        val equity = mutableListOf<Double>()
        if (closed.isNotEmpty() || open.isNotEmpty()) {
            var running = 0.0
            equity += running
            closed.forEach { running += it.profit; equity += running }
            if (open.isNotEmpty()) equity += running + openProfit
        }
        return TradeReviewSummary(
            rows = rows,
            closedProfit = closedProfit,
            openProfit = openProfit,
            wins = winsList.size,
            losses = lossList.size,
            biggestWin = winsList.maxOfOrNull { it.profit },
            biggestLoss = lossList.minOfOrNull { it.profit },
            equityPoints = equity,
        )
    }

    private fun summarizeInternal(
        positions: List<JSONObject>,
        closedDeals: List<JSONObject>,
        today: LocalDate?,
    ): TradeReviewSummary {
        val closed = closedDeals
            .filter { today == null || isToday(it.optString("closed_at"), today) }
            .map { deal ->
                val closedAt = deal.optString("closed_at")
                TradeReviewRow(
                    ticket = deal.optString("ticket").ifBlank { deal.optString("position_id") },
                    time = closedAt.substringAfter('T', closedAt).take(5),
                    symbol = deal.optString("symbol"),
                    direction = deal.optString("direction").uppercase(Locale.US),
                    lot = deal.doubleOrNull("volume"),
                    entry = deal.doubleOrNull("entry_price"),
                    exitOrCurrent = deal.doubleOrNull("price"),
                    profit = deal.doubleOrNull("profit") ?: 0.0,
                    open = false,
                    closedAtEpochSec = parseEpoch(closedAt),
                )
            }
            .sortedBy { it.closedAtEpochSec ?: 0L }
        val open = positions.map { pos ->
            TradeReviewRow(
                ticket = pos.optString("ticket"),
                time = "OPEN",
                symbol = pos.optString("symbol"),
                direction = pos.optString("direction").uppercase(Locale.US),
                lot = pos.doubleOrNull("volume"),
                entry = pos.doubleOrNull("open_price"),
                exitOrCurrent = pos.doubleOrNull("current_price") ?: pos.doubleOrNull("price_current"),
                profit = pos.doubleOrNull("floating_profit") ?: pos.doubleOrNull("profit") ?: 0.0,
                open = true,
                closedAtEpochSec = null,
            )
        }
        val closedProfit = closed.sumOf { it.profit }
        val openProfit = open.sumOf { it.profit }
        val equity = mutableListOf<Double>()
        if (closed.isNotEmpty() || open.isNotEmpty()) {
            var running = 0.0
            equity += running
            closed.forEach { running += it.profit; equity += running }
            if (open.isNotEmpty()) equity += running + openProfit
        }
        val winsList = closed.filter { it.profit > 0.0 }
        val lossList = closed.filter { it.profit < 0.0 }
        return TradeReviewSummary(
            rows = open + closed.reversed(),
            closedProfit = closedProfit,
            openProfit = openProfit,
            wins = winsList.size,
            losses = lossList.size,
            biggestWin = winsList.maxOfOrNull { it.profit },
            biggestLoss = lossList.minOfOrNull { it.profit },
            equityPoints = equity,
        )
    }
}

private fun MT5RemoteBridgeClient.Snapshot.isReviewReady(): Boolean =
    connected && terminalConnected && snapshotsValid && actualLogin.isNotBlank() &&
        positions != null && closedDeals != null

private fun money(value: Double, currency: String): String {
    val sign = if (value > 0) "+" else if (value < 0) "-" else ""
    return "$sign${String.format(Locale.US, "%,.2f", kotlin.math.abs(value))} $currency".trim()
}

private fun price(value: Double?): String =
    value?.let { String.format(Locale.US, if (it >= 100) "%.2f" else "%.5f", it) } ?: "-"

private fun pnlColor(value: Double): Color = when {
    value > 0 -> ProfitGreen
    value < 0 -> LossRed
    else -> TextPrimary
}

private sealed interface ModeState {
    data object Loading : ModeState
    data object NotLoggedIn : ModeState
    data class Ready(
        val snapshot: MT5RemoteBridgeClient.Snapshot,
        val summary: TradeReviewSummary,
        val allSummary: TradeReviewSummary,
    ) : ModeState
}

@Composable
fun TradeReviewTab(viewModel: DestinedFXViewModel, onOpenLogin: () -> Unit) {
    var selectedMode by remember { mutableStateOf("LIVE") }
    var liveState by remember { mutableStateOf<ModeState>(ModeState.Loading) }
    var demoState by remember { mutableStateOf<ModeState>(ModeState.Loading) }
    var refreshTick by remember { mutableStateOf(0L) }
    var refreshing by remember { mutableStateOf(false) }

    suspend fun load(mode: String): ModeState {
        val snapshot = viewModel.fetchMt5SnapshotForMode(mode)
        return if (snapshot == null || !snapshot.isReviewReady()) ModeState.NotLoggedIn
        else ModeState.Ready(
            snapshot,
            TradeReviewCalculator.summarize(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
            TradeReviewCalculator.summarizeAll(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
        )
    }

    suspend fun refreshBoth() {
        refreshing = true
        liveState = load("LIVE")
        demoState = load("DEMO")
        refreshing = false
    }

    LaunchedEffect(refreshTick) {
        while (true) {
            refreshBoth()
            delay(3_000L)
        }
    }

    val current = if (selectedMode == "LIVE") liveState else demoState

    Column(
        modifier = Modifier.fillMaxSize().background(DarkBackground).padding(horizontal = 16.dp, vertical = 12.dp).testTag("trade_review_tab"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.weight(1f).background(DarkSurface, RoundedCornerShape(10.dp)).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ModeToggle("REAL ACCOUNT", selectedMode == "LIVE", Modifier.weight(1f).testTag("trade_review_toggle_real")) { selectedMode = "LIVE" }
                ModeToggle("DEMO ACCOUNT", selectedMode == "DEMO", Modifier.weight(1f).testTag("trade_review_toggle_demo")) { selectedMode = "DEMO" }
            }
            IconButton(
                onClick = { refreshTick++ },
                modifier = Modifier.testTag("trade_review_refresh")
            ) {
                if (refreshing) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = GoldPrimary)
                else Icon(Icons.Default.Refresh, contentDescription = "Refresh from MT5", tint = TextSecondary)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TodayPnlCard("REAL Today P/L", liveState, Modifier.weight(1f).testTag("trade_review_real_card"))
            TodayPnlCard("DEMO Today P/L", demoState, Modifier.weight(1f).testTag("trade_review_demo_card"))
        }

        when (val state = current) {
            ModeState.Loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = GoldPrimary)
            }
            ModeState.NotLoggedIn -> LoginPrompt(onOpenLogin)
            is ModeState.Ready -> ReadyContent(state)
        }
    }
}

@Composable
private fun ModeToggle(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .background(if (selected) DarkSurfaceVariant else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) TextPrimary else TextMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TodayPnlCard(title: String, state: ModeState, modifier: Modifier) {
    Column(
        modifier = modifier.background(DarkSurface, RoundedCornerShape(12.dp)).border(1.dp, CardBorder, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        when (state) {
            ModeState.Loading -> Text("...", color = TextMuted, fontSize = 20.sp)
            ModeState.NotLoggedIn -> Text("Not logged in", color = TextMuted, fontSize = 14.sp)
            is ModeState.Ready -> Text(
                money(state.summary.totalProfit, state.snapshot.currency),
                color = pnlColor(state.summary.totalProfit),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun LoginPrompt(onOpenLogin: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(12.dp)).padding(24.dp).testTag("trade_review_login_prompt"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Login to MT5 to see live Trade Review", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Button(
            onClick = onOpenLogin,
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground),
            modifier = Modifier.testTag("trade_review_login_button")
        ) { Text("Login to MT5", fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun ReadyContent(state: ModeState.Ready) {
    val cur = state.snapshot.currency
    var symbolFilter by remember { mutableStateOf("ALL") }
    var resultFilter by remember { mutableStateOf("ALL") }
    var dateFilter by remember { mutableStateOf("TODAY") }
    var selectedRow by remember { mutableStateOf<TradeReviewRow?>(null) }

    val todayStart = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
    val cutoff = when (dateFilter) {
        "TODAY" -> todayStart
        "7D" -> todayStart - 6 * 86_400L
        else -> 0L
    }
    val symbols = state.allSummary.rows.map { it.symbol }.filter { it.isNotBlank() }.distinct().sorted()
    val rows = state.allSummary.rows.filter { row ->
        (row.open || (row.closedAtEpochSec ?: 0L) >= cutoff) &&
            (symbolFilter == "ALL" || row.symbol.equals(symbolFilter, true)) &&
            when (resultFilter) {
                "WIN" -> !row.open && row.profit > 0.0
                "LOSS" -> !row.open && row.profit < 0.0
                "OPEN" -> row.open
                else -> true
            }
    }
    val s = TradeReviewCalculator.summarizeRows(rows)

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(12.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("PAIR", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf("ALL") + symbols) { option ->
                        FilterChip(
                            selected = symbolFilter == option,
                            onClick = { symbolFilter = option },
                            label = { Text(option, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = GoldPrimary,
                                selectedLabelColor = DarkBackground,
                                containerColor = DarkSurfaceVariant,
                                labelColor = TextSecondary,
                            ),
                            modifier = Modifier.testTag("trade_review_filter_symbol_$option")
                        )
                    }
                }
                Text("RESULT", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("ALL", "WIN", "LOSS", "OPEN").forEach { option ->
                        FilterChip(
                            selected = resultFilter == option,
                            onClick = { resultFilter = option },
                            label = { Text(option, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = GoldPrimary,
                                selectedLabelColor = DarkBackground,
                                containerColor = DarkSurfaceVariant,
                                labelColor = TextSecondary,
                            ),
                            modifier = Modifier.testTag("trade_review_filter_result_$option")
                        )
                    }
                }
                Text("DATE", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("TODAY" to "TODAY", "7D" to "7 DAYS", "ALL" to "ALL LOADED").forEach { (value, label) ->
                        FilterChip(
                            selected = dateFilter == value,
                            onClick = { dateFilter = value },
                            label = { Text(label, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = GoldPrimary,
                                selectedLabelColor = DarkBackground,
                                containerColor = DarkSurfaceVariant,
                                labelColor = TextSecondary,
                            ),
                            modifier = Modifier.testTag("trade_review_filter_date_$value")
                        )
                    }
                }
            }
        }
        item {
            Column(
                modifier = Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StatRow("Total P/L (filter)", money(s.totalProfit, cur), pnlColor(s.totalProfit))
                StatRow("Trades shown", s.totalTrades.toString(), TextPrimary)
                StatRow("Wins / Losses", "${s.wins} / ${s.losses}", TextPrimary)
                StatRow("Win Rate", s.winRate?.let { String.format(Locale.US, "%.0f%%", it) } ?: "-", TextPrimary)
                StatRow("Biggest Win", s.biggestWin?.let { money(it, cur) } ?: "-", s.biggestWin?.let { ProfitGreen } ?: TextPrimary)
                StatRow("Biggest Loss", s.biggestLoss?.let { money(it, cur) } ?: "-", s.biggestLoss?.let { LossRed } ?: TextPrimary)
                StatRow("Open Positions P/L", money(s.openProfit, cur), pnlColor(s.openProfit))
            }
        }
        item { EquityCurve(s.equityPoints) }
        if (s.rows.isEmpty()) {
            item {
                Text(
                    "No trades match these filters",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("trade_review_no_trades")
                )
            }
        } else {
            items(s.rows, key = { "${it.open}-${it.ticket}" }) { row ->
                TradeRowCard(row, cur) { selectedRow = row }
            }
        }
    }

    selectedRow?.let { row ->
        AlertDialog(
            onDismissRequest = { selectedRow = null },
            title = { Text("${row.symbol} · ${row.direction}", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatRow("Ticket", row.ticket, TextPrimary)
                    StatRow("State", if (row.open) "OPEN" else "CLOSED", if (row.open) GoldPrimary else TextPrimary)
                    StatRow("Time", row.time, TextPrimary)
                    StatRow("Volume (lots)", row.lot?.let { String.format(Locale.US, "%.2f", it) } ?: "-", TextPrimary)
                    StatRow("Entry", price(row.entry), TextPrimary)
                    StatRow(if (row.open) "Current" else "Exit", price(row.exitOrCurrent), TextPrimary)
                    StatRow("Profit", money(row.profit, cur), pnlColor(row.profit))
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedRow = null }) { Text("CLOSE") }
            },
            containerColor = DarkSurface,
        )
    }
}

@Composable
private fun StatRow(label: String, value: String, color: Color) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = TextSecondary, fontSize = 13.sp)
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun EquityCurve(points: List<Double>) {
    Box(
        modifier = Modifier.fillMaxWidth().height(140.dp).background(DarkSurface, RoundedCornerShape(12.dp)).padding(12.dp).testTag("trade_review_equity_curve"),
        contentAlignment = Alignment.Center
    ) {
        if (points.size < 2) {
            Text("No trades yet today", color = TextMuted, fontSize = 12.sp)
        } else {
            val lineColor = if (points.last() >= 0) ProfitGreen else LossRed
            Canvas(modifier = Modifier.fillMaxSize()) {
                val min = minOf(points.min(), 0.0)
                val max = maxOf(points.max(), 0.0)
                val range = (max - min).takeIf { it > 0 } ?: 1.0
                fun y(v: Double) = (size.height * (1 - (v - min) / range)).toFloat()
                val stepX = size.width / (points.size - 1)
                drawLine(CardBorder, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), strokeWidth = 1f)
                val path = Path()
                points.forEachIndexed { i, v ->
                    val x = i * stepX
                    if (i == 0) path.moveTo(x, y(v)) else path.lineTo(x, y(v))
                }
                drawPath(path, lineColor, style = Stroke(width = 4f))
            }
        }
    }
}

@Composable
private fun TradeRowCard(row: TradeReviewRow, currency: String, onClick: () -> Unit) {
    val dirColor = if (row.direction == "BUY") ProfitGreen else LossRed
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
            .background(DarkSurface, RoundedCornerShape(10.dp)).padding(12.dp)
            .testTag("trade_review_row_${row.ticket}"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(row.symbol, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(row.direction, color = dirColor, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(row.lot?.let { String.format(Locale.US, "%.2f", it) } ?: "-", color = TextSecondary, fontSize = 12.sp)
            }
            Text(money(row.profit, currency), color = pnlColor(row.profit), fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${row.time}  ·  #${row.ticket}", color = TextMuted, fontSize = 11.sp)
            Text(
                "${price(row.entry)} -> ${price(row.exitOrCurrent)}  ·  ${if (row.open) "Open" else "Closed"}",
                color = if (row.open) GoldPrimary else TextSecondary,
                fontSize = 11.sp
            )
        }
    }
}

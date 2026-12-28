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
import androidx.compose.foundation.selection.selectable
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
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
    val openedAtEpochSec: Long? = null,
    val commission: Double? = null,
    val swap: Double? = null,
    val fees: Double? = null,
    val stopLoss: Double? = null,
    val takeProfit: Double? = null,
) {
    /** Deal profit plus commission, swap and fees, as the broker charged them. */
    val netProfit: Double get() = profit + (commission ?: 0.0) + (swap ?: 0.0) + (fees ?: 0.0)

    val durationSeconds: Long?
        get() = if (open || openedAtEpochSec == null || closedAtEpochSec == null) null
        else (closedAtEpochSec - openedAtEpochSec).coerceAtLeast(0L)
}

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

    val commission: Double get() = rows.sumOf { it.commission ?: 0.0 }
    val swap: Double get() = rows.sumOf { it.swap ?: 0.0 }
    val fees: Double get() = rows.sumOf { it.fees ?: 0.0 }
    val grossProfit: Double get() = rows.sumOf { if (it.open) 0.0 else it.profit }

    /** Net P/L: deal profit plus the broker commission, swap and fees. */
    val netProfit: Double get() = rows.sumOf { if (it.open) it.profit else it.netProfit }

    val profitFactor: Double?
        get() {
            val won = rows.filter { !it.open && it.profit > 0.0 }.sumOf { it.profit }
            val lost = rows.filter { !it.open && it.profit < 0.0 }.sumOf { -it.profit }
            return if (lost > 0.0) won / lost else null
        }

    val avgWin: Double?
        get() = rows.filter { !it.open && it.profit > 0.0 }.takeIf { it.isNotEmpty() }?.map { it.profit }?.average()

    val avgLoss: Double?
        get() = rows.filter { !it.open && it.profit < 0.0 }.takeIf { it.isNotEmpty() }?.map { it.profit }?.average()

    /** Largest peak-to-trough fall of the running closed P/L curve. */
    val maxDrawdown: Double
        get() {
            var peak = Double.NEGATIVE_INFINITY
            var worst = 0.0
            for (point in equityPoints) {
                peak = maxOf(peak, point)
                worst = maxOf(worst, peak - point)
            }
            return worst
        }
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
                    openedAtEpochSec = parseEpoch(deal.optString("opened_at")),
                    commission = deal.doubleOrNull("commission"),
                    swap = deal.doubleOrNull("swap"),
                    fees = deal.doubleOrNull("fees"),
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
                stopLoss = pos.doubleOrNull("stop_loss"),
                takeProfit = pos.doubleOrNull("take_profit"),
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

/**
 * Broker label for a Review snapshot: the terminal-reported brand of the
 * account the trades belong to, never the Bot-selected brand when Review
 * is reading the other paired account.
 */
internal fun tradeReviewBrokerLabel(
    snapshot: MT5RemoteBridgeClient.Snapshot,
    selectedBrand: String,
): String =
    snapshot.raw.optJSONObject("managed_execution")?.optString("broker_brand")
        ?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
        ?: selectedBrand.trim().uppercase().ifBlank { "MT5" }

private fun MT5RemoteBridgeClient.Snapshot.isReviewReady(): Boolean =
    connected && terminalConnected && snapshotsValid && actualLogin.isNotBlank() &&
        positions != null && closedDeals != null

private fun money(value: Double, currency: String): String {
    // A malformed payload must never render "NaN" as money.
    if (!value.isFinite()) return "-"
    val sign = if (value > 0) "+" else if (value < 0) "-" else ""
    return "$sign${String.format(Locale.US, "%,.2f", kotlin.math.abs(value))} $currency".trim()
}

private fun price(value: Double?): String =
    value?.takeIf { it.isFinite() }
        ?.let { String.format(Locale.US, if (it >= 100) "%.2f" else "%.5f", it) } ?: "-"

private fun pnlColor(value: Double): Color = when {
    value > 0 -> ProfitGreen
    value < 0 -> LossRed
    else -> TextPrimary
}

private fun durationText(seconds: Long?): String {
    if (seconds == null) return "-"
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return when {
        hours > 0 -> String.format(Locale.US, "%dh %02dm", hours, minutes)
        minutes > 0 -> String.format(Locale.US, "%dm %02ds", minutes, secs)
        else -> String.format(Locale.US, "%ds", secs)
    }
}

private fun csvField(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

/** CSV of exactly the rows on screen. No sample trade is ever added. */
private fun tradeCsv(rows: List<TradeReviewRow>, broker: String, mode: String, server: String): String = buildString {
    appendLine(
        "ticket,symbol,type,state,open_time,close_time,open_price,close_price,lot,sl,tp,swap,commission,fees,profit,net_profit,duration_seconds,broker,mode,server"
    )
    for (row in rows) {
        val openIso = row.openedAtEpochSec?.let { Instant.ofEpochSecond(it).toString() }.orEmpty()
        val closeIso = row.closedAtEpochSec?.let { Instant.ofEpochSecond(it).toString() }.orEmpty()
        val profitText = String.format(Locale.US, "%.2f", row.profit)
        val netText = String.format(Locale.US, "%.2f", row.netProfit)
        appendLine(
            listOf(
                csvField(row.ticket), csvField(row.symbol), csvField(row.direction),
                csvField(if (row.open) "OPEN" else "CLOSED"), csvField(openIso), csvField(closeIso),
                csvField(price(row.entry)), csvField(price(row.exitOrCurrent)),
                csvField(row.lot?.let { String.format(Locale.US, "%.2f", it) } ?: ""),
                csvField(price(row.stopLoss)), csvField(price(row.takeProfit)),
                csvField(row.swap?.let { String.format(Locale.US, "%.2f", it) } ?: ""),
                csvField(row.commission?.let { String.format(Locale.US, "%.2f", it) } ?: ""),
                csvField(row.fees?.let { String.format(Locale.US, "%.2f", it) } ?: ""),
                csvField(profitText), csvField(netText),
                csvField(row.durationSeconds?.toString() ?: ""),
                csvField(broker), csvField(mode), csvField(server),
            )
        )
    }
}

private sealed interface ModeState {
    data object Loading : ModeState
    data object NotLoggedIn : ModeState
    data class Error(val message: String) : ModeState
    data class Ready(
        val snapshot: MT5RemoteBridgeClient.Snapshot,
        val summary: TradeReviewSummary,
        val allSummary: TradeReviewSummary,
        val broker: String,
        val mode: String,
    ) : ModeState
}

@Composable
fun TradeReviewTab(
    viewModel: DestinedFXViewModel,
    onOpenLogin: () -> Unit,
    loadSnapshot: suspend (String) -> MT5RemoteBridgeClient.Snapshot? = {
        viewModel.fetchMt5SnapshotForMode(it)
    },
) {
    // Collected, not read once: a verified login adopting a new Bot mode
    // while Review is composed must move Review to that account.
    val selectedBotMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    // Open on the mode that is actually signed in: after a DEMO login the
    // Review must not open on an empty REAL "login to see" prompt (or the
    // reverse), even if the persisted Bot selection drifted.
    var selectedMode by remember(selectedBotMode) {
        mutableStateOf(tradeReviewInitialMode(selectedBotMode, viewModel.pairedMt5Modes()))
    }
    // Seed from the live Bot monitor snapshot (the session login just
    // verified) so Review recognises the login immediately instead of
    // waiting on a fresh terminal round trip.
    fun cachedState(mode: String): ModeState {
        val snapshot = viewModel.managedMt5BridgeSnapshot.value ?: return ModeState.Loading
        if (snapshot.actualAccountMode.uppercase() != mode || !snapshot.isReviewReady()) {
            return ModeState.Loading
        }
        return ModeState.Ready(
            snapshot,
            TradeReviewCalculator.summarize(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
            TradeReviewCalculator.summarizeAll(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
            tradeReviewBrokerLabel(snapshot, viewModel.selectedMt5BrokerBrand.value),
            mode,
        )
    }
    var liveState by remember { mutableStateOf<ModeState>(cachedState("LIVE")) }
    var demoState by remember { mutableStateOf<ModeState>(cachedState("DEMO")) }
    var refreshTick by remember { mutableStateOf(0L) }
    var refreshing by remember { mutableStateOf(false) }

    suspend fun load(mode: String): ModeState {
        // Wrap in Result so a timeout (outer null) is distinguishable from a
        // loader that legitimately returned "no paired login" (inner null):
        // a slow terminal is an error to retry, not a logged-out account.
        // 10s budget: a Funnel round trip plus a possible pairing refresh
        // routinely exceeds 3s, and a short budget turned a signed-in
        // account into a permanent error. The refresh loop keeps retrying.
        val loaded = try {
            withTimeoutOrNull(10_000L) { Result.success(loadSnapshot(mode)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // Keep showing the verified session's trades while reconnecting
            // instead of replacing them with an error or a login prompt.
            cachedState(mode).takeIf { it is ModeState.Ready }?.let { return it }
            return ModeState.Error(
                "Couldn't load Trade Review: ${e.message ?: "terminal request failed"}. Tap refresh to retry."
            )
        } ?: run {
            cachedState(mode).takeIf { it is ModeState.Ready }?.let { return it }
            return ModeState.Error(
                "Trade Review timed out waiting for the terminal. Tap refresh to retry."
            )
        }
        val snapshot = loaded.getOrNull() ?: return ModeState.NotLoggedIn
        if (!snapshot.isReviewReady()) {
            // A snapshot carrying a login that is offline/invalid is a load
            // error, not "not logged in" and not an empty trade list. The
            // same holds when this phone holds a paired session for the
            // mode but the terminal has not reported its account yet.
            if (snapshot.actualLogin.isBlank() && mode !in viewModel.pairedMt5Modes()) {
                return ModeState.NotLoggedIn
            }
            return ModeState.Error(
                if (!snapshot.connected || !snapshot.terminalConnected)
                    "MT5 terminal is offline for this account. Reconnecting automatically — tap refresh to retry."
                else
                    "Trade data is unavailable from the terminal right now. Tap refresh to retry."
            )
        }
        return ModeState.Ready(
            snapshot,
            TradeReviewCalculator.summarize(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
            TradeReviewCalculator.summarizeAll(snapshot.positions.orEmpty(), snapshot.closedDeals.orEmpty()),
            tradeReviewBrokerLabel(snapshot, viewModel.selectedMt5BrokerBrand.value),
            mode,
        )
    }

    suspend fun refreshBoth() {
        refreshing = true
        try {
            coroutineScope {
                val live = async { load("LIVE") }
                val demo = async { load("DEMO") }
                liveState = live.await()
                demoState = demo.await()
            }
        } finally {
            refreshing = false
        }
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
            is ModeState.Error -> ErrorPrompt(state.message) { refreshTick++ }
            is ModeState.Ready -> ReadyContent(state)
        }
    }
}

@Composable
private fun ModeToggle(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .background(if (selected) DarkSurfaceVariant else Color.Transparent, RoundedCornerShape(8.dp))
            .selectable(selected = selected, onClick = onClick, role = androidx.compose.ui.semantics.Role.Tab)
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
            ModeState.NotLoggedIn -> Text(tr("Not logged in", "Non connecté", "Sin sesión"), color = TextMuted, fontSize = 14.sp)
            is ModeState.Error -> Text(tr("Unavailable", "Indisponible", "No disponible"), color = LossRed, fontSize = 14.sp)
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
        Text(tr("Login to MT5 to see live Trade Review", "Connectez-vous à MT5 pour voir l'historique", "Inicia sesión en MT5 para ver el historial"), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Button(
            onClick = onOpenLogin,
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground),
            modifier = Modifier.testTag("trade_review_login_button")
        ) { Text(tr("Login to MT5", "Connexion MT5", "Iniciar sesión MT5"), fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun ErrorPrompt(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(12.dp)).padding(24.dp).testTag("trade_review_error"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(message, color = LossRed, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground),
            modifier = Modifier.testTag("trade_review_retry")
        ) { Text(tr("Retry", "Réessayer", "Reintentar"), fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun ReadyContent(state: ModeState.Ready) {
    val cur = state.snapshot.currency
    // Filters/detail are per account: keying by mode+login+server stops a
    // DEMO symbol filter (or open detail) leaking into REAL after a mode
    // switch, where it would silently hide every trade.
    val accountKey = "${state.mode}|${state.snapshot.actualLogin}|${state.snapshot.actualServer}"
    var symbolFilter by remember(accountKey) { mutableStateOf("ALL") }
    var resultFilter by remember(accountKey) { mutableStateOf("ALL") }
    var dateFilter by remember(accountKey) { mutableStateOf("TODAY") }
    var selectedRow by remember(accountKey) { mutableStateOf<TradeReviewRow?>(null) }
    val context = LocalContext.current
    var csvToSave by remember(accountKey) { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val csv = csvToSave
        if (uri != null && csv != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
            }
        }
        csvToSave = null
    }

    val todayStart = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
    val cutoff = when (dateFilter) {
        "TODAY" -> todayStart
        "7D" -> todayStart - 6 * 86_400L
        else -> 0L
    }
    val symbols = state.allSummary.rows.map { it.symbol }.filter { it.isNotBlank() }.distinct().sorted()
    // Same account, refreshed data: a filter symbol that no longer exists
    // would show an unexplained empty list with no chip selected — reset it.
    LaunchedEffect(symbols, accountKey) {
        if (symbolFilter != "ALL" && symbols.none { it.equals(symbolFilter, true) }) symbolFilter = "ALL"
    }
    val rows = state.allSummary.rows.filter { row ->
        (row.open || (row.closedAtEpochSec ?: 0L) >= cutoff) &&
            (symbolFilter == "ALL" || row.symbol.equals(symbolFilter, true)) &&
            when (resultFilter) {
                "OPEN" -> row.open
                "CLOSED" -> !row.open
                else -> true
            }
    }
    val s = TradeReviewCalculator.summarizeRows(rows)

    LazyColumn(
        modifier = Modifier.testTag("trade_review_list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(12.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(tr("PAIR", "PAIRE", "PAR"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf("ALL") + symbols) { option ->
                        FilterChip(
                            selected = symbolFilter == option,
                            onClick = { symbolFilter = option },
                            label = { Text(if (option == "ALL") tr("ALL", "TOUT", "TODO") else option, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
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
                Text(tr("RESULT", "RÉSULTAT", "RESULTADO"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("ALL", "OPEN", "CLOSED").forEach { option ->
                        FilterChip(
                            selected = resultFilter == option,
                            onClick = { resultFilter = option },
                            label = { Text(tr(when (option) { "ALL" -> "ALL"; "OPEN" -> "OPEN"; else -> "CLOSED" }, when (option) { "ALL" -> "TOUT"; "OPEN" -> "OUVERT"; else -> "FERMÉ" }, when (option) { "ALL" -> "TODO"; "OPEN" -> "ABIERTA"; else -> "CERRADA" }), fontSize = 9.sp, fontWeight = FontWeight.Bold) },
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
                Text(tr("DATE", "DATE", "FECHA"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("TODAY" to tr("TODAY", "AUJOURD'HUI", "HOY"), "7D" to tr("7 DAYS", "7 JOURS", "7 DÍAS"), "ALL" to tr("ALL LOADED", "TOUT", "TODO")).forEach { (value, label) ->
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
                Text(
                    tr("Source", "Source", "Fuente") + ": Live MT5 - ${state.broker} ${state.mode} · ${state.snapshot.actualServer.ifBlank { tr("server unknown", "serveur inconnu", "servidor desconocido") }}" +
                        " · " + tr(
                            "Closed: Bot trades only, last 90 days (max 100). Open: all account positions.",
                            "Fermés : trades du Bot uniquement, 90 derniers jours (max 100). Ouverts : toutes les positions du compte.",
                            "Cerradas: solo operaciones del Bot, últimos 90 días (máx. 100). Abiertas: todas las posiciones de la cuenta.",
                        ),
                    color = TextMuted,
                    fontSize = 10.sp,
                )
                Text(
                    tr("Last updated", "Dernière mise à jour", "Última actualización") + ": ${java.time.LocalTime.now().withNano(0)}",
                    color = TextMuted,
                    fontSize = 10.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("REAL BROKER TRADES ONLY", "TRADES RÉELS DU BROKER UNIQUEMENT", "SOLO OPERACIONES REALES DEL BRÓKER"), color = TextSecondary, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            csvToSave = tradeCsv(rows, state.broker, state.mode, state.snapshot.actualServer)
                            exportLauncher.launch("destinedfx-${state.broker.lowercase(Locale.US)}-${state.mode.lowercase(Locale.US)}-trades.csv")
                        },
                        modifier = Modifier.testTag("trade_review_export_csv")
                    ) { Text(tr("EXPORT CSV", "EXPORTER CSV", "EXPORTAR CSV"), color = GoldPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                    TextButton(
                        onClick = {
                            val summary = buildString {
                                appendLine("DestinedFX Trade Review · ${state.broker} ${state.mode}")
                                appendLine("Total P/L: ${money(s.totalProfit, cur)} · Win rate: ${s.winRate?.let { String.format(Locale.US, "%.0f%%", it) } ?: "-"} · Trades: ${s.totalTrades}")
                                rows.take(20).forEach { row ->
                                    appendLine("${row.symbol} ${row.direction} ${row.lot?.let { String.format(Locale.US, "%.2f", it) } ?: "-"} lot · ${money(row.profit, cur)} · ${if (row.open) "Open" else "Closed"}")
                                }
                            }
                            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(android.content.Intent.EXTRA_SUBJECT, "DestinedFX Trade Review")
                                putExtra(android.content.Intent.EXTRA_TEXT, summary)
                            }
                            context.startActivity(android.content.Intent.createChooser(send, "Share Trade Review"))
                        },
                        modifier = Modifier.testTag("trade_review_share")
                    ) { Text(tr("SHARE", "PARTAGER", "COMPARTIR"), color = GoldPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                }
                StatRow(tr("Total P/L (filter)", "P/L total (filtre)", "P/L total (filtro)"), money(s.totalProfit, cur), pnlColor(s.totalProfit))
                StatRow(tr("Trades shown", "Trades affichés", "Operaciones mostradas"), s.totalTrades.toString(), TextPrimary)
                StatRow(tr("Wins / Losses", "Gains / Pertes", "Ganancias / Pérdidas"), "${s.wins} / ${s.losses}", TextPrimary)
                StatRow(tr("Win Rate", "Taux de réussite", "Tasa de acierto"), s.winRate?.let { String.format(Locale.US, "%.0f%%", it) } ?: "-", TextPrimary)
                StatRow(tr("Biggest Win", "Meilleur gain", "Mayor ganancia"), s.biggestWin?.let { money(it, cur) } ?: "-", s.biggestWin?.let { ProfitGreen } ?: TextPrimary)
                StatRow(tr("Biggest Loss", "Plus grosse perte", "Mayor pérdida"), s.biggestLoss?.let { money(it, cur) } ?: "-", s.biggestLoss?.let { LossRed } ?: TextPrimary)
                StatRow(tr("Avg Win / Avg Loss", "Gain moyen / Perte moyenne", "Ganancia media / Pérdida media"), (s.avgWin?.let { money(it, cur) } ?: "-") + " / " + (s.avgLoss?.let { money(it, cur) } ?: "-"), TextPrimary)
                StatRow(tr("Profit Factor", "Facteur de profit", "Factor de beneficio"), s.profitFactor?.let { String.format(Locale.US, "%.2f", it) } ?: "-", TextPrimary)
                StatRow(tr("Max Drawdown", "Perte maximale", "Drawdown máximo"), money(s.maxDrawdown, cur), if (s.maxDrawdown > 0) LossRed else TextPrimary)
                StatRow(tr("Commission + Swap + Fees", "Commission + Swap + Frais", "Comisión + Swap + Cargos"), money(s.commission + s.swap + s.fees, cur), pnlColor(s.commission + s.swap + s.fees))
                StatRow(tr("Net P/L (after costs)", "P/L net (après frais)", "P/L neto (tras costes)"), money(s.netProfit, cur), pnlColor(s.netProfit))
                StatRow(tr("Open Positions P/L", "P/L positions ouvertes", "P/L posiciones abiertas"), money(s.openProfit, cur), pnlColor(s.openProfit))
            }
        }
        item { EquityCurve(s.equityPoints) }
        if (s.rows.isEmpty()) {
            item {
                Text(
                    if (state.allSummary.rows.isEmpty())
                        "No trades yet. Start Bot in Bot tab."
                    else tr("No trades match these filters", "Aucun trade pour ces filtres", "Ninguna operación con estos filtros"),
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
                    StatRow(tr("Ticket", "Ticket", "Ticket"), row.ticket, TextPrimary)
                    StatRow(tr("State", "État", "Estado"), if (row.open) tr("OPEN", "OUVERT", "ABIERTA") else tr("CLOSED", "FERMÉ", "CERRADA"), if (row.open) GoldPrimary else TextPrimary)
                    StatRow(tr("Time", "Heure", "Hora"), row.time, TextPrimary)
                    StatRow(tr("Duration", "Durée", "Duración"), durationText(row.durationSeconds), TextPrimary)
                    StatRow(tr("Volume (lots)", "Volume (lots)", "Volumen (lotes)"), row.lot?.let { String.format(Locale.US, "%.2f", it) } ?: "-", TextPrimary)
                    StatRow(tr("Entry", "Entrée", "Entrada"), price(row.entry), TextPrimary)
                    StatRow(if (row.open) tr("Current", "Actuel", "Actual") else tr("Exit", "Sortie", "Salida"), price(row.exitOrCurrent), TextPrimary)
                    StatRow(tr("Stop Loss", "Stop Loss", "Stop Loss"), price(row.stopLoss), TextPrimary)
                    StatRow("TP1", price(tradeLevels(row).tp1), TextPrimary)
                    StatRow("TP2", price(tradeLevels(row).tp2), TextPrimary)
                    StatRow("Risk : Reward", tradeLevels(row).rewardRisk?.let { String.format(Locale.US, "1:%.2f", it) } ?: "-", TextPrimary)
                    StatRow(tr("Commission", "Commission", "Comisión"), row.commission?.let { money(it, cur) } ?: "-", TextPrimary)
                    StatRow(tr("Swap", "Swap", "Swap"), row.swap?.let { money(it, cur) } ?: "-", TextPrimary)
                    StatRow(tr("Fees", "Frais", "Cargos"), row.fees?.let { money(it, cur) } ?: "-", TextPrimary)
                    StatRow(tr("Profit", "Profit", "Beneficio"), money(row.profit, cur), pnlColor(row.profit))
                    StatRow(tr("Net P/L", "P/L net", "P/L neto"), money(row.netProfit, cur), pnlColor(row.netProfit))
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedRow = null }) { Text(tr("CLOSE", "FERMER", "CERRAR")) }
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
            Text(tr("No trades yet today", "Aucun trade aujourd'hui", "Sin operaciones hoy"), color = TextMuted, fontSize = 12.sp)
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
        val levels = tradeLevels(row)
        Text(
            "SL ${price(row.stopLoss)} · TP1 ${price(levels.tp1)} · TP2 ${price(levels.tp2)} · R:R ${levels.rewardRisk?.let { String.format(Locale.US, "1:%.2f", it) } ?: "-"}",
            color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
        )
    }
}

private data class TradeLevels(val tp1: Double?, val tp2: Double?, val rewardRisk: Double?)

private fun tradeLevels(row: TradeReviewRow): TradeLevels {
    val entry = row.entry ?: return TradeLevels(null, row.takeProfit, null)
    val stop = row.stopLoss
    val tp = row.takeProfit?.takeIf { it > 0.0 }
    val risk = if (stop != null && stop > 0.0) kotlin.math.abs(entry - stop) else 0.0
    val buy = row.direction.contains("BUY", ignoreCase = true)
    val tp1 = if (risk > 0.0) (if (buy) entry + risk else entry - risk) else null
    val rr = if (risk > 0.0 && tp != null) kotlin.math.abs(tp - entry) / risk else null
    return TradeLevels(tp1, tp, rr)
}

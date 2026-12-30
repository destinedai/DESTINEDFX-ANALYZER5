package com.example.ui.bot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.CardBorder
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

enum class BotTab(val label: String) {
    QUOTES("QUOTES"),
    CHART("CHART"),
    TRADE("TRADE"),
    HISTORY("HISTORY"),
    ACCOUNT("ACCOUNT"),
}

data class BotAccountUi(
    val broker: String = "MT5",
    val login: String = "",
    val server: String = "",
    val mode: String = "",
    val currency: String = "",
    val balance: Double? = null,
    val equity: Double? = null,
    val margin: Double? = null,
    val freeMargin: Double? = null,
    val marginLevel: Double? = null,
    val leverage: Int? = null,
    val connected: Boolean = false,
    /** Identity-verified terminal link (zero-balance Live scan path). */
    val identityConnected: Boolean = false,
    val scanOnly: Boolean = false,
    val liveAuthorized: Boolean = false,
    val profitToday: Double? = null,
    val sizingSymbol: String = "",
    val riskPercent: Double? = null,
    val riskBudget: Double? = null,
    val calculatedLot: Double? = null,
    val volumeCap: Double? = null,
    val volumeMin: Double? = null,
    val volumeMax: Double? = null,
    val volumeStep: Double? = null,
    val contractSize: Double? = null,
    val tickValue: Double? = null,
    val requiredMargin: Double? = null,
    val sizingReason: String = "",
    val connectionReason: String = "",
)

data class BotQuoteUi(
    val symbol: String,
    val bid: Double,
    val ask: Double,
    val digits: Int,
    val timestampMs: Long,
)

data class BotPositionUi(
    val ticket: String,
    val symbol: String,
    val side: String,
    val volume: Double,
    val openPrice: Double,
    val currentPrice: Double?,
    val profit: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val swap: Double,
    val managedByBot: Boolean,
)

data class BotHistoryUi(
    val ticket: String,
    val positionId: String,
    val symbol: String,
    val side: String,
    val volume: Double,
    val openPrice: Double,
    val closePrice: Double,
    val profit: Double,
    val openedAt: String,
    val closedAt: String,
    val comment: String,
    val commission: Double? = null,
    val swap: Double? = null,
    val fees: Double? = null,
)

data class BotCandleUi(
    val symbol: String,
    val timeframe: String,
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
)

/** Exact typed phrase the bridge/policy require before live trading. */
const val BOT_LIVE_CONFIRM_PHRASE = "CONFIRM REAL TRADE"

/** Demo STARTs directly; live STARTs only after typed confirmation + lease. */
internal fun botStartNeedsLiveConfirm(mode: String, liveAuthorized: Boolean): Boolean =
    mode.equals("LIVE", ignoreCase = true) && !liveAuthorized

/**
 * Either signal being LIVE requires the typed confirmation: a snapshot
 * whose account mode is momentarily blank must not let a selected-LIVE
 * profile START without the confirm dialog (the command gate would block
 * it with no way to confirm from that tap).
 */
internal fun botStartNeedsLiveConfirm(
    selectedMode: String,
    actualMode: String,
    liveAuthorized: Boolean,
    scanOnly: Boolean = false,
): Boolean =
    // Scan-only places no order, so no typed LIVE confirmation for it.
    !scanOnly && (selectedMode.equals("LIVE", ignoreCase = true) ||
        actualMode.equals("LIVE", ignoreCase = true)) && !liveAuthorized

/**
 * START/CONTINUE need a live terminal: while OFFLINE the tap could only fail
 * (or queue against a stale session), so the buttons stay disabled until
 * reconnect. STOP is deliberately not gated this way — stopping must always
 * be attemptable.
 */
internal fun botStartEnabled(connected: Boolean, busy: Boolean, pending: Boolean, state: String): Boolean =
    connected && !busy && !pending && state in setOf("STOPPED", "READY", "CONNECTED", "ERROR")

/**
 * Closed broker candles for the chart symbol/timeframe, oldest first,
 * capped to the last [limit]. Falls back to any timeframe present for the
 * symbol; never invents bars.
 */
internal fun selectBotChartCandles(
    candles: List<BotCandleUi>,
    symbol: String,
    timeframe: String,
    limit: Int = 60,
): List<BotCandleUi> {
    val forSymbol = candles.filter {
        it.symbol.equals(symbol, ignoreCase = true) &&
            it.open > 0.0 && it.high >= maxOf(it.open, it.close) &&
            it.low <= minOf(it.open, it.close) && it.low > 0.0
    }
    if (forSymbol.isEmpty()) return emptyList()
    val preferred = forSymbol.filter { it.timeframe.equals(timeframe, ignoreCase = true) }
    val chosen = preferred.ifEmpty {
        val fallbackTf = listOf("M15", "M5", "H1", "M1").firstOrNull { tf ->
            forSymbol.any { it.timeframe.equals(tf, ignoreCase = true) }
        } ?: forSymbol.first().timeframe
        forSymbol.filter { it.timeframe.equals(fallbackTf, ignoreCase = true) }
    }
    return chosen.sortedBy { it.timestampMs }.takeLast(limit.coerceAtLeast(1))
}

data class BotScannerRankUi(val symbol: String, val score: Double, val bias: String)

/** Non-finite scores (NaN/Infinity from a malformed payload) never render as "NaN". */
internal fun botScoreText(score: Double): String =
    if (score.isFinite()) String.format(Locale.US, "%.0f", score) else "—"

private fun finiteScore(value: Double): Double = value.takeIf { it.isFinite() } ?: 0.0

data class BotScannerUi(
    val status: String = "",
    val reason: String = "",
    val top: List<BotScannerRankUi> = emptyList(),
    val tradesToday: Int = 0,
    val dailyPnl: Double? = null,
    val pauseReason: String = "",
    val brainState: String = "",
    val focusSymbol: String = "",
    val focusTier: String = "",
    val focusScore: Double = 0.0,
    val insight: String = "",
    val homma: String = "",
    val momentum: String = "",
    val news: String = "",
    val cancelReason: String = "",
    val closedScore: Double = 0.0,
    val nextCheckSec: Int = 0,
    val journalBest: String = "",
    val journalWinRate: Double? = null,
    val journalExpectancyR: Double? = null,
)

data class BotTradingUi(
    val account: BotAccountUi,
    val positions: List<BotPositionUi>,
    val history: List<BotHistoryUi>,
    val primarySymbol: String,
    val quote: BotQuoteUi?,
    val secondarySymbols: List<String> = emptyList(),
    val quotes: List<BotQuoteUi> = emptyList(),
    val candles: List<BotCandleUi> = emptyList(),
    val chartSymbol: String = "",
    val chartTimeframe: String = "M15",
    val scanner: BotScannerUi = BotScannerUi(),
)

internal fun botTradingUi(snapshot: MT5RemoteBridgeClient.Snapshot?): BotTradingUi {
    if (snapshot == null) return BotTradingUi(BotAccountUi(), emptyList(), emptyList(), "", null)
    val quotes = snapshot.brokerQuotes.orEmpty().associateBy { it.symbol.uppercase() }
    val configured = snapshot.raw.optJSONObject("configuration")?.optJSONArray("symbols")
    val symbols = configured?.let { array ->
        (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
    }.orEmpty()
    val primary = symbols.firstOrNull { it.uppercase() != "AUTO" } ?: snapshot.brokerQuotes.orEmpty().firstOrNull()?.symbol.orEmpty()
    val quote = snapshot.brokerQuotes.orEmpty().firstOrNull { it.symbol.equals(primary, true) }
    val positions = snapshot.positions.orEmpty().map { position ->
        val symbol = position.optString("symbol")
        val side = position.optString("direction").uppercase()
        val q = quotes[symbol.uppercase()]
        val current = position.optDouble("current_price", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
            ?: q?.let { if (side == "BUY") it.bid else it.ask }
        BotPositionUi(
            ticket = position.optString("ticket"),
            symbol = symbol,
            side = side,
            volume = position.optDouble("volume", 0.0),
            openPrice = position.optDouble("open_price", 0.0),
            currentPrice = current,
            profit = position.optDouble("floating_profit", 0.0),
            stopLoss = position.optDouble("stop_loss", 0.0),
            takeProfit = position.optDouble("take_profit", 0.0),
            swap = position.optDouble("swap", 0.0),
            managedByBot = position.optBoolean("managed_by_ea", false),
        )
    }
    return BotTradingUi(
        account = BotAccountUi(
            broker = snapshot.actualCompany.ifBlank { snapshot.actualServer.substringBefore("-") },
            login = snapshot.actualLogin,
            server = snapshot.actualServer,
            mode = snapshot.actualAccountMode,
            currency = snapshot.currency,
            balance = snapshot.balance,
            equity = snapshot.equity,
            margin = snapshot.margin,
            freeMargin = snapshot.freeMargin,
            marginLevel = snapshot.marginLevel,
            leverage = snapshot.leverage,
            connected = snapshot.connected && snapshot.terminalConnected && snapshot.heartbeatFresh,
            identityConnected = snapshot.identityConnected && snapshot.terminalConnected &&
                snapshot.heartbeatFresh,
            scanOnly = snapshot.scanOnly,
            liveAuthorized = snapshot.liveAuthorized,
            profitToday = snapshot.profitToday,
            sizingSymbol = snapshot.raw.optJSONObject("sizing")?.optString("symbol").orEmpty(),
            riskPercent = snapshot.raw.optJSONObject("sizing")?.optDouble("risk_percent")?.takeIf { it.isFinite() },
            riskBudget = snapshot.raw.optJSONObject("sizing")?.optDouble("risk_budget")?.takeIf { it.isFinite() },
            calculatedLot = snapshot.raw.optJSONObject("sizing")?.optDouble("calculated_lot")?.takeIf { it.isFinite() && it > 0.0 },
            volumeCap = snapshot.raw.optJSONObject("sizing")?.optDouble("volume_cap")?.takeIf { it.isFinite() && it > 0.0 },
            volumeMin = snapshot.raw.optJSONObject("sizing")?.optDouble("volume_min")?.takeIf { it.isFinite() && it > 0.0 },
            volumeMax = snapshot.raw.optJSONObject("sizing")?.optDouble("volume_max")?.takeIf { it.isFinite() && it > 0.0 },
            volumeStep = snapshot.raw.optJSONObject("sizing")?.optDouble("volume_step")?.takeIf { it.isFinite() && it > 0.0 },
            contractSize = snapshot.raw.optJSONObject("sizing")?.optDouble("contract_size")?.takeIf { it.isFinite() && it > 0.0 },
            tickValue = snapshot.raw.optJSONObject("sizing")?.optDouble("tick_value")?.takeIf { it.isFinite() && it > 0.0 },
            requiredMargin = snapshot.raw.optJSONObject("sizing")?.optDouble("required_margin")?.takeIf { it.isFinite() && it > 0.0 },
            sizingReason = snapshot.raw.optJSONObject("sizing")?.optString("reason").orEmpty(),
            connectionReason = com.example.data.trade.maskedMt5ErrorDetail(
                snapshot.connectionErrorCode.ifBlank { snapshot.connectionWarning }
            ),
        ),
        positions = positions,
        history = botHistoryFromSnapshot(snapshot),
        primarySymbol = primary,
        quote = quote?.let { BotQuoteUi(it.symbol, it.bid, it.ask, it.digits, it.timestampMs) },
        secondarySymbols = symbols.drop(1),
        quotes = snapshot.brokerQuotes.orEmpty().map {
            BotQuoteUi(it.symbol, it.bid, it.ask, it.digits, it.timestampMs)
        },
        candles = snapshot.brokerCandles.orEmpty().map {
            BotCandleUi(it.symbol, it.timeframe, it.timestampMs, it.open, it.high, it.low, it.close)
        },
        chartSymbol = snapshot.activeChartSymbol,
        chartTimeframe = snapshot.activeChartTimeframe.ifBlank { "M15" },
        scanner = snapshot.raw.optJSONObject("scanner")?.let { sc ->
            val topArr = sc.optJSONArray("top")
            BotScannerUi(
                status = sc.optString("status"),
                reason = sc.optString("reason"),
                top = (0 until (topArr?.length() ?: 0)).mapNotNull { i ->
                    topArr?.optJSONObject(i)?.let { row ->
                        BotScannerRankUi(row.optString("symbol"), finiteScore(row.optDouble("score", 0.0)), row.optString("bias"))
                    }
                }.filter { it.symbol.isNotBlank() },
                tradesToday = sc.optInt("trades_today", 0),
                dailyPnl = sc.optDouble("daily_pnl", Double.NaN).takeIf { it.isFinite() },
                pauseReason = sc.optString("pause_reason"),
                brainState = sc.optJSONObject("brain")?.optString("state").orEmpty(),
                focusSymbol = sc.optJSONObject("brain")?.optString("focus_symbol").orEmpty(),
                focusTier = sc.optJSONObject("brain")?.optString("focus_tier").orEmpty(),
                focusScore = finiteScore(sc.optJSONObject("brain")?.optDouble("focus_score", 0.0) ?: 0.0),
                insight = sc.optJSONObject("brain")?.optString("insight").orEmpty(),
                homma = sc.optJSONObject("brain")?.optString("homma").orEmpty(),
                momentum = sc.optJSONObject("brain")?.optString("momentum").orEmpty(),
                news = sc.optJSONObject("brain")?.optString("news").orEmpty(),
                cancelReason = sc.optJSONObject("brain")?.optString("cancel_reason").orEmpty(),
                closedScore = finiteScore(sc.optJSONObject("brain")?.optDouble("closed_score", 0.0) ?: 0.0),
                nextCheckSec = sc.optJSONObject("brain")?.optInt("next_check_sec", 0) ?: 0,
                journalBest = sc.optJSONObject("brain")?.optString("journal_best").orEmpty(),
                journalWinRate = sc.optJSONObject("brain")?.optDouble("journal_win_rate", Double.NaN)
                    ?.takeIf { it.isFinite() && it >= 0.0 },
                journalExpectancyR = sc.optJSONObject("brain")?.optDouble("journal_expectancy_r", Double.NaN)
                    ?.takeIf { it.isFinite() },
            )
        } ?: BotScannerUi(),
    )
}

internal fun botHistoryFromSnapshot(snapshot: MT5RemoteBridgeClient.Snapshot?): List<BotHistoryUi> {
    val rows = linkedMapOf<String, BotHistoryUi>()
    snapshot?.closedDeals.orEmpty().forEach { deal ->
        historyRow(deal)?.let { rows[it.ticket] = it }
    }
    return rows.values.sortedByDescending { it.closedAt }
}

internal suspend fun loadBotHistory(
    client: MT5RemoteBridgeClient?,
    snapshot: MT5RemoteBridgeClient.Snapshot?,
): List<BotHistoryUi> {
    val rows = linkedMapOf<String, BotHistoryUi>()
    botHistoryFromSnapshot(snapshot).forEach { rows[it.ticket] = it }
    if (client != null) {
        val page = runCatching { client.tradeHistory() }.getOrNull()
        page?.trades.orEmpty().forEach { event ->
            val payload = event.optJSONObject("payload") ?: return@forEach
            val deals = payload.optJSONArray("deals") ?: return@forEach
            for (index in 0 until deals.length()) {
                val deal = deals.optJSONObject(index) ?: continue
                historyRow(
                    deal,
                    fallbackSymbol = event.optString("symbol"),
                    fallbackSide = event.optString("direction"),
                )?.let { rows[it.ticket] = it }
            }
        }
    }
    return rows.values.sortedByDescending { it.closedAt }
}

private fun historyRow(
    deal: JSONObject,
    fallbackSymbol: String = "",
    fallbackSide: String = "",
): BotHistoryUi? {
    val ticket = deal.optString("ticket").takeIf(String::isNotBlank) ?: return null
    return BotHistoryUi(
        ticket = ticket,
        positionId = deal.optString("position_id"),
        symbol = deal.optString("symbol").ifBlank { fallbackSymbol },
        side = deal.optString("direction").ifBlank { fallbackSide }.uppercase(),
        volume = deal.optDouble("volume", 0.0),
        openPrice = deal.optDouble("entry_price", deal.optDouble("open_price", 0.0)),
        closePrice = deal.optDouble("price", deal.optDouble("close_price", 0.0)),
        profit = deal.optDouble("profit", 0.0),
        openedAt = deal.optString("opened_at").takeUnless { it == "UNAVAILABLE" }.orEmpty(),
        closedAt = deal.optString("closed_at"),
        comment = deal.optString("comment").ifBlank { "—" },
        commission = deal.optDouble("commission", Double.NaN).takeIf { it.isFinite() },
        swap = deal.optDouble("swap", Double.NaN).takeIf { it.isFinite() },
        fees = deal.optDouble("fees", Double.NaN).takeIf { it.isFinite() },
    )
}

@Composable
fun BotTradingDashboard(
    ui: BotTradingUi,
    busy: Boolean = false,
    message: String? = null,
    selectedMode: String = "",
    initialTab: BotTab = BotTab.QUOTES,
    initialShowTicket: Boolean = false,
    previewBanner: String? = null,
    onPoll: suspend () -> Unit = {},
    onRefreshHistory: suspend () -> List<BotHistoryUi> = { ui.history },
    onClosePosition: suspend (String) -> String = { "Close is unavailable." },
    onTightenStop: suspend (ticket: String, newStopLoss: Double) -> String =
        { _, _ -> "Stop-loss change is unavailable." },
    onPlaceOrder: suspend (side: String, volume: Double, stopLoss: Double, takeProfit: Double) -> String =
        { _, _, _, _ -> "Order is unavailable." },
    botState: String = "STOPPED",
    botStrategyId: String = "smc-confluence-1.0.0",
    botSymbol: String = "",
    botRiskPercent: Double = 0.25,
    botLot: Double = 0.01,
    onBotConfigChange: (strategyId: String, symbol: String, riskPercent: Double, lot: Double) -> Unit =
        { _, _, _, _ -> },
    onStartBot: suspend () -> String = { "START is unavailable." },
    onStartScanOnly: suspend () -> String = { "Scan-only START is unavailable." },
    onAuthorizeLive: suspend (typedConfirmation: String) -> String =
        { "Live confirmation is unavailable." },
    onStopBot: suspend () -> String = { "STOP is unavailable." },
    onContinueBot: suspend () -> String = { "CONTINUE is unavailable." },
    onLogout: () -> Unit = {},
    onSwitchAccount: () -> Unit = {},
    onTestNotification: () -> String = { "Notifications are unavailable." },
    onShowTradeHelp: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var tab by remember(initialTab) { mutableStateOf(initialTab) }
    var showTicket by remember(initialShowTicket) { mutableStateOf(initialShowTicket) }
    // History is per account: mode+login+server, so switching DEMO<->REAL
    // (or broker) never leaks the previous account's rows into HISTORY.
    var historyRows by remember(ui.account.mode, ui.account.login, ui.account.server) {
        mutableStateOf(ui.history)
    }
    var historyLoading by remember { mutableStateOf(false) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var closingTicket by remember { mutableStateOf<String?>(null) }
    var stopTicket by remember { mutableStateOf("") }
    var stopDraft by remember { mutableStateOf("") }
    var showStopDialog by remember { mutableStateOf(false) }
    var stopBusy by remember { mutableStateOf(false) }
    var selectedHistory by remember { mutableStateOf<BotHistoryUi?>(null) }
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmSwitch by remember { mutableStateOf(false) }
    var testNotificationMessage by remember { mutableStateOf<String?>(null) }
    var localBotState by remember { mutableStateOf(botState.uppercase()) }
    LaunchedEffect(botState) { localBotState = botState.uppercase() }
    // Immediate tap feedback: status/buttons react on tap, not on ack (START lag).
    var pendingAction by remember { mutableStateOf<String?>(null) }
    var showLiveConfirm by remember { mutableStateOf(false) }
    var liveConfirmText by remember { mutableStateOf("") }
    fun runPending(action: String, block: suspend () -> String) {
        if (pendingAction != null) return
        pendingAction = action
        scope.launch {
            try {
                actionMessage = runCatching { block() }
                    .getOrElse { it.message ?: "Action failed. Try again." }
            } finally {
                pendingAction = null
            }
        }
    }

    LaunchedEffect(ui.account.login, ui.account.connected) {
        if (!ui.account.connected) return@LaunchedEffect
        while (true) {
            onPoll()
            delay(1_000L)
        }
    }
    LaunchedEffect(tab) {
        if (tab != BotTab.HISTORY) return@LaunchedEffect
        historyLoading = true
        try {
            historyRows = onRefreshHistory()
        } finally {
            historyLoading = false
        }
    }
    LaunchedEffect(ui.history) {
        if (ui.history.isNotEmpty()) {
            val known = historyRows.map { it.ticket }.toSet()
            val merged = (ui.history.filter { it.ticket !in known } + historyRows)
            if (merged.size != historyRows.size) historyRows = merged
        }
    }

    Column(
        Modifier.fillMaxSize().background(DarkBackground).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        previewBanner?.takeIf { it.isNotBlank() }?.let {
            Text(it, color = WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
        if (!ui.account.connected && ui.account.identityConnected) {
            Text(
                "Signed in · Scan only is available. Execution needs a funded, proven account.",
                color = WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("bot_scan_only_available"),
            )
        } else if (!ui.account.connected) {
            Text(
                "Not connected" +
                    ui.account.connectionReason.takeIf { it.isNotBlank() }
                        ?.let { ": $it" }.orEmpty() +
                    ". Your account, positions and settings are safe.",
                color = WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.testTag("bot_reconnecting"),
            )
        }
        val isLiveAccount = ui.account.mode.equals("LIVE", ignoreCase = true)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        isLiveAccount -> "BOT · LIVE TRADING"
                        ui.account.mode.equals("DEMO", ignoreCase = true) -> "BOT · DEMO TRADING"
                        else -> "BOT · MT5"
                    },
                    color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 15.sp,
                )
                Text(
                    "${ui.account.broker.ifBlank { "MT5" }} • ${ui.account.mode.ifBlank { "—" }} • " +
                        "${ui.account.login.takeIf { it.isNotBlank() }?.let { "***" + it.takeLast(3) } ?: "—"} • " +
                        ui.account.server.ifBlank { "Not connected" },
                    color = if (ui.account.connected) ProfitGreen else LossRed,
                    fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "Equity ${money(ui.account.equity, ui.account.currency)} • Balance ${money(ui.account.balance, ui.account.currency)}",
                    color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (!ui.account.connected) "● OFFLINE"
                else if (isLiveAccount) "● LIVE · MT5 VERIFIED"
                else "● DEMO · MT5 VERIFIED",
                color = if (ui.account.connected) ProfitGreen else LossRed,
                fontSize = 10.sp, fontWeight = FontWeight.Black,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        val botRunning = localBotState in setOf("RUNNING", "PAUSED")
        Text(
            "BOT STATUS: " + when (pendingAction) {
                "START" -> "Starting… sending START to the terminal"
                "SCAN" -> "Starting scan-only… no trades will be placed"
                "STOP" -> "Stopping…"
                "CONTINUE" -> "Continuing…"
                else -> when (localBotState) {
                "RUNNING" -> if (ui.account.scanOnly)
                    "Running · Scan only — no trades will be placed"
                else if (ui.positions.isEmpty())
                    "Running · Scanning the market for the best pair"
                else "Running · Position open"
                "PAUSED" -> "Paused"
                else -> "Stopped"
                }
            },
            color = if (localBotState == "RUNNING") ProfitGreen
                else if (localBotState == "PAUSED") WarningAmber else TextSecondary,
            fontSize = 13.sp, fontWeight = FontWeight.Black,
            modifier = Modifier.testTag("bot_status"),
        )
        TextButton(
            onClick = onShowTradeHelp,
            modifier = Modifier.testTag("bot_help"),
        ) { Text("HELP · HOW TO TRADE", fontSize = 11.sp, fontWeight = FontWeight.Black) }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    if (botStartNeedsLiveConfirm(selectedMode, ui.account.mode, ui.account.liveAuthorized)) {
                        liveConfirmText = ""
                        showLiveConfirm = true
                    } else {
                        runPending("START") { onStartBot() }
                    }
                },
                enabled = botStartEnabled(
                    connected = ui.account.connected, busy = busy,
                    pending = pendingAction != null, state = localBotState,
                ),
                modifier = Modifier.weight(1f).height(52.dp).testTag("bot_start"),
                colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    if (pendingAction == "START") "STARTING…" else "START BOT",
                    fontSize = 15.sp, fontWeight = FontWeight.Black,
                )
            }
            Button(
                onClick = { runPending("STOP") { onStopBot() } },
                enabled = !busy && pendingAction == null && botRunning,
                modifier = Modifier.weight(1f).height(52.dp).testTag("bot_stop"),
                colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    if (pendingAction == "STOP") "STOPPING…" else "STOP BOT",
                    fontSize = 15.sp, fontWeight = FontWeight.Black,
                )
            }
            if (localBotState == "PAUSED") {
                OutlinedButton(
                    onClick = { runPending("CONTINUE") { onContinueBot() } },
                    enabled = ui.account.connected && !busy && pendingAction == null,
                    modifier = Modifier.weight(1f).height(52.dp).testTag("bot_continue"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
                    shape = RoundedCornerShape(8.dp),
                ) { Text("CONTINUE", fontSize = 11.sp, fontWeight = FontWeight.Black) }
            }
            // Scan-only shares the START/STOP row: a separate full-width
            // button + caption squeezed the fixed-height dashboard and
            // pushed tab content/nav off small screens.
            // Scan-only never places an order, no live confirmation.
            OutlinedButton(
                onClick = { runPending("SCAN") { onStartScanOnly() } },
                enabled = botStartEnabled(
                    connected = ui.account.connected || ui.account.identityConnected,
                    busy = busy,
                    pending = pendingAction != null, state = localBotState,
                ),
                modifier = Modifier.weight(1f).height(52.dp).testTag("bot_start_scan_only"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    if (pendingAction == "SCAN") "SCANNING…" else "SCAN ONLY",
                    fontSize = 11.sp, fontWeight = FontWeight.Black,
                )
            }
        }
        if (ui.scanner.status.isNotBlank() || ui.scanner.top.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = 168.dp).testTag("bot_scanner"),
            ) {
                Column(
                    Modifier.padding(10.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        "MARKET BRAIN · " + ui.scanner.brainState.ifBlank { ui.scanner.status.ifBlank { "Scanning" } },
                        color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black,
                    )
                    if (ui.scanner.focusSymbol.isNotBlank()) Text(
                        "Focus: ${ui.scanner.focusSymbol} · Tier ${ui.scanner.focusTier} · " +
                            botScoreText(ui.scanner.focusScore),
                        color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    )
                    if (ui.scanner.homma.isNotBlank() || ui.scanner.news.isNotBlank()) Text(
                        listOf(
                            ui.scanner.homma.takeIf { it.isNotBlank() }?.let { "Homma: $it" },
                            ui.scanner.momentum.takeIf { it.isNotBlank() }?.let { "Momentum: $it" },
                            ui.scanner.news.takeIf { it.isNotBlank() }?.let { "News: $it" },
                            ui.scanner.cancelReason.takeIf { it.isNotBlank() }?.let { "Cancel/wait: $it" },
                            if (ui.scanner.nextCheckSec > 0) "Next M5 close: ${ui.scanner.nextCheckSec}s" else null,
                        ).filterNotNull().joinToString(" · "),
                        color = TextMuted, fontSize = 10.sp,
                    )
                    if (ui.scanner.insight.isNotBlank()) Text(ui.scanner.insight, color = TextSecondary, fontSize = 11.sp)
                    else if (ui.scanner.reason.isNotBlank()) Text(ui.scanner.reason, color = TextSecondary, fontSize = 11.sp)
                    if (ui.scanner.journalBest.isNotBlank() && ui.scanner.journalBest != "UNAVAILABLE") Text(
                        "Journal best: ${ui.scanner.journalBest}" +
                            (ui.scanner.journalWinRate?.let { " · win " + String.format(Locale.US, "%.0f%%", it) } ?: "") +
                            (ui.scanner.journalExpectancyR?.let { " · " + String.format(Locale.US, "%+.2fR", it) } ?: ""),
                        color = TextMuted, fontSize = 10.sp,
                    )
                    ui.scanner.top.take(5).forEach { rank ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(rank.symbol, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text(
                                (if (rank.bias == "BUY") "▲ " else if (rank.bias == "SELL") "▼ " else "") +
                                    botScoreText(rank.score),
                                color = if (rank.score.isFinite() && rank.score >= 80) ProfitGreen else TextSecondary,
                                fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Text(
                        "Today: ${ui.scanner.tradesToday}/3 trades · Daily P/L " +
                            money(ui.scanner.dailyPnl, ui.account.currency) +
                            if (ui.scanner.pauseReason.isNotBlank()) " · ${ui.scanner.pauseReason}" else "",
                        color = TextMuted, fontSize = 10.sp,
                    )
                }
            }
        }
        HorizontalDivider(color = CardBorder)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                BotTab.QUOTES -> QuotesTab(ui)
                BotTab.CHART -> ChartTab(ui)
                BotTab.TRADE -> TradeTab(
                    ui = ui,
                    closingTicket = closingTicket,
                    onNewOrder = { showTicket = true },
                    onClose = { ticket ->
                        if (closingTicket == null) {
                            scope.launch {
                                closingTicket = ticket
                                try {
                                    actionMessage = onClosePosition(ticket)
                                } catch (e: Exception) {
                                    actionMessage = e.message ?: "Close failed. Try again."
                                } finally {
                                    closingTicket = null
                                }
                                onPoll()
                            }
                        }
                    },
                    onEditStop = { position ->
                        stopTicket = position.ticket
                        stopDraft = if (position.stopLoss > 0.0) String.format(Locale.US, "%.5f", position.stopLoss) else ""
                        showStopDialog = true
                    },
                )
                BotTab.HISTORY -> HistoryTab(
                    rows = historyRows,
                    loading = historyLoading,
                    onSelect = { selectedHistory = it },
                )
                BotTab.ACCOUNT -> AccountTab(
                    account = ui.account,
                    onLogout = { confirmLogout = true },
                    onSwitchAccount = { confirmSwitch = true },
                    onTestNotification = {
                        testNotificationMessage = onTestNotification()
                    },
                    testNotificationMessage = testNotificationMessage,
                )
            }
        }
        message?.takeIf { it.isNotBlank() }?.let {
            Text(
                it, color = TextSecondary, fontSize = 10.sp, lineHeight = 14.sp,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        actionMessage?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                color = if (it.startsWith("Close failed") || it.contains("failed", true) || it.contains("rejected", true)) LossRed else ProfitGreen,
                fontSize = 11.sp, lineHeight = 15.sp,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        if (busy) Text("Working…", color = WarningAmber, fontSize = 10.sp)
        NavigationBar(containerColor = DarkSurfaceVariant, tonalElevation = 0.dp) {
            BotTab.entries.forEach { item ->
                NavigationBarItem(
                    selected = tab == item,
                    onClick = { tab = item },
                    icon = {
                        Icon(
                            imageVector = when (item) {
                                BotTab.QUOTES -> Icons.Filled.List
                                BotTab.CHART -> Icons.Filled.Info
                                BotTab.TRADE -> Icons.Filled.ShoppingCart
                                BotTab.HISTORY -> Icons.Filled.DateRange
                                BotTab.ACCOUNT -> Icons.Filled.Person
                            },
                            contentDescription = item.label,
                        )
                    },
                    label = { Text(item.label, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                    modifier = Modifier.testTag("bot_tab_${item.name.lowercase()}"),
                )
            }
        }
    }

    if (showLiveConfirm) {
        AlertDialog(
            onDismissRequest = { if (pendingAction == null) showLiveConfirm = false },
            title = { Text("Confirm real trading?", fontWeight = FontWeight.Black, color = LossRed) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "This is a LIVE account — real money. The Bot will trade " +
                            "only after you type the exact phrase below.",
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = liveConfirmText,
                        onValueChange = { liveConfirmText = it },
                        label = { Text("Type $BOT_LIVE_CONFIRM_PHRASE") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("bot_live_confirm_field"),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pendingAction == null && liveConfirmText == BOT_LIVE_CONFIRM_PHRASE,
                    onClick = {
                        showLiveConfirm = false
                        val typed = liveConfirmText
                        runPending("START") {
                            onAuthorizeLive(typed)
                            onStartBot()
                        }
                    },
                    modifier = Modifier.testTag("bot_live_confirm_start"),
                ) { Text("CONFIRM + START BOT", color = LossRed, fontWeight = FontWeight.Black) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showLiveConfirm = false },
                    enabled = pendingAction == null,
                ) { Text("CANCEL") }
            },
        )
    }

    if (showTicket) {
        NewOrderTicket(
            ui = ui,
            placingEnabled = !busy && ui.primarySymbol.isNotBlank() && ui.quote != null,
            onDismiss = { showTicket = false },
            onSubmit = { side, volume, sl, tp ->
                val result = onPlaceOrder(side, volume, sl, tp)
                actionMessage = result
                onPoll()
                result
            },
        )
    }

    selectedHistory?.let { row ->
        AlertDialog(
            onDismissRequest = { selectedHistory = null },
            title = { Text("Trade ${row.ticket}", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DetailLine("Symbol", row.symbol)
                    DetailLine("Side", row.side)
                    DetailLine("Volume", String.format(Locale.US, "%.2f", row.volume))
                    DetailLine("Open", price(row.openPrice))
                    DetailLine("Close", price(row.closePrice))
                    DetailLine("Profit / Loss", money(row.profit, ui.account.currency))
                    DetailLine("Opened", row.openedAt.ifBlank { "—" })
                    DetailLine("Closed", row.closedAt.ifBlank { "—" })
                    DetailLine("Comment", row.comment)
                    row.commission?.let { DetailLine("Commission", money(it, ui.account.currency)) }
                    row.swap?.let { DetailLine("Swap", money(it, ui.account.currency)) }
                }
            },
            confirmButton = { TextButton(onClick = { selectedHistory = null }) { Text("CLOSE") } },
        )
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Log out of MT5?", fontWeight = FontWeight.Black) },
            text = { Text("The terminal will shut down. Open broker positions remain at your broker.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    onLogout()
                }) { Text("LOG OUT", color = LossRed) }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("CANCEL") } },
        )
    }
    if (confirmSwitch) {
        AlertDialog(
            onDismissRequest = { confirmSwitch = false },
            title = { Text("Switch account?", fontWeight = FontWeight.Black) },
            text = { Text("This logs out the current MT5 terminal and returns to the login screen.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSwitch = false
                    onSwitchAccount()
                }) { Text("SWITCH", color = ElectricCyan) }
            },
            dismissButton = { TextButton(onClick = { confirmSwitch = false }) { Text("CANCEL") } },
        )
    }
    if (showStopDialog) {
        val selected = ui.positions.firstOrNull { it.ticket == stopTicket }
        AlertDialog(
            onDismissRequest = { if (!stopBusy) showStopDialog = false },
            title = { Text("Tighten stop-loss?", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${selected?.side ?: ""} ${selected?.symbol ?: ""} · ticket $stopTicket\n" +
                            "Current SL ${selected?.stopLoss?.takeIf { it > 0.0 }?.let(::price) ?: "—"}\n" +
                            "A stop can only move closer to market. TP is unchanged.",
                        fontSize = 11.sp,
                    )
                    OutlinedTextField(
                        value = stopDraft,
                        onValueChange = { stopDraft = it },
                        label = { Text("New tighter stop-loss") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().testTag("bot_new_stop_field"),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !stopBusy && stopDraft.toDoubleOrNull()?.let { it.isFinite() && it > 0.0 } == true,
                    onClick = {
                        val newStop = stopDraft.toDoubleOrNull() ?: return@TextButton
                        stopBusy = true
                        scope.launch {
                            actionMessage = runCatching { onTightenStop(stopTicket, newStop) }
                                .getOrElse { "Stop-loss change failed: ${it.message ?: "unknown error"}" }
                            stopBusy = false
                            showStopDialog = false
                        }
                    },
                ) { Text(if (stopBusy) "SENDING…" else "TIGHTEN SL", color = WarningAmber) }
            },
            dismissButton = { TextButton(onClick = { showStopDialog = false }, enabled = !stopBusy) { Text("CANCEL") } },
        )
    }
}

@Composable
private fun QuotesTab(ui: BotTradingUi) {
    val rows = ui.quotes.ifEmpty { listOfNotNull(ui.quote) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AccountMetricsCard(ui.account, title = "ACCOUNT")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("LIVE QUOTES (${rows.size})", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text("Bid / Ask from MT5", color = TextMuted, fontSize = 9.sp)
        }
        if (rows.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
                Text(
                    "Waiting for live MT5 quotes…",
                    color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                )
            }
        } else {
            rows.forEach { quote ->
                Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(10.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(quote.symbol, color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 14.sp)
                            Text(
                                "Spread ${String.format(Locale.US, "%.${quote.digits.coerceIn(0, 8)}f", abs(quote.ask - quote.bid))}",
                                color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(price(quote.bid), color = LossRed, fontWeight = FontWeight.Black, fontSize = 15.sp, fontFamily = FontFamily.Monospace)
                            Text(price(quote.ask), color = ProfitGreen, fontWeight = FontWeight.Black, fontSize = 15.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartTab(ui: BotTradingUi) {
    val position = ui.positions.firstOrNull { it.symbol.equals(ui.primarySymbol, true) }
        ?: ui.positions.firstOrNull()
    val quote = ui.quote
    val levels = position?.let(::positionLevels)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    position?.symbol ?: ui.primarySymbol.ifBlank { "MT5 SYMBOL" },
                    color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 16.sp,
                )
                Text(
                    quote?.let { price(it.bid) } ?: position?.currentPrice?.let(::price) ?: "—",
                    color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 34.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    quote?.let {
                        "Bid ${price(it.bid)} · Ask ${price(it.ask)} · Spread ${String.format(Locale.US, "%.${it.digits.coerceIn(0, 8)}f", abs(it.ask - it.bid))}"
                    } ?: "Waiting for a live MT5 quote.",
                    color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                )
            }
        }
        if (position != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Metric("CURRENT", position.currentPrice?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("ENTRY", price(position.openPrice), modifier = Modifier.weight(1f))
                Metric("SL", if (position.stopLoss > 0.0) price(position.stopLoss) else "—", modifier = Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Metric("TP1 · 1R", levels?.tp1?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("TP2 · BROKER", levels?.tp2?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("RISK:REWARD", levels?.rewardRisk?.let { "1:${String.format(Locale.US, "%.2f", it)}" } ?: "—", modifier = Modifier.weight(1f))
            }
            Text(
                "${position.side} ${String.format(Locale.US, "%.2f", position.volume)} lots · floating ${money(position.profit, ui.account.currency)}",
                color = if (position.profit >= 0.0) ProfitGreen else LossRed,
                fontSize = 11.sp, fontWeight = FontWeight.Bold,
            )
        } else {
            Text("No open position for this symbol. Live price is still shown.", color = TextSecondary, fontSize = 11.sp)
        }
        BotCandleChart(ui, position)
        Text("Prices are broker MT5 ticks. No simulated chart data is used.", color = TextMuted, fontSize = 9.sp)
    }
}

@Composable
private fun BotCandleChart(ui: BotTradingUi, position: BotPositionUi?) {
    val symbol = listOf(ui.primarySymbol, ui.chartSymbol, position?.symbol.orEmpty())
        .firstOrNull { candidate ->
            candidate.isNotBlank() &&
                selectBotChartCandles(ui.candles, candidate, ui.chartTimeframe).isNotEmpty()
        } ?: ui.primarySymbol.ifBlank { ui.chartSymbol }
    val candles = selectBotChartCandles(ui.candles, symbol, ui.chartTimeframe)
    Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$symbol · ${candles.firstOrNull()?.timeframe ?: ui.chartTimeframe}",
                    color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (candles.isEmpty()) "MT5 candles" else "${candles.size} closed MT5 candles",
                    color = TextMuted, fontSize = 9.sp,
                )
            }
            if (candles.isEmpty()) {
                Text(
                    "Waiting for closed MT5 candles for this symbol…",
                    color = TextSecondary, fontSize = 12.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp)
                        .testTag("bot_chart_waiting"),
                )
            } else {
                val levelPrices = if (position != null && position.symbol.equals(symbol, true)) {
                    listOf(position.openPrice, position.stopLoss, position.takeProfit)
                        .filter { it > 0.0 }
                } else emptyList()
                val hi = maxOf(candles.maxOf { it.high }, levelPrices.maxOrNull() ?: Double.MIN_VALUE)
                val lo = minOf(candles.minOf { it.low }, levelPrices.minOrNull() ?: Double.MAX_VALUE)
                val pad = ((hi - lo) * 0.06).takeIf { it > 0.0 } ?: (hi * 0.001)
                val top = hi + pad
                val bottom = lo - pad
                Row(Modifier.fillMaxWidth()) {
                    Text(price(hi), color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f))
                    Text(price(lo), color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                }
                Canvas(
                    Modifier.fillMaxWidth().height(220.dp).testTag("bot_chart_canvas")
                ) {
                    fun y(value: Double): Float =
                        (size.height * (1.0 - (value - bottom) / (top - bottom))).toFloat()
                    val slot = size.width / candles.size
                    val bodyWidth = (slot * 0.62f).coerceAtLeast(1.5f)
                    candles.forEachIndexed { index, candle ->
                        val cx = slot * index + slot / 2f
                        val up = candle.close >= candle.open
                        val color = if (up) ProfitGreen else LossRed
                        drawLine(color, Offset(cx, y(candle.high)), Offset(cx, y(candle.low)), strokeWidth = 1.4f)
                        val bodyTop = y(maxOf(candle.open, candle.close))
                        val bodyBottom = y(minOf(candle.open, candle.close))
                        drawRect(
                            color,
                            topLeft = Offset(cx - bodyWidth / 2f, bodyTop),
                            size = Size(bodyWidth, maxOf(bodyBottom - bodyTop, 1.5f)),
                        )
                    }
                    ui.quote?.takeIf { it.symbol.equals(symbol, true) }?.let { quote ->
                        drawLine(
                            ElectricCyan, Offset(0f, y(quote.bid)), Offset(size.width, y(quote.bid)),
                            strokeWidth = 1.2f,
                        )
                    }
                    if (position != null && position.symbol.equals(symbol, true)) {
                        listOf(
                            position.openPrice to WarningAmber,
                            position.stopLoss to LossRed,
                            position.takeProfit to ProfitGreen,
                        ).filter { it.first > 0.0 }.forEach { (level, color) ->
                            drawLine(color, Offset(0f, y(level)), Offset(size.width, y(level)), strokeWidth = 1.1f)
                        }
                    }
                }
                Text(
                    "Last close ${price(candles.last().close)}" +
                        if (position != null && position.symbol.equals(symbol, true))
                            " · amber entry · red SL · green TP · cyan live bid" else " · cyan live bid",
                    color = TextMuted, fontSize = 9.sp,
                )
            }
        }
    }
}

@Composable
private fun TradeTab(
    ui: BotTradingUi,
    closingTicket: String?,
    onNewOrder: () -> Unit,
    onClose: (String) -> Unit,
    onEditStop: (BotPositionUi) -> Unit,
) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AccountMetricsCard(ui.account, title = "LIVE TRADING BALANCE")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("OPEN POSITIONS (${ui.positions.size})", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text("Prices tick every second", color = TextMuted, fontSize = 9.sp)
        }
        if (ui.positions.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
                Text(
                    "No open positions",
                    color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 22.dp).testTag("bot_no_positions"),
                )
            }
        } else {
            ui.positions.forEach { position -> PositionCard(position, closingTicket, onClose, onEditStop) }
        }
        Button(
            onClick = onNewOrder,
            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("bot_new_order"),
            colors = ButtonDefaults.buttonColors(containerColor = MT5Blue, contentColor = Color.White),
            shape = RoundedCornerShape(10.dp),
        ) {
            Text("NEW ORDER", fontWeight = FontWeight.Black, fontSize = 14.sp)
        }
        Text(
            "Balance and P/L come from the connected MT5 terminal. No simulated trades are shown.",
            color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp,
        )
    }
}

@Composable
private fun PositionCard(
    position: BotPositionUi,
    closingTicket: String?,
    onClose: (String) -> Unit,
    onEditStop: (BotPositionUi) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${position.symbol} · ${position.side}",
                        color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 13.sp,
                    )
                    Text(
                        "${String.format(Locale.US, "%.2f", position.volume)} lots · ${if (position.managedByBot) "BOT" else "MANUAL"}",
                        color = TextSecondary, fontSize = 9.sp,
                    )
                }
                Text(
                    money(position.profit, ""),
                    color = if (position.profit >= 0.0) ProfitGreen else LossRed,
                    fontWeight = FontWeight.Black, fontSize = 14.sp,
                )
            }
            val levels = positionLevels(position)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Metric("ENTRY", price(position.openPrice), modifier = Modifier.weight(1f))
                Metric("CURRENT", position.currentPrice?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("SL", if (position.stopLoss > 0.0) price(position.stopLoss) else "—", modifier = Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Metric("TP1 · 1R", levels.tp1?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("TP2 · BROKER", levels.tp2?.let(::price) ?: "—", modifier = Modifier.weight(1f))
                Metric("RISK:REWARD", levels.rewardRisk?.let { "1:${String.format(Locale.US, "%.2f", it)}" } ?: "—", modifier = Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { onEditStop(position) },
                    enabled = closingTicket == null && position.ticket.isNotBlank(),
                    modifier = Modifier.weight(1f).height(38.dp).testTag("bot_stop_${position.ticket}"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = WarningAmber),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("TIGHTEN SL", fontWeight = FontWeight.Black, fontSize = 10.sp)
                }
                OutlinedButton(
                    onClick = { onClose(position.ticket) },
                    enabled = closingTicket == null && position.ticket.isNotBlank(),
                    modifier = Modifier.weight(1f).height(38.dp).testTag("bot_close_${position.ticket}"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = LossRed),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        if (closingTicket == position.ticket) "CLOSING…" else "CLOSE #${position.ticket}",
                        fontWeight = FontWeight.Black, fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

private data class PositionLevels(val tp1: Double?, val tp2: Double?, val rewardRisk: Double?)

private fun positionLevels(position: BotPositionUi): PositionLevels {
    val entry = position.openPrice
    val stop = position.stopLoss
    val takeProfit = position.takeProfit.takeIf { it > 0.0 }
    val risk = if (entry > 0.0 && stop > 0.0) abs(entry - stop) else 0.0
    val isBuy = position.side.contains("BUY", ignoreCase = true)
    val tp1 = if (risk > 0.0) (if (isBuy) entry + risk else entry - risk) else null
    val rewardRisk = if (risk > 0.0 && takeProfit != null) abs(takeProfit - entry) / risk else null
    return PositionLevels(tp1, takeProfit, rewardRisk)
}

@Composable
private fun AccountMetricsCard(account: BotAccountUi, title: String) {
    Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(title, color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 11.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Metric("BALANCE", money(account.balance, account.currency), "bot_balance", Modifier.weight(1f))
                Metric("EQUITY", money(account.equity, account.currency), "bot_equity", Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Metric("MARGIN", money(account.margin, account.currency), "bot_margin", Modifier.weight(1f))
                Metric("FREE MARGIN", money(account.freeMargin, account.currency), "bot_free_margin", Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Metric(
                    "MARGIN LEVEL",
                    account.marginLevel?.let { String.format(Locale.US, "%.2f%%", it) } ?: "—",
                    "bot_margin_level",
                    Modifier.weight(1f),
                )
                Metric("LEVERAGE", account.leverage?.let { "1:$it" } ?: "—", modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun HistoryTab(rows: List<BotHistoryUi>, loading: Boolean, onSelect: (BotHistoryUi) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("CLOSED TRADES (${rows.size})", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (loading) Text("LOADING…", color = WarningAmber, fontSize = 9.sp)
        }
        if (rows.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
                Text(
                    "No history yet",
                    color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("bot_no_history"),
                )
            }
        } else {
            rows.forEach { row ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = DarkSurface),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onSelect(row) }.testTag("bot_history_${row.ticket}"),
                ) {
                    Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${row.symbol} · ${row.side} · ${String.format(Locale.US, "%.2f", row.volume)}",
                                color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                money(row.profit, ""),
                                color = if (row.profit >= 0.0) ProfitGreen else LossRed,
                                fontWeight = FontWeight.Black, fontSize = 12.sp,
                            )
                        }
                        Text(
                            "Open ${price(row.openPrice)} · Close ${price(row.closePrice)} · ${row.closedAt}",
                            color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "Ticket ${row.ticket} · Comment ${row.comment}",
                            color = TextMuted, fontSize = 8.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountTab(
    account: BotAccountUi,
    onLogout: () -> Unit,
    onSwitchAccount: () -> Unit,
    onTestNotification: () -> Unit,
    testNotificationMessage: String?,
) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("ACCOUNT", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 11.sp)
                DetailLine("Login", account.login.ifBlank { "—" })
                DetailLine("Server", account.server.ifBlank { "—" })
                DetailLine("Account mode", account.mode.ifBlank { "—" })
                DetailLine("Broker", account.broker.ifBlank { "—" })
                DetailLine("Currency", account.currency.ifBlank { "—" })
                DetailLine("Leverage", account.leverage?.let { "1:$it" } ?: "—")
                DetailLine("Auto lot", account.calculatedLot?.let { String.format(Locale.US, "%.2f", it) } ?: "Sized at setup")
                DetailLine("Risk budget", account.riskBudget?.let { money(it, account.currency) + (account.riskPercent?.let { r -> String.format(Locale.US, " (%.2f%%)", r) } ?: "") } ?: "—")
                DetailLine("Lot cap / min / max / step", listOf(account.volumeCap, account.volumeMin, account.volumeMax, account.volumeStep).joinToString(" / ") { it?.let { v -> String.format(Locale.US, "%.2f", v) } ?: "—" })
                DetailLine("Contract / tick value", "${account.contractSize?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} / ${account.tickValue?.let { money(it, account.currency) } ?: "—"}")
                DetailLine("Required margin", account.requiredMargin?.let { money(it, account.currency) } ?: "—")
                if (account.sizingReason.isNotBlank()) DetailLine("Sizing", account.sizingReason)
            }
        }
        AccountMetricsCard(account, title = "LIVE ACCOUNT METRICS")
        OutlinedButton(
            onClick = onTestNotification,
            modifier = Modifier.fillMaxWidth().height(46.dp).testTag("bot_test_notification"),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
            shape = RoundedCornerShape(9.dp),
        ) { Text("SEND TEST NOTIFICATION", fontWeight = FontWeight.Black) }
        testNotificationMessage?.takeIf { it.isNotBlank() }?.let {
            Text(it, color = TextSecondary, fontSize = 10.sp, lineHeight = 14.sp)
        }
        Button(
            onClick = onSwitchAccount,
            modifier = Modifier.fillMaxWidth().height(46.dp).testTag("bot_switch_account"),
            colors = ButtonDefaults.buttonColors(containerColor = MT5Blue, contentColor = Color.White),
            shape = RoundedCornerShape(9.dp),
        ) { Text("SWITCH ACCOUNT", fontWeight = FontWeight.Black) }
        OutlinedButton(
            onClick = onLogout,
            modifier = Modifier.fillMaxWidth().height(46.dp).testTag("bot_logout"),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = LossRed),
            shape = RoundedCornerShape(9.dp),
        ) { Text("LOGOUT", fontWeight = FontWeight.Black) }
        Text(
            "Logout shuts down the MT5 terminal. Open positions stay at the broker.",
            color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp,
        )
    }
}

@Composable
private fun NewOrderTicket(
    ui: BotTradingUi,
    placingEnabled: Boolean,
    onDismiss: () -> Unit,
    onSubmit: suspend (side: String, volume: Double, stopLoss: Double, takeProfit: Double) -> String,
) {
    val scope = rememberCoroutineScope()
    val quote = ui.quote
    var volume by remember { mutableDoubleStateOf(0.01) }
    var slText by remember { mutableStateOf(defaultStop(quote, "BUY")) }
    var tpText by remember { mutableStateOf(defaultTarget(quote, "BUY")) }
    var error by remember { mutableStateOf<String?>(null) }
    var placing by remember { mutableStateOf(false) }
    var edited by remember { mutableStateOf(false) }

    fun resetFor(side: String) {
        slText = defaultStop(quote, side)
        tpText = defaultTarget(quote, side)
        edited = false
        error = null
    }

    Dialog(onDismissRequest = { if (!placing) onDismiss() }) {
        Surface(color = DarkSurface, shape = RoundedCornerShape(16.dp), tonalElevation = 8.dp) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp).heightIn(max = 640.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Text("NEW ORDER", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 16.sp)
                Text("Symbol", color = TextSecondary, fontSize = 9.sp)
                Surface(color = DarkSurfaceVariant, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        ui.primarySymbol.ifBlank { "No EA symbol" },
                        color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth().padding(10.dp).testTag("bot_ticket_symbol"),
                    )
                }
                if (ui.secondarySymbols.isNotEmpty()) {
                    Text(
                        "Manual orders use the primary symbol. Other configured symbols stay on the scan.",
                        color = TextMuted, fontSize = 8.5.sp, lineHeight = 12.sp,
                    )
                }
                quote?.let {
                    Text(
                        "Bid ${price(it.bid)} · Ask ${price(it.ask)}",
                        color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    )
                } ?: Text("No fresh MT5 quote. Wait for LIVE.", color = LossRed, fontSize = 10.sp)
                Text("Volume (lots)", color = TextSecondary, fontSize = 9.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { volume = (volume - 0.01).coerceAtLeast(0.01) }, enabled = !placing) { Text("−") }
                    Text(
                        String.format(Locale.US, "%.2f", volume),
                        color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 15.sp,
                        fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("bot_ticket_volume"),
                    )
                    OutlinedButton(onClick = { volume = (volume + 0.01).coerceAtMost(100.0) }, enabled = !placing) { Text("+") }
                }
                OutlinedTextField(
                    value = slText, onValueChange = { slText = it; edited = true; error = null },
                    label = { Text("Stop Loss") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().testTag("bot_ticket_sl"),
                )
                OutlinedTextField(
                    value = tpText, onValueChange = { tpText = it; edited = true; error = null },
                    label = { Text("Take Profit") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().testTag("bot_ticket_tp"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { resetFor("BUY") }, enabled = !placing) { Text("RESET SL/TP") }
                    TextButton(onClick = onDismiss, enabled = !placing) { Text("CANCEL") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val sl = (if (edited) slText else defaultStop(quote, "BUY")).toDoubleOrNull()
                            val tp = (if (edited) tpText else defaultTarget(quote, "BUY")).toDoubleOrNull()
                            val invalid = validateOrder("BUY", quote, sl, tp)
                            if (invalid != null) error = invalid else {
                                placing = true
                                scope.launch {
                                    val result = onSubmit("BUY", volume, sl!!, tp!!)
                                    placing = false
                                    if (result.startsWith("Order placed") || result.startsWith("Order sent")) onDismiss() else error = result
                                }
                            }
                        },
                        enabled = placingEnabled && !placing,
                        modifier = Modifier.weight(1f).height(48.dp).testTag("bot_ticket_buy"),
                        colors = ButtonDefaults.buttonColors(containerColor = MT5Blue, contentColor = Color.White),
                        shape = RoundedCornerShape(9.dp),
                    ) { Text("BUY BY MARKET", fontWeight = FontWeight.Black, fontSize = 11.sp) }
                    Button(
                        onClick = {
                            val sl = (if (edited) slText else defaultStop(quote, "SELL")).toDoubleOrNull()
                            val tp = (if (edited) tpText else defaultTarget(quote, "SELL")).toDoubleOrNull()
                            val invalid = validateOrder("SELL", quote, sl, tp)
                            if (invalid != null) error = invalid else {
                                placing = true
                                scope.launch {
                                    val result = onSubmit("SELL", volume, sl!!, tp!!)
                                    placing = false
                                    if (result.startsWith("Order placed") || result.startsWith("Order sent")) onDismiss() else error = result
                                }
                            }
                        },
                        enabled = placingEnabled && !placing,
                        modifier = Modifier.weight(1f).height(48.dp).testTag("bot_ticket_sell"),
                        colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White),
                        shape = RoundedCornerShape(9.dp),
                    ) { Text("SELL BY MARKET", fontWeight = FontWeight.Black, fontSize = 11.sp) }
                }
                error?.let { Text(it, color = LossRed, fontSize = 10.sp, lineHeight = 14.sp) }
                Text(
                    "SL and TP must be on the correct side of the live quote. The EA still applies its risk, cost and news checks.",
                    color = TextMuted, fontSize = 8.5.sp, lineHeight = 12.sp,
                )
            }
        }
    }
}

private fun validateOrder(side: String, quote: BotQuoteUi?, sl: Double?, tp: Double?): String? {
    if (quote == null) return "No fresh MT5 quote."
    if (sl == null || !sl.isFinite() || sl <= 0.0) return "Enter a valid Stop Loss."
    if (tp == null || !tp.isFinite() || tp <= 0.0) return "Enter a valid Take Profit."
    return if (side == "BUY") {
        if (!(sl < quote.ask && tp > quote.ask)) "BUY needs SL below ask and TP above ask." else null
    } else {
        if (!(sl > quote.bid && tp < quote.bid)) "SELL needs SL above bid and TP below bid." else null
    }
}

private fun defaultStop(quote: BotQuoteUi?, side: String): String {
    if (quote == null) return ""
    val price = if (side == "BUY") quote.ask else quote.bid
    val distance = max(abs(price) * 0.005, 10.0 / 10.0.pow(quote.digits))
    val stop = if (side == "BUY") price - distance else price + distance
    return formatInput(stop, quote.digits)
}

private fun defaultTarget(quote: BotQuoteUi?, side: String): String {
    if (quote == null) return ""
    val price = if (side == "BUY") quote.ask else quote.bid
    val distance = max(abs(price) * 0.0125, 25.0 / 10.0.pow(quote.digits))
    val target = if (side == "BUY") price + distance else price - distance
    return formatInput(target, quote.digits)
}

private fun formatInput(value: Double, digits: Int): String =
    String.format(Locale.US, "%.${digits.coerceIn(2, 8)}f", value)

@Composable
private fun Metric(label: String, value: String, tag: String? = null, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, color = TextSecondary, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(
            value,
            color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            modifier = if (tag == null) Modifier else Modifier.testTag(tag),
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = TextSecondary, fontSize = 10.sp)
        Text(value, color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

private fun price(value: Double): String {
    if (!value.isFinite() || value <= 0.0) return "—"
    val digits = when {
        value >= 1000.0 -> 2
        value >= 100.0 -> 2
        value >= 10.0 -> 3
        else -> 5
    }
    return String.format(Locale.US, "%.${digits}f", value)
}

private fun money(value: Double?, currency: String): String {
    if (value == null || !value.isFinite()) return "—"
    val text = String.format(Locale.US, "%,.2f", value)
    return if (currency.isBlank()) text else "$text $currency"
}

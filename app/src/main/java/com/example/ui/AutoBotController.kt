package com.example.ui

import android.content.SharedPreferences
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.trade.VerifiedBrokerQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AutoBotLogEntry(val timeMs: Long, val message: String)

data class AutoBotUiState(
    val running: Boolean = false,
    val status: String = "STOPPED",
    val connected: Boolean = false,
    val connectionLine: String = "Login to MT5 to start Auto Bot",
    val pingMs: Long? = null,
    val scanningSymbol: String = "",
    val lastScanMs: Long = 0L,
    val lastSignal: String = "—",
    val tradesToday: Int = 0,
    val winsToday: Int = 0,
    val lossesToday: Int = 0,
    val profitToday: Double? = null,
    val balance: Double? = null,
    val equity: Double? = null,
    val currency: String = "",
    val log: List<AutoBotLogEntry> = emptyList(),
    val settings: AutoBotSettings = AutoBotSettings(),
) {
    val winRateToday: Int? get() = (winsToday + lossesToday).takeIf { it > 0 }?.let { winsToday * 100 / it }
}

/** One open position the Auto Bot itself opened, persisted so restarts keep management. */
private data class BotTrade(
    val ticket: String, val symbol: String, val side: String, val entry: Double,
    val stopLoss: Double, val takeProfit: Double, val openedAtMs: Long,
    var virtualStop: Double? = null, var closeReason: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("ticket", ticket).put("symbol", symbol).put("side", side)
        .put("entry", entry).put("sl", stopLoss).put("tp", takeProfit).put("opened", openedAtMs)
        .put("vstop", virtualStop ?: JSONObject.NULL).put("reason", closeReason ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = BotTrade(
            o.optString("ticket"), o.optString("symbol"), o.optString("side"), o.optDouble("entry"),
            o.optDouble("sl"), o.optDouble("tp"), o.optLong("opened"),
            o.optDouble("vstop", Double.NaN).takeIf { it.isFinite() },
            o.optString("reason").takeIf { it.isNotBlank() && it != "null" },
        )
    }
}

/**
 * Fully automated Auto Bot loop. It only ever acts on a fresh, verified MT5 Bridge snapshot,
 * executes through the same gated Bridge order path as the Analyzer, and logs every real action
 * with the MT5 ticket. When MT5 is unavailable it pauses and places nothing.
 */
class AutoBotController(
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences?,
    private val snapshot: suspend () -> MT5RemoteBridgeClient.Snapshot?,
    private val candles: suspend (symbol: String, brokerSymbol: String, snapshot: MT5RemoteBridgeClient.Snapshot) -> List<AnalyzerBar>,
    private val placeOrder: suspend (symbol: String, side: String, volume: Double, sl: Double, tp: Double) -> String,
    private val closePosition: suspend (ticket: String) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(AutoBotUiState(settings = loadSettings()))
    val state: StateFlow<AutoBotUiState> = _state.asStateFlow()

    private var job: Job? = null
    private val trades = mutableMapOf<String, BotTrade>()
    private val seenDeals = mutableSetOf<String>()
    private val lastSkip = mutableMapOf<String, String>()
    private var dayKey = ""
    private var tradesToday = 0
    private var stoppedForTodayReason: String? = null
    private var cooldownUntilMs = 0L
    private var cooldownStreakMarker = ""
    private var wasConnected: Boolean? = null
    private var rotation = 0

    init { restore() }

    fun updateSettings(settings: AutoBotSettings) {
        val clean = settings.sanitized()
        prefs?.edit()?.putString(KEY_SETTINGS, JSONObject()
            .put("threshold", clean.confidenceThreshold).put("fixedLotOn", clean.useFixedLot)
            .put("fixedLot", clean.fixedLot).put("risk", clean.riskPercent).put("maxOpen", clean.maxOpenTrades)
            .put("maxDay", clean.maxTradesPerDay).put("loss", clean.dailyLossPercent)
            .put("profit", clean.dailyProfitPercent).put("session", clean.sessionFilter)
            .put("hedge", clean.allowHedging).put("trail", clean.trailingStop).put("close4h", clean.closeAfter4h)
            .toString())?.apply()
        _state.value = _state.value.copy(settings = clean)
    }

    fun start() {
        if (job?.isActive == true) return
        _state.value = _state.value.copy(running = true, status = "Auto Bot RUNNING - Connecting to MT5...")
        log("Auto Bot START pressed")
        wasConnected = null
        job = scope.launch {
            while (isActive) {
                val began = clock()
                try {
                    cycle()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("Cycle error: ${error.message ?: error.javaClass.simpleName} - no order placed")
                }
                delay((SCAN_INTERVAL_MS - (clock() - began)).coerceIn(500L, SCAN_INTERVAL_MS))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        _state.value = _state.value.copy(running = false, status = "STOPPED", scanningSymbol = "")
        log("Auto Bot STOPPED by user - open trades keep their MT5 SL/TP")
    }

    private suspend fun cycle() {
        val pingStart = clock()
        val snap = withTimeoutOrNull(4_000L) { snapshot() }
        val ping = clock() - pingStart
        val now = clock()
        val connected = snap != null && snap.connected && snap.terminalOnline && snap.heartbeatFresh &&
            snap.accountVerified && snap.snapshotsValid
        if (!connected || snap == null) {
            if (wasConnected != false) log("MT5 disconnected, Auto Bot paused - no trades placed")
            wasConnected = false
            _state.value = _state.value.copy(
                connected = false, pingMs = null, scanningSymbol = "",
                status = if (snap == null) "Login to MT5 to start Auto Bot" else "MT5 disconnected, Auto Bot paused - no trades placed",
                connectionLine = if (snap == null) "Login to MT5 to start Auto Bot" else snap.connectionWarning,
            )
            return
        }
        if (wasConnected == false) log("MT5 reconnected - Auto Bot resumed")
        wasConnected = true
        val mode = if (snap.actualAccountMode.uppercase(Locale.ROOT) == "LIVE") "REAL" else "DEMO"
        _state.value = _state.value.copy(
            connected = true, pingMs = ping,
            connectionLine = "Connected to LIVE MT5 - ${snap.actualCompany.ifBlank { "Broker" }} ${snap.actualServer} ${snap.actualLogin} - $mode",
            balance = snap.balance, equity = snap.equity, profitToday = snap.profitToday, currency = snap.currency,
        )
        rollDay(now)
        reconcileClosedDeals(snap)
        val settings = _state.value.settings
        val quotes = snap.brokerQuotes.orEmpty()
        val positions = snap.positions.orEmpty()

        // Daily loss / profit limits use real MT5 closed P/L plus current floating P/L.
        val balance = snap.balance
        if (balance != null && balance > 0.0 && stoppedForTodayReason == null) {
            val floating = positions.sumOf { it.optDouble("floating_profit", 0.0) }
            val pnl = (snap.profitToday ?: 0.0) + floating
            when {
                pnl <= -balance * settings.dailyLossPercent / 100.0 ->
                    haltForToday("Daily loss limit reached - Bot stopped to protect account", positions)
                pnl >= balance * settings.dailyProfitPercent / 100.0 ->
                    haltForToday("Daily profit target reached - Bot stopped, good day!", positions)
            }
        }

        // Evaluate every symbol with fresh MT5 bid/ask; candles come from the same verified feed.
        val signals = mutableMapOf<String, AutoBotSignal>()
        val brokerSymbols = mutableMapOf<String, VerifiedBrokerQuote>()
        val start = rotation++ % AUTO_BOT_SCAN_SYMBOLS.size
        val ordered = AUTO_BOT_SCAN_SYMBOLS.drop(start) + AUTO_BOT_SCAN_SYMBOLS.take(start)
        for (symbol in ordered) {
            _state.value = _state.value.copy(scanningSymbol = symbol)
            val quote = matchQuote(symbol, quotes)
            if (quote == null) { skip(symbol, "No MT5 quote in Market Watch"); continue }
            brokerSymbols[symbol] = quote
            val bars = runCatching { candles(symbol, quote.symbol, snap) }.getOrDefault(emptyList())
            val signal = AutoBotEngine.evaluate(symbol, bars, quote.bid, quote.ask, quote.digits, now, settings)
            signals[symbol] = signal
            if (signal.tradable) {
                _state.value = _state.value.copy(lastSignal = "${signal.side} $symbol ${signal.confidence}%")
                log("Scanning $symbol - Confidence ${signal.confidence}% - ${signal.side}")
            } else {
                skip(symbol, signal.skipReason ?: "Wait")
            }
        }
        _state.value = _state.value.copy(lastScanMs = clock(), scanningSymbol = "")

        manageOpenTrades(positions, brokerSymbols, signals, settings, now)

        val blocker = when {
            stoppedForTodayReason != null -> stoppedForTodayReason
            now < cooldownUntilMs -> "3 losses in a row - Bot cooling down 1 hour to protect account"
            tradesToday >= settings.maxTradesPerDay -> "Max trades reached for today"
            else -> null
        }
        if (blocker != null) {
            _state.value = _state.value.copy(status = "Auto Bot RUNNING - $blocker")
            return
        }

        val candidates = signals.values.filter { it.tradable }.sortedByDescending { it.confidence }
        if (candidates.isEmpty()) {
            _state.value = _state.value.copy(status = "Waiting for good setup - Confidence too low on all pairs - Last scan 0s ago")
            return
        }
        _state.value = _state.value.copy(status = "Auto Bot RUNNING - Scanning...")
        val eaSymbol = snap.raw.optJSONObject("configuration")?.optJSONArray("symbols")
            ?.takeIf { it.length() > 0 }?.optString(0).orEmpty()
        val maxVolume = snap.raw.optJSONObject("configuration")?.optDouble("effective_max_volume", Double.NaN) ?: Double.NaN
        for (signal in candidates) {
            val livePositions = snapshot()?.positions ?: positions
            val botOpen = livePositions.count { trades.containsKey(it.optString("ticket")) }
            if (botOpen >= settings.maxOpenTrades || tradesToday >= settings.maxTradesPerDay) break
            val quote = brokerSymbols[signal.symbol] ?: continue
            if (!settings.allowHedging && livePositions.any { sameSymbol(it.optString("symbol"), quote.symbol) }) {
                skip(signal.symbol, "Already has an open trade"); continue
            }
            if (eaSymbol.isBlank() || !sameSymbol(eaSymbol, quote.symbol)) {
                skip(signal.symbol, "Signal ${signal.side} ${signal.confidence}% - MT5 Bridge only executes the EA symbol ${eaSymbol.ifBlank { "(none)" }} (per-symbol news gate)")
                continue
            }
            if (snap.newsVerdict?.optString("status") != "CLEAR") { skip(signal.symbol, "News filter not CLEAR"); continue }
            val entry = signal.entry ?: continue
            val sl = signal.stopLoss ?: continue
            val tp = signal.takeProfit ?: continue
            val (lot, lotError) = AutoBotEngine.lotFor(
                signal.symbol, entry, sl, snap.balance ?: 0.0, snap.currency,
                if (maxVolume.isFinite()) maxVolume else 0.0, settings
            )
            if (lot == null) { skip(signal.symbol, lotError ?: "Lot unavailable"); continue }
            val marginAfter = AutoBotEngine.marginLevelAfter(signal.symbol, lot, entry, snap.equity, snap.margin, snap.leverage)
            if (marginAfter == null || marginAfter < settings.minMarginLevelPercent) { skip(signal.symbol, "Skipped - Low margin"); continue }
            val result = try {
                withTimeoutOrNull(8_000L) { placeOrder(quote.symbol, signal.side, lot, sl, tp) } ?: "Order sent · waiting for MT5 ticket"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("Order not placed ${signal.side} ${signal.symbol}: ${error.message}")
                continue
            }
            tradesToday++
            val ticket = Regex("#(\\d+)").find(result)?.groupValues?.get(1).orEmpty()
            if (ticket.isNotBlank()) {
                trades[ticket] = BotTrade(ticket, quote.symbol, signal.side, entry, sl, tp, clock())
                log("Auto Bot OPENED ${signal.side} ${signal.symbol} ${"%.2f".format(Locale.US, lot)} @ $entry - Confidence ${signal.confidence}% - Ticket #$ticket - SL $sl TP $tp - Reason: ${signal.reasons.joinToString(" + ")}")
            } else {
                log("$result (${signal.side} ${signal.symbol}) - not counted as filled until MT5 reports the ticket")
            }
            persist()
            _state.value = _state.value.copy(tradesToday = tradesToday)
        }
    }

    private suspend fun manageOpenTrades(
        positions: List<JSONObject>, quotes: Map<String, VerifiedBrokerQuote>,
        signals: Map<String, AutoBotSignal>, settings: AutoBotSettings, now: Long,
    ) {
        for (position in positions) {
            val ticket = position.optString("ticket")
            val trade = trades[ticket] ?: continue
            val scanSymbol = AUTO_BOT_SCAN_SYMBOLS.firstOrNull { sameSymbol(it, trade.symbol) } ?: continue
            val quote = quotes[scanSymbol] ?: continue
            val price = if (trade.side == "BUY") quote.bid else quote.ask
            val opposite = signals[scanSymbol]?.takeIf { it.side != trade.side }
            when (val action = AutoBotEngine.manage(trade.side, trade.entry, trade.stopLoss, trade.virtualStop, price, trade.openedAtMs, now, opposite, settings)) {
                is AutoBotManageAction.MoveVirtualStop -> {
                    trade.virtualStop = action.newStop
                    log("${action.label} #$ticket @ ${action.newStop}")
                    persist()
                }
                is AutoBotManageAction.Close -> closeTrade(trade, action.reason)
                AutoBotManageAction.Hold -> Unit
            }
        }
    }

    private suspend fun closeTrade(trade: BotTrade, reason: String) {
        try {
            trade.closeReason = reason
            val result = closePosition(trade.ticket)
            log("Closing #${trade.ticket} - $reason - $result")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            trade.closeReason = null
            log("Close failed #${trade.ticket}: ${error.message}")
        }
        persist()
    }

    private suspend fun haltForToday(reason: String, positions: List<JSONObject>) {
        stoppedForTodayReason = reason
        log(reason)
        positions.mapNotNull { trades[it.optString("ticket")] }.forEach { closeTrade(it, reason) }
        persist()
    }

    /** Logs real MT5 closed deals for Auto Bot positions and updates today's wins/losses. */
    private fun reconcileClosedDeals(snap: MT5RemoteBridgeClient.Snapshot) {
        val deals = snap.closedDeals ?: return
        val today = AutoBotEngine.utcDayKey(clock())
        val botDealsToday = mutableListOf<Double>()
        for (deal in deals) {
            val positionId = deal.optString("position_id").ifBlank { deal.optString("ticket") }
            val trade = trades[positionId] ?: trades[deal.optString("ticket")] ?: continue
            val closedToday = deal.optString("closed_at").startsWith(today)
            val net = deal.optDouble("profit", 0.0) + deal.optDouble("commission", 0.0) + deal.optDouble("swap", 0.0)
            if (closedToday) botDealsToday += net
            if (seenDeals.add(deal.optString("ticket"))) {
                val money = "%+.2f".format(Locale.US, net)
                val label = trade.closeReason ?: if (net >= 0) "Closed on TP" else "Closed on SL"
                log("$label ${trade.symbol} #${trade.ticket} $money ${snap.currency}")
                trades.remove(trade.ticket)
                persist()
            }
        }
        val wins = botDealsToday.count { it >= 0.0 }
        val losses = botDealsToday.count { it < 0.0 }
        val streak = AutoBotEngine.trailingLossStreak(botDealsToday)
        val marker = "$today:${botDealsToday.size}"
        if (streak >= 3 && cooldownStreakMarker != marker) {
            cooldownStreakMarker = marker
            cooldownUntilMs = clock() + 3_600_000L
            log("3 losses in a row - Bot cooling down 1 hour to protect account")
        }
        _state.value = _state.value.copy(winsToday = wins, lossesToday = losses)
    }

    private fun rollDay(now: Long) {
        val key = AutoBotEngine.utcDayKey(now)
        if (key == dayKey) return
        if (dayKey.isNotBlank()) log("New trading day $key - daily counters reset")
        dayKey = key
        tradesToday = 0
        stoppedForTodayReason = null
        persist()
        _state.value = _state.value.copy(tradesToday = 0)
    }

    private fun matchQuote(symbol: String, quotes: List<VerifiedBrokerQuote>): VerifiedBrokerQuote? {
        val want = canonical(symbol)
        return quotes.firstOrNull { canonical(it.symbol) == want }
            ?: quotes.filter { canonical(it.symbol).startsWith(want) }.singleOrNull()
    }

    private fun sameSymbol(a: String, b: String): Boolean {
        val x = canonical(a); val y = canonical(b)
        return x.isNotBlank() && y.isNotBlank() && (x == y || x.startsWith(y) || y.startsWith(x))
    }

    private fun canonical(s: String) = s.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    private fun skip(symbol: String, reason: String) {
        if (lastSkip[symbol] == reason) return
        lastSkip[symbol] = reason
        log("Skipped $symbol - $reason")
    }

    private fun log(message: String) {
        val entry = AutoBotLogEntry(clock(), message)
        _state.value = _state.value.copy(log = (listOf(entry) + _state.value.log).take(MAX_LOG))
    }

    private fun persist() {
        val arr = JSONArray().also { a -> trades.values.forEach { a.put(it.toJson()) } }
        prefs?.edit()?.putString(KEY_TRADES, arr.toString())?.putString(KEY_DAY, dayKey)
            ?.putInt(KEY_COUNT, tradesToday)?.putString(KEY_HALT, stoppedForTodayReason)
            ?.putLong(KEY_COOLDOWN, cooldownUntilMs)?.apply()
    }

    private fun restore() {
        val p = prefs ?: return
        runCatching {
            val arr = JSONArray(p.getString(KEY_TRADES, "[]") ?: "[]")
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { BotTrade.from(it) }?.let { trades[it.ticket] = it }
        }
        dayKey = p.getString(KEY_DAY, "").orEmpty()
        tradesToday = p.getInt(KEY_COUNT, 0)
        stoppedForTodayReason = p.getString(KEY_HALT, null)
        cooldownUntilMs = p.getLong(KEY_COOLDOWN, 0L)
        _state.value = _state.value.copy(tradesToday = tradesToday)
    }

    private fun loadSettings(): AutoBotSettings {
        val raw = prefs?.getString(KEY_SETTINGS, null) ?: return AutoBotSettings()
        return runCatching {
            val o = JSONObject(raw)
            AutoBotSettings(
                confidenceThreshold = o.optInt("threshold", 75), useFixedLot = o.optBoolean("fixedLotOn", false),
                fixedLot = o.optDouble("fixedLot", 0.01), riskPercent = o.optDouble("risk", 1.0),
                maxOpenTrades = o.optInt("maxOpen", 2), maxTradesPerDay = o.optInt("maxDay", 5),
                dailyLossPercent = o.optDouble("loss", 5.0), dailyProfitPercent = o.optDouble("profit", 10.0),
                sessionFilter = o.optBoolean("session", true), allowHedging = o.optBoolean("hedge", false),
                trailingStop = o.optBoolean("trail", false), closeAfter4h = o.optBoolean("close4h", false),
            ).sanitized()
        }.getOrDefault(AutoBotSettings())
    }

    companion object {
        const val SCAN_INTERVAL_MS = 5_000L
        private const val MAX_LOG = 200
        private const val KEY_SETTINGS = "auto_bot_settings"
        private const val KEY_TRADES = "auto_bot_trades"
        private const val KEY_DAY = "auto_bot_day"
        private const val KEY_COUNT = "auto_bot_trades_today"
        private const val KEY_HALT = "auto_bot_halt_reason"
        private const val KEY_COOLDOWN = "auto_bot_cooldown_until"

        fun formatTime(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
    }
}

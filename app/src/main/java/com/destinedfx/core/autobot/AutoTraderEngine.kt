package com.destinedfx.core.autobot

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

data class AutoBotConfig(
    val minConfidence: Int = 75,
    val maxOpenPositions: Int = 2,
    val maxTradesPerDay: Int = 5,
    val dailyLossLimitPercent: Double = 5.0,
    val dailyProfitTargetPercent: Double = 10.0,
    val lossStreakLimit: Int = 3,
    val cooldownMillis: Long = 60 * 60 * 1000L,
    val volume: Double = 0.01,
    val maxSpreadAtrFraction: Double = 0.25,
    val scanIntervalMillis: Long = 5_000L,
)

sealed interface BotEvent {
    val timeMillis: Long
    data class Started(override val timeMillis: Long, val pairCount: Int, val bridgeMode: BridgeMode) : BotEvent
    data class Stopped(override val timeMillis: Long, val reason: String) : BotEvent
    data class Opened(override val timeMillis: Long, val position: OpenPosition, val signal: ConfluenceSignal) : BotEvent
    data class Closed(override val timeMillis: Long, val deal: ClosedDeal, val todayProfit: Double, val newDailyHigh: Boolean) : BotEvent
    data class Skipped(override val timeMillis: Long, val symbol: String, val confidence: Int, val reason: String) : BotEvent
    data class Paused(override val timeMillis: Long, val untilMillis: Long, val losses: Int) : BotEvent
    data class DailyProfitTargetHit(override val timeMillis: Long, val todayProfit: Double) : BotEvent
    data class DailyLossLimitHit(override val timeMillis: Long, val todayProfit: Double) : BotEvent
    data class Disconnected(override val timeMillis: Long) : BotEvent
    data class Reconnected(override val timeMillis: Long) : BotEvent
    data class SignalFound(override val timeMillis: Long, val signal: ConfluenceSignal) : BotEvent
}

enum class LogKind { OPEN, CLOSE, SKIP, SCAN, INFO }
enum class LogTone { PROFIT, LOSS, WAITING, SCANNING }
enum class LogFilter { ALL, OPENS, CLOSES, SKIPS }

data class BotLogEntry(val timeMillis: Long, val kind: LogKind, val tone: LogTone, val text: String)

data class AutoBotDashboard(
    val running: Boolean = false,
    val connected: Boolean = false,
    val bridgeMode: BridgeMode = BridgeMode.LIVE,
    val accountMode: AccountMode? = null,
    val scanningNow: String? = null,
    val lastScanAtMillis: Long? = null,
    val lastSignal: ConfluenceSignal? = null,
    val tradesToday: Int = 0,
    val winsToday: Int = 0,
    val lossesToday: Int = 0,
    val todayProfit: Double = 0.0,
    val balance: Double? = null,
    val equity: Double? = null,
    val openPositions: List<OpenPosition> = emptyList(),
    val pausedUntilMillis: Long? = null,
    val stopReason: String? = null,
) {
    val winRatePercent: Int get() = if (winsToday + lossesToday == 0) 0 else (winsToday * 100) / (winsToday + lossesToday)
}

/**
 * Fully automated scanner/trader. One START, one STOP; everything else is rules:
 * scan every symbol, trade only at confidence >= 75 with 1:2 SL/TP, trail to breakeven at +1R,
 * close on reversal, stop at -5% / +10% on the day, cool down 1h after 3 losses, max 5 trades
 * per day and 2 open at once. Every skip is logged with its reason.
 */
class AutoTraderEngine(
    private val bridge: MT5Bridge,
    private val config: AutoBotConfig = AutoBotConfig(),
    val symbols: List<String> = AutoBotUniverse.symbols,
    private val zone: ZoneId = ZoneOffset.UTC,
    private val onEvent: (BotEvent) -> Unit = {},
) {
    private var running = false
    private var stopReason: String? = null
    private var cursor = 0
    private var scanningNow: String? = null
    private var lastScanAt: Long? = null
    private var lastSignal: ConfluenceSignal? = null
    private var day: LocalDate? = null
    private var dayStartBalance = 0.0
    private var tradesToday = 0
    private var winsToday = 0
    private var lossesToday = 0
    private var realisedToday = 0.0
    private var bestToday = 0.0
    private var lossStreak = 0
    private var pausedUntil: Long? = null
    private var wasDisconnected = false
    private val tracked = LinkedHashMap<Long, OpenPosition>()
    private val logEntries = ArrayDeque<BotLogEntry>()
    private val skipEntries = ArrayDeque<BotLogEntry>()

    @Synchronized
    fun start(now: Long): Boolean {
        if (running) return true
        if (!bridge.isConnected() || bridge.account() == null) {
            stopReason = "MT5 not connected - log in first"
            log(now, LogKind.INFO, LogTone.LOSS, "START refused: $stopReason")
            return false
        }
        running = true
        stopReason = null
        rollDay(now)
        bridge.openPositions().forEach { tracked[it.ticket] = it }
        log(now, LogKind.INFO, LogTone.SCANNING, "Auto Trade STARTED - scanning ${symbols.size} pairs every ${config.scanIntervalMillis / 1000}s (${bridge.mode})")
        emit(BotEvent.Started(now, symbols.size, bridge.mode))
        return true
    }

    @Synchronized
    fun stop(now: Long, reason: String = "Stopped by user") {
        if (!running) return
        running = false
        stopReason = reason
        scanningNow = null
        log(now, LogKind.INFO, LogTone.WAITING, "Auto Trade STOPPED - $reason")
        emit(BotEvent.Stopped(now, reason))
    }

    @Synchronized
    fun isRunning(): Boolean = running

    /** Scans one symbol; callers spread a full pass across [AutoBotConfig.scanIntervalMillis]. */
    @Synchronized
    fun scanNextSymbol(now: Long): String? {
        if (!running) return null
        val symbol = symbols[cursor % symbols.size]
        cursor = (cursor + 1) % symbols.size
        scanSymbol(symbol, now)
        return symbol
    }

    @Synchronized
    fun scanAll(now: Long) {
        symbols.forEach { if (running) scanSymbol(it, now) }
    }

    @Synchronized
    fun scanSymbol(symbol: String, now: Long) {
        if (!running) return
        rollDay(now)
        scanningNow = symbol
        lastScanAt = now

        if (!bridge.isConnected()) {
            if (!wasDisconnected) {
                wasDisconnected = true
                log(now, LogKind.INFO, LogTone.LOSS, "MT5 disconnected - bot PAUSED, no trades until it is back")
                emit(BotEvent.Disconnected(now))
            }
            return
        }
        if (wasDisconnected) {
            wasDisconnected = false
            log(now, LogKind.INFO, LogTone.SCANNING, "MT5 connected - scanning resumed")
            emit(BotEvent.Reconnected(now))
        }

        reconcile(now)
        if (!running) return
        if (enforceDailyLimits(now)) return

        val signal = ConfluenceStrategy.evaluate(symbol, bridge.bars(symbol, 150), bridge.quote(symbol))
        if (signal.action != SignalAction.WAIT && signal.confidence >= config.minConfidence) {
            if (lastSignal?.let { it.symbol != symbol || it.action != signal.action } != false) emit(BotEvent.SignalFound(now, signal))
            lastSignal = signal
        }

        val existing = bridge.openPositions().firstOrNull { it.symbol == symbol }
        if (existing != null) {
            manage(existing, signal, now)
            return
        }

        val reason = gate(signal, now)
        if (reason != null) {
            skip(now, symbol, signal.confidence, reason)
            return
        }

        val side = signal.side!!
        when (val result = bridge.open(symbol, side, config.volume, signal.stopLoss, signal.takeProfit, signal.confidence)) {
            is OrderResult.Filled -> {
                tracked[result.position.ticket] = result.position
                tradesToday++
                val p = result.position
                log(now, LogKind.OPEN, LogTone.SCANNING,
                    "Trade OPENED $side $symbol ${p.volume} @ ${px(p.entry)} - Ticket #${p.ticket} - Confidence ${p.confidence}% - SL ${px(p.stopLoss)} TP ${px(p.takeProfit)} - ${signal.reason}")
                emit(BotEvent.Opened(now, p, signal))
            }
            is OrderResult.Rejected -> skip(now, symbol, signal.confidence, "Broker rejected order: ${result.message}")
        }
    }

    @Synchronized
    fun dashboard(): AutoBotDashboard {
        val account = bridge.account()
        val floating = bridge.openPositions().sumOf { it.floatingProfit }
        return AutoBotDashboard(
            running = running,
            connected = bridge.isConnected(),
            bridgeMode = bridge.mode,
            accountMode = account?.mode,
            scanningNow = scanningNow,
            lastScanAtMillis = lastScanAt,
            lastSignal = lastSignal,
            tradesToday = tradesToday,
            winsToday = winsToday,
            lossesToday = lossesToday,
            todayProfit = round2(realisedToday + floating),
            balance = account?.balance,
            equity = account?.equity,
            openPositions = bridge.openPositions(),
            pausedUntilMillis = pausedUntil,
            stopReason = stopReason,
        )
    }

    @Synchronized
    fun log(filter: LogFilter = LogFilter.ALL): List<BotLogEntry> = (logEntries + skipEntries).sortedBy { it.timeMillis }.filter {
        when (filter) {
            LogFilter.ALL -> true
            LogFilter.OPENS -> it.kind == LogKind.OPEN
            LogFilter.CLOSES -> it.kind == LogKind.CLOSE
            LogFilter.SKIPS -> it.kind == LogKind.SKIP
        }
    }.reversed()

    private fun gate(signal: ConfluenceSignal, now: Long): String? {
        pausedUntil?.let { until ->
            if (now < until) return "Cooling down after ${config.lossStreakLimit} losses until ${clock(until)}"
            pausedUntil = null
        }
        if (tradesToday >= config.maxTradesPerDay) return "Max ${config.maxTradesPerDay} trades/day reached"
        if (bridge.openPositions().size >= config.maxOpenPositions) return "Max ${config.maxOpenPositions} open positions"
        if (signal.action == SignalAction.WAIT) return "NO TRADE - WAIT [BLOCKER: signal WAIT] confidence=${signal.confidence}% reason=${signal.reason}"
        if (signal.confidence < config.minConfidence) return "NO TRADE - WAIT [BLOCKER: confidence below trade threshold] confidence=${signal.confidence}% < required ${config.minConfidence}% | signal ${signal.action} reason=${signal.reason}"
        if (!(signal.entry > 0.0) || !(signal.stopLoss > 0.0) || !(signal.takeProfit > 0.0) || signal.stopLoss == signal.entry || signal.takeProfit == signal.entry) return "NO TRADE - WAIT [BLOCKER: invalid levels] entry=${signal.entry} stopLoss=${signal.stopLoss} takeProfit=${signal.takeProfit} (trade never executes with empty/dash levels)"
        val q = bridge.quote(signal.symbol) ?: return "No live quote"
        if (signal.atr > 0 && q.spread > config.maxSpreadAtrFraction * signal.atr) return "NO TRADE - WAIT [BLOCKER: spread too high] spread=${px(q.spread)} maxAllowed=${px(config.maxSpreadAtrFraction * signal.atr)} (maxSpreadAtrFraction=${config.maxSpreadAtrFraction} x ATR=${px(signal.atr)})"
        return null
    }

    private fun manage(p: OpenPosition, signal: ConfluenceSignal, now: Long) {
        val opposite = signal.side != null && signal.side != p.side && signal.confidence >= config.minConfidence
        if (opposite) {
            bridge.close(p.ticket, CloseReason.REVERSAL)?.let { recordClose(it, now) }
            return
        }
        val q = bridge.quote(p.symbol) ?: return
        val risk = kotlin.math.abs(p.entry - p.initialStopLoss)
        if (risk <= 0) return
        when (p.side) {
            TradeSide.BUY -> {
                val trail = q.bid - risk
                if (q.bid - p.entry >= risk && trail > p.stopLoss + risk * 0.05) {
                    bridge.modifyStop(p.ticket, trail)
                    log(now, LogKind.INFO, LogTone.PROFIT, "Trailing stop on #${p.ticket} ${p.symbol} moved to ${px(trail)}")
                }
            }
            TradeSide.SELL -> {
                val trail = q.ask + risk
                if (p.entry - q.ask >= risk && trail < p.stopLoss - risk * 0.05) {
                    bridge.modifyStop(p.ticket, trail)
                    log(now, LogKind.INFO, LogTone.PROFIT, "Trailing stop on #${p.ticket} ${p.symbol} moved to ${px(trail)}")
                }
            }
        }
    }

    private fun reconcile(now: Long) {
        val openTickets = bridge.openPositions().map { it.ticket }.toSet()
        val gone = tracked.keys.filter { it !in openTickets }
        if (gone.isEmpty()) return
        val deals = bridge.closedDeals().associateBy { it.ticket }
        gone.forEach { ticket -> deals[ticket]?.let { recordClose(it, now) } ?: tracked.remove(ticket) }
    }

    private fun recordClose(deal: ClosedDeal, now: Long) {
        if (tracked.remove(deal.ticket) == null) return
        realisedToday = round2(realisedToday + deal.profit)
        val newHigh = realisedToday > bestToday && deal.profit > 0
        if (newHigh) bestToday = realisedToday
        if (deal.profit > 0) { winsToday++; lossStreak = 0 } else { lossesToday++; lossStreak++ }
        val sign = if (deal.profit >= 0) "+" else "-"
        log(now, LogKind.CLOSE, if (deal.profit >= 0) LogTone.PROFIT else LogTone.LOSS,
            "Trade CLOSED ${deal.side} ${deal.symbol} $sign$${money(kotlin.math.abs(deal.profit))} on ${deal.reason.label} - Ticket #${deal.ticket}")
        emit(BotEvent.Closed(now, deal, realisedToday, newHigh))
        if (lossStreak >= config.lossStreakLimit) {
            val until = now + config.cooldownMillis
            pausedUntil = until
            log(now, LogKind.INFO, LogTone.WAITING, "Auto Trade PAUSED - $lossStreak losses in a row, cooling until ${clock(until)}")
            emit(BotEvent.Paused(now, until, lossStreak))
            lossStreak = 0
        }
    }

    private fun enforceDailyLimits(now: Long): Boolean {
        val account = bridge.account() ?: return false
        if (dayStartBalance <= 0) return false
        val pnl = account.equity - dayStartBalance
        val pct = pnl / dayStartBalance * 100.0
        val reason = when {
            pct <= -config.dailyLossLimitPercent -> CloseReason.DAILY_LOSS_LIMIT
            pct >= config.dailyProfitTargetPercent -> CloseReason.DAILY_PROFIT_TARGET
            else -> return false
        }
        bridge.openPositions().forEach { p -> bridge.close(p.ticket, reason)?.let { recordClose(it, now) } }
        val today = round2(realisedToday)
        if (reason == CloseReason.DAILY_LOSS_LIMIT) {
            emit(BotEvent.DailyLossLimitHit(now, today))
            stop(now, "Daily Loss Limit ${config.dailyLossLimitPercent.toInt()}% reached")
        } else {
            emit(BotEvent.DailyProfitTargetHit(now, today))
            stop(now, "Daily Profit Target ${config.dailyProfitTargetPercent.toInt()}% reached")
        }
        return true
    }

    private fun rollDay(now: Long) {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        if (day == today) return
        day = today
        dayStartBalance = bridge.account()?.balance ?: 0.0
        tradesToday = 0; winsToday = 0; lossesToday = 0
        realisedToday = 0.0; bestToday = 0.0; lossStreak = 0
    }

    private fun skip(now: Long, symbol: String, confidence: Int, reason: String) {
        log(now, LogKind.SKIP, LogTone.WAITING, "Trade SKIPPED $symbol - $reason")
        emit(BotEvent.Skipped(now, symbol, confidence, reason))
    }

    private fun log(now: Long, kind: LogKind, tone: LogTone, text: String) {
        // Skips arrive 17 per scan pass; keeping them separate stops them evicting trade lines.
        val queue = if (kind == LogKind.SKIP) skipEntries else logEntries
        queue.addLast(BotLogEntry(now, kind, tone, text))
        while (queue.size > 300) queue.removeFirst()
    }

    private fun emit(event: BotEvent) = runCatching { onEvent(event) }

    private fun clock(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toLocalTime().withNano(0).toString()

    companion object {
        fun px(v: Double): String = when {
            v >= 1000 -> String.format(Locale.US, "%.2f", v)
            v >= 50 -> String.format(Locale.US, "%.3f", v)
            else -> String.format(Locale.US, "%.5f", v)
        }
        fun money(v: Double): String = String.format(Locale.US, "%,.2f", v)
        private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
    }
}

package com.example.ui

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToLong

/** Symbols the Auto Bot rotates through on every scan cycle. Order carries no preference. */
val AUTO_BOT_SCAN_SYMBOLS = listOf(
    "XAUUSD", "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD", "EURGBP",
    "EURJPY", "GBPJPY", "BTCUSD", "ETHUSD", "US30", "US100", "NAS100", "SPX500", "UK100"
)

enum class AutoBotAssetClass { FOREX, METAL, CRYPTO, INDEX }

/** Safe defaults; every value is user-editable in Bot Settings. */
data class AutoBotSettings(
    val confidenceThreshold: Int = 75,
    val useFixedLot: Boolean = false,
    val fixedLot: Double = 0.01,
    val riskPercent: Double = 1.0,
    val maxOpenTrades: Int = 2,
    val maxTradesPerDay: Int = 5,
    val dailyLossPercent: Double = 5.0,
    val dailyProfitPercent: Double = 10.0,
    val sessionFilter: Boolean = true,
    val allowHedging: Boolean = false,
    val trailingStop: Boolean = false,
    val closeAfter4h: Boolean = false,
    val minMarginLevelPercent: Double = 200.0,
) {
    fun sanitized(): AutoBotSettings = copy(
        confidenceThreshold = confidenceThreshold.coerceIn(50, 95),
        fixedLot = fixedLot.coerceIn(0.01, 100.0),
        riskPercent = riskPercent.coerceIn(0.1, 1.0),
        maxOpenTrades = maxOpenTrades.coerceIn(1, 2),
        maxTradesPerDay = maxTradesPerDay.coerceIn(1, 20),
        dailyLossPercent = dailyLossPercent.coerceIn(0.5, 5.0),
        dailyProfitPercent = dailyProfitPercent.coerceIn(0.5, 50.0),
        minMarginLevelPercent = minMarginLevelPercent.coerceAtLeast(200.0),
    )
}

data class AutoBotSignal(
    val symbol: String,
    /** BUY, SELL, or WAIT. */
    val side: String,
    val confidence: Int,
    val agreeing: Int,
    val reasons: List<String>,
    val skipReason: String? = null,
    val entry: Double? = null,
    val stopLoss: Double? = null,
    val takeProfit: Double? = null,
    val atr: Double? = null,
) {
    val tradable: Boolean get() = side != "WAIT" && skipReason == null
}

sealed class AutoBotManageAction {
    object Hold : AutoBotManageAction()
    data class MoveVirtualStop(val newStop: Double, val label: String) : AutoBotManageAction()
    data class Close(val reason: String) : AutoBotManageAction()
}

/**
 * Pure, deterministic Auto Bot decision engine. It combines the strategies already used by the
 * Analyzer (EMA20/EMA50 trend, RSI14, MACD 12/26/9, support/resistance, ATR) with a candle
 * pattern check. It is direction-neutral: identical rules mirror for BUY and SELL, and anything
 * that does not fully qualify returns WAIT with the exact reason.
 */
object AutoBotEngine {
    const val TOTAL_STRATEGIES = 5

    fun assetClass(symbol: String): AutoBotAssetClass {
        val s = symbol.uppercase(Locale.ROOT)
        return when {
            s.startsWith("XAU") || s.startsWith("XAG") -> AutoBotAssetClass.METAL
            s.startsWith("BTC") || s.startsWith("ETH") -> AutoBotAssetClass.CRYPTO
            s.startsWith("US30") || s.startsWith("US100") || s.startsWith("NAS100") ||
                s.startsWith("SPX500") || s.startsWith("UK100") -> AutoBotAssetClass.INDEX
            else -> AutoBotAssetClass.FOREX
        }
    }

    /** 5/5 = 95%, 4/5 = 80%, 3/5 = 65%, then 15% per missing vote. */
    fun confidenceFor(agreeing: Int): Int = when (agreeing.coerceIn(0, TOTAL_STRATEGIES)) {
        5 -> 95
        4 -> 80
        3 -> 65
        2 -> 50
        1 -> 35
        else -> 20
    }

    data class SessionInfo(val label: String, val london: Boolean, val newYork: Boolean, val asia: Boolean) {
        val majorOpen: Boolean get() = london || newYork
    }

    fun session(nowMs: Long): SessionInfo {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = nowMs }
        val day = cal.get(Calendar.DAY_OF_WEEK)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val weekend = day == Calendar.SATURDAY || (day == Calendar.SUNDAY && hour < 22) ||
            (day == Calendar.FRIDAY && hour >= 21)
        val london = !weekend && hour in 7..15
        val newYork = !weekend && hour in 12..20
        val asia = !weekend && (hour >= 23 || hour <= 7)
        val label = when {
            weekend -> "Weekend"
            london && newYork -> "London + New York"
            london -> "London"
            newYork -> "New York"
            asia -> "Asia"
            else -> "Off-session"
        }
        return SessionInfo(label, london, newYork, asia)
    }

    /** Max spread as a fraction of price, per asset class. */
    private fun maxSpreadRatio(cls: AutoBotAssetClass): Double = when (cls) {
        AutoBotAssetClass.FOREX -> 0.00030
        AutoBotAssetClass.METAL -> 0.00035
        AutoBotAssetClass.CRYPTO -> 0.00200
        AutoBotAssetClass.INDEX -> 0.00050
    }

    fun evaluate(
        symbol: String,
        bars: List<AnalyzerBar>,
        bid: Double,
        ask: Double,
        digits: Int,
        nowMs: Long,
        settings: AutoBotSettings,
    ): AutoBotSignal {
        fun wait(reason: String, confidence: Int = 0, agreeing: Int = 0, reasons: List<String> = emptyList()) =
            AutoBotSignal(symbol, "WAIT", confidence, agreeing, reasons, reason)

        if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask < bid) return wait("No valid MT5 bid/ask")
        val clean = bars.filter {
            it.complete && it.open > 0 && it.low > 0 && it.high >= maxOf(it.open, it.close) && it.low <= minOf(it.open, it.close)
        }.distinctBy { it.timestampMs }.sortedBy { it.timestampMs }
        if (clean.size < 60) return wait("Not enough closed candles (${clean.size}/60)")

        val cls = assetClass(symbol)
        val mid = (bid + ask) / 2.0
        val spread = ask - bid
        val atr = MT5AnalyzerMath.atr14(clean) ?: return wait("Volatility unavailable")
        if (spread / mid > maxSpreadRatio(cls) || spread > atr * 0.30) return wait("Spread too high")
        if (atr / mid < 0.00005) return wait("Volatility too low")

        val sessionInfo = session(nowMs)
        if (settings.sessionFilter && cls != AutoBotAssetClass.CRYPTO && !sessionInfo.majorOpen) {
            return wait("Session ${sessionInfo.label} - only London/New York traded")
        }

        val closes = clean.map { it.close }
        val window = closes.takeLast(200)
        val ema20 = MT5AnalyzerMath.ema(window, 20)
        val ema50 = MT5AnalyzerMath.ema(window, 50)
        val side = when {
            mid > ema20 && mid > ema50 -> "BUY"
            mid < ema20 && mid < ema50 -> "SELL"
            else -> return wait("No trend")
        }
        val buy = side == "BUY"
        val reasons = mutableListOf(if (buy) "EMA Uptrend" else "EMA Downtrend")
        var agreeing = 1

        val rsi = MT5AnalyzerMath.rsi14(clean)
        if (rsi != null) {
            if (buy && rsi < 30.0) { agreeing++; reasons += "RSI Oversold" }
            if (!buy && rsi > 70.0) { agreeing++; reasons += "RSI Overbought" }
        }

        if (macdCross(closes, buy)) { agreeing++; reasons += "MACD Cross" }

        val lookback = clean.dropLast(1).takeLast(50)
        val support = lookback.minOf { it.low }
        val resistance = lookback.maxOf { it.high }
        val range = (resistance - support).coerceAtLeast(atr)
        val nearZone = maxOf(range * 0.25, atr)
        if (buy && mid - support <= nearZone) { agreeing++; reasons += "Support Bounce" }
        if (!buy && resistance - mid <= nearZone) { agreeing++; reasons += "Resistance Rejection" }

        candlePattern(clean, buy)?.let { agreeing++; reasons += it }

        val confidence = confidenceFor(agreeing)
        if (confidence < settings.confidenceThreshold) {
            return wait("Confidence $confidence% < ${settings.confidenceThreshold}%", confidence, agreeing, reasons)
        }

        val entry = if (buy) ask else bid
        var stop = if (buy) minOf(support - atr * 0.5, entry - atr) else maxOf(resistance + atr * 0.5, entry + atr)
        if (abs(entry - stop) > atr * 3.0) stop = if (buy) entry - atr * 1.5 else entry + atr * 1.5
        val risk = abs(entry - stop)
        val target = if (buy) entry + risk * 2.0 else entry - risk * 2.0
        val sl = roundTo(stop, digits)
        val tp = roundTo(target, digits)
        if (sl <= 0.0 || tp <= 0.0 || (buy && !(sl < entry && entry < tp)) || (!buy && !(tp < entry && entry < sl))) {
            return wait("Protective levels invalid", confidence, agreeing, reasons)
        }
        return AutoBotSignal(symbol, side, confidence, agreeing, reasons, null, entry, sl, tp, atr)
    }

    private fun emaSeries(values: List<Double>, period: Int): List<Double> {
        if (values.isEmpty()) return emptyList()
        val alpha = 2.0 / (period + 1.0)
        val out = ArrayList<Double>(values.size)
        var v = values.first()
        values.forEach { x -> v = alpha * x + (1.0 - alpha) * v; out += v }
        return out
    }

    /** MACD(12,26) line crossing its 9-period signal within the last 3 closed bars. */
    internal fun macdCross(closes: List<Double>, buy: Boolean): Boolean {
        if (closes.size < 40) return false
        val fast = emaSeries(closes, 12)
        val slow = emaSeries(closes, 26)
        val macd = fast.indices.map { fast[it] - slow[it] }
        val signal = emaSeries(macd, 9)
        val last = macd.lastIndex
        return (last - 2..last).any { i ->
            i > 0 && if (buy) macd[i - 1] <= signal[i - 1] && macd[i] > signal[i]
            else macd[i - 1] >= signal[i - 1] && macd[i] < signal[i]
        }
    }

    /** Engulfing, pin bar, or inside bar on the last closed candle in the trade direction. */
    internal fun candlePattern(bars: List<AnalyzerBar>, buy: Boolean): String? {
        if (bars.size < 2) return null
        val c = bars.last()
        val p = bars[bars.size - 2]
        val body = abs(c.close - c.open)
        val upper = c.high - maxOf(c.open, c.close)
        val lower = minOf(c.open, c.close) - c.low
        val bullish = c.close > c.open
        val bearish = c.close < c.open
        return when {
            buy && bullish && p.close < p.open && c.close >= p.open && c.open <= p.close -> "Bullish Engulfing"
            !buy && bearish && p.close > p.open && c.close <= p.open && c.open >= p.close -> "Bearish Engulfing"
            buy && body > 0 && lower >= body * 2.0 && upper <= body -> "Bullish Pin Bar"
            !buy && body > 0 && upper >= body * 2.0 && lower <= body -> "Bearish Pin Bar"
            c.high < p.high && c.low > p.low && ((buy && bullish) || (!buy && bearish)) -> "Inside Bar"
            else -> null
        }
    }

    fun roundTo(value: Double, digits: Int): Double {
        val f = 10.0.pow(digits.coerceIn(0, 8))
        return (value * f).roundToLong() / f
    }

    private fun contractSize(symbol: String): Double = when (assetClass(symbol)) {
        AutoBotAssetClass.FOREX -> 100_000.0
        AutoBotAssetClass.METAL -> if (symbol.uppercase(Locale.ROOT).startsWith("XAG")) 5_000.0 else 100.0
        AutoBotAssetClass.CRYPTO, AutoBotAssetClass.INDEX -> 1.0
    }

    /** Account-currency loss per 1.0 lot for a price move of [distance]; null when unknown. */
    fun lossPerLot(symbol: String, distance: Double, price: Double, accountCurrency: String): Double? {
        if (accountCurrency.uppercase(Locale.ROOT) != "USD") return null
        val s = symbol.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        val contract = contractSize(s)
        return when {
            assetClass(s) == AutoBotAssetClass.INDEX && s.startsWith("UK100") -> null
            assetClass(s) == AutoBotAssetClass.INDEX -> distance * contract
            s.length >= 6 && s.substring(3, 6) == "USD" -> distance * contract
            s.startsWith("USD") && price > 0 -> distance * contract / price
            else -> null
        }
    }

    /**
     * Lot size from SL distance and risk %, or the fixed lot. Returns the lot or a skip reason.
     * Never exceeds [maxVolume] and never rounds risk upward.
     */
    fun lotFor(
        symbol: String, entry: Double, stopLoss: Double, balance: Double, accountCurrency: String,
        maxVolume: Double, settings: AutoBotSettings,
    ): Pair<Double?, String?> {
        if (!balance.isFinite() || balance <= 0.0) return null to "Balance unavailable"
        val riskBudget = balance * settings.riskPercent / 100.0
        val perLot = lossPerLot(symbol, abs(entry - stopLoss), entry, accountCurrency)
        val lot = if (settings.useFixedLot) {
            settings.fixedLot
        } else {
            perLot ?: return null to "Risk-based lot unavailable for $symbol; enable Fixed Lot"
            floor(riskBudget / perLot * 100.0) / 100.0
        }
        if (lot < 0.01) return null to "Min lot 0.01 exceeds ${settings.riskPercent}% risk"
        if (perLot != null && perLot * lot > riskBudget * 1.0001) {
            return null to "Lot ${"%.2f".format(Locale.US, lot)} exceeds ${settings.riskPercent}% risk"
        }
        val capped = floor(minOf(lot, maxVolume) * 100.0) / 100.0
        if (capped < 0.01) return null to "EA volume ceiling below 0.01"
        return capped to null
    }

    /** Projected margin level after the new trade; null when it cannot be estimated. */
    fun marginLevelAfter(
        symbol: String, lot: Double, price: Double, equity: Double?, margin: Double?, leverage: Int?,
    ): Double? {
        if (equity == null || margin == null || leverage == null || leverage <= 0) return null
        val s = symbol.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        val contract = contractSize(s)
        val notionalUsd = when {
            s.startsWith("USD") -> contract * lot
            assetClass(s) == AutoBotAssetClass.FOREX && s.substring(3).startsWith("USD").not() -> contract * lot * 1.35
            else -> contract * lot * price
        }
        val required = notionalUsd / leverage
        val total = margin + required
        return if (total <= 0.0) null else equity / total * 100.0
    }

    /**
     * Trailing, time and reversal management for one open Auto Bot position. The broker-side
     * SL/TP always stays in place; the virtual stop only ever tightens.
     */
    fun manage(
        side: String, entry: Double, initialStop: Double, virtualStop: Double?, currentPrice: Double,
        openedAtMs: Long, nowMs: Long, opposite: AutoBotSignal?, settings: AutoBotSettings,
    ): AutoBotManageAction {
        val buy = side == "BUY"
        val risk = abs(entry - initialStop)
        if (risk <= 0.0 || !currentPrice.isFinite()) return AutoBotManageAction.Hold
        val profitR = (if (buy) currentPrice - entry else entry - currentPrice) / risk
        if (opposite != null && opposite.tradable && opposite.side != side && opposite.confidence >= 85) {
            return AutoBotManageAction.Close("Signal reversal (${opposite.side} ${opposite.confidence}%)")
        }
        if (virtualStop != null) {
            val hit = if (buy) currentPrice <= virtualStop else currentPrice >= virtualStop
            if (hit) return AutoBotManageAction.Close("Trailing stop hit")
        }
        if (settings.trailingStop) {
            val lock50 = if (buy) entry + risk else entry - risk
            val tighter = { candidate: Double -> virtualStop == null || (if (buy) candidate > virtualStop else candidate < virtualStop) }
            if (profitR >= 2.0 && tighter(lock50)) return AutoBotManageAction.MoveVirtualStop(lock50, "Moved SL to lock +50% profit")
            if (profitR >= 1.0 && tighter(entry)) return AutoBotManageAction.MoveVirtualStop(entry, "Moved SL to Break-Even")
        }
        if (settings.closeAfter4h && nowMs - openedAtMs > 4 * 3_600_000L && profitR < 0.25) {
            return AutoBotManageAction.Close("Open > 4h with small/negative profit")
        }
        return AutoBotManageAction.Hold
    }

    /** Count of consecutive losing deals at the end of [profits] (oldest first). */
    fun trailingLossStreak(profits: List<Double>): Int = profits.asReversed().takeWhile { it < 0.0 }.count()

    fun utcDayKey(nowMs: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = nowMs }
        return "%04d-%02d-%02d".format(Locale.US, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }
}

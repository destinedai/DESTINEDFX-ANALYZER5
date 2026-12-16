package com.example.ui

import com.destinedfx.core.session.SessionEngine
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class MT5AnalyzerInsight(
    val trend: String = "NEUTRAL",
    val confidence: Int = 0,
    val reason: String = "Waiting for market candle data.",
    val support: Double? = null,
    val resistance: Double? = null,
    val stopLoss: Double? = null,
    val takeProfit: Double? = null,
    val higherTimeframe: String = "UNKNOWN",
    val lowerTimeframe: String = "UNKNOWN",
    val structure: String = "UNCONFIRMED",
    val marketState: String = "WAITING",
    val swingHigh: Double? = null,
    val swingLow: Double? = null,
    val ema20: Double? = null,
    val ema50: Double? = null,
    val rsi: Double? = null,
    val macd: Double? = null,
    val macdSignal: Double? = null,
    val atr: Double? = null,
    val session: String = SessionEngine.state(System.currentTimeMillis()).label
)

/**
 * Source-neutral, completed OHLC candle. Analyzer math never requires an MT5 session.
 */
data class AnalyzerBar(
    val timeframe: String,
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val complete: Boolean = true,
)

private data class MT5Structure(
    val direction: String,
    val structure: String,
    val marketState: String,
    val swingHigh: Double?,
    val swingLow: Double?,
    val atr: Double?
)

object MT5AnalyzerMath {
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1")

    fun analyze(
        livePrice: Double?,
        candles: List<AnalyzerBar>,
        selectedTimeframe: String = candles.firstOrNull()?.timeframe ?: "M15"
    ): MT5AnalyzerInsight {
        val price = livePrice?.takeIf { it.isFinite() && it > 0.0 }
            ?: return MT5AnalyzerInsight(reason = "Waiting for a fresh live market price.")

        val timeframe = selectedTimeframe.uppercase(Locale.ROOT)
            .takeIf { it in timeframes } ?: "M15"
        val symbolCandles = validCandles(candles)
        val lowerBars = symbolCandles.filter { it.timeframe.equals(timeframe, true) }
        val higherTf = nextHigherTimeframe(timeframe)
        val higherBars = symbolCandles.filter { it.timeframe.equals(higherTf, true) }
        val lower = structure(lowerBars)
        // A missing higher-timeframe series must never freeze the analyzer on "waiting".
        // Fall back to this timeframe's own structure and say so in the report.
        val htfFallback = higherBars.size < 21
        val higher = if (htfFallback) lower else structure(higherBars)

        val recent = lowerBars.takeLast(20)
        val support = recent.minOfOrNull { it.low }
        val resistance = recent.maxOfOrNull { it.high }
        val higherLabel = if (htfFallback) "$higherTf (own $timeframe bars) ${higher.direction}" else "$higherTf ${higher.direction}"
        val lowerLabel = "$timeframe ${lower.direction}"
        val marketState = when {
            lower.marketState == "RANGING" || higher.marketState == "RANGING" -> "RANGING"
            lower.marketState == "COOLING" || higher.marketState == "COOLING" -> "COOLING"
            higher.direction == "UNKNOWN" -> "WAITING FOR HTF"
            lower.direction != higher.direction -> "TRANSITION"
            lower.direction in setOf("UPTREND", "DOWNTREND") -> "TRENDING"
            else -> "TRANSITION"
        }

        if (lowerBars.size < 21) {
            return MT5AnalyzerInsight(
                reason = "Waiting for enough completed candles.",
                support = support,
                resistance = resistance,
                higherTimeframe = higherLabel,
                lowerTimeframe = lowerLabel,
                structure = lower.structure,
                marketState = marketState,
                swingHigh = lower.swingHigh,
                swingLow = lower.swingLow
            )
        }
        val closes = lowerBars.map { it.close }
        val ema20 = ema(closes, 20)
        val ema50 = ema(closes, 50)
        val rsi = rsi14(lowerBars)
            ?: return MT5AnalyzerInsight(reason = "Waiting for valid RSI data.",
                support = support, resistance = resistance, higherTimeframe = higherLabel,
                lowerTimeframe = lowerLabel, structure = lower.structure, marketState = marketState,
                swingHigh = lower.swingHigh, swingLow = lower.swingLow)
        val macdSeries = closes.indices.map { index ->
            val prefix = closes.take(index + 1)
            ema(prefix, 12) - ema(prefix, 26)
        }
        val macd = macdSeries.last()
        val macdSignal = ema(macdSeries, 9)
        val macdHistogram = macd - macdSignal
        val atr = atr14(lowerBars)
            ?: return MT5AnalyzerInsight(reason = "Waiting for valid volatility data.",
                support = support, resistance = resistance, higherTimeframe = higherLabel,
                lowerTimeframe = lowerLabel, structure = lower.structure, marketState = marketState,
                swingHigh = lower.swingHigh, swingLow = lower.swingLow)

        val last = lowerBars.last()
        val previous = lowerBars[lowerBars.lastIndex - 1]

        // Signed vote from real indicators only: EMA stack, RSI, MACD, structure and MTF.
        // No random number and no mock price enters this score.
        val emaVote = when {
            price > ema20 && ema20 > ema50 -> 2
            price < ema20 && ema20 < ema50 -> -2
            price >= ema20 -> 1
            else -> -1
        }
        val rsiVote = when {
            rsi >= 55.0 -> 1
            rsi <= 45.0 -> -1
            else -> 0
        }
        val macdVote = when {
            macdHistogram > 0.0 -> 1
            macdHistogram < 0.0 -> -1
            else -> 0
        }
        val lowerVote = when (lower.direction) {
            "UPTREND" -> 1
            "DOWNTREND" -> -1
            else -> 0
        }
        val higherVote = when (higher.direction) {
            "UPTREND" -> 1
            "DOWNTREND" -> -1
            else -> 0
        }
        val momentumVote = when {
            last.close > previous.close -> 1
            last.close < previous.close -> -1
            else -> 0
        }
        val score = emaVote + rsiVote + macdVote + lowerVote + higherVote + momentumVote
        val agreement = lowerVote + higherVote
        val candidate = when {
            score >= 3 -> "BUY"
            score <= -3 -> "SELL"
            else -> "NEUTRAL"
        }
        val rangingMarket = lower.marketState == "RANGING" || marketState == "RANGING"
        // A lower-timeframe idea against a real higher-timeframe trend is a wait, not a trade.
        val timeframeConflict = (candidate == "BUY" && higherVote < 0) || (candidate == "SELL" && higherVote > 0)
        val trend = when {
            candidate == "NEUTRAL" -> "NEUTRAL"
            rangingMarket -> "NEUTRAL"
            timeframeConflict -> "NEUTRAL"
            else -> candidate
        }

        // Confidence is always a real number, even for a rejected setup.
        // WAIT confidence is capped at 59% below. A WAIT with confidence > 59% therefore
        // means insight.trend was BUY/SELL but the plan had no entry price or no valid stop.
        // buildAnalyzerPlan names that exact blocker on screen (see planReason).
        val distance = (abs(price - ema20) / atr).coerceIn(0.0, 2.0)
        val rawConfidence = 40 + abs(score) * 5 + (distance * 3.0).roundToInt()
        val confidence = if (trend == "NEUTRAL") rawConfidence.coerceIn(20, 59) else rawConfidence.coerceIn(55, 92)
        val rsiText = String.format(Locale.US, "%.1f", rsi)
        val macdText = if (macdHistogram >= 0.0) "bullish" else "bearish"
        val trendText = when (lower.direction) {
            "UPTREND" -> "uptrend"
            "DOWNTREND" -> "downtrend"
            "RANGING" -> "range"
            "COOLING" -> "cooling"
            else -> "mixed swings"
        }
        val htfText = (if (htfFallback) "$timeframe own bars" else higherTf) +
            " " + higher.direction.lowercase(Locale.ROOT)
        val reason = when {
            trend == "BUY" -> "BUY: price above EMA20/EMA50, RSI $rsiText, MACD $macdText, $trendText, HTF $htfText (score +$score/8)."
            trend == "SELL" -> "SELL: price below EMA20/EMA50, RSI $rsiText, MACD $macdText, $trendText, HTF $htfText (score $score/8)."
            rangingMarket -> "NO TRADE — WAIT [BLOCKER: ranging market]: RSI $rsiText, MACD $macdText, score $score/8 (need +/-3). Market state RANGING on $timeframe or higher timeframe. No trade while ranging."
            timeframeConflict -> "NO TRADE — WAIT [BLOCKER: timeframe conflict]: $timeframe says ${candidate.lowercase(Locale.ROOT)} (score $score/8), higher timeframe says ${higher.direction.lowercase(Locale.ROOT)} (higher vote $higherVote). No trade until timeframes agree."
            else -> "NO TRADE — WAIT [BLOCKER: score below entry threshold]: score $score/8, need +/-3 (BUY >= +3, SELL <= -3). RSI $rsiText, MACD $macdText, $trendText, HTF $htfText."
        }

        val stop: Double?
        val target: Double?
        when (trend) {
            "BUY" -> {
                val structuralStop = lower.swingLow ?: support
                stop = minOf(structuralStop ?: (price - atr * 1.5), price - atr * 1.5)
                    .takeIf { it.isFinite() && it > 0.0 && it < price }
                val risk = stop?.let { price - it }
                target = risk?.let { price + it * 2.0 }?.takeIf { it.isFinite() }
            }
            "SELL" -> {
                val structuralStop = lower.swingHigh ?: resistance
                stop = maxOf(structuralStop ?: (price + atr * 1.5), price + atr * 1.5)
                    .takeIf { it.isFinite() && it > price }
                val risk = stop?.let { it - price }
                target = risk?.let { price - it * 2.0 }?.takeIf { it.isFinite() && it > 0.0 }
            }
            else -> {
                stop = null
                target = null
            }
        }
        return MT5AnalyzerInsight(
            trend = trend,
            confidence = confidence,
            reason = reason,
            support = support,
            resistance = resistance,
            stopLoss = stop,
            takeProfit = target,
            higherTimeframe = higherLabel,
            lowerTimeframe = lowerLabel,
            structure = lower.structure,
            marketState = marketState,
            swingHigh = lower.swingHigh,
            swingLow = lower.swingLow,
            ema20 = ema20,
            ema50 = ema50,
            rsi = rsi,
            macd = macd,
            macdSignal = macdSignal,
            atr = atr
        )
    }

    private fun ema(values: List<Double>, period: Int): Double {
        if (values.isEmpty()) return Double.NaN
        val alpha = 2.0 / (period.coerceAtLeast(1) + 1.0)
        var value = values.first()
        values.drop(1).forEach { item -> value = alpha * item + (1.0 - alpha) * value }
        return value
    }

    private fun validCandles(candles: List<AnalyzerBar>): List<AnalyzerBar> =
        candles.asSequence().filter {
            it.complete && it.timeframe.uppercase(Locale.ROOT) in timeframes &&
                it.timestampMs > 0L &&
                it.open.isFinite() && it.high.isFinite() && it.low.isFinite() && it.close.isFinite() &&
                it.open > 0.0 && it.low > 0.0 &&
                it.high >= maxOf(it.open, it.close, it.low) &&
                it.low <= minOf(it.open, it.close)
        }.distinctBy { "${it.timeframe}:${it.timestampMs}" }
            .sortedBy { it.timestampMs }.toList()

    private fun nextHigherTimeframe(timeframe: String): String = when (timeframe) {
        "M1" -> "M5"
        "M5" -> "M15"
        "M15" -> "H1"
        "M30" -> "H1"
        "H1" -> "H4"
        "H4" -> "D1"
        "D1" -> "D1"
        else -> "H1"
    }

    private fun structure(bars: List<AnalyzerBar>): MT5Structure {
        if (bars.size < 21) return MT5Structure("UNKNOWN", "UNCONFIRMED", "WAITING", null, null, null)
        val atr = atr14(bars)
        val recent = bars.takeLast(20)
        val range = recent.maxOf { it.high } - recent.minOf { it.low }
        val netMove = abs(recent.last().close - recent.first().open)
        val recentAtr = averageTrueRange(bars.takeLast(7))
        val previousAtr = averageTrueRange(bars.dropLast(7).takeLast(14))
        val cooling = recentAtr != null && previousAtr != null &&
            recentAtr < previousAtr * 0.70 && netMove < previousAtr * 2.0
        val ranging = atr != null && range < atr * 5.0 && netMove < atr * 2.5

        val swingHighs = mutableListOf<Double>()
        val swingLows = mutableListOf<Double>()
        for (i in 2 until bars.size - 2) {
            val current = bars[i]
            val neighbors = (i - 2..i + 2).filter { it != i }
            if (neighbors.all { current.high > bars[it].high }) swingHighs += current.high
            if (neighbors.all { current.low < bars[it].low }) swingLows += current.low
        }
        val lastHighs = swingHighs.takeLast(2)
        val lastLows = swingLows.takeLast(2)
        val higherHigh = lastHighs.size == 2 && lastHighs[1] > lastHighs[0]
        val lowerHigh = lastHighs.size == 2 && lastHighs[1] < lastHighs[0]
        val higherLow = lastLows.size == 2 && lastLows[1] > lastLows[0]
        val lowerLow = lastLows.size == 2 && lastLows[1] < lastLows[0]

        val direction = when {
            ranging -> "RANGING"
            cooling -> "COOLING"
            higherHigh && higherLow -> "UPTREND"
            lowerHigh && lowerLow -> "DOWNTREND"
            else -> "MIXED"
        }
        val detail = when {
            higherHigh && higherLow -> "HH + HL"
            lowerHigh && lowerLow -> "LH + LL"
            higherHigh && lowerLow -> "HH + LL"
            lowerHigh && higherLow -> "LH + HL"
            ranging -> "RANGE"
            cooling -> "COOLING"
            else -> "MIXED SWINGS"
        }
        val recentSwingHigh = swingHighs.lastOrNull()
        val recentSwingLow = swingLows.lastOrNull()
        val marketState = when {
            ranging -> "RANGING"
            cooling -> "COOLING"
            else -> direction
        }
        return MT5Structure(direction, detail, marketState, recentSwingHigh, recentSwingLow, atr)
    }

    private fun averageTrueRange(bars: List<AnalyzerBar>): Double? {
        if (bars.size < 3) return null
        val ranges = (1 until bars.size).map { i ->
            val current = bars[i]
            val previousClose = bars[i - 1].close
            maxOf(
                current.high - current.low,
                abs(current.high - previousClose),
                abs(current.low - previousClose)
            )
        }
        return ranges.average().takeIf { it.isFinite() && it > 0.0 }
    }

    private fun rsi14(bars: List<AnalyzerBar>): Double? {
        if (bars.size < 15) return null
        val changes = bars.takeLast(15).zipWithNext { a, b -> b.close - a.close }
        val gain = changes.sumOf { it.coerceAtLeast(0.0) } / 14.0
        val loss = changes.sumOf { (-it).coerceAtLeast(0.0) } / 14.0
        if (!gain.isFinite() || !loss.isFinite()) return null
        if (loss <= 0.0) return 100.0
        val rs = gain / loss
        return (100.0 - 100.0 / (1.0 + rs)).takeIf { it.isFinite() }
    }

    private fun atr14(bars: List<AnalyzerBar>): Double? {
        if (bars.size < 15) return null
        return averageTrueRange(bars.takeLast(15))
    }
}

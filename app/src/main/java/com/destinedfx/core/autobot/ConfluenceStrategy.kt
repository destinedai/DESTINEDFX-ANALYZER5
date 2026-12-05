package com.destinedfx.core.autobot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class SignalAction { BUY, SELL, WAIT }

data class ConfluenceSignal(
    val symbol: String,
    val action: SignalAction,
    val confidence: Int,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val reason: String,
    val atr: Double,
) {
    val side: TradeSide? get() = when (action) {
        SignalAction.BUY -> TradeSide.BUY
        SignalAction.SELL -> TradeSide.SELL
        SignalAction.WAIT -> null
    }
}

/**
 * EMA 20/50 trend + RSI 14 + MACD (12,26,9) + 30-bar support/resistance + candle pattern.
 *
 * BUY and SELL are scored by the exact same mirrored rules, so neither direction is favoured.
 * A side must have the EMA trend to score at all; a flat EMA spread is reported as WAIT.
 * Stops are 1.5 ATR and targets 3 ATR, a fixed 1:2 risk:reward.
 */
object ConfluenceStrategy {
    const val MIN_BARS = 60
    private const val SL_ATR = 1.5
    private const val TP_ATR = 3.0

    fun evaluate(symbol: String, bars: List<Bar>, quote: Quote? = null): ConfluenceSignal {
        val last = bars.lastOrNull()
        if (bars.size < MIN_BARS || last == null) {
            val px = quote?.mid ?: last?.close ?: 0.0
            return wait(symbol, px, 0.0, "Not enough candles (${bars.size}/$MIN_BARS)")
        }
        val closes = bars.map { it.close }
        val ema20 = ema(closes, 20)
        val ema50 = ema(closes, 50)
        val rsi = rsi(closes, 14)
        val macdLine = ema(closes, 12).zip(ema(closes, 26)) { a, b -> a - b }
        val macdSignal = ema(macdLine, 9)
        val hist = macdLine.zip(macdSignal) { a, b -> a - b }
        val atr = atr(bars, 14)
        val price = last.close

        if (atr <= 0.0) return wait(symbol, price, atr, "Flat market: zero volatility")

        val e20 = ema20.last()
        val e50 = ema50.last()
        val spreadAtr = abs(e20 - e50) / atr
        if (spreadAtr < 0.15) {
            return wait(symbol, price, atr, "Sideways: EMA20 and EMA50 flat (gap ${fmt(spreadAtr)} ATR)")
        }

        val window = bars.subList(bars.size - 31, bars.size - 1)
        val support = window.minOf { it.low }
        val resistance = window.maxOf { it.high }
        val prev = bars[bars.size - 2]

        val buy = score(
            trend = e20 > e50 && price > e50,
            slopeUp = ema20.last() > ema20[ema20.size - 6],
            histNow = hist.last(), histPrev = hist[hist.size - 2],
            rsi = rsi,
            breakout = price > resistance,
            bounce = last.low - support <= 0.5 * atr && last.close > last.open,
            intoWall = resistance - price in 0.0..(0.3 * atr),
            pattern = bullishPattern(prev, last),
        )
        val sell = score(
            trend = e20 < e50 && price < e50,
            slopeUp = ema20.last() < ema20[ema20.size - 6],
            histNow = -hist.last(), histPrev = -hist[hist.size - 2],
            rsi = 100.0 - rsi,
            breakout = price < support,
            bounce = resistance - last.high <= 0.5 * atr && last.close < last.open,
            intoWall = price - support in 0.0..(0.3 * atr),
            pattern = bearishPattern(prev, last),
        )

        val entryBuy = quote?.ask ?: price
        val entrySell = quote?.bid ?: price
        return when {
            buy.points > sell.points && buy.points > 0 -> ConfluenceSignal(
                symbol, SignalAction.BUY, buy.points.coerceAtMost(99), entryBuy,
                entryBuy - SL_ATR * atr, entryBuy + TP_ATR * atr, buy.reasons.joinToString(" + "), atr,
            )
            sell.points > buy.points && sell.points > 0 -> ConfluenceSignal(
                symbol, SignalAction.SELL, sell.points.coerceAtMost(99), entrySell,
                entrySell + SL_ATR * atr, entrySell - TP_ATR * atr, sell.reasons.joinToString(" + "), atr,
            )
            else -> wait(symbol, price, atr, "No trend agreement between EMA20/EMA50 and price")
        }
    }

    private class Score(val points: Int, val reasons: List<String>)

    private fun score(
        trend: Boolean, slopeUp: Boolean, histNow: Double, histPrev: Double, rsi: Double,
        breakout: Boolean, bounce: Boolean, intoWall: Boolean, pattern: String?,
    ): Score {
        if (!trend) return Score(0, emptyList())
        var p = 35
        val r = mutableListOf("EMA trend")
        if (slopeUp) { p += 10 }
        if (histNow > 0) {
            p += 15; r += "MACD momentum"
            if (histPrev <= 0) { p += 5; r[r.lastIndex] = "MACD cross" }
        }
        when {
            rsi > 80 -> { p -= 10; r += "RSI stretched" }
            rsi > 70 -> { p += 5; r += "RSI strong" }
            rsi >= 45 -> { p += 15; r += "RSI confirms" }
            rsi >= 30 -> { p += 10; r += "RSI pullback" }
        }
        if (bounce) { p += 15; r += "S/R bounce" } else if (breakout) { p += 10; r += "S/R breakout" }
        if (intoWall && !breakout) { p -= 10; r += "Near S/R wall" }
        if (pattern != null) { p += 10; r += pattern }
        return Score(max(0, p), r)
    }

    private fun bullishPattern(prev: Bar, cur: Bar): String? {
        val body = cur.close - cur.open
        val range = cur.high - cur.low
        if (range <= 0) return null
        if (prev.close < prev.open && cur.close > cur.open && cur.close >= prev.open && cur.open <= prev.close) return "Bullish engulfing"
        val lowerWick = min(cur.open, cur.close) - cur.low
        if (lowerWick >= 2 * abs(body) && lowerWick >= 0.5 * range) return "Hammer"
        if (body > 0 && body >= 0.6 * range) return "Strong bull candle"
        return null
    }

    private fun bearishPattern(prev: Bar, cur: Bar): String? {
        val body = cur.open - cur.close
        val range = cur.high - cur.low
        if (range <= 0) return null
        if (prev.close > prev.open && cur.close < cur.open && cur.close <= prev.open && cur.open >= prev.close) return "Bearish engulfing"
        val upperWick = cur.high - max(cur.open, cur.close)
        if (upperWick >= 2 * abs(body) && upperWick >= 0.5 * range) return "Shooting star"
        if (body > 0 && body >= 0.6 * range) return "Strong bear candle"
        return null
    }

    private fun wait(symbol: String, price: Double, atr: Double, reason: String) =
        ConfluenceSignal(symbol, SignalAction.WAIT, 0, price, price, price, reason, atr)

    fun ema(values: List<Double>, period: Int): List<Double> {
        if (values.isEmpty()) return emptyList()
        val k = 2.0 / (period + 1)
        val out = ArrayList<Double>(values.size)
        var prev = values.first()
        for (v in values) { prev = v * k + prev * (1 - k); out += prev }
        return out
    }

    fun rsi(closes: List<Double>, period: Int): Double {
        if (closes.size <= period) return 50.0
        var gain = 0.0
        var loss = 0.0
        for (i in 1..period) {
            val d = closes[i] - closes[i - 1]
            if (d >= 0) gain += d else loss -= d
        }
        gain /= period; loss /= period
        for (i in period + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            gain = (gain * (period - 1) + max(d, 0.0)) / period
            loss = (loss * (period - 1) + max(-d, 0.0)) / period
        }
        if (loss == 0.0) return if (gain == 0.0) 50.0 else 100.0
        return 100.0 - 100.0 / (1.0 + gain / loss)
    }

    fun atr(bars: List<Bar>, period: Int): Double {
        if (bars.size < 2) return 0.0
        val trs = (1 until bars.size).map { i ->
            val b = bars[i]; val pc = bars[i - 1].close
            max(b.high - b.low, max(abs(b.high - pc), abs(b.low - pc)))
        }
        return trs.takeLast(period).average()
    }

    private fun fmt(v: Double) = String.format(java.util.Locale.US, "%.2f", v)
}

package com.example

import com.example.ui.AnalyzerBar
import com.example.ui.MT5AnalyzerInsight
import com.example.ui.MT5AnalyzerMath
import com.example.ui.buildAnalyzerPlan
import org.junit.Assert.*
import org.junit.Test

class MT5AnalyzerMathTest {
    private val baseTime = 1_800_000_000_000L
    private val livePrice = 1.1600

    private fun bars(timeframe: String, step: Double, start: Double = 1.10): List<AnalyzerBar> =
        (0 until 60).map { i ->
            val wave = if (i == 59) 0.0040 else when (i % 6) {
                0 -> 0.0000
                1 -> 0.0020
                2 -> 0.0030
                3 -> 0.0010
                4 -> -0.0020
                else -> -0.0040
            }
            val close = start + i * step + wave
            val spacing = if (timeframe == "H1") 3_600_000L else 900_000L
            AnalyzerBar(
                timeframe, baseTime + i * spacing,
                close - 0.0002, close + 0.0004, close - 0.0004, close, true
            )
        }

    @Test fun missingLivePriceNeverCreatesDirectionalSignalOrTradeLevels() {
        val result = MT5AnalyzerMath.analyze(null, bars("M15", 0.001) + bars("H1", 0.001), "M15")
        assertEquals("NEUTRAL", result.trend)
        assertNull(result.stopLoss)
        assertNull(result.takeProfit)
    }

    @Test fun neutralWaitStillShowsReferenceLevelsFromAtr() {
        val insight = MT5AnalyzerInsight(
            trend = "NEUTRAL",
            confidence = 51,
            reason = "NO TRADE - WAIT [BLOCKER: score below entry threshold]",
            atr = 0.0010,
        )
        val plan = buildAnalyzerPlan(insight, "EURUSD", 1.06739)
        assertEquals("WAIT", plan.signal)
        assertEquals(1.06739, plan.entry!!, 0.000001)
        assertTrue(plan.stopLoss!! < plan.entry!!)
        assertTrue(plan.takeProfit1!! > plan.entry!!)
        assertTrue(plan.takeProfit2!! > plan.takeProfit1!!)
        assertNotEquals("—", plan.rewardRisk)
    }

    @Test fun btcReferenceLevelsStayNearCurrentPrice() {
        val insight = MT5AnalyzerInsight(
            trend = "NEUTRAL",
            confidence = 51,
            reason = "NO TRADE - WAIT [BLOCKER: score below entry threshold]",
            atr = 140.0,
        )
        val current = 14_000.00
        val plan = buildAnalyzerPlan(insight, "BTCUSD", current)
        assertEquals("WAIT", plan.signal)
        assertEquals(current, plan.entry!!, 0.000001)
        assertTrue(plan.stopLoss!! in 13_700.0..13_999.0)
        assertTrue(plan.takeProfit1!! in 14_001.0..14_300.0)
        assertTrue(plan.takeProfit2!! > plan.takeProfit1!!)
        assertNotEquals("—", plan.rewardRisk)
    }


    @Test fun levelsNeverBlankWhenAtrAndStructureAreMissing() {
        val insight = MT5AnalyzerInsight(
            trend = "NEUTRAL",
            confidence = 20,
            reason = "Waiting for enough completed candles.",
            atr = null,
        )
        val plan = buildAnalyzerPlan(insight, "VOLATILITY75", 1_234.56)
        assertEquals("WAIT", plan.signal)
        assertEquals("NEUTRAL", plan.bias)
        assertEquals(1_234.56, plan.entry!!, 0.000001)
        assertTrue(plan.stopLoss!! > 0.0)
        assertTrue(plan.stopLoss!! < plan.entry!!)
        assertTrue(plan.takeProfit1!! > plan.entry!!)
        assertTrue(plan.takeProfit2!! > plan.takeProfit1!!)
        assertEquals("1 : 2.0", plan.rewardRisk)
    }

    @Test fun directionalBiasIsReportedSeparatelyFromTradeSignal() {
        val insight = MT5AnalyzerInsight(
            trend = "SELL",
            confidence = 70,
            reason = "SELL setup",
            stopLoss = 1.1700,
            atr = 0.0010,
        )
        val plan = buildAnalyzerPlan(insight, "EURUSD", 1.1600)
        assertEquals("SELL", plan.signal)
        assertEquals("BEARISH", plan.bias)
        assertTrue(plan.stopLoss!! > plan.entry!!)
        assertTrue(plan.takeProfit1!! < plan.entry!!)
    }

    @Test fun insufficientMT5BarsRemainNeutral() {
        val result = MT5AnalyzerMath.analyze(
            livePrice, bars("M15", 0.001).take(10) + bars("H1", 0.001), "M15"
        )
        assertEquals("NEUTRAL", result.trend)
        assertNull(result.stopLoss)
        assertNull(result.takeProfit)
        assertNotNull(result.support)
        assertNotNull(result.resistance)
    }

    @Test fun verifiedMT5QuoteAndClosedCandlesCalculateStructureAndLevels() {
        val allBars = bars("M15", 0.001) + bars("H1", 0.001)
        val result = MT5AnalyzerMath.analyze(livePrice, allBars, "M15")
        assertEquals("UPTREND", result.higherTimeframe.substringAfter(" "))
        assertEquals("UPTREND", result.lowerTimeframe.substringAfter(" "))
        assertEquals("HH + HL", result.structure)
        assertEquals("TRENDING", result.marketState)
        assertEquals("BUY", result.trend)
        assertTrue(result.confidence in 50..92)
        assertFalse(result.session.isBlank())
        assertNotNull(result.swingHigh)
        assertNotNull(result.swingLow)
        assertNotNull(result.support)
        assertNotNull(result.resistance)
        assertTrue(result.support!! <= result.resistance!!)
        assertTrue(result.stopLoss!! < livePrice)
        assertTrue(result.takeProfit!! > livePrice)
    }

    @Test fun conflictingHigherAndLowerTimeframesRemainNeutral() {
        val allBars = bars("M15", 0.001) + bars("H1", -0.001, start = 1.22)
        val result = MT5AnalyzerMath.analyze(livePrice, allBars, "M15")
        assertEquals("DOWNTREND", result.higherTimeframe.substringAfter(" "))
        assertEquals("NEUTRAL", result.trend)
        assertEquals("TRANSITION", result.marketState)
        assertNull(result.stopLoss)
        assertNull(result.takeProfit)
    }

    @Test fun rangingMarketIsReportedInsteadOfInventingDirection() {
        val flat = bars("M15", 0.0) + bars("H1", 0.0)
        val result = MT5AnalyzerMath.analyze(livePrice, flat, "M15")
        assertEquals("RANGING", result.marketState)
        assertEquals("NEUTRAL", result.trend)
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int): Long =
        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            clear(); set(year, month - 1, day, hour, 30, 0)
        }.timeInMillis

    @Test fun sessionBadgeNamesAllFourFxSessionsFromUtcClock() {
        // 2026-12-07 is a Monday.
        assertEquals("Sydney + Tokyo", com.example.ui.analyzerSession(utc(2026, 12, 7, 2), "EURUSD"))
        assertEquals("Tokyo + London", com.example.ui.analyzerSession(utc(2026, 12, 7, 8), "EURUSD"))
        assertEquals("London + New York", com.example.ui.analyzerSession(utc(2026, 12, 7, 13), "EURUSD"))
        assertEquals("New York", com.example.ui.analyzerSession(utc(2026, 12, 7, 18), "EURUSD"))
        assertEquals("Sydney", com.example.ui.analyzerSession(utc(2026, 12, 7, 22), "EURUSD"))
    }

    @Test fun weekendShowsFxClosedButCryptoStaysLive() {
        // 2026-12-06 is a Sunday before the 21:00 UTC reopen.
        assertEquals("Closed (weekend)", com.example.ui.analyzerSession(utc(2026, 12, 6, 14), "XAUUSD"))
        assertEquals("Crypto 24/7", com.example.ui.analyzerSession(utc(2026, 12, 6, 14), "BTCUSD"))
        assertEquals("Sydney", com.example.ui.analyzerSession(utc(2026, 12, 6, 21), "EURUSD"))
    }
}

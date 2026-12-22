package com.example

import com.example.ui.AnalyzerBar
import com.example.ui.MT5AnalyzerInsight
import com.example.ui.MT5AnalyzerMath
import com.example.ui.buildAnalyzerPlan
import org.junit.Assert.*
import org.junit.Test

class MT5AnalyzerMathTest {
    private val baseTime = 1_800_000_000_000L

    private fun zigzag(
        timeframe: String,
        start: Double,
        step: Double,
        count: Int = 72,
    ): MutableList<AnalyzerBar> {
        val result = mutableListOf<AnalyzerBar>()
        val spacing = if (timeframe == "H1") 3_600_000L else 900_000L
        val offsets = doubleArrayOf(0.0, 0.8, 1.6, 2.4, 1.6, 0.8, 0.0, -0.8)
        for (i in 0 until count) {
            val base = start + (i / 8) * step * 2.0
            val price = base + offsets[i % 8] * step
            result += AnalyzerBar(
                timeframe,
                baseTime + i * spacing,
                price,
                price + kotlin.math.abs(step) * 0.25,
                price - kotlin.math.abs(step) * 0.25,
                price,
                true,
            )
        }
        return result
    }

    private fun bullishSetup(start: Double, step: Double, count: Int = 72): List<AnalyzerBar> {
        val bars = zigzag("M15", start, step, count)
        val last = bars.last().close
        val obHigh = last
        val obLow = last - step
        bars += AnalyzerBar("M15", baseTime + count * 900_000L, obHigh, obHigh, obLow, obLow, true)
        val bull1Open = obLow + step * 0.2
        val bull1Close = obHigh + step * 2.2
        bars += AnalyzerBar("M15", baseTime + (count + 1) * 900_000L, bull1Open, bull1Close + step * 0.3, bull1Open - step * 0.1, bull1Close, true)
        val bull2Open = bull1Close + step * 0.1
        val bull2Close = bull1Close + step * 1.8
        bars += AnalyzerBar("M15", baseTime + (count + 2) * 900_000L, bull2Open, bull2Close + step * 0.2, bull2Open - step * 0.1, bull2Close, true)
        val pullOpen = bull2Close
        val pullClose = bull1Close + step * 0.2
        bars += AnalyzerBar("M15", baseTime + (count + 3) * 900_000L, pullOpen, pullOpen + step * 0.1, pullClose - step * 0.1, pullClose, true)
        return bars
    }

    @Test
    fun missingLivePriceNeverCreatesDirectionalSignalOrTradeLevels() {
        val result = MT5AnalyzerMath.analyze(null, bullishSetup(1.100, 0.002) + zigzag("H1", 1.100, 0.004), "M15")
        assertEquals("NEUTRAL", result.trend)
        assertNull(result.stopLoss)
        assertNull(result.takeProfit)
    }

    @Test
    fun insufficientBarsRemainNeutral() {
        val result = MT5AnalyzerMath.analyze(
            1.110, zigzag("M15", 1.100, 0.002, 20) + zigzag("H1", 1.100, 0.004), "M15"
        )
        assertEquals("NEUTRAL", result.trend)
        assertNull(result.entry)
        assertNotNull(result.support)
        assertNotNull(result.resistance)
    }

    @Test
    fun bullishSmcSetupProducesStructuralEntryStopAndTargets() {
        val lower = bullishSetup(1.100, 0.002)
        val allBars = lower + zigzag("H1", 1.100, 0.004)
        val price = lower.last().close
        val insight = MT5AnalyzerMath.analyze(price, allBars, "M15")
        assertEquals("BUY", insight.trend)
        assertEquals("BULLISH", insight.bias)
        assertTrue(insight.htfStructure.contains("HH") || insight.htfStructure.contains("HL"))
        assertTrue(insight.ltfConfirmation.contains("BOS") || insight.ltfConfirmation.contains("CHoCH") || insight.ltfConfirmation.contains("sweep"))
        assertTrue(insight.poi.contains("FVG") || insight.poi.contains("Order Block"))
        assertNotNull(insight.poiTop)
        assertNotNull(insight.poiBottom)
        assertNotNull(insight.entry)
        assertNotNull(insight.stopLoss)
        assertNotNull(insight.takeProfit1)
        assertNotNull(insight.takeProfit2)
        assertTrue(insight.stopLoss!! < insight.entry!!)
        assertTrue(insight.entry!! < insight.takeProfit1!!)
        assertTrue(insight.takeProfit1!! < insight.takeProfit2!!)
        assertTrue(insight.riskReward!! >= 2.0)
        assertTrue(insight.reason.startsWith("BUY:"))
        assertTrue(insight.narrative.any { it.startsWith("Liquidity:") })
    }

    @Test
    fun planShowsExactReferenceLevelsOnWait() {
        val wait = MT5AnalyzerInsight(trend = "NEUTRAL", confidence = 41, reason = "WAIT: HTF has no clear direction.", bias = "BULLISH", entry = 1.06739, stopLoss = 1.06639, takeProfit1 = 1.06939, takeProfit2 = 1.07039, riskReward = 3.0)
        val plan = buildAnalyzerPlan(wait, "EURUSD", 1.06739)
        assertEquals("BUY", plan.signal)
        assertEquals(1.06739, plan.entry!!, 0.000001)
        assertEquals(1.06639, plan.stopLoss!!, 0.000001)
        assertEquals(1.06939, plan.takeProfit1!!, 0.000001)
        assertEquals(1.07039, plan.takeProfit2!!, 0.000001)
        assertEquals("1 : 3.0", plan.rewardRisk)
        assertEquals("WAIT: HTF has no clear direction.", plan.planReason)
    }

    @Test
    fun planAcceptsAValidSmcInsight() {
        val insight = MT5AnalyzerInsight(
            trend = "BUY",
            confidence = 84,
            reason = "BUY: HTF bullish, LTF BOS, FVG retest.",
            entry = 1.1600,
            stopLoss = 1.1570,
            takeProfit1 = 1.1660,
            takeProfit2 = 1.1690,
            riskReward = 3.0,
            bias = "BULLISH",
            htfStructure = "HH + HL",
            ltfConfirmation = "Bullish BOS",
            liquidityTaken = "Sell-side liquidity swept below 1.1580",
            poi = "Bullish FVG 1.1585–1.1600",
            poiTop = 1.1600,
            poiBottom = 1.1585,
            premiumDiscount = "DISCOUNT",
            ote = "OTE LONG",
            killzone = "London killzone",
            narrative = listOf("Bias: BULLISH"),
        )
        val plan = buildAnalyzerPlan(insight, "EURUSD", 1.1600)
        assertEquals("BUY", plan.signal)
        assertEquals(1.1600, plan.entry!!, 0.000001)
        assertEquals("1 : 3.0", plan.rewardRisk)
        assertEquals("Bullish FVG 1.1585–1.1600", plan.poi)
        assertEquals(1.1600, plan.poiTop!!, 0.000001)
    }

    @Test
    fun conflictingHigherAndLowerTimeframesRemainNeutral() {
        val lower = bullishSetup(1.100, 0.002)
        val higher = zigzag("H1", 1.300, -0.004)
        val result = MT5AnalyzerMath.analyze(lower.last().close, lower + higher, "M15")
        assertEquals("NEUTRAL", result.trend)
        assertEquals("BEARISH", result.bias)
        assertNotNull(result.entry)
        assertTrue(result.stopLoss!! > result.entry!!)
        assertTrue(result.entry!! > result.takeProfit1!!)
    }

    @Test
    fun rangingMarketIsReportedInsteadOfInventingDirection() {
        val flat = zigzag("M15", 1.100, 0.0) + zigzag("H1", 1.100, 0.0)
        val result = MT5AnalyzerMath.analyze(1.100, flat, "M15")
        assertEquals("RANGING", result.marketState)
        assertEquals("NEUTRAL", result.trend)
    }

    @Test
    fun accuracyOnBtcXauAndVolatilityKeepsLevelsInsideStructure() {
        val cases = listOf(
            Triple("BTCUSD", 100_000.0, 25.0),
            Triple("XAUUSD", 2_400.0, 0.60),
            Triple("VOLATILITY75", 1_200.0, 0.30),
            Triple("EURUSD", 1.1000, 0.0002),
            Triple("GBPUSD", 1.2700, 0.0002),
        )
        cases.forEach { (symbol, start, step) ->
            val lower = bullishSetup(start, step)
            val higher = zigzag("H1", start, step * 2.0)
            val lastClose = lower.last().close
            val insight = MT5AnalyzerMath.analyze(lastClose, lower + higher, "M15")
            assertEquals("$symbol should produce a BUY", "BUY", insight.trend)
            val entry = insight.entry!!
            val stop = insight.stopLoss!!
            val tp1 = insight.takeProfit1!!
            val tp2 = insight.takeProfit2!!
            assertTrue("$symbol stop must sit below entry", stop < entry)
            assertTrue("$symbol TP1 must sit above entry", entry < tp1)
            assertTrue("$symbol TP2 must sit above TP1", tp1 < tp2)
            assertTrue("$symbol R:R must be at least 2", insight.riskReward!! >= 2.0)
            assertTrue("$symbol POI must contain the entry", entry in insight.poiBottom!!..insight.poiTop!!)
        }
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int): Long =
        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            clear(); set(year, month - 1, day, hour, 30, 0)
        }.timeInMillis

    @Test
    fun sessionBadgeNamesAllFourFxSessionsFromUtcClock() {
        assertEquals("Sydney + Tokyo", com.example.ui.analyzerSession(utc(2026, 12, 7, 2), "EURUSD"))
        assertEquals("Tokyo + London", com.example.ui.analyzerSession(utc(2026, 12, 7, 8), "EURUSD"))
        assertEquals("London + New York", com.example.ui.analyzerSession(utc(2026, 12, 7, 13), "EURUSD"))
        assertEquals("New York", com.example.ui.analyzerSession(utc(2026, 12, 7, 18), "EURUSD"))
        assertEquals("Sydney", com.example.ui.analyzerSession(utc(2026, 12, 7, 22), "EURUSD"))
    }

    @Test
    fun weekendShowsFxClosedButCryptoStaysLive() {
        assertEquals("Closed (weekend)", com.example.ui.analyzerSession(utc(2026, 12, 6, 14), "XAUUSD"))
        assertEquals("Crypto 24/7", com.example.ui.analyzerSession(utc(2026, 12, 6, 14), "BTCUSD"))
        assertEquals("Sydney", com.example.ui.analyzerSession(utc(2026, 12, 6, 21), "EURUSD"))
    }
}

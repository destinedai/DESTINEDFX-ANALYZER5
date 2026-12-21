package com.example

import com.example.ui.MT5AnalyzerInsight
import com.example.ui.MT5AnalyzerMath
import com.example.ui.buildAnalyzerPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StrategyConfidenceTest {
    private fun insight(trend: String, confidence: Int, ranging: Boolean = false) = MT5AnalyzerInsight(
        trend = trend, confidence = confidence,
        entry = 100.0, stopLoss = 99.0, takeProfit1 = 102.0, takeProfit2 = 103.0,
        riskReward = 3.0, liquidityTaken = "Sell-side sweep", poi = "Bullish FVG",
        orderBlockTop = 100.5, fvgTop = 100.4, premiumDiscount = "DISCOUNT",
        ote = "OTE LONG", killzone = "LONDON KILLZONE",
        marketState = if (ranging) "RANGING" else "TRENDING",
        structure = if (ranging) "RANGING" else "HH HL",
    )

    @Test fun eightyPercentValidSetupIsBuyNotWait() {
        val plan = buildAnalyzerPlan(insight("BUY", 80), "XAUUSD", 100.0, "SMC")
        assertEquals("BUY", plan.signal)
        assertTrue(plan.confidence >= 70)
    }

    @Test fun waitShowsBiasLeanConfidenceNotCap() {
        val plan = buildAnalyzerPlan(insight("NEUTRAL", 80), "XAUUSD", 100.0, "SMC")
        assertEquals("WAIT", plan.signal)
        assertTrue(plan.confidence > 59)
    }

    @Test fun eachStrategyScoresByItsOwnRules() {
        val scores = listOf("SMC", "ICT", "Order Blocks", "Liquidity", "Supply & Demand")
            .map { MT5AnalyzerMath.strategyConfidence(it, insight("BUY", 70)) }
        assertTrue(scores.toSet().size >= 3)
    }

    @Test fun rangingLowersTrendStrategyConfidence() {
        val trending = MT5AnalyzerMath.strategyConfidence("SMC", insight("BUY", 70, ranging = false))
        val ranging = MT5AnalyzerMath.strategyConfidence("SMC", insight("BUY", 70, ranging = true))
        assertTrue(ranging < trending)
    }
}

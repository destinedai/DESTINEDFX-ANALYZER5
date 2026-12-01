package com.example.data.market

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketEngineClientTest {
    private fun marketFrame(ageMs: Long = 120L): JSONObject {
        val candle = JSONObject()
            .put("timestamp_ms", 1_800_000_000_000L)
            .put("open", 1.1000).put("high", 1.1010)
            .put("low", 1.0990).put("close", 1.1005)
            .put("volume", 0.0).put("complete", false)
        return JSONObject()
            .put("type", "market")
            .put("symbol", "EURUSD")
            .put("timeframe", "M15")
            .put("status", "LIVE")
            .put("source_hidden", true)
            .put("bid", 1.1004).put("ask", 1.1006)
            .put("mid", 1.1005).put("mark_price", 1.1005)
            .put("spread", 0.0002)
            .put("timestamp_ms", 1_800_000_000_000L)
            .put("age_ms", ageMs)
            .put("tick_size", 0.00001)
            .put("broker_synced", true)
            .put("candles", JSONArray().put(candle))
    }

    @Test
    fun acceptsFreshSourceHiddenServerSnapshot() {
        val snapshot = parseMarketEngineSnapshot(marketFrame(), observedAtMs = 1_800_000_000_100L)
        assertNotNull(snapshot)
        assertEquals("EURUSD", snapshot!!.symbol)
        assertEquals("M15", snapshot.timeframe)
        assertEquals(1.1005, snapshot.mid, 0.0000001)
        assertTrue(snapshot.brokerSynced)
        assertEquals(snapshot.mid, snapshot.candles.last().close, 0.0000001)
        assertTrue(snapshot.isLive)
    }

    @Test
    fun rejectsStaleOrUnhiddenMarketSnapshots() {
        assertNull(parseMarketEngineSnapshot(marketFrame(ageMs = 1_501L)))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("source_hidden", false)))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("status", "STALE")))
    }

    @Test
    fun marketSnapshotParserAcceptsM1AndM30() {
        listOf("M1", "M30").forEach { timeframe ->
            val snapshot = parseMarketEngineSnapshot(
                marketFrame().put("timeframe", timeframe),
                observedAtMs = 1_800_000_000_100L
            )
            assertNotNull("Expected $timeframe snapshot", snapshot)
            assertEquals(timeframe, snapshot!!.timeframe)
        }
    }

    @Test
    fun marketVerdictParserAcceptsM1AndM30() {
        listOf("M1", "M30").forEach { timeframe ->
            val json = JSONObject()
                .put("symbol", "EURUSD").put("timeframe", timeframe)
                .put("direction", "WAIT").put("price_used", 1.1)
                .put("chart_price", 1.1).put("tick_age_ms", 250L)
            val verdict = parseMarketEngineVerdict(json)
            assertNotNull("Expected $timeframe verdict", verdict)
            assertEquals(timeframe, verdict!!.timeframe)
        }
    }

    @Test
    fun verdictParserKeepsPriceUsedAndChartPriceBoundTogether() {
        val json = JSONObject()
            .put("symbol", "EURUSD").put("timeframe", "M15")
            .put("direction", "LONG").put("state", "CANDIDATE")
            .put("confidence_score", 0).put("entry", 1.1006)
            .put("stop_loss", 1.0990).put("take_profit", 1.1038)
            .put("reward_to_risk", 2.0).put("take_profit_2", 1.1054).put("reason", "Closed-candle breakout")
            .put("evidence", JSONArray().put("BOS_UP_CLOSED_CANDLE"))
            .put("price_used", 1.1005).put("chart_price", 1.1005)
            .put("timestamp_ms", 1_800_000_000_000L)
            .put("analyzed_at_ms", 1_800_000_000_150L)
            .put("tick_age_ms", 150L).put("executable", false)
        val verdict = parseMarketEngineVerdict(json)
        assertNotNull(verdict)
        assertEquals(verdict!!.priceUsed, verdict.chartPrice, 0.0)
        assertEquals(1.1054, verdict.takeProfit2!!, 0.0000001)
        assertEquals("LONG", verdict.direction)
        assertEquals(0, verdict.confidenceScore)
        assertFalse(verdict.executable)
        assertEquals(150L, verdict.tickAgeMs)
    }

    @Test
    fun verdictParserRejectsStaleAnalysisPrice() {
        val json = JSONObject()
            .put("symbol", "EURUSD").put("timeframe", "M15")
            .put("direction", "WAIT").put("price_used", 1.1)
            .put("chart_price", 1.1).put("tick_age_ms", 2_000L)
        assertNotNull("A verdict at the 2-second freshness boundary remains valid", parseMarketEngineVerdict(json))
        assertNull(parseMarketEngineVerdict(json.put("tick_age_ms", 2_001L)))
    }
}

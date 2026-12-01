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
        val timestampMs = System.currentTimeMillis() - ageMs
        val candle = JSONObject()
            .put("timestamp_ms", timestampMs)
            .put("open", 1.1000).put("high", 1.1010)
            .put("low", 1.0990).put("close", 1.1005)
            .put("volume", 0.0).put("complete", false)
        return JSONObject()
            .put("type", "market")
            .put("symbol", "EURUSD")
            .put("timeframe", "M15")
            .put("status", "LIVE")
            .put("source_hidden", true)
            .put("source", "BIQUOTE").put("quote_id", "a".repeat(64))
            .put("bid", 1.1004).put("ask", 1.1006)
            .put("mid", 1.1005).put("mark_price", 1.1005)
            .put("spread", 0.0002)
            .put("timestamp_ms", timestampMs)
            .put("age_ms", ageMs)
            .put("tick_size", 0.00001)
            .put("candles", JSONArray().put(candle))
    }

    @Test
    fun acceptsFreshSourceHiddenServerSnapshot() {
        val snapshot = parseMarketEngineSnapshot(marketFrame(), observedAtMs = System.currentTimeMillis())
        assertNotNull(snapshot)
        assertEquals("EURUSD", snapshot!!.symbol)
        assertEquals("M15", snapshot.timeframe)
        assertEquals("BIQUOTE", snapshot.source)
        assertEquals("a".repeat(64), snapshot.quoteId)
        assertEquals(1.1005, snapshot.mid, 0.0000001)
        assertEquals(snapshot.mid, snapshot.candles.last().close, 0.0000001)
        assertTrue(snapshot.isLive)
    }

    @Test
    fun rejectsStaleOrUnhiddenMarketSnapshots() {
        assertNotNull("Five seconds is inclusive", parseMarketEngineSnapshot(marketFrame(ageMs = 5_000L)))
        assertNull(parseMarketEngineSnapshot(marketFrame(ageMs = 5_001L)))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("source", "MT5_TERMINAL")))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("quote_id", "invalid")))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("source_hidden", false)))
        assertNull(parseMarketEngineSnapshot(marketFrame().put("status", "STALE")))
    }

    @Test
    fun marketSnapshotParserAcceptsM1AndM30() {
        listOf("M1", "M2", "M30").forEach { timeframe ->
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
        listOf("M1", "M2", "M30").forEach { timeframe ->
            val json = JSONObject()
                .put("symbol", "EURUSD").put("timeframe", timeframe)
                .put("direction", "WAIT").put("price_used", 1.1)
                .put("chart_price", 1.1).put("tick_age_ms", 250L)
                .put("timestamp_ms", System.currentTimeMillis())
                .put("quote_source", "BIQUOTE").put("quote_id", "b".repeat(64))
                .put("strategy_id", "smc-confluence-1.0.0")
            val verdict = parseMarketEngineVerdict(json)
            assertNotNull("Expected $timeframe verdict", verdict)
            assertEquals(timeframe, verdict!!.timeframe)
        }
    }

    @Test
    fun snapshotAndVerdictParsersAcceptEveryApprovedPairAndRejectRemovedSymbols() {
        val symbols = listOf(
            "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
            "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
            "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
            "XAUUSD", "XAGUSD",
            "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
        )
        symbols.forEach { symbol ->
            assertNotNull("Snapshot parser rejected $symbol", parseMarketEngineSnapshot(marketFrame().put("symbol", symbol)))
            val verdict = JSONObject()
                .put("symbol", symbol).put("timeframe", "M15")
                .put("direction", "WAIT").put("price_used", 1.1).put("chart_price", 1.1)
                .put("tick_age_ms", 120L).put("timestamp_ms", System.currentTimeMillis())
                .put("quote_source", "BIQUOTE").put("quote_id", "e".repeat(64))
                .put("strategy_id", "smc-confluence-1.0.0")
            assertNotNull("Verdict parser rejected $symbol", parseMarketEngineVerdict(verdict))
        }
        assertNull(parseMarketEngineSnapshot(marketFrame().put("symbol", "US30")))
        assertNull(parseMarketEngineVerdict(JSONObject().put("symbol", "US30").put("timeframe", "M15")))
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
            .put("quote_source", "BIQUOTE").put("quote_id", "c".repeat(64))
            .put("strategy_id", "smc-confluence-1.0.0")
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
        assertEquals("c".repeat(64), verdict.quoteId)
        assertEquals("smc-confluence-1.0.0", verdict.strategyId)
    }

    @Test
    fun verdictParserRejectsStaleAnalysisPrice() {
        val json = JSONObject()
            .put("symbol", "EURUSD").put("timeframe", "M15")
            .put("direction", "WAIT").put("price_used", 1.1)
            .put("chart_price", 1.1).put("tick_age_ms", 5_000L)
            .put("timestamp_ms", 1_800_000_000_000L)
            .put("quote_source", "BIQUOTE").put("quote_id", "d".repeat(64))
            .put("strategy_id", "smc-confluence-1.0.0")
        assertNotNull("A verdict at the 5-second freshness boundary remains valid", parseMarketEngineVerdict(json))
        assertNull(parseMarketEngineVerdict(json.put("tick_age_ms", 5_001L)))
    }
}

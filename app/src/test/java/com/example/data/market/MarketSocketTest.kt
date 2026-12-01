package com.example.data.market

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class MarketSocketTest {
    @Test
    fun acceptsQuoteThroughFiveSecondsAndRejectsOlderQuote() {
        val now = 1_800_000_000_000L
        val base = JSONObject().put("symbol", "EURUSD").put("bid", 1.10001)
            .put("ask", 1.10003).put("timestamp_ms", now - 1_500L)
        assertNotNull(parseBiquoteTick(base, now))
        assertNotNull(parseBiquoteTick(JSONObject(base.toString()).put("timestamp_ms", now - 5_000L), now))
        assertNull(parseBiquoteTick(base.put("timestamp_ms", now - 5_001L), now))
    }

    @Test
    fun parsesIsoTimestampAndKeepsExactFourFieldQuote() {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val stamp = format.parse("2027-01-15T08:00:00.123Z")!!.time
        val quote = parseBiquoteTick(
            JSONObject().put("name", "EURUSD").put("bid", 1.1).put("ask", 1.1001)
                .put("timestamp", "2027-01-15T08:00:00.1234567Z"),
            stamp + 1_500L
        )
        assertNotNull(quote)
        assertEquals("EURUSD", quote!!.symbol)
        assertEquals(stamp, quote.timestampMs)
    }

    @Test
    fun acceptsOnlyTheExactApprovedForexMetalAndCryptoSymbols() {
        val now = System.currentTimeMillis()
        val expected = listOf(
            "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
            "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
            "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
            "XAUUSD", "XAGUSD",
            "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
        )
        assertEquals(expected, BIQUOTE_SYMBOLS)
        assertEquals(31, BIQUOTE_SYMBOLS.size)
        expected.forEach { symbol ->
            assertNotNull(
                "ByQuote tick parser rejected $symbol",
                parseBiquoteTick(
                    JSONObject().put("symbol", symbol).put("bid", 1.0)
                        .put("ask", 1.0001).put("timestamp_ms", now), now
                )
            )
        }
        assertNull(parseBiquoteTick(
            JSONObject().put("symbol", "US30").put("bid", 39000.0).put("ask", 39001.0)
                .put("timestamp_ms", now), now
        ))
    }

    @Test
    fun cryptoRemainsAvailableWhenForexSessionIsClosed() {
        val now = System.currentTimeMillis()
        val crypto = JSONObject().put("symbol", "BTCUSD").put("bid", 65000.0)
            .put("ask", 65001.0).put("timestamp_ms", now).put("marketState", "closed")
        assertNotNull(parseBiquoteTick(crypto, now))
        val forex = JSONObject().put("symbol", "EURUSD").put("bid", 1.1)
            .put("ask", 1.1001).put("timestamp_ms", now).put("marketState", "closed")
        assertNull(parseBiquoteTick(forex, now))
    }

    @Test
    fun analyzerVerdictParserAcceptsCryptoAndRejectsRemovedUs30ForM15AndM30() {
        for (symbol in listOf("BTCUSD")) {
            for (timeframe in listOf("M15", "M30")) {
                val parsed = parseMarketEngineVerdict(
                    JSONObject()
                        .put("symbol", symbol)
                        .put("timeframe", timeframe)
                        .put("direction", "WAIT")
                        .put("price_used", 65000.0)
                        .put("chart_price", 65000.0)
                        .put("tick_age_ms", 0)
                        .put("timestamp_ms", 1_800_000_000_000L)
                        .put("quote_source", "BIQUOTE")
                        .put("quote_id", "a".repeat(64))
                        .put("strategy_id", "smc-confluence-1.0.0")
                )
                assertNotNull("$symbol $timeframe must be accepted", parsed)
                assertEquals(symbol, parsed!!.symbol)
                assertEquals(timeframe, parsed.timeframe)
            }
        }
        for (timeframe in listOf("M15", "M30")) {
            val removed = parseMarketEngineVerdict(
                JSONObject().put("symbol", "US30").put("timeframe", timeframe)
                    .put("direction", "WAIT").put("price_used", 39000.0)
                    .put("chart_price", 39000.0).put("tick_age_ms", 0)
                    .put("timestamp_ms", 1_800_000_000_000L)
                    .put("quote_source", "BIQUOTE").put("quote_id", "b".repeat(64))
                    .put("strategy_id", "smc-confluence-1.0.0")
            )
            assertNull("US30 $timeframe must be rejected", removed)
        }
    }

    @Test
    fun rejectsInvalidAndClosedMarketQuotes() {
        val now = System.currentTimeMillis()
        val valid = JSONObject().put("symbol", "GBPUSD").put("bid", 1.25)
            .put("ask", 1.2501).put("timestamp_ms", now)
        assertNull(parseBiquoteTick(JSONObject(valid.toString()).put("ask", 1.0), now))
        assertNull(parseBiquoteTick(JSONObject(valid.toString()).put("marketState", "closed"), now))
        assertNull(parseBiquoteTick(JSONObject(valid.toString()).put("stale", true), now))
    }
}

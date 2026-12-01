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
    fun acceptsRequestedForexMetalCryptoAndIndexSymbols() {
        val now = System.currentTimeMillis()
        val quote = parseBiquoteTick(
            JSONObject().put("symbol", "XAUUSD").put("bid", 4300.10)
                .put("ask", 4300.20).put("timestamp_ms", now), now
        )
        assertNotNull(quote)
        assertEquals("XAUUSD", quote!!.symbol)
        assertEquals(56, BIQUOTE_SYMBOLS.size)
        assertNotNull(parseBiquoteTick(
            JSONObject().put("symbol", "BTCUSD").put("bid", 65000.0).put("ask", 65001.0)
                .put("timestamp_ms", now), now
        ))
        assertNotNull(parseBiquoteTick(
            JSONObject().put("symbol", "US30").put("bid", 39000.0).put("ask", 39001.0)
                .put("timestamp_ms", now), now
        ))
    }

    @Test
    fun analyzerVerdictParserAcceptsBtcAndUs30ForM15AndM30() {
        for (symbol in listOf("BTCUSD", "US30")) {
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

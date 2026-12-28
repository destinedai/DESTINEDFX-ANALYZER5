package com.example

import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.ui.bot.BOT_LIVE_CONFIRM_PHRASE
import com.example.ui.bot.BotCandleUi
import com.example.ui.bot.botStartNeedsLiveConfirm
import com.example.ui.bot.selectBotChartCandles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotDashboardLaneBTest {
    private fun candle(symbol: String, tf: String, ts: Long, close: Double) =
        BotCandleUi(symbol, tf, ts, close - 1.0, close + 2.0, close - 2.0, close)

    @Test
    fun chartCandlesAreRealSymbolTimeframeBarsOldestFirstCapped() {
        val rows = (1..80).map { candle("BTCUSD", "M15", it * 900_000L, 100.0 + it) } +
            listOf(candle("BTCUSD", "H1", 1L, 50.0), candle("XAUUSD", "M15", 1L, 60.0))
        val selected = selectBotChartCandles(rows, "btcusd", "M15")
        assertEquals(60, selected.size)
        assertTrue(selected.all { it.symbol == "BTCUSD" && it.timeframe == "M15" })
        assertEquals(selected.map { it.timestampMs }.sorted(), selected.map { it.timestampMs })
        // No bars for the symbol: empty (waiting state), never invented.
        assertTrue(selectBotChartCandles(rows, "EURUSD", "M15").isEmpty())
        // Preferred timeframe absent: falls back to a timeframe that exists.
        assertEquals("H1", selectBotChartCandles(
            listOf(candle("BTCUSD", "H1", 1L, 50.0)), "BTCUSD", "M15",
        ).single().timeframe)
    }

    @Test
    fun liveStartNeedsExactPhraseDemoDoesNot() {
        assertEquals("CONFIRM REAL TRADE", BOT_LIVE_CONFIRM_PHRASE)
        assertFalse(botStartNeedsLiveConfirm("DEMO", liveAuthorized = false))
        assertTrue(botStartNeedsLiveConfirm("LIVE", liveAuthorized = false))
        assertFalse(botStartNeedsLiveConfirm("LIVE", liveAuthorized = true))
    }

    @Test
    fun exnessDemoDefaultsToProvenTrial10AndFbsDefaultsExactServers() {
        assertEquals("Exness-MT5Trial10", Mt5ServerCatalog.defaultLabel("EXNESS", LoginMode.DEMO))
        assertEquals("Deriv-Demo", Mt5ServerCatalog.defaultLabel("DERIV", LoginMode.DEMO))
        assertEquals("HFMarketsGlobal-Demo", Mt5ServerCatalog.defaultLabel("HFM", LoginMode.DEMO))
        // FBS demo/live are enabled with exact catalog servers (+ typed
        // custom server on the form), never submit-blocked.
        assertEquals("FBS-Demo", Mt5ServerCatalog.defaultLabel("FBS", LoginMode.DEMO))
        assertEquals("FBS-Real", Mt5ServerCatalog.defaultLabel("FBS", LoginMode.LIVE))
        assertTrue(Mt5ServerCatalog.labelsForMode("FBS", LoginMode.DEMO).contains("FBSTradestone-Demo"))
        assertTrue(Mt5ServerCatalog.labelsForMode("FBS", LoginMode.LIVE).contains("FBSTradestone-Real"))
    }
}

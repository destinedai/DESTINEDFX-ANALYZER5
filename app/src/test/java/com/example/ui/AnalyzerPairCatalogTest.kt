package com.example.ui

import com.example.ui.chart.tradingViewChartIdentity
import com.example.ui.chart.tradingViewSymbolForAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalyzerPairCatalogTest {
    @Test
    fun analyzerShowsExactlyTheApprovedPairsInTheRequiredGroups() {
        assertEquals(listOf("MAJOR", "MINOR", "METALS", "CRYPTO"), analyzerPairGroups.keys.toList())
        assertEquals(
            listOf(
                "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
                "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
                "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
                "GOLD", "SILVER", "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
            ),
            analyzerPairs
        )
        assertEquals(31, analyzerPairs.size)
        assertEquals(analyzerPairs.size, analyzerPairs.toSet().size)
        assertFalse(analyzerPairs.any { it in setOf("US30", "US100", "US500", "USOIL", "UKOIL", "XPTUSD", "XPDUSD") })
        assertFalse(analyzerPairs.any { it.contains("VOLATILITY", true) || it.contains("BOOM", true) ||
            it.contains("CRASH", true) || it.contains("STEP", true) })
    }

    @Test
    fun metalsAndCryptoResolveToDisplayOnlyChartSymbols() {
        assertEquals("XAUUSD", analyzerCanonicalSymbol("GOLD"))
        assertEquals("XAGUSD", analyzerCanonicalSymbol("SILVER"))
        assertEquals("OANDA:XAUUSD", tradingViewSymbolForAnalyzer("GOLD"))
        assertEquals("OANDA:XAGUSD", tradingViewSymbolForAnalyzer("SILVER"))
        assertEquals("COINBASE:BTCUSD", tradingViewSymbolForAnalyzer("BTCUSD"))
        assertEquals("COINBASE:ETHUSD", tradingViewSymbolForAnalyzer("ETHUSD"))
        assertEquals("COINBASE:SOLUSD", tradingViewSymbolForAnalyzer("SOLUSD"))
        assertEquals("BINANCE:BNBUSDT", tradingViewSymbolForAnalyzer("BNBUSD"))
        assertEquals("COINBASE:XRPUSD", tradingViewSymbolForAnalyzer("XRPUSD"))
        assertEquals("COINBASE:DOGEUSD", tradingViewSymbolForAnalyzer("DOGEUSD"))
        assertEquals("COINBASE:LTCUSD", tradingViewSymbolForAnalyzer("LTCUSD"))
        assertTrue(analyzerPairGroups.getValue("CRYPTO").contains("DOGEUSD"))
    }

    @Test
    fun chartIdentityChangesImmediatelyWithSymbolAndTimeframe() {
        assertEquals("FX_IDC:EURUSD|2", tradingViewChartIdentity("EURUSD", "M2"))
        assertEquals("OANDA:XAUUSD|2", tradingViewChartIdentity("GOLD", "M2"))
        assertEquals("OANDA:XAUUSD|15", tradingViewChartIdentity("GOLD", "M15"))
        assertNotEquals(tradingViewChartIdentity("GOLD", "M2"), tradingViewChartIdentity("GOLD", "M15"))
        assertNotEquals(tradingViewChartIdentity("GOLD", "M2"), tradingViewChartIdentity("SILVER", "M2"))
    }
}

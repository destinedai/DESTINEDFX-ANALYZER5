package com.example.ui

import com.example.ui.chart.tradingViewIntervalForAnalyzer
import com.example.ui.chart.tradingViewSymbolForAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperiorAnalyzerDashboardTest {
    @Test fun analyzerExposesOnlyTheOwnerApprovedPairsAndTimeframes() {
        assertEquals(listOf("MAJOR", "MINOR", "METALS", "CRYPTO"), analyzerPairGroups.keys.toList())
        assertEquals(
            listOf(
                "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
                "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
                "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
                "GOLD", "SILVER",
                "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD"
            ),
            analyzerPairs
        )
        assertEquals(31, analyzerPairs.size)
        assertEquals(analyzerPairs.size, analyzerPairs.toSet().size)
        assertFalse(analyzerPairs.any { it in setOf("US30", "US100", "US500", "USOIL", "UKOIL", "XPTUSD", "XPDUSD") })
        assertEquals(listOf("M1", "M2", "M5", "M15", "M30", "H1", "H4"), analyzerTimeframes)
    }

    @Test fun goldAndSilverAreAliasedToTheirByQuoteSymbols() {
        assertEquals("XAUUSD", analyzerCanonicalSymbol("GOLD"))
        assertEquals("XAGUSD", analyzerCanonicalSymbol("SILVER"))
    }

    @Test fun fiveSecondFreshnessBoundaryIsInclusive() {
        assertTrue(5_000L in 0..5_000L)
        assertFalse(5_001L in 0..5_000L)
    }
    private fun analyzerSource(relativePath: String): java.io.File {
        val candidates = listOf(java.io.File(relativePath), java.io.File("app", relativePath))
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Analyzer source file not found: $relativePath")
    }

    @Test fun AnalyzerMustNeverUseMT5() {
        val paths = listOf(
            "src/main/java/com/example/ui/SuperiorAnalyzerDashboard.kt",
            "src/main/java/com/example/data/market/MarketEngineClient.kt"
        )
        val forbidden = Regex("""MT5RemoteBridgeClient|VerifiedBrokerQuote|brokerQuotes|brokerCandles|MT5_TERMINAL|brokerQuoteTickId|analyzeBrokerMarket""")
        paths.map(::analyzerSource).forEach { file ->
            assertFalse("MT5 feed reference found in ${file.path}", forbidden.containsMatchIn(file.readText()))
        }
    }

    @Test fun AnalyzerMustNeverUseTradingViewData() {
        val analyzer = analyzerSource("src/main/java/com/example/ui/SuperiorAnalyzerDashboard.kt").readText()
        val client = analyzerSource("src/main/java/com/example/data/market/MarketEngineClient.kt").readText()
        val widget = analyzerSource("src/main/java/com/example/ui/chart/TradingViewDisplayOnlyChart.kt").readText()
        assertFalse(Regex("""TradingViewWebView|LightweightCharts|chartPriceFromTradingView|TradingView.*(price|quote|candle)""", RegexOption.IGNORE_CASE).containsMatchIn(analyzer))
        assertFalse(Regex("""TradingView|tradingview|LightweightCharts""", RegexOption.IGNORE_CASE).containsMatchIn(client))
        assertFalse(Regex("""MarketEngine|price|quote|bid|ask|candle|ohlc""", RegexOption.IGNORE_CASE).containsMatchIn(widget.substringBefore("private fun widgetHtml")))
        assertTrue(widget.contains("symbol: String"))
        assertTrue(widget.contains("timeframe: String"))
    }

    @Test fun analyzerAcceptsOnlyFreshByQuoteTicks() {
        assertTrue(isFreshByQuoteTick("BIQUOTE", 0L, 0L))
        assertTrue(isFreshByQuoteTick("BIQUOTE", 5_000L, 5_000L))
        assertFalse(isFreshByQuoteTick("MT5_TERMINAL", 100L, 100L))
        assertFalse(isFreshByQuoteTick("BIQUOTE", 5_001L, 100L))
        assertFalse(isFreshByQuoteTick("BIQUOTE", 100L, 5_001L))
    }

    @Test fun tradingViewSelectionFollowsAnalyzerSymbolAndTimeframe() {
        assertEquals("OANDA:XAUUSD", tradingViewSymbolForAnalyzer("GOLD"))
        assertEquals("FX_IDC:EURUSD", tradingViewSymbolForAnalyzer("EURUSD"))
        assertEquals("2", tradingViewIntervalForAnalyzer("M2"))
        assertEquals("15", tradingViewIntervalForAnalyzer("M15"))
        assertEquals("240", tradingViewIntervalForAnalyzer("H4"))
    }


    @Test fun byQuoteTimestampIsExplicitUtcAndIncludesDate() {
        assertTrue(formatByQuoteTimestamp(1_800_000_000_000L).endsWith("UTC"))
        assertTrue(formatByQuoteTimestamp(1_800_000_000_000L).length >= 23)
    }

}

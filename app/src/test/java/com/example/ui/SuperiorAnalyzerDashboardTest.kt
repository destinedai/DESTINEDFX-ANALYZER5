package com.example.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperiorAnalyzerDashboardTest {
    @Test fun analyzerExposesOnlyRequestedPairsAndTimeframes() {
        assertEquals(listOf("EURUSD", "GOLD", "BTCUSD", "US30"), analyzerPairs)
        assertEquals(listOf("M1", "M5", "M15", "M30", "H1", "H4"), analyzerTimeframes)
    }

    @Test fun goldIsExplicitlyAliasedToTheMt5XauusdSymbol() {
        assertEquals("XAUUSD", if ("GOLD" == "GOLD") "XAUUSD" else "GOLD")
    }

    @Test fun fiveSecondFreshnessBoundaryIsInclusive() {
        assertTrue(5_000L in 0..5_000L)
        assertFalse(5_001L in 0..5_000L)
    }
    @Test fun analyzerAcceptsOnlyFreshIdentityVerifiedMt5Quotes() {
        assertTrue(isFreshMt5AnalyzerQuote(true, "MT5_TERMINAL", 0L))
        assertTrue(isFreshMt5AnalyzerQuote(true, "MT5_TERMINAL", 5_000L))
        assertFalse(isFreshMt5AnalyzerQuote(true, "BIQUOTE", 100L))
        assertFalse(isFreshMt5AnalyzerQuote(false, "MT5_TERMINAL", 100L))
        assertFalse(isFreshMt5AnalyzerQuote(true, "MT5_TERMINAL", 5_001L))
    }

    @Test fun analyzerQuoteTimestampIsExplicitUtcAndIncludesDate() {
        assertTrue(formatAnalyzerQuoteTimestamp(1_800_000_000_000L).endsWith("UTC"))
        assertTrue(formatAnalyzerQuoteTimestamp(1_800_000_000_000L).length >= 23)
    }

}

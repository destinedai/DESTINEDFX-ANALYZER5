package com.example.ui

/**
 * Compile-time source fixture. Assertions live under app/src/test, never src/main.
 */
internal object SimplifiedAnalyzerDashboardSourceProof {
    val requestedPairs = analyzerPairs
    val requestedTimeframes = analyzerTimeframes
    const val maximumQuoteAgeMs = 5_000L
}

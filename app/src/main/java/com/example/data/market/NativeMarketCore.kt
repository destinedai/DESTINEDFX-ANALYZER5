package com.example.data.market

/**
 * Tiny native hot-path for quote retention and common indicator calculations.
 * The C++ cache is an optimization only: every result has a safe Kotlin fallback.
 */
object NativeMarketCore {
    data class CachedQuote(val bid: Double, val ask: Double, val timestampMs: Long) {
        val mid: Double get() = (bid + ask) / 2.0
        val spread: Double get() = ask - bid
    }

    data class Features(val ema20: Double?, val rsi14: Double?, val atr14: Double?)

    private val nativeAvailable: Boolean = runCatching {
        System.loadLibrary("destinedfx_native_core")
    }.isSuccess

    private external fun cacheQuoteNative(symbol: String, bid: Double, ask: Double, timestampMs: Long): Boolean
    private external fun cachedQuoteNative(symbol: String): DoubleArray?
    private external fun fastFeaturesNative(highs: DoubleArray, lows: DoubleArray, closes: DoubleArray): DoubleArray?

    fun rememberQuote(quote: MarketSocketQuote): Boolean {
        if (!nativeAvailable || quote.symbol.isBlank()) return false
        return runCatching {
            cacheQuoteNative(quote.symbol, quote.bid, quote.ask, quote.timestampMs)
        }.getOrDefault(false)
    }

    fun cachedQuote(symbol: String): CachedQuote? {
        if (!nativeAvailable || symbol.isBlank()) return null
        val row = runCatching { cachedQuoteNative(symbol) }.getOrNull() ?: return null
        if (row.size < 3 || !row[0].isFinite() || !row[1].isFinite() ||
            row[0] <= 0.0 || row[1] < row[0] || row[2] <= 0.0) return null
        return CachedQuote(row[0], row[1], row[2].toLong())
    }

    fun fastFeatures(candles: List<MarketEngineCandle>): Features? {
        if (!nativeAvailable || candles.isEmpty()) return null
        val highs = candles.map { it.high }.toDoubleArray()
        val lows = candles.map { it.low }.toDoubleArray()
        val closes = candles.map { it.close }.toDoubleArray()
        val result = runCatching { fastFeaturesNative(highs, lows, closes) }.getOrNull() ?: return null
        if (result.size < 3) return null
        return Features(
            result[0].takeIf { it.isFinite() && it > 0.0 },
            result[1].takeIf { it.isFinite() && it in 0.0..100.0 },
            result[2].takeIf { it.isFinite() && it > 0.0 }
        )
    }
}

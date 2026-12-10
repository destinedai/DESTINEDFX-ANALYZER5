package com.example

import com.example.data.market.BiquoteService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody

class BiquoteServiceTest {
    private fun serviceReturning(payload: String): BiquoteService {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(payload.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return BiquoteService(directBaseUrl = "https://market.example", http = http)
    }

    private fun openTick(
        symbol: String,
        metadata: String,
        timestamp: String = Instant.now().toString()
    ): String =
        """{"symbol":"$symbol","bid":1.1,"ask":1.1002,"mid":1.1001,"marketState":"open","timestamp":"$timestamp",$metadata}"""

    @Test
    fun normalizesPrefixedSymbolsAndSupportsOnlyDocumentedCandleIntervals() {
        assertEquals("EURUSD", BiquoteService.normalizeSymbol("OANDA:EUR/USD"))
        assertEquals("XAUUSD", BiquoteService.normalizeSymbol("FX:XAUUSD"))
        assertEquals(
            listOf("EURUSD", "XAUUSD", "GBPUSD", "USDJPY", "AUDUSD", "BTCUSD", "ETHUSD", "US30", "US100"),
            BiquoteService.DEFAULT_SYMBOLS
        )
        assertEquals("1m", BiquoteService.normalizeInterval("M1"))
        assertEquals("5m", BiquoteService.normalizeInterval("M5"))
        assertEquals("15m", BiquoteService.normalizeInterval("M15"))
        assertEquals("1h", BiquoteService.normalizeInterval("H1"))
        assertEquals("1d", BiquoteService.normalizeInterval("D1"))
        assertEquals("4h", BiquoteService.normalizeInterval("H4"))
        assertThrows(IllegalArgumentException::class.java) { BiquoteService.normalizeInterval("W1") }
        assertThrows(IllegalArgumentException::class.java) { BiquoteService.normalizeInterval("MN") }
        assertThrows(IllegalArgumentException::class.java) { BiquoteService.normalizeInterval("1M") }
    }

    @Test
    fun keepsClosedMarketLastPriceAndParsesEpochSecondsWithoutMarkingItLive() = runBlocking {
        val payload = """{"symbol":"CLOSEDTEST","price":2500.5,"marketState":"closed","timestamp":${System.currentTimeMillis() / 1000}}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(payload.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val service = BiquoteService(directBaseUrl = "https://market.example", http = http)

        val quote = service.getLatest("CLOSEDTEST")

        assertEquals(2500.5, quote?.mid ?: 0.0, 0.0)
        assertEquals("closed", quote?.marketState)
        assertFalse(quote?.isLive() ?: true)
    }

    @Test
    fun freshQuotesRequireBothProviderFreshnessFields() = runBlocking {
        val missingAge = serviceReturning(openTick("NOAGE", "\"stale\":false"))
            .getLatest("NOAGE")
        assertEquals(true, missingAge?.stale)
        assertFalse(missingAge?.isLive() ?: true)

        val missingStale = serviceReturning(openTick("NOSTALE", "\"quoteAgeSeconds\":0"))
            .getLatest("NOSTALE")
        assertEquals(true, missingStale?.stale)
        assertFalse(missingStale?.isLive() ?: true)

        val malformedAge = serviceReturning(openTick("BADAGE", "\"quoteAgeSeconds\":-1,\"stale\":false"))
            .getLatest("BADAGE")
        assertEquals(true, malformedAge?.stale)

        val oversizedAge = serviceReturning(
            openTick("HUGEAGE", "\"quoteAgeSeconds\":9223372036854775807,\"stale\":false")
        ).getLatest("HUGEAGE")
        assertEquals(true, oversizedAge?.stale)
    }

    @Test
    fun acceptsFreshQuoteWhenProviderFreshnessContractIsComplete() = runBlocking {
        val quote = serviceReturning(
            openTick("FRESHAGE", "\"quoteAgeSeconds\":0,\"stale\":false")
        ).getLatest("FRESHAGE")

        assertEquals(false, quote?.stale)
        assertTrue(quote?.isLive() == true)
    }

    @Test
    fun quoteAgeUsesLocalReceiptClockWhenProviderClockIsSkewed() = runBlocking {
        val oldProviderTimestamp = "2020-01-01T00:00:00Z"
        val quote = serviceReturning(
            openTick("CLOCKSKEW", "\"quoteAgeSeconds\":0,\"stale\":false", oldProviderTimestamp)
        ).getLatest("CLOCKSKEW") ?: throw AssertionError("Expected parsed quote")

        val oneSecondAfterReceipt = quote.receivedAtMs + 1_000L
        assertEquals(1_000L, quote.ageMs(oneSecondAfterReceipt))
        assertTrue(quote.isLive(oneSecondAfterReceipt))
    }

    @Test
    fun providerReportedAgeCountsTowardLiveExpiry() = runBlocking {
        val quote = serviceReturning(
            openTick("AGEDTICK", "\"quoteAgeSeconds\":9,\"stale\":false")
        ).getLatest("AGEDTICK") ?: throw AssertionError("Expected parsed quote")

        assertEquals(9_000L, quote.ageMs(quote.receivedAtMs))
        assertTrue(quote.isLive(quote.receivedAtMs))
        assertEquals(10_000L, quote.ageMs(quote.receivedAtMs + 1_000L))
        assertFalse(quote.isLive(quote.receivedAtMs + 1_000L))
    }

    @Test
    fun oversizedProviderAgeSaturatesInsteadOfOverflowing() = runBlocking {
        val quote = serviceReturning(
            openTick("MAXAGE", "\"quoteAgeSeconds\":9223372036854775807,\"stale\":false")
        ).getLatest("MAXAGE") ?: throw AssertionError("Expected parsed quote")

        assertTrue(quote.stale)
        assertEquals(Long.MAX_VALUE, quote.ageMs(quote.receivedAtMs))
        assertFalse(quote.isLive(quote.receivedAtMs))
    }

    @Test
    fun fractionalProviderAgeIsPreservedInsteadOfRoundedDown() = runBlocking {
        val quote = serviceReturning(
            openTick("FRACTIONALAGE", "\"quoteAgeSeconds\":9.9,\"stale\":false")
        ).getLatest("FRACTIONALAGE") ?: throw AssertionError("Expected parsed quote")

        assertEquals(9_900L, quote.ageMs(quote.receivedAtMs))
        assertTrue(quote.isLive(quote.receivedAtMs))
        assertEquals(10_000L, quote.ageMs(quote.receivedAtMs + 100L))
        assertFalse(quote.isLive(quote.receivedAtMs + 100L))
    }

}

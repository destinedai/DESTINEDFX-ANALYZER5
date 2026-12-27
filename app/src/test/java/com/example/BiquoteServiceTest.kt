package com.example

import com.example.data.market.BiquoteService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody

class BiquoteServiceTest {
    @Test
    fun normalizesPrefixedSymbolsAndSupportsOnlyDocumentedCandleIntervals() {
        assertEquals("EURUSD", BiquoteService.normalizeSymbol("OANDA:EUR/USD"))
        assertEquals("XAUUSD", BiquoteService.normalizeSymbol("FX:XAUUSD"))
        assertEquals("USTEC", BiquoteService.normalizeSymbol("US100"))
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
}

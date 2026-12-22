package com.example

import com.example.data.trade.LightningPairingLinkParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LightningPairingLinkTest {
    @Test
    fun parsesReadylinkWithTokenAndAccountSlot() {
        val link = LightningPairingLinkParser.parse(
            "destinedfx://pair?url=https%3A%2F%2F8000-demo.studios.litng.ai" +
                "&token=host-token&broker=DERIV&mode=DEMO&login=202987492&server=Deriv-Demo"
        )
        assertEquals("https://8000-demo.studios.litng.ai", link?.origin)
        assertEquals("host-token", link?.token)
        assertEquals("DERIV_DEMO", link?.profile)
        assertEquals("202987492", link?.login)
        assertEquals("Deriv-Demo", link?.server)
    }

    @Test
    fun extractsAppLinkFromPrintedReadyBlock() {
        val link = LightningPairingLinkParser.parse(
            "READY — Open this link: https://8000-demo.studios.litng.ai/vnc/vnc.html " +
                "· App pairing: destinedfx://pair?url=https%3A%2F%2F8000-demo.studios.litng.ai" +
                "&broker=DERIV&mode=DEMO"
        )
        assertEquals("https://8000-demo.studios.litng.ai", link?.origin)
        assertEquals("DERIV_DEMO", link?.profile)
    }

    @Test
    fun acceptsPlainHttpsFallback() {
        val link = LightningPairingLinkParser.parse("https://8000-demo.studios.litng.ai")
        assertEquals("https://8000-demo.studios.litng.ai", link?.origin)
    }

    @Test
    fun rejectsRenderAndPlainHttp() {
        assertNull(LightningPairingLinkParser.parse("https://destinedfx-managed-bridge.onrender.com"))
        assertNull(LightningPairingLinkParser.parse("http://8000-demo.studios.litng.ai"))
    }

    @Test
    fun acceptsTunnelOrigins() {
        assertEquals("https://abc-def.trycloudflare.com", LightningPairingLinkParser.parse("https://abc-def.trycloudflare.com")?.origin)
        assertEquals("https://machine.ts.net", LightningPairingLinkParser.parse("https://machine.ts.net")?.origin)
        assertNull(LightningPairingLinkParser.parse("https://evil.example.com"))
    }

    @Test
    fun rejectsUnsupportedBrokerWithoutDiscardingOrigin() {
        val link = LightningPairingLinkParser.parse(
            "destinedfx://pair?url=https%3A%2F%2F8000-demo.studios.litng.ai&broker=UNKNOWN&mode=DEMO"
        )
        assertEquals("https://8000-demo.studios.litng.ai", link?.origin)
        assertEquals("", link?.broker)
    }
}

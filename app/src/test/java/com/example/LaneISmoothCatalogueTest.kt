package com.example

import com.example.data.broker.BrokerEndpointVerifier
import com.example.data.broker.BrokerLoginSpecs
import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.broker.TradingPlatform
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.bot.OfflineMt5ServerCatalog
import com.example.ui.bot.ServerOption
import com.example.ui.bot.ServerOptions
import com.example.ui.mt5LoginRetryable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lane I: smooth/fast fixes + catalogue hint fixes. */
class LaneISmoothCatalogueTest {

    @Test fun commandsLoginStateRoutesGetRaisedCallBudgetsOthersStay5s() {
        // Bridge holds POST /v1/app/commands up to its 15 s route timeout
        // waiting for the EA ack (~10 s); the app must outlast it.
        // Login seeds the catalogue + verifies credentials and state
        // ingests the ledger: the old 5 s budget cut both as
        // "connection closed" (FBS Live, v1.0.92 phone proof).
        assertEquals(20L, MT5RemoteBridgeClient.callTimeoutSecondsFor("POST", "/v1/app/commands"))
        assertEquals(5L, MT5RemoteBridgeClient.callTimeoutSecondsFor("GET", "/v1/app/commands"))
        assertEquals(20L, MT5RemoteBridgeClient.callTimeoutSecondsFor("POST", "/v1/app/login"))
        assertEquals(15L, MT5RemoteBridgeClient.callTimeoutSecondsFor("GET", "/v1/app/state"))
        assertEquals(5L, MT5RemoteBridgeClient.callTimeoutSecondsFor("GET", "/health"))
    }

    @Test fun savedFunnelOriginDetectionIsStrict() {
        assertTrue(MT5RemoteBridgeClient.isSavedFunnelOrigin(
            "https://destinedfx-instabox-1.tail9f4bfe.ts.net"))
        assertFalse(MT5RemoteBridgeClient.isSavedFunnelOrigin(
            "https://8000-studio.cloudspaces.litng.ai"))
        assertFalse(MT5RemoteBridgeClient.isSavedFunnelOrigin(
            "http://destinedfx-instabox-1.tail9f4bfe.ts.net"))
        assertFalse(MT5RemoteBridgeClient.isSavedFunnelOrigin(
            "https://evil-ts.net.example.com"))
        assertFalse(MT5RemoteBridgeClient.isSavedFunnelOrigin(""))
    }

    @Test fun staleOriginTransportFailuresAreRetryableForRediscovery() {
        assertTrue(mt5LoginRetryable(java.net.UnknownHostException("stale")))
        assertTrue(mt5LoginRetryable(java.net.ConnectException("refused")))
        assertFalse(mt5LoginRetryable(IllegalStateException("WRONG_CREDENTIALS")))
        assertFalse(mt5LoginRetryable(IllegalStateException("SERVER_NOT_FOUND")))
    }

    @Test fun hfmLive21IsCataloguedLiveMt5WithOfficialEndpoint() {
        // Official HFM MT5 connect page lists HFMarketsGlobal-Live21
        // (beeksfx-sgp-ga-1.dcglobalfarm.com:22101), verified 2026-12-28.
        assertTrue(Mt5ServerCatalog.labelsForMode("HFM", LoginMode.LIVE)
            .contains("HFMarketsGlobal-Live21"))
        assertFalse(Mt5ServerCatalog.labelsForMode("HFM", LoginMode.DEMO)
            .contains("HFMarketsGlobal-Live21"))
        val endpoint = BrokerEndpointVerifier.officialEndpointFor("HFM", "HFMarketsGlobal-Live21")
        assertEquals("beeksfx-sgp-ga-1.dcglobalfarm.com", endpoint!!.host)
        assertEquals(22101, endpoint.port)
        assertEquals("LIVE", endpoint.mode)
        assertTrue(BrokerEndpointVerifier.officialServerReference("HFM", "LIVE")
            .contains("Live7-Live21"))
    }

    @Test fun brokerLoginSpecHintsExcludeMt4OnlyAndFilterMode() {
        val fbs = BrokerLoginSpecs.byId("FBS_MT5")!!
        // No MT4-only label is ever a sign-in hint, in any mode.
        assertTrue(fbs.serverSuggestions.none { it.value == "FBS-Real-5" })
        assertTrue(fbs.serverSuggestions.all { TradingPlatform.MT5 in it.platforms })
        val live = ServerOptions.build(fbs, emptyList(), emptyList(), LoginMode.LIVE)
            .filterIsInstance<ServerOption.Suggested>().map { it.value }
        assertTrue(live.contains("FBS-Real"))
        assertFalse(live.contains("FBS-Real-5"))
        assertFalse(live.contains("FBS-Demo"))
        val demo = ServerOptions.build(fbs, emptyList(), emptyList(), LoginMode.DEMO)
            .filterIsInstance<ServerOption.Suggested>().map { it.value }
        assertTrue(demo.contains("FBS-Demo"))
        assertFalse(demo.contains("FBS-Real"))
    }

    @Test fun offlineHintsFilterModeAndPlatform() {
        val live = OfflineMt5ServerCatalog.forBroker("FBS", LoginMode.LIVE)
        assertFalse(live.contains("FBS-Real-5"))
        assertFalse(live.contains("FBS-Demo"))
        val demo = OfflineMt5ServerCatalog.forBroker("FBS", LoginMode.DEMO)
        assertFalse(demo.contains("FBS-Real"))
        // Search hints: mode-correct, MT4-only never surfaces.
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.LIVE, "FBS-Real-5").isEmpty())
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.DEMO, "FBS-Real").isEmpty())
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.LIVE, "HFMarketsGlobal-Live21")
            .contains("HFMarketsGlobal-Live21"))
    }
}

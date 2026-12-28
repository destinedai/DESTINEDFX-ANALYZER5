package com.example.ui

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.bot.botStartNeedsLiveConfirm
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane B proof: Trade Review recognises the signed-in session automatically
 * (login -> Review, logout, DEMO/LIVE switch, restart with drifted
 * selection), and a selected-LIVE profile can never START without the
 * typed confirmation dialog.
 */
class TradeReviewSessionTest {

    @Test
    fun `paired profile is found even when selected brand drifted`() {
        // Logged into Deriv DEMO, but the persisted selection says Exness:
        // Review must still read the Deriv session, not "login to see".
        val candidates = mt5PairedProfileCandidates(
            selectedBrand = "EXNESS",
            mode = "DEMO",
            pairedProfiles = setOf("DERIV_DEMO"),
        )
        assertEquals(listOf("DERIV" to "DERIV_DEMO"), candidates)
    }

    @Test
    fun `selected brand paired profile wins over other brands`() {
        val candidates = mt5PairedProfileCandidates(
            selectedBrand = "DERIV",
            mode = "DEMO",
            pairedProfiles = setOf("EXNESS_DEMO", "DERIV_DEMO"),
        )
        assertEquals("DERIV" to "DERIV_DEMO", candidates.first())
    }

    @Test
    fun `no paired profile means no candidates for that mode`() {
        // After logout the token is cleared: Review shows the login prompt.
        assertTrue(
            mt5PairedProfileCandidates("DERIV", "DEMO", emptySet()).isEmpty()
        )
        // A DEMO session never satisfies a LIVE read (modes never mix).
        assertTrue(
            mt5PairedProfileCandidates("DERIV", "LIVE", setOf("DERIV_DEMO")).isEmpty()
        )
    }

    @Test
    fun `review opens on the signed-in mode after login`() {
        // DEMO login, selection still says LIVE -> open DEMO.
        assertEquals("DEMO", tradeReviewInitialMode("LIVE", setOf("DEMO")))
        // LIVE login, selection still says DEMO -> open LIVE.
        assertEquals("LIVE", tradeReviewInitialMode("DEMO", setOf("LIVE")))
        // Both signed in -> selected mode stands (manual toggle still works).
        assertEquals("LIVE", tradeReviewInitialMode("LIVE", setOf("DEMO", "LIVE")))
        assertEquals("DEMO", tradeReviewInitialMode("DEMO", setOf("DEMO", "LIVE")))
        // Restart with the session intact and selection correct.
        assertEquals("DEMO", tradeReviewInitialMode("DEMO", setOf("DEMO")))
        // Logged out everywhere -> selected mode's login prompt.
        assertEquals("DEMO", tradeReviewInitialMode("DEMO", emptySet()))
        assertEquals("LIVE", tradeReviewInitialMode("LIVE", emptySet()))
    }

    @Test
    fun `selected live profile needs typed confirm even when snapshot mode blank`() {
        assertTrue(botStartNeedsLiveConfirm("LIVE", "", liveAuthorized = false))
        assertTrue(botStartNeedsLiveConfirm("DEMO", "LIVE", liveAuthorized = false))
        assertTrue(botStartNeedsLiveConfirm("LIVE", "LIVE", liveAuthorized = false))
        assertFalse(botStartNeedsLiveConfirm("LIVE", "LIVE", liveAuthorized = true))
        assertFalse(botStartNeedsLiveConfirm("DEMO", "DEMO", liveAuthorized = false))
        assertFalse(botStartNeedsLiveConfirm("DEMO", "", liveAuthorized = false))
    }

    @Test
    fun `reading both paired modes never flip-flops the selected profile`() {
        val both = setOf("DEMO", "LIVE")
        // Selected DEMO, Review also loads LIVE: no adoption either way.
        assertFalse(mt5SnapshotShouldAdoptProfile("DERIV", "DEMO", "DERIV", "LIVE", both))
        assertFalse(mt5SnapshotShouldAdoptProfile("DERIV", "DEMO", "DERIV", "DEMO", both))
        // Selected LIVE, Review also loads DEMO: selected stands.
        assertFalse(mt5SnapshotShouldAdoptProfile("DERIV", "LIVE", "DERIV", "DEMO", both))
        // Brand drift inside the selected mode is repaired.
        assertTrue(mt5SnapshotShouldAdoptProfile("EXNESS", "DEMO", "DERIV", "DEMO", both))
        // Only the other mode is signed in: follow that session.
        assertTrue(mt5SnapshotShouldAdoptProfile("DERIV", "LIVE", "DERIV", "DEMO", setOf("DEMO")))
        assertTrue(mt5SnapshotShouldAdoptProfile("DERIV", "DEMO", "EXNESS", "LIVE", setOf("LIVE")))
        // Nothing paired: a snapshot read never moves the selection.
        assertFalse(mt5SnapshotShouldAdoptProfile("DERIV", "LIVE", "DERIV", "DEMO", emptySet()))
    }

    @Test
    fun `session restore tries selected slot first then every paired slot`() {
        val paired = setOf("DERIV_DEMO", "EXNESS_LIVE", "HFM_DEMO")
        assertEquals(
            listOf("EXNESS" to "LIVE", "DERIV" to "DEMO", "HFM" to "DEMO"),
            mt5SessionRestoreCandidates("EXNESS", "LIVE", paired),
        )
        // Selected slot unpaired (drifted): all paired slots still tried.
        assertEquals(
            listOf("DERIV" to "DEMO", "EXNESS" to "LIVE", "HFM" to "DEMO"),
            mt5SessionRestoreCandidates("FBS", "LIVE", paired),
        )
        assertTrue(mt5SessionRestoreCandidates("DERIV", "DEMO", emptySet()).isEmpty())
    }

    @Test
    fun `review broker label comes from the snapshot account not the selection`() {
        fun snap(brand: String?) = MT5RemoteBridgeClient.Snapshot(
            managedState = "READY", accessType = "MASTER", profileMode = "DEMO",
            connected = true, terminalOnline = true, heartbeatFresh = true,
            state = "READY", account = "123456", actualLogin = "123456",
            actualServer = "Deriv-Demo", actualAccountMode = "DEMO",
            liveAuthorized = false, tradeAllowed = true, terminalConnected = true,
            accountVerified = true, brokerIdentityVerified = true,
            currency = "USD", balance = 1_000.0, equity = 1_000.0, margin = 0.0,
            freeMargin = 1_000.0, marginLevel = 0.0, leverage = 100,
            positions = emptyList(), activeOrders = emptyList(),
            closedDeals = emptyList(), snapshotsValid = true, lastSignal = null,
            newsVerdict = null,
            raw = if (brand == null) JSONObject() else JSONObject().put(
                "managed_execution", JSONObject().put("broker_brand", brand)
            ),
        )
        // Reading the Deriv account while Exness is selected labels Deriv.
        assertEquals("DERIV", tradeReviewBrokerLabel(snap("DERIV"), "EXNESS"))
        assertEquals("EXNESS", tradeReviewBrokerLabel(snap(null), "EXNESS"))
        assertEquals("MT5", tradeReviewBrokerLabel(snap(""), ""))
    }
}

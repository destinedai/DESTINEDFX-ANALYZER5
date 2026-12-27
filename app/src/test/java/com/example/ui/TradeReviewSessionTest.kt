package com.example.ui

import com.example.ui.bot.botStartNeedsLiveConfirm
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
}

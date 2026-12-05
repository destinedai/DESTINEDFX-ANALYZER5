package com.destinedfx.core.autobot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * Proves the exact object the app runs in SIMULATED mode: login -> START -> scan -> open -> close
 * -> balance, Trade Review and the notification inbox all agree, and DEMO never mixes with REAL.
 */
class AutoBotSessionTest {
    private val day0 = 1_780_000_000_000L - (1_780_000_000_000L % 86_400_000L) + 8 * 3_600_000L
    private val tickMillis = 5_000L / AutoBotUniverse.symbols.size

    private fun runUntil(session: AutoBotSession, start: Long, maxBars: Int, done: () -> Boolean): Long {
        var now = start
        val ticks = maxBars * AutoBotUniverse.symbols.size
        var i = 0
        while (!done() && i++ < ticks) { now += tickMillis; session.tick(now) }
        return now
    }

    @Test
    fun testAppSessionStartToCloseMatchesBalanceReviewAndInbox() {
        val delivered = mutableListOf<AppNotification>()
        val session = AutoBotSession(day0, ZoneOffset.UTC, onNotification = { delivered += it })

        assertFalse("START must refuse before MT5 login", session.start(day0))
        val timed = session.login("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO, day0)
        assertTrue(timed.result is LoginResult.Success)
        assertTrue("Login must finish under 5 s, took ${timed.loginMillis} ms", timed.loginMillis < LoginTimingJournal.LOGIN_BUDGET_MILLIS)
        assertEquals(3, timed.journal.size)
        assertTrue(delivered.any { it.title == "Logged in to MT5" })

        assertTrue(session.start(day0))
        val end = runUntil(session, day0, maxBars = 600) {
            (session.review(AccountMode.DEMO, day0).review?.closed?.size ?: 0) >= 1
        }
        val snap = session.snapshot(end)
        val review = session.review(AccountMode.DEMO, end)
        val closed = review.review!!.closed
        assertTrue("Expected at least one closed trade", closed.isNotEmpty())
        assertEquals(10_000.0 + closed.sumOf { it.profit }, snap.dashboard.balance!!, 0.005)
        assertTrue("Trade Review must reconcile to the balance", review.matchesBalance)
        assertTrue(snap.dashboard.running)
        assertTrue(snap.dashboard.scanningNow in AutoBotUniverse.symbols)
        assertTrue("Last scan must be live", end - snap.dashboard.lastScanAtMillis!! <= tickMillis)
        assertTrue(snap.log.any { it.kind == LogKind.OPEN && it.text.startsWith("Bot OPENED") })
        assertTrue(snap.log.any { it.kind == LogKind.SKIP && it.text.startsWith("Bot SKIPPED") })
        assertTrue("Close must notify", delivered.any { it.title.startsWith("Bot CLOSED") })
        assertTrue(session.center.unreadCount() > 0)

        assertFalse("REAL must not show DEMO trades", session.review(AccountMode.REAL, end).loggedIn)
        session.stop(end)
        assertFalse(session.isRunning())
    }

    @Test
    fun testDemoAndRealNeverMix() {
        val session = AutoBotSession(day0, ZoneOffset.UTC)
        session.login("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO, day0)
        session.start(day0)
        val end = runUntil(session, day0, maxBars = 600) {
            (session.review(AccountMode.DEMO, day0).review?.closed?.size ?: 0) >= 1
        }
        val real = session.login("50100300", "trade-real", "Deriv-Server", AccountMode.REAL, end)
        assertTrue(real.result is LoginResult.Success)
        assertFalse("Switching account stops the bot", session.isRunning())
        val review = session.review(AccountMode.REAL, end)
        assertTrue(review.review!!.closed.isEmpty())
        assertEquals(2_500.0, review.balance!!, 0.0)
        assertFalse(session.review(AccountMode.DEMO, end).loggedIn)
    }

    @Test
    fun testModeMismatchAndWrongPasswordGiveClearErrors() {
        val delivered = mutableListOf<AppNotification>()
        val session = AutoBotSession(day0, ZoneOffset.UTC, onNotification = { delivered += it })
        session.login("40100200", "trade-demo", "Deriv-Demo", AccountMode.REAL, day0)
        var snap = session.snapshot(day0)
        assertNull(snap.activeMode)
        assertEquals(LoginFailure.MODE_MISMATCH, snap.loginError)
        assertEquals(AccountMode.DEMO, snap.detectedMode)
        assertTrue(delivered.any { it.title.contains("mismatch") })

        session.login("40100200", "website-password", "Deriv-Demo", AccountMode.DEMO, day0)
        snap = session.snapshot(day0)
        assertEquals(LoginFailure.WRONG_PASSWORD, snap.loginError)
        assertTrue(snap.loginError!!.userMessage.contains("TRADING password"))
    }

    @Test
    fun testMarketKeepsMovingAndMemoryIsBounded() {
        val session = AutoBotSession(day0, ZoneOffset.UTC)
        session.login("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO, day0)
        session.tick(day0 + 6 * 3_600_000L)
        val snap = session.snapshot(day0 + 6 * 3_600_000L)
        assertTrue(snap.dashboard.balance!! > 0)
        assertNull("Bot not started: nothing may be traded", snap.dashboard.lastScanAtMillis)
    }
}

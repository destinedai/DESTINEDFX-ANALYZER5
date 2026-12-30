package com.example.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Settings LOGOUT must match ACCOUNT > LOGOUT: revoke the terminal session
 * (confirmed shutdown) before clearing anything local. A local-only wipe
 * would orphan a running terminal/Bot with no token left to stop it.
 */
class BotSettingsLogoutTest {

    @Test
    fun logoutDisarmsRevokesThenClearsMonitorInOrder() = runBlocking {
        val events = mutableListOf<String>()
        val error = performBotSettingsLogout(
            hasPairing = true,
            clearLiveAuthorization = { events += "DISARM_LIVE" },
            revoke = { events += "REVOKE_TERMINAL" },
            clearMonitor = { events += "CLEAR_MONITOR" },
        )
        assertNull(error)
        assertEquals(listOf("DISARM_LIVE", "REVOKE_TERMINAL", "CLEAR_MONITOR"), events)
    }

    @Test
    fun failedRevokeKeepsMonitorAndReportsTerminalMayStillRun() = runBlocking {
        var monitorCleared = false
        val error = performBotSettingsLogout(
            hasPairing = true,
            clearLiveAuthorization = {},
            revoke = { throw IllegalStateException("shutdown not confirmed") },
            clearMonitor = { monitorCleared = true },
        )
        assertFalse(monitorCleared)
        assertTrue(error!!.contains("did not complete"))
        assertTrue(error.contains("SIGN OUT ACTIVE ACCOUNT"))
    }

    @Test
    fun noPairingDoesNotFakeALogout() = runBlocking {
        val events = mutableListOf<String>()
        val error = performBotSettingsLogout(
            hasPairing = false,
            clearLiveAuthorization = { events += "DISARM_LIVE" },
            revoke = { events += "REVOKE_TERMINAL" },
            clearMonitor = { events += "CLEAR_MONITOR" },
        )
        assertEquals("No MT5 account is signed in on this phone.", error)
        assertTrue(events.isEmpty())
    }

    @Test
    fun warningMatchesAccountLogoutAndNamesRunningBot() {
        assertEquals(
            "The terminal will shut down. Open broker positions remain at your broker.",
            botSettingsLogoutWarning(botRunning = false),
        )
        assertTrue(botSettingsLogoutWarning(botRunning = true).contains("Bot is running"))
        assertTrue(botSettingsLogoutWarning(botRunning = true).contains("remain at your broker"))
    }
}

package com.example

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.friendlyMt5LoginError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LightningSignInErrorTest {
    @Test fun alreadyActiveAccountTellsUserToSwitch() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(409, "PAIRING_TERMINAL_ALREADY_ACTIVE")
        )
        assertTrue(message.contains("SWITCH ACCOUNT"))
    }

    @Test fun unreachableHostShowsCleanReconnectingMessage() {
        val message = friendlyMt5LoginError(
            IllegalStateException("BRIDGE_UNREACHABLE: https://old.lightning.ai health/discovery failed")
        )
        assertEquals("Reconnecting… check your internet and tap SIGN IN again.", message)
    }

    @Test fun managementOriginErrorIsHumanNotMt5Said() {
        val message = friendlyMt5LoginError(IllegalStateException("MANAGEMENT_API_ORIGIN is not configured in this APK."))
        assertEquals("Reconnecting… check your internet and tap SIGN IN again.", message)
    }

    @Test fun wrongPasswordStaysFriendly() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(401, "AUTH_FAILED")
        )
        assertEquals("Password not matched. Check your login ID, password and server, then try again.", message)
    }

    @Test fun invalidResponseIsHumanNotMt5Said() {
        val message = friendlyMt5LoginError(IllegalStateException("INVALID_RESPONSE"))
        assertEquals("Reconnecting… check your internet and tap SIGN IN again.", message)
    }

    @Test fun httpFailureShowsCleanReconnectingMessage() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(
                503,
                "SERVICE_CONFIGURATION_NOT_READY",
                "https://studio.lightning.ai/health/config"
            )
        )
        assertEquals("Reconnecting… check your internet and tap SIGN IN again.", message)
    }

    @Test fun fbsServerNotFoundIsExactMaskedAndNotSuccess() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(404, "SERVER_NOT_FOUND"),
            brand = "FBS", server = "FBS-Demo",
        )
        assertTrue(message.startsWith("Server not found: FBS-Demo is not the exact server"))
        assertTrue(message.contains("Check the exact server and Demo/Live mode"))
        assertTrue(message.contains("You are not signed in"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("Wrong server"))
    }

    @Test fun serverNotFoundDetailMapsToExactServerModeMessage() {
        val message = friendlyMt5LoginError(
            IllegalStateException(
                "SERVER_NOT_FOUND: terminal could not find the requested server for login 12345678"
            ),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertTrue(message.contains("FBS-Real is not the exact server for this FBS Live account"))
        assertFalse(message.contains("12345678"))
        assertFalse(message.contains("upload", ignoreCase = true))
    }

    @Test fun noConnectionAndDisabledAreExactNotReconnecting() {
        val noConn = friendlyMt5LoginError(
            IllegalStateException("NO_CONNECTION: Terminal could not connect"),
            brand = "FBS", server = "FBS-Demo",
        )
        assertTrue(noConn.startsWith("Terminal could not connect to FBS FBS-Demo"))
        assertTrue(noConn.contains("You are not signed in"))
        val disabled = friendlyMt5LoginError(
            IllegalStateException("ACCOUNT_DISABLED"), brand = "FBS", server = "FBS-Real",
        )
        assertTrue(disabled.contains("FBS reported this account as disabled"))
    }

    @Test fun rawDetailMasksLoginId() {
        val message = friendlyMt5LoginError(
            IllegalStateException("odd terminal detail for 12345678")
        )
        assertFalse(message.contains("12345678"))
        assertTrue(message.contains("••••"))
    }
}

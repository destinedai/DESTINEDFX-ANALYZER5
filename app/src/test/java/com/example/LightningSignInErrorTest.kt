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
        assertTrue(message.startsWith("Server not found on the terminal: FBS-Demo"))
        assertTrue(message.contains("FBS sign-in could not connect"))
        assertTrue(message.contains("You are not signed in"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("Wrong server"))
    }

    @Test fun serversDatMissingDetailMapsToExactServerMessage() {
        val message = friendlyMt5LoginError(
            IllegalStateException(
                "SERVER_NOT_FOUND: servers.dat lacks FBS-Real for login 12345678"
            ),
            brand = "FBS", server = "FBS-Real",
        )
        assertTrue(message.contains("FBS-Real is not in the terminal server list"))
        assertFalse(message.contains("12345678"))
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
    @Test fun serversDatUploadErrorIsExactMaskedAndNotSignedIn() {
        val message = friendlyMt5LoginError(
            IllegalStateException(
                "SERVERS_DAT_WOULD_REMOVE_EXISTING: would remove Deriv-Demo for 12345678"
            ),
            brand = "FBS", server = "FBS-Real",
        )
        assertTrue(message.startsWith("Server list not updated:"))
        assertTrue(message.contains("You are not signed in"))
        assertFalse(message.contains("12345678"))
    }
}

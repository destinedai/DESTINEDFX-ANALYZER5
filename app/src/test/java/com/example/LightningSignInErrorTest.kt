package com.example

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.friendlyMt5LoginError
import org.junit.Assert.assertEquals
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
}

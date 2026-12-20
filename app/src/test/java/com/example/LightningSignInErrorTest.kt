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

    @Test fun unreachableBridgeKeepsExactReason() {
        val message = friendlyMt5LoginError(
            IllegalStateException("BRIDGE_UNREACHABLE: https://old.lightning.ai health/discovery failed")
        )
        assertTrue(message.contains("BRIDGE_UNREACHABLE"))
        assertTrue(message.contains("https://old.lightning.ai"))
    }

    @Test fun wrongPasswordStaysFriendly() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(401, "AUTH_FAILED")
        )
        assertEquals("Wrong login, password, or server. Check and try again.", message)
    }

    @Test fun httpFailureShowsEndpointAndStatus() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(
                503,
                "SERVICE_CONFIGURATION_NOT_READY",
                "https://studio.lightning.ai/health/config"
            )
        )
        assertTrue(message.contains("HTTP 503"))
        assertTrue(message.contains("SERVICE_CONFIGURATION_NOT_READY"))
        assertTrue(message.contains("https://studio.lightning.ai/health/config"))
    }
}

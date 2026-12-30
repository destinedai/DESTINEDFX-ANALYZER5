package com.example

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.friendlyMt5LoginError
import com.example.ui.bot.mt5PlatformBlockMessage
import com.example.ui.mt5LoginRetryable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LightningSignInErrorTest {
    @Test fun alreadyActiveAccountTellsUserToSwitch() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(409, "PAIRING_TERMINAL_ALREADY_ACTIVE"),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        // Recovery must be the on-screen action, not a dashboard tab that
        // only exists once connected.
        assertTrue(message.contains("SIGN OUT ACTIVE ACCOUNT"))
        assertTrue(message.contains("Deriv Demo Deriv-Demo"))
        assertFalse(message.contains("ACCOUNT > SWITCH ACCOUNT"))
    }

    @Test fun unreachableHostShowsExactMaskedErrorNotGenericReconnecting() {
        val message = friendlyMt5LoginError(
            IllegalStateException("BRIDGE_UNREACHABLE: https://old.lightning.ai health/discovery failed for 12345678"),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(message.startsWith("Sign-in service unreachable for Deriv Demo Deriv-Demo"))
        assertTrue(message.contains("BRIDGE_UNREACHABLE"))
        assertTrue(message.contains("You are not signed in"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("12345678"))
    }

    @Test fun managementOriginErrorIsExactNotGenericReconnecting() {
        val message = friendlyMt5LoginError(
            IllegalStateException("MANAGEMENT_API_ORIGIN is not configured in this APK."),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(message.startsWith("Sign-in service is not ready for Deriv Demo"))
        assertTrue(message.contains("MANAGEMENT_API_ORIGIN"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("MT5 said"))
    }

    @Test fun wrongPasswordStaysFriendly() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(401, "AUTH_FAILED")
        )
        assertEquals("Password not matched. Check your login ID, password and server, then try again.", message)
    }

    @Test fun invalidResponseIsExactNotGenericReconnecting() {
        val message = friendlyMt5LoginError(
            IllegalStateException("INVALID_RESPONSE"),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(message.contains("INVALID_RESPONSE"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("MT5 said"))
    }

    @Test fun httpFailureShowsExactCodeAndStatusNotGenericReconnecting() {
        val message = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(
                503,
                "SERVICE_CONFIGURATION_NOT_READY",
                "https://studio.lightning.ai/health/config"
            ),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(message.contains("HTTP 503"))
        assertTrue(message.contains("SERVICE_CONFIGURATION_NOT_READY"))
        assertFalse(message.contains("Reconnecting"))
        assertFalse(message.contains("studio.lightning.ai"))
    }

    @Test fun derivDemoSnapshotCodesAreExactNotGenericReconnecting() {
        val cases = mapOf(
            "MT5_TERMINAL_OFFLINE" to "terminal is offline",
            "MT5_HEARTBEAT_STALE" to "heartbeat is stale",
            "MT5_TERMINAL_DISCONNECTED" to "reports disconnected",
            "MT5_BROKER_IDENTITY_UNVERIFIED" to "identity did not pass validation",
            "MT5_ACCOUNT_IDENTITY_UNVERIFIED" to "identity is not verified",
            "NO_ERROR_DETAIL" to "no error detail",
        )
        cases.forEach { (code, phrase) ->
            val message = friendlyMt5LoginError(
                IllegalStateException(code), brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
            )
            assertTrue("$code -> $message", message.contains(phrase, true))
            assertTrue("$code -> $message", message.contains("Deriv"))
            assertFalse("$code -> $message", message.contains("Reconnecting"))
        }
        val blank = friendlyMt5LoginError(
            IllegalStateException(""), brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(blank.contains("no error detail"))
        assertFalse(blank.contains("Reconnecting"))
    }

    @Test fun mt4PlatformErrorIsExactAndPasswordNotSent() {
        val message = friendlyMt5LoginError(
            IllegalStateException("PLATFORM_MT4_UNSUPPORTED: FBS-Real-5"),
            brand = "FBS", server = "FBS-Real-5", mode = "LIVE",
        )
        assertTrue(message.contains("FBS-Real-5"))
        assertTrue(message.contains("MT4 account cannot sign in here"))
        assertTrue(message.contains("password was not sent"))
    }

    @Test fun onlyTransientTransportIsAutoRetried() {
        assertTrue(mt5LoginRetryable(IllegalStateException("BRIDGE_UNREACHABLE: host down")))
        assertTrue(mt5LoginRetryable(
            MT5RemoteBridgeClient.BridgeHttpException(503, "MAIN_BRIDGE_OFFLINE")))
        assertFalse(mt5LoginRetryable(
            MT5RemoteBridgeClient.BridgeHttpException(503, "SERVICE_CONFIGURATION_NOT_READY")))
        assertFalse(mt5LoginRetryable(
            MT5RemoteBridgeClient.BridgeHttpException(401, "WRONG_CREDENTIALS")))
        assertFalse(mt5LoginRetryable(IllegalStateException("SERVER_NOT_FOUND")))
        assertFalse(mt5LoginRetryable(IllegalStateException("PLATFORM_MT4_UNSUPPORTED")))
        assertFalse(mt5LoginRetryable(IllegalStateException("MANAGEMENT_API_ORIGIN missing")))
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
            IllegalStateException("odd detail for 12345678")
        )
        assertFalse(message.contains("12345678"))
        assertTrue(message.contains("••••"))
    }

    @Test fun fbsDemoMt4BlockDirectsToDemoMt5NeverLive() {
        val demo = mt5PlatformBlockMessage("FBS", "FBSInc2-Demo2", "DEMO")
        assertTrue(demo.contains("FBS Demo MT5"))
        assertTrue(demo.contains("FBS-Demo"))
        assertFalse(demo.contains("FBS Live"))
        assertTrue(demo.contains("password was not sent"))
        // Mode inferred from the catalogued server when caller omits it.
        assertTrue(mt5PlatformBlockMessage("FBS", "FBSInc2-Demo2").contains("FBS Demo MT5"))
        val live = mt5PlatformBlockMessage("FBS", "FBS-Real-5", "LIVE")
        assertTrue(live.contains("FBS Live MT5"))
        assertTrue(live.contains("server FBS-Real)"))
        assertTrue(mt5PlatformBlockMessage("FBS", "FBS-Real-5").contains("FBS Live MT5"))
        // Friendly-error path carries the mode through too.
        val viaError = friendlyMt5LoginError(
            IllegalStateException("PLATFORM_MT4_UNSUPPORTED: FBSInc2-Demo2"),
            brand = "FBS", server = "FBSInc2-Demo2", mode = "DEMO",
        )
        assertTrue(viaError.contains("FBS Demo MT5"))
        assertFalse(viaError.contains("FBS Live"))
    }
}

package com.example

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.MT5_SIGN_IN_POLL_BUDGET_MS
import com.example.ui.friendlyMt5LoginError
import com.example.ui.bot.mt5PlatformBlockMessage
import com.example.ui.mt5LoginRetryNeedsJobGuard
import com.example.ui.mt5LoginRetryable
import com.example.ui.mt5SignInStageMessage
import com.example.ui.mt5SignInStageTimeoutMessage
import com.example.ui.mt5SignInTerminalFailure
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

    @Test fun connectionClosedIsTransportNeverMt5Said() {
        // v1.0.92 phone proof: FBS Live FBS-Real showed
        // "MT5 said: connection closed" for a bridge transport close.
        val raw = friendlyMt5LoginError(
            java.io.IOException("connection closed"),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertEquals(
            "Connection closed before sign-in completed for FBS Live FBS-Real. " +
                "Tap SIGN IN again — you are not signed in.",
            raw,
        )
        assertFalse(raw.contains("MT5 said"))
        val wrapped = MT5RemoteBridgeClient.wrapBridgeTransport(
            "/v1/app/login", java.io.IOException("connection closed"),
        )
        assertTrue(wrapped is MT5RemoteBridgeClient.BridgeTransportException)
        assertTrue(wrapped.message!!.contains("BRIDGE_TRANSPORT_CLOSED"))
        assertTrue(wrapped.message!!.contains("stage=LOGIN"))
        assertEquals(raw, friendlyMt5LoginError(
            wrapped, brand = "FBS", server = "FBS-Real", mode = "LIVE",
        ))
        // Terminal-side NO_CONNECTION keeps its exact meaning.
        val terminal = friendlyMt5LoginError(
            IllegalStateException("NO_CONNECTION: Connection closed"),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertTrue(terminal.startsWith("Terminal could not connect to FBS FBS-Real"))
    }

    @Test fun transportCloseIsRetryableOnlyWithJobGuard() {
        val wrapped = MT5RemoteBridgeClient.wrapBridgeTransport(
            "/v1/app/login", java.net.SocketException("Connection reset"),
        )
        assertTrue(mt5LoginRetryable(wrapped))
        assertTrue(mt5LoginRetryNeedsJobGuard(wrapped))
        assertTrue(mt5LoginRetryable(java.io.EOFException("unexpected end of stream")))
        assertTrue(mt5LoginRetryNeedsJobGuard(java.io.EOFException()))
        assertTrue(mt5LoginRetryable(javax.net.ssl.SSLException("handshake failed")))
        // Pre-password DNS/unreachable: retryable, no job guard needed.
        assertTrue(mt5LoginRetryable(java.net.UnknownHostException("stale")))
        assertFalse(mt5LoginRetryNeedsJobGuard(java.net.UnknownHostException("stale")))
        assertFalse(mt5LoginRetryNeedsJobGuard(
            IllegalStateException("BRIDGE_UNREACHABLE: DNS at health/discovery stage")))
        // Definitive answers stay non-retryable.
        assertFalse(mt5LoginRetryable(IllegalStateException("NO_CONNECTION")))
    }

    @Test fun activeJobGuardMatchesExactIdentityOnly() {
        fun guard(worker: String, login: String = "12345678", server: String = "FBS-Real") =
            MT5RemoteBridgeClient.activeJobMatchesIdentity(
                workerStatus = worker, managedBrand = "FBS", managedMode = "LIVE",
                requestedLogin = login, requestedServer = server,
                brand = "FBS", mode = "LIVE", login = "12345678", server = "FBS-Real",
            )
        assertTrue(guard("QUEUED"))
        assertTrue(guard("AUTHENTICATING"))
        assertTrue(guard("READY"))
        assertFalse(guard("FAILED"))
        assertFalse(guard("QUEUED", login = "87654321"))
        assertFalse(guard("QUEUED", server = "FBS-Demo"))
    }

    @Test fun authenticatingPollsWithStageTextNeverMismatch() {
        assertEquals(90_000L, MT5_SIGN_IN_POLL_BUDGET_MS)
        assertTrue(MT5RemoteBridgeClient.signInInProgress("AUTHENTICATING", ""))
        assertTrue(MT5RemoteBridgeClient.signInInProgress("", "QUEUED"))
        assertFalse(MT5RemoteBridgeClient.signInInProgress("READY", "READY"))
        // In-progress is never a terminal failure, even with a stale
        // mismatch/heartbeat code attached.
        assertFalse(mt5SignInTerminalFailure(
            "AUTHENTICATING", "AUTHENTICATING", "MT5_ACCOUNT_PROFILE_MISMATCH"))
        assertFalse(mt5SignInTerminalFailure("QUEUED", "QUEUED", ""))
        assertFalse(mt5SignInTerminalFailure("READY", "READY", "MT5_HEARTBEAT_STALE"))
        assertTrue(mt5SignInTerminalFailure("FAILED", "FAILED", "WRONG_CREDENTIALS"))
        assertTrue(mt5SignInTerminalFailure(
            "READY", "READY", "MT5_ACCOUNT_PROFILE_MISMATCH"))
        val stage = mt5SignInStageMessage(
            brand = "FBS", mode = "LIVE", server = "FBS-Real",
            workerStatus = "AUTHENTICATING", managedState = "AUTHENTICATING",
            elapsedSeconds = 12,
        )
        assertTrue(stage.contains("FBS Live FBS-Real"))
        assertTrue(stage.contains("terminal authenticating"))
        assertFalse(stage.contains("SIGN OUT"))
        val timeout = mt5SignInStageTimeoutMessage(
            brand = "FBS", mode = "LIVE", server = "FBS-Real",
            workerStatus = "AUTHENTICATING", managedState = "AUTHENTICATING",
        )
        assertTrue(timeout.contains("has not completed"))
        assertTrue(timeout.contains("you are not signed in"))
        assertFalse(timeout.contains("SIGN OUT"))
        val inProgress = friendlyMt5LoginError(
            IllegalStateException("MT5_SIGN_IN_IN_PROGRESS: terminal sign-in is still in progress."),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertTrue(inProgress.contains("still in progress"))
        assertFalse(inProgress.contains("SIGN OUT ACTIVE ACCOUNT"))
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

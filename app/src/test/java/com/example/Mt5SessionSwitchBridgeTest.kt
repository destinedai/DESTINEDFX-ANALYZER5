package com.example

import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.trade.MT5RemoteBridgeClient.ActiveAccountSwitchDecision
import com.example.ui.friendlyMt5LoginError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Regression: one shared terminal, every broker/mode. A stale active
 * account must never trap sign-in (Deriv Demo blocked by active account,
 * FBS Live DNS) and errors must point at the on-screen sign-out action.
 */
class Mt5SessionSwitchBridgeTest {

    private fun decision(
        activeMode: String = "DEMO",
        typedMode: String = "DEMO",
        botState: String = "STOPPED",
        positions: Int? = 0,
        orders: Int? = 0,
        online: Boolean = true,
        fresh: Boolean = true,
        activeLogin: String = "11111111",
        typedLogin: String = "22222222",
        activeServer: String = "Deriv-Demo",
        typedServer: String = "Deriv-Demo",
    ) = MT5RemoteBridgeClient.activeAccountSwitchDecision(
        activeLogin = activeLogin, activeServer = activeServer, activeMode = activeMode,
        typedLogin = typedLogin, typedServer = typedServer, typedMode = typedMode,
        botState = botState, positionCount = positions, orderCount = orders,
        terminalOnline = online, heartbeatFresh = fresh,
    )

    @Test
    fun flatStoppedDifferentAccountAutoSwitchesForEveryModePair() {
        // Demo after Live, Live after Demo, Demo after Demo, Live after Live.
        for (active in listOf("DEMO", "LIVE")) for (typed in listOf("DEMO", "LIVE")) {
            assertEquals(
                "$active -> $typed",
                ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE,
                decision(activeMode = active, typedMode = typed),
            )
        }
        // Broker-to-broker: different server identity, still flat/stopped.
        assertEquals(
            ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE,
            decision(activeServer = "FBS-Real", activeMode = "LIVE", typedServer = "Deriv-Demo"),
        )
    }

    @Test
    fun sameAccountIsNotASwitch() {
        assertEquals(
            ActiveAccountSwitchDecision.SAME_ACCOUNT,
            decision(activeLogin = "22222222"),
        )
    }

    @Test
    fun runningBotOrOpenPositionsFailClosed() {
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_BOT_RUNNING,
            decision(botState = "RUNNING"),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_BOT_RUNNING,
            decision(botState = "PAUSED", activeMode = "LIVE"),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_OPEN_POSITIONS,
            decision(positions = 1),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_OPEN_POSITIONS,
            decision(orders = 2, activeMode = "LIVE", typedMode = "DEMO"),
        )
    }

    @Test
    fun unknownStateFailsClosed() {
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE,
            decision(positions = null),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE,
            decision(orders = null),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE,
            decision(online = false),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE,
            decision(fresh = false),
        )
        assertEquals(
            ActiveAccountSwitchDecision.BLOCKED_UNKNOWN_STATE,
            decision(activeLogin = ""),
        )
    }

    @Test
    fun blockedMessageNamesActiveIdentityAndRealRecoveryForEveryBroker() {
        for (brand in listOf("DERIV", "FBS", "EXNESS", "HFM", "XS")) {
            for (mode in listOf("DEMO", "LIVE")) {
                val raw = MT5RemoteBridgeClient.activeAccountBlockedMessage(
                    decision = ActiveAccountSwitchDecision.BLOCKED_OPEN_POSITIONS,
                    activeLogin = "12345066", activeServer = "Deriv-Demo",
                    activeMode = "DEMO", activeCompany = "Deriv.com Limited",
                    botState = "STOPPED", positionCount = 1, orderCount = 0,
                    brokerBrand = brand, accountMode = mode, server = "Exact-Server",
                )
                val message = friendlyMt5LoginError(
                    IllegalStateException(raw), brand = brand,
                    server = "Exact-Server", mode = mode,
                )
                assertTrue("$brand/$mode: $message", message.contains("SIGN OUT ACTIVE ACCOUNT"))
                assertTrue(message.contains("Deriv-Demo"))
                assertTrue(message.contains("***066"))
                assertFalse(message.contains("12345066"))
                assertFalse(message.contains("ACCOUNT > SWITCH ACCOUNT"))
            }
        }
    }

    @Test
    fun dnsFailureIsExactStageWithRecoveryAndPasswordNotSent() {
        val message = friendlyMt5LoginError(
            IllegalStateException(
                "BRIDGE_UNREACHABLE: sign-in service DNS at health/discovery stage " +
                    "for FBS LIVE FBS-Real; password was not sent"
            ),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertTrue(message.contains("FBS Live FBS-Real"))
        assertTrue(message.contains("DNS"))
        assertTrue(message.contains("password was not sent", true))
        assertTrue(message.contains("SIGN IN again"))
        assertFalse(message.contains("ts.net"))
        assertFalse(message.contains("Reconnecting"))
        // Raw UnknownHostException classifies the same way.
        val raw = friendlyMt5LoginError(
            UnknownHostException("destinedfx-instabox-1.tail9f4bfe.ts.net"),
            brand = "FBS", server = "FBS-Real", mode = "LIVE",
        )
        assertFalse(raw.contains("ts.net"))
    }

    @Test
    fun reachabilityStageClassification() {
        assertEquals("DNS", MT5RemoteBridgeClient.bridgeReachabilityStage(UnknownHostException("x")))
        assertEquals("TIMEOUT", MT5RemoteBridgeClient.bridgeReachabilityStage(SocketTimeoutException()))
        assertEquals("CONNECT", MT5RemoteBridgeClient.bridgeReachabilityStage(ConnectException()))
        assertEquals(
            "HTTP 502",
            MT5RemoteBridgeClient.bridgeReachabilityStage(
                MT5RemoteBridgeClient.BridgeHttpException(502, "BAD_GATEWAY")
            ),
        )
    }

    @Test
    fun funnelOriginValidation() {
        assertTrue(MT5RemoteBridgeClient.isLightningBridgeOrigin("https://destinedfx-instabox-1.tail9f4bfe.ts.net"))
        assertTrue(MT5RemoteBridgeClient.isLightningBridgeOrigin("https://destinedfx-instabox-1.tail9f4bfe.ts.net:443"))
        assertFalse(MT5RemoteBridgeClient.isLightningBridgeOrigin("https://destinedfx-instabox-1.tail9f4bfe.ts.net:8000"))
        assertFalse(MT5RemoteBridgeClient.isLightningBridgeOrigin("http://destinedfx-instabox-1.tail9f4bfe.ts.net"))
        assertFalse(MT5RemoteBridgeClient.isLightningBridgeOrigin("https://evil.example.com:8000"))
        assertTrue(MT5RemoteBridgeClient.isLightningBridgeOrigin("https://8000-studio.cloudspaces.litng.ai"))
    }
}

package com.example.ui

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.MyApplication
import com.example.data.trade.MT5RemoteBridgeClient
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TradeReviewTabTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun snapshot(mode: String, server: String) = MT5RemoteBridgeClient.Snapshot(
        managedState = "READY",
        accessType = "TRADE",
        profileMode = mode,
        connected = true,
        terminalOnline = true,
        heartbeatFresh = true,
        state = "READY",
        account = "",
        actualLogin = "123456",
        actualServer = server,
        actualAccountMode = mode,
        liveAuthorized = false,
        tradeAllowed = true,
        terminalConnected = true,
        accountVerified = true,
        brokerIdentityVerified = true,
        currency = "USD",
        balance = 1_000.0,
        equity = 1_000.0,
        margin = 0.0,
        freeMargin = 1_000.0,
        marginLevel = 0.0,
        leverage = 100,
        positions = emptyList(),
        activeOrders = emptyList(),
        closedDeals = emptyList(),
        snapshotsValid = true,
        lastSignal = null,
        newsVerdict = null,
        raw = JSONObject(),
    )

    @Test
    fun `Trade Review opens on the verified Bot account mode`() {
        val context = ApplicationProvider.getApplicationContext<MyApplication>()
        val viewModel = DestinedFXViewModel(context)
        viewModel.adoptVerifiedMt5AccountProfile("FBS", "DEMO")

        composeRule.setContent {
            TradeReviewTab(
                viewModel = viewModel,
                onOpenLogin = {},
                loadSnapshot = { mode -> snapshot(mode, if (mode == "DEMO") "FBS-Demo" else "FBS-Real") },
            )
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("trade_review_toggle_demo").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("trade_review_toggle_demo").assertIsSelected()
        composeRule.onNodeWithTag("trade_review_toggle_real").performClick()
        composeRule.onNodeWithTag("trade_review_toggle_real").assertIsSelected()
    }
}

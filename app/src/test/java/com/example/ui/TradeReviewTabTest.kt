package com.example.ui

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.MyApplication
import com.example.data.trade.MT5RemoteBridgeClient
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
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

    private fun snapshot(
        mode: String,
        server: String,
        connected: Boolean = true,
        closedDeals: List<JSONObject> = emptyList(),
    ) = MT5RemoteBridgeClient.Snapshot(
        managedState = "READY",
        accessType = "TRADE",
        profileMode = mode,
        connected = connected,
        terminalOnline = connected,
        heartbeatFresh = true,
        state = "READY",
        account = "",
        actualLogin = "123456",
        actualServer = server,
        actualAccountMode = mode,
        liveAuthorized = false,
        tradeAllowed = true,
        terminalConnected = connected,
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
        closedDeals = closedDeals,
        snapshotsValid = true,
        lastSignal = null,
        newsVerdict = null,
        raw = JSONObject(),
    )

    @Test
    fun `Trade Review follows the Bot account with no own toggle`() {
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
            composeRule.onAllNodesWithTag("trade_review_mode").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("trade_review_mode").assertTextContains("DEMO")
        assertNoTag("trade_review_toggle_demo")
        assertNoTag("trade_review_toggle_real")
        assertNoTag("trade_review_real_card")
        assertNoTag("trade_review_demo_card")
        // Bot account switch moves Review immediately.
        viewModel.adoptVerifiedMt5AccountProfile("FBS", "LIVE")
        // Wait for the mode text itself to flip; today_card already exists
        // in DEMO, so waiting on it would race the recomposition.
        composeRule.waitUntil(5_000) {
            runCatching {
                composeRule.onNodeWithTag("trade_review_mode").assertTextContains("LIVE")
            }.isSuccess
        }
    }

    private fun closedDeal(ticket: String, symbol: String) = JSONObject()
        .put("ticket", ticket)
        .put("symbol", symbol)
        .put("direction", "BUY")
        .put("volume", 0.01)
        .put("entry_price", 100.0)
        .put("price", 101.0)
        .put("profit", 5.0)
        .put("opened_at", Instant.now().minusSeconds(3600).toString())
        .put("closed_at", Instant.now().toString())

    private fun setTab(loadSnapshot: suspend (String) -> MT5RemoteBridgeClient.Snapshot?): DestinedFXViewModel {
        val context = ApplicationProvider.getApplicationContext<MyApplication>()
        val viewModel = DestinedFXViewModel(context)
        viewModel.adoptVerifiedMt5AccountProfile("FBS", "DEMO")
        composeRule.setContent {
            TradeReviewTab(viewModel = viewModel, onOpenLogin = {}, loadSnapshot = loadSnapshot)
        }
        return viewModel
    }

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) {
        composeRule.waitUntil(timeoutMs) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertNoTag(tag: String) {
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
            .also { org.junit.Assert.assertTrue("$tag should be absent", it.isEmpty()) }
    }

    @Test
    fun `load failure is an error with retry, not a login prompt`() {
        setTab { throw IllegalStateException("terminal unreachable") }
        waitForTag("trade_review_error")
        composeRule.onNodeWithTag("trade_review_retry").assertExists()
        assertNoTag("trade_review_login_prompt")
        assertNoTag("trade_review_no_trades")
    }

    @Test
    fun `load timeout is an error, not a login prompt`() {
        setTab { delay(60_000L); null }
        // Production load timeout is 10s; wait strictly longer so the
        // assertion cannot race the timeout it is proving.
        waitForTag("trade_review_error", timeoutMs = 20_000)
        assertNoTag("trade_review_login_prompt")
    }

    @Test
    fun `offline account with a login is an error, not a login prompt`() {
        setTab { mode -> snapshot(mode, "FBS-Demo", connected = false) }
        waitForTag("trade_review_error")
        assertNoTag("trade_review_login_prompt")
        assertNoTag("trade_review_no_trades")
    }

    @Test
    fun `no paired login still shows the login prompt`() {
        setTab { null }
        waitForTag("trade_review_login_prompt")
        assertNoTag("trade_review_error")
    }

    @Test
    fun `ready account with no trades is empty, not an error`() {
        setTab { mode -> snapshot(mode, if (mode == "DEMO") "FBS-Demo" else "FBS-Real") }
        waitForTag("trade_review_list")
        // Closed-only spec: no dead ALL/CLOSED RESULT filter chips.
        assertNoTag("trade_review_filter_result_ALL")
        assertNoTag("trade_review_filter_result_CLOSED")
        composeRule.onNodeWithTag("trade_review_list")
            .performScrollToNode(hasTestTag("trade_review_no_trades"))
        composeRule.onNodeWithTag("trade_review_no_trades").assertExists()
        assertNoTag("trade_review_error")
        assertNoTag("trade_review_login_prompt")
    }

    @Test
    fun `symbol filter does not leak across a mode switch`() {
        val viewModel = setTab { mode ->
            if (mode == "DEMO") {
                snapshot(mode, "FBS-Demo", closedDeals = listOf(closedDeal("1", "BTCUSD")))
            } else {
                snapshot(mode, "FBS-Real", closedDeals = listOf(closedDeal("2", "XAUUSD")))
            }
        }
        waitForTag("trade_review_filter_symbol_BTCUSD")
        composeRule.onNodeWithTag("trade_review_filter_symbol_BTCUSD")
            .performScrollTo().performClick()
        composeRule.onNodeWithTag("trade_review_filter_symbol_BTCUSD").assertIsSelected()

        viewModel.adoptVerifiedMt5AccountProfile("FBS", "LIVE")

        // The DEMO BTCUSD filter must reset instead of hiding every REAL trade.
        waitForTag("trade_review_filter_symbol_XAUUSD")
        composeRule.onNodeWithTag("trade_review_filter_symbol_ALL").assertIsSelected()
        assertNoTag("trade_review_filter_symbol_BTCUSD")
    }
}

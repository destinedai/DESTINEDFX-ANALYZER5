package com.example.ui.bot

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.DestinedFXTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h560dp")
class BotTradingDashboardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun ui(connected: Boolean, scanner: BotScannerUi = BotScannerUi()) = BotTradingUi(
        account = BotAccountUi(
            broker = "FBS", login = "123456", server = "FBS-Demo", mode = "DEMO",
            currency = "USD", balance = 10_000.0, equity = 10_000.0, connected = connected,
        ),
        positions = emptyList(),
        history = emptyList(),
        primarySymbol = "EURUSD",
        quote = BotQuoteUi("EURUSD", 1.1000, 1.1002, 5, System.currentTimeMillis()),
        scanner = scanner,
    )

    @Test
    fun startEnabledOnlyWhenConnectedAndStopped() {
        assertFalse(botStartEnabled(connected = false, busy = false, pending = false, state = "STOPPED"))
        assertTrue(botStartEnabled(connected = true, busy = false, pending = false, state = "STOPPED"))
        assertFalse(botStartEnabled(connected = true, busy = false, pending = false, state = "RUNNING"))
        assertFalse(botStartEnabled(connected = true, busy = true, pending = false, state = "STOPPED"))
        assertFalse(botStartEnabled(connected = true, busy = false, pending = true, state = "STOPPED"))
    }

    @Test
    fun startButtonDisabledWhileOffline() {
        composeRule.setContent {
            DestinedFXTheme { BotTradingDashboard(ui = ui(connected = false), botState = "STOPPED") }
        }
        composeRule.onNodeWithTag("bot_reconnecting").assertIsDisplayed()
        composeRule.onNodeWithTag("bot_start").assertIsNotEnabled()
    }

    @Test
    fun startButtonEnabledWhenConnected() {
        composeRule.setContent {
            DestinedFXTheme { BotTradingDashboard(ui = ui(connected = true), botState = "STOPPED") }
        }
        composeRule.onNodeWithTag("bot_start").assertIsEnabled()
    }

    @Test
    fun nonFiniteScoresNeverRenderAsNaN() {
        assertEquals("—", botScoreText(Double.NaN))
        assertEquals("—", botScoreText(Double.POSITIVE_INFINITY))
        assertEquals("82", botScoreText(82.4))

        composeRule.setContent {
            DestinedFXTheme {
                BotTradingDashboard(
                    ui = ui(
                        connected = true,
                        scanner = BotScannerUi(
                            status = "Scanning",
                            focusSymbol = "XAUUSD",
                            focusTier = "A",
                            focusScore = Double.NaN,
                            top = listOf(
                                BotScannerRankUi("XAUUSD", Double.NaN, "BUY"),
                                BotScannerRankUi("BTCUSD", Double.POSITIVE_INFINITY, "SELL"),
                            ),
                        ),
                    ),
                    botState = "RUNNING",
                )
            }
        }
        composeRule.onNodeWithTag("bot_scanner").assertIsDisplayed()
        composeRule.onAllNodesWithText("NaN", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("Infinity", substring = true).assertCountEquals(0)
    }

    @Test
    fun malformedScannerScoresAreSanitizedAtParse() {
        val raw = JSONObject().put(
            "scanner",
            JSONObject()
                .put("status", "Scanning")
                .put(
                    "top",
                    JSONArray().put(
                        JSONObject().put("symbol", "XAUUSD").put("score", "NaN").put("bias", "BUY")
                    ),
                )
                .put(
                    "brain",
                    JSONObject()
                        .put("focus_symbol", "XAUUSD")
                        .put("focus_score", "Infinity")
                        .put("closed_score", "NaN"),
                ),
        )
        val snapshot = MT5RemoteBridgeClient.Snapshot(
            managedState = "READY", accessType = "TRADE", profileMode = "DEMO",
            connected = true, terminalOnline = true, heartbeatFresh = true,
            state = "READY", account = "", actualLogin = "123456",
            actualServer = "FBS-Demo", actualAccountMode = "DEMO",
            liveAuthorized = false, tradeAllowed = true, terminalConnected = true,
            accountVerified = true, brokerIdentityVerified = true, currency = "USD",
            balance = 1_000.0, equity = 1_000.0, margin = 0.0, freeMargin = 1_000.0,
            marginLevel = 0.0, leverage = 100, positions = emptyList(),
            activeOrders = emptyList(), closedDeals = emptyList(), snapshotsValid = true,
            lastSignal = null, newsVerdict = null, raw = raw,
        )
        val parsed = botTradingUi(snapshot)
        assertTrue(parsed.scanner.top.single().score.isFinite())
        assertTrue(parsed.scanner.focusScore.isFinite())
        assertTrue(parsed.scanner.closedScore.isFinite())
    }

    @Test
    fun longScannerCardCannotSqueezeOutTabContentOrNav() {
        val top = (1..12).map { BotScannerRankUi("SYM$it", 90.0 - it, "BUY") }
        composeRule.setContent {
            DestinedFXTheme {
                BotTradingDashboard(
                    ui = ui(
                        connected = true,
                        scanner = BotScannerUi(
                            status = "Scanning",
                            insight = "Long insight ".repeat(30),
                            top = top,
                        ),
                    ),
                    botState = "RUNNING",
                )
            }
        }
        composeRule.onNodeWithTag("bot_start").assertIsDisplayed()
        composeRule.onNodeWithTag("bot_tab_quotes").assertIsDisplayed()
        val scannerHeightPx = composeRule.onNodeWithTag("bot_scanner")
            .fetchSemanticsNode().boundsInRoot.height
        val scannerHeightDp = scannerHeightPx / composeRule.density.density
        // Capped at 168dp however long the ranking is, at any density.
        assertTrue("scanner height ${scannerHeightDp}dp exceeds cap", scannerHeightDp <= 175f)
    }
}

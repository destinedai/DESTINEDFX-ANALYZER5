package com.example

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.broker.HostProfile
import com.example.ui.DestinedFXBottomBar
import com.example.ui.DestinedFXScreen
import com.example.ui.theme.DestinedFXTheme
import com.example.ui.bot.BotAccountUi
import com.example.ui.bot.BotQuoteUi
import com.example.ui.bot.BotTradingDashboard
import com.example.ui.bot.BotTradingUi
import com.example.ui.bot.ConnectOutcome
import com.example.ui.bot.MetaTraderBrokerFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class ThreeTabUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun bottomBarShowsExactlyTheThreePrimaryTabs() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    DestinedFXBottomBar(selectedScreen = DestinedFXScreen.Analyzer, onSelect = {})
                }
            }
        }

        composeRule.onNodeWithTag("bottom_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_chart").assertExists()
        composeRule.onNodeWithTag("nav_tab_bot").assertExists()
        composeRule.onNodeWithTag("nav_tab_trade_review").assertExists()
        composeRule.onNodeWithTag("nav_tab_settings").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_tab_home").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_tab_brokers").assertDoesNotExist()
    }

    @Test
    fun failedLoginStaysOnTheLoginFormAndShowsTheFailure() {
        val app = ApplicationProvider.getApplicationContext<MyApplication>()
        composeRule.setContent {
            DestinedFXTheme {
                MetaTraderBrokerFlow(
                    secrets = app.secretsManager,
                    context = app,
                    hostProfile = HostProfile.EPHEMERAL,
                    onGrantAccess = { _, _ -> null },
                    onConnect = { _, _, _ -> ConnectOutcome.Failed("TEST_REJECT", "Login rejected by test.") },
                    onRefreshAccount = { _, _ -> null },
                    onAccountCommand = { _, _, _, _ -> "" },
                    onEmergencyStop = { _, _ -> "" },
                    onAcceptDemo = { _, _ -> "" },
                    onArmLive = { _, _, _, _ -> "" },
                    onClose = {},
                )
            }
        }

        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performTextInput("111637858")
        composeRule.onNodeWithTag("field_password").performTextInput("not-the-password")
        composeRule.onNodeWithTag("server_field").performTextInput("FBS-Demo")
        composeRule.onNodeWithTag("login_button").assertIsEnabled()
        composeRule.onNodeWithTag("login_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("login_button").performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("connect_error"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("connect_error").assertTextContains("Login rejected by test.")
        composeRule.onNodeWithTag("login_button").assertIsDisplayed()
        composeRule.onNodeWithTag("bot_balance").assertDoesNotExist()
    }

    @Test
    fun dashboardStartAndStopButtonsDriveTheVisibleBotState() {
        val botState = mutableStateOf("STOPPED")
        val ui = BotTradingUi(
            account = BotAccountUi(
                broker = "FBS", login = "111637858", server = "FBS-Demo", mode = "DEMO",
                currency = "USD", balance = 10_000.0, equity = 10_000.0, connected = true,
            ),
            positions = emptyList(),
            history = emptyList(),
            primarySymbol = "EURUSD",
            quote = BotQuoteUi("EURUSD", 1.1000, 1.1002, 5, System.currentTimeMillis()),
        )
        composeRule.setContent {
            DestinedFXTheme {
                BotTradingDashboard(
                    ui = ui,
                    botState = botState.value,
                    onStartBot = { botState.value = "RUNNING"; "Bot armed. No order was sent." },
                    onStopBot = { botState.value = "STOPPED"; "Bot stopped." },
                    onContinueBot = { botState.value = "RUNNING"; "Bot continued." },
                )
            }
        }

        composeRule.onNodeWithTag("bot_status").assertTextContains("BOT STATUS: Stopped")
        composeRule.onNodeWithTag("bot_start").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("bot_status").assertTextContains("BOT STATUS: Running · Scanning the market for the best pair")
        composeRule.onNodeWithTag("bot_stop").assertIsDisplayed()
        composeRule.onNodeWithTag("bot_stop").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("bot_status").assertTextContains("BOT STATUS: Stopped")
        composeRule.onNodeWithTag("bot_start").assertIsDisplayed()
    }
}

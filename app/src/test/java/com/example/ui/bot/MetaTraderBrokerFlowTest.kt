package com.example.ui.bot

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.broker.HostProfile
import com.example.security.SecretsManager
import com.example.ui.theme.DestinedFXTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.CompletableDeferred

/** UI coverage uses local fixture callbacks only; it does not connect to a broker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MetaTraderBrokerFlowTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun openFlow(
        storageAvailable: Boolean = true,
        onConnect: suspend (
            com.example.data.broker.BrokerLoginSpec,
            LoginForm,
            (ConnectStage) -> Unit,
        ) -> ConnectOutcome = { _, _, _ -> ConnectOutcome.Failed("FIXTURE", "Fixture only") },
        onAccountCommand: suspend (
            com.example.data.broker.BrokerLoginSpec,
            LoginForm,
            String,
            String?,
        ) -> String = { _, _, action, _ -> "Fixture action: $action" },
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("broker_flow_ui_fixture", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        // Injected fixture preferences are test-only; production continues using EncryptedSharedPreferences.
        val secrets = if (storageAvailable) {
            SecretsManager(context) { preferences }
        } else {
            SecretsManager(context) { throw IllegalStateException("simulated secure-storage failure") }
        }
        composeRule.setContent {
            DestinedFXTheme {
                MetaTraderBrokerFlow(
                    secrets = secrets,
                    context = context,
                    hostProfile = HostProfile.EPHEMERAL,
                    onGrantAccess = { _, _ -> "WAITING FOR SPOTWARE APPROVAL" },
                    onConnect = onConnect,
                    onSearchServers = { spec, mode, query ->
                        val brand = spec.id.removeSuffix("_MT5")
                        val exact = "$brand-${if (mode == com.example.data.broker.LoginMode.DEMO) "Demo" else "Real"}"
                        listOf(exact).filter { it.contains(query.trim(), ignoreCase = true) }
                    },
                    onRefreshAccount = { _, _ -> null },
                    onAccountCommand = onAccountCommand,
                    onEmergencyStop = { _, _ -> "Fixture emergency stop requested" },
                    onAcceptDemo = { _, _ -> "Fixture DEMO acceptance recorded" },
                    onArmLive = { _, _, _, _ -> "Fixture LIVE arming blocked" },
                    onClose = {},
                )
            }
        }
    }

    @Test
    fun thrownLoginFailureIsHumanizedAndLoginCanBeRetriedImmediately() {
        var attempts = 0
        openFlow(
            onConnect = { _, _, _ ->
                attempts += 1
                if (attempts == 1) throw IllegalStateException("HTTP 500 Timeout NullPointerException")
                ConnectOutcome.Failed(
                    "NO_CONNECTION",
                    "No internet. Check connection and DestinedFX will retry automatically."
                )
            },
        )
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("login_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Host is not ready yet. Please retry Login when it is ready.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        assertTrue(composeRule.onAllNodesWithText("HTTP 500 Timeout NullPointerException").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("login_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            attempts == 2 && composeRule.onAllNodesWithTag("login_button").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithText("No internet. Check connection and DestinedFX will retry automatically.").assertIsDisplayed()
        assertEquals(2, attempts)
    }

    @Test
    fun realLoginUsesRealCatalogServerAndStartRequiresRealMoneyConfirmation() {
        var submittedForm: LoginForm? = null
        var startCalls = 0
        openFlow(
            onConnect = { _, form, _ ->
                submittedForm = form
                ConnectOutcome.Verified(
                    accountMode = "LIVE",
                    modeMismatch = false,
                    account = VerifiedAccountDetails(
                        login = "123456",
                        server = "FBS-Real",
                        mode = "LIVE",
                        currency = "USD",
                        balance = 1000.0,
                        equity = 1000.0,
                        freeMargin = 1000.0,
                        marginLevel = 0.0,
                        leverage = 100,
                        retrievedAtMs = System.currentTimeMillis(),
                        positions = emptyList(),
                        pendingOrders = emptyList(),
                        deals = emptyList(),
                        hostProfile = HostProfile.EPHEMERAL,
                        engineState = "STOPPED",
                    ),
                )
            },
            onAccountCommand = { _, _, action, _ ->
                if (action == "START") startCalls += 1
                "Fixture action: $action"
            },
        )
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("login_mode_real").performScrollTo().performClick()
        composeRule.onNodeWithTag("field_login").assertIsEnabled().performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Real")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("login_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("account_tab_bot").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("LIVE", submittedForm?.mode?.name)
        assertEquals("FBS-Real", submittedForm?.server)
        assertEquals(AccessType.TRADE, submittedForm?.type)

        composeRule.onNodeWithTag("account_tab_bot").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("account_start").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("account_start").assertIsEnabled().performClick()
        composeRule.onNodeWithText("You are about to trade REAL money").assertIsDisplayed()
        assertEquals("REAL START must not be sent before explicit confirmation", 0, startCalls)
        composeRule.onNodeWithTag("cancel_real_trade_start").performClick()
        assertEquals(0, startCalls)

        composeRule.onNodeWithTag("account_start").performClick()
        composeRule.onNodeWithTag("confirm_real_trade_start").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { startCalls == 1 }
        assertEquals(1, startCalls)
    }

    @Test
    fun accountsBrokersLoginAndSettingsScreensAreReachable() {
        openFlow()
        composeRule.onNodeWithText("Accounts").assertIsDisplayed()
        composeRule.onNodeWithTag("flow_info").performClick()
        composeRule.onNodeWithText("Account safety").assertIsDisplayed()
        composeRule.onNodeWithText("CLOSE").performClick()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithText("MT5 account sign-in").assertIsDisplayed()
        composeRule.onNodeWithTag("mt5_mode_hint_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("mt5_server_field_help").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Server").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("mt5_login_verification_path").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("SIGN IN").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("server_field").performTextReplacement("no-match-server")
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("server_search_empty").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("login_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo")
        composeRule.onNodeWithTag("server_field").assertTextEquals("Server", "FBS-Demo")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithText("Forgot password? Use your broker app").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("broker_back").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Brokers").assertIsDisplayed()
        composeRule.onNodeWithTag("broker_back").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Accounts").assertIsDisplayed()
        composeRule.onAllNodesWithTag("settings").assertCountEquals(0)
        composeRule.onAllNodesWithTag("settings_advanced").assertCountEquals(0)
        composeRule.onAllNodesWithTag("legacy_bot_tools").assertCountEquals(0)
    }

    @Test
    fun everySupportedMt5BrokerShowsStandardLoginFieldsWithoutManualBootstrap() {
        openFlow()
        composeRule.onNodeWithTag("add_account").performClick()
        listOf(
            "DERIV" to "Deriv-Demo",
            "EXNESS" to "Exness-MT5Trial",
            "FBS" to "FBS-Demo",
            "HFM" to "HFMarketsGlobal-Demo",
        ).forEach { (brand, exactServer) ->
            composeRule.onNodeWithTag("broker_list").performScrollToNode(hasTestTag("broker_${brand}_MT5"))
            composeRule.onNodeWithTag("broker_${brand}_MT5").performClick()
            composeRule.onNodeWithText("MT5 account sign-in").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("mt5_login_fields_help").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("mt5_server_field_help").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText(
                "Select the exact server shown in your broker dashboard > MT5 > Server. " +
                    "Use the list first; enter a custom label only when your entity is not listed."
            ).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
            composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
            composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
            composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement(exactServer)
            composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.onAllNodesWithTag("server_result_$exactServer").fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag("server_result_$exactServer").performClick()
            composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
            composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
            composeRule.onNodeWithTag("broker_back").performClick()
        }
    }

    @Test
    fun customServerWithPortCanBeSavedAndUsedWithoutPresetMatch() {
        openFlow()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo:443")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().assertIsEnabled().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
    }

    @Test
    fun demoAndRealServerValuesRemainIndependentAcrossModeSwitches() {
        openFlow()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo") 
        composeRule.onNodeWithTag("server_field").assertTextEquals("Server", "FBS-Demo")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("mt5_type_trade_only").performScrollTo().assertIsDisplayed()
        // REAL MT5 credentials remain available on EPHEMERAL; account authentication and explicit REAL confirmation govern trading.
        composeRule.onNodeWithTag("login_mode_real").performScrollTo().performClick()
        composeRule.onNodeWithTag("field_login").assertIsEnabled()
        composeRule.onNodeWithTag("field_password").assertIsEnabled()
        composeRule.onNodeWithTag("server_field").assertIsEnabled()
        composeRule.onNodeWithTag("server_field")
            .assertTextEquals("Server", "Type the exact server from your broker dashboard", "")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_server_save_status").assertIsDisplayed()
        assertTrue(
            "The previous mode's success message must be cleared",
            composeRule.onAllNodesWithText("Server saved").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Real")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
        // DEMO login/password never carry into LIVE: re-enter for this mode.
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("654321")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("real-fixture-password")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()

        // Returning to DEMO restores the previously saved server, but the
        // LIVE credentials do not carry back either.
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").assertTextEquals("Server", "FBS-Demo")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("login_mode_real").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").assertTextEquals("Server", "FBS-Real")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun realTradeFieldsRemainEnabledOnEphemeralHostAndEndpointVerifierIsOnLoginScreen() {
        openFlow()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("mt5_type_trade_only").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("login_mode_real").performScrollTo().performClick()
        composeRule.onNodeWithTag("field_login").assertIsEnabled()
        composeRule.onNodeWithTag("field_password").assertIsEnabled()
        composeRule.onNodeWithTag("server_field").assertIsEnabled()
        composeRule.onNodeWithTag("field_login").assertIsEnabled().performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").assertIsEnabled().performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("server_field").assertIsEnabled().performTextReplacement("FBS-Real")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()
        composeRule.onNodeWithText("Server saved").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("verify_broker_endpoint").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("broker_endpoint_result").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("broker_endpoint_result").performScrollTo()
            .assertTextEquals("RED · NOT PUBLICLY PUBLISHED")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
    }

    @Test
    fun failedSecureServerPersistenceNeverShowsSuccessButNeverBlocksLogin() {
        openFlow(storageAvailable = false)
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo")
        composeRule.onNodeWithTag("save_mt5_server").performScrollTo().performClick()

        composeRule.onNodeWithText("Server could not be saved to encrypted storage.").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled()
    }

    @Test
    fun addAccountClearsStaleBrokerSearchInsteadOfLandingOnEmptyList() {
        openFlow()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("find_broker").performTextInput("zzzz-no-such-broker")
        composeRule.onNodeWithTag("broker_empty").assertIsDisplayed()
        composeRule.onNodeWithTag("broker_back").performClick()
        composeRule.onNodeWithText("Accounts").assertIsDisplayed()
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").assertIsDisplayed()
    }

    @Test
    fun loginControlsLockWhileSignInIsInFlight() {
        val gate = CompletableDeferred<ConnectOutcome>()
        openFlow(onConnect = { _, _, _ -> gate.await() })
        composeRule.onNodeWithTag("add_account").performClick()
        composeRule.onNodeWithTag("broker_FBS_MT5").performClick()
        composeRule.onNodeWithTag("field_login").performScrollTo().performTextInput("123456")
        composeRule.onNodeWithTag("field_password").performScrollTo().performTextInput("fixture-password")
        composeRule.onNodeWithTag("login_mode_demo").performScrollTo().performClick()
        composeRule.onNodeWithTag("server_field").performScrollTo().performTextReplacement("FBS-Demo")
        composeRule.onNodeWithTag("login_button").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("login_button").fetchSemanticsNodes().isNotEmpty()
        }
        // Mode, credentials and back are locked until the result lands, so a
        // DEMO sign-in cannot race a switch to LIVE.
        composeRule.onNodeWithTag("field_login").assertIsNotEnabled()
        composeRule.onNodeWithTag("field_password").assertIsNotEnabled()
        composeRule.onNodeWithTag("login_mode_real").assertIsNotEnabled()
        gate.complete(ConnectOutcome.Failed("FIXTURE", "Fixture only"))
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("connect_error").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("field_login").assertIsEnabled()
    }

    @Test
    fun brokerMetricsAreUnavailableWhenTheLastVerifiedSnapshotIsStaleOrFutureDated() {
        val now = 1_800_000_000_000L
        val details = VerifiedAccountDetails(
            login = "123456",
            server = "Broker-Demo",
            mode = "DEMO",
            currency = "USD",
            balance = 1_250.0,
            equity = 1_240.0,
            freeMargin = 1_100.0,
            marginLevel = 250.0,
            margin = 140.0,
            leverage = 100,
            retrievedAtMs = now - 5_000L,
        )
        assertEquals(1_250.0, displayableVerifiedAccountMetric(details.balance, details, now)!!, 0.0)
        assertEquals(140.0, displayableVerifiedAccountMetric(details.margin, details, now)!!, 0.0)
        assertNull(displayableVerifiedAccountMetric(details.balance, details, now + 16_000L))
        assertNull(displayableVerifiedAccountMetric(details.balance, details.copy(retrievedAtMs = now + 1L), now))
        assertNull(displayableVerifiedAccountMetric(Double.NaN, details, now))
        assertNull(displayableVerifiedAccountMetric(-1.0, details, now))
    }
}

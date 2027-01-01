
package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.example.ui.bot.ActiveMt5AccountUi
import com.example.ui.bot.Mt5AccountPickerScreen
import com.example.ui.bot.Mt5BrokerLoginScreen
import com.example.ui.bot.Mt5BotBrokerIds
import com.example.ui.bot.mt5ExactServerValid
import com.example.ui.bot.mt5LoginMessageIsError
import com.example.ui.bot.mt5ServerIsCustom
import com.example.ui.theme.DestinedFXTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class Mt5AccountFlowTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun pickerShowsDemoAndLiveListsInSpecOrderOnly() {
        var selected = ""
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5AccountPickerScreen(
                        onSelectBroker = { brand, mode -> selected = "$brand/$mode" },
                    )
                }
            }
        }
        assertEquals(listOf("DERIV", "FBS", "EXNESS", "HFM"), Mt5BotBrokerIds)
        composeRule.onNodeWithTag("mt5_demo_list").assertExists()
        composeRule.onNodeWithTag("mt5_live_list").assertExists()
        listOf("DEMO", "LIVE").forEach { mode ->
            Mt5BotBrokerIds.forEach { brand ->
                composeRule.onNodeWithTag("mt5_broker_${mode}_$brand").assertExists()
            }
        }
        // No extra picker surface.
        listOf("mt5_broker_search", "mt5_add_account", "mt5_saved_FBS_DEMO")
            .forEach { composeRule.onNodeWithTag(it).assertDoesNotExist() }
        composeRule.onNodeWithTag("mt5_broker_LIVE_EXNESS").performScrollTo().performClick()
        assertEquals("EXNESS/LIVE", selected)
    }

    @Test
    fun exactServerValidationIsHonest() {
        assertEquals(true, mt5ExactServerValid("Exness-MT5Trial10"))
        assertEquals(true, mt5ExactServerValid("  HFMarketsGlobal-Demo  "))
        assertEquals(false, mt5ExactServerValid(""))
        assertEquals(false, mt5ExactServerValid("Exness MT5Trial10"))
        assertEquals(false, mt5ExactServerValid("Exness-MT5Trial10:443"))
        assertEquals(false, mt5ServerIsCustom("EXNESS", "DEMO", "Exness-MT5Trial10"))
        assertEquals(true, mt5ServerIsCustom("EXNESS", "DEMO", "Exness-MT5Trial99"))
        assertEquals(false, mt5ServerIsCustom("EXNESS", "DEMO", ""))
    }

    @Test
    fun loginRequiresNumericLoginPasswordAndServerBeforeSignIn() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS",
                        mode = "DEMO",
                        initialLogin = "",
                        initialServer = "Exness-MT5Trial10",
                        busy = false,
                        message = null,
                        onModeChange = {},
                        onBack = {},
                        onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_login_field").performTextInput("12345678")
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("secret")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_server_dropdown").assertIsDisplayed()
    }

    @Test
    fun typedExactServerIsSubmittedTrimmed() {
        var submittedServer = ""
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "HFM",
                        mode = "DEMO",
                        initialLogin = "",
                        initialServer = "HFMarketsGlobal-Demo",
                        busy = false,
                        message = null,
                        onModeChange = {},
                        onBack = {},
                        onSignIn = { _, _, server, _ -> submittedServer = server },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_server_dropdown").performScrollTo().performClick()
        composeRule.onNodeWithTag("mt5_server_custom_option").performClick()
        composeRule.onNodeWithTag("mt5_server_custom_field").assertIsDisplayed()
        composeRule.onNodeWithTag("mt5_server_custom_field")
            .performTextReplacement("  HFMarketsGlobal-Demo9  ")
        composeRule.onNodeWithTag("mt5_login_field").performTextInput("12345678")
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("secret")
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().assertIsEnabled().performClick()
        assertEquals("HFMarketsGlobal-Demo9", submittedServer)
    }

    @Test
    fun fbsDemoAndLiveGetSecureSignInFormWithExactServer() {
        var submitted: List<String> = emptyList()
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "DEMO", initialLogin = "12345678",
                        initialServer = "FBS-Demo", busy = false, message = null,
                        onModeChange = {}, onBack = {},
                        onSignIn = { login, password, server, _ ->
                            submitted = listOf(login, password, server)
                        },
                    )
                }
            }
        }
        // Enabled like every broker: masked password field,
        // exact-server dropdown, real SIGN IN button, no save checkbox.
        composeRule.onNodeWithTag("mt5_login_field").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_password_field").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_server_dropdown").assertIsEnabled()
            .assertTextContains("FBS-Demo", substring = true)
        composeRule.onNodeWithTag("mt5_save_password").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("typed-secret")
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo()
            .assertIsEnabled().assertTextContains("SIGN IN", substring = true)
            .performClick()
        assertEquals(listOf("12345678", "typed-secret", "FBS-Demo"), submitted)
    }

    @Test
    fun fbsLiveFormShowsCustomServerAndNoSupportNote() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "LIVE", initialLogin = "",
                        initialServer = "FBS-Real", busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_server_dropdown").assertIsEnabled()
            .assertTextContains("FBS-Real", substring = true)
        composeRule.onNodeWithTag("mt5_server_dropdown").performScrollTo().performClick()
        // FBS Live list is long (MT5 + MT4 rows): custom option is first,
        // above the fold, so it is clickable without scrolling the menu.
        composeRule.onNodeWithTag("mt5_server_custom_option").performClick()
        composeRule.onNodeWithTag("mt5_server_custom_field").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("mt5_password_field").assertIsEnabled()
    }

    @Test
    fun exnessBlankServerDefaultsToProvenTrial10() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS", mode = "DEMO", initialLogin = "",
                        initialServer = "", busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_server_dropdown")
            .assertTextContains("Exness-MT5Trial10", substring = true)
    }

    @Test
    fun demoLoginAndPasswordNeverCarryIntoLive() {
        var mode by mutableStateOf("DEMO")
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS",
                        mode = mode,
                        initialLogin = "12345678",
                        initialServer = "Exness-MT5Trial10",
                        busy = false,
                        message = null,
                        onModeChange = { mode = it },
                        onBack = {},
                        onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("demo-secret")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_mode_live").performClick()
        // LIVE starts blank: neither the DEMO login nor its password carries.
        composeRule.onNodeWithTag("mt5_login_field").assertTextEquals("Login ID", "")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_mode_demo").performClick()
        // Back on DEMO the seeded login returns, the password does not.
        composeRule.onNodeWithTag("mt5_login_field").assertTextEquals("Login ID", "12345678")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
    }

    @Test
    fun loginControlsLockWhileSignInIsBusy() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS", mode = "DEMO", initialLogin = "12345678",
                        initialServer = "Exness-MT5Trial10", busy = true, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_mode_live").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_mode_demo").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_login_field").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_password_field").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_login_back").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
    }

    @Test
    fun pickerHasNoSearchSavedOrAddAccountSurface() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5AccountPickerScreen(onSelectBroker = { _, _ -> })
                }
            }
        }
        composeRule.onNodeWithTag("mt5_broker_DEMO_DERIV").assertExists()
        composeRule.onNodeWithTag("mt5_broker_search").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_add_account").assertDoesNotExist()
    }

    @Test
    fun savedCustomServerOpensEditableAndIsPreserved() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS",
                        mode = "DEMO",
                        initialLogin = "12345678",
                        initialServer = "Exness-MT5Trial99",
                        busy = false,
                        message = null,
                        onModeChange = {},
                        onBack = {},
                        onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        // Not in the catalog: typed field, saved value intact, not replaced
        // by the catalog default.
        composeRule.onNodeWithTag("mt5_server_custom_field").assertIsDisplayed()
            .assertTextContains("Exness-MT5Trial99", substring = true)
        composeRule.onNodeWithTag("mt5_server_dropdown").assertDoesNotExist()
    }

    @Test
    fun keyedModeToggleSeedsSavedSlotAndNeverCarriesPassword() {
        // Mirrors SimplifiedBotWorkstation: login screen keyed by
        // broker+mode, caller seeds the target slot's saved login/server.
        var mode by mutableStateOf("DEMO")
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    androidx.compose.runtime.key("EXNESS", mode) {
                        Mt5BrokerLoginScreen(
                            brand = "EXNESS",
                            mode = mode,
                            initialLogin = if (mode == "DEMO") "11111111" else "22222222",
                            initialServer = if (mode == "DEMO") "Exness-MT5Trial10" else "Exness-MT5Real9",
                            busy = false,
                            message = null,
                            onModeChange = { mode = it },
                            onBack = {},
                            onSignIn = { _, _, _, _ -> },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("mt5_login_field").assertTextEquals("Login ID", "11111111")
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("demo-secret")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_mode_live").performClick()
        // LIVE seeds its own saved login/server; demo password is gone.
        composeRule.onNodeWithTag("mt5_login_field").assertTextEquals("Login ID", "22222222")
        composeRule.onNodeWithTag("mt5_server_dropdown")
            .assertTextContains("Exness-MT5Real9", substring = true)
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_mode_demo").performClick()
        composeRule.onNodeWithTag("mt5_login_field").assertTextEquals("Login ID", "11111111")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
    }

    @Test
    fun serverNotFoundShowsExactErrorAndNoUploadUi() {
        // Everything is inside the app: SERVER_NOT_FOUND shows the exact
        // wrong-server/mode message and never an external file/upload step.
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS",
                        mode = "LIVE",
                        initialLogin = "",
                        initialServer = "FBS-Real",
                        busy = false,
                        message = "Server not found: FBS-Real is not the exact server for this " +
                            "FBS Live account. Check the exact server and Demo/Live mode from your " +
                            "FBS account, then tap SIGN IN again. You are not signed in.",
                        onModeChange = {},
                        onBack = {},
                        onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("upload_servers_dat").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_login_message", useUnmergedTree = true)
            .assertTextContains("Server not found", substring = true)
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun fbsMt4LiveServerBlocksPasswordAndSignInWithExactError() {
        var submitted = false
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "LIVE", initialLogin = "12345678",
                        initialServer = "FBS-Real-5", busy = false, message = null,
                        onModeChange = {}, onBack = {},
                        onSignIn = { _, _, _, _ -> submitted = true },
                    )
                }
            }
        }
        // Catalogued MT4 server opens with the exact platform error;
        // password is not collected and SIGN IN cannot submit.
        composeRule.onNodeWithTag("mt5_platform_block", useUnmergedTree = true)
            .assertTextContains("FBS-Real-5", substring = true)
        composeRule.onNodeWithTag("mt5_platform_block", useUnmergedTree = true)
            .assertTextContains("MT4 account cannot sign in here", substring = true)
        composeRule.onNodeWithTag("mt5_platform_block", useUnmergedTree = true)
            .assertTextContains("password was not sent", substring = true)
        composeRule.onNodeWithTag("mt5_password_field").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().assertIsNotEnabled()
        assertFalse(submitted)
        // Choosing the MT5 server from the list clears the block and
        // re-enables the password. No platform toggle exists.
        composeRule.onNodeWithTag("mt5_platform_mt5").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_platform_mt4").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_server_dropdown").performScrollTo().performClick()
        composeRule.onNodeWithTag("mt5_server_FBS-Real").performScrollTo().performClick()
        composeRule.onNodeWithTag("mt5_platform_block").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_password_field").assertIsEnabled()
    }

    @Test
    fun cataloguedServerUnderWrongModeBlocksPasswordBothWays() {
        // DEMO selected with a Live server typed exactly.
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "EXNESS", mode = "DEMO", initialLogin = "12345678",
                        initialServer = "Exness-MT5Real9", busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_mode_mismatch", useUnmergedTree = true)
            .assertTextContains("is Exness Live server, but Demo is selected", substring = true)
        composeRule.onNodeWithTag("mt5_mode_mismatch", useUnmergedTree = true)
            .assertTextContains("password was not sent", substring = true)
        composeRule.onNodeWithTag("mt5_password_field").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun activeAccountPanelShowsIdentityAndSignOutWorksOnPickerAndLogin() {
        var signedOut = 0
        val active = ActiveMt5AccountUi(
            brokerLabel = "Deriv.com Limited", modeLabel = "Demo",
            server = "Deriv-Demo", maskedLogin = "***066",
            botState = "STOPPED", positionCount = 0, orderCount = 0,
        )
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5AccountPickerScreen(
                        onSelectBroker = { _, _ -> },
                        activeAccount = active,
                        onSignOutActive = { signedOut++ },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_active_account_panel").assertExists()
        composeRule.onNodeWithTag("mt5_active_account_identity", useUnmergedTree = true)
            .assertTextContains("Deriv-Demo", substring = true)
        composeRule.onNodeWithTag("mt5_sign_out_active_account")
            .performScrollTo().performClick()
        // AlertDialog lives in its own window: wait for its semantics to
        // register under Robolectric before clicking (full-suite load).
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("mt5_sign_out_active_confirm")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("mt5_sign_out_active_confirm").performClick()
        assertEquals(1, signedOut)
    }

    @Test
    fun shownPasswordAutoHidesOnSubmitAndOnErrorMessage() {
        var message by mutableStateOf<String?>(null)
        var submitted = false
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "LIVE", initialLogin = "12345678",
                        initialServer = "FBS-Real", busy = false, message = message,
                        onModeChange = {}, onBack = {},
                        onSignIn = { _, _, _, _ -> submitted = true },
                    )
                }
            }
        }
        // Semantics can lag a frame behind state under full-suite load
        // (CI #3091): wait for the exact text instead of asserting on
        // the first frame. Assertions themselves are unchanged.
        fun awaitFieldText(expected: String) {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                try {
                    composeRule.onNodeWithTag("mt5_password_field", useUnmergedTree = true)
                        .assertTextContains(expected, substring = true)
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
        }
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("typed-secret")
        // Explicit Show makes it readable...
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("mt5_password_visibility")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("mt5_password_visibility").performClick()
        awaitFieldText("typed-secret")
        // ...submit hides it again immediately.
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().performClick()
        assertEquals(true, submitted)
        awaitFieldText("••••")
        // Show again, then an error message arrives: auto-hide again,
        // so a failure screenshot never carries a readable password.
        composeRule.onNodeWithTag("mt5_password_visibility").performScrollTo().performClick()
        awaitFieldText("typed-secret")
        composeRule.runOnIdle {
            message = "Connection closed before sign-in completed for FBS Live FBS-Real. " +
                "Tap SIGN IN again — you are not signed in."
        }
        composeRule.waitForIdle()
        awaitFieldText("••••")
        composeRule.waitUntil(timeoutMillis = 5_000) {
            try {
                composeRule.onNodeWithTag("mt5_login_message", useUnmergedTree = true)
                    .assertTextContains("Connection closed", substring = true)
                true
            } catch (_: AssertionError) {
                false
            }
        }
    }

    @Test
    fun transportFailureMessageIsErrorStageTextIsNot() {
        assertEquals(true, mt5LoginMessageIsError(
            "Connection closed before sign-in completed for FBS Live FBS-Real. " +
                "Tap SIGN IN again — you are not signed in."))
        assertEquals(true, mt5LoginMessageIsError(
            "Server not found: FBS-Real is not the exact server for this FBS Live account."))
        assertEquals(false, mt5LoginMessageIsError(
            "Signing in to FBS Live FBS-Real — terminal authenticating… 12s"))
        assertEquals(false, mt5LoginMessageIsError(
            "Sign-in service did not answer. Retrying once automatically…"))
        assertEquals(false, mt5LoginMessageIsError("Signed in in 3.2s"))
    }

    @Test
    fun loginScreenShowsActiveAccountPanelForOtherBrokerMode() {
        var signedOut = 0
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "LIVE", initialLogin = "",
                        initialServer = "FBS-Real", busy = false,
                        message = "Another MT5 account is active.",
                        onModeChange = {}, onBack = {},
                        onSignIn = { _, _, _, _ -> },
                        activeAccount = ActiveMt5AccountUi(
                            brokerLabel = "Deriv.com Limited", modeLabel = "Demo",
                            server = "Deriv-Demo", maskedLogin = "***066",
                            botState = "STOPPED", positionCount = 0, orderCount = 0,
                        ),
                        onSignOutActive = { signedOut++ },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_active_account_panel").assertExists()
        composeRule.onNodeWithTag("mt5_sign_out_active_account")
            .performScrollTo().performClick()
        // AlertDialog lives in its own window: wait for its semantics to
        // register under Robolectric before clicking (full-suite load).
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("mt5_sign_out_active_confirm")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("mt5_sign_out_active_confirm").performClick()
        assertEquals(1, signedOut)
    }
}

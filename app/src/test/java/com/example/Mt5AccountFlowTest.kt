
package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.example.data.mt5.MT5AccountSlot
import com.example.ui.bot.Mt5AccountPickerScreen
import com.example.ui.bot.Mt5BrokerLoginScreen
import com.example.ui.bot.mt5BrokerSupportNote
import com.example.ui.bot.mt5ExactServerValid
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

    private fun slots(): List<MT5AccountSlot> = listOf("FBS", "EXNESS", "HFM", "DERIV").flatMap { brand ->
        listOf("DEMO", "LIVE").map { mode ->
            MT5AccountSlot(
                accountId = "${brand}_$mode",
                broker = brand,
                platform = "MT5",
                accountMode = mode,
                login = if (brand == "FBS" && mode == "DEMO") "12345678" else "",
                server = if (brand == "FBS" && mode == "DEMO") "FBS-Demo" else "",
                accessType = "MASTER",
                connected = false,
                passwordSaved = false,
            )
        }
    }

    @Test
    fun pickerShowsFourBrokersAndEightSeparateDemoLiveSlots() {
        var selected = ""
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5AccountPickerScreen(
                        selectedMode = "DEMO",
                        query = "",
                        savedAccounts = slots(),
                        onModeChange = {},
                        onQueryChange = {},
                        onSelectBroker = { selected = it },
                        onSelectSaved = {},
                        onAddAccount = {},
                    )
                }
            }
        }
        listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { brand ->
            composeRule.onNodeWithTag("mt5_broker_$brand").assertExists()
        }
        listOf("FBS_DEMO", "FBS_LIVE", "EXNESS_DEMO", "EXNESS_LIVE", "HFM_DEMO", "HFM_LIVE", "DERIV_DEMO", "DERIV_LIVE")
            .forEach { id -> composeRule.onNodeWithTag("mt5_saved_$id").assertExists() }
        // No tested/not-tested labels: exact-server guidance only.
        composeRule.onNodeWithTag("mt5_broker_note_DERIV", useUnmergedTree = true).assertTextContains("exact server from your Deriv Demo account", substring = true)
        composeRule.onNodeWithTag("mt5_broker_note_EXNESS", useUnmergedTree = true).assertTextContains("exact server from your Exness Demo account", substring = true)
        composeRule.onNodeWithTag("mt5_broker_note_HFM", useUnmergedTree = true).assertTextContains("exact server from your HFM Demo account", substring = true)
        composeRule.onNodeWithTag("mt5_broker_note_FBS", useUnmergedTree = true).assertTextContains("exact server from your FBS Demo account", substring = true)
        composeRule.onNodeWithTag("mt5_broker_EXNESS").performClick()
        assertEquals("EXNESS", selected)
    }

    @Test
    fun supportNotesAndExactServerValidationAreHonest() {
        assertEquals(
            "Use the exact server from your Deriv Demo account.",
            mt5BrokerSupportNote("DERIV", "DEMO"),
        )
        assertEquals(
            "Use the exact server from your Exness Demo account.",
            mt5BrokerSupportNote("EXNESS", "DEMO"),
        )
        assertEquals(
            "Use the exact server from your HFM Demo account.",
            mt5BrokerSupportNote("HFM", "DEMO"),
        )
        assertEquals(
            "Use the exact server from your FBS Demo account.",
            mt5BrokerSupportNote("FBS", "DEMO"),
        )
        listOf("FBS" to "FBS", "DERIV" to "Deriv", "EXNESS" to "Exness", "HFM" to "HFM")
            .forEach { (brand, name) ->
                assertEquals(
                    "Live account — real money. Use the exact server from your $name account; START requires typing CONFIRM REAL TRADE.",
                    mt5BrokerSupportNote(brand, "LIVE"),
                )
                assertFalse(mt5BrokerSupportNote(brand, "DEMO").contains("tested", true))
                assertFalse(mt5BrokerSupportNote(brand, "LIVE").contains("tested", true))
            }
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
        composeRule.onNodeWithTag("mt5_support_note")
            .assertTextContains("exact server from your Exness Demo account", substring = true)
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
        composeRule.onNodeWithTag("mt5_support_note")
            .assertTextContains("exact server from your HFM Demo account", substring = true)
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
        // Enabled like every broker: exact-server note, masked
        // password field, exact-server dropdown, real SIGN IN button.
        composeRule.onNodeWithTag("mt5_support_note")
            .assertTextContains("exact server from your FBS Demo account", substring = true)
        composeRule.onNodeWithTag("mt5_login_field").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_password_field").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_server_dropdown").assertIsEnabled()
            .assertTextContains("FBS-Demo", substring = true)
        composeRule.onNodeWithTag("mt5_save_password").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_sign_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("typed-secret")
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo()
            .assertIsEnabled().assertTextContains("SIGN IN", substring = true)
            .performClick()
        assertEquals(listOf("12345678", "typed-secret", "FBS-Demo"), submitted)
    }

    @Test
    fun fbsLiveFormShowsTypedConfirmNoteAndCustomServer() {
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
        composeRule.onNodeWithTag("mt5_support_note")
            .assertTextContains("CONFIRM REAL TRADE", substring = true)
        composeRule.onNodeWithTag("mt5_server_dropdown").assertIsEnabled()
            .assertTextContains("FBS-Real", substring = true)
        composeRule.onNodeWithTag("mt5_server_dropdown").performScrollTo().performClick()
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
    fun addAnotherAccountClearsSearchAndShowsBrokers() {
        var query by mutableStateOf("zzzz-no-such-broker")
        var addTaps = 0
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5AccountPickerScreen(
                        selectedMode = "DEMO",
                        query = query,
                        savedAccounts = slots(),
                        onModeChange = {},
                        onQueryChange = { query = it },
                        onSelectBroker = {},
                        onSelectSaved = {},
                        onAddAccount = { addTaps++ },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_broker_DERIV").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_add_account").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { query.isEmpty() && addTaps == 1 }
        composeRule.onNodeWithTag("mt5_broker_DERIV").assertExists()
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
        composeRule.onNodeWithTag("mt5_server_custom_field")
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
        // Catalogued MT4 server opens on MT4 platform with exact error;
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
        // Switching to MT5 reseeds an MT5 server and re-enables password.
        composeRule.onNodeWithTag("mt5_platform_mt5").performScrollTo().performClick()
        composeRule.onNodeWithTag("mt5_platform_block").assertDoesNotExist()
        composeRule.onNodeWithTag("mt5_server_dropdown")
            .assertTextContains("FBS-Real", substring = true)
        composeRule.onNodeWithTag("mt5_password_field").assertIsEnabled()
    }

    @Test
    fun mt4PlatformSelectionForOtherBrokersBlocksWithoutInventedServer() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(800.dp)) {
                    Mt5BrokerLoginScreen(
                        brand = "DERIV", mode = "DEMO", initialLogin = "12345678",
                        initialServer = "Deriv-Demo", busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("mt5_password_field").performTextInput("demo-secret")
        composeRule.onNodeWithTag("mt5_sign_in").assertIsEnabled()
        composeRule.onNodeWithTag("mt5_platform_mt4").performScrollTo().performClick()
        composeRule.onNodeWithTag("mt5_platform_block", useUnmergedTree = true)
            .assertTextContains("MT4 account cannot sign in here", substring = true)
        composeRule.onNodeWithTag("mt5_password_field").assertIsNotEnabled()
        composeRule.onNodeWithTag("mt5_sign_in").performScrollTo().assertIsNotEnabled()
    }
}

package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import com.example.ui.bot.Mt5AccountPickerScreen
import com.example.ui.bot.Mt5BrokerLoginScreen
import com.example.ui.theme.DestinedFXTheme

/** Debug-only host for MT5 account-flow screenshots. No account data is shown. */
class Mt5FlowScreenshotActivity : ComponentActivity() {
    private val screenState = mutableStateOf("picker")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DestinedFXTheme {
                when (screenState.value) {
                    "deriv" -> Mt5BrokerLoginScreen(
                        brand = "DERIV", mode = "DEMO", initialLogin = "", initialServer = "",
                        busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                    "fbs" -> Mt5BrokerLoginScreen(
                        brand = "FBS", mode = "DEMO", initialLogin = "", initialServer = "",
                        busy = false, message = null,
                        onModeChange = {}, onBack = {}, onSignIn = { _, _, _, _ -> },
                    )
                    else -> Mt5AccountPickerScreen(
                        selectedMode = "DEMO", query = "", savedAccounts = emptyList(),
                        onModeChange = {}, onQueryChange = {}, onSelectBroker = {},
                        onSelectSaved = {}, onAddAccount = {},
                    )
                }
            }
        }
    }

    fun show(screen: String) {
        screenState.value = screen
    }
}

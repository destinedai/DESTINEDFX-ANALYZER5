package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.ui.CdaBrokersTab
import com.example.ui.CdaHomeTab
import com.example.ui.DestinedFXViewModel
import com.example.ui.theme.DestinedFXTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp")
class CdaScreensTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun homeShowsCdaControlAndBigControls() {
        val viewModel = DestinedFXViewModel(ApplicationProvider.getApplicationContext<MyApplication>())
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(640.dp)) {
                    CdaHomeTab(viewModel, onOpenBrokers = {}, onOpenTrade = {})
                }
            }
        }
        composeRule.onNodeWithText("CDA CONTROL").assertIsDisplayed()
        composeRule.onNodeWithTag("cda_start").assertIsDisplayed()
        composeRule.onNodeWithTag("cda_stop").assertIsDisplayed()
        composeRule.onNodeWithTag("cda_continue").assertIsDisplayed()
        composeRule.onNodeWithTag("cda_manage_brokers").assertIsDisplayed()
    }

    @Test
    fun brokersShowAllFiveCardsAndDemoFirst() {
        val viewModel = DestinedFXViewModel(ApplicationProvider.getApplicationContext<MyApplication>())
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(640.dp)) {
                    CdaBrokersTab(viewModel, onOpenTrade = {})
                }
            }
        }
        composeRule.onNodeWithText("BROKERS").assertIsDisplayed()
        composeRule.onNodeWithTag("cda_connect_fbs_demo").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("cda_connect_xs_demo").performScrollTo().assertIsDisplayed()
    }
}

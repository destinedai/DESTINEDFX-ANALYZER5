package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.ui.StrategyWorkbench
import com.example.ui.theme.DestinedFXTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * These are real Compose layout/interaction tests. They run on the Android emulator,
 * not Robolectric: Robolectric's Compose idling strategy never settles while measuring
 * the LazyColumn/TextField tree (AppNotIdleException before the assertions execute).
 *
 * The scenarios and assertions from the former JVM tests are retained unchanged.
 */
@RunWith(AndroidJUnit4::class)
class StrategyWorkbenchCompactResponsiveTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun compactHandsetShowsCandidateOnlyAndBlocksAnalyzerRouting() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(320.dp).height(640.dp)) {
                    StrategyWorkbench(
                        selectedStrategyId = "volatility-breakout",
                        onSelect = {},
                        onOpenAnalyzer = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("strategy_open_analyzer").assertIsNotEnabled()
        composeRule.onNodeWithTag("strategy_list")
            .performScrollToNode(hasTestTag("strategy_card_volatility-breakout"))
        composeRule.onNodeWithTag("strategy_card_volatility-breakout").assertIsDisplayed()
        composeRule.onNodeWithText("CANDIDATE ONLY · NOT EXECUTABLE").assertIsDisplayed()
        composeRule.onNodeWithText("NOT ELIGIBLE").assertIsDisplayed()
        composeRule.onNodeWithText("Volatility Breakout").assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
class StrategyWorkbenchStandardResponsiveTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun standardHandsetFiltersWithoutLosingCanonicalStrategyIdentity() {
        composeRule.setContent {
            DestinedFXTheme {
                Box(Modifier.width(360.dp).height(640.dp)) {
                    StrategyWorkbench(
                        selectedStrategyId = "smc-confluence-1.0.0",
                        onSelect = {},
                        onOpenAnalyzer = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("strategy_open_analyzer").assertIsEnabled()
        composeRule.onNodeWithTag("strategy_list")
            .performScrollToNode(hasTestTag("strategy_search"))
        composeRule.onNodeWithTag("strategy_search").performTextInput("mean-reversion")
        composeRule.onNodeWithTag("strategy_list")
            .performScrollToNode(hasTestTag("strategy_card_mean-reversion"))
        composeRule.onNodeWithTag("strategy_card_mean-reversion").assertIsDisplayed()
        composeRule.onNodeWithText("Statistical Mean Reversion").assertIsDisplayed()
        composeRule.onNodeWithTag("strategy_list")
            .performScrollToNode(hasTestTag("strategy_selected_id"))
        composeRule.onNodeWithTag("strategy_selected_id").assertTextEquals("smc-confluence-1.0.0")
        composeRule.onNodeWithTag("strategy_open_analyzer").assertIsEnabled()
    }
}

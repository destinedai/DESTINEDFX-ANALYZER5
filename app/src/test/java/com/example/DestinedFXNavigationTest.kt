package com.example

import com.example.ui.DestinedFXScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DestinedFXNavigationTest {
    @Test
    fun primaryNavigationExposesOnlyTheThreeCleanScreensInOrder() {
        assertEquals(
            listOf("Analyzer", "Bot", "Trade Review"),
            DestinedFXScreen.primaryScreens.map { it.title }
        )
    }

    @Test
    fun secondaryWorkspacesRemainHiddenFromTheCleanThreeScreenNavigation() {
        assertTrue(DestinedFXScreen.moreScreens.isEmpty())
        assertEquals(DestinedFXScreen.primaryScreens, DestinedFXScreen.allScreens)
        assertEquals(3, DestinedFXScreen.allScreens.distinctBy { it.tag }.size)
    }
}

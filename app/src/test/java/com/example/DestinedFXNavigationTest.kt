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
    fun primaryNavigationExposesExactlyThreeTabsInOrder() {
        assertEquals(
            listOf("Analyzer", "Bot", "Trade Review"),
            DestinedFXScreen.primaryScreens.map { it.title }
        )
        assertEquals(3, DestinedFXScreen.primaryScreens.size)
    }

    @Test
    fun secondaryWorkspacesAreNoLongerPrimaryTabs() {
        assertFalse(DestinedFXScreen.moreScreens.contains(DestinedFXScreen.Strategies))
        assertFalse(DestinedFXScreen.moreScreens.contains(DestinedFXScreen.Calendar))
        assertFalse(DestinedFXScreen.moreScreens.contains(DestinedFXScreen.More))
        assertTrue(DestinedFXScreen.primaryScreens.contains(DestinedFXScreen.Bot))
        assertFalse(DestinedFXScreen.primaryScreens.any { it.title == "Settings" })
        assertFalse(DestinedFXScreen.primaryScreens.any { it.title == "Home" })
        assertFalse(DestinedFXScreen.primaryScreens.any { it.title == "Brokers" })
        assertFalse(DestinedFXScreen.moreScreens.any { it in DestinedFXScreen.primaryScreens })
        assertTrue(DestinedFXScreen.allScreens.containsAll(DestinedFXScreen.primaryScreens))
        assertEquals(DestinedFXScreen.allScreens.size, DestinedFXScreen.allScreens.distinctBy { it.tag }.size)
    }
}

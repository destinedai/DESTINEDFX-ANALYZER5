package com.example

import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt5ServerCatalogTest {
    @Test
    fun everySupportedBrokerHasModeCorrectPublishedServers() {
        val expected = mapOf(
            "FBS" to ("FBS-Demo" to "FBS-Real"),
            "DERIV" to ("Deriv-Demo" to "Deriv-Server"),
            "XS" to ("XSFintech-DEMO" to "XSFintech-REAL-1"),
        )
        expected.forEach { (brand, pair) ->
            assertTrue("$brand demo list", Mt5ServerCatalog.labelsForMode(brand, LoginMode.DEMO).contains(pair.first))
            assertTrue("$brand live list", Mt5ServerCatalog.labelsForMode(brand, LoginMode.LIVE).contains(pair.second))
        }
        assertTrue(Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.DEMO).contains("Exness-MT5Trial"))
        assertTrue(Mt5ServerCatalog.labelsForMode("HFM", LoginMode.DEMO).contains("HFMarketsGlobal-Demo"))
        assertTrue(Mt5ServerCatalog.labelsForMode("HFM", LoginMode.LIVE).contains("HFMarketsGlobal-Live1"))
    }

    @Test
    fun provenExnessTrial10IsOfferedForDemoOnly() {
        // Live-proven on the owner's terminal 2026-12-25; the phone picker
        // must be able to select the exact proven server.
        assertTrue(Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.DEMO).contains("Exness-MT5Trial10"))
        assertFalse(Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.LIVE).contains("Exness-MT5Trial10"))
        assertTrue(Mt5ServerCatalog.contains("EXNESS", "exness-mt5trial10"))
        // Pattern-consistent but unverified neighbours stay unlisted; the
        // login screen's typed exact-server field covers them honestly.
        listOf("Exness-MT5Trial6", "Exness-MT5Trial7", "Exness-MT5Trial8").forEach { guess ->
            assertFalse(guess, Mt5ServerCatalog.allLabels().contains(guess))
        }
    }

    @Test
    fun guessedOrStubLabelsAreNotOffered() {
        val forbidden = setOf(
            "HFM-Demo", "HFM-Real", "XS-Demo", "XS-Real", "Exness-MT5Demo",
            "Exness-MT5Real", "Exness-Real", "Deriv-Real", "Deriv-Demo-02",
        )
        assertTrue(Mt5ServerCatalog.allLabels().none { it in forbidden })
    }

    @Test
    fun modeFilterNeverMixesDemoAndLive() {
        listOf("DERIV", "FBS", "EXNESS", "HFM", "XS").forEach { brand ->
            Mt5ServerCatalog.labelsForMode(brand, LoginMode.DEMO).forEach { label ->
                assertFalse("$brand $label", label.contains("real", true) || label.contains("live", true))
            }
            Mt5ServerCatalog.labelsForMode(brand, LoginMode.LIVE).forEach { label ->
                assertFalse("$brand $label", label.contains("demo", true) || label.contains("trial", true))
            }
        }
    }

    @Test
    fun exactServerLookupIsCaseInsensitiveAndBrandScoped() {
        assertTrue(Mt5ServerCatalog.contains("HFM", "hfmARketsGlobal-Live1"))
        assertFalse(Mt5ServerCatalog.contains("FBS", "HFMarketsGlobal-Live1"))
        assertEquals("XSFintech-DEMO", Mt5ServerCatalog.sourceFor("XS", "xsfintech-demo")?.label)
    }
}

package com.example

import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.broker.TradingPlatform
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
        // Measured main-entity ranges (2026-11 directory): Trial2-12,
        // Trial14-17 listed; Trial13 does not exist and stays unlisted.
        listOf(2, 3, 4, 6, 7, 8, 14, 15, 16, 17).forEach { n ->
            assertTrue("Trial$n", Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.DEMO)
                .contains("Exness-MT5Trial$n"))
        }
        assertFalse(Mt5ServerCatalog.allLabels().contains("Exness-MT5Trial13"))
        assertFalse(Mt5ServerCatalog.allLabels().contains("Exness-MT5Real13"))
    }

    @Test
    fun guessedOrStubLabelsAreNotOffered() {
        val forbidden = setOf(
            "HFM-Demo", "HFM-Real", "XS-Demo", "XS-Real", "Exness-MT5Demo",
            "Exness-Real", "Deriv-Real", "Deriv-Demo-02", "HFMarketsGlobal-Live22",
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

    @Test
    fun fbsNumberedRealServersAreCataloguedMt4Only() {
        val mt4Live = Mt5ServerCatalog.labelsForMode("FBS", LoginMode.LIVE, TradingPlatform.MT4)
        (1..10).forEach { n ->
            assertTrue("FBS-Real-$n", mt4Live.contains("FBS-Real-$n"))
            assertTrue("FBSTradingSeychelles-Real-$n",
                mt4Live.contains("FBSTradingSeychelles-Real-$n"))
            assertTrue(Mt5ServerCatalog.isMt4OnlyServer("FBS", "FBS-Real-$n"))
        }
        assertTrue(mt4Live.contains("FBS-Real-5"))
        assertTrue(mt4Live.contains("FBSOceania-Real-19"))
        assertTrue(mt4Live.contains("FBSTradestone-Real-1"))
        assertTrue(mt4Live.contains("FBSInc2-Real-19"))
        assertTrue(
            Mt5ServerCatalog.labelsForMode("FBS", LoginMode.DEMO, TradingPlatform.MT4)
                .contains("FBSInc2-Demo2")
        )
        // MT5 picker (default) never offers an MT4-only server.
        val mt5Live = Mt5ServerCatalog.labelsForMode("FBS", LoginMode.LIVE)
        assertTrue(mt5Live.contains("FBS-Real"))
        assertFalse(mt5Live.any { Mt5ServerCatalog.isMt4OnlyServer("FBS", it) })
        // Unnumbered / both-platform demo labels are not MT4-only.
        assertFalse(Mt5ServerCatalog.isMt4OnlyServer("FBS", "FBS-Real"))
        assertFalse(Mt5ServerCatalog.isMt4OnlyServer("FBS", "FBS-Demo"))
        assertFalse(Mt5ServerCatalog.isMt4OnlyServer("FBS", "FBSTradingSeychelles-Demo"))
        // Typed numbered label beyond the measured catalogue still gets
        // the exact MT4 platform block, without being catalogued as valid.
        assertTrue(Mt5ServerCatalog.isMt4OnlyServer("FBS", "FBS-Real-11"))
        assertFalse(Mt5ServerCatalog.allLabels().contains("FBS-Real-11"))
        // Brand-scoped: another broker's label is not FBS-classified.
        assertFalse(Mt5ServerCatalog.isMt4OnlyServer("DERIV", "FBS-Real-5"))
    }

    @Test
    fun serverSearchFindsExactServerInLongLists() {
        val exnessLive = Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.LIVE)
        assertTrue("Exness Live list is long", exnessLive.size >= 30)
        assertEquals(
            listOf("Exness-MT5Real15"),
            Mt5ServerCatalog.searchLabels("EXNESS", LoginMode.LIVE, TradingPlatform.MT5, "real15")
                .filter { it == "Exness-MT5Real15" },
        )
        assertTrue(
            Mt5ServerCatalog.searchLabels("EXNESS", LoginMode.LIVE, TradingPlatform.MT5, "BV-MT5Real")
                .all { it.contains("BV-MT5Real") },
        )
        // FBS MT4 list: separator-insensitive search finds the exact row.
        val fbsMt4 = Mt5ServerCatalog.searchLabels("FBS", LoginMode.LIVE, TradingPlatform.MT4, "real-5")
        assertTrue(fbsMt4.contains("FBS-Real-5"))
        assertTrue(fbsMt4.all { Mt5ServerCatalog.isMt4OnlyServer("FBS", it) })
        // Blank query = full list; no match = empty, never an invented label.
        assertEquals(exnessLive,
            Mt5ServerCatalog.searchLabels("EXNESS", LoginMode.LIVE, TradingPlatform.MT5, "  "))
        assertTrue(
            Mt5ServerCatalog.searchLabels("EXNESS", LoginMode.LIVE, TradingPlatform.MT5, "no-such-server")
                .isEmpty(),
        )
        // Search never crosses mode/platform: demo search has no Live rows.
        assertTrue(
            Mt5ServerCatalog.searchLabels("EXNESS", LoginMode.DEMO, TradingPlatform.MT5, "real")
                .isEmpty(),
        )
    }

    @Test
    fun derivSvgAndExnessMainRangesAreModeCorrect() {
        val derivLive = Mt5ServerCatalog.labelsForMode("DERIV", LoginMode.LIVE)
        listOf("Deriv-Server-03", "DerivSVG-Server", "DerivSVG-Server-02", "DerivSVG-Server-03")
            .forEach { assertTrue(it, derivLive.contains(it)) }
        assertFalse(Mt5ServerCatalog.labelsForMode("DERIV", LoginMode.DEMO)
            .any { it.contains("SVG") })
        val exnessLive = Mt5ServerCatalog.labelsForMode("EXNESS", LoginMode.LIVE)
        listOf("Exness-MT5Real", "Exness-MT5Real2", "Exness-MT5Real4", "Exness-MT5Real5",
            "Exness-MT5Real6", "Exness-MT5Real9", "Exness-MT5Real16", "Exness-MT5Real44",
            "Exness-MT5Real46", "Exness-MT5Real48", "Exness-MT5Real50", "Exness-MT5Real51")
            .forEach { assertTrue(it, exnessLive.contains(it)) }
        listOf(13, 45, 47, 49).forEach { n ->
            assertFalse("Real$n", Mt5ServerCatalog.allLabels().contains("Exness-MT5Real$n"))
        }
        // Mode lookup for the login mismatch gate.
        assertEquals(LoginMode.DEMO, Mt5ServerCatalog.modeForServer("EXNESS", "Exness-MT5Trial10"))
        assertEquals(LoginMode.LIVE, Mt5ServerCatalog.modeForServer("DERIV", "DerivSVG-Server-03"))
        assertEquals(null, Mt5ServerCatalog.modeForServer("EXNESS", "Exness-MT5Trial99"))
    }

    @Test
    fun everyBrokerModeHasMt5ServersAndNoMt4OnlyInMt5List() {
        listOf("FBS", "EXNESS", "HFM", "DERIV", "XS").forEach { brand ->
            listOf(LoginMode.DEMO, LoginMode.LIVE).forEach { mode ->
                val mt5 = Mt5ServerCatalog.labelsForMode(brand, mode, TradingPlatform.MT5)
                assertTrue("$brand $mode MT5 servers", mt5.isNotEmpty())
                assertFalse("$brand $mode MT4 leak",
                    mt5.any { Mt5ServerCatalog.isMt4OnlyServer(brand, it) })
                // Default labelsForMode is the MT5 list.
                assertEquals(mt5, Mt5ServerCatalog.labelsForMode(brand, mode))
            }
        }
    }
}

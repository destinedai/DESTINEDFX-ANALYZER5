package com.example

import com.example.data.broker.BrokerDirectory
import com.example.data.broker.BrokerLoginSpecs
import com.example.ui.bot.BrokerCatalog
import com.example.ui.bot.OfflineMt5ServerCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokerDirectoryTruthfulnessTest {
    private val forbidden = listOf(
        "OANDA", "XM", "FTMO", "IC MARKETS", "ICMARKETS", "PEPPERSTONE", "TICKMILL",
        "OCTAFX", "ROBOFOREX", "FOREX.COM", "FOREXCOM",
    )

    @Test
    fun brokerSelectorIsExactlyDerivExnessFbsHfmInOrder() {
        assertEquals(5, BrokerDirectory.allBrokers.size)
        assertEquals(listOf("DERIV", "EXNESS", "FBS", "HFM", "XS"), BrokerDirectory.allBrokers.map { it.brandId })

        val rows = BrokerCatalog.rows()
        assertEquals(5, rows.size)
        assertEquals(listOf("DERIV_MT5", "EXNESS_MT5", "FBS_MT5", "HFM_MT5", "XS_MT5"), rows.map { it.specId })
        assertEquals(listOf("DERIV_MT5", "EXNESS_MT5", "FBS_MT5", "HFM_MT5", "XS_MT5"), BrokerLoginSpecs.selector.map { it.id })
    }

    @Test
    fun noOtherBrokerAppearsAnywhereInTheSelectorOrServerCatalog() {
        val selectorText = (
            BrokerDirectory.allBrokers.flatMap { listOf(it.brandId, it.name) } +
                BrokerCatalog.rows().flatMap { listOf(it.specId, it.title, it.subtitle) + it.searchTerms } +
                BrokerLoginSpecs.forConnector(com.example.data.broker.LoginConnector.MT5_TERMINAL).flatMap { listOf(it.id, it.displayName) } +
                OfflineMt5ServerCatalog.all()
            ).map { it.uppercase() }
        forbidden.forEach { name ->
            assertTrue("$name must not be in the broker selector", selectorText.none { it == name || it.startsWith("$name ") || it.startsWith("$name-") || it.startsWith("${name}_") })
        }
    }

    @Test
    fun unsupportedSearchShowsNotSupportedAndManualStaysAvailable() {
        listOf("OANDA", "XM", "Pepperstone", "FTMO").forEach { q ->
            assertTrue(q, BrokerDirectory.searchBrokers(q).isEmpty())
            assertTrue(q, BrokerCatalog.search(BrokerCatalog.rows(), q).isEmpty())
        }
        assertEquals(
            "Not supported - Use Deriv / Exness / FBS / HFM / XS or Manual Custom Server",
            BrokerCatalog.EMPTY_STATE,
        )
        assertEquals(listOf("EXNESS"), BrokerDirectory.searchBrokers("exness").map { it.brandId })
        assertEquals(listOf("HFM"), BrokerDirectory.searchBrokers("HF Markets").map { it.brandId })
        assertEquals("HFM", BrokerDirectory.byBrandId("hfm")?.brandId)
        assertEquals(null, BrokerDirectory.byBrandId("OANDA"))
    }

    @Test
    fun serverListsForTheFourBrokers() {
        assertTrue(OfflineMt5ServerCatalog.forBroker("DERIV").containsAll(listOf("Deriv-Demo", "Deriv-Server")))
        assertTrue(OfflineMt5ServerCatalog.forBroker("EXNESS").containsAll(listOf("Exness-MT5Trial", "Exness-MT5Real3")))
        assertTrue(OfflineMt5ServerCatalog.forBroker("FBS").containsAll(listOf("FBS-Demo", "FBS-Real")))
        assertTrue(OfflineMt5ServerCatalog.forBroker("HFM").containsAll(listOf("HFMarketsGlobal-Demo", "HFMarketsGlobal-Live1")))
        assertTrue(OfflineMt5ServerCatalog.forBroker("XS").containsAll(listOf("XSFintech-DEMO", "XSFintech-REAL-1")))
        assertTrue(OfflineMt5ServerCatalog.forBroker("OANDA").isEmpty())
    }
}

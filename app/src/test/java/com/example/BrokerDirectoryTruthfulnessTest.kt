package com.example

import com.example.data.broker.BrokerDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokerDirectoryTruthfulnessTest {
    @Test
    fun requestedMt5BrandsAreSuggestionsAndCustomLabelsRemainSupported() {
        val suggestedBrands = BrokerDirectory.allBrokers.map { it.brandId }.toSet()
        assertTrue(suggestedBrands.containsAll(setOf("FBS", "EXNESS", "HFM", "DERIV")))
        assertTrue(BrokerDirectory.allBrokers.all { it.servers.isEmpty() })

        val customBroker = BrokerDirectory.byBrandId("My Custom Broker")
        assertEquals("MY_CUSTOM_BROKER", customBroker?.brandId)
        assertEquals("MY CUSTOM BROKER", customBroker?.name)
    }

    @Test
    fun serverNamesAreNeverInventedAndDerivMt5IsDistinctFromItsOptionsApi() {
        assertTrue(BrokerDirectory.allBrokers.any { it.brandId == "DERIV" && it.name.contains("MT5", ignoreCase = true) })
        assertTrue(BrokerDirectory.allBrokers.all { it.servers.isEmpty() })
        assertEquals("HFM", BrokerDirectory.byBrandId("hfm")?.brandId)
        assertEquals("DERIV", BrokerDirectory.byBrandId("deriv")?.brandId)
        assertEquals("UNKNOWN", BrokerDirectory.byBrandId("UNKNOWN")?.brandId)
    }

    @Test
    fun brokerSearchReturnsMatchingSuggestionsWithoutRestrictingCustomLabels() {
        assertEquals(listOf("EXNESS"), BrokerDirectory.searchBrokers("exness").map { it.brandId })
        assertEquals(listOf("HFM"), BrokerDirectory.searchBrokers("HF Markets").map { it.brandId })
    }
}

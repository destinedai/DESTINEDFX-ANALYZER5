package com.example

import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.trade.mt5LoginPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokerAuthContractTest {
    private val matrix = listOf(
        Triple("FBS", "DEMO", "FBS-Demo"), Triple("FBS", "LIVE", "FBS-Real"),
        Triple("EXNESS", "DEMO", "Exness-MT5Trial"), Triple("EXNESS", "LIVE", "Exness-MT5Real3"),
        Triple("HFM", "DEMO", "HFMarketsGlobal-Demo"), Triple("HFM", "LIVE", "HFMarketsGlobal-Live1"),
        Triple("DERIV", "DEMO", "Deriv-Demo"), Triple("DERIV", "LIVE", "Deriv-Server"),
    )

    @Test fun allEightPayloadMappings() {
        matrix.forEach { (broker, mode, server) ->
            val p = mt5LoginPayload("12345678", server, "p@ss wörd!", "MASTER", broker, true, mode, "gen-1")
            assertEquals("12345678", p.getString("login"))
            assertEquals(server, p.getString("server"))
            assertEquals("p@ss wörd!", p.getString("password"))
            assertEquals(broker, p.getString("broker_brand"))
            assertEquals(mode, p.getString("account_mode"))
            assertTrue(p.getBoolean("consent"))
        }
    }

    @Test fun serverCatalogModeCorrectNoCrossMap() {
        matrix.forEach { (broker, mode, server) ->
            val labels = Mt5ServerCatalog.labelsForMode(broker, LoginMode.valueOf(mode))
            assertTrue("$broker $mode missing $server", server in labels)
        }
        // Demo lists never contain live/real names and vice versa
        listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { broker ->
            val demo = Mt5ServerCatalog.labelsForMode(broker, LoginMode.DEMO)
            val live = Mt5ServerCatalog.labelsForMode(broker, LoginMode.LIVE)
            assertTrue(demo.none { it.contains("Real", true) || it.contains("Live", true) })
            assertTrue(live.none { it.contains("Demo", true) || it.contains("Trial", true) })
        }
    }
}

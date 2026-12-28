package com.example

import com.example.ui.LIVE_TYPED_CONFIRMATION_PHRASE
import com.example.ui.botStartBlockReason
import com.example.ui.botStartConfig
import com.example.ui.botStartConfiguration
import com.example.ui.isExactLiveTypedConfirmation
import com.example.ui.manualLiveOrderBlockReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane A proof: START uses the selected symbol/strategy/risk/lot (no lot 5.0
 * or other hardcode), LIVE typed confirmation cannot be bypassed, and
 * duplicate START is prevented.
 */
class BotStartLaneATest {

    @Test
    fun startUsesSelectedSymbolStrategyRiskAndLotExactly() {
        val bot = botStartConfiguration(
            symbol = "BTCUSD",
            timeframe = "H1",
            strategyId = "ict-silver-bullet",
            riskPercent = 0.5,
            lot = 0.03,
        )
        assertEquals("BTCUSD", bot.symbol)
        assertEquals("H1", bot.timeframe)
        assertEquals("ict-silver-bullet", bot.strategyId)
        assertEquals(0.5, bot.riskPercent, 0.0)
        assertEquals(0.03, bot.lot, 0.0)

        val config = botStartConfig(bot, listOf("BTCUSD", "XAUUSD"))
        assertEquals("BTCUSD", config.getJSONArray("symbols").getString(0))
        assertEquals("ict-silver-bullet", config.getString("strategy"))
        assertEquals("H1", config.getJSONArray("timeframes").getString(0))
        assertEquals(0.5, config.getDouble("risk_percent"), 0.0)
        // The old hardcode sent lot 5.0 regardless of the user's selection.
        assertEquals(0.03, config.getDouble("initial_volume"), 0.0)
        assertEquals(0.03, config.getDouble("max_volume"), 0.0)
        assertFalse(config.getBoolean("scan_only"))
    }

    @Test
    fun startSelectionIsNotSubstitutedWithDefaults() {
        // A different selection produces a different config — nothing is pinned
        // to AUTO / M15 / smc-confluence / 0.25% / 5.0 lots.
        val bot = botStartConfiguration("XAUUSD", "M5", "liquidity-stop-hunts", 0.25, 0.01)
        assertEquals("XAUUSD", bot.symbol)
        assertEquals("M5", bot.timeframe)
        assertEquals("liquidity-stop-hunts", bot.strategyId)
        assertEquals(0.01, bot.lot, 0.0)
        // AUTO only when the user themselves selected AUTO scan.
        assertEquals("AUTO", botStartConfiguration("AUTO", "M15", "smc-confluence-1.0.0", 0.25, 0.01).symbol)
    }

    @Test
    fun invalidSelectionsFailClosedInsteadOfFallingBack() {
        assertThrows(IllegalArgumentException::class.java) {
            botStartConfiguration("", "M15", "smc-confluence-1.0.0", 0.25, 0.01)
        }
        assertThrows(IllegalArgumentException::class.java) {
            botStartConfiguration("XAUUSD", "M15", "not-a-strategy", 0.25, 0.01)
        }
        assertThrows(IllegalArgumentException::class.java) {
            botStartConfiguration("XAUUSD", "M15", "smc-confluence-1.0.0", 0.0, 0.01)
        }
        assertThrows(IllegalArgumentException::class.java) {
            botStartConfiguration("XAUUSD", "M15", "smc-confluence-1.0.0", 0.25, 0.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            botStartConfiguration("XAUUSD", "M15", "smc-confluence-1.0.0", 0.25, Double.NaN)
        }
    }

    @Test
    fun liveTypedConfirmationMustBeExactNoBypass() {
        assertEquals("CONFIRM REAL TRADE", LIVE_TYPED_CONFIRMATION_PHRASE)
        assertTrue(isExactLiveTypedConfirmation("CONFIRM REAL TRADE", "CONFIRM REAL TRADE"))
        // No empty, trimmed, case-folded, or partial bypass; a wrong/empty
        // server challenge phrase never matches either.
        assertFalse(isExactLiveTypedConfirmation("", ""))
        assertFalse(isExactLiveTypedConfirmation("", "CONFIRM REAL TRADE"))
        assertFalse(isExactLiveTypedConfirmation("CONFIRM REAL TRADE", ""))
        assertFalse(isExactLiveTypedConfirmation("confirm real trade", "CONFIRM REAL TRADE"))
        assertFalse(isExactLiveTypedConfirmation(" CONFIRM REAL TRADE ", "CONFIRM REAL TRADE"))
        assertFalse(isExactLiveTypedConfirmation("CONFIRM REAL", "CONFIRM REAL TRADE"))
        assertFalse(isExactLiveTypedConfirmation("CONFIRM REAL TRADE!", "CONFIRM REAL TRADE"))
    }

    @Test
    fun liveStartBlockedUntilTypedConfirmationAuthorized() {
        // Selected LIVE, not yet authorized.
        assertNotNull(botStartBlockReason("START", "LIVE", "LIVE", false, "STOPPED", false))
        // Stale/mismatched UI: profile says DEMO but terminal account is LIVE.
        assertNotNull(botStartBlockReason("START", "DEMO", "LIVE", false, "STOPPED", false))
        // Profile LIVE but terminal snapshot mode missing: still blocked.
        assertNotNull(botStartBlockReason("START", "LIVE", null, false, "STOPPED", false))
        // RESUME/CONTINUE cannot bypass either.
        assertNotNull(botStartBlockReason("RESUME", "LIVE", "LIVE", false, "PAUSED", false))
        // After exact typed confirmation (lease active) LIVE START proceeds.
        assertNull(botStartBlockReason("START", "LIVE", "LIVE", true, "STOPPED", false))
        // DEMO START needs no typed confirmation.
        assertNull(botStartBlockReason("START", "DEMO", "DEMO", false, "STOPPED", false))
        // STOP is never blocked by the LIVE gate.
        assertNull(botStartBlockReason("STOP", "LIVE", "LIVE", false, "RUNNING", false))
    }

    @Test
    fun manualLiveOrderBlockedUntilTypedConfirmationAuthorized() {
        assertNotNull(manualLiveOrderBlockReason("LIVE", "LIVE", false))
        assertNotNull(manualLiveOrderBlockReason("DEMO", "LIVE", false))
        assertNotNull(manualLiveOrderBlockReason("LIVE", null, false))
        assertNull(manualLiveOrderBlockReason("LIVE", "LIVE", true))
        assertNull(manualLiveOrderBlockReason("DEMO", "DEMO", false))
    }

    @Test
    fun scanOnlyStartIsReachableAndNeedsNoLiveConfirmation() {
        // Unproven brokers / zero-balance Live prove via scan-only: config
        // carries scan_only=true and the whole AUTO universe (17/17 proof),
        // not the single selected symbol.
        val bot = botStartConfiguration("BTCUSD", "H1", "ict-silver-bullet", 0.5, 0.03)
        val scan = botStartConfig(bot, listOf("BTCUSD"), scanOnly = true)
        assertTrue(scan.getBoolean("scan_only"))
        assertEquals("AUTO", scan.getJSONArray("symbols").getString(0))
        // Normal START still trades with the selected symbol.
        val normal = botStartConfig(bot, listOf("BTCUSD"))
        assertFalse(normal.getBoolean("scan_only"))
        assertEquals("BTCUSD", normal.getJSONArray("symbols").getString(0))
        // LIVE scan-only needs no typed confirmation; LIVE execution does.
        assertNull(botStartBlockReason("START", "LIVE", "LIVE", false, "STOPPED", false, scanOnly = true))
        assertNotNull(botStartBlockReason("START", "LIVE", "LIVE", false, "STOPPED", false))
        // Duplicate protection still applies to scan-only.
        assertNotNull(botStartBlockReason("START", "LIVE", "LIVE", false, "RUNNING", false, scanOnly = true))
        assertNotNull(botStartBlockReason("START", "DEMO", "DEMO", false, "STOPPED", true, scanOnly = true))
    }

    @Test
    fun duplicateStartIsPrevented() {
        // Second START while the first is still in flight (double tap).
        val inFlight = botStartBlockReason("START", "DEMO", "DEMO", false, "STOPPED", true)
        assertNotNull(inFlight)
        assertTrue(inFlight!!.contains("Duplicate START"))
        // START when terminal already RUNNING or PAUSED.
        assertNotNull(botStartBlockReason("START", "DEMO", "DEMO", false, "RUNNING", false))
        assertNotNull(botStartBlockReason("START", "DEMO", "DEMO", false, "PAUSED", false))
        assertNotNull(botStartBlockReason("START", "LIVE", "LIVE", true, "RUNNING", false))
        // CONTINUE when already RUNNING is a duplicate too; from PAUSED it is valid.
        assertNotNull(botStartBlockReason("RESUME", "DEMO", "DEMO", false, "RUNNING", false))
        assertNull(botStartBlockReason("RESUME", "DEMO", "DEMO", false, "PAUSED", false))
        // A first, legitimate START is allowed.
        assertNull(botStartBlockReason("START", "DEMO", "DEMO", false, "STOPPED", false))
        assertNull(botStartBlockReason("START", "DEMO", "DEMO", false, "READY", false))
    }
}

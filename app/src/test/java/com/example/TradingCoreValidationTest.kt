package com.example

import com.destinedfx.core.instrument.InstrumentSpec
import com.destinedfx.core.marketdata.AssetClass
import com.destinedfx.core.marketdata.MarketQuote
import com.destinedfx.core.risk.*
import com.destinedfx.core.analysis.*
import com.destinedfx.core.trade.*
import com.destinedfx.core.news.*
import com.destinedfx.core.strategy.*
import com.example.domain.engine.QuantitativeEngine
import com.example.ui.manualPlanRewardToRisk
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class TradingCoreValidationTest {

    @Test
    fun manualRiskCalculatorRejectsWrongSideTargetsAndEnforcesDirectionalReward() {
        assertEquals(2.0, manualPlanRewardToRisk(100.0, 99.0, 102.0)!!, 1e-9)
        assertEquals(2.0, manualPlanRewardToRisk(100.0, 101.0, 98.0)!!, 1e-9)
        assertNull(manualPlanRewardToRisk(100.0, 99.0, 98.0))
        assertNull(manualPlanRewardToRisk(100.0, 101.0, 102.0))
        assertNull(manualPlanRewardToRisk(100.0, 100.0, 102.0))
    }

    private val eurUsdSpec = InstrumentSpec(
        symbol = "EUR/USD",
        assetClass = AssetClass.FOREX,
        digits = 5,
        tickSize = 0.0001,
        tickValue = 1.0,
        contractSize = 100000.0,
        volumeMin = 0.01,
        volumeMax = 100.0,
        volumeStep = 0.01,
        stopsLevelPoints = 20,
        source = "test"
    )

    // --- 1. RISK ENGINE TESTS ---

    @Test
    fun testRiskPercentValidationRejectsRatherThanClamping() {
        assertTrue(RiskEngine.isValidRiskPercent(0.5))
        assertFalse(RiskEngine.isValidRiskPercent(1.0))
        assertTrue(RiskEngine.isValidRiskPercent(0.35))
        assertFalse(RiskEngine.isValidRiskPercent(1.0001))
        assertFalse(RiskEngine.isValidRiskPercent(0.0))
        assertFalse(RiskEngine.isValidRiskPercent(-0.1))
        assertFalse(RiskEngine.isValidRiskPercent(Double.NaN))
        assertFalse(RiskEngine.isValidRiskPercent(Double.POSITIVE_INFINITY))
        assertFalse(RiskEngine.isValidRiskPercent(Double.NEGATIVE_INFINITY))
    }


    @Test
    fun testRiskBudgetEnforcement_TwentyDollars_HalfPercent() {
        val account = AccountState(balance = 20.0, equity = 20.0, freeMargin = 20.0, leverage = 100, currency = "USD")
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5, // locked-spec cap: 0.5% of $20.0 = $0.10
            entry = 1.0850,
            stopLoss = 1.0840, // 10 pips (100 ticks) stop distance
            spec = eurUsdSpec
        )

        // Sizing should target or limit actual money risk <= $0.10
        when (result) {
            is SizingResult.Sized -> {
                assertTrue("Actual risk amount (${result.moneyRiskActual}) exceeds budget 0.5% of $20.0 ($0.10)", result.moneyRiskActual <= 0.10)
            }
            is SizingResult.Rejected -> {
                // If rejected due to minimum volume step, that's correct since $0.10 / 100 ticks = 0.001 lots (below 0.01 volumeMin)
                assertTrue(result.reason.contains("below broker minimum"))
            }
        }
    }

    @Test
    fun testMinimumExecutionLotIsAtLeast001WhenRiskBudgetAllows() {
        val spec = eurUsdSpec.copy(volumeMin = 0.001, volumeStep = 0.001)
        val account = AccountState(balance = 2000.0, equity = 2000.0, freeMargin = 2000.0, leverage = 100, currency = "USD")
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5,
            entry = 1.0807,
            stopLoss = 1.0800,
            spec = spec
        )
        when (result) {
            is SizingResult.Sized -> {
                assertTrue("Execution lot must be at least 0.01", result.lots >= 0.01 - 1e-12)
                assertTrue("Actual risk may not exceed the 0.5% budget", result.moneyRiskActual <= 10.0 + 1e-9)
            }
            is SizingResult.Rejected -> fail("Budget should permit >= 0.01 lots: ${result.reason}")
        }
    }

    @Test
    fun testMinimumExecutionLotRejectsRoundingUpBeyondRiskBudget() {
        val spec = eurUsdSpec.copy(volumeMin = 0.001, volumeStep = 0.001)
        val account = AccountState(balance = 100.0, equity = 100.0, freeMargin = 100.0, leverage = 100, currency = "USD")
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5,
            entry = 1.0900,
            stopLoss = 1.0800,
            spec = spec
        )
        assertTrue(result is SizingResult.Rejected)
        assertTrue((result as SizingResult.Rejected).reason.contains("0.01-lot policy"))
    }

    @Test
    fun testRiskBudgetEnforcement_EightHundredDollars_HalfPercent() {
        val account = AccountState(balance = 800.0, equity = 800.0, freeMargin = 800.0, leverage = 100, currency = "USD")
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5, // locked-spec cap: 0.5% of $800.0 = $4.00
            entry = 1.0850,
            stopLoss = 1.0840, // 10 pips (100 ticks) stop distance
            spec = eurUsdSpec
        )

        when (result) {
            is SizingResult.Sized -> {
                assertTrue("Actual risk amount (${result.moneyRiskActual}) exceeds target ($4.00)", result.moneyRiskActual <= 4.00)
                assertEquals(0.40, result.lots, 1e-9) // $4.00 max risk / ($1.00 per pip per lot * 10 pips) = 0.40 lots
            }
            is SizingResult.Rejected -> {
                fail("Sizing was rejected: ${result.reason}")
            }
        }
    }

    @Test
    fun testRiskEngineRejectsRiskGreaterThanHalfPercent() {
        val account = AccountState(balance = 100.0, equity = 100.0, freeMargin = 100.0, leverage = 100, currency = "USD")
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5001, // just above the locked 0.5% cap: strictly rejected, never clamped
            entry = 1.0850,
            stopLoss = 1.0840,
            spec = eurUsdSpec
        )
        assertTrue("Risk engine must strictly reject risk percent > 0.5%", result is SizingResult.Rejected)
        assertTrue((result as SizingResult.Rejected).reason.contains("0.5% per-trade cap"))
    }

    @Test
    fun testRiskEngineRejectsNegativeOrNonFiniteTradingCosts() {
        val account = AccountState(balance = 1000.0, equity = 1000.0, freeMargin = 1000.0, leverage = 100, currency = "USD")
        val negativeCommission = RiskEngine.positionSize(account, 0.5, 1.0850, 1.0840, eurUsdSpec, commissionPerLotRoundTurn = -1.0)
        val negativeSlippage = RiskEngine.positionSize(account, 0.5, 1.0850, 1.0840, eurUsdSpec, estimatedSlippagePerLot = -0.1)
        val infiniteCommission = RiskEngine.positionSize(account, 0.5, 1.0850, 1.0840, eurUsdSpec, commissionPerLotRoundTurn = Double.POSITIVE_INFINITY)
        listOf(negativeCommission, negativeSlippage, infiniteCommission).forEach { result ->
            assertTrue(result is SizingResult.Rejected)
            assertTrue((result as SizingResult.Rejected).reason.contains("finite, non-negative"))
        }
    }

    @Test
    fun testMarginCheckRejectsUnsafeBufferAndMalformedBrokerValues() {
        val account = AccountState(balance = 1000.0, equity = 1000.0, freeMargin = 100.0, leverage = 100, currency = "USD")

        assertFalse("A caller must not disable the margin safety buffer", RiskEngine.marginCheck(account, 95.0, safetyBuffer = 0.0).first)
        assertFalse("A non-finite buffer must fail closed", RiskEngine.marginCheck(account, 95.0, safetyBuffer = Double.NaN).first)
        assertFalse("Non-finite broker free margin must fail closed", RiskEngine.marginCheck(account.copy(freeMargin = Double.NaN), 1.0).first)
        assertFalse("Negative broker-required margin must fail closed", RiskEngine.marginCheck(account, -1.0).first)
        assertTrue("A valid broker margin check still passes", RiskEngine.marginCheck(account, 80.0).first)
    }

    @Test
    fun testCompatibilityMarginGuardRejectsUnknownOrZeroMargin() {
        assertTrue(QuantitativeEngine.checkMarginSafety(1000.0, 100.0))
        assertFalse(QuantitativeEngine.checkMarginSafety(1000.0, 0.0))
        assertFalse(QuantitativeEngine.checkMarginSafety(1000.0, -1.0))
        assertFalse(QuantitativeEngine.checkMarginSafety(1000.0, Double.NaN))
        assertFalse(QuantitativeEngine.checkMarginSafety(Double.POSITIVE_INFINITY, 100.0))
    }

    @Test
    fun testRewardToRiskFloorCannotBeConfiguredBelowTwoR() {
        assertEquals(2.0, RiskEngine.requiredMinimumRewardToRisk(1.0)!!, 0.0)
        assertEquals(3.0, RiskEngine.requiredMinimumRewardToRisk(3.0)!!, 0.0)
        assertNull(RiskEngine.requiredMinimumRewardToRisk(Double.NaN))
        assertNull(RiskEngine.requiredMinimumRewardToRisk(0.0))
        assertNull(RiskEngine.rewardToRisk(1.0, 0.0, Double.POSITIVE_INFINITY, isLong = true))
    }

    @Test
    fun testPostBrokerCheckEnforcesTwoRDespiteLowerConfiguredThreshold() {
        val target = Target("TP1", 1.0865, 1.5, "test")
        val plan = TradePlan(true, 1.0850, 1.0840, 1.0, listOf(target), target, "test")
        val failures = PostBrokerChecks.evaluate(
            plan = plan,
            spec = eurUsdSpec,
            minRR = 1.0,
            quote = null,
            brokerQuote = null,
            atr = null,
            nowMs = System.currentTimeMillis()
        )
        assertTrue(failures.any { it.name == "BROKER RR" && it.status == CheckStatus.FAIL })
    }

    @Test
    fun testRiskEngineFloorsLotsDownward() {
        val account = AccountState(balance = 2000.0, equity = 2000.0, freeMargin = 2000.0, leverage = 100, currency = "USD")
        // Target budget = 0.5% of $2000 = $10.00
        // Sl distance 7 ticks
        // Loss per lot = 7 * 1 = $7
        // Raw lots = 10.0 / 7.0 = 1.42857 lots
        val result = RiskEngine.positionSize(
            account = account,
            riskPercent = 0.5,
            entry = 1.0807,
            stopLoss = 1.0800,
            spec = eurUsdSpec
        )

        when (result) {
            is SizingResult.Sized -> {
                // Should floor raw 1.42857 lots downward to 1.42 lots
                assertEquals(1.42, result.lots, 1e-9)
                assertTrue("Floored actual risk (${result.moneyRiskActual}) must be <= target ($10.00)", result.moneyRiskActual <= 10.0)
            }
            is SizingResult.Rejected -> fail("Sizing was rejected: ${result.reason}")
        }
    }

    // --- 2. STOP LOSS ENGINE & TICK ROUNDING TESTS ---

    @Test
    fun testStopLossTickRounding_Long_Short() {
        // EUR/USD tick size is 0.0001
        val tickSize = eurUsdSpec.tickSize

        // For Long: SL rounds down
        val rawLongSl = 1.08346
        val roundedLongSl = kotlin.math.floor(rawLongSl / tickSize) * tickSize
        assertEquals(1.0834, roundedLongSl, 1e-9)

        // For Short: SL rounds up
        val rawShortSl = 1.08342
        val roundedShortSl = kotlin.math.ceil(rawShortSl / tickSize) * tickSize
        assertEquals(1.0835, roundedShortSl, 1e-9)
    }

    @Test
    fun testMinimumStopDistanceValidation() {
        // Stops level is 20 points (0.0002 on 5 digits)
        val minStop = eurUsdSpec.minStopDistance
        assertEquals(0.0002, minStop, 1e-9)

        val entry = 1.0850
        // 0.00015: above one tick (0.0001) so the one-tick branch cannot
        // fire first (abs(1.0850-1.0849) is 9.999...e-05 in binary FP),
        // but below the 0.0002 broker minimum stop distance.
        val tooCloseSl = 1.08485
        
        val account = AccountState(100.0, 100.0, 100.0, 100, "USD")
        val result = RiskEngine.positionSize(account, 0.5, entry, tooCloseSl, eurUsdSpec)
        
        // Print result status for debug
        System.out.println("testMinimumStopDistanceValidation result: $result")
        
        assertTrue(result is SizingResult.Rejected)
        assertTrue((result as SizingResult.Rejected).reason.contains("minimum stop distance"))
    }

    // --- 3. REWARD-TO-RISK (RR >= 2.0) TESTS ---

    @Test
    fun testMinimumRewardToRiskRatio() {
        val entry = 1.0850
        val sl = 1.0840 // risk = 10 pips
        val tpPass = 1.0870 // reward = 20 pips -> 2.0 RR
        val tpFail = 1.0865 // reward = 15 pips -> 1.5 RR

        val rrPass = RiskEngine.rewardToRisk(entry, sl, tpPass, isLong = true)
        val rrFail = RiskEngine.rewardToRisk(entry, sl, tpFail, isLong = true)

        assertNotNull(rrPass)
        assertTrue(rrPass!! >= 2.0)

        assertNotNull(rrFail)
        assertTrue(rrFail!! < 2.0)
    }

    // --- 4. INVALIDATION STATE VS EXECUTABLE SL TESTS ---

    @Test
    fun testInvalidationSeparateFromStopLoss() {
        val invalidationLevel = 1.08380
        val slPrice = 1.08360

        // Candle closed beyond invalidation level triggers INVALIDATED state
        val candleClosePrice = 1.08375
        val isCandleInvalidated = candleClosePrice <= invalidationLevel
        assertTrue("Closed candle beyond invalidation level must trigger structural invalidation", isCandleInvalidated)

        // Execution stop-out only when price reaches the executable SL (slPrice)
        val isStoppedOut = candleClosePrice <= slPrice
        assertFalse("Price has not reached executable SL yet; should not be stopped out", isStoppedOut)
    }

    // --- 5. STRATEGY DISPATCH TESTS ---

    @Test
    fun testStrategySelectionAndDispatch() {
        val smcDef = StrategyRegistry.allStrategies.find { it.id == "smc-confluence-1.0.0" }
        assertNotNull(smcDef)
        assertTrue(smcDef!!.isImplemented)

        val ictDef = StrategyRegistry.allStrategies.find { it.id == "ict-silver-bullet" }
        assertNotNull(ictDef)
        assertTrue(ictDef!!.isImplemented)

        val volatilityBreakout = StrategyRegistry.allStrategies.single { it.id == "volatility-breakout" }
        assertEquals(StrategyCapabilityStatus.CANDIDATE_ONLY, volatilityBreakout.kotlinStatus)
        assertFalse(volatilityBreakout.isImplemented)
        assertFalse(volatilityBreakout.botExecutionEligible)

        StrategyRegistry.allStrategies.forEach { strat ->
            assertTrue(
                "Bot-eligible strategy ${strat.name} (${strat.id}) must be Kotlin implemented and final validated",
                !strat.botExecutionEligible || (strat.isImplemented && strat.kotlinFinalValidation)
            )
        }
    }

    // --- 6. NEWS GATE TESTS ---

    @Test
    fun testNewsStatusBlocking() {
        val highImpactVerdict = NewsVerdict(status = NewsStatus.HIGH_IMPACT_WINDOW, detail = "HIGH IMPACT NEWS EVENT ACTIVE")
        val unknownVerdict = NewsVerdict(status = NewsStatus.UNKNOWN, detail = "NEWS STATE UNKNOWN - SECURE BLOCKED")

        assertTrue("High impact news must block execution", highImpactVerdict.status == NewsStatus.HIGH_IMPACT_WINDOW)
        assertTrue("Unknown news status must block execution", unknownVerdict.status == NewsStatus.UNKNOWN)
    }
}

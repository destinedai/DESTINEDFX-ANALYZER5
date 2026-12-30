package com.destinedfx.core.risk

import com.destinedfx.core.instrument.InstrumentSpec
import com.destinedfx.core.instrument.VolumeMath
import kotlin.math.abs
import kotlin.math.ceil

/**
 * THE one position-size / money-risk implementation. UI, backtester, validation pipeline and execution all call this.
 * Position size = money risk / loss per lot at SL, where loss per lot = (SL distance / tickSize) * tickValue (+ costs).
 */
sealed interface SizingResult {
    data class Sized(
        val lots: Double, val moneyRiskTarget: Double, val moneyRiskActual: Double,
        val lossPerLotAtSl: Double, val slDistance: Double, val slTicks: Double
    ) : SizingResult
    data class Rejected(val reason: String) : SizingResult
}

data class AccountState(val balance: Double, val equity: Double, val freeMargin: Double?, val leverage: Int?, val currency: String)

object RiskEngine {
    const val MINIMUM_REWARD_TO_RISK = 2.0

    /** A caller may tighten the RR threshold, but may never relax the product safety floor. */
    fun requiredMinimumRewardToRisk(configuredMinimum: Double): Double? =
        if (!configuredMinimum.isFinite() || configuredMinimum <= 0.0) null
        else maxOf(MINIMUM_REWARD_TO_RISK, configuredMinimum)

    /** Risk is taken on min(balance, equity): a drawn-down account must not size off an inflated balance. */
    /** Reject invalid risk values; callers must not silently coerce them into the allowed range. */
    fun isValidRiskPercent(riskPercent: Double): Boolean =
        riskPercent.isFinite() && riskPercent > 0.0 && riskPercent <= 0.5 // locked spec

    fun riskBase(a: AccountState) = minOf(a.balance, a.equity)

    fun positionSize(
        account: AccountState, riskPercent: Double, entry: Double, stopLoss: Double, spec: InstrumentSpec,
        commissionPerLotRoundTurn: Double = 0.0, estimatedSlippagePerLot: Double = 0.0
    ): SizingResult {
        if (!entry.isFinite() || !stopLoss.isFinite() || entry <= 0.0 || stopLoss <= 0.0) return SizingResult.Rejected("Invalid entry/SL price")
        if (!isValidRiskPercent(riskPercent)) return SizingResult.Rejected("Invalid risk percent: must be finite, greater than 0, and no higher than the 0.5% per-trade cap")
        if (!commissionPerLotRoundTurn.isFinite() || commissionPerLotRoundTurn < 0.0 ||
            !estimatedSlippagePerLot.isFinite() || estimatedSlippagePerLot < 0.0) {
            return SizingResult.Rejected("Commission and estimated slippage must be finite, non-negative amounts")
        }
        val base = riskBase(account)
        if (!(base > 0.0 && base.isFinite())) return SizingResult.Rejected("Account balance/equity unavailable or non-positive")
        spec.validationErrors().takeIf { it.isNotEmpty() }?.let { return SizingResult.Rejected("Broker spec invalid: ${it.joinToString()}") }

        val slDistance = abs(entry - stopLoss)
        if (slDistance < spec.tickSize) return SizingResult.Rejected("SL distance smaller than one tick")
        if (slDistance < spec.minStopDistance) return SizingResult.Rejected("SL closer than broker minimum stop distance")

        val slTicks = slDistance / spec.tickSize
        val lossPerLot = slTicks * spec.tickValue + commissionPerLotRoundTurn + estimatedSlippagePerLot
        if (!lossPerLot.isFinite() || lossPerLot <= 0.0) {
            return SizingResult.Rejected("Loss per lot is invalid; position size cannot be verified.")
        }
        val target = base * riskPercent / 100.0
        val raw = target / lossPerLot
        val stepped = VolumeMath.floorToStep(raw, spec.volumeStep).coerceAtMost(spec.volumeMax)

        // Global app policy: lot-based instruments must not execute below 0.01 lots.
        // Respect the actual broker minimum/step as well; round the required minimum UP to a
        // broker-valid step, but never round the calculated risk size up to meet it.
        val requestedMinimum = maxOf(spec.volumeMin, 0.01)
        val requiredSteps = ceil(requestedMinimum / spec.volumeStep - 1e-9)
        val requiredMinimum = VolumeMath.normalise(requiredSteps * spec.volumeStep, spec.volumeStep)
        if (requiredMinimum > spec.volumeMax + 1e-12) {
            return SizingResult.Rejected(
                "Broker volume maximum cannot satisfy the required 0.01-lot execution minimum for ${spec.symbol}."
            )
        }
        if (stepped < requiredMinimum - 1e-12) {
            return SizingResult.Rejected(
                "Risk budget %.2f buys %.4f lots, below broker minimum / required 0.01-lot policy (%.4f). Not rounding up because that could exceed the 0.5%% risk cap."
                    .format(target, raw, requiredMinimum)
            )
        }
        val lots = VolumeMath.normalise(stepped, spec.volumeStep)
        return SizingResult.Sized(lots, target, lots * lossPerLot, lossPerLot, slDistance, slTicks)
    }

    /** Margin must come from the broker (order-calc). Leverage is only a labelled estimate used when the broker value is absent. */
    fun marginCheck(account: AccountState, requiredMargin: Double?, safetyBuffer: Double = 1.10): Pair<Boolean, String> {
        if (!safetyBuffer.isFinite() || safetyBuffer < 1.0) {
            return false to "Safety buffer must be finite and at least 1.0"
        }
        val free = account.freeMargin ?: return false to "Free margin unavailable"
        val req = requiredMargin ?: return false to "Required margin unavailable from broker"
        if (!free.isFinite() || free < 0.0 || !req.isFinite() || req < 0.0) {
            return false to "Free and required margin must be finite, non-negative broker values"
        }
        return if (free >= req * safetyBuffer) true to "Margin OK (free %.2f, required %.2f)".format(free, req)
        else false to "INSUFFICIENT MARGIN (free %.2f < required %.2f x%.2f)".format(free, req, safetyBuffer)
    }

    fun rewardToRisk(entry: Double, sl: Double, tp: Double, isLong: Boolean): Double? {
        if (!entry.isFinite() || !sl.isFinite() || !tp.isFinite()) return null
        val risk = if (isLong) entry - sl else sl - entry
        val reward = if (isLong) tp - entry else entry - tp
        return if (risk > 0 && reward > 0) (reward / risk).takeIf { it.isFinite() } else null
    }
}

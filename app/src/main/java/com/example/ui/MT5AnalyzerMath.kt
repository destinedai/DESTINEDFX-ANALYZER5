package com.example.ui

import com.destinedfx.core.session.SessionEngine
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class MT5AnalyzerInsight(
    val trend: String = "NEUTRAL",
    val confidence: Int = 0,
    val reason: String = "Waiting for market candle data.",
    val support: Double? = null,
    val resistance: Double? = null,
    val stopLoss: Double? = null,
    val takeProfit: Double? = null,
    val higherTimeframe: String = "UNKNOWN",
    val lowerTimeframe: String = "UNKNOWN",
    val structure: String = "UNCONFIRMED",
    val marketState: String = "WAITING",
    val swingHigh: Double? = null,
    val swingLow: Double? = null,
    val atr: Double? = null,
    val session: String = SessionEngine.state(System.currentTimeMillis()).label,
    val bias: String = "NEUTRAL",
    val htfStructure: String = "UNKNOWN",
    val ltfConfirmation: String = "UNCONFIRMED",
    val liquidityTaken: String = "None",
    val poi: String = "None",
    val poiTop: Double? = null,
    val poiBottom: Double? = null,
    val fvgTop: Double? = null,
    val fvgBottom: Double? = null,
    val orderBlockTop: Double? = null,
    val orderBlockBottom: Double? = null,
    val entry: Double? = null,
    val takeProfit1: Double? = null,
    val takeProfit2: Double? = null,
    val riskReward: Double? = null,
    val equilibrium: Double? = null,
    val premiumDiscount: String = "UNKNOWN",
    val ote: String = "UNKNOWN",
    val killzone: String = "UNKNOWN",
    val narrative: List<String> = emptyList()
)

/**
 * Source-neutral, completed OHLC candle. Analyzer math never requires an MT5 session.
 */
data class AnalyzerBar(
    val timeframe: String,
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val complete: Boolean = true,
)

private data class Swing(val index: Int, val price: Double, val isHigh: Boolean)

private data class StructureRead(
    val direction: String,
    val label: String,
    val swingHigh: Double?,
    val swingLow: Double?,
    val bos: String,
    val choch: String,
)

private data class Zone(
    val top: Double,
    val bottom: Double,
    val label: String,
    val index: Int,
)

private data class LiquiditySweep(
    val side: String,
    val level: Double,
    val label: String,
)

object MT5AnalyzerMath {
    /**
     * Each strategy lens scores the same insight by its own rules, so the
     * five strategies never share one copied confidence. Ranging markets
     * lower trend-following lenses; a WAIT can never carry high confidence.
     */
    fun strategyConfidence(strategy: String, insight: MT5AnalyzerInsight): Int {
        val ranging = insight.marketState.contains("RANG", true) ||
            insight.structure.contains("RANG", true)
        val sweep = !insight.liquidityTaken.equals("None", true)
        val poi = !insight.poi.equals("None", true)
        val ob = insight.orderBlockTop != null
        val fvg = insight.fvgTop != null
        val killzone = insight.killzone.contains("KILLZONE", true) ||
            insight.killzone.contains("LONDON", true) || insight.killzone.contains("NEW YORK", true)
        val ote = insight.ote.contains("OTE", true)
        val discountOrPremium = insight.premiumDiscount in setOf("DISCOUNT", "PREMIUM")
        var score = insight.confidence
        when (strategy.uppercase(Locale.ROOT)) {
            "SMC" -> { if (poi) score += 4; if (sweep) score += 3; if (ranging) score -= 12 }
            "ICT" -> { if (killzone) score += 8 else score -= 10; if (ote) score += 5; if (fvg) score += 4; if (ranging) score -= 6 }
            "ORDER BLOCKS" -> { if (ob) score += 10 else score -= 18; if (fvg) score += 3 }
            "LIQUIDITY" -> { if (sweep) score += 12 else score -= 16; if (ranging) score += 4 }
            "SUPPLY & DEMAND" -> { if (discountOrPremium) score += 8 else score -= 8; if (poi) score += 4; if (ranging) score += 3 }
        }
        return score.coerceIn(5, 95)
    }

    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1", "MN")

    fun analyze(
        livePrice: Double?,
        candles: List<AnalyzerBar>,
        selectedTimeframe: String = candles.firstOrNull()?.timeframe ?: "M15"
    ): MT5AnalyzerInsight {
        val price = livePrice?.takeIf { it.isFinite() && it > 0.0 }
            ?: return MT5AnalyzerInsight(reason = "Waiting for a fresh live market price.")

        val timeframe = selectedTimeframe.uppercase(Locale.ROOT)
            .takeIf { it in timeframes } ?: "M15"
        val symbolCandles = validCandles(candles)
        val lowerBars = symbolCandles.filter { it.timeframe.equals(timeframe, true) }.takeLast(320)
        val higherTf = nextHigherTimeframe(timeframe)
        val higherBars = symbolCandles.filter { it.timeframe.equals(higherTf, true) }.takeLast(320)
        if (lowerBars.size < 30) {
            return MT5AnalyzerInsight(
                reason = "Waiting for at least 30 completed $timeframe candles.",
                higherTimeframe = higherTf,
                lowerTimeframe = timeframe,
                structure = "UNCONFIRMED",
                marketState = "WAITING",
                support = lowerBars.minOfOrNull { it.low },
                resistance = lowerBars.maxOfOrNull { it.high },
                swingHigh = lowerBars.maxOfOrNull { it.high },
                swingLow = lowerBars.minOfOrNull { it.low },
                session = analyzerSession(System.currentTimeMillis(), ""),
                killzone = killzone(System.currentTimeMillis()),
            )
        }

        val atr = atr14(lowerBars) ?: 0.0
        val lower = readStructure(lowerBars)
        val htfFallback = higherBars.size < 30
        val higher = if (htfFallback) lower else readStructure(higherBars)
        val higherLabel = if (htfFallback) "$higherTf (own $timeframe bars)" else higherTf
        val recent = lowerBars.takeLast(24)
        val support = recent.minOf { it.low }
        val resistance = recent.maxOf { it.high }
        val rangeHigh = lowerBars.takeLast(50).maxOf { it.high }
        val rangeLow = lowerBars.takeLast(50).minOf { it.low }
        val equilibrium = (rangeHigh + rangeLow) / 2.0
        val premiumDiscount = when {
            price < equilibrium - (rangeHigh - rangeLow) * 0.10 -> "DISCOUNT"
            price > equilibrium + (rangeHigh - rangeLow) * 0.10 -> "PREMIUM"
            else -> "EQUILIBRIUM"
        }
        val sweep = detectLiquiditySweep(lowerBars)
        val fvg = detectFvg(lowerBars)
        val orderBlock = detectOrderBlock(lowerBars, lower.direction)
        val ote = oteState(lowerBars, price)
        val session = analyzerSession(System.currentTimeMillis(), "")
        val kz = killzone(System.currentTimeMillis())
        val htfBias = when (higher.direction) {
            "UPTREND" -> "BULLISH"
            "DOWNTREND" -> "BEARISH"
            else -> "NEUTRAL"
        }
        val ltfBias = when (lower.direction) {
            "UPTREND" -> "BULLISH"
            "DOWNTREND" -> "BEARISH"
            else -> "NEUTRAL"
        }
        val marketState = when {
            lower.direction == "RANGE" || higher.direction == "RANGE" -> "RANGING"
            htfBias == "NEUTRAL" -> "TRANSITION"
            ltfBias == "NEUTRAL" -> "TRANSITION"
            htfBias == ltfBias -> "TRENDING"
            else -> "TRANSITION"
        }
        val ltfConfirmation = when {
            lower.choch.contains("BULLISH", true) -> "Bullish CHoCH"
            lower.choch.contains("BEARISH", true) -> "Bearish CHoCH"
            lower.bos.contains("BULLISH", true) -> "Bullish BOS"
            lower.bos.contains("BEARISH", true) -> "Bearish BOS"
            sweep?.side == "BULLISH" -> "Sell-side sweep + reclaim"
            sweep?.side == "BEARISH" -> "Buy-side sweep + rejection"
            else -> "No confirmed BOS/CHoCH"
        }

        val bullishConfluence = buildList {
            if (htfBias == "BULLISH") add("HTF bullish")
            if (lower.direction == "UPTREND") add("LTF HH/HL")
            if (lower.bos.contains("BULLISH", true)) add("bullish BOS")
            if (lower.choch.contains("BULLISH", true)) add("bullish CHoCH")
            if (sweep?.side == "BULLISH") add("sell-side sweep")
            if (fvg?.label?.contains("Bullish", true) == true) add("bullish FVG")
            if (orderBlock?.label?.contains("Bullish", true) == true) add("bullish OB")
            if (premiumDiscount == "DISCOUNT") add("discount")
            if (ote == "OTE LONG") add("OTE long")
        }
        val bearishConfluence = buildList {
            if (htfBias == "BEARISH") add("HTF bearish")
            if (lower.direction == "DOWNTREND") add("LTF LH/LL")
            if (lower.bos.contains("BEARISH", true)) add("bearish BOS")
            if (lower.choch.contains("BEARISH", true)) add("bearish CHoCH")
            if (sweep?.side == "BEARISH") add("buy-side sweep")
            if (fvg?.label?.contains("Bearish", true) == true) add("bearish FVG")
            if (orderBlock?.label?.contains("Bearish", true) == true) add("bearish OB")
            if (premiumDiscount == "PREMIUM") add("premium")
            if (ote == "OTE SHORT") add("OTE short")
        }
        val direction = when {
            htfBias == "BULLISH" && bullishConfluence.size >= 4 && lower.direction != "DOWNTREND" -> "BUY"
            htfBias == "BEARISH" && bearishConfluence.size >= 4 && lower.direction != "UPTREND" -> "SELL"
            else -> "NEUTRAL"
        }
        val confluence = if (direction == "BUY") bullishConfluence else bearishConfluence
        val confidence = if (direction == "NEUTRAL") {
            (35 + max(bullishConfluence.size, bearishConfluence.size) * 6).coerceIn(20, 95)
        } else {
            (52 + confluence.size * 6 + if (sweep != null) 4 else 0).coerceIn(55, 95)
        }

        val planDirection = when {
            direction != "NEUTRAL" -> direction
            htfBias == "BULLISH" -> "BUY"
            htfBias == "BEARISH" -> "SELL"
            bullishConfluence.size >= bearishConfluence.size -> "BUY"
            else -> "SELL"
        }
        val zone = when (planDirection) {
            "BUY" -> fvg?.takeIf { it.label.contains("Bullish", true) }
                ?: orderBlock?.takeIf { it.label.contains("Bullish", true) }
            else -> fvg?.takeIf { it.label.contains("Bearish", true) }
                ?: orderBlock?.takeIf { it.label.contains("Bearish", true) }
        }
        val entry = when {
            zone == null -> price
            price in zone.bottom..zone.top -> price
            planDirection == "BUY" && price > zone.top -> zone.top
            planDirection == "SELL" && price < zone.bottom -> zone.bottom
            else -> price
        }
        val structuralStop = when (planDirection) {
            "BUY" -> min(zone?.bottom ?: support, lower.swingLow ?: support) - atr * 0.15
            else -> max(zone?.top ?: resistance, lower.swingHigh ?: resistance) + atr * 0.15
        }.let { stop ->
            // Exact reference stop must sit on the correct side of entry.
            if (planDirection == "BUY" && stop >= entry) entry - atr else
            if (planDirection == "SELL" && stop <= entry) entry + atr else stop
        }
        val risk = if (entry != null && structuralStop != null) abs(entry - structuralStop) else null
        val validRisk = risk?.takeIf { it.isFinite() && it > 0.0 }
        val structuralTarget1 = entry?.let { currentEntry ->
            when (planDirection) {
                "BUY" -> listOfNotNull(lower.swingHigh, resistance, higher.swingHigh)
                    .filter { it > currentEntry }.minOrNull()
                "SELL" -> listOfNotNull(lower.swingLow, support, higher.swingLow)
                    .filter { it < currentEntry }.maxOrNull()
                else -> null
            }
        }
        val tp1 = if (entry != null && validRisk != null) {
            val measured = if (planDirection == "BUY") entry + validRisk * 2.0 else entry - validRisk * 2.0
            when (planDirection) {
                "BUY" -> max(measured, structuralTarget1 ?: measured)
                "SELL" -> min(measured, structuralTarget1 ?: measured)
                else -> null
            }
        } else null
        val tp2 = if (entry != null && validRisk != null) {
            val measured = if (planDirection == "BUY") entry + validRisk * 3.0 else entry - validRisk * 3.0
            when (planDirection) {
                "BUY" -> max(tp1 ?: measured, higher.swingHigh ?: measured)
                "SELL" -> min(tp1 ?: measured, higher.swingLow ?: measured)
                else -> null
            }
        } else null
        val rr = if (entry != null && validRisk != null && tp2 != null) {
            abs(tp2 - entry) / validRisk
        } else null
        val validPlan = direction != "NEUTRAL" && entry != null && structuralStop != null &&
            tp1 != null && tp2 != null && rr != null && rr >= 2.0
        val trend = if (validPlan) direction else "NEUTRAL"
        val finalConfidence = confidence
        val reason = if (validPlan) {
            buildString {
                append(if (direction == "BUY") "BUY: " else "SELL: ")
                append("$higherLabel ${higher.direction.lowercase(Locale.ROOT)} (${higher.label}), ")
                append("$timeframe $ltfConfirmation. ")
                if (sweep != null) append("${sweep.label}. ")
                append("Price is $premiumDiscount. ")
                append("POI is ${zone?.label ?: "unavailable"}")
                zone?.let { append(" ${fmt(it.bottom)}–${fmt(it.top)}") }
                append(". Entry ${fmt(entry!!)}, SL ${fmt(structuralStop!!)}, ")
                append("TP1 ${fmt(tp1!!)}, TP2 ${fmt(tp2!!)}, R:R 1:${fmt(rr!!)}. ")
                append("Confidence $finalConfidence%.")
            }
        } else {
            waitReason(direction, htfBias, timeframe, lower, sweep, fvg, orderBlock, zone, entry, rr, premiumDiscount, ote)
        }
        val narrative = buildList {
            add("Bias: $htfBias from $higherLabel ${higher.direction} (${higher.label}).")
            add("HTF structure: ${higher.label}; last BOS ${higher.bos}; last CHoCH ${higher.choch}.")
            add("LTF $timeframe: ${lower.label}; $ltfConfirmation.")
            add("Liquidity: ${sweep?.label ?: "No recent sweep of a confirmed swing high/low"}.")
            if (sweep != null) add("Inducement: the sweep took resting liquidity before the move; entries wait for the retest, not the chase.")
            add("Breaker/mitigation: only unmitigated FVG/order-block zones count as POI; a mitigated zone is treated as a breaker and skipped.")
            if (zone != null && entry != null) add("Retest confirmation: entry is at the ${zone.label} retest ${fmt(zone.bottom)}–${fmt(zone.top)}, not at market chase.")
            add("POI: ${zone?.label ?: "No unmitigated FVG or order block"}${zone?.let { " ${fmt(it.bottom)}–${fmt(it.top)}" } ?: ""}.")
            add("Premium/discount: $premiumDiscount around equilibrium ${fmt(equilibrium)}; $ote.")
            add("Session: $session · $kz.")
            if (validPlan) add("Plan: entry ${fmt(entry!!)}, SL ${fmt(structuralStop!!)}, TP1 ${fmt(tp1!!)}, TP2 ${fmt(tp2!!)}, R:R 1:${fmt(rr!!)}.")
        }

        return MT5AnalyzerInsight(
            trend = trend,
            confidence = finalConfidence,
            reason = reason,
            support = support,
            resistance = resistance,
            stopLoss = structuralStop,
            takeProfit = tp1,
            higherTimeframe = "$higherLabel ${higher.direction}",
            lowerTimeframe = "$timeframe ${lower.direction}",
            structure = lower.label,
            marketState = marketState,
            swingHigh = lower.swingHigh,
            swingLow = lower.swingLow,
            atr = atr,
            session = session,
            bias = htfBias,
            htfStructure = higher.label,
            ltfConfirmation = ltfConfirmation,
            liquidityTaken = sweep?.label ?: "None",
            poi = zone?.label ?: "None",
            poiTop = zone?.top,
            poiBottom = zone?.bottom,
            fvgTop = fvg?.top,
            fvgBottom = fvg?.bottom,
            orderBlockTop = orderBlock?.top,
            orderBlockBottom = orderBlock?.bottom,
            entry = entry,
            takeProfit1 = tp1,
            takeProfit2 = tp2,
            riskReward = rr,
            equilibrium = equilibrium,
            premiumDiscount = premiumDiscount,
            ote = ote,
            killzone = kz,
            narrative = narrative,
        )
    }

    private fun waitReason(
        direction: String,
        htfBias: String,
        timeframe: String,
        lower: StructureRead,
        sweep: LiquiditySweep?,
        fvg: Zone?,
        orderBlock: Zone?,
        zone: Zone?,
        entry: Double?,
        rr: Double?,
        premiumDiscount: String,
        ote: String,
    ): String {
        val biasText = when {
            htfBias == "BULLISH" -> "HTF is bullish"
            htfBias == "BEARISH" -> "HTF is bearish"
            else -> "HTF has no clear direction"
        }
        return when {
            htfBias == "NEUTRAL" -> "WAIT: $biasText. Waiting for higher-timeframe bias to form."
            lower.bos == "NONE" && lower.choch == "NONE" && sweep == null ->
                "WAIT: $biasText, but LTF $timeframe has no BOS, CHoCH or liquidity sweep. Wait for confirmation."
            zone == null -> "WAIT: $biasText and LTF structure is present, but there is no unmitigated FVG or order block to enter from."
            entry == null -> "WAIT: $biasText, but price is outside the POI. Wait for a retest of ${zone.label} ${fmt(zone.bottom)}–${fmt(zone.top)}."
            rr == null || rr < 2.0 -> "WAIT: $biasText, but the structural target gives less than 1:2 R:R. No trade."
            premiumDiscount == "PREMIUM" && direction == "BUY" ->
                "WAIT: $biasText, but price is in premium. Buy only from a discount POI."
            premiumDiscount == "DISCOUNT" && direction == "SELL" ->
                "WAIT: $biasText, but price is in discount. Sell only from a premium POI."
            else -> "WAIT: $biasText, but confluence is not complete. $ote."
        }
    }

    private fun readStructure(bars: List<AnalyzerBar>): StructureRead {
        if (bars.size < 10) return StructureRead("RANGE", "MIXED SWINGS", null, null, "NONE", "NONE")
        val swings = swings(bars, strength = 2)
        val highs = swings.filter { it.isHigh }
        val lows = swings.filter { !it.isHigh }
        val lastHighs = highs.takeLast(2)
        val lastLows = lows.takeLast(2)
        val higherHigh = lastHighs.size == 2 && lastHighs[1].price > lastHighs[0].price
        val lowerHigh = lastHighs.size == 2 && lastHighs[1].price < lastHighs[0].price
        val higherLow = lastLows.size == 2 && lastLows[1].price > lastLows[0].price
        val lowerLow = lastLows.size == 2 && lastLows[1].price < lastLows[0].price
        val direction = when {
            higherHigh && higherLow -> "UPTREND"
            lowerHigh && lowerLow -> "DOWNTREND"
            else -> "RANGE"
        }
        val label = when {
            higherHigh && higherLow -> "HH + HL"
            lowerHigh && lowerLow -> "LH + LL"
            higherHigh && lowerLow -> "HH + LL"
            lowerHigh && higherLow -> "LH + HL"
            else -> "MIXED SWINGS"
        }
        val swingHigh = highs.lastOrNull()?.price
        val swingLow = lows.lastOrNull()?.price
        val lastClose = bars.last().close
        val bos = when {
            swingHigh != null && lastClose > swingHigh -> "BULLISH BOS"
            swingLow != null && lastClose < swingLow -> "BEARISH BOS"
            else -> "NONE"
        }
        val priorLow = lastLows.firstOrNull()?.price
        val priorHigh = lastHighs.firstOrNull()?.price
        val choch = when {
            direction == "UPTREND" && priorLow != null && lastClose < priorLow -> "BEARISH CHoCH"
            direction == "DOWNTREND" && priorHigh != null && lastClose > priorHigh -> "BULLISH CHoCH"
            else -> "NONE"
        }
        return StructureRead(direction, label, swingHigh, swingLow, bos, choch)
    }

    private fun swings(bars: List<AnalyzerBar>, strength: Int): List<Swing> {
        if (bars.size < strength * 2 + 1) return emptyList()
        val result = mutableListOf<Swing>()
        for (index in strength until bars.size - strength) {
            val current = bars[index]
            val neighbours = (index - strength..index + strength).filter { it != index }
            if (neighbours.all { current.high > bars[it].high }) result += Swing(index, current.high, true)
            if (neighbours.all { current.low < bars[it].low }) result += Swing(index, current.low, false)
        }
        return result
    }

    private fun detectLiquiditySweep(bars: List<AnalyzerBar>): LiquiditySweep? {
        if (bars.size < 20) return null
        val pivots = swings(bars, strength = 2)
        val start = max(0, bars.size - 14)
        var best: LiquiditySweep? = null
        for (index in start until bars.size) {
            val candle = bars[index]
            val priorHighs = pivots.filter { it.isHigh && it.index < index - 1 }
            val priorLows = pivots.filter { !it.isHigh && it.index < index - 1 }
            val high = priorHighs.lastOrNull()?.price
            val low = priorLows.lastOrNull()?.price
            if (high != null && candle.high > high && candle.close < high) {
                best = LiquiditySweep("BEARISH", high, "Buy-side liquidity swept above ${fmt(high)}")
            }
            if (low != null && candle.low < low && candle.close > low) {
                best = LiquiditySweep("BULLISH", low, "Sell-side liquidity swept below ${fmt(low)}")
            }
        }
        return best
    }

    private fun detectFvg(bars: List<AnalyzerBar>): Zone? {
        if (bars.size < 5) return null
        var found: Zone? = null
        val start = max(2, bars.size - 80)
        for (index in start until bars.size) {
            val first = bars[index - 2]
            val third = bars[index]
            val bullish = third.low > first.high
            val bearish = third.high < first.low
            if (!bullish && !bearish) continue
            val top = if (bullish) third.low else first.low
            val bottom = if (bullish) first.high else third.high
            val mitigated = bars.drop(index + 1).any { later ->
                if (bullish) later.low <= bottom else later.high >= top
            }
            if (!mitigated) {
                found = Zone(top, bottom, if (bullish) "Bullish FVG" else "Bearish FVG", index)
            }
        }
        return found
    }

    private fun detectOrderBlock(bars: List<AnalyzerBar>, direction: String): Zone? {
        if (bars.size < 10) return null
        val atr = atr14(bars) ?: return null
        val start = max(1, bars.size - 60)
        var found: Zone? = null
        for (index in start until bars.size) {
            val candle = bars[index]
            val body = abs(candle.close - candle.open)
            if (body < atr * 0.45) continue
            if (direction == "UPTREND" || direction == "RANGE") {
                val previous = bars[index - 1]
                if (previous.close < previous.open && candle.close > candle.open &&
                    candle.close > previous.high
                ) {
                    found = Zone(previous.high, previous.low, "Bullish Order Block", index - 1)
                }
            }
            if (direction == "DOWNTREND" || direction == "RANGE") {
                val previous = bars[index - 1]
                if (previous.close > previous.open && candle.close < candle.open &&
                    candle.close < previous.low
                ) {
                    found = Zone(previous.high, previous.low, "Bearish Order Block", index - 1)
                }
            }
        }
        return found
    }

    private fun oteState(bars: List<AnalyzerBar>, price: Double): String {
        if (bars.size < 20) return "OTE unavailable"
        val recent = bars.takeLast(30)
        val highIndex = recent.indices.maxByOrNull { recent[it].high } ?: return "OTE unavailable"
        val lowIndex = recent.indices.minByOrNull { recent[it].low } ?: return "OTE unavailable"
        val high = recent[highIndex].high
        val low = recent[lowIndex].low
        val range = high - low
        if (range <= 0.0) return "OTE unavailable"
        return if (lowIndex < highIndex) {
            val zoneTop = high - range * 0.62
            val zoneBottom = high - range * 0.79
            if (price in zoneBottom..zoneTop) "OTE LONG" else "Above/below long OTE"
        } else {
            val zoneBottom = low + range * 0.62
            val zoneTop = low + range * 0.79
            if (price in zoneBottom..zoneTop) "OTE SHORT" else "Above/below short OTE"
        }
    }

    private fun killzone(nowMs: Long): String {
        val session = SessionEngine.state(nowMs).label
        return when {
            session.contains("London + New York", true) -> "London/NY overlap killzone"
            session.contains("London", true) -> "London killzone"
            session.contains("New York", true) -> "New York killzone"
            session.contains("Tokyo", true) -> "Tokyo killzone"
            else -> "Outside primary killzone"
        }
    }

    private fun validCandles(candles: List<AnalyzerBar>): List<AnalyzerBar> =
        candles.asSequence().filter {
            it.complete && it.timeframe.uppercase(Locale.ROOT) in timeframes &&
                it.timestampMs > 0L &&
                it.open.isFinite() && it.high.isFinite() && it.low.isFinite() && it.close.isFinite() &&
                it.open > 0.0 && it.low > 0.0 &&
                it.high >= maxOf(it.open, it.close, it.low) &&
                it.low <= minOf(it.open, it.close)
        }.distinctBy { "${it.timeframe}:${it.timestampMs}" }
            .sortedBy { it.timestampMs }.toList()

    private fun nextHigherTimeframe(timeframe: String): String = when (timeframe) {
        "M1" -> "M5"
        "M5" -> "M15"
        "M15" -> "H1"
        "M30" -> "H4"
        "H1" -> "H4"
        "H4" -> "D1"
        "D1" -> "W1"
        "W1" -> "MN"
        "MN" -> "MN"
        else -> "H1"
    }

    private fun averageTrueRange(bars: List<AnalyzerBar>): Double? {
        if (bars.size < 3) return null
        val ranges = (1 until bars.size).map { i ->
            val current = bars[i]
            val previousClose = bars[i - 1].close
            maxOf(
                current.high - current.low,
                abs(current.high - previousClose),
                abs(current.low - previousClose)
            )
        }
        return ranges.average().takeIf { it.isFinite() && it > 0.0 }
    }

    private fun atr14(bars: List<AnalyzerBar>): Double? {
        if (bars.size < 15) return null
        return averageTrueRange(bars.takeLast(15))
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.5f", value).trimEnd('0').trimEnd('.')
}

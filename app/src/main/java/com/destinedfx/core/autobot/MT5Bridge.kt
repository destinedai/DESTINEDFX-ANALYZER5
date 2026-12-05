package com.destinedfx.core.autobot

import kotlin.math.PI
import kotlin.math.sin

/**
 * The single seam between the auto bot and a broker. LIVE implementations talk to the MT5
 * terminal; [SimulatedMT5Bridge] runs the identical flow (connect, quotes, open, SL/TP close,
 * balance) with no real money so START can be proven on any phone.
 */
interface MT5Bridge {
    val mode: BridgeMode
    fun connect(login: String, password: String, server: String, requestedMode: AccountMode): LoginResult
    fun disconnect()
    fun isConnected(): Boolean
    fun account(): AccountSnapshot?
    fun quote(symbol: String): Quote?
    fun bars(symbol: String, count: Int): List<Bar>
    fun openPositions(): List<OpenPosition>
    fun open(symbol: String, side: TradeSide, volume: Double, stopLoss: Double, takeProfit: Double, confidence: Int): OrderResult
    fun modifyStop(ticket: Long, newStopLoss: Double): Boolean
    fun close(ticket: Long, reason: CloseReason): ClosedDeal?
    fun closedDeals(): List<ClosedDeal>
}

object AutoBotUniverse {
    val symbols: List<String> = listOf(
        "XAUUSD", "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
        "EURGBP", "EURJPY", "GBPJPY", "BTCUSD", "ETHUSD", "US30", "US100", "NAS100", "SPX500",
    )

    fun basePrice(symbol: String): Double = when (symbol) {
        "XAUUSD" -> 2650.0; "EURUSD" -> 1.0850; "GBPUSD" -> 1.2700; "USDJPY" -> 150.0
        "USDCHF" -> 0.8800; "AUDUSD" -> 0.6600; "USDCAD" -> 1.3600; "NZDUSD" -> 0.6000
        "EURGBP" -> 0.8550; "EURJPY" -> 163.0; "GBPJPY" -> 190.0; "BTCUSD" -> 65000.0
        "ETHUSD" -> 3200.0; "US30" -> 39000.0; "US100", "NAS100" -> 18000.0; "SPX500" -> 5200.0
        else -> 100.0
    }

    /** USD profit per 1.0 price unit per 1.0 lot. */
    fun usdPerPoint(symbol: String, price: Double): Double = when {
        symbol == "XAUUSD" -> 100.0
        symbol in setOf("BTCUSD", "ETHUSD", "US30", "US100", "NAS100", "SPX500") -> 1.0
        symbol.endsWith("USD") -> 100_000.0
        symbol.startsWith("USD") -> 100_000.0 / price
        symbol.endsWith("JPY") -> 100_000.0 / 150.0
        symbol.endsWith("GBP") -> 100_000.0 * 1.27
        else -> 100_000.0
    }

    fun spreadFor(symbol: String, price: Double): Double = when (symbol) {
        "XAUUSD" -> 0.20; "BTCUSD" -> 15.0; "ETHUSD" -> 1.2
        "US30" -> 2.0; "US100", "NAS100" -> 1.5; "SPX500" -> 0.5
        else -> if (symbol.endsWith("JPY")) 0.012 else price * 0.00001
    }
}

enum class SimulatedRegime { UPTREND, DOWNTREND, SIDEWAYS }

/**
 * Deterministic broker simulator. Each symbol follows a scripted regime; [advance] moves time
 * forward one bar and fills SL/TP exactly like a broker would. Balance changes only by realised
 * deal profit, so Trade Review can be reconciled against it to the cent.
 */
class SimulatedMT5Bridge(
    private val startingBalance: Double = 10_000.0,
    private val regimes: Map<String, SimulatedRegime> = AutoBotUniverse.symbols.associateWith { SimulatedRegime.SIDEWAYS },
    private val barMillis: Long = 60_000L,
    private val history: Int = 120,
    startMillis: Long = 0L,
    private val connectLatencyMillis: Long = 0L,
) : MT5Bridge {
    override val mode: BridgeMode = BridgeMode.SIMULATED

    data class Credentials(val login: String, val password: String, val server: String, val mode: AccountMode)

    /** Accounts the simulator will accept, mirroring how MT5 validates login/password/server. */
    var acceptedAccounts: List<Credentials> = listOf(
        Credentials("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO),
        Credentials("50100300", "trade-real", "Deriv-Server", AccountMode.REAL),
    )

    private val regimeOverrides = HashMap<String, SimulatedRegime>()
    private val regimeAnchor = HashMap<String, Pair<Int, Double>>()
    private var connected = false
    private var current: Credentials? = null
    private var balance = startingBalance
    private var nextTicket = 1000L
    private var clock = startMillis
    private val series = HashMap<String, MutableList<Bar>>()
    private val positions = LinkedHashMap<Long, OpenPosition>()
    private val deals = ArrayList<ClosedDeal>()
    private var step = 0

    init {
        AutoBotUniverse.symbols.forEach { s ->
            val bars = ArrayList<Bar>()
            for (i in 0 until history) bars += makeBar(s, i, clock - (history - i) * barMillis)
            series[s] = bars
        }
        step = history
    }

    fun nowMillis(): Long = clock

    override fun connect(login: String, password: String, server: String, requestedMode: AccountMode): LoginResult {
        if (connectLatencyMillis > 0) Thread.sleep(connectLatencyMillis)
        val byLogin = acceptedAccounts.firstOrNull { it.login == login.trim() }
            ?: return LoginResult.Failure(LoginFailure.WRONG_LOGIN)
        if (!byLogin.server.equals(server.trim(), ignoreCase = true)) return LoginResult.Failure(LoginFailure.WRONG_SERVER)
        if (byLogin.password != password) return LoginResult.Failure(LoginFailure.WRONG_PASSWORD)
        if (byLogin.mode != requestedMode) return LoginResult.Failure(LoginFailure.MODE_MISMATCH, detectedMode = byLogin.mode)
        connected = true
        current = byLogin
        return LoginResult.Success(account()!!)
    }

    override fun disconnect() { connected = false }

    override fun isConnected(): Boolean = connected

    override fun account(): AccountSnapshot? {
        val c = current ?: return null
        if (!connected) return null
        val floating = openPositions().sumOf { it.floatingProfit }
        return AccountSnapshot(c.login, c.server, c.mode, "USD", round2(balance), round2(balance + floating), clock)
    }

    override fun quote(symbol: String): Quote? {
        val last = series[symbol]?.lastOrNull() ?: return null
        val spread = AutoBotUniverse.spreadFor(symbol, last.close)
        return Quote(symbol, last.close - spread / 2, last.close + spread / 2, clock)
    }

    override fun bars(symbol: String, count: Int): List<Bar> = series[symbol]?.takeLast(count).orEmpty()

    override fun openPositions(): List<OpenPosition> = positions.values.map { p ->
        val q = quote(p.symbol)
        val exit = if (q == null) p.entry else if (p.side == TradeSide.BUY) q.bid else q.ask
        p.copy(floatingProfit = profitOf(p, exit))
    }

    override fun open(symbol: String, side: TradeSide, volume: Double, stopLoss: Double, takeProfit: Double, confidence: Int): OrderResult {
        if (!connected) return OrderResult.Rejected("MT5 not connected")
        val q = quote(symbol) ?: return OrderResult.Rejected("No quote for $symbol")
        val entry = if (side == TradeSide.BUY) q.ask else q.bid
        val p = OpenPosition(nextTicket++, symbol, side, volume, entry, stopLoss, takeProfit, stopLoss, clock, confidence)
        positions[p.ticket] = p
        return OrderResult.Filled(p)
    }

    override fun modifyStop(ticket: Long, newStopLoss: Double): Boolean {
        val p = positions[ticket] ?: return false
        positions[ticket] = p.copy(stopLoss = newStopLoss)
        return true
    }

    override fun close(ticket: Long, reason: CloseReason): ClosedDeal? {
        val p = positions[ticket] ?: return null
        val q = quote(p.symbol) ?: return null
        return settle(p, if (p.side == TradeSide.BUY) q.bid else q.ask, reason)
    }

    override fun closedDeals(): List<ClosedDeal> = deals.toList()

    /** Advance one bar on every symbol and let the "broker" fill any stop or target that was touched. */
    fun advance() {
        clock += barMillis
        AutoBotUniverse.symbols.forEach { s ->
            val bars = series.getValue(s)
            bars += makeBar(s, step, clock)
            if (bars.size > MAX_BARS) bars.subList(0, bars.size - MAX_BARS).clear()
        }
        step++
        positions.values.toList().forEach { p ->
            val bar = series.getValue(p.symbol).last()
            val trailed = p.stopLoss != p.initialStopLoss
            val slReason = if (trailed) CloseReason.TRAILING_STOP else CloseReason.STOP_LOSS
            when (p.side) {
                TradeSide.BUY -> when {
                    bar.low <= p.stopLoss -> settle(p, p.stopLoss, slReason)
                    bar.high >= p.takeProfit -> settle(p, p.takeProfit, CloseReason.TAKE_PROFIT)
                }
                TradeSide.SELL -> when {
                    bar.high >= p.stopLoss -> settle(p, p.stopLoss, slReason)
                    bar.low <= p.takeProfit -> settle(p, p.takeProfit, CloseReason.TAKE_PROFIT)
                }
            }
        }
    }

    private fun settle(p: OpenPosition, exit: Double, reason: CloseReason): ClosedDeal {
        positions.remove(p.ticket)
        val profit = round2(profitOf(p, exit))
        balance = round2(balance + profit)
        val deal = ClosedDeal(p.ticket, p.symbol, p.side, p.volume, p.entry, exit, profit, p.openedAtMillis, clock, reason, current?.mode ?: AccountMode.DEMO)
        deals += deal
        return deal
    }

    private fun profitOf(p: OpenPosition, exit: Double): Double {
        val diff = if (p.side == TradeSide.BUY) exit - p.entry else p.entry - exit
        return diff * p.volume * AutoBotUniverse.usdPerPoint(p.symbol, exit)
    }

    /** Regimes can be switched mid-run (e.g. to force a reversal) without a price gap. */
    fun setRegime(symbol: String, regime: SimulatedRegime) {
        regimeOverrides[symbol] = regime
        regimeAnchor[symbol] = step to centerAt(symbol, step)
    }

    private fun slope(symbol: String): Double = when (regimeOverrides[symbol] ?: regimes[symbol] ?: SimulatedRegime.SIDEWAYS) {
        SimulatedRegime.UPTREND -> 0.35
        SimulatedRegime.DOWNTREND -> -0.35
        SimulatedRegime.SIDEWAYS -> 0.0
    }

    private fun centerAt(symbol: String, i: Int): Double {
        val base = AutoBotUniverse.basePrice(symbol)
        val unit = base * 0.001
        val phase = (symbol.hashCode() and 0xff) / 40.0
        // The wave flips with the trend so a downtrend is an exact mirror of an uptrend (no directional edge).
        val mirror = if (slope(symbol) < 0) -1.0 else 1.0
        val wave = mirror * 1.2 * unit * sin(i * 2 * PI / 8 + phase)
        val anchor = regimeAnchor[symbol]
        return if (anchor == null) {
            base + unit * slope(symbol) * i + wave
        } else {
            val (start, value) = anchor
            val anchorWave = mirror * 1.2 * unit * sin(start * 2 * PI / 8 + phase)
            value - anchorWave + unit * slope(symbol) * (i - start) + wave
        }
    }

    private fun makeBar(symbol: String, i: Int, time: Long): Bar {
        val unit = AutoBotUniverse.basePrice(symbol) * 0.001
        val open = centerAt(symbol, i - 1)
        val close = centerAt(symbol, i)
        return Bar(time, open, maxOf(open, close) + unit * 0.4, minOf(open, close) - unit * 0.4, close)
    }

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0

    private companion object {
        /** The app runs for hours at one bar per 5 s; the strategy only ever reads the last 150. */
        const val MAX_BARS = 600
    }
}

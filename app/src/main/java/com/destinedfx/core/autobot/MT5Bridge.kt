package com.destinedfx.core.autobot

/**
 * The single seam between the auto bot strategy engine and a REAL broker MT5 terminal.
 * There is no simulated implementation: orders are executed only by DestinedFXTraderEA.mq5
 * on the paired MT5 terminal.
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


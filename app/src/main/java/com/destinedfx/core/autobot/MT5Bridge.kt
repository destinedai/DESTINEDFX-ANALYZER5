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
        // Locked 17; NAS100 is an alias of US100 (EA resolves terminal symbol).
        "XAUUSD", "XAGUSD", "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
        "EURGBP", "EURJPY", "GBPJPY", "BTCUSD", "ETHUSD", "US30", "US100", "SPX500",
    )
}


package com.destinedfx.core.autobot

/**
 * Pure-Kotlin auto-trading domain. Nothing in this package imports Android, so the whole bot
 * (scanner, risk rules, simulated bridge, trade review, notifications model) is unit-testable on
 * a plain JVM in seconds and runs identically inside the app and the API 34 emulator.
 */

enum class TradeSide { BUY, SELL }

enum class AccountMode { DEMO, REAL }

enum class BridgeMode { LIVE, SIMULATED }

data class Bar(
    val openTimeMillis: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
)

data class Quote(
    val symbol: String,
    val bid: Double,
    val ask: Double,
    val timeMillis: Long,
) {
    val spread: Double get() = ask - bid
    val mid: Double get() = (bid + ask) / 2.0
}

data class AccountSnapshot(
    val login: String,
    val server: String,
    val mode: AccountMode,
    val currency: String,
    val balance: Double,
    val equity: Double,
    val timeMillis: Long,
)

data class OpenPosition(
    val ticket: Long,
    val symbol: String,
    val side: TradeSide,
    val volume: Double,
    val entry: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val initialStopLoss: Double,
    val openedAtMillis: Long,
    val confidence: Int,
    val floatingProfit: Double = 0.0,
)

enum class CloseReason(val label: String) {
    TAKE_PROFIT("TP"),
    STOP_LOSS("SL"),
    TRAILING_STOP("Trailing stop"),
    REVERSAL("Reversal"),
    DAILY_LOSS_LIMIT("Daily loss limit"),
    DAILY_PROFIT_TARGET("Daily profit target"),
    BOT_STOPPED("Bot stopped"),
}

data class ClosedDeal(
    val ticket: Long,
    val symbol: String,
    val side: TradeSide,
    val volume: Double,
    val entry: Double,
    val exit: Double,
    val profit: Double,
    val openedAtMillis: Long,
    val closedAtMillis: Long,
    val reason: CloseReason,
    val mode: AccountMode,
)

enum class LoginFailure(val userMessage: String) {
    WRONG_PASSWORD("Wrong password. Use your MT5 TRADING password, NOT your broker website / Trader Area password."),
    WRONG_LOGIN("Account number not found on this server. Use your MT5 account NUMBER (e.g. 40123456), NOT your email."),
    WRONG_SERVER("Server not found. Pick the exact server shown in your broker's MT5 account details."),
    MODE_MISMATCH("This is a DEMO/REAL mismatch: the account belongs to the other mode. Switch mode with one tap and retry."),
    NETWORK("Broker unreachable. Check your internet connection; we will retry automatically."),
}

sealed interface LoginResult {
    data class Success(val account: AccountSnapshot) : LoginResult
    data class Failure(val reason: LoginFailure, val detectedMode: AccountMode? = null) : LoginResult
}

sealed interface OrderResult {
    data class Filled(val position: OpenPosition) : OrderResult
    data class Rejected(val message: String) : OrderResult
}

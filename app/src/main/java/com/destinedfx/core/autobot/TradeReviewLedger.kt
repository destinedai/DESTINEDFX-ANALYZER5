package com.destinedfx.core.autobot

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

data class EquityPoint(val timeMillis: Long, val cumulativeProfit: Double)

data class TradeReviewToday(
    val mode: AccountMode,
    val closed: List<ClosedDeal>,
    val open: List<OpenPosition>,
    val realisedProfit: Double,
    val floatingProfit: Double,
    val wins: Int,
    val losses: Int,
    val equityCurve: List<EquityPoint>,
) {
    val isEmpty: Boolean get() = closed.isEmpty() && open.isEmpty()
    val winRatePercent: Int get() = if (wins + losses == 0) 0 else wins * 100 / (wins + losses)
    val emptyMessage: String get() = "No trades today"
}

/**
 * Trade Review built ONLY from broker deals: today's deals for the selected REAL or DEMO account,
 * never mixed. [matchesBalance] proves the realised P/L explains the broker balance change.
 */
object TradeReviewLedger {
    fun today(
        deals: List<ClosedDeal>, open: List<OpenPosition>, mode: AccountMode,
        nowMillis: Long, zone: ZoneId,
    ): TradeReviewToday {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val closed = deals
            .filter { it.mode == mode && Instant.ofEpochMilli(it.closedAtMillis).atZone(zone).toLocalDate() == today }
            .sortedBy { it.closedAtMillis }
        var running = 0.0
        val curve = closed.map { running = round2(running + it.profit); EquityPoint(it.closedAtMillis, running) }
        return TradeReviewToday(
            mode = mode,
            closed = closed,
            open = open,
            realisedProfit = round2(closed.sumOf { it.profit }),
            floatingProfit = round2(open.sumOf { it.floatingProfit }),
            wins = closed.count { it.profit > 0 },
            losses = closed.count { it.profit <= 0 },
            equityCurve = curve,
        )
    }

    fun matchesBalance(review: TradeReviewToday, dayStartBalance: Double, currentBalance: Double): Boolean =
        abs(round2(dayStartBalance + review.realisedProfit) - round2(currentBalance)) < 0.005

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
}

data class TimedLogin(
    val result: LoginResult,
    val loginMillis: Long,
    val balanceMillis: Long?,
    val journal: List<String>,
)

/** Measures login and first-balance latency and writes the exact lines shown in the Journal. */
object LoginTimingJournal {
    const val LOGIN_BUDGET_MILLIS = 5_000L

    fun measure(
        bridge: MT5Bridge, login: String, password: String, server: String, mode: AccountMode,
        clock: () -> Long = System::currentTimeMillis,
    ): TimedLogin {
        val t0 = clock()
        val lines = mutableListOf("Login started T (account $login on $server, $mode)")
        val result = bridge.connect(login, password, server, mode)
        val loginMs = clock() - t0
        lines += "Login finished T+${secs(loginMs)}s - " + when (result) {
            is LoginResult.Success -> "OK"
            is LoginResult.Failure -> result.reason.userMessage
        }
        var balanceMs: Long? = null
        if (result is LoginResult.Success) {
            val account = bridge.account()
            balanceMs = clock() - t0
            lines += "Balance T+${secs(balanceMs)}s - $${AutoTraderEngine.money(account?.balance ?: 0.0)} (${account?.mode})"
        }
        return TimedLogin(result, loginMs, balanceMs, lines)
    }

    private fun secs(ms: Long) = String.format(java.util.Locale.US, "%.2f", ms / 1000.0)
}

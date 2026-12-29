package com.example

import com.example.ui.TradeReviewCalculator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TradeReviewCalculatorTest {
    private val today = LocalDate.of(2026, 12, 5)

    private fun deal(ticket: String, closedAt: String, profit: Double) = JSONObject()
        .put("ticket", ticket).put("symbol", "EURUSD").put("direction", "BUY")
        .put("volume", 0.1).put("entry_price", 1.1).put("price", 1.2)
        .put("closed_at", closedAt).put("profit", profit)

    @Test
    fun summarizesOnlyTodaysClosedDealsAndIgnoresOpenPositions() {
        val deals = listOf(
            deal("1", "2026-12-05T08:00:00Z", 50.0),
            deal("2", "2026-12-05T09:00:00Z", -20.0),
            deal("3", "2026-12-04T23:59:00Z", 999.0),
        )
        val positions = listOf(JSONObject().put("ticket", "9").put("symbol", "XAUUSD")
            .put("direction", "SELL").put("volume", 0.05).put("open_price", 2000.0).put("floating_profit", 5.0))

        val s = TradeReviewCalculator.summarize(positions, deals, today)

        // Open position (ticket 9, +5 floating) is not a Review row
        // and enters no total.
        assertEquals(2, s.totalTrades)
        assertEquals(30.0, s.closedProfit, 1e-9)
        assertEquals(0.0, s.openProfit, 1e-9)
        assertEquals(30.0, s.totalProfit, 1e-9)
        assertEquals(listOf("2", "1"), s.rows.map { it.ticket })
        assertEquals(1, s.wins)
        assertEquals(1, s.losses)
        assertEquals(50.0, s.winRate!!, 1e-9)
        assertEquals(50.0, s.biggestWin!!, 1e-9)
        assertEquals(-20.0, s.biggestLoss!!, 1e-9)
        assertEquals(listOf(0.0, 50.0, 30.0), s.equityPoints)
    }

    @Test
    fun groupsClosedTradesByDayWithNetSubtotals() {
        val deals = listOf(
            deal("1", "2026-12-05T08:00:00Z", 50.0).put("commission", -2.0),
            deal("2", "2026-12-05T09:00:00Z", -20.0),
            deal("3", "2026-12-04T10:00:00Z", 10.0),
        )
        val days = TradeReviewCalculator.groupByDay(
            TradeReviewCalculator.summarizeAll(emptyList(), deals).rows)
        assertEquals(2, days.size)
        assertEquals(today, days[0].date)
        assertEquals(28.0, days[0].netProfit, 1e-9)
        assertEquals(30.0, days[0].profit, 1e-9)
        assertEquals(listOf("2", "1"), days[0].rows.map { it.ticket })
        assertEquals(10.0, days[1].netProfit, 1e-9)
    }

    @Test
    fun emptyAccountReportsNoTradesWithoutFakeValues() {
        val s = TradeReviewCalculator.summarize(emptyList(), emptyList(), today)
        assertEquals(0, s.totalTrades)
        assertNull(s.winRate)
        assertNull(s.biggestWin)
        assertNull(s.biggestLoss)
        assertEquals(emptyList<Double>(), s.equityPoints)
    }
}

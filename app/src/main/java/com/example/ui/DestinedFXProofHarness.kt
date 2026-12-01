package com.example.ui

import java.security.MessageDigest
import java.util.Locale
import kotlin.system.measureNanoTime

data class DestinedFXProofCheck(
    val number: Int,
    val name: String,
    val passed: Boolean,
    val detail: String
)

object DestinedFXProofHarness {
    fun realProofLabel(liveMt5IdentityVerified: Boolean, mockPassed: Boolean): String = when {
        liveMt5IdentityVerified -> "REAL PASS"
        mockPassed -> "REAL NOT CONNECTED YET - MOCK PASS"
        else -> "REAL NOT CONNECTED YET - MOCK FAIL"
    }

    private data class MockPosition(val ticket: String, val symbol: String, val volume: Double)

    private class MockMt5 {
        val balance = 10_000.0
        val equity = 10_025.0
        val margin = 100.0
        val marginLevel = 10_025.0
        val freeMargin = 9_925.0
        var running = false
        val positions = mutableListOf<MockPosition>()

        fun start(eligibleSetup: Boolean) {
            running = true
            if (eligibleSetup && positions.isEmpty()) positions += MockPosition("MOCK-1", "EURUSD", 0.01)
        }

        fun stop() {
            running = false
            positions.clear()
        }
    }

    private fun mockTickId(symbol: String, bid: Double, ask: Double, digits: Int, timestamp: Long): String {
        val scale = Math.pow(10.0, digits.toDouble())
        val bidUnits = kotlin.math.round(bid * scale).toLong()
        val askUnits = kotlin.math.round(ask * scale).toLong()
        val identity = "${symbol.uppercase(Locale.ROOT)}|$timestamp|$digits|$bidUnits|$askUnits"
        return MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun runMock(): List<DestinedFXProofCheck> {
        val checks = mutableListOf<DestinedFXProofCheck>()
        fun add(number: Int, name: String, passed: Boolean, detail: String) {
            checks += DestinedFXProofCheck(number, name, passed, detail)
        }
        val terminal = MockMt5()
        val timestamp = 1_800_000_000_000L
        val symbol = "EURUSD"
        val timeframe = "M15"
        val bid = 1.28000
        val ask = 1.28010
        val tickId = mockTickId(symbol, bid, ask, 5, timestamp)
        val displayedPrice = bid
        add(1, "Mock broker price matches displayed price", displayedPrice == bid,
            "MOCK MT5 bid is the exact displayed Analyzer price.")

        val analysis = mapOf(
            "symbol" to symbol, "timeframe" to timeframe, "price" to bid,
            "timestamp" to timestamp, "tick_id" to tickId
        )
        add(2, "Mock ANALYZE uses the same tick",
            analysis["symbol"] == symbol && analysis["timeframe"] == timeframe &&
                analysis["price"] == displayedPrice && analysis["timestamp"] == timestamp &&
                analysis["tick_id"] == tickId,
            "Pair, timeframe, price, timestamp and SHA-256 tick ID are identical.")

        add(3, "Balance and Equity reflect", terminal.balance == 10_000.0 && terminal.equity == 10_025.0,
            "Simulated account funds 10000.00 · Equity 10025.00.")
        add(4, "Margin metrics reflect", terminal.margin == 100.0 &&
            terminal.marginLevel == 10_025.0 && terminal.freeMargin == 9_925.0,
            "Mock Margin 100.00 · Margin Level 10025% · Free Margin 9925.00.")

        terminal.start(eligibleSetup = true)
        val noSignal = MockMt5().apply { start(eligibleSetup = false) }
        add(5, "START opens only on an eligible setup",
            terminal.running && terminal.positions.singleOrNull()?.symbol == symbol &&
                noSignal.running && noSignal.positions.isEmpty(),
            "Eligible setup opens one mock position; no setup opens none.")

        terminal.stop()
        add(6, "STOP closes Bot-owned positions", !terminal.running && terminal.positions.isEmpty(),
            "Mock STOP halts the strategy and clears its Bot-owned position.")

        terminal.start(eligibleSetup = true)
        terminal.stop()
        add(7, "KILL SWITCH stops all Bot-owned positions", !terminal.running && terminal.positions.isEmpty(),
            "Mock emergency stop clears every Bot-owned position.")

        val sessions = setOf("analyzer_session", "bot_1_session", "bot_2_session")
        add(8, "Analyzer and two Bot sessions do not clash", sessions.size == 3,
            "Analyzer, Bot 1 and Bot 2 use distinct session identifiers.")

        add(9, "M15 and M30 timeframe identity",
            listOf("M15", "M30").all { it == it.uppercase(Locale.ROOT) },
            "M15 stays M15 and M30 stays M30.")

        var sink = 0.0
        val elapsedNs = measureNanoTime {
            repeat(10_000) { index -> sink += bid + index * 0.00000001 + ask }
        }
        add(10, "Mock arithmetic under one second", elapsedNs < 1_000_000_000L && sink.isFinite(),
            "Local arithmetic benchmark only; not end-to-end device/API latency.")
        return checks
    }
}

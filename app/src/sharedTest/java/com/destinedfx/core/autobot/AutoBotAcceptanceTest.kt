package com.destinedfx.core.autobot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * Acceptance proofs for the fully automated bot, run against [SimulatedMT5Bridge].
 * The same suite runs on the JVM (fast check) and on the API 34 emulator (androidTest mirror).
 */
class AutoBotAcceptanceTest {
    private val day0 = 1_780_000_000_000L - (1_780_000_000_000L % 86_400_000L) + 8 * 3_600_000L

    private fun bridge(vararg regimes: Pair<String, SimulatedRegime>) = SimulatedMT5Bridge(
        startingBalance = 10_000.0,
        regimes = AutoBotUniverse.symbols.associateWith { SimulatedRegime.SIDEWAYS } + regimes,
        startMillis = day0,
    )

    private fun SimulatedMT5Bridge.loginDemo() =
        connect("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO)

    @Test
    fun testBotNotBiased() {
        // Same symbol, mirrored markets: any directional edge in the strategy would show up as asymmetry.
        val upMarket = bridge("XAUUSD" to SimulatedRegime.UPTREND)
        val downMarket = bridge("XAUUSD" to SimulatedRegime.DOWNTREND)
        val flatMarket = bridge()
        fun cycle(m: SimulatedMT5Bridge): List<ConfluenceSignal> = (0 until 16).map {
            ConfluenceStrategy.evaluate("XAUUSD", m.bars("XAUUSD", 150), m.quote("XAUUSD")).also { m.advance() }
        }
        val ups = cycle(upMarket)
        val downs = cycle(downMarket)
        val flats = cycle(flatMarket)
        assertEquals("Mirrored markets must score identically",
            ups.map { it.confidence }, downs.map { it.confidence })
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND, "EURUSD" to SimulatedRegime.DOWNTREND)

        assertTrue("Uptrend must never SELL", ups.none { it.action == SignalAction.SELL })
        val up = ups.filter { it.action == SignalAction.BUY }.maxByOrNull { it.confidence }!!
        assertTrue("Uptrend best BUY ${up.confidence}%: ${up.reason}", up.confidence >= 75)
        assertTrue(up.stopLoss < up.entry && up.takeProfit > up.entry)
        assertTrue("Downtrend must never BUY", downs.none { it.action == SignalAction.BUY })
        val down = downs.filter { it.action == SignalAction.SELL }.maxByOrNull { it.confidence }!!
        assertTrue("Downtrend best SELL ${down.confidence}%: ${down.reason}", down.confidence >= 75)
        assertTrue(down.stopLoss > down.entry && down.takeProfit < down.entry)
        assertTrue("Sideways must always WAIT", flats.all { it.action == SignalAction.WAIT })

        val rrUp = (up.takeProfit - up.entry) / (up.entry - up.stopLoss)
        val rrDown = (down.entry - down.takeProfit) / (down.stopLoss - down.entry)
        assertEquals(2.0, rrUp, 1e-6)
        assertEquals(2.0, rrDown, 1e-6)

        assertTrue(b.loginDemo() is LoginResult.Success)
        val engine = AutoTraderEngine(b, symbols = listOf("XAUUSD", "EURUSD", "GBPUSD"))
        assertTrue(engine.start(b.nowMillis()))
        var guard = 0
        val opened = mutableListOf<OpenPosition>()
        while (guard++ < 40) {
            engine.scanAll(b.nowMillis()); b.advance()
            b.openPositions().forEach { p -> if (opened.none { it.ticket == p.ticket }) opened += p }
        }
        assertTrue("Bot must trade the uptrend", opened.any { it.symbol == "XAUUSD" })
        assertTrue("Uptrend trades are BUY only", opened.filter { it.symbol == "XAUUSD" }.all { it.side == TradeSide.BUY })
        assertTrue("Downtrend trades are SELL only", opened.filter { it.symbol == "EURUSD" }.all { it.side == TradeSide.SELL })
        assertFalse("Sideways must not trade", opened.any { it.symbol == "GBPUSD" })
        assertTrue(engine.log(LogFilter.SKIPS).any { it.text.contains("GBPUSD") && it.text.contains("Sideways") })
    }

    @Test
    fun testAutoBotEndToEnd() {
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND, "EURUSD" to SimulatedRegime.DOWNTREND)
        val events = mutableListOf<BotEvent>()
        val engine = AutoTraderEngine(b, onEvent = { events += it })

        assertFalse("START must refuse without MT5", engine.start(day0))
        assertTrue(b.loginDemo() is LoginResult.Success)
        assertTrue(engine.start(day0))
        var guard = 0
        while (events.none { it is BotEvent.Opened } && guard++ < 40) { engine.scanAll(b.nowMillis()); b.advance() }
        assertTrue("Bot must open a trade from a real signal", events.any { it is BotEvent.Opened })
        assertTrue("Max 2 open", b.openPositions().size <= 2)

        guard = 0
        while (b.closedDeals().size < 2 && guard++ < 200) {
            b.advance()
            repeat(engine.symbols.size) { engine.scanNextSymbol(b.nowMillis()) }
        }
        val closes = events.filterIsInstance<BotEvent.Closed>()
        assertTrue("Expected closes, got ${b.closedDeals()}", closes.size >= 2)
        assertTrue(closes.all { it.deal.reason in setOf(CloseReason.TAKE_PROFIT, CloseReason.TRAILING_STOP, CloseReason.STOP_LOSS, CloseReason.REVERSAL) })

        val account = b.account()!!
        assertEquals(10_000.0 + b.closedDeals().sumOf { it.profit }, account.balance, 0.005)
        val dash = engine.dashboard()
        assertTrue(dash.running)
        assertEquals(account.balance, dash.balance!!, 0.0)
        assertTrue(dash.tradesToday in 2..5)
        assertNotNull(dash.lastScanAtMillis)
        assertNotNull(dash.scanningNow)

        engine.stop(b.nowMillis())
        assertFalse(engine.isRunning())
        assertTrue(events.last() is BotEvent.Stopped)
    }

    @Test
    fun testRiskRulesDailyLossAndCooldown() {
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND)
        b.loginDemo()
        val events = mutableListOf<BotEvent>()
        val engine = AutoTraderEngine(
            b, AutoBotConfig(lossStreakLimit = 1, dailyLossLimitPercent = 50.0),
            symbols = listOf("XAUUSD"), onEvent = { events += it },
        )
        engine.start(day0)
        var guard = 0
        while (b.openPositions().isEmpty() && guard++ < 40) { engine.scanAll(b.nowMillis()); b.advance() }
        assertEquals(1, b.openPositions().size)
        b.setRegime("XAUUSD", SimulatedRegime.DOWNTREND)
        guard = 0
        while (events.none { it is BotEvent.Closed } && guard++ < 100) { b.advance(); engine.scanAll(b.nowMillis()) }
        val closed = events.filterIsInstance<BotEvent.Closed>().first()
        assertTrue("Reversal/SL must lose: ${closed.deal}", closed.deal.profit < 0)
        assertTrue(events.any { it is BotEvent.Paused })

        val strict = bridge("XAUUSD" to SimulatedRegime.UPTREND)
        strict.loginDemo()
        val strictEvents = mutableListOf<BotEvent>()
        val guarded = AutoTraderEngine(strict, AutoBotConfig(dailyLossLimitPercent = 0.01), listOf("XAUUSD"), onEvent = { strictEvents += it })
        guarded.start(day0)
        guard = 0
        while (strict.openPositions().isEmpty() && guard++ < 40) { guarded.scanAll(strict.nowMillis()); strict.advance() }
        assertEquals(1, strict.openPositions().size)
        strict.setRegime("XAUUSD", SimulatedRegime.DOWNTREND)
        guard = 0
        while (guarded.isRunning() && guard++ < 100) { strict.advance(); guarded.scanAll(strict.nowMillis()) }
        assertTrue(strictEvents.any { it is BotEvent.DailyLossLimitHit })
        assertFalse(guarded.isRunning())
        assertTrue(strict.openPositions().isEmpty())
    }

    @Test
    fun testTradeReviewMatchesBalance() {
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND, "EURUSD" to SimulatedRegime.DOWNTREND)
        b.loginDemo()
        val dayStart = b.account()!!.balance
        val engine = AutoTraderEngine(b)
        engine.start(day0)
        var guard = 0
        while (b.closedDeals().size < 2 && guard++ < 200) { b.advance(); engine.scanAll(b.nowMillis()) }

        val review = TradeReviewLedger.today(b.closedDeals(), b.openPositions(), AccountMode.DEMO, b.nowMillis(), ZoneOffset.UTC)
        assertTrue(review.closed.isNotEmpty())
        assertTrue(TradeReviewLedger.matchesBalance(review, dayStart, b.account()!!.balance))
        assertEquals(review.realisedProfit, review.equityCurve.last().cumulativeProfit, 0.005)

        val real = TradeReviewLedger.today(b.closedDeals(), emptyList(), AccountMode.REAL, b.nowMillis(), ZoneOffset.UTC)
        assertTrue("DEMO deals must never appear in REAL", real.isEmpty)
        assertEquals("No trades today", real.emptyMessage)

        val tomorrow = TradeReviewLedger.today(b.closedDeals(), emptyList(), AccountMode.DEMO, b.nowMillis() + 86_400_000L, ZoneOffset.UTC)
        assertTrue("Only TODAY's deals", tomorrow.closed.isEmpty())
    }

    @Test
    fun testNotificationFiresOnTradeClose() {
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND)
        b.loginDemo()
        val center = NotificationCenter()
        val notifier = BotEventNotifier(center)
        val engine = AutoTraderEngine(b, symbols = listOf("XAUUSD", "GBPUSD"), onEvent = { notifier.onEvent(it) })
        engine.start(day0)
        var guard = 0
        while (b.closedDeals().isEmpty() && guard++ < 200) { b.advance(); engine.scanAll(b.nowMillis()) }

        val all = center.all()
        assertTrue(all.any { it.title == "Auto Bot STARTED" && it.body.contains("Scanning 2 pairs") })
        assertTrue(all.any { it.title.startsWith("Bot OPENED BUY XAUUSD") && it.body.contains("Ticket #") && it.body.contains("Confidence") })
        val close = all.first { it.title.startsWith("Bot CLOSED") }
        assertEquals(NotificationTarget.TRADE_REVIEW, close.target)
        assertTrue(close.body.contains("Today's P/L now"))
        assertTrue(center.unreadCount() >= 3)
        assertFalse("Skips default OFF", all.any { it.category == NotificationCategory.BOT_SKIPS })

        center.markAllRead()
        assertEquals(0, center.unreadCount())
        center.prefs = center.prefs.with(NotificationCategory.BOT_TRADES, false)
        assertEquals(null, notifier.onEvent(BotEvent.Stopped(b.nowMillis(), "test")))
        assertEquals("Today", center.grouped(b.nowMillis(), ZoneOffset.UTC).first().first)
    }

    @Test
    fun testSkipNotificationsGroupedPer15Minutes() {
        val center = NotificationCenter().apply { prefs = prefs.with(NotificationCategory.BOT_SKIPS, true) }
        val notifier = BotEventNotifier(center)
        for (i in 0 until 180) notifier.onEvent(BotEvent.Skipped(day0 + i * 5_000L, "EURUSD", 55, "Confidence 55% < 75%"))
        assertEquals("One digest per 15 min, not every 5s", 0, center.all().size)
        notifier.onEvent(BotEvent.Skipped(day0 + 15 * 60_000L, "EURUSD", 55, "Confidence 55% < 75%"))
        assertEquals(1, center.all().size)
        assertTrue(center.all().first().body.contains("EURUSD"))
    }

    @Test
    fun testLoginTimingUnder5sAndClearErrors() {
        val b = SimulatedMT5Bridge(startMillis = day0, connectLatencyMillis = 150)
        val timed = LoginTimingJournal.measure(b, "40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO)
        assertTrue(timed.result is LoginResult.Success)
        assertTrue("Login ${timed.loginMillis}ms", timed.loginMillis < LoginTimingJournal.LOGIN_BUDGET_MILLIS)
        assertTrue("Balance ${timed.balanceMillis}ms", timed.balanceMillis!! < 3_000L)
        assertTrue(timed.journal[0].startsWith("Login started T"))
        assertTrue(timed.journal[1].startsWith("Login finished T+"))
        assertTrue(timed.journal[2].startsWith("Balance T+"))

        val fresh = SimulatedMT5Bridge(startMillis = day0)
        val wrongPw = fresh.connect("40100200", "website-password", "Deriv-Demo", AccountMode.DEMO) as LoginResult.Failure
        assertEquals(LoginFailure.WRONG_PASSWORD, wrongPw.reason)
        assertTrue(wrongPw.reason.userMessage.contains("TRADING password"))
        val email = fresh.connect("me@mail.com", "x", "Deriv-Demo", AccountMode.DEMO) as LoginResult.Failure
        assertTrue(email.reason.userMessage.contains("NOT your email"))
        val mismatch = fresh.connect("50100300", "trade-real", "Deriv-Server", AccountMode.DEMO) as LoginResult.Failure
        assertEquals(LoginFailure.MODE_MISMATCH, mismatch.reason)
        assertEquals(AccountMode.REAL, mismatch.detectedMode)
        assertTrue(fresh.connect("50100300", "trade-real", "Deriv-Server", mismatch.detectedMode!!) is LoginResult.Success)
        assertEquals(AccountMode.REAL, fresh.account()!!.mode)
    }

    @Test
    fun testDisconnectPausesBotWithoutFakeTrades() {
        val b = bridge("XAUUSD" to SimulatedRegime.UPTREND)
        b.loginDemo()
        val events = mutableListOf<BotEvent>()
        val engine = AutoTraderEngine(b, symbols = listOf("XAUUSD"), onEvent = { events += it })
        engine.start(day0)
        b.disconnect()
        engine.scanAll(b.nowMillis())
        assertTrue(events.any { it is BotEvent.Disconnected })
        assertTrue(b.openPositions().isEmpty())
        assertTrue(b.connect("40100200", "trade-demo", "Deriv-Demo", AccountMode.DEMO) is LoginResult.Success)
        engine.scanAll(b.nowMillis())
        assertTrue(events.any { it is BotEvent.Reconnected })
    }
}

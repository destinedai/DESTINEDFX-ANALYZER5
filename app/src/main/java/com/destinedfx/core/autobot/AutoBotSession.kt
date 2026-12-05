package com.destinedfx.core.autobot

import java.time.ZoneId

data class SessionSnapshot(
    val nowMillis: Long,
    val activeMode: AccountMode?,
    val login: String?,
    val server: String?,
    val dashboard: AutoBotDashboard,
    val log: List<BotLogEntry>,
    val loginJournal: List<String>,
    val loginError: LoginFailure?,
    val detectedMode: AccountMode?,
    val lastLoginMillis: Long?,
)

data class ReviewSnapshot(
    val mode: AccountMode,
    val loggedIn: Boolean,
    val review: TradeReviewToday?,
    val dayStartBalance: Double?,
    val balance: Double?,
    val equity: Double?,
    val matchesBalance: Boolean,
)

/**
 * What the app actually runs in SIMULATED mode: one simulated MT5 account per mode (DEMO and REAL
 * have separate balances and deals, so they can never mix), one [AutoTraderEngine] per account,
 * and the shared [NotificationCenter]. [tick] is called by the app every ~300 ms: it advances the
 * simulated market to wall-clock time and scans one symbol, so all 17 pairs are scanned every 5 s.
 */
class AutoBotSession(
    startMillis: Long,
    private val zone: ZoneId,
    val center: NotificationCenter = NotificationCenter(),
    private val barMillis: Long = 5_000L,
    private val regimePhaseBars: Int = 60,
    private val onNotification: (AppNotification) -> Unit = {},
) {
    private val notifier = BotEventNotifier(center)
    private val cycle = listOf(SimulatedRegime.UPTREND, SimulatedRegime.SIDEWAYS, SimulatedRegime.DOWNTREND, SimulatedRegime.SIDEWAYS)
    private var phase = 0
    private var barsAdvanced = 0

    private val bridges: Map<AccountMode, SimulatedMT5Bridge> = mapOf(
        AccountMode.DEMO to SimulatedMT5Bridge(startingBalance = 10_000.0, regimes = regimesFor(0), barMillis = barMillis, startMillis = startMillis),
        AccountMode.REAL to SimulatedMT5Bridge(startingBalance = 2_500.0, regimes = regimesFor(0), barMillis = barMillis, startMillis = startMillis),
    )
    private val engines: Map<AccountMode, AutoTraderEngine> = bridges.mapValues { (_, bridge) ->
        AutoTraderEngine(bridge, zone = zone, onEvent = { event -> notifier.onEvent(event)?.let(onNotification) })
    }
    private val dayStartBalance = HashMap<AccountMode, Double>()

    private var activeMode: AccountMode? = null
    private var lastMode: AccountMode = AccountMode.DEMO
    private var login: String? = null
    private var server: String? = null
    private var journal: List<String> = emptyList()
    private var loginError: LoginFailure? = null
    private var detectedMode: AccountMode? = null
    private var lastLoginMillis: Long? = null

    @Synchronized
    fun login(login: String, password: String, server: String, mode: AccountMode, now: Long, clock: () -> Long = System::currentTimeMillis): TimedLogin {
        activeMode?.let { previous ->
            engines.getValue(previous).stop(now, "Switched account")
            bridges.getValue(previous).disconnect()
        }
        activeMode = null
        val bridge = bridges.getValue(mode)
        val timed = LoginTimingJournal.measure(bridge, login.trim(), password, server.trim(), mode, clock)
        journal = timed.journal
        lastLoginMillis = timed.loginMillis
        when (val result = timed.result) {
            is LoginResult.Success -> {
                activeMode = mode
                lastMode = mode
                this.login = result.account.login
                this.server = result.account.server
                loginError = null
                detectedMode = null
                dayStartBalance.getOrPut(mode) { result.account.balance }
            }
            is LoginResult.Failure -> {
                loginError = result.reason
                detectedMode = result.detectedMode
            }
        }
        notifier.onLogin(now, timed.result)?.let(onNotification)
        return timed
    }

    @Synchronized
    fun logout(now: Long) {
        val mode = activeMode ?: return
        engines.getValue(mode).stop(now, "Logged out")
        bridges.getValue(mode).disconnect()
        activeMode = null
        login = null
        server = null
    }

    @Synchronized
    fun start(now: Long): Boolean {
        val mode = activeMode ?: return false
        return engines.getValue(mode).start(now)
    }

    @Synchronized
    fun stop(now: Long, reason: String = "Stopped by user") {
        activeMode?.let { engines.getValue(it).stop(now, reason) }
    }

    @Synchronized
    fun isRunning(): Boolean = activeMode?.let { engines.getValue(it).isRunning() } == true

    @Synchronized
    fun tick(now: Long) {
        val clockBridge = bridges.getValue(AccountMode.DEMO)
        var steps = 0
        while (clockBridge.nowMillis() + barMillis <= now && steps++ < MAX_CATCHUP_BARS) {
            bridges.values.forEach { it.advance() }
            barsAdvanced++
            if (barsAdvanced % regimePhaseBars == 0) rotateRegimes()
        }
        // After a long sleep, jump the clock rather than replaying hours of bars.
        if (clockBridge.nowMillis() + barMillis <= now) bridges.values.forEach { it.advance() }
        activeMode?.let { engines.getValue(it).scanNextSymbol(now) }
    }

    @Synchronized
    fun snapshot(now: Long): SessionSnapshot {
        val mode = activeMode ?: lastMode
        val engine = engines.getValue(mode)
        return SessionSnapshot(
            nowMillis = now,
            activeMode = activeMode,
            login = login,
            server = server,
            dashboard = if (activeMode != null) engine.dashboard() else AutoBotDashboard(bridgeMode = BridgeMode.SIMULATED),
            log = engine.log(LogFilter.ALL),
            loginJournal = journal,
            loginError = loginError,
            detectedMode = detectedMode,
            lastLoginMillis = lastLoginMillis,
        )
    }

    @Synchronized
    fun review(mode: AccountMode, now: Long): ReviewSnapshot {
        if (activeMode != mode) return ReviewSnapshot(mode, false, null, null, null, null, false)
        val bridge = bridges.getValue(mode)
        val account = bridge.account()
        val review = TradeReviewLedger.today(bridge.closedDeals(), bridge.openPositions(), mode, now, zone)
        val start = dayStartBalance[mode]
        val matches = start != null && account != null && TradeReviewLedger.matchesBalance(review, start, account.balance)
        return ReviewSnapshot(mode, true, review, start, account?.balance, account?.equity, matches)
    }

    @Synchronized
    fun postSystem(now: Long, tone: NotificationTone, title: String, body: String, target: NotificationTarget) {
        center.post(now, NotificationCategory.SYSTEM, tone, title, body, target)?.let(onNotification)
    }

    private fun regimesFor(p: Int): Map<String, SimulatedRegime> =
        AutoBotUniverse.symbols.withIndex().associate { (i, s) -> s to cycle[(i + p) % cycle.size] }

    private fun rotateRegimes() {
        val before = regimesFor(phase)
        phase++
        val after = regimesFor(phase)
        after.forEach { (symbol, regime) ->
            if (before[symbol] != regime) bridges.values.forEach { it.setRegime(symbol, regime) }
        }
    }

    private companion object {
        const val MAX_CATCHUP_BARS = 720
    }
}

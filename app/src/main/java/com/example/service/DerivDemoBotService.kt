package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MyApplication
import com.example.BuildConfig
import com.example.R
import com.example.data.deriv.DerivBotRuntimeGateway
import com.example.data.deriv.DerivMultiplierExecutor
import com.example.data.deriv.DerivMultiplierIntent
import com.example.data.deriv.DerivMultiplierProduct
import com.example.data.deriv.DerivMultiplierRules
import com.example.data.deriv.DerivReconciliationStatus
import com.example.data.deriv.DerivDailyRiskMonitor
import com.example.domain.risk.TradingSafetyLimits
import com.example.domain.model.SignalDirection
import com.example.domain.model.TradeSignal
import com.destinedfx.core.analysis.SignalState
import com.destinedfx.core.strategy.StrategyRegistry
import com.destinedfx.core.marketdata.Timeframe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/** Debug-only runtime seam; production builds use the normal Deriv gateway. */
internal object DerivDemoBotLifecycleHarness {
    @Volatile var gateway: DerivBotRuntimeGateway? = null
    @Volatile var signalProvider: (suspend (String, String, String) -> TradeSignal)? = null
    @Volatile var scanDelayMs: Long? = null
    @Volatile var pauseDelayMs: Long? = null
    @Volatile var activeWaitDelayMs: Long? = null
    @Volatile var eventRecorder: ((Map<String, String>) -> Unit)? = null
    val runStarts = AtomicInteger(0)

    fun reset() {
        gateway = null
        signalProvider = null
        scanDelayMs = null
        pauseDelayMs = null
        activeWaitDelayMs = null
        eventRecorder = null
        runStarts.set(0)
    }
}


internal suspend fun cancelDerivEntriesAndCloseBotContracts(
    entryLoop: Job?,
    executor: DerivMultiplierExecutor?
): Boolean {
    entryLoop?.cancelAndJoin()
    return executor?.closeBotOwnedContracts() == true
}


class DerivDemoBotService : Service() {
    companion object {
        const val ACTION_START = "com.example.service.DERIV_DEMO_START"
        const val ACTION_PAUSE = "com.example.service.DERIV_DEMO_PAUSE"
        const val ACTION_RESUME = "com.example.service.DERIV_DEMO_RESUME"
        const val ACTION_STOP = "com.example.service.DERIV_DEMO_STOP"
        const val EXTRA_SYMBOL = "symbol"
        const val EXTRA_STRATEGY = "strategy"
        const val EXTRA_TIMEFRAME = "timeframe"
        const val EXTRA_RISK_PERCENT = "risk_percent"
        private const val CHANNEL_ID = "deriv_demo_bot"
        private const val NOTIFICATION_ID = 1701
        private const val STATUS_STATE = "service_status_state"
        private const val STATUS_REASON = "service_status_reason"
        private const val MAX_RECONNECT_ATTEMPTS = 5

        private fun secureStore(context: Context): com.example.security.SecretsManager? {
            val applicationStore = (context.applicationContext as? MyApplication)
                ?.let { app -> runCatching { app.secretsManager }.getOrNull() }
            val store = applicationStore
                ?: runCatching { com.example.security.SecretsManager(context.applicationContext) }.getOrNull()
            return store?.takeIf { it.isSecureStorageAvailable }
        }
        private fun derivUtcDayKey(nowMs: Long = System.currentTimeMillis()): String {
            val formatter = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            formatter.timeZone = java.util.TimeZone.getTimeZone("UTC")
            return formatter.format(java.util.Date(nowMs))
        }
        private val _state = MutableStateFlow("STOPPED")
        val state: StateFlow<String> = _state.asStateFlow()
        private val _statusReason = MutableStateFlow("NOT RUNNING — not started")
        val statusReason: StateFlow<String> = _statusReason.asStateFlow()

        fun hasNotificationPermission(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED

        fun recordStartBlocked(context: Context, reason: String) {
            val exact = reason.trim().take(240).let {
                if (it.startsWith("NOT RUNNING")) it else "NOT RUNNING — $it"
            }
            publishStatus(context, "STOPPED", exact, disableRecovery = true)
        }

        fun restorePersistedStatus(context: Context) {
            if (_state.value in setOf("STARTING", "CONNECTING", "RECONCILING", "RUNNING")) return
            val secure = secureStore(context)
            val savedState = secure?.getDerivBotServiceState() ?: "STOPPED"
            val savedReason = secure?.getDerivBotServiceReason() ?: "NOT RUNNING — secure storage unavailable"
            if (savedState in setOf("STARTING", "CONNECTING", "RECONCILING", "RUNNING")) {
                publishStatus(context, "STOPPED", "NOT RUNNING — previous service state was not re-verified after process restart. Tap Start to connect again.")
            } else {
                _state.value = savedState
                _statusReason.value = savedReason.ifBlank { "NOT RUNNING — no active service status" }
            }
        }

        private fun publishStatus(context: Context, state: String, reason: String, disableRecovery: Boolean = false) {
            _state.value = state
            _statusReason.value = reason
            secureStore(context)?.saveDerivBotServiceStatus(state, reason, disableRecovery)
        }

        fun start(context: android.content.Context, symbol: String, strategy: String, timeframe: String, riskPercent: Double = 0.25) {
            require(riskPercent.isFinite() && riskPercent > 0.0 && riskPercent <= TradingSafetyLimits.MAX_TRADE_RISK_PERCENT) {
                "Risk must be greater than 0 and no more than ${TradingSafetyLimits.MAX_TRADE_RISK_PERCENT} percent."
            }
            if (!hasNotificationPermission(context)) {
                val reason = "NOT RUNNING — enable DestinedFX notifications, then tap Start again."
                recordStartBlocked(context, reason)
                throw SecurityException(reason)
            }
            val intent = Intent(context, DerivDemoBotService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SYMBOL, symbol)
                putExtra(EXTRA_STRATEGY, strategy)
                putExtra(EXTRA_TIMEFRAME, timeframe)
                putExtra(EXTRA_RISK_PERCENT, riskPercent)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: RuntimeException) {
                val reason = "Android restricted foreground-service startup. Open DestinedFX, allow notifications, and start again."
                recordStartBlocked(context, reason)
                throw IllegalStateException(reason, error)
            }
        }

        fun stop(context: android.content.Context) {
            context.startService(Intent(context, DerivDemoBotService::class.java).setAction(ACTION_STOP))
        }

        fun pause(context: android.content.Context) {
            context.startService(Intent(context, DerivDemoBotService::class.java).setAction(ACTION_PAUSE))
        }

        fun resume(context: android.content.Context) {
            context.startService(Intent(context, DerivDemoBotService::class.java).setAction(ACTION_RESUME))
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var loopJob: Job? = null
    private var healthJob: Job? = null
    private var stopJob: Job? = null
    private var activeExecutor: DerivMultiplierExecutor? = null
    @Volatile private var stopRequested = false
    @Volatile private var pauseRequested = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        publishStatus(this, "STARTING", "NOT RUNNING — service is starting and has not verified broker readiness")
        startForeground(NOTIFICATION_ID, notification("Starting — verifying selected Deriv account"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Stop entries first, then wait for the loop and reconcile every persisted
                // Bot-owned contract through the authenticated broker before reporting STOPPED.
                stopRequested = true
                if (stopJob?.isActive != true) {
                    stopJob = serviceScope.launch {
                        val closed = runCatching {
                            cancelDerivEntriesAndCloseBotContracts(loopJob, activeExecutor)
                        }.getOrDefault(false)
                        loopJob = null
                        activeExecutor = null
                        stopSafely(if (closed) {
                            "Stopped — Deriv broker confirms all managed contracts are closed"
                        } else {
                            "NOT RUNNING — STOP requested; Deriv did not confirm every managed contract closed. Check the broker account immediately."
                        })
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseRequested = true
                update("PAUSED — monitoring continues; no new DEMO entries will be submitted")
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                pauseRequested = false
                update("RUNNING — DEMO entry scanning resumed after explicit owner action")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (stopJob?.isActive == true) {
                    stopSafely("NOT RUNNING — a previous Deriv STOP close-out is still being verified")
                    return START_NOT_STICKY
                }
                if (loopJob?.isActive == true) return START_NOT_STICKY
                stopRequested = false
                pauseRequested = false
                activeExecutor = null
                loopJob?.cancel()
                val symbol = intent.getStringExtra(EXTRA_SYMBOL)?.trim().orEmpty()
                val strategy = intent.getStringExtra(EXTRA_STRATEGY)?.trim().orEmpty()
                val timeframe = intent.getStringExtra(EXTRA_TIMEFRAME)?.trim().orEmpty()
                val startApp = application as? MyApplication
                val riskPercent = intent.getDoubleExtra(EXTRA_RISK_PERCENT, startApp?.secretsManager?.getBotRiskPercent() ?: 0.25)
                if (symbol.isBlank() || strategy.isBlank() || timeframe.isBlank() ||
                    !DerivMultiplierRules.isSupportedUnderlying(symbol) ||
                    strategy !in StrategyRegistry.managedStrategyIds ||
                    Timeframe.parse(timeframe) == null || !riskPercent.isFinite() || riskPercent <= 0.0 ||
                    riskPercent > TradingSafetyLimits.MAX_TRADE_RISK_PERCENT) {
                    (application as? MyApplication)?.secretsManager?.setDerivBotRecoveryEnabled(false)
                    stopSafely("NOT RUNNING — incomplete or unsupported start intent; trading remains stopped")
                    return START_NOT_STICKY
                }
                if (!hasNotificationPermission(this)) {
                    stopSafely("NOT RUNNING — notification permission is denied; allow notifications and tap Start again")
                    return START_NOT_STICKY
                }
                val currentMode = startApp?.secretsManager?.getDerivAccountMode().orEmpty()
                val accepted = startApp?.secretsManager?.hasCurrentDerivDemoAcceptance() == true
                val policyReady = runCatching { startApp?.modeArmingPolicy }.getOrNull() != null
                val currentGeneration = runCatching { startApp?.secretsManager?.getDerivCredentialGeneration("demo") }.getOrNull().orEmpty()
                val hasCredentials = currentGeneration.isNotBlank() &&
                    startApp?.secretsManager?.getDerivAppId()?.isNotBlank() == true
                if (!policyReady || !hasCredentials || !DerivBotRecoveryPolicy.canStartExplicitDemo(currentMode, accepted, hasNotificationPermission(this))) {
                    stopSafely("NOT RUNNING — select DEMO and complete current account verification and explicit acceptance first")
                    return START_NOT_STICKY
                }
                val secure = startApp?.secretsManager
                if (secure == null || !secure.isSecureStorageAvailable ||
                    !secure.saveDerivBotRecoveryConfiguration(symbol, strategy, timeframe) ||
                    !secure.setDerivBotRecoveryEnabled(true)) {
                    stopSafely("NOT RUNNING — encrypted recovery settings could not be saved; trading remains stopped")
                    return START_NOT_STICKY
                }
                update("STARTING — verifying selected account; no order requests will be sent")
                loopJob = serviceScope.launch { runBot(symbol, strategy, timeframe, riskPercent) }
            }
            null -> {
                // Recovery is deliberately DEMO-only. A process restart must never turn a
                // persisted REAL configuration into a new live session.
                val app = application as? MyApplication
                val mode = app?.secretsManager?.getDerivAccountMode()?.lowercase()
                val secure = app?.secretsManager
                val symbol = secure?.getDerivBotRecoverySymbol().orEmpty()
                val strategy = secure?.getDerivBotRecoveryStrategy().orEmpty()
                val timeframe = secure?.getDerivBotRecoveryTimeframe().orEmpty()
                val riskPercent = secure?.getBotRiskPercent() ?: 0.25
                val hasCredentials = app?.secretsManager?.getDerivApiToken("demo")?.isNotBlank() == true &&
                    app?.secretsManager?.getDerivAppId()?.isNotBlank() == true &&
                    app?.secretsManager?.getDerivCredentialGeneration("demo")?.isNotBlank() == true &&
                    app?.let { runCatching { it.modeArmingPolicy }.isSuccess } == true
                val accepted = app?.secretsManager?.hasCurrentDerivDemoAcceptance() == true
                if (DerivBotRecoveryPolicy.canRecoverAfterProcessDeath(
                        mode.orEmpty(), secure?.isDerivBotRecoveryEnabled() == true, hasCredentials, accepted,
                        symbol, strategy, timeframe, hasNotificationPermission(this)
                    )) {
                    stopRequested = false
                    loopJob?.cancel()
                    loopJob = serviceScope.launch { runBot(symbol, strategy, timeframe, riskPercent) }
                } else {
                    stopSafely(if (mode == "real") "NOT RUNNING — persisted REAL configuration is never restarted automatically" else "NOT RUNNING — saved DEMO configuration, current acceptance, credentials, or notifications are unavailable")
                    return START_NOT_STICKY
                }
            }
            else -> {
                stopSafely("NOT RUNNING — unsupported or missing service action; explicit DEMO start is required")
                return START_NOT_STICKY
            }
        }
        return if (intent?.action == ACTION_START || intent == null) START_STICKY else START_NOT_STICKY
    }

    private fun lifecycleHarnessIfEnabled(): DerivDemoBotLifecycleHarness? {
        val debuggable = BuildConfig.DEBUG &&
            (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return DerivDemoBotLifecycleHarness.takeIf { debuggable && it.gateway != null }
    }

    private suspend fun runBot(symbol: String, strategyId: String, timeframe: String, riskPercent: Double) {
        val app = application as MyApplication
        val lifecycleHarness = lifecycleHarnessIfEnabled()
        val gateway: DerivBotRuntimeGateway = lifecycleHarness?.gateway ?: app.derivBrokerGateway
        lifecycleHarness?.runStarts?.incrementAndGet()
        if (!DerivMultiplierRules.isSupportedUnderlying(symbol)) {
            stopSafely("Safety blocked — $symbol is not a supported Deriv Multiplier underlying")
            return
        }
        // Every explicit service start must refresh authenticated read-only account,
        // balance, portfolio and quote evidence. READY describes the socket state only;
        // it does not prove that the existing balance/portfolio snapshot is still fresh.
        // Keep the owner-started service alive through transient broker outages and retry
        // the exact DEMO authentication path before permitting any entries.
        while (currentCoroutineContext().isActive && !stopRequested) {
            if (!app.secretsManager.getDerivAccountMode().equals("demo", true)) {
                stopSafely("NOT RUNNING — Deriv mode changed from DEMO; this service will not open a REAL session")
                return
            }
            if (connectWithBoundedRetry(gateway)) break
            update("RETRYING — Deriv connection retries continue; no new purchases are permitted")
            delay(15_000L)
        }
        if (!currentCoroutineContext().isActive || stopRequested) return
        val acceptedAccount = gateway.accountInfo.value
        if (acceptedAccount == null || !DerivBotRecoveryPolicy.isDemoAccount(acceptedAccount.mode, acceptedAccount.accountType) ||
            acceptedAccount.credentialGeneration.isBlank() ||
            acceptedAccount.credentialGeneration != app.secretsManager.getDerivCredentialGeneration("demo") ||
            !app.secretsManager.hasCurrentDerivDemoAcceptance(acceptedAccount.loginId, acceptedAccount.currency, credentialGeneration = acceptedAccount.credentialGeneration)) {
            stopSafely("PAUSED — current authenticated DEMO account does not match the accepted verification record")
            return
        }
        val modeIdentity = com.example.data.broker.ModeAccountIdentity(
            path = com.example.data.broker.ModePath.DERIV_OPTIONS,
            broker = "DERIV",
            accountId = acceptedAccount.loginId,
            server = "",
            mode = com.example.data.broker.AccountMode.DEMO,
            credentialGeneration = acceptedAccount.credentialGeneration
        )
        // Capture every piece of evidence before the check time. Reading the clock first let a
        // quote or snapshot stamped one millisecond later look "from the future" and wrongly
        // block arming (emulator run 47634831574). Freshness windows are unchanged.
        val currentMetrics = gateway.accountMetrics.value
        val metricsUpdatedAtMs = gateway.accountMetricsUpdatedAtMs.value
        val currentPortfolio = gateway.portfolioSnapshot.value
        val quote = gateway.getQuote(symbol).getOrNull()
        val checkedAtMs = System.currentTimeMillis()
        val balanceFresh = metricsUpdatedAtMs > 0L &&
            checkedAtMs - metricsUpdatedAtMs in 0..8_000L &&
            currentMetrics?.currency.equals(acceptedAccount.currency, ignoreCase = true) &&
            currentMetrics?.balance?.let { it.isFinite() && it >= 0.0 } == true
        val portfolioFresh = currentPortfolio?.let {
            it.successful && it.accountId == acceptedAccount.loginId &&
                it.accountMode == "DEMO" && it.currency.equals(acceptedAccount.currency, true) &&
                checkedAtMs - it.retrievedAtMs in 0..8_000L
        } == true
        val quoteFresh = quote?.timestampMs?.let {
            it > 0L && it <= checkedAtMs && checkedAtMs - it <= 15_000L
        } == true
        val readOnlyVerification = com.example.data.broker.ModeReadOnlyVerification(
            identity = modeIdentity,
            checkedAtMs = checkedAtMs,
            authenticatedSession = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY,
            freshAccountData = balanceFresh && portfolioFresh,
            freshQuote = quoteFresh,
            freshHeartbeat = false,
            accountIdentityMatched = gateway.accountInfo.value?.let {
                it.loginId == acceptedAccount.loginId && it.mode.equals("demo", true) &&
                    it.accountType.equals("demo", true) && it.currency.equals(acceptedAccount.currency, true)
            } == true
        )
        val pathAcceptance = app.secretsManager.getPathDemoAcceptance(modeIdentity)
        val connectorValidation = app.universalConnectorDispatcher.validateVerification(
            com.example.data.broker.ConnectorKind.DERIV_OPTIONS,
            com.example.data.broker.ConnectorVerification(
                kind = com.example.data.broker.ConnectorKind.DERIV_OPTIONS,
                evidence = com.example.data.broker.ConnectorEvidence(
                    authenticatedSession = readOnlyVerification.authenticatedSession,
                    freshAccountData = readOnlyVerification.freshAccountData,
                    accountIdentityMatched = readOnlyVerification.accountIdentityMatched,
                    freshQuote = readOnlyVerification.freshQuote
                ),
                detail = "Deriv Options account, balance, portfolio and quote evidence",
                identity = modeIdentity,
                readOnlyVerification = readOnlyVerification,
                demoAcceptance = pathAcceptance,
                currentDemoCredentialGeneration = app.secretsManager.getDerivCredentialGeneration("demo")
            )
        )
        if (connectorValidation.isFailure) {
            stopSafely("NOT RUNNING - DEMO arming blocked: " + (connectorValidation.exceptionOrNull()?.message ?: "MODE_POLICY_BLOCKED"))
            return
        }
        healthJob?.cancel()
        healthJob = serviceScope.launch {
            while (currentCoroutineContext().isActive && !stopRequested) {
                if (_state.value == "RUNNING") {
                    val account = gateway.accountInfo.value
                    val metrics = gateway.accountMetrics.value
                    val portfolio = gateway.portfolioSnapshot.value
                    val now = System.currentTimeMillis()
                    val accountMatches = account != null && DerivBotRecoveryPolicy.isDemoAccount(account.mode, account.accountType) &&
                        account.loginId == acceptedAccount.loginId && account.currency == acceptedAccount.currency &&
                        account.credentialGeneration == acceptedAccount.credentialGeneration &&
                        account.credentialGeneration == app.secretsManager.getDerivCredentialGeneration("demo") &&
                        app.secretsManager.getDerivAccountMode().equals("demo", true) &&
                        app.secretsManager.hasCurrentDerivDemoAcceptance(account.loginId, account.currency, credentialGeneration = account.credentialGeneration)
                    val balanceFresh = metrics != null && metrics.balance.isFinite() && metrics.balance > 0.0 &&
                        account != null && metrics.currency.equals(account.currency, true) &&
                        now - gateway.accountMetricsUpdatedAtMs.value in 0..8_000L
                    val portfolioFresh = portfolio?.successful == true && account != null &&
                        portfolio.accountId == acceptedAccount.loginId && portfolio.accountId == account.loginId &&
                        portfolio.accountMode == "DEMO" && portfolio.currency.equals(account.currency, true) &&
                        now - portfolio.retrievedAtMs in 0..8_000L
                    if (gateway.connectionState.value != com.example.data.deriv.DerivConnectionState.READY ||
                        !accountMatches || !balanceFresh || !portfolioFresh
                    ) update("RETRYING — authenticated accepted DEMO session or fresh matched risk data is unavailable; purchases paused")
                }
                delay(1_000L)
            }
        }
        suspend fun verifyDerivDailyRiskAtEntryBoundary(accountId: String, mode: String): Boolean {
            val utcDay = derivUtcDayKey()
            if (app.secretsManager.isDerivDailyRiskLocked(accountId, mode, utcDay)) return false
            val currentAccount = gateway.accountInfo.value ?: return false
            if (currentAccount.loginId != accountId || currentAccount.mode.uppercase() != mode.uppercase()) return false
            if (gateway.connectionState.value != com.example.data.deriv.DerivConnectionState.READY) return false
            gateway.fetchPortfolio()
            val metrics = gateway.accountMetrics.value ?: return false
            val balanceAge = System.currentTimeMillis() - gateway.accountMetricsUpdatedAtMs.value
            val portfolio = gateway.portfolioSnapshot.value ?: return false
            val portfolioAge = System.currentTimeMillis() - portfolio.retrievedAtMs
            if (!metrics.balance.isFinite() || metrics.balance < 0.0 ||
                !metrics.currency.equals(currentAccount.currency, ignoreCase = true) ||
                balanceAge !in 0..8_000L ||
                !portfolio.successful || portfolio.accountId != accountId ||
                portfolio.accountMode != mode.uppercase() ||
                !portfolio.currency.equals(currentAccount.currency, ignoreCase = true) ||
                portfolioAge !in 0..8_000L || !portfolio.exposure.isFinite() ||
                portfolio.contracts.any { !it.profit.isFinite() }
            ) return false
            val currentEquity = metrics.balance + portfolio.contracts.filterNot { it.isSold }.sumOf { it.profit }
            val baseline = app.secretsManager.getDerivDailyRiskStartingEquity(accountId, mode, utcDay) ?: return false
            val snapshot = DerivDailyRiskMonitor.evaluate(
                baseline, currentEquity, TradingSafetyLimits.MAX_DAILY_LOSS_PERCENT,
                app.secretsManager.isDerivDailyRiskLocked(accountId, mode, utcDay)
            )
            return when (snapshot.status) {
                com.example.data.deriv.DerivDailyRiskSnapshot.Status.NORMAL -> true
                com.example.data.deriv.DerivDailyRiskSnapshot.Status.WARNING_80 -> {
                    if (app.secretsManager.markDerivDailyRiskWarningSent(accountId, mode, utcDay, 80)) {
                        update("Running — 80% daily-loss warning; ${"%.1f".format(snapshot.limitUsedPercent)}% of daily limit consumed")
                    }
                    true
                }
                com.example.data.deriv.DerivDailyRiskSnapshot.Status.WARNING_90 -> {
                    app.secretsManager.markDerivDailyRiskWarningSent(accountId, mode, utcDay, 80)
                    if (app.secretsManager.markDerivDailyRiskWarningSent(accountId, mode, utcDay, 90)) {
                        update("Running — 90% daily-loss critical warning; ${"%.1f".format(snapshot.limitUsedPercent)}% of daily limit consumed")
                    }
                    true
                }
                com.example.data.deriv.DerivDailyRiskSnapshot.Status.LOCKED -> {
                    app.secretsManager.lockDerivDailyRisk(accountId, mode, utcDay)
                    false
                }
                com.example.data.deriv.DerivDailyRiskSnapshot.Status.DATA_UNAVAILABLE -> false
            }
        }

        fun emitLifecycleEvent(event: String, values: Map<String, String> = emptyMap()) {
            val payload = mutableMapOf(
                "event" to event,
                "timestamp_ms" to System.currentTimeMillis().toString(),
                "account_mode" to "DEMO",
                "live_enabled" to "false",
                "fake_gateway_only" to (lifecycleHarness != null).toString()
            )
            payload.putAll(values)
            Log.i("DestinedFXBotLifecycle", "TRADE_EVENT|" + payload.entries.joinToString("|") {
                "${it.key}=${it.value.replace("|", "/")}"
            })
            runCatching { lifecycleHarness?.eventRecorder?.invoke(payload) }
        }

        val executor = DerivMultiplierExecutor(
            gateway,
            app.db.derivExecutionDao(),
            sensitiveActionAuthorized = { com.example.security.AppSecurityGuard.authorizeSensitiveAction() },
            dailyRiskEntryAllowed = { accountId, mode ->
                !stopRequested && !pauseRequested && mode.equals("demo", ignoreCase = true) && accountId == acceptedAccount.loginId &&
                    app.secretsManager.hasCurrentDerivDemoAcceptance(
                        acceptedAccount.loginId, acceptedAccount.currency, credentialGeneration = acceptedAccount.credentialGeneration
                    ) &&
                    verifyDerivDailyRiskAtEntryBoundary(accountId, mode)
            }
        )
        activeExecutor = executor
        if (!reconcileWithRecovery(executor, gateway)) return
        update("Running — scanning $symbol; no order is assumed confirmed")
        while (currentCoroutineContext().isActive && !stopRequested) {
            try {
                if (!app.secretsManager.getDerivAccountMode().equals("demo", true)) {
                    stopSafely("NOT RUNNING — Deriv mode changed from DEMO; this service will not connect again or trade REAL")
                    return
                }
                // Reconcile the portfolio and all prior intents before every new scan.
                // Retryable transport failures reconnect; ambiguous execution outcomes
                // stop the bot for explicit manual review.
                if (!reconcileWithRecovery(executor, gateway)) return
                val account = gateway.accountInfo.value
                if (account == null) {
                    stopSafely("Safety blocked — verified Deriv account snapshot is unavailable")
                    return
                }
                if (account.loginId != acceptedAccount.loginId || account.currency != acceptedAccount.currency ||
                    account.credentialGeneration != acceptedAccount.credentialGeneration ||
                    !app.secretsManager.hasCurrentDerivDemoAcceptance(
                        acceptedAccount.loginId, acceptedAccount.currency, credentialGeneration = acceptedAccount.credentialGeneration
                    )
                ) {
                    stopSafely("Safety blocked — authenticated account or accepted credential generation changed; no new purchase is permitted")
                    return
                }
                if (!DerivBotRecoveryPolicy.isDemoAccount(account.mode, account.accountType) || !DerivMultiplierRules.isVerifiedAccount(account)) {
                    stopSafely("Safety blocked — broker account identity/type is not verified; execution is disabled")
                    return
                }
                val metrics = gateway.accountMetrics.value
                val balanceAge = System.currentTimeMillis() - gateway.accountMetricsUpdatedAtMs.value
                if (metrics == null || !metrics.balance.isFinite() || metrics.balance < 0.0 ||
                    !metrics.currency.equals(account.currency, ignoreCase = true) || balanceAge !in 0..8_000L) {
                    update("RETRYING — fresh verified ${account.mode.uppercase()} balance is unavailable; purchases paused")
                    if (!connectWithBoundedRetry(gateway)) {
                        stopSafely("ERROR — could not refresh the authenticated ${account.mode.uppercase()} balance; trading remains stopped")
                        return
                    }
                    continue
                }
                val balance = metrics.balance
                val utcDay = derivUtcDayKey()
                val portfolio = gateway.portfolioSnapshot.value
                val portfolioAge = portfolio?.let { System.currentTimeMillis() - it.retrievedAtMs } ?: Long.MAX_VALUE
                if (portfolio == null || !portfolio.successful || portfolio.accountId != account.loginId ||
                    portfolio.accountMode != account.mode.uppercase() ||
                    !portfolio.currency.equals(account.currency, ignoreCase = true) ||
                    portfolioAge !in 0..8_000L || portfolio.contracts.any { !it.profit.isFinite() }
                ) {
                    update("RETRYING — daily risk cannot be verified from a fresh account-matched Deriv portfolio; purchases paused")
                    if (!connectWithBoundedRetry(gateway)) {
                        stopSafely("ERROR — Deriv daily risk data could not be refreshed; trading remains stopped")
                        return
                    }
                    continue
                }
                val floatingProfit = portfolio.contracts.filterNot { it.isSold }.sumOf { it.profit }
                val currentEquity = balance + floatingProfit
                if (!currentEquity.isFinite()) {
                    stopSafely("Safety blocked — Deriv daily equity is not finite; no new entry is permitted")
                    return
                }
                val existingDailyBaseline = app.secretsManager.getDerivDailyRiskStartingEquity(account.loginId, account.mode, utcDay)
                if (existingDailyBaseline == null &&
                    !DerivDailyRiskMonitor.canInitializeDailyBaseline(System.currentTimeMillis())
                ) {
                    stopSafely("Safety blocked — Deriv daily-risk baseline was not captured near UTC midnight; new entries remain blocked until the next UTC day or a supported broker-history baseline is available")
                    return
                }
                if (!app.secretsManager.initializeDerivDailyRiskDay(account.loginId, account.mode, utcDay, currentEquity)) {
                    stopSafely("Safety blocked — secure Deriv daily-risk baseline could not be persisted")
                    return
                }
                val startEquity = app.secretsManager.getDerivDailyRiskStartingEquity(account.loginId, account.mode, utcDay)
                val dailyLocked = app.secretsManager.isDerivDailyRiskLocked(account.loginId, account.mode, utcDay)
                val dailyRisk = DerivDailyRiskMonitor.evaluate(
                    startEquity,
                    currentEquity,
                    TradingSafetyLimits.MAX_DAILY_LOSS_PERCENT,
                    dailyLocked
                )
                if (dailyRisk.status == com.example.data.deriv.DerivDailyRiskSnapshot.Status.DATA_UNAVAILABLE) {
                    stopSafely("Safety blocked — Deriv daily-loss calculation is unavailable; no new entry is permitted")
                    return
                }
                if (dailyRisk.status == com.example.data.deriv.DerivDailyRiskSnapshot.Status.LOCKED) {
                    if (!app.secretsManager.lockDerivDailyRisk(account.loginId, account.mode, utcDay)) {
                        stopSafely("Safety blocked — Deriv daily-loss lock could not be persisted; trading remains stopped")
                        return
                    }
                    update("Safety blocked — DERIV DAILY LOSS LIMIT REACHED; new entries locked, attempting broker-confirmed close of DestinedFX contracts")
                    val confirmedClosed = executor.closeBotOwnedContracts()
                    update(if (confirmedClosed) {
                        "Safety blocked — DAILY LOSS LOCKED; broker confirms all DestinedFX-managed contracts are settled. Lock remains until the next UTC day."
                    } else {
                        "Safety blocked — DAILY LOSS LOCKED; one or more DestinedFX contract closures remain unconfirmed. Monitoring and retrying; check broker account immediately."
                    })
                    delay(10_000)
                    continue
                }
                val warningMessages = mutableListOf<String>()
                if (dailyRisk.limitUsedPercent >= TradingSafetyLimits.DAILY_WARNING_80_PERCENT &&
                    app.secretsManager.markDerivDailyRiskWarningSent(account.loginId, account.mode, utcDay, 80)
                ) warningMessages += "80% daily-loss warning"
                if (dailyRisk.limitUsedPercent >= TradingSafetyLimits.DAILY_WARNING_90_PERCENT &&
                    app.secretsManager.markDerivDailyRiskWarningSent(account.loginId, account.mode, utcDay, 90)
                ) warningMessages += "90% daily-loss critical warning"
                if (warningMessages.isNotEmpty()) {
                    update("Running — ${warningMessages.joinToString(" + ")}; ${"%.1f".format(dailyRisk.limitUsedPercent)}% of daily limit consumed")
                }
                val selectedTimeframe = Timeframe.parse(timeframe)
                if (selectedTimeframe == null) {
                    update("Running — Analyzer WAIT: unsupported timeframe; no order was sent")
                    delay(30_000)
                    continue
                }

                // One brain: production invokes the same Analyzer use case as the Analyzer UI.
                // The test seam supplies only an explicitly fake TradeSignal for lifecycle tests.
                val analysisSignal = if (lifecycleHarness != null) {
                    lifecycleHarness.signalProvider?.invoke(symbol, selectedTimeframe.label, strategyId)
                } else {
                    app.signalGenerationUseCase.generateSignal(symbol, selectedTimeframe.label, strategyId)
                }
                val nowMs = System.currentTimeMillis()
                val signal = analysisSignal?.takeIf {
                    it.id.isNotBlank() &&
                        it.symbol.equals(symbol, ignoreCase = true) &&
                        it.timeframe.equals(selectedTimeframe.label, ignoreCase = true) &&
                        it.timestamp > 0L && nowMs - it.timestamp in 0..30_000L &&
                        it.executable &&
                        it.direction in setOf(SignalDirection.LONG, SignalDirection.SHORT) &&
                        it.signalState in setOf(
                            SignalState.BUY.name, SignalState.STRONG_BUY.name,
                            SignalState.SELL.name, SignalState.STRONG_SELL.name
                        )
                }
                emitLifecycleEvent("SCAN", mapOf(
                    "symbol" to symbol,
                    "timeframe" to selectedTimeframe.label,
                    "signal_source" to (analysisSignal?.dataSource ?: "UNAVAILABLE"),
                    "signal_state" to (analysisSignal?.signalState ?: "DATA_UNAVAILABLE"),
                    "signal_executable" to (analysisSignal?.executable ?: false).toString(),
                    "analysis_timestamp_ms" to (analysisSignal?.timestamp?.toString() ?: "0")
                ))
                if (signal == null) {
                    val waitReason = analysisSignal?.blockReasons?.firstOrNull()
                        ?: analysisSignal?.reasons?.firstOrNull()
                        ?: analysisSignal?.rationale
                        ?: "Analyzer did not return a fresh executable BUY or SELL TradeSignal"
                    emitLifecycleEvent("WAIT", mapOf(
                        "symbol" to symbol,
                        "signal_state" to (analysisSignal?.signalState ?: "DATA_UNAVAILABLE"),
                        "reason" to waitReason.take(240)
                    ))
                } else {
                    emitLifecycleEvent("SIGNAL", mapOf(
                        "signal_id" to signal.id,
                        "symbol" to signal.symbol,
                        "timeframe" to signal.timeframe,
                        "direction" to signal.direction.name,
                        "trade_side" to if (signal.direction == SignalDirection.LONG) "BUY" else "SELL",
                        "signal_state" to signal.signalState,
                        "signal_reason" to signal.entryReason.ifBlank { signal.rationale }.take(400),
                        "strategy_version" to signal.strategyVersion,
                        "entry_price" to signal.entryPrice.toString(),
                        "stop_loss" to signal.stopLoss.toString(),
                        "take_profit" to signal.takeProfit.toString(),
                        "signal_timestamp_ms" to signal.timestamp.toString(),
                        "data_source" to signal.dataSource,
                        "data_health" to signal.dataHealth
                    ))
                }
                val planError = signal?.let {
                    DerivMultiplierRules.planConsistencyError(it.direction, it.entryPrice, it.stopLoss, it.takeProfit)
                }
                val management = executor.manageOpenContracts(signal?.takeIf { planError == null }?.direction?.name)
                management.closed.forEach { closed ->
                    emitLifecycleEvent("MANAGE", mapOf(
                        "signal_id" to closed.signalId,
                        "contract_id" to closed.contractId.toString(),
                        "close_reason" to closed.closeReason,
                        "profit" to closed.profit.toString()
                    ))
                    emitLifecycleEvent("CLOSE", mapOf(
                        "signal_id" to closed.signalId,
                        "contract_id" to closed.contractId.toString(),
                        "symbol" to closed.symbol,
                        "direction" to closed.direction,
                        "trade_side" to if (closed.direction == SignalDirection.LONG.name) "BUY" else "SELL",
                        "product" to closed.product,
                        "stake" to closed.stake.toString(),
                        "lot" to "N/A - Deriv contract stake",
                        "entry_price" to closed.entryPrice.toString(),
                        "exit_price" to closed.exitPrice.toString(),
                        "profit" to closed.profit.toString(),
                        "close_reason" to closed.closeReason,
                        "opened_at_ms" to closed.openedAtMs.toString(),
                        "managed_at_ms" to closed.managedAtMs.toString(),
                        "closed_at_ms" to closed.closedAtMs.toString()
                    ))
                }
                if (management.blockedReason != null) {
                    update("RETRYING — contract management is waiting for broker confirmation: ${management.blockedReason.take(150)}")
                    delay(lifecycleHarness?.activeWaitDelayMs ?: 1_000L)
                    continue
                }
                if (management.hasOpenContracts) {
                    update(if (pauseRequested) {
                        "PAUSED — monitoring open DEMO contract; no new entries will be submitted"
                    } else {
                        "Running — managing open DEMO contract; no overlapping entry will be submitted"
                    })
                    delay(lifecycleHarness?.activeWaitDelayMs ?: 1_000L)
                    continue
                }
                if (pauseRequested) {
                    update("PAUSED — monitoring continues; no new DEMO entries will be submitted")
                    delay(lifecycleHarness?.pauseDelayMs ?: 1_000L)
                    continue
                }
                val maximumSafeStake = DerivMultiplierRules.safeStakeForBalance(balance)
                val configuredRiskStake = balance * (riskPercent / 100.0)
                val stake = minOf(configuredRiskStake, maximumSafeStake)
                val minimumStake = com.destinedfx.core.broker.DerivContractLimits.getMinimumStake(
                    symbol, DerivMultiplierProduct.MULTUP.contractType
                )
                if (stake < minimumStake) {
                    val reason = "configured ${riskPercent}% risk permits $stake, below broker minimum $minimumStake"
                    emitLifecycleEvent("RISK_BLOCK", mapOf("symbol" to symbol, "reason" to reason))
                    update("Running — risk blocked this entry: $reason; scanning continues")
                    delay(lifecycleHarness?.scanDelayMs ?: 30_000L)
                    continue
                }
                if (!DerivMultiplierRules.isSupportedUnderlying(symbol)) {
                    val reason = "UNSUPPORTED_PRODUCT_MAPPING: Deriv Options/Multiplier does not accept Forex/CFD volume lots or chart-price SL/TP for $symbol. No order was sent; use the separate Deriv MT5 DEMO execution path."
                    emitLifecycleEvent("EXECUTION_BLOCK", mapOf("symbol" to symbol, "reason" to reason))
                    update(reason)
                    delay(lifecycleHarness?.scanDelayMs ?: 30_000L)
                    continue
                }
                if (planError != null) {
                    update("Running — Analyzer signal rejected: ${planError.take(120)}")
                } else if (signal != null && signal.direction in setOf(SignalDirection.LONG, SignalDirection.SHORT)) {
                    val stableId = signal.id.takeIf { it.isNotBlank() }
                    if (stableId == null) {
                        update("Running — Analyzer signal rejected: stable setup identity is unavailable")
                        delay(10_000)
                        continue
                    }
                    val intent = DerivMultiplierIntent(
                        signalId = stableId,
                        symbol = symbol,
                        strategyId = strategyId,
                        strategyVersion = signal.strategyVersion,
                        direction = signal.direction,
                        product = if (signal.direction == SignalDirection.LONG) DerivMultiplierProduct.MULTUP else DerivMultiplierProduct.MULTDOWN,
                        stake = stake,
                        currency = account.currency,
                        multiplier = 10,
                        stopLossAmount = stake,
                        takeProfitAmount = stake * TradingSafetyLimits.MIN_REWARD_TO_RISK,
                        signalTimestampMs = signal.timestamp
                    )
                    update("Submitting — broker proposal required for ${intent.product.contractType}")
                    val result = executor.submit(intent)
                    if (result.isSuccess) {
                        val buy = result.getOrThrow()
                        update("Contract confirmed — ${buy.contractId}; monitoring broker state")
                        emitLifecycleEvent("OPEN", mapOf(
                            "signal_id" to intent.signalId,
                            "contract_id" to buy.contractId.toString(),
                            "symbol" to intent.symbol,
                            "direction" to intent.direction.name,
                            "trade_side" to if (intent.direction == SignalDirection.LONG) "BUY" else "SELL",
                            "product" to intent.product.contractType,
                            "stake" to intent.stake.toString(),
                            "lot" to "N/A - Deriv contract stake",
                            "entry_price" to buy.buyPrice.toString(),
                            "signal_timestamp_ms" to intent.signalTimestampMs.toString()
                        ))
                    } else {
                        val reason = result.exceptionOrNull()?.message?.take(180) ?: "Execution blocked"
                        // An ambiguous purchase or unresolved ledger record requires manual review.
                        // A transient broker/portfolio/balance failure must reconnect and reconcile
                        // before another scan; it must never be presented as a normal skipped entry.
                        when {
                            reason.startsWith("EXECUTION_UNKNOWN") || reason.startsWith("RECONCILIATION_REQUIRED") ->
                                stopSafely("Safety blocked — $reason. Manual reconciliation is required.")
                            reason.contains("REAL_EXECUTION_DISABLED") ->
                                stopSafely("Safety blocked — REAL authorization expired or changed. Re-verify readiness and explicitly arm this account again.")
                            pauseRequested -> {
                                update("PAUSED — no new DEMO entries were accepted while Pause was requested")
                                delay(lifecycleHarness?.pauseDelayMs ?: 5_000L)
                            }
                            reason.startsWith("PORTFOLIO_RETRYABLE") || reason.startsWith("PORTFOLIO_REQUIRED") || reason.startsWith("BALANCE_REQUIRED") -> {
                                update("RETRYING — $reason; purchases paused")
                                if (!connectWithBoundedRetry(gateway)) {
                                    stopSafely("ERROR — connection attempts exhausted after portfolio validation failure; trading remains stopped")
                                    return
                                }
                            }
                            reason.contains("DAILY_RISK_RECHECK_FAILED") -> {
                                val utcDay = derivUtcDayKey()
                                val dailyLocked = app.secretsManager.isDerivDailyRiskLocked(account.loginId, account.mode, utcDay)
                                if (dailyLocked) {
                                    update("Safety blocked — Deriv daily-loss limit locked at the purchase boundary; attempting to close DestinedFX-managed contracts")
                                    val closed = executor.closeBotOwnedContracts()
                                    update(if (closed) {
                                        "Safety blocked — daily lock remains active; broker confirms DestinedFX-managed contracts settled"
                                    } else {
                                        "Safety blocked — daily lock remains active; broker has not confirmed all DestinedFX-managed contracts settled"
                                    })
                                    delay(10_000)
                                } else {
                                    stopSafely("Safety blocked — Deriv risk could not be reverified immediately before purchase; trading remains stopped")
                                    return
                                }
                            }
                            else -> update("Running — entry skipped: $reason")
                        }
                    }
                } else {
                    update("Running — Analyzer WAIT: no confirmed setup from fresh closed Deriv candles and quote")
                }
                delay(lifecycleHarness?.scanDelayMs ?: 30_000L)
            } catch (_: CancellationException) {
                throw CancellationException()
            } catch (error: Exception) {
                update("RETRYING — purchases paused: ${error.message?.take(140)}")
                if (!connectWithBoundedRetry(gateway)) {
                    stopSafely("ERROR — bounded connection retry policy exhausted; reconciliation required")
                    return
                }
            }
        }
    }

    private suspend fun reconcileWithRecovery(
        executor: DerivMultiplierExecutor,
        gateway: DerivBotRuntimeGateway
    ): Boolean {
        // Retryable transport/portfolio failures are not terminal service failures. Keep the
        // foreground monitor alive, preserve the account/mode daily lock, and retry until the
        // broker is reachable. A manual reconciliation requirement remains a hard stop.
        while (currentCoroutineContext().isActive && !stopRequested) {
            if ((application as? MyApplication)?.secretsManager?.getDerivAccountMode()?.equals("demo", true) != true) {
                stopSafely("NOT RUNNING — Deriv mode changed from DEMO; reconciliation and REAL login are blocked")
                return false
            }
            val result = executor.reconcileBeforeNewEntriesResult()
            when (result.status) {
                DerivReconciliationStatus.READY -> {
                    if (executor.syncKnownContracts()) return true
                    update("RETRYING — fresh portfolio refresh failed; purchases remain paused")
                }
                DerivReconciliationStatus.MANUAL_RECONCILIATION_REQUIRED -> {
                    stopSafely("Safety blocked — ${result.reason}. Manual broker reconciliation is required; no new purchase will be sent.")
                    return false
                }
                DerivReconciliationStatus.RETRYABLE_FAILURE -> {
                    update("RETRYING — ${result.reason.take(140)}; purchases remain paused")
                }
            }
            if (gateway.connectionState.value != com.example.data.deriv.DerivConnectionState.READY) {
                if (!connectWithBoundedRetry(gateway)) {
                    update("RETRYING — bounded attempt batch exhausted; the foreground service will retry")
                    delay(15_000L)
                }
            } else {
                delay(5_000L)
            }
        }
        return false
    }

    private suspend fun connectWithBoundedRetry(gateway: DerivBotRuntimeGateway): Boolean {
        val job = currentCoroutineContext()[Job]
        val connected = retryFreshDerivAuthorization(
            maxAttempts = MAX_RECONNECT_ATTEMPTS,
            shouldContinue = {
                !stopRequested && job?.isActive != false &&
                    (application as? MyApplication)?.secretsManager?.getDerivAccountMode()?.equals("demo", true) == true
            },
            onAttempt = { attempt ->
                update(if (attempt == 0) "CONNECTING — verifying selected Deriv account" else "RETRYING — attempt ${attempt + 1}/$MAX_RECONNECT_ATTEMPTS")
            },
            pause = { delay(it) },
            reconnect = {
                // Each call repeats account listing and OTP retrieval; never reuse an earlier one-time OTP.
                gateway.connectAndAuthorize(expectedMode = "demo")
            }
        )
        if (connected) update("RECONCILING — fresh authenticated broker session established")
        return connected
    }

    private fun stopSafely(message: String = "Stopped — no new entry requests") {
        Log.e("DestinedFXBotService", "STOP_REASON|$message")
        stopRequested = true
        (application as? MyApplication)?.secretsManager?.setDerivBotRecoveryEnabled(false)
        loopJob?.cancel()
        loopJob = null
        healthJob?.cancel()
        healthJob = null
        update(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun update(text: String) {
        val nextState = when {
            text.startsWith("Running") || text.startsWith("Submitting") || text.startsWith("Contract") -> "RUNNING"
            text.startsWith("STARTING") -> "STARTING"
            text.startsWith("CONNECTING") || text.startsWith("Connecting") || text.startsWith("RECONNECTING") -> "CONNECTING"
            text.startsWith("RECONCILING") -> "RECONCILING"
            text.startsWith("ERROR") -> "ERROR"
            text.startsWith("NOT RUNNING") -> "STOPPED"
            text.startsWith("Stopped") -> "STOPPED"
            text.startsWith("Safety blocked") -> "PAUSED"
            else -> "PAUSED"
        }
        val reason = when {
            nextState == "RUNNING" -> text
            text.startsWith("NOT RUNNING") -> text
            else -> "NOT RUNNING — $text"
        }
        publishStatus(this, nextState, reason)
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(text)) }
    }

    private fun notification(text: String): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_destinedfx)
        .setContentTitle("DestinedFX · Deriv DEMO · ${_state.value}")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Deriv account", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        stopRequested = true
        loopJob?.cancel()
        healthJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

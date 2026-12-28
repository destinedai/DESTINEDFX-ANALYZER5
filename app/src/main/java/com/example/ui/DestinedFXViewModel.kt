package com.example.ui

import android.app.Application
import android.speech.tts.TextToSpeech
import android.util.Log
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.NotificationService
import com.example.data.TelegramSteadyMessages
import com.example.data.trade.TradeEntity
import com.example.data.trade.TradeRepository
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.user.User
import com.example.data.user.UserDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import com.example.domain.engine.impl.*
import com.example.domain.engine.MarketStructureAnalyzer
import com.example.domain.model.MarketTicker
import com.example.domain.model.Candle
import com.example.domain.engine.QuantitativeEngine
import com.destinedfx.core.risk.SizingResult
import com.destinedfx.core.instrument.SpecRegistry
import com.destinedfx.core.bot.BotStatusSummary
import com.destinedfx.core.bot.BotLifecycleState
import com.destinedfx.core.autobot.NotificationCategory
import com.destinedfx.core.autobot.NotificationTarget
import com.destinedfx.core.autobot.NotificationTone
import com.example.ui.DestinedFXScreen
import com.example.ui.export.RealAnalysisExporter
import com.example.security.AppSecurityGuard

data class BotStartConfiguration(
    val symbol: String,
    val timeframe: String,
    val strategyId: String,
    val riskPercent: Double,
    val lot: Double,
)

/** Exact phrase that must be typed by hand before any LIVE trading is authorized. */
internal const val LIVE_TYPED_CONFIRMATION_PHRASE = "CONFIRM REAL TRADE"

/**
 * No-bypass check for LIVE authorization: the typed text and the server
 * challenge phrase must both be the exact phrase — no trimming, no case
 * folding, no empty-string match.
 */
internal fun isExactLiveTypedConfirmation(typed: String, challengePhrase: String): Boolean =
    typed == LIVE_TYPED_CONFIRMATION_PHRASE && challengePhrase == LIVE_TYPED_CONFIRMATION_PHRASE

/** Brands that can hold a paired MT5 session slot, in picker order. */
internal val MT5_SESSION_BRANDS = listOf("DERIV", "EXNESS", "HFM", "FBS", "XS")

/**
 * Paired session profiles for [mode], selected brand first. Trade Review
 * must recognise the session the user actually logged into even when the
 * persisted selected brand/mode drifted (failed login attempt, picker
 * browsing, restart): a paired token under another brand of the same mode
 * is still that mode's signed-in account, never "login to see".
 */
internal fun mt5PairedProfileCandidates(
    selectedBrand: String,
    mode: String,
    pairedProfiles: Set<String>,
): List<Pair<String, String>> {
    val normalizedMode = if (mode.uppercase() == "DEMO") "DEMO" else "LIVE"
    val brands = (listOf(selectedBrand.trim().uppercase()) + MT5_SESSION_BRANDS).distinct()
    return brands
        .map { brand -> brand to "${brand}_$normalizedMode" }
        .filter { (_, profile) -> profile in pairedProfiles }
}

/**
 * Mode Trade Review opens on: the Bot-selected mode when it has a paired
 * session, otherwise the other mode when only it is signed in (login in
 * DEMO must not open Review on an empty REAL prompt, and vice versa).
 * With no session at all the selected mode stands, so the login prompt
 * matches the Bot tab.
 */
internal fun tradeReviewInitialMode(selectedMode: String, pairedModes: Set<String>): String {
    val selected = if (selectedMode.uppercase() == "DEMO") "DEMO" else "LIVE"
    if (selected in pairedModes || pairedModes.isEmpty()) return selected
    return if (selected == "DEMO") "LIVE" else "DEMO"
}

/**
 * Whether reading [fetchedMode]'s verified snapshot may move the selected
 * Bot profile to that account. Trade Review loads BOTH modes every refresh:
 * when DEMO and LIVE are both paired, adopting on each load flip-flopped
 * the selected profile (and the Bot tab) between accounts. Adopt only to
 * repair brand drift inside the selected mode, or when the selected mode
 * has no paired session at all and the fetched mode is the signed-in one.
 */
internal fun mt5SnapshotShouldAdoptProfile(
    selectedBrand: String,
    selectedMode: String,
    fetchedBrand: String,
    fetchedMode: String,
    pairedModes: Set<String>,
): Boolean {
    val selected = if (selectedMode.uppercase() == "DEMO") "DEMO" else "LIVE"
    val fetched = if (fetchedMode.uppercase() == "DEMO") "DEMO" else "LIVE"
    if (fetched == selected) {
        return fetchedBrand.trim().uppercase() != selectedBrand.trim().uppercase()
    }
    return selected !in pairedModes && fetched in pairedModes
}

/**
 * Paired profiles to try for automatic session restore, selected account
 * first, then every other paired slot in stable brand/mode order. Restore
 * must not stop at the first paired slot: a stale token on the selected
 * slot must not strand a still-valid session on another slot.
 */
internal fun mt5SessionRestoreCandidates(
    selectedBrand: String,
    selectedMode: String,
    pairedProfiles: Set<String>,
): List<Pair<String, String>> {
    val all = MT5_SESSION_BRANDS.flatMap { brand ->
        listOf("DEMO", "LIVE").map { mode -> brand to mode }
    }.filter { (brand, mode) -> "${brand}_$mode" in pairedProfiles }
    val selected = selectedBrand.trim().uppercase() to
        (if (selectedMode.uppercase() == "DEMO") "DEMO" else "LIVE")
    return (listOf(selected) + all).distinct().filter { it in all }
}

/**
 * Builds the START configuration from the user's Bot selections exactly as
 * chosen (symbol/strategy/timeframe/risk/lot). Nothing is substituted:
 * invalid selections fail closed instead of falling back to defaults.
 */
internal fun botStartConfiguration(
    symbol: String,
    timeframe: String,
    strategyId: String,
    riskPercent: Double,
    lot: Double,
): BotStartConfiguration {
    val cleanSymbol = symbol.trim()
    val cleanTimeframe = timeframe.trim().uppercase()
    val cleanStrategyId = strategyId.trim()
    require(cleanSymbol.isNotBlank() && !cleanSymbol.any { it.isWhitespace() }) {
        "Trade symbol is not configured."
    }
    require(com.destinedfx.core.marketdata.Timeframe.parse(cleanTimeframe) != null) {
        "Trade timeframe is not supported."
    }
    require(com.destinedfx.core.strategy.StrategyRegistry.managedStrategyIds.contains(cleanStrategyId) &&
        com.destinedfx.core.strategy.StrategyRegistry.allStrategies.any {
            it.id == cleanStrategyId && it.botExecutionEligible
        }) {
        "Strategy is not enabled for managed execution."
    }
    require(com.destinedfx.core.risk.RiskEngine.isValidRiskPercent(riskPercent)) {
        "Risk must be greater than 0 and no more than 1 percent."
    }
    require(lot.isFinite() && lot >= 0.01 && lot <= 100.0) {
        "Lot must be between 0.01 and 100.00."
    }
    return BotStartConfiguration(cleanSymbol, cleanTimeframe, cleanStrategyId, riskPercent, lot)
}

data class BacktestTrade(
    val dateString: String,
    val type: String, // "BUY" or "SELL"
    val entry: Double,
    val sl: Double,
    val tp: Double,
    val profit: Double,
    val pips: Double,
    val result: String // "TP HIT" or "SL HIT"
)

data class BacktestReport(
    val strategyName: String,
    val winRate: Double,
    val maxDrawdown: Double,
    val totalTrades: Int,
    val profitFactor: Double,
    val netProfitPercent: Double,
    val trades: List<BacktestTrade>
)

data class StrategyAnalysisOpinion(
    val analysisName: String,
    val signal: String, // "BULLISH", "BEARISH", "NEUTRAL"
    val entry: Double,
    val sl: Double,
    val tp: Double,
    val confidence: Int,
    val coreRationale: String
)

data class ResolvedPrice(
    val price: Double,
    val source: String,
    val timestamp: Long
)

open class DestinedFXViewModel(
    application: Application,
    val isPreview: Boolean = false
) : AndroidViewModel(application) {

    val app: com.example.MyApplication get() = (getApplication() as? com.example.MyApplication)
        ?: error("MyApplication required for production operations")
    val initStatus: StateFlow<com.example.MyApplication.InitState> =
        if (isPreview) MutableStateFlow(com.example.MyApplication.InitState.Ready) else app.initStatus

    /** True only when EncryptedSharedPreferences initialized successfully on this device. */
    val secureStorageAvailable: StateFlow<Boolean> =
        if (isPreview) MutableStateFlow(false) else app.storageAvailable
    val bridgePairingStartupStatus: StateFlow<String> =
        if (isPreview) MutableStateFlow("Pairing checks are disabled in preview mode.")
        else app.bridgePairingStartupStatus
    /** Telegram account-picker deep link awaiting the Bot login screen. */
    val pendingAccountSelection:
        StateFlow<com.example.data.broker.PendingAccountSelection?> =
        if (isPreview) MutableStateFlow(null) else app.pendingAccountSelection

    fun clearPendingAccountSelection() {
        if (!isPreview) app.clearPendingAccountSelection()
    }
    private val db by lazy { app.db }
    private val repository by lazy { TradeRepository(db.tradeDao()) }
    private val analysisRepository by lazy { com.example.data.AnalysisRepository(db.analysisDao()) }
    private val client by lazy { OkHttpClient() }
    private val notificationService = NotificationService(OkHttpClient())

    private val _botActive = MutableStateFlow(false)
    private val botStartInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun resolveRealPrice(symbol: String, timeframe: String): ResolvedPrice? {
        // 1. Try tickers.value[symbol]?.price
        val ticker = tickers.value[symbol]
        if (ticker != null && ticker.price > 0.0) {
            return ResolvedPrice(ticker.price, "Live market data", ticker.lastUpdateMillis)
        }

        // 2. Else try marketDataRepository.getLatestTick(symbol).price if > 0
        val tick = app.marketDataRepository?.getLatestTick(symbol) ?: return null
        if (tick.price > 0.0) {
            return ResolvedPrice(tick.price, "Market Tick", tick.timestamp)
        }

        // 3. Else use the close of the latest candle from getCandles(symbol, timeframe, 1)
        val candles = app.marketDataRepository?.getCandles(symbol, timeframe, 1) ?: emptyList()
        val latestCandle = candles.lastOrNull()
        if (latestCandle != null && latestCandle.close > 0.0) {
            return ResolvedPrice(latestCandle.close, "Market data", latestCandle.timestamp)
        }

        // 4. If still nothing: return null
        return null
    }

    private fun formatPriceTimeAgo(timestampMs: Long): String {
        val diffSeconds = kotlin.math.max(0L, (System.currentTimeMillis() - timestampMs) / 1000L)
        return if (diffSeconds < 60) {
            "$diffSeconds seconds ago"
        } else {
            "${diffSeconds / 60} minutes ago"
        }
    }

    val tradeHistory: StateFlow<List<TradeEntity>> = if (isPreview) MutableStateFlow(emptyList()) else repository.allTrades
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val analysisHistory: StateFlow<List<com.example.data.AnalysisEntity>> = if (isPreview) MutableStateFlow(emptyList()) else analysisRepository.allHistory
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val structureAnalyzer: MarketStructureAnalyzer = CoreMarketStructureAnalyzer(
        fractalDetector = StandardFractalDetector(),
        bosDetector = StandardStructureShiftDetectors(),
        chochDetector = StandardStructureShiftDetectors(),
        mssDetector = StandardStructureShiftDetectors(),
        fvgDetector = StandardFVGDetector(),
        obDetector = StandardOrderBlockDetector(),
        liquiditySweepDetector = StandardLiquidityDetector()
    )

    // Capital & Account metrics
    val accountCapital = MutableStateFlow(0.0)
    
    fun sizeFor(
        symbol: String,
        balance: Double,
        riskPercent: Double,
        entry: Double,
        sl: Double
    ): SizingResult {
        val spec = SpecRegistry.get(symbol)
        return QuantitativeEngine.sizing(balance, entry, sl, riskPercent, spec)
    }
    val startDayCapital = 0.0
    val dailyDrawdownLimit = 3.0 // 3% Soft Limit, 5% Hard Limit

    // Active Market Tickers
    val tickers = MutableStateFlow<Map<String, MarketTicker>>(emptyMap())
    /**
     * Public live feed only. This is the single price source for Quotes and Analyzer.
     * A broker Bid/Ask never enters this map, so a login can never replace a public price.
     */
    val publicTickers = MutableStateFlow<Map<String, MarketTicker>>(emptyMap())
    val quoteDiagnostics: StateFlow<Map<String, String>>
        get() = if (isPreview) MutableStateFlow(emptyMap()) else app.marketDataRepository.quoteDiagnostics

    /** User-facing freshness text deliberately omits upstream vendor, venue and socket details. */
    fun quoteDiagnosticForUi(symbol: String): String? {
        if (isPreview) return null
        val detail = app.marketDataRepository.quoteDiagnostics.value[symbol]
            ?.trim()?.uppercase(java.util.Locale.ROOT).orEmpty()
        if (detail.isBlank()) return null
        return when {
            "TICK RECEIVED" in detail || "QUOTE RECEIVED" in detail -> "Live quote received"
            "SUBSCRIB" in detail || "CONNECTING" in detail -> "Connecting to live market data"
            "STALE" in detail -> "Last quote is stale"
            "ERROR" in detail || "FAILED" in detail || "REJECTED" in detail ->
                "Live quote connection failed"
            "DISCONNECTED" in detail -> "Live data connection disconnected"
            else -> "No verified live quote currently available"
        }
    }
    val _feedItems = MutableStateFlow<List<MarketTicker>>(emptyList())
    val feedItems: StateFlow<List<MarketTicker>> = _feedItems

    private val _specReady = MutableStateFlow<Set<String>>(emptySet())
    val specReady: StateFlow<Set<String>> = _specReady

    fun loadSpecForSymbol(symbol: String) {
        if (SpecRegistry.get(symbol) != null) {
            _specReady.value = _specReady.value + symbol
            return
        }
        viewModelScope.launch {
            try {
                val res = app.mt5GatewayRepository.loadSymbolSpec(symbol)
                res.fold(
                    onSuccess = {
                        Log.d("DestinedFXViewModel", "loadSymbolSpec succeeded for $symbol")
                        _specReady.value = _specReady.value + symbol
                    },
                    onFailure = { e ->
                        Log.e("DestinedFXViewModel", "loadSymbolSpec failed for $symbol: ${e.javaClass.simpleName}")
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "loadSpecForSymbol failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun prefetchWatchlistSpecs() {
        viewModelScope.launch {
            try {
                val watchlist = com.example.data.market.SymbolRegistry.getBackgroundSymbols()
                for (sym in watchlist) {
                    val res = app.mt5GatewayRepository.loadSymbolSpec(sym)
                    res.fold(
                        onSuccess = {
                            Log.d("DestinedFXViewModel", "loadSymbolSpec succeeded for $sym")
                            _specReady.value = _specReady.value + sym
                        },
                        onFailure = { e ->
                            Log.e("DestinedFXViewModel", "loadSymbolSpec failed for $sym: ${e.javaClass.simpleName}")
                        }
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "prefetchWatchlistSpecs failed: ${e.javaClass.simpleName}")
            }
        }
    }

    // Selected ticker and timeframe for the chart
    val selectedTicker = MutableStateFlow("EUR/USD")
    // Quotes watchlist is user-owned. It is saved on this phone and read back on open.
    // A fresh install gets the six MT5 default pairs as names only. Prices arrive from the
    // public live feed; nothing is invented while it is offline.
    val quotesWatchlist = MutableStateFlow<List<String>>(
        if (isPreview) emptyList()
        else app.secretsManager.getQuotesWatchlist().ifEmpty { mt5DefaultQuotes }
    )
    fun addQuoteSymbol(symbol: String) {
        val clean = symbol.trim().uppercase().replace(" ", "")
        if (clean.isBlank() || clean in quotesWatchlist.value) return
        quotesWatchlist.value = quotesWatchlist.value + clean
        if (!isPreview) app.secretsManager.saveQuotesWatchlist(quotesWatchlist.value)
    }
    fun removeQuoteSymbol(symbol: String) {
        quotesWatchlist.value = quotesWatchlist.value.filter { it != symbol }
        if (!isPreview) app.secretsManager.saveQuotesWatchlist(quotesWatchlist.value)
    }
    fun selectQuoteSymbol(symbol: String) {
        selectTicker(symbol)
        selectScreen(DestinedFXScreen.Charts)
    }
    val selectedTimeframe = MutableStateFlow("M15")
    val selectedMtfTimeframes = MutableStateFlow(setOf("M5", "M15", "M30", "H1", "H4", "D1", "W1"))
    // Bot configuration is persisted independently and never mirrors Analyzer selections.
    val botSelectedTicker = MutableStateFlow(if (isPreview) "EUR/USD" else app.secretsManager.getBotSymbol())
    val botSelectedTimeframe = MutableStateFlow(if (isPreview) "M15" else app.secretsManager.getBotTimeframe())
    val botSelectedStrategyId = MutableStateFlow(if (isPreview) "smc-confluence-1.0.0" else app.secretsManager.getBotStrategy())
    val botRiskPercent = MutableStateFlow(if (isPreview) 0.25 else app.secretsManager.getBotRiskPercent())
    val botLot = MutableStateFlow(if (isPreview) 0.01 else app.secretsManager.getBotLot())
    val scanProgressStage = MutableStateFlow("")
    val riskPercent = MutableStateFlow(0.25)
    val selectedScreen = MutableStateFlow<DestinedFXScreen>(DestinedFXScreen.Analyzer)
    val selectedMt5Mode = MutableStateFlow(if (isPreview) "DEMO" else app.secretsManager.getSelectedMT5Mode())
    val selectedMt5BrokerBrand = MutableStateFlow(if (isPreview) "DERIV" else app.secretsManager.getSelectedMT5BrokerBrand())
    // Analyzer follows the most recently identity-verified MT5 login without changing the Bot's
    // separately selected execution profile or authorizing LIVE trading.
    val selectedAnalyzerMt5Mode = MutableStateFlow(selectedMt5Mode.value)
    val selectedAnalyzerMt5BrokerBrand = MutableStateFlow(selectedMt5BrokerBrand.value)

    fun selectMt5AccountProfile(brand: String, mode: String): Boolean {
        val b = brand.trim().uppercase()
        val m = mode.trim().uppercase()
        if (b !in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") || m !in setOf("DEMO", "LIVE")) return false
        val currentProfile = "${selectedMt5BrokerBrand.value}_${selectedMt5Mode.value}"
        val requestedProfile = "${b}_${m}"
        if (!isPreview && requestedProfile != currentProfile &&
            app.secretsManager.getMT5BridgeAccountAppToken(currentProfile).isNotBlank()
        ) return false
        if (!isPreview && (!app.secretsManager.saveSelectedMT5BrokerBrand(b) || !app.secretsManager.saveSelectedMT5Mode(m))) return false
        selectedMt5BrokerBrand.value = b
        selectedMt5Mode.value = m
        return true
    }

    fun selectMt5Mode(mode: String): Boolean {
        val normalized = mode.trim().uppercase()
        if (normalized !in setOf("DEMO", "LIVE")) return false
        val currentProfile = "${selectedMt5BrokerBrand.value}_${selectedMt5Mode.value}"
        if (!isPreview && normalized != selectedMt5Mode.value &&
            app.secretsManager.getMT5BridgeAccountAppToken(currentProfile).isNotBlank()
        ) return false
        if (!isPreview && !app.secretsManager.saveSelectedMT5Mode(normalized)) return false
        selectedMt5Mode.value = normalized
        return true
    }

    fun selectAnalyzerMt5AccountProfile(brand: String, mode: String): Boolean {
        val b = brand.trim().uppercase()
        val m = mode.trim().uppercase()
        if (b !in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") || m !in setOf("DEMO", "LIVE")) return false
        selectedAnalyzerMt5BrokerBrand.value = b
        selectedAnalyzerMt5Mode.value = m
        return true
    }

    /**
     * The Bridge has already verified this login, so the Bot must follow the verified
     * brand/mode. The normal selector intentionally refuses to replace a paired slot;
     * that guard must not leave the dashboard reading a different profile after login.
     */
    fun adoptVerifiedMt5AccountProfile(brand: String, mode: String): Boolean {
        val b = brand.trim().uppercase()
        val m = mode.trim().uppercase()
        if (b !in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") || m !in setOf("DEMO", "LIVE")) return false
        if (!isPreview) {
            // Secure storage failure must not leave the dashboard on a stale profile.
            app.secretsManager.saveSelectedMT5BrokerBrand(b)
            app.secretsManager.saveSelectedMT5Mode(m)
        }
        selectedMt5BrokerBrand.value = b
        selectedMt5Mode.value = m
        selectedAnalyzerMt5BrokerBrand.value = b
        selectedAnalyzerMt5Mode.value = m
        return true
    }

    /** Uptime at the last tab tap; DestinedFXApp closes the measurement on the first frame of the new tab. */
    @Volatile var tabSwitchStartedAt: Long = 0L

    fun selectScreen(screen: DestinedFXScreen) {
        if (selectedScreen.value != screen) tabSwitchStartedAt = android.os.SystemClock.uptimeMillis()
        selectedScreen.value = screen
    }





    fun selectTicker(sym: String) {
        selectedTicker.value = sym
        loadSpecForSymbol(sym)
        viewModelScope.launch {
            app.marketDataRepository.refreshSymbol(sym)
        }
        runSignalScan(sym, selectedTimeframe.value, selectedMtfTimeframes.value)
    }

    fun selectBotTicker(symbol: String) {
        val clean = symbol.trim()
        if (clean.isBlank()) return
        botSelectedTicker.value = clean
        if (!isPreview) app.secretsManager.saveBotSymbol(clean)
    }

    fun selectBotTimeframe(timeframe: String) {
        if (com.destinedfx.core.marketdata.Timeframe.parse(timeframe) == null) return
        botSelectedTimeframe.value = timeframe
        if (!isPreview) app.secretsManager.saveBotTimeframe(timeframe)
    }

    fun selectBotStrategy(strategyId: String) {
        val definition = com.destinedfx.core.strategy.StrategyRegistry.allStrategies
            .firstOrNull { it.id == strategyId && it.botExecutionEligible } ?: return
        botSelectedStrategyId.value = definition.id
        if (!isPreview) app.secretsManager.saveBotStrategy(definition.id)
    }

    fun setBotRiskPercent(value: Double): Boolean {
        if (!com.destinedfx.core.risk.RiskEngine.isValidRiskPercent(value)) return false
        botRiskPercent.value = value
        if (!isPreview && !app.secretsManager.saveBotRiskPercent(value)) return false
        return true
    }

    fun setBotLot(value: Double): Boolean {
        if (!value.isFinite() || value < 0.01 || value > 100.0) return false
        if (!isPreview && !app.secretsManager.saveBotLot(value)) return false
        botLot.value = value
        return true
    }

    fun updatePriceFromChart(symbol: String, price: Double) {
        // TradingView is an unverified display source. Its messages must never
        // replace broker/provider quotes, candles, analysis inputs, or execution state.
        // The chart remains visible; the canonical ticker flow remains feed-owned.
    }

    fun selectTimeframe(tf: String) {
        selectedTimeframe.value = tf
        if (selectedMtfTimeframes.value.none { it != tf }) {
            val alternative = listOf("H4", "D1", "W1", "H1", "M30", "M15", "M5").firstOrNull { it != tf }
            if (alternative != null) selectedMtfTimeframes.value = selectedMtfTimeframes.value + alternative
        }
        runSignalScan(selectedTicker.value, tf, selectedMtfTimeframes.value)
    }

    fun toggleMtfTimeframe(tf: String) {
        val allowed = setOf("M5", "M15", "M30", "H1", "H4", "D1", "W1")
        if (tf !in allowed) return
        val current = selectedMtfTimeframes.value
        if (tf !in current) {
            val updated = current + tf
            selectedMtfTimeframes.value = updated
            runSignalScan(selectedTicker.value, selectedTimeframe.value, updated)
            return
        }
        val without = current - tf
        if (without.isEmpty() || without.none { it != selectedTimeframe.value }) return
        selectedMtfTimeframes.value = without
        runSignalScan(selectedTicker.value, selectedTimeframe.value, without)
    }

    /** Returns false for invalid risk rather than silently altering the requested value. */
    fun setRiskPercent(value: Double): Boolean {
        if (!com.destinedfx.core.risk.RiskEngine.isValidRiskPercent(value)) return false
        riskPercent.value = value
        return true
    }

    // Keep legacy symbol history plus an exact symbol/timeframe series for chart correctness.
    val candlestickHistory = androidx.compose.runtime.mutableStateMapOf<String, List<Candle>>()
    val candlestickHistoryByTimeframe = androidx.compose.runtime.mutableStateMapOf<String, List<Candle>>()
    val marketDataStatus = MutableStateFlow("Waiting for live market data…")

    private val _managedMt5BridgeSnapshot = MutableStateFlow<MT5RemoteBridgeClient.Snapshot?>(null)
    val managedMt5BridgeSnapshot: StateFlow<MT5RemoteBridgeClient.Snapshot?> = _managedMt5BridgeSnapshot.asStateFlow()
    private var managedMt5BridgeMonitorJob: Job? = null
    private var managedMt5BridgeMonitorKey: String? = null
    private var analyzerChartRequestKey: String = ""

    /**
     * App-lifetime monitor for the selected managed MT5 profile. It remains active while the
     * user switches tabs, but is cancelled when a different account profile is selected.
     */
    fun startManagedMt5BridgeMonitor(
        client: MT5RemoteBridgeClient,
        profileKey: String,
        mode: String,
    ) {
        val key = "${profileKey.uppercase()}|${mode.uppercase()}"
        if (managedMt5BridgeMonitorKey == key && managedMt5BridgeMonitorJob?.isActive == true) return
        managedMt5BridgeMonitorJob?.cancel()
        managedMt5BridgeMonitorKey = key
        _managedMt5BridgeSnapshot.value = null
        managedMt5BridgeMonitorJob = viewModelScope.launch {
            while (true) {
                val snapshot = try {
                    refreshManagedMt5Bridge(client)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                TelegramSteadyMessages.observeSnapshot(app.secretsManager, profileKey, mode, snapshot)
                delay(2_000L)
            }
        }
    }

    fun startSelectedMt5AnalyzerBridgeMonitor() {
        if (isPreview) return
        val brand = selectedMt5BrokerBrand.value
        val mode = selectedMt5Mode.value
        val profile = "${brand}_${mode}"
        val secrets = app.secretsManager
        if (!secrets.isSecureStorageAvailable || secrets.getMT5BridgeAccountAppToken(profile).isBlank()) {
            clearManagedMt5BridgeMonitor()
            return
        }
        val client = MT5RemoteBridgeClient(
            secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = mode, brokerBrand = brand, modeArmingPolicy = app.modeArmingPolicy,
            managementIdentityAssertionProvider = { issueBridgeIdentityAssertion() }
        )
        if (!client.managedConfigured() || !client.hasPairing()) {
            clearManagedMt5BridgeMonitor()
            return
        }
        startManagedMt5BridgeMonitor(client, profile, mode)
    }

    /** Modes ("DEMO"/"LIVE") that currently hold a paired MT5 session on this phone. */
    fun pairedMt5Modes(): Set<String> {
        if (isPreview) return emptySet()
        val secrets = app.secretsManager
        if (!secrets.isSecureStorageAvailable) return emptySet()
        return setOf("DEMO", "LIVE").filter { mode ->
            MT5_SESSION_BRANDS.any { brand ->
                secrets.getMT5BridgeAccountAppToken("${brand}_$mode").isNotBlank()
            }
        }.toSet()
    }

    /**
     * Reads the verified MT5 state for one account mode using that mode's own
     * paired profile, so Real and Demo data are never mixed. Returns null
     * ONLY when the mode has no paired login at all. A paired session that
     * cannot be read (terminal unreachable, not configured, mode mismatch)
     * throws, so Trade Review shows a reconnecting error with retry instead
     * of telling a signed-in user to log in. The paired profile is found
     * across brands, so a drifted selected brand/mode after login, logout
     * browsing or restart still recognises the signed-in session.
     */
    suspend fun fetchMt5SnapshotForMode(mode: String): MT5RemoteBridgeClient.Snapshot? {
        if (isPreview) return null
        val normalized = if (mode.uppercase() == "DEMO") "DEMO" else "LIVE"
        val secrets = app.secretsManager
        if (!secrets.isSecureStorageAvailable) {
            throw IllegalStateException("Secure storage is unavailable on this phone. Restart the app and try again.")
        }
        val pairedProfiles = MT5_SESSION_BRANDS
            .map { brand -> "${brand}_$normalized" }
            .filter { profile -> secrets.getMT5BridgeAccountAppToken(profile).isNotBlank() }
            .toSet()
        val candidates = mt5PairedProfileCandidates(
            selectedMt5BrokerBrand.value, normalized, pairedProfiles,
        )
        if (candidates.isEmpty()) return null
        var lastError: Exception? = null
        for ((brand, profile) in candidates) {
            val client = MT5RemoteBridgeClient(
                secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
                accountMode = normalized, brokerBrand = brand, modeArmingPolicy = app.modeArmingPolicy,
                managementIdentityAssertionProvider = { issueBridgeIdentityAssertion() }
            )
            if (!client.managedConfigured() || !client.hasPairing()) {
                lastError = IllegalStateException(
                    "MT5 terminal is reconnecting for this account. Tap refresh to retry."
                )
                continue
            }
            val snapshot = try {
                withContext(Dispatchers.IO) { client.state() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                continue
            }
            if (snapshot.actualAccountMode.uppercase() != normalized) {
                lastError = IllegalStateException(
                    "Terminal account mode does not match the selected $normalized account. " +
                        "Open the Bot tab and check the signed-in account."
                )
                continue
            }
            if (snapshot.actualLogin.isNotBlank() &&
                mt5SnapshotShouldAdoptProfile(
                    selectedBrand = selectedMt5BrokerBrand.value,
                    selectedMode = selectedMt5Mode.value,
                    fetchedBrand = brand,
                    fetchedMode = normalized,
                    pairedModes = pairedMt5Modes(),
                )
            ) {
                // The signed-in session is the truth: align the selected
                // profile to it so Bot, Analyzer and Review agree. Reading
                // the other mode while both are paired must never move it.
                adoptVerifiedMt5AccountProfile(brand, normalized)
            }
            if (normalized == selectedMt5Mode.value.uppercase()) {
                _managedMt5BridgeSnapshot.value = snapshot
            }
            return snapshot
        }
        throw lastError ?: IllegalStateException(
            "Couldn't load Trade Review from the terminal. Tap refresh to retry."
        )
    }

    private fun selectedModeBridgeClientOrNull(): Pair<MT5RemoteBridgeClient, String>? {
        if (isPreview) return null
        val mode = if (selectedMt5Mode.value.uppercase() == "DEMO") "DEMO" else "LIVE"
        val brand = selectedMt5BrokerBrand.value
        val profile = "${brand}_${mode}"
        val secrets = app.secretsManager
        if (!secrets.isSecureStorageAvailable || secrets.getMT5BridgeAccountAppToken(profile).isBlank()) return null
        val client = MT5RemoteBridgeClient(
            secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = mode, brokerBrand = brand, modeArmingPolicy = app.modeArmingPolicy,
            managementIdentityAssertionProvider = { issueBridgeIdentityAssertion() }
        )
        if (!client.managedConfigured() || !client.hasPairing()) return null
        return client to profile
    }

    /** True when the selected MT5 mode has a paired login that can receive Analyzer orders. */
    fun analyzerExecutionAvailable(): Boolean = selectedModeBridgeClientOrNull() != null

    /**
     * Places a one-shot market order from the Analyzer trade panel through the verified MT5
     * Bridge, then polls the terminal snapshot for the new ticket. Throws with a user-readable
     * message on any gate failure; never fabricates a fill.
     */
    suspend fun placeAnalyzerMarketOrder(
        symbol: String,
        side: String,
        volume: Double,
        stopLoss: Double,
        takeProfit: Double
    ): String {
        val (client, profile) = selectedModeBridgeClientOrNull()
            ?: throw IllegalStateException("Login to MT5 to trade")
        val secrets = app.secretsManager
        return withContext(Dispatchers.IO) {
            val before = client.state()
            _managedMt5BridgeSnapshot.value = before
            require(before.connected && before.terminalOnline && before.heartbeatFresh) {
                "MT5 not connected. Order not sent."
            }
            // Manual orders get no LIVE bypass: if either the selected profile
            // or the terminal's actual account is LIVE, the typed-confirmation
            // authorization must already be active. Checked here (not only in
            // the UI) so no caller can route around the confirmation dialog.
            require(
                !((selectedMt5Mode.value.equals("LIVE", true) ||
                    before.actualAccountMode.equals("LIVE", true)) && !before.liveAuthorized)
            ) {
                "Confirm real trading for this live account first (type $LIVE_TYPED_CONFIRMATION_PHRASE), then place the order again. Order not sent."
            }
            val eaSymbol = before.raw.optJSONObject("configuration")?.optJSONArray("symbols")
                ?.takeIf { it.length() > 0 }?.optString(0).orEmpty()
            require(eaSymbol.isBlank() || eaSymbol.uppercase() == "AUTO" ||
                eaSymbol.uppercase().startsWith(symbol.uppercase())) {
                "Set the trade symbol to $symbol before trading it from the Analyzer"
            }
            val cap = before.raw.optJSONObject("risk_controls")?.optDouble("risk_percent", Double.NaN)
                ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.25
            val config = MT5RemoteBridgeClient.marketOrderConfig(
                before, side = side, stopLoss = stopLoss, takeProfit = takeProfit,
                riskPercent = minOf(cap, 1.0), requestedVolume = volume
            )
            require(secrets.getMT5BridgeAccountPendingCommandId(profile).isBlank()) {
                "An earlier order is still unresolved; check positions before sending another"
            }
            val requestId = UUID.randomUUID().toString()
            require(secrets.saveMT5BridgeAccountPendingCommand(requestId, "PLACE_MARKET_ORDER", profile)) {
                "Could not persist the order request; no order was sent"
            }
            val result = client.command(requestId, "PLACE_MARKET_ORDER", config)
            if (result.rejected) {
                secrets.clearMT5BridgeAccountPendingCommand(profile)
                throw IllegalStateException(result.detail.ifBlank { "Order rejected by MT5" })
            }
            require(result.queued) { result.detail.ifBlank { "Order acknowledgement unclear; check MT5 before resending" } }
            val known = before.positions.orEmpty().map { it.optString("ticket") }.toSet()
            repeat(12) {
                delay(250L)
                val current = runCatching { client.state() }.getOrNull() ?: return@repeat
                _managedMt5BridgeSnapshot.value = current
                val opened = current.positions.orEmpty().firstOrNull { it.optString("ticket") !in known }
                if (opened != null) {
                    secrets.clearMT5BridgeAccountPendingCommand(profile)
                    return@withContext "Order placed · #${opened.optString("ticket")}"
                }
            }
            "Order sent · waiting for MT5 ticket"
        }
    }

    /** Closes one exact MT5 position ticket from the Analyzer positions list. */
    suspend fun closeAnalyzerPosition(ticket: String): String {
        val (client, _) = selectedModeBridgeClientOrNull()
            ?: throw IllegalStateException("Login to MT5 to trade")
        return withContext(Dispatchers.IO) {
            val before = client.state()
            val config = MT5RemoteBridgeClient.actionConfig(before, "CLOSE_POSITION_SELECTED", listOf(ticket))
            val result = client.command(UUID.randomUUID().toString(), "CLOSE_POSITION_SELECTED", config)
            if (result.rejected) throw IllegalStateException(result.detail.ifBlank { "Close rejected by MT5" })
            repeat(12) {
                delay(250L)
                val current = runCatching { client.state() }.getOrNull() ?: return@repeat
                _managedMt5BridgeSnapshot.value = current
                if (current.positions?.none { it.optString("ticket") == ticket } == true) {
                    return@withContext "Closed #$ticket"
                }
            }
            "Close sent for #$ticket"
        }
    }

    suspend fun tightenAnalyzerStop(ticket: String, newStopLoss: Double): String {
        val (client, _) = selectedModeBridgeClientOrNull()
            ?: throw IllegalStateException("Login to MT5 to trade")
        require(newStopLoss.isFinite() && newStopLoss > 0.0) { "Enter a valid stop-loss price." }
        return withContext(Dispatchers.IO) {
            val before = client.state()
            val config = MT5RemoteBridgeClient.positionStopTightenConfig(before, ticket, newStopLoss)
            val result = client.command(UUID.randomUUID().toString(), "TIGHTEN_POSITION_SL", config)
            if (result.rejected) throw IllegalStateException(result.detail.ifBlank { "Stop-loss change rejected by MT5" })
            require(result.queued) { result.detail.ifBlank { "Stop-loss acknowledgement unclear; refresh MT5." } }
            repeat(12) {
                delay(250L)
                val current = runCatching { client.state() }.getOrNull() ?: return@repeat
                _managedMt5BridgeSnapshot.value = current
                val updated = current.positions.orEmpty().firstOrNull { it.optString("ticket") == ticket }
                if (updated != null && kotlin.math.abs(updated.optDouble("stop_loss", 0.0) - newStopLoss) < 1e-9) {
                    return@withContext "Stop-loss updated for #$ticket"
                }
            }
            "Stop-loss request sent for #$ticket"
        }
    }

    fun requestAnalyzerChartSelection(symbol: String, timeframe: String) {
        if (isPreview) return
        val cleanSymbol = symbol.trim()
        val cleanTimeframe = timeframe.trim().uppercase()
        if (cleanSymbol.isBlank() || cleanTimeframe !in setOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1")) return
        val brand = selectedMt5BrokerBrand.value
        val mode = selectedMt5Mode.value
        val profile = "${brand}_${mode}"
        val key = "$profile|${cleanSymbol.uppercase()}|$cleanTimeframe"
        if (analyzerChartRequestKey == key) return
        analyzerChartRequestKey = key
        val secrets = app.secretsManager
        if (!secrets.isSecureStorageAvailable || secrets.getMT5BridgeAccountAppToken(profile).isBlank()) {
            analyzerChartRequestKey = ""
            return
        }
        val client = MT5RemoteBridgeClient(
            secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = mode, brokerBrand = brand, modeArmingPolicy = app.modeArmingPolicy,
            managementIdentityAssertionProvider = { issueBridgeIdentityAssertion() }
        )
        if (!client.managedConfigured() || !client.hasPairing()) {
            analyzerChartRequestKey = ""
            return
        }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    client.command(
                        UUID.randomUUID().toString(),
                        "SET_ANALYZER_CHART",
                        JSONObject().put("symbol", cleanSymbol).put("timeframe", cleanTimeframe)
                    )
                }
            }
            if (result.isFailure || result.getOrNull()?.queued != true) analyzerChartRequestKey = ""
        }
    }

    fun clearManagedMt5BridgeMonitor() {
        managedMt5BridgeMonitorJob?.cancel()
        managedMt5BridgeMonitorJob = null
        managedMt5BridgeMonitorKey = null
        _managedMt5BridgeSnapshot.value = null
    }

    /** Refreshes the authenticated broker/mode terminal state; stale metrics are cleared on failure. */
    suspend fun refreshManagedMt5Bridge(client: MT5RemoteBridgeClient): MT5RemoteBridgeClient.Snapshot {
        return try {
            withContext(Dispatchers.IO) { client.state() }.also { snapshot ->
                _managedMt5BridgeSnapshot.value = snapshot
                marketDataStatus.value = if (snapshot.connected) {
                    "Account verified · ${snapshot.actualLogin} @ ${snapshot.actualServer}"
                } else {
                    snapshot.connectionWarning
                }
                // Quotes for the app come only from this account-bound MT5 heartbeat.
                // No login means brokerQuotes is null and every row stays empty.
                val rows = snapshot.brokerQuotes
                if (snapshot.connected && !rows.isNullOrEmpty()) {
                    val now = System.currentTimeMillis()
                    val bySymbol = rows.associateBy { it.symbol.uppercase() }
                    tickers.update { current ->
                        val next = current.toMutableMap()
                        quotesWatchlist.value.forEach { watched ->
                            val q = bySymbol[watched.uppercase().replace("/", "")]
                                ?: bySymbol[watched.uppercase()]
                                ?: return@forEach
                            if (q.bid > 0.0 && q.ask >= q.bid && now - q.timestampMs in -3_000L..15_000L) {
                                val spread = (q.ask - q.bid)
                                next[watched] = MarketTicker(
                                    symbol = watched, price = (q.bid + q.ask) / 2.0,
                                    changePercent = 0.0, high = q.ask, low = q.bid, spread = spread,
                                    bias = "", confidence = 0, lastUpdateMillis = q.timestampMs,
                                    isLive = true, source = "MT5_TERMINAL",
                                    bid = q.bid, ask = q.ask, hasRealSpread = true,
                                    kind = "STREAM", hasVerifiedChange = false, marketState = "open"
                                )
                            }
                        }
                        next
                    }
                    _feedItems.value = tickers.value.values.toList()
                } else if (!snapshot.connected) {
                    // No broker login: drop only broker rows. Public live prices stay visible.
                    tickers.update { current -> current.filterValues { it.source != "MT5_TERMINAL" } }
                    _feedItems.value = tickers.value.values.toList()
                }
                val candleRows = snapshot.brokerCandles
                if (snapshot.connected && !candleRows.isNullOrEmpty()) {
                    val byKey = candleRows.groupBy { it.symbol.uppercase() + "-" + it.timeframe.uppercase() }
                    byKey.forEach { (key, rows) ->
                        val mapped = rows.sortedBy { it.timestampMs }.map {
                            com.example.domain.model.Candle(
                                timestamp = it.timestampMs, open = it.open, high = it.high,
                                low = it.low, close = it.close, volume = it.volume, complete = it.complete
                            )
                        }
                        // Chart symbol keys are canonical app symbols (EUR/USD). Map the
                        // terminal symbol back to the watched canonical name when possible.
                        val canonical = quotesWatchlist.value.firstOrNull {
                            it.uppercase().replace("/", "") == rows.first().symbol.uppercase().replace("/", "")
                        } ?: rows.first().symbol
                        val tf = rows.first().timeframe.uppercase()
                        candlestickHistory[canonical] = mapped
                        candlestickHistoryByTimeframe["$canonical-$tf"] = mapped
                        candlestickHistoryByTimeframe["${rows.first().symbol}-$tf"] = mapped
                    }
                }
            }
        } catch (error: Exception) {
            _managedMt5BridgeSnapshot.value = null
            marketDataStatus.value = "Account disconnected. Check the saved server and try again."
            throw error
        }
    }


    // Real-time market candle fetch errors exposed to UI
    val candleFetchErrors: StateFlow<Map<String, String>> =
        if (isPreview) MutableStateFlow(emptyMap()) else app.marketDataRepository.candleFetchErrors
    val selectedApiSource: MutableStateFlow<String> =
        if (isPreview) MutableStateFlow("Chart preview only") else app.marketDataRepository.selectedApiSource

    fun getCandleError(symbol: String, timeframe: String): String? =
        if (isPreview) null else app.marketDataRepository.getCandleError(symbol, timeframe)

    fun getDataSourceForSymbol(symbol: String): String =
        if (isPreview) "Chart preview" else marketDataSource(symbol, selectedTimeframe.value)

    /** UI reveals data freshness, not an upstream vendor or hidden provider route. */
    fun marketDataSource(symbol: String, timeframe: String): String {
        if (isPreview) return "Chart preview"
        val detail = app.marketDataRepository.getDataSource(symbol, if (timeframe == "60") "H1" else timeframe)
        return if (detail.startsWith("UNAVAILABLE", ignoreCase = true)) "No verified live candles"
        else "Live candles"
    }

    fun candlesForChart(symbol: String, timeframe: String): List<Candle> =
        candlestickHistoryByTimeframe[symbol + "-" + (if (timeframe == "60") "H1" else timeframe)].orEmpty()

    fun candleSnapshotRetrievedAtMs(symbol: String, timeframe: String): Long {
        if (isPreview) return 0L
        val normalized = if (timeframe == "60") "H1" else timeframe
        return app.marketDataRepository.candleRetrievedAtMs[
            com.example.data.market.candleSourceKey(symbol, normalized)
        ] ?: 0L
    }

    /**
     * Chart candles for display. A logged-in broker terminal supplies them first; without a
     * login the public live feed supplies the same symbol/timeframe. A failure returns the last
     * cached candles, or an empty list so the chart shows a waiting state (never a fake bar).
     */
    suspend fun ensureChartCandles(symbol: String, timeframe: String): List<Candle> {
        if (isPreview) return emptyList()
        val tfKey = if (timeframe == "60") "H1" else timeframe
        val variants = listOf(symbol, symbol.replace("/", ""), symbol.replace("/", "/"))
            .distinct()
        variants.forEach { variant ->
            val broker = candlestickHistoryByTimeframe[variant + "-" + tfKey].orEmpty()
            if (broker.isNotEmpty()) return broker
        }
        if (tfKey == "W1" || tfKey == "MN") {
            val daily = ensureChartCandles(symbol, "D1")
            val aggregated = aggregateCandles(daily, tfKey)
            if (aggregated.isNotEmpty()) {
                candlestickHistoryByTimeframe[symbol + "-" + tfKey] = aggregated
                return aggregated
            }
        }
        val fetched = withTimeoutOrNull(8_000L) {
            app.marketDataRepository.getCandles(symbol, tfKey, 200)
        }.orEmpty()
        if (fetched.isNotEmpty()) {
            candlestickHistory[symbol] = fetched
            candlestickHistoryByTimeframe[symbol + "-" + tfKey] = fetched
        }
        return fetched
    }

    /**
     * W1 and MN are derived from real completed D1 bars because the public feed rejects
     * those intervals. No synthetic bar is created; an empty input stays empty.
     */
    private fun aggregateCandles(candles: List<Candle>, timeframe: String): List<Candle> {
        if (candles.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<Candle>>()
        candles.forEach { candle ->
            val date = java.time.Instant.ofEpochMilli(candle.timestamp)
                .atZone(java.time.ZoneOffset.UTC).toLocalDate()
            val key = when (timeframe) {
                "W1" -> date.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toString()
                "MN" -> date.withDayOfMonth(1).toString()
                else -> return candles
            }
            grouped.getOrPut(key) { mutableListOf() }.add(candle)
        }
        return grouped.values.map { rows ->
            Candle(
                timestamp = rows.first().timestamp,
                open = rows.first().open,
                high = rows.maxOf { it.high },
                low = rows.minOf { it.low },
                close = rows.last().close,
                volume = rows.sumOf { it.volume },
                complete = rows.all { it.complete },
            )
        }
    }

    /**
     * Chart bars for the Analyzer. Public live feed only, so no login is needed and a broker
     * account can never change an Analyzer bar. An empty list means "waiting"; no bar is faked.
     */
    suspend fun ensurePublicChartCandles(symbol: String, timeframe: String): List<Candle> {
        if (isPreview) return emptyList()
        val tfKey = if (timeframe == "60") "H1" else timeframe
        val memoryKey = symbol + "-" + tfKey
        if (tfKey == "W1" || tfKey == "MN") {
            val daily = ensurePublicChartCandles(symbol, "D1")
            val aggregated = aggregateCandles(daily, tfKey)
            if (aggregated.isNotEmpty()) {
                candlestickHistoryByTimeframe[memoryKey] = aggregated
                return aggregated
            }
        }
        val fetched = withTimeoutOrNull(8_000L) {
            app.marketDataRepository.getCandles(symbol, tfKey, 200)
        }.orEmpty()
        if (fetched.isNotEmpty()) {
            candlestickHistoryByTimeframe[memoryKey] = fetched
        }
        return fetched
    }

    fun refreshMarketData(symbol: String = selectedTicker.value, timeframe: String = selectedTimeframe.value) {
        if (isPreview) return
        viewModelScope.launch {
            marketDataStatus.value = "REFRESHING • " + symbol + " • " + timeframe
            try {
                // Public market data is independent from account execution state.
                val quote = withTimeoutOrNull(8_000L) { app.marketDataRepository.refreshSymbol(symbol) }
                val candles = withTimeoutOrNull(8_000L) {
                    app.marketDataRepository.getCandles(symbol, timeframe, 150)
                } ?: emptyList()
                if (candles.isNotEmpty()) {
                    candlestickHistory[symbol] = candles
                    candlestickHistoryByTimeframe[symbol + "-" + timeframe] = candles
                    marketDataStatus.value = "LIVE DATA • " + candles.size + " candles"
                } else {
                    val detail = app.marketDataRepository.getCandleError(symbol, timeframe)
                    marketDataStatus.value = "NO LIVE CANDLES • " + symbol + " " + timeframe +
                        (detail?.takeIf { it.isNotBlank() }?.let { " • " + it.take(220) } ?: "")
                }
                runSignalScan(symbol, timeframe)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = app.marketDataRepository.getCandleError(symbol, timeframe)
                marketDataStatus.value = "NO VERIFIED LIVE DATA • " + symbol + " " + timeframe +
                    (detail?.takeIf { it.isNotBlank() }?.let { " • " + it.take(220) } ?: "")
                Log.w("DestinedFXViewModel", "Manual market refresh failed: " + e.javaClass.simpleName)
            }
        }
    }

    fun isDataFresh(symbol: String): Boolean =
        if (isPreview) true else app.marketDataRepository.isFresh(symbol)

    val brokerConnected = MutableStateFlow(if (isPreview) false else app.brokerManager.activeBroker.value.isConnected())
    val brokerQuote = MutableStateFlow<com.destinedfx.core.marketdata.MarketQuote?>(null)

    val lastCrashText = MutableStateFlow<String?>(null)

    fun dismissLastCrash() {
        if (!isPreview) app.secretsManager.clearLastCrashLog()
        lastCrashText.value = null
    }

    fun getLastTimingRecord(symbol: String): com.example.domain.usecase.impl.SignalGenerationUseCaseImpl.TimingRecord? {
        return app.signalGenerationUseCase.getTimingHistory(symbol).lastOrNull()
    }

    fun getTimingDisplayString(symbol: String): String {
        val record = getLastTimingRecord(symbol)
        return if (record != null) {
            "Last analysis: load ${record.loadMs} ms | compute ${record.computeMs} ms | total ${record.totalMs} ms | cache ${if (record.cacheHit) "HIT" else "MISS"}"
        } else {
            "Last analysis: pending"
        }
    }

    val correspondenceRows = MutableStateFlow<List<com.destinedfx.core.marketdata.DataCorrespondenceRow>>(emptyList())
    private var correspondenceJob: Job? = null

    fun startDataCorrespondenceUpdates() {
        correspondenceJob?.cancel()
        correspondenceJob = viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                try {
                    refreshDataCorrespondence()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e("DestinedFXViewModel", "Refresh data correspondence failed; the next refresh will retry.")
                }
                delay(5000L)
            }
        }
    }

    fun stopDataCorrespondenceUpdates() {
        correspondenceJob?.cancel()
        correspondenceJob = null
    }

    suspend fun refreshDataCorrespondence() {
        try {
            val watchlist = com.example.data.market.SymbolRegistry.getBackgroundSymbols()
            val quoteViews = tickers.value.mapValues { (_, t) ->
                com.destinedfx.core.marketdata.QuoteView(
                    symbol = t.symbol,
                    price = t.price,
                    bid = t.bid,
                    ask = t.ask,
                    source = t.source,
                    kind = t.kind,
                    lastUpdateMillis = t.lastUpdateMillis,
                    hasRealSpread = t.hasRealSpread
                )
            }
            val timeframeKey = if (selectedTimeframe.value == "60") "H1" else selectedTimeframe.value
            val candleSources = watchlist.mapNotNull { symbol ->
                app.marketDataRepository.candleSources[
                    com.example.data.market.candleSourceKey(symbol, timeframeKey)
                ]?.let { symbol to it }
            }.toMap()
            val resolvedMap = watchlist.associateWith { sym ->
                try {
                    app.mt5GatewayRepository.resolveSymbol(sym)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
            }

            val brokerQuotes = if (app.mt5GatewayRepository.isConnected()) {
                coroutineScope {
                    watchlist.map { sym ->
                        async {
                            try {
                                withTimeoutOrNull(3000) {
                                    app.mt5GatewayRepository.getBrokerQuote(sym).getOrNull()
                                }?.let { sym to it }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                Log.w("DestinedFXViewModel", "Broker quote fetch failed for $sym: ${e.javaClass.simpleName}")
                                null
                            }
                        }
                    }.awaitAll().filterNotNull().toMap()
                }
            } else emptyMap()

            val timings = watchlist.associateWith { sym ->
                getTimingDisplayString(sym)
            }

            val rows = com.destinedfx.core.marketdata.DataCorrespondence.rows(
                watchlist = watchlist,
                tickers = quoteViews,
                candleSources = candleSources,
                resolver = { sym -> resolvedMap[sym] },
                brokerQuotes = brokerQuotes,
                timings = timings,
                nowMs = System.currentTimeMillis()
            )
            correspondenceRows.value = rows
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("DestinedFXViewModel", "refreshDataCorrespondence failed: ${e.javaClass.simpleName}")
        }
    }

    fun getBrokerSymbolOverrides(): Map<String, String> {
        return app.secretsManager.getBrokerSymbolOverrides()
    }

    fun saveBrokerSymbolOverride(appSymbol: String, brokerSymbol: String) {
        app.secretsManager.saveBrokerSymbolOverride(appSymbol, brokerSymbol)
    }

    fun removeBrokerSymbolOverride(appSymbol: String) {
        app.secretsManager.removeBrokerSymbolOverride(appSymbol)
    }

    suspend fun resolveBrokerSymbol(symbol: String): String? {
        return app.mt5GatewayRepository.resolveSymbol(symbol)
    }

    // Analysis states - derived from deterministic multi-timeframe evaluation
    val smcBiasConfidence = MutableStateFlow(0)
    val structureAlignment = MutableStateFlow("ANALYZING MARKET STRUCTURE")
    val deterministicStrategyScores = MutableStateFlow<Map<String, Pair<String, Int>>>(emptyMap())

    // Algorithmic execution variables
    val aiAnalysisResult = MutableStateFlow<String?>(null)
    val isAnalyzing = MutableStateFlow(false)

    // New premium strategy & local image upload values for real-time hedge fund detection
    val selectedImageBase64 = MutableStateFlow<String?>(null)
    val selectedImageMime = MutableStateFlow<String?>(null)
    val selectedImageUriString = MutableStateFlow<String?>(null)
    val activeStrategy = MutableStateFlow("SMC Order Blocks")

    // Real-Time Alerts & Notification Gateway Properties
    val telegramNotificationEnabled = MutableStateFlow(true)
    val telegramBotToken = MutableStateFlow(if (isPreview) "" else app.secretsManager.getTelegramToken())
    val telegramChatId = MutableStateFlow(if (isPreview) "" else app.secretsManager.getTelegramChatId())
    val whatsappNotificationEnabled = MutableStateFlow(true)
    val whatsappPhoneNumber = MutableStateFlow(if (isPreview) "" else app.secretsManager.getWhatsAppPhone())
    val whatsappApiKey = MutableStateFlow(if (isPreview) "" else app.secretsManager.getWhatsAppApiKey())

    // --- TELEGRAM QUICK INFO & NOTIFICATIONS ---
    val telegramAppName = MutableStateFlow(if (isPreview) "" else app.secretsManager.getTelegramAppName())
    val telegramApiId = MutableStateFlow(if (isPreview) "" else app.secretsManager.getTelegramApiId())
    val telegramApiHash = MutableStateFlow(if (isPreview) "" else app.secretsManager.getTelegramApiHash())
    val telegramLastMessageAtMs = MutableStateFlow(if (isPreview) 0L else app.secretsManager.getTelegramLastMessageAtMs())
    val telegramStatus = MutableStateFlow(if (isPreview) "Not configured" else app.secretsManager.getTelegramConnectionStatus())
    val telegramNotificationsEnabled = MutableStateFlow(if (isPreview) false else app.secretsManager.getTelegramNotificationsEnabled())
    val telegramTestMessageResult = MutableStateFlow<String?>(null)
    val isTelegramLoading = MutableStateFlow(false)

    /** Save phone-entered Telegram values locally; never send API ID/hash to the Bot API. */
    fun saveTelegramQuickInfo(appName: String, apiId: String, apiHash: String, botToken: String): Boolean {
        if (isPreview) return false
        val saved = app.secretsManager.saveTelegramQuickInfo(appName, apiId, apiHash, botToken)
        if (saved) {
            telegramAppName.value = app.secretsManager.getTelegramAppName()
            telegramApiId.value = app.secretsManager.getTelegramApiId()
            telegramApiHash.value = app.secretsManager.getTelegramApiHash()
            telegramBotToken.value = app.secretsManager.getTelegramToken()
            telegramChatId.value = ""
            telegramStatus.value = "Not tested"
            telegramNotificationsEnabled.value = false
            telegramLastMessageAtMs.value = 0L
            telegramTestMessageResult.value = "Saved in encrypted Android Keystore-backed storage on this phone."
        }
        return saved
    }

    fun connectTelegram(
        botToken: String,
        chatId: String,
        onChatIdResolved: ((String) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            isTelegramLoading.value = true
            telegramTestMessageResult.value = null
            try {
                if (!app.secretsManager.isSecureStorageAvailable) {
                    telegramStatus.value = "Connection failed"
                    telegramNotificationsEnabled.value = false
                    telegramTestMessageResult.value = "Encrypted device storage is unavailable; Telegram credentials were not saved."
                    return@launch
                }
                val cleanToken = botToken.trim().removePrefix("bot").trim()
                var cleanChatId = chatId.trim()
                if (cleanToken.isBlank()) {
                    app.secretsManager.saveTelegramToken("")
                    app.secretsManager.saveTelegramChatId("")
                    app.secretsManager.saveTelegramConnectionStatus("Not configured")
                    app.secretsManager.saveTelegramNotificationsEnabled(false)
                    telegramBotToken.value = ""
                    telegramChatId.value = ""
                    telegramStatus.value = "Not configured"
                    telegramNotificationsEnabled.value = false
                    telegramTestMessageResult.value = "Telegram OFF — enter a Telegram token inside the app."
                    return@launch
                }
                if (!app.secretsManager.saveTelegramToken(cleanToken)) {
                    telegramStatus.value = "Connection failed"
                    telegramNotificationsEnabled.value = false
                    telegramTestMessageResult.value = "Telegram token could not be saved in encrypted device storage."
                    return@launch
                }
                telegramBotToken.value = cleanToken

                val notificationService = NotificationService(OkHttpClient())
                if (cleanChatId.isBlank()) {
                    val (detectedId, detectionMessage) = notificationService.autoDetectChatId(cleanToken)
                    cleanChatId = detectedId.orEmpty()
                    if (cleanChatId.isBlank()) {
                        app.secretsManager.saveTelegramConnectionStatus("Connection failed")
                        app.secretsManager.saveTelegramNotificationsEnabled(false)
                        telegramStatus.value = "Connection failed"
                        telegramNotificationsEnabled.value = false
                        telegramTestMessageResult.value = detectionMessage
                        return@launch
                    }
                }
                if (!app.secretsManager.saveTelegramChatId(cleanChatId)) {
                    telegramStatus.value = "Connection failed"
                    telegramNotificationsEnabled.value = false
                    telegramTestMessageResult.value = "Telegram Chat ID could not be saved in encrypted device storage."
                    return@launch
                }
                telegramChatId.value = cleanChatId
                onChatIdResolved?.invoke(cleanChatId)

                val delivery = notificationService.sendTelegramMessageDetailed(
                    cleanToken,
                    cleanChatId,
                    "DestinedFX Telegram Connected"
                )
                if (delivery.ok) {
                    app.secretsManager.saveTelegramConnectionStatus("Connected")
                    app.secretsManager.saveTelegramNotificationsEnabled(false)
                    telegramStatus.value = "Connected"
                    telegramNotificationsEnabled.value = false
                    val sentAt = System.currentTimeMillis()
                    app.secretsManager.saveTelegramLastMessageAtMs(sentAt)
                    telegramLastMessageAtMs.value = sentAt
                    telegramTestMessageResult.value = "SUCCESS: DestinedFX Telegram Connected"
                } else {
                    app.secretsManager.saveTelegramConnectionStatus("Connection failed")
                    app.secretsManager.saveTelegramNotificationsEnabled(false)
                    telegramStatus.value = "Connection failed"
                    telegramNotificationsEnabled.value = false
                    telegramTestMessageResult.value = UiErrorMessages.safeDetail(delivery.detail, "Telegram could not deliver the test message. Check the bot token, chat ID and internet connection.")
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                telegramStatus.value = "Connection failed"
                telegramNotificationsEnabled.value = false
                val secret = botToken.trim().removePrefix("bot").trim()
                telegramTestMessageResult.value = "Telegram could not verify the connection. Check the bot token, chat ID and internet connection."
            } finally {
                isTelegramLoading.value = false
            }
        }
    }

    fun autoDetectTelegramChatId(botToken: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            isTelegramLoading.value = true
            telegramTestMessageResult.value = "Detecting active Telegram Chat ID..."
            try {
                val notificationService = NotificationService(OkHttpClient())
                val (detectedId, message) = notificationService.autoDetectChatId(botToken)
                telegramTestMessageResult.value = message
                if (detectedId != null) {
                    telegramChatId.value = detectedId
                    app.secretsManager.saveTelegramChatId(detectedId)
                    onResult(detectedId)
                } else {
                    onResult(null)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                telegramTestMessageResult.value = "Telegram chat ID could not be detected. Check the bot token and internet connection."
                onResult(null)
            } finally {
                isTelegramLoading.value = false
            }
        }
    }

    fun sendTelegramTestNotification() {
        connectTelegram(app.secretsManager.getTelegramToken(), app.secretsManager.getTelegramChatId())
    }

    fun connectDemoAccount(initialBalance: Double? = null, onResult: ((Boolean, String) -> Unit)? = null) {
        brokerConnected.value = false
        app.secretsManager.saveMT5SessionStatus("CONFIGURATION_REQUIRED")
        onResult?.invoke(false, "CONFIGURATION_REQUIRED: a broker-authenticated demo account is required; local demo balances are not connected MT5 accounts.")
    }
    fun unlinkTelegram() {
        app.secretsManager.clearTelegramQuickInfo()
        telegramAppName.value = ""
        telegramApiId.value = ""
        telegramApiHash.value = ""
        telegramLastMessageAtMs.value = 0L
        telegramBotToken.value = ""
        telegramChatId.value = ""
        telegramStatus.value = "Not configured"
        telegramNotificationsEnabled.value = false
        telegramTestMessageResult.value = "Telegram OFF"
    }

    fun refreshTelegramStatus() {
        telegramLastMessageAtMs.value = app.secretsManager.getTelegramLastMessageAtMs()
        val token = app.secretsManager.getTelegramToken()
        val chatId = app.secretsManager.getTelegramChatId()
        val configured = token.isNotBlank() && chatId.isNotBlank() && app.secretsManager.isSecureStorageAvailable
        if (!configured) {
            telegramStatus.value = "Not configured"
            telegramNotificationsEnabled.value = false
            app.secretsManager.saveTelegramNotificationsEnabled(false)
            return
        }
        telegramStatus.value = app.secretsManager.getTelegramConnectionStatus()
        telegramNotificationsEnabled.value =
            app.secretsManager.getTelegramNotificationsEnabled() && telegramStatus.value == "Connected"
    }

    fun setTelegramNotificationsEnabled(enabled: Boolean) {
        val configured = app.secretsManager.isSecureStorageAvailable &&
            app.secretsManager.getTelegramToken().isNotBlank() &&
            app.secretsManager.getTelegramChatId().isNotBlank() &&
            telegramStatus.value == "Connected"
        if (enabled && !configured) {
            telegramNotificationsEnabled.value = false
            app.secretsManager.saveTelegramNotificationsEnabled(false)
            telegramTestMessageResult.value = "Telegram OFF — run TEST TELEGRAM successfully before enabling steady messages."
            return
        }
        telegramNotificationsEnabled.value = enabled
        app.secretsManager.saveTelegramNotificationsEnabled(enabled)
        if (!enabled) telegramTestMessageResult.value = "Telegram OFF"
        else telegramTestMessageResult.value = "Telegram steady messages ON"
    }

    fun notifyTelegramEvent(message: String) {
        TelegramSteadyMessages.send(app.secretsManager, message)
    }

    // Safety Risk Filters & News Safeguards (Non-Farm Payroll / NFP CPI Protection)
    val nfpProtectionArmed = MutableStateFlow(true)
    val nextNfpDate = "Friday, July 3, 2026"
    val showHaltNotification = MutableStateFlow(false)

    // Shared app appearance settings
    val themeMode = MutableStateFlow(if (isPreview) "System" else app.secretsManager.getThemeMode())

    fun setThemeMode(mode: String): Boolean {
        if (mode !in setOf("System", "Light", "Dark")) return false
        if (!isPreview && !app.secretsManager.saveThemeMode(mode)) return false
        themeMode.value = mode
        return true
    }

    // Production APKs use the management API origin compiled from the self-hosted host manifest.
    // Development builds retain the verified runtime override for local engineering only.
    private fun effectiveManagementApiOrigin(): String =
        com.example.data.management.ManagementApiClient.resolveConfiguredOrigin(
            app.secretsManager.getManagementApiOrigin(),
            com.example.BuildConfig.MANAGEMENT_API_ORIGIN,
            com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED,
            com.example.BuildConfig.DESTINEDFX_CODESPACES_HOST_DISCOVERY
        )

    val managementApiOrigin = MutableStateFlow(
        com.example.data.management.ManagementApiClient.validatedOrigin(effectiveManagementApiOrigin()).orEmpty()
    )

    fun refreshManagementApiOriginFromSecureStorage() {
        if (isPreview) return
        managementApiOrigin.value = com.example.data.management.ManagementApiClient
            .validatedOrigin(effectiveManagementApiOrigin()).orEmpty()
    }
    private val managementClient by lazy {
        com.example.data.management.ManagementApiClient(
            { effectiveManagementApiOrigin() },
            com.example.data.management.SecretsManagerAccessTokenStore(app.secretsManager)
        )
    }
    val managementMessage = MutableStateFlow("")
    val managementBusy = MutableStateFlow(false)
    val managementEmail = MutableStateFlow(
        if (!isPreview && app.secretsManager.getValidManagementAccessToken() != null) "Saved session" else ""
    )
    val managementServiceState = MutableStateFlow("")
    val quickHostHealth = MutableStateFlow("NOT READY")
    val quickHostError = MutableStateFlow("Management API /health has not been verified.")

    /** GET /health is required before managed MT5 broker credentials may be submitted. */
    suspend fun requireManagementApiHealth() {
        try {
            val body = withContext(Dispatchers.IO) { managementClient.healthCheck() }
            val status = body.optString("status")
            if (status != "ok") {
                throw com.example.data.management.ManagementException(
                    com.example.data.management.ManagementFailure.SERVICE_UNAVAILABLE,
                    "GET /health returned HTTP 200 with status '$status'."
                )
            }
            quickHostHealth.value = "READY"
            quickHostError.value = ""
            managementServiceState.value = "READY · GET /health returned status=ok"
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            quickHostHealth.value = "NOT READY"
            quickHostError.value = "Management service is not ready yet. DestinedFX will check again automatically."
            managementServiceState.value = "NOT READY · ${quickHostError.value}"
            throw e
        }
    }

    fun checkManagementApiHealth() {
        if (isPreview) {
            quickHostHealth.value = "NOT READY"
            quickHostError.value = "Management API health checks are disabled in preview mode."
            return
        }
        viewModelScope.launch {
            try {
                requireManagementApiHealth()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The precise safe error is retained in quickHostError.
            }
        }
    }

    /**
     * Starts the owner-authorized repository Codespace when enabled, or verifies the
     * configured persistent host. It never claims an Android request can power on an
     * offline physical/VPS machine.
     */
    fun startHostAndVerify(onResult: (String) -> Unit) {
        if (isPreview) {
            onResult("RED NOT READY · Host start is disabled in preview mode.")
            return
        }
        viewModelScope.launch {
            quickHostHealth.value = "NOT READY"
            quickHostError.value = "Host start and /health verification are in progress."
            try {
                val brand = app.secretsManager.getSelectedMT5BrokerBrand().uppercase()
                    .takeIf { it in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") } ?: "FBS"
                val profile = "${brand}_DEMO"
                val bridge = MT5RemoteBridgeClient(
                    secrets = app.secretsManager,
                    profile = profile,
                    sensitiveActionAuthorized = { AppSecurityGuard.authorizeSensitiveAction() },
                    accountMode = "DEMO",
                    brokerBrand = brand,
                    modeArmingPolicy = app.modeArmingPolicy,
                    managementIdentityAssertionProvider = { issueBridgeIdentityAssertion() }
                )
                var bridgeFailure = ""
                val existingHost = try {
                    withContext(Dispatchers.IO) { bridge.hostLifecycle() }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    bridgeFailure = "Host is not ready yet."
                    null
                }
                if (existingHost != null) {
                    requireManagementApiHealth()
                    quickHostHealth.value = "READY"
                    quickHostError.value = ""
                    onResult("GREEN READY · Existing ${existingHost.hostProfile} Bridge GET /health and Management API GET /health both returned healthy status.")
                    return@launch
                }
                check(com.example.BuildConfig.DESTINEDFX_CODESPACES_HOST_DISCOVERY) {
                    "RED NOT READY · Bridge GET /health failed ($bridgeFailure). Power on the host and its Bridge/Management API services, then retry."
                }
                val lifecycle = com.example.data.codespaces.CodespacesLifecycleClient(app.secretsManager)
                val started = withContext(Dispatchers.IO) { lifecycle.startRepositoryCodespace() }
                check(started.accepted) { "GitHub did not accept host start: ${started.message}" }
                val bridgeUrl = withContext(Dispatchers.IO) { lifecycle.discoverAndSaveBridge() }
                val managementUrl = withContext(Dispatchers.IO) { lifecycle.discoverAndSaveManagementApi() }
                managementApiOrigin.value = managementUrl
                requireManagementApiHealth()
                val startedHost = withContext(Dispatchers.IO) { bridge.hostLifecycle() }
                check(startedHost.hostProfile.toString().equals("EPHEMERAL", ignoreCase = true)) {
                    "Started host did not report expected EPHEMERAL host profile."
                }
                quickHostHealth.value = "READY"
                quickHostError.value = ""
                onResult("GREEN READY · Host ${started.codespaceName}; Bridge /health passed at $bridgeUrl; Management API /health passed at $managementUrl. EPHEMERAL is DEMO-only; LIVE remains locked.")
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                val safe = "Host is not ready yet. DestinedFX will retry host discovery automatically."
                quickHostHealth.value = "NOT READY"
                quickHostHealth.value = "NOT READY"
                quickHostError.value = safe
                managementServiceState.value = "NOT READY · $safe"
                onResult("RED NOT READY · $safe")
            }
        }
    }

    fun discoverCodespacesManagementApi() = managementAction {
        check(com.example.BuildConfig.DESTINEDFX_CODESPACES_HOST_DISCOVERY) {
            "This APK was not built with host discovery enabled."
        }
        check(app.secretsManager.isSecureStorageAvailable) {
            "Android Keystore-backed storage is unavailable."
        }
        val lifecycle = com.example.data.codespaces.CodespacesLifecycleClient(app.secretsManager)
        val verifiedOrigin = lifecycle.discoverAndSaveManagementApi()
        managementApiOrigin.value = verifiedOrigin
        managementServiceState.value = "Host Management API verified: HTTPS, PostgreSQL readiness and EdDSA key passed."
        managementMessage.value = "Management API discovered automatically from your GitHub-owned host."
    }

    /** Verify readiness and EdDSA public-key publication before persisting a runtime API origin. */
    fun verifyAndSaveManagementApiOrigin(rawOrigin: String) = managementAction {
        check(!com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED) {
            "This APK is bound to its verified DestinedFX host. Change endpoints only through the host deployment and rebuild."
        }
        if (!app.secretsManager.isSecureStorageAvailable) {
            throw com.example.data.management.ManagementException(
                com.example.data.management.ManagementFailure.SECURE_STORAGE_UNAVAILABLE
            )
        }
        val verifiedOrigin = withContext(Dispatchers.IO) {
            com.example.data.management.ManagementApiClient.verifyOrigin(rawOrigin)
        }
        val currentOrigin = com.example.data.management.ManagementApiClient.validatedOrigin(effectiveManagementApiOrigin())
        if (currentOrigin != verifiedOrigin || app.secretsManager.getManagementApiOrigin() != verifiedOrigin) {
            // An old or unbound session must never be forwarded to a different management host.
            check(app.secretsManager.clearManagementAccessToken()) {
                "Could not clear the previous management session; endpoint was not changed."
            }
            managementEmail.value = ""
        }
        check(app.secretsManager.saveManagementApiOrigin(verifiedOrigin)) {
            "The verified management API origin could not be saved in encrypted storage."
        }
        managementApiOrigin.value = verifiedOrigin
        managementServiceState.value = "Verified: backend ready, PostgreSQL connected, EdDSA Bridge key published."
        managementMessage.value = "Management API endpoint saved. Sign in again to bind a fresh session to this endpoint."
    }

    fun managementRegister(email: String, password: String, ownerSetupToken: String = "") = managementAction {
        val user = managementClient.register(email, password, ownerSetupToken)
        managementMessage.value = "Account registered for ${user.email}. Sign in to manage settings."
    }

    fun managementLogin(email: String, password: String) = managementAction {
        val user = managementClient.login(email, password)
        managementEmail.value = user.email
        val remoteTheme = try {
            managementClient.getPreferences().optJSONObject("theme")?.optString("mode")
        } catch (e: com.example.data.management.ManagementException) {
            if (e.failure == com.example.data.management.ManagementFailure.AUTH_EXPIRED) throw e
            null
        }
        if (remoteTheme != null && remoteTheme in setOf("System", "Light", "Dark")) {
            setThemeMode(remoteTheme)
            managementMessage.value = "Signed in as ${user.email}; saved account appearance restored."
        } else {
            managementMessage.value = "Signed in as ${user.email}; local appearance was kept because no saved account theme was available."
        }
    }

    fun managementLogout() = managementAction {
        managementClient.logout()
        managementEmail.value = ""
        managementMessage.value = "Signed out."
    }

    fun refreshManagementStatus() = managementAction {
        managementServiceState.value = "Checking service health…"
        try {
            val status = managementClient.status()
            managementServiceState.value = "Service ${status.service}; health ${status.health}; readiness ${status.readiness}; database ${status.database}; API ${status.version}"
            managementMessage.value = managementServiceState.value
        } catch (e: com.example.data.management.ManagementException) {
            managementServiceState.value = "Unavailable; latest health check did not pass."
            throw e
        }
    }

    fun syncThemePreference(mode: String) = managementAction {
        managementClient.putPreference("theme", org.json.JSONObject().put("mode", mode))
        managementMessage.value = "$mode appearance saved locally and synced to your account."
    }

    suspend fun issueLiveStepUpAssertion(
        password: String,
        pairingId: String,
        challengeId: String,
        typedConfirmation: String,
        brokerBrand: String,
        login: String,
        server: String,
        credentialGeneration: String
    ): String = withContext(Dispatchers.IO) {
        managementClient.liveStepUpAssertion(
            password, pairingId, challengeId, typedConfirmation,
            brokerBrand, login, server, credentialGeneration
        )
    }

    suspend fun issueBridgeIdentityAssertion(): String = withContext(Dispatchers.IO) {
        managementClient.bridgeIdentityAssertion()
    }

    private fun managementAction(action: suspend () -> Unit) {
        if (isPreview || managementBusy.value) return
        viewModelScope.launch {
            managementBusy.value = true
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.example.data.management.ManagementException) {
                managementMessage.value = when (e.failure) {
                    com.example.data.management.ManagementFailure.UNCONFIGURED -> "Management service is not configured; no request was sent."
                    com.example.data.management.ManagementFailure.SECURE_STORAGE_UNAVAILABLE -> "Encrypted token storage is unavailable; sign-in was not retained."
                    com.example.data.management.ManagementFailure.AUTH_EXPIRED -> {
                        managementEmail.value = ""
                        app.secretsManager.clearManagementAccessToken()
                        "Session expired or signed out. Please sign in again."
                    }
                    com.example.data.management.ManagementFailure.INVALID_CREDENTIALS -> "Email or password was not accepted."
                    com.example.data.management.ManagementFailure.OFFLINE -> "Management service is offline or unreachable. Your local settings remain available."
                    com.example.data.management.ManagementFailure.RATE_LIMITED -> "Too many requests. Please wait before trying again."
                    com.example.data.management.ManagementFailure.SERVICE_UNAVAILABLE -> "Management service is temporarily unavailable."
                    com.example.data.management.ManagementFailure.CONFLICT -> "An account with this email already exists."
                    com.example.data.management.ManagementFailure.INVALID_REQUEST -> "The request was rejected. Check the email and password."
                    com.example.data.management.ManagementFailure.FORBIDDEN -> "This account is not permitted to perform that action."
                    else -> "Management request failed (${e.failure.name.lowercase().replace('_', ' ')})."
                }
            } catch (_: Exception) {
                managementMessage.value = "Management request failed. Local settings remain unchanged."
            } finally {
                managementBusy.value = false
            }
        }
    }

    // Text To Speech Voice System
    private var tts: TextToSpeech? = null
    val ttsInitialized = MutableStateFlow(false)

    // Active screen reference for navigation flow in dashboard
    val activeSymbolForDetail = MutableStateFlow<String?>(null)

    // Trigger alert banner
    val actionAlertMessage = MutableStateFlow<String?>(null)

    // --- APP LOCKING & BIOMETRIC AUTH ---
    val isAppLocked = MutableStateFlow(false)
    val biometricStatus = MutableStateFlow<String?>(null)
    val canUseBiometrics = MutableStateFlow(false)

    fun lockApp() {
        AppSecurityGuard.lock()
        isAppLocked.value = true
    }

    fun unlockApp() {
        AppSecurityGuard.unlock()
        isAppLocked.value = false
    }

    fun checkBiometricAvailability(context: Context) {
        try {
            val biometricManager = BiometricManager.from(context)
            val authenticators = if (android.os.Build.VERSION.SDK_INT >= 30) {
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            } else {
                BiometricManager.Authenticators.BIOMETRIC_WEAK
            }
            
            when (biometricManager.canAuthenticate(authenticators)) {
                BiometricManager.BIOMETRIC_SUCCESS -> {
                    canUseBiometrics.value = true
                    biometricStatus.value = "Secure biometric vault active."
                }
                BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> {
                    canUseBiometrics.value = false
                    biometricStatus.value = "Hardware encryption unavailable."
                }
                BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> {
                    canUseBiometrics.value = false
                    biometricStatus.value = "Biometric node busy."
                }
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                    canUseBiometrics.value = false
                    biometricStatus.value = "No device credentials established."
                }
                else -> {
                    canUseBiometrics.value = false
                    biometricStatus.value = "Encryption bridge error."
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            android.util.Log.e("DestinedFXViewModel", "Biometric check could not complete.")
            canUseBiometrics.value = false
            biometricStatus.value = "Biometric security unavailable."
        }
    }


    // Strategy preferences are encrypted. Manual calculator scenarios are intentionally
    // separate from accountCapital and are never restored as broker balance/equity.
    val selectedStrategyId = MutableStateFlow(if (isPreview) "smc-confluence-1.0.0" else app.secretsManager.getSelectedStrategy())

    fun selectStrategy(id: String) {
        selectedStrategyId.value = id
        activeStrategy.value = com.destinedfx.core.strategy.StrategyRegistry.allStrategies.find { it.id == id }?.name ?: id
        if (!isPreview) {
            app.secretsManager.saveSelectedStrategy(id)
            runSignalScan(selectedTicker.value, selectedTimeframe.value)
        }
    }

    // Live Real-Time Trade Signal State for Signals Tab
    val currentTradeSignal = MutableStateFlow<com.example.domain.model.TradeSignal?>(null)
    val currentDynamicAnalysis = MutableStateFlow<DynamicAnalysisInfo?>(null)
    val isSignalScanning = MutableStateFlow(false)
    private var signalScanGeneration: Long = 0L
    private var signalScanJob: Job? = null

    fun runSignalScan(
        symbol: String,
        timeframe: String,
        mtfTimeframes: Set<String> = selectedMtfTimeframes.value
    ) {
        if (isPreview) return
        signalScanJob?.cancel()
        val generation = ++signalScanGeneration
        currentDynamicAnalysis.value = null
        currentTradeSignal.value = null
        signalScanJob = viewModelScope.launch {
            isSignalScanning.value = true
            isAnalyzing.value = true
            try {
                // Report the real operation being performed rather than simulating five
                // timed stages while no analysis has yet run.
                scanProgressStage.value =
                    "Loading live market quotes and closed candles; calculating strategy and MTF checks…"
                val sig = app.signalGenerationUseCase.generateSignal(
                    symbol, timeframe, selectedStrategyId.value, mtfTimeframes
                )
                // A superseded scan must never overwrite the currently selected symbol/timeframe.
                if (generation != signalScanGeneration) return@launch
                currentTradeSignal.value = sig
                currentDynamicAnalysis.value = mapTradeSignalToUiModel(sig)
                
                // CRITICAL FIX: Confidence is now strictly based on engine-computed structural alignment (confluence score)
                // rather than arbitrary thresholds.
                smcBiasConfidence.value = (sig.confidenceScore.coerceIn(0, 100))
                structureAlignment.value = if (sig.mtfSummary.isNotBlank()) sig.mtfSummary else "${sig.direction} [${sig.signalState}]"
                deterministicStrategyScores.value = sig.strategyScores.mapValues { (_, score) ->
                    Pair(signalBiasLabel(sig.direction), score.coerceIn(0, 100))
                }

                if (shouldSendHighConfidenceAlert(sig)) {
                    sendRealTimeNotification(sig.symbol, sig.direction.name, sig.entryPrice)
                }
                triggerAlgorithmicAnalysisScan(symbol, timeframe, selectedStrategyId.value)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == signalScanGeneration) {
                    marketDataStatus.value = "ANALYSIS BLOCKED • " + symbol + " " + timeframe
                    currentDynamicAnalysis.value = null
                    currentTradeSignal.value = null
                }
                Log.e("DestinedFXViewModel", "Signal scan could not complete; the next scheduled scan will retry.")
            } finally {
                if (generation == signalScanGeneration) {
                    isSignalScanning.value = false
                    isAnalyzing.value = false
                    scanProgressStage.value = ""
                }
            }
        }
    }

    data class PreExecutionCheck(
        val canExecute: Boolean,
        val lots: Double,
        val expectedLoss: Double,
        val reason: String
    )

    suspend fun evaluatePreExecution(
        symbol: String,
        positionType: String,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit: Double
    ): PreExecutionCheck = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val ticker = tickers.value[symbol]
        val spec = SpecRegistry.get(symbol)
        val quote = ticker?.let { t ->
            val cls = com.destinedfx.core.instrument.AssetClassifier.of(t.symbol)
            if (t.bid != null && t.ask != null && t.hasRealSpread)
                com.destinedfx.core.marketdata.MarketQuote.twoSided(t.symbol, cls, t.bid, t.ask, t.lastUpdateMillis, t.lastUpdateMillis, t.source)
            else com.destinedfx.core.marketdata.MarketQuote.lastOnly(t.symbol, cls, t.price, t.lastUpdateMillis, t.lastUpdateMillis, t.source)
        }

        val quoteAgeMs = quote?.let { now - it.timestampMs }
        if (quote == null || quoteAgeMs == null || quoteAgeMs < 0L || quoteAgeMs > 10_000L) {
            return@withContext PreExecutionCheck(false, 0.0, 0.0, "Market quote is stale, future-dated, or unavailable. WAITING FOR LIVE DATA.")
        }

        val spread = quote.spread
        val pipSize = spec?.pipSize
        if (spread == null || (pipSize != null && spread > pipSize * 3.5)) {
            return@withContext PreExecutionCheck(false, 0.0, 0.0, "Spread too wide. Execution blocked.")
        }

        val newsVerdict = com.destinedfx.core.news.NewsFilter.evaluate(
            app.analyzerNewsRepository.calendar(),
            com.destinedfx.core.instrument.AssetClassifier.newsCurrencies(symbol),
            now
        )
        if (newsVerdict.status == com.destinedfx.core.news.NewsStatus.HIGH_IMPACT_WINDOW || newsVerdict.status == com.destinedfx.core.news.NewsStatus.UNKNOWN) {
            return@withContext PreExecutionCheck(false, 0.0, 0.0, "News Gate: ${newsVerdict.detail}. Automated execution blocked.")
        }

        if (spec == null) {
            return@withContext PreExecutionCheck(false, 0.0, 0.0, "Broker specification for $symbol is unavailable.")
        }

        // A manual calculator value is a hypothetical scenario, never account evidence.
        // Execution checks require a fresh broker API snapshot with actual margin and leverage.
        val activeGateway = app.brokerManager.activeBroker.value
        val account = activeGateway.accountSnapshot.value?.takeIf {
            it.isDisplayable(nowMs = now, maxAgeMs = 15_000L)
        } ?: return@withContext PreExecutionCheck(
            false, 0.0, 0.0,
            "BROKER_ACCOUNT_SNAPSHOT_UNAVAILABLE: a fresh authenticated balance, equity, free margin, leverage and currency are required. Manual scenario equity cannot authorize execution."
        )
        val balance = account.balance
        val equity = account.equity
        val freeMargin = account.freeMargin
        val leverage = account.leverage
        val currency = account.currency
        if (account.origin != com.example.data.broker.DataOrigin.BROKER_API ||
            balance == null || equity == null || freeMargin == null || leverage == null || leverage <= 0 ||
            currency.isNullOrBlank() ||
            listOf(balance, equity, freeMargin).any { !it.isFinite() || it < 0.0 } ||
            minOf(balance, equity) <= 0.0
        ) {
            return@withContext PreExecutionCheck(
                false, 0.0, 0.0,
                "BROKER_ACCOUNT_SNAPSHOT_INVALID: account values or leverage are incomplete; no manual or default values are substituted."
            )
        }
        val riskBase = minOf(balance, equity)
        val maxRiskDollar = riskBase * 0.01
        val acc = com.destinedfx.core.risk.AccountState(
            balance = balance, equity = equity, freeMargin = freeMargin,
            leverage = leverage, currency = currency
        )
        val sizing = com.destinedfx.core.risk.RiskEngine.positionSize(acc, 1.0, entryPrice, stopLoss, spec)
        when (sizing) {
            is SizingResult.Sized -> {
                if (sizing.moneyRiskActual > maxRiskDollar + 1e-6) {
                    return@withContext PreExecutionCheck(
                        false, sizing.lots, sizing.moneyRiskActual,
                        "Estimated loss (${currency} ${String.format(java.util.Locale.US, "%.2f", sizing.moneyRiskActual)}) exceeds 1% limit (${currency} ${String.format(java.util.Locale.US, "%.2f", maxRiskDollar)})."
                    )
                }
                return@withContext PreExecutionCheck(true, sizing.lots, sizing.moneyRiskActual, "Safety checks verified.")
            }
            is SizingResult.Rejected -> {
                return@withContext PreExecutionCheck(
                    false, 0.0, 0.0,
                    "CANNOT_SIZE_WITHIN_RISK_LIMIT: ${if (sizing.reason.contains("below broker minimum")) "Minimum broker volume exceeds the 1% risk limit." else sizing.reason}"
                )
            }
        }
    }



    fun onNewCandleClosed(symbol: String, candle: com.destinedfx.core.marketdata.Candle) {
        val active = currentTradeSignal.value
        if (active != null && active.symbol == symbol && (active.direction == com.example.domain.model.SignalDirection.LONG || active.direction == com.example.domain.model.SignalDirection.SHORT)) {
            val isLong = active.direction == com.example.domain.model.SignalDirection.LONG
            val sl = active.stopLoss
            if (sl > 0.0 && com.destinedfx.core.analysis.SignalEngine.isInvalidated(isLong, sl, candle.close)) {
                val invSig = active.copy(
                    direction = com.example.domain.model.SignalDirection.WAIT,
                    signalState = com.destinedfx.core.analysis.SignalState.INVALIDATED.name,
                    reasons = listOf("INVALIDATED: Candle closed beyond structural invalidation level (${formatPrice(sl, symbol)})")
                )
                currentTradeSignal.value = invSig
                currentDynamicAnalysis.value = mapTradeSignalToUiModel(invSig)
                actionAlertMessage.value = "Signal for $symbol INVALIDATED: candle closed beyond $sl."
            }
        }
    }

    // --- 30-DAY STRATEGY BACKTESTING ENGINE ---
    val backtestState = MutableStateFlow("IDLE") // "IDLE", "RUNNING", "SUCCESS", "ERROR"
    val activeBacktestReport = MutableStateFlow<BacktestReport?>(null)

    fun runBacktesting(strategy: String) {
        viewModelScope.launch {
            backtestState.value = "RUNNING"
            try {
                val symbol = selectedTicker.value
                val tf = com.destinedfx.core.marketdata.Timeframe.parse(selectedTimeframe.value) ?: com.destinedfx.core.marketdata.Timeframe.H1
                app.backtestUseCase.symbol = symbol
                app.backtestUseCase.timeframe = tf
                val res = app.backtestUseCase.runBacktest(strategy)
                if (res.totalTrades > 0 && res.outOfSample) {
                    activeBacktestReport.value = BacktestReport(
                        strategyName = "$strategy (${res.strategyVersion})",
                        winRate = res.winRatePercentage,
                        maxDrawdown = res.maxDrawdownPercentage,
                        totalTrades = res.totalTrades,
                        profitFactor = res.profitFactor,
                        netProfitPercent = if (res.startingBalance > 0) res.netProfit / res.startingBalance * 100 else 0.0,
                        trades = emptyList()
                    )
                    backtestState.value = "SUCCESS"
                } else {
                    backtestState.value = "ERROR"
                    actionAlertMessage.value = res.verdictText.ifBlank { "Backtest unavailable: Insufficient data or edge" }
                }
            } catch (e: Exception) {
                backtestState.value = "ERROR"
                actionAlertMessage.value = "Backtest could not complete. Check market-data availability and strategy settings."
            }
        }
    }

    // --- ALGORITHMIC MAP OUTPUT MATRIX ---
    val strategyAnalysisOpinions = MutableStateFlow<Map<String, StrategyAnalysisOpinion>>(emptyMap())
    val isMultiTimeframeAnalysisScanning = MutableStateFlow(false)
    val multiTimeframeAnalysisStatus = MutableStateFlow("Analysis Idle")

    fun runDeepStrategyAnalysis(symbol: String, timeframe: String, strategy: String) {
        viewModelScope.launch {
            val resolvedPrice = resolveRealPrice(symbol, timeframe)
            if (resolvedPrice == null) {
                val err = "No supported market quote is available for $symbol. Check instrument support and market-data connectivity; no signal was generated."
                actionAlertMessage.value = err
                return@launch
            }
            if (resolvedPrice.source == "Frankfurter (daily reference)") {
                val msg = "Only daily reference price available - not suitable for intraday SMC levels."
                actionAlertMessage.value = msg
                return@launch
            }
            val currentPrice = resolvedPrice.price
            val priceSource = resolvedPrice.source
            val priceTimeAgo = formatPriceTimeAgo(resolvedPrice.timestamp)

            val candles = candlestickHistory[symbol] ?: emptyList()
            val domainCandles = candles
            val smcData = if (domainCandles.size > 10) {
                structureAnalyzer.analyzeStructure(domainCandles)
            } else null
            
            if (smcData == null) {
                val entity = com.example.data.AnalysisEntity(
                    symbol = symbol,
                    timeframe = timeframe,
                    strategy = strategy,
                    dateMs = System.currentTimeMillis(),
                    winRateConfidence = 0.0,
                    signal = "DATA_UNAVAILABLE",
                    report = "Insufficient data for structural analysis."
                )
                analysisRepository.insertAnalysis(entity)
                actionAlertMessage.value = "Data Unavailable"
                return@launch
            }

            val candlesContextStr = domainCandles.takeLast(20).joinToString("\n") { 
                "O: ${it.open}, H: ${it.high}, L: ${it.low}, C: ${it.close}" 
            }
            
            val reportDetails = generateAlgorithmicReport(
                symbol, timeframe, currentPrice, priceSource, priceTimeAgo, strategy, smcData, candlesContextStr
            )

            val baseConfidence = smcData.confluenceScore.toDouble()
            val selectedSignal = if (smcData.bias == "BULLISH") "BUY" else if (smcData.bias == "BEARISH") "SELL" else "WAIT"
            
            val entity = com.example.data.AnalysisEntity(
                symbol = symbol,
                timeframe = timeframe,
                strategy = strategy,
                dateMs = System.currentTimeMillis(),
                winRateConfidence = baseConfidence,
                signal = selectedSignal,
                report = reportDetails
            )
            analysisRepository.insertAnalysis(entity)
        }
    }



    fun triggerAlgorithmicAnalysisScan(
        symbol: String,
        timeframe: String = selectedTimeframe.value,
        strategyId: String = selectedStrategyId.value
    ) {
        viewModelScope.launch {
            isMultiTimeframeAnalysisScanning.value = true
            multiTimeframeAnalysisStatus.value = "Executing multi-timeframe algorithmic analysis for $symbol ($timeframe)..."

            val app = getApplication<com.example.MyApplication>()
            val primarySignal = app.signalGenerationUseCase.generateSignal(symbol, timeframe, strategyId)
            val signalH1 = if (timeframe == "H1") primarySignal else app.signalGenerationUseCase.generateSignal(symbol, "H1")
            val signalM15 = if (timeframe == "M15") primarySignal else app.signalGenerationUseCase.generateSignal(symbol, "M15")
            val signalH4 = if (timeframe == "H4") primarySignal else app.signalGenerationUseCase.generateSignal(symbol, "H4")

            val newOpinions = mutableMapOf<String, StrategyAnalysisOpinion>()
            newOpinions["PRIMARY"] = StrategyAnalysisOpinion(
                analysisName = "Active Engine ($strategyId • $timeframe)",
                signal = primarySignal.direction.name,
                entry = primarySignal.entryPrice,
                sl = primarySignal.stopLoss,
                tp = primarySignal.takeProfit,
                confidence = primarySignal.confidenceScore,
                coreRationale = primarySignal.rationale
            )
            newOpinions["SMC_H1"] = StrategyAnalysisOpinion(
                analysisName = "SMC Core (H1)",
                signal = signalH1.direction.name,
                entry = signalH1.entryPrice,
                sl = signalH1.stopLoss,
                tp = signalH1.takeProfit,
                confidence = signalH1.confidenceScore,
                coreRationale = signalH1.rationale
            )
            newOpinions["SMC_M15"] = StrategyAnalysisOpinion(
                analysisName = "SMC Core (M15)",
                signal = signalM15.direction.name,
                entry = signalM15.entryPrice,
                sl = signalM15.stopLoss,
                tp = signalM15.takeProfit,
                confidence = signalM15.confidenceScore,
                coreRationale = signalM15.rationale
            )
            newOpinions["SMC_H4"] = StrategyAnalysisOpinion(
                analysisName = "SMC Core (H4)",
                signal = signalH4.direction.name,
                entry = signalH4.entryPrice,
                sl = signalH4.stopLoss,
                tp = signalH4.takeProfit,
                confidence = signalH4.confidenceScore,
                coreRationale = signalH4.rationale
            )

            strategyAnalysisOpinions.value = newOpinions
            deterministicStrategyScores.value = mapOf(
                "Primary ($timeframe)" to Pair(primarySignal.direction.name, primarySignal.confidenceScore),
                "SMC H1" to Pair(signalH1.direction.name, signalH1.confidenceScore),
                "SMC M15" to Pair(signalM15.direction.name, signalM15.confidenceScore),
                "SMC H4" to Pair(signalH4.direction.name, signalH4.confidenceScore)
            )
            multiTimeframeAnalysisStatus.value = "ANALYSIS COMPLETE • $symbol $timeframe"
            isMultiTimeframeAnalysisScanning.value = false
        }
    }

    private fun initTTS() {
        // Disabled TTS initialization to remove female voice
    }

    fun speakText(text: String) {
        // Disabled female TTS voice as requested, keeping authentic UI presence.
    }

    init {
        if (!isPreview) {
            initTTS()

            startDataCorrespondenceUpdates()
            try {
                lastCrashText.value = app.secretsManager.getLastCrashLog()
            } catch (e: Throwable) {
                Log.w("DestinedFXViewModel", "Previous crash details could not be read.")
            }
            startMultiPairScanning()
            startSelectedMt5AnalyzerBridgeMonitor()

        // Sync broker connection, quote, and account capital for selectedTicker
        viewModelScope.launch {
            while (true) {
                try {
                    val activeBroker = app.brokerManager.activeBroker.value
                    // Connection and quote state must belong to the selected gateway only.
                    // Falling back to MT5 while Deriv is selected can mislabel another account's
                    // connection or use a quote from the wrong broker for an execution decision.
                    val isConn = activeBroker.isConnected()
                    brokerConnected.value = isConn
                    if (isConn) {
                        val sym = selectedTicker.value
                        brokerQuote.value = activeBroker.getBrokerQuote(sym).getOrNull()
                        val snapshot = activeBroker.accountSnapshot.value
                            ?.takeIf { it.isDisplayable(maxAgeMs = 15_000L) }
                        accountCapital.value = snapshot?.equity ?: 0.0
                    } else {
                        brokerQuote.value = null
                        accountCapital.value = 0.0
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Ignore transient errors
                }
                delay(2000L)
            }
        }

        // 1. Sync tickers to feed
        viewModelScope.launch {
            while (true) {
                try {
                    app.marketDataRepository.tickerFlow.collect { publicMap ->
                        // Quotes and Analyzer read this map only. A broker row never enters it.
                        publicTickers.value = publicMap.filterValues { it.source != "MT5_TERMINAL" }
                        // Broker rows win over public rows for the same symbol.
                        val now = System.currentTimeMillis()
                        val brokerRows = tickers.value.filterValues {
                            it.source == "MT5_TERMINAL" && now - it.lastUpdateMillis in -3_000L..15_000L
                        }
                        val merged = publicMap + brokerRows
                        tickers.value = merged
                        _feedItems.value = merged.values.toList()
                    }
                    delay(1_000L)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("DestinedFXViewModel", "Ticker collector retry: ${e.javaClass.simpleName}")
                    delay(2_000L)
                }
            }
        }

        // 2. Focused candlestick maintenance for active symbol & timeframe & API Source
        viewModelScope.launch {
            try {
                combine(
                    selectedTicker, 
                    selectedTimeframe, 
                    app.marketDataRepository.selectedApiSource
                ) { symbol, tf, _ -> symbol to tf }.collect { (symbol, tf) ->
                    try {
                        val tfKey = if (tf == "60") "H1" else tf
                        val candles = app.marketDataRepository.getCandles(symbol, tfKey, 150)
                        if (candles.isNotEmpty()) {
                            candlestickHistory[symbol] = candles
                            candlestickHistoryByTimeframe[symbol + "-" + tfKey] = candles
                            marketDataStatus.value = "LIVE DATA • " + candles.size + " candles"
                        } else {
                            val reason = app.marketDataRepository.getCandleError(symbol, tfKey)
                                ?: "Waiting for valid candles from the public feed."
                            marketDataStatus.value = "WAIT • " + reason
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        marketDataStatus.value = "WAIT • Candle refresh will retry: ${e.javaClass.simpleName}"
                        Log.w("DestinedFXViewModel", "Selected candle fetch failed symbol=$symbol: ${e.javaClass.simpleName}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "init collector failed: ${e.javaClass.simpleName}")
            }
        }
        
        // 3. Periodic refresh of active symbol's candles every 30 seconds
        viewModelScope.launch {
            com.example.data.market.resilientPollingLoop(
                intervalMs = 30_000L,
                maxBackoffMs = 300_000L,
                onError = { error -> Log.w("DestinedFXViewModel", "Candle poll retry: ${error.javaClass.simpleName}") }
            ) {
                    val sym = selectedTicker.value
                    val tf = selectedTimeframe.value
                    val tfKey = if (tf == "60") "H1" else tf
                    val candles = app.marketDataRepository.getCandles(sym, tfKey, 150)
                    if (candles.isNotEmpty()) {
                        candlestickHistory[sym] = candles
                        candlestickHistoryByTimeframe[sym + "-" + tfKey] = candles
                    }
            }
        }

        // 4. Dedicated high-priority price poller for the active symbol (Moves with the market)
        viewModelScope.launch {
            com.example.data.market.resilientPollingLoop(
                intervalMs = 8_000L,
                maxBackoffMs = 120_000L,
                onError = { error -> Log.w("DestinedFXViewModel", "Selected quote refresh retry: ${error.javaClass.simpleName}") }
            ) {
                    val sym = selectedTicker.value
                    app.marketDataRepository.refreshSymbol(sym)
            }
        }

        // 5. Manual refresh when API changes
        viewModelScope.launch {
            try {
                app.marketDataRepository.selectedApiSource.collect {
                    try {
                        val sym = selectedTicker.value
                        app.marketDataRepository.refreshSymbol(sym)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("DestinedFXViewModel", "Source-change refresh failed: ${e.javaClass.simpleName}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "init collector failed: ${e.javaClass.simpleName}")
            }
        }

        // 6. Pre-load watchlist symbols once during initialization
        viewModelScope.launch {
            try {
                com.example.data.market.SymbolRegistry.getBackgroundSymbols().forEach { sym ->
                    try {
                        app.marketDataRepository.refreshSymbol(sym)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("DestinedFXViewModel", "Initial quote failed symbol=$sym: ${e.javaClass.simpleName}")
                    }
                }
                prefetchWatchlistSpecs()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "init collector failed: ${e.javaClass.simpleName}")
            }
        }

        // 7. Dynamic symbol spec loading & prefetching
        viewModelScope.launch {
            try {
                selectedTicker.collect { sym ->
                    try {
                        app.marketDataRepository.refreshSymbol(sym)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        marketDataStatus.value = "WAIT • Quote refresh retry for $sym"
                        Log.w("DestinedFXViewModel", "Immediate quote refresh failed symbol=$sym: ${e.javaClass.simpleName}")
                    }
                    if (SpecRegistry.get(sym) == null) {
                        loadSpecForSymbol(sym)
                    } else {
                        _specReady.value = _specReady.value + sym
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DestinedFXViewModel", "init collector failed: ${e.javaClass.simpleName}")
            }
        }
        }
    }

    val botStatusSummary = app.autonomousBotEngine.status
    val botActive: StateFlow<Boolean> = _botActive.asStateFlow()

    /**
     * Returns the persisted Bot configuration only. Analyzer symbols, timeframes,
     * selectedStrategyId and generated Analyzer opportunities are deliberately not read here.
     */
    suspend fun findBestBotOpportunity(): BotStartConfiguration = withContext(Dispatchers.Default) {
        // START trades exactly what the user selected on the Bot screen:
        // symbol, timeframe, strategy, risk percent and lot. No hardcoded
        // symbol/strategy/risk/lot substitution (AUTO only when the user
        // themselves selected AUTO scan).
        botStartConfiguration(
            symbol = botSelectedTicker.value,
            timeframe = botSelectedTimeframe.value,
            strategyId = botSelectedStrategyId.value,
            riskPercent = botRiskPercent.value,
            lot = botLot.value,
        )
    }

    fun setBotStatus(active: Boolean, onResult: ((Boolean, String?) -> Unit)? = null) {
        if (active && (_botActive.value || !botStartInFlight.compareAndSet(false, true))) {
            onResult?.invoke(false, "Bot is already starting or running. Duplicate START ignored.")
            return
        }
        viewModelScope.launch {
            try {
                if (active) {
                    if (app.brokerManager.selectedBrokerType.value == com.example.data.broker.BrokerType.MT5) {
                        throw IllegalStateException("Local MT5 automation is disabled; use the authenticated managed-terminal EA control.")
                    }
                    val gateway = app.brokerManager.activeBroker.value
                    if (gateway.connectionStatus.value != com.example.data.broker.BrokerConnectionStatus.CONNECTED || gateway.accountMetrics.value == null) {
                        throw IllegalStateException("Start blocked: a verified account snapshot is required.")
                    }
                    val startResult = app.autonomousBotEngine.startBot(
                        symbol = botSelectedTicker.value,
                        strategyId = botSelectedStrategyId.value,
                        timeframe = botSelectedTimeframe.value,
                        riskPercent = botRiskPercent.value
                    )
                    startResult.getOrElse { error ->
                        throw error
                    }
                } else {
                    app.autonomousBotEngine.stopBot()
                }
                _botActive.value = active
                onResult?.invoke(true, null)
            } catch (e: Exception) {
                onResult?.invoke(false, "Automation could not start. Check the selected account and try again when it is ready.")
            } finally {
                if (active) botStartInFlight.set(false)
            }
        }
    }

    val isBackgroundScanningActive = MutableStateFlow(!isPreview)
    val backgroundScanStatus = MutableStateFlow(
        if (isPreview) "Preview only — no market scanning is running."
        else "App-session scanning; not a persistent 24/7 service."
    )
    private val notifiedSignals = mutableSetOf<String>()

    private fun startMultiPairScanning() {
        viewModelScope.launch(Dispatchers.Default) {
            delay(20_000L)
            while (true) {
                try {
                    if (!isBackgroundScanningActive.value) {
                        backgroundScanStatus.value = "Surveillance Paused"
                        delay(30_000L)
                        continue
                    }

                    val symbols = com.example.data.market.SymbolRegistry.getBackgroundSymbols()
                    backgroundScanStatus.value = "Scanning ${symbols.size} pairs..."
                    
                    for (symbol in symbols) {
                        if (!isBackgroundScanningActive.value) break
                        
                        try {
                            val tf = "H1"
                            backgroundScanStatus.value = "Analyzing $symbol ($tf)..."
                            
                            val signal = app.signalGenerationUseCase.generateSignal(
                                symbol = symbol,
                                timeframe = tf,
                                strategyId = selectedStrategyId.value
                            )
                            
                            val isHighQuality = signal.confidenceScore >= 85 && 
                                               signal.direction != com.example.domain.model.SignalDirection.WAIT &&
                                               signal.entryPrice > 0.0
                            
                            if (isHighQuality) {
                                val signalKey = "${symbol}_${signal.direction}_${String.format("%.5f", signal.entryPrice)}"
                                if (!notifiedSignals.contains(signalKey)) {
                                    sendRealTimeNotification(signal.symbol, signal.direction.name, signal.entryPrice)
                                    notifiedSignals.add(signalKey)
                                    
                                    if (notifiedSignals.size > 200) {
                                        notifiedSignals.clear()
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.w("DestinedFXViewModel", "Surveillance refresh for $symbol will retry.")
                        }
                        delay(3000L)
                    }
                    
                    backgroundScanStatus.value = "App-session scan cycle complete; monitoring continues while this process is active."
                } catch (e: Exception) {
                    Log.e("DestinedFXViewModel", "Background scanner will retry on its next cycle.")
                    backgroundScanStatus.value = "Surveillance paused: retrying quietly..."
                }
                delay(300_000L)
            }
        }
    }

    fun sendRealTimeNotification(symbol: String, positionType: String, entryPrice: Double) {
        val strategyName = activeStrategy.value
        val label = "💡 *DestinedFX Alpha Setup* 💡\n" +
                "Strategy: $strategyName\n" +
                "Mitigated Asset: $symbol\n" +
                "Action Triggered: $positionType\n" +
                "Optimal Value: ${String.format("%.5f", entryPrice)}\n" +
                "Safety Check: Pass ✅"
        
        com.example.autobot.AutoBotRuntime.post(
            NotificationCategory.SIGNALS,
            NotificationTone.INFO,
            "Analyzer signal: $symbol $positionType",
            "Entry ${String.format(Locale.US, "%.5f", entryPrice)} · Strategy $strategyName",
            NotificationTarget.ANALYZER,
        )
        viewModelScope.launch {
            if (telegramNotificationsEnabled.value) {
                Log.d("DestinedFX_Notification", "[TELEGRAM GATEWAY] Routing message safely.")
                notificationService.sendTelegramMessage(telegramBotToken.value, telegramChatId.value, label)
            }
        }
    }

    private suspend fun generateAlgorithmicReport(
        symbol: String,
        timeframe: String,
        currentPrice: Double,
        priceSource: String,
        priceTimeAgo: String,
        strategy: String,
        smcData: com.example.domain.model.MarketAnalysisResult?,
        candlesContext: String
    ): String {
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val signal = app.signalGenerationUseCase.generateSignal(symbol, timeframe, strategy)
            
            buildString {
                appendLine("## Algorithmic Market Structure Analysis Matrix")
                appendLine("- **Symbol:** $symbol")
                appendLine("- **Timeframe:** $timeframe")
                appendLine("- **Spot Price:** $currentPrice ($priceSource, $priceTimeAgo)")
                appendLine("- **Active Strategy:** $strategy")
                appendLine()
                appendLine("### Executive Summary")
                appendLine("- **Direction Bias:** ${signal.direction}")
                appendLine("- **Confluence Score:** ${signal.confidenceScore}/100")
                appendLine("- **Signal State:** ${signal.signalState}")
                appendLine("- **Executable:** ${signal.executable}")
                appendLine()
                appendLine("### Trade Coordinates & Risk")
                appendLine("- **Entry Price:** ${signal.entryPrice}")
                appendLine("- **Stop Loss (SL):** ${signal.stopLoss}")
                appendLine("- **Take Profit (TP):** ${signal.takeProfit}")
                appendLine("- **Nearest High-Yield Zone:** ${signal.nearestHighYieldZone}")
                appendLine("- **Spread:** ${signal.spreadText}")
                appendLine()
                appendLine("### Rationale & Rules")
                appendLine(signal.rationale)
                if (signal.blockReasons.isNotEmpty()) {
                    appendLine()
                    appendLine("### Blockers / Invalidation Reasons")
                    signal.blockReasons.forEach { appendLine("- $it") }
                }
            }
        }
    }

    private fun closeTradeAutomated(trade: TradeEntity, status: String, pips: Int, pl: Double) {
        viewModelScope.launch {
            repository.updateTrade(
                trade.copy(
                    status = status,
                    pipsProfit = pips,
                    plAmount = pl
                )
            )
        }
    }

    fun executeTrade(
        symbol: String,
        positionType: String,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit: Double,
        rationale: String,
        lotSize: Double = 0.01
    ) {
        viewModelScope.launch {
            try {
                if (app.brokerManager.selectedBrokerType.value == com.example.data.broker.BrokerType.MT5) {
                    throw IllegalStateException("Direct MT5 orders are disabled; use the managed terminal EA control.")
                }
                val direction = if (positionType.equals("Long", true) || positionType.equals("BUY", true)) 
                    com.example.domain.model.SignalDirection.LONG else com.example.domain.model.SignalDirection.SHORT
                
                if (!entryPrice.isFinite() || entryPrice <= 0.0) throw IllegalArgumentException("A valid current entry quote is required; no fallback price is used.")
                val actualEntry = entryPrice

                val signal = com.example.domain.model.TradeSignal(
                    id = UUID.randomUUID().toString(),
                    symbol = symbol,
                    timeframe = "60",
                    direction = direction,
                    entryPrice = actualEntry,
                    stopLoss = stopLoss,
                    takeProfit = takeProfit,
                    confidenceScore = 90,
                    rationale = rationale,
                    timestamp = System.currentTimeMillis(),
                    nearestHighYieldZone = "",
                    profitZones = emptyList()
                )
                
                app.tradeUseCase.executeTrade(signal)
                
                withContext(Dispatchers.Main) {
                    speakText("Order request returned; fill confirmation is not available here.")
                    actionAlertMessage.value = "Order request returned for $symbol $positionType; broker fill is not confirmed by this result. Verify the terminal order and deal history."
                }

            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    speakText("Trade request outcome is not confirmed. Check broker order history before another attempt.")
                    actionAlertMessage.value = "The trade request outcome is not confirmed. Check broker order history before sending another request."
                }
            }
        }
    }

    suspend fun sendTestNotification(): String {
        val label = "🔔 *DestinedFX Gateway Validation* 🔔\n" +
                "This is a test notification payload to verify WhatsApp and Telegram routing channels.\n" +
                "Status: Active and Secure ✅"

        val localDelivered = com.example.autobot.AutoBotRuntime.post(
            NotificationCategory.SYSTEM,
            NotificationTone.INFO,
            "Test notification",
            "DestinedFX notifications are working on this phone.",
            NotificationTarget.BOT,
        )
        val lines = mutableListOf(
            if (localDelivered) "Phone notification delivered"
            else "Phone notification BLOCKED: allow notifications for DestinedFX in Android settings"
        )
        if (telegramNotificationEnabled.value) {
            Log.d("DestinedFX_Notification", "Sending test to Telegram...")
            val result = notificationService.sendTelegramMessageDetailed(
                telegramBotToken.value, telegramChatId.value, label,
            )
            lines += if (result.ok) "Telegram delivered"
            else "Telegram FAILED: ${result.detail ?: "unknown error"}"
        }
        if (whatsappNotificationEnabled.value) {
            Log.d("DestinedFX_Notification", "Sending test to WhatsApp...")
            val result = notificationService.sendWhatsAppMessageDetailed(
                whatsappApiKey.value, whatsappPhoneNumber.value, label,
            )
            lines += if (result.ok) "WhatsApp delivered"
            else "WhatsApp FAILED: ${result.detail ?: "unknown error"}"
        }
        if (!telegramNotificationEnabled.value && !whatsappNotificationEnabled.value) {
            lines += "Telegram/WhatsApp are not enabled"
        }
        return lines.joinToString(" · ")
    }

    fun connectToMT5Credentials(
        login: String,
        password: String,
        server: String,
        investorPassword: String = "",
        savePassword: Boolean = false,
        balance: Double? = null,
        accountType: String = "Demo",
        leverage: Int = 500,
        currency: String = "USD",
        onResult: (Boolean, String?) -> Unit
    ) {
        val message = if (isPreview) "Broker login is disabled in preview mode." else
            "Direct MT5 login is disabled. Use Trade → Managed MT5; credentials are accepted only through the configured HTTPS bridge."
        onResult(false, message)
    }

    fun reconnectMT5Session(onResult: (Boolean, String?) -> Unit) {
        onResult(false, "The old MT5 login is closed. Use the Trade login and verify a fresh terminal heartbeat.")
    }
    fun selectBroker(type: com.example.data.broker.BrokerType) {
        if (isPreview) return
        // The loop keeps a reference to its selected gateway; stop it before changing routes.
        app.autonomousBotEngine.stopBot()
        _botActive.value = false
        app.brokerManager.selectBroker(type)
    }

    val activeBrokerType: StateFlow<com.example.data.broker.BrokerType> =
        if (isPreview) MutableStateFlow(com.example.data.broker.BrokerType.DERIV) else app.brokerManager.selectedBrokerType

    val activeBrokerGateway: StateFlow<com.example.data.broker.BrokerGateway> =
        app.brokerManager.activeBroker

    fun getMT5Login(): String = if (isPreview) "" else app.secretsManager.getMT5Login()
    fun getMT5Password(): String = "••••••••"
    fun getMT5BrokerServer(): String = if (isPreview) "" else app.secretsManager.getMT5BrokerServer()
    fun getMT5InvestorPassword(): String = "••••••••"
    fun getTelegramAppName(): String = if (isPreview) "" else app.secretsManager.getTelegramAppName()
    fun getTelegramApiId(): String = if (isPreview) "" else app.secretsManager.getTelegramApiId()
    fun getTelegramApiHash(): String = if (isPreview) "" else app.secretsManager.getTelegramApiHash()
    fun getTelegramLastMessageAtMs(): Long = if (isPreview) 0L else app.secretsManager.getTelegramLastMessageAtMs()
    fun getTelegramBotToken(): String = if (isPreview) "" else app.secretsManager.getTelegramToken()
    fun getTelegramChatId(): String = if (isPreview) "" else app.secretsManager.getTelegramChatId()
    fun hasLiveBrokerKeys(): Boolean = if (isPreview) false else {
        try {
            app.secretsManager.getMT5Login().isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun exportPdfDossier(info: DynamicAnalysisInfo) {
        viewModelScope.launch(Dispatchers.IO) {
            RealAnalysisExporter.exportPdf(getApplication(), info, selectedTimeframe.value, selectedStrategyId.value)
        }
    }

    fun exportImageSnapshot(info: DynamicAnalysisInfo) {
        viewModelScope.launch(Dispatchers.IO) {
            RealAnalysisExporter.exportPng(getApplication(), info, selectedTimeframe.value, selectedStrategyId.value)
        }
    }
}

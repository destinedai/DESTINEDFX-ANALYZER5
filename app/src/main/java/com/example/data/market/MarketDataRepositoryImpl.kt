package com.example.data.market

import android.util.Log
import com.example.domain.model.Candle
import com.example.domain.model.MarketTicker
import com.example.domain.model.Tick
import com.destinedfx.core.marketdata.ExponentialBackoff
import com.example.domain.repository.MarketDataRepository
import com.example.security.SecretsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Legacy Deriv symbol aliases; live Analyzer quotes and candles use Biquote.
 */
internal fun buildDerivCanonicalSymbolMap(
    symbols: List<String> = SymbolRegistry.getBackgroundSymbols()
): Map<String, String> =
    symbols.asSequence()
        .mapNotNull { canonical ->
            com.destinedfx.core.broker.DerivInstrumentResolver.resolve(canonical)?.let { it to canonical }
        }
        .toMap()

/**
 * A tiny quote lookup (for example, 2 bars to display a reference price) must never satisfy
 * a later multi-hundred-bar analysis request through the symbol/timeframe cache.
 * 60 closed bars is the minimum useful cache size for the deterministic analysis pipeline.
 */
internal fun shouldReuseCandleCache(cachedCount: Int, requestedCount: Int, minimumUsefulCandles: Int = 60): Boolean {
    if (cachedCount <= 0 || requestedCount <= 0 || minimumUsefulCandles <= 0) return false
    return cachedCount >= minOf(requestedCount, minimumUsefulCandles)
}

internal fun candleSourceKey(symbol: String, timeframe: String): String = "$symbol-${timeframe.trim().uppercase()}"

/** Never merge quote snapshots from one venue into candle history fetched from another venue. */
internal fun canMergeQuoteIntoCandle(candleSource: String, quoteSource: String): Boolean {
    val candle = candleSource.trim().uppercase(java.util.Locale.ROOT)
    val quote = quoteSource.trim().uppercase(java.util.Locale.ROOT)
    if (candle.isBlank() || quote.isBlank()) return false
    return when {
        candle == "BIQUOTE" -> quote == "BIQUOTE"
        candle.startsWith("DERIV") -> quote.contains("DERIV")
        candle.startsWith("OANDA") -> quote.contains("OANDA")
        else -> false
    }
}

/** Explicit-feed detector; analysis and live quotes use the anonymous public market-data feed. */
internal fun isExplicitDerivPublicSource(source: String): Boolean =
    source.trim().uppercase(java.util.Locale.ROOT) == "DERIV_PUBLIC"

/** Reject stale, zero, or future-dated feed timestamps instead of counting a negative age as fresh. */
internal fun isTimestampFresh(timestampMs: Long, nowMs: Long, maxAgeMillis: Long): Boolean {
    if (timestampMs <= 0L || nowMs <= 0L || maxAgeMillis <= 0L) return false
    // Reject every future timestamp before subtraction; only a non-negative age is fresh.
    if (timestampMs > nowMs) return false
    return nowMs - timestampMs < maxAgeMillis
}

/** Keep the last accepted provider quote when a refresh candidate is rejected. */
internal fun canonicalTickerAfterRefresh(
    existing: MarketTicker?,
    fetched: MarketTicker?,
    accepted: Boolean
): MarketTicker? = if (accepted) fetched else existing

class MarketDataRepositoryImpl(
    private val secrets: SecretsManager,
    private val derivMarketDataGateway: com.example.data.deriv.DerivMarketDataGateway? = null,
    private val clock: () -> Long = System::currentTimeMillis
) : MarketDataRepository {

    companion object {
        private const val TAG = "MarketDataRepo"
    }

    private val biquoteService = com.example.data.market.BiquoteService(
        bridgeBaseUrl = runCatching {
            secrets.getManagedMT5ServiceUrl().trim().ifBlank {
                com.example.BuildConfig.MT5_MANAGED_SERVICE_URL
                    .takeUnless { it.isBlank() || it == "__CONFIGURATION_REQUIRED__" }.orEmpty()
            }
        }.getOrDefault("")
    )

    private fun canonicalBiquoteSymbol(symbol: String): String {
        val code = runCatching { com.example.data.market.BiquoteService.normalizeSymbol(symbol) }.getOrDefault(symbol)
        return SymbolRegistry.getBackgroundSymbols().firstOrNull {
            runCatching { com.example.data.market.BiquoteService.normalizeSymbol(it) }.getOrNull() == code
        } ?: symbol
    }

    private fun toBiquoteTicker(requestedSymbol: String, quote: com.example.data.market.BiquoteTick): MarketTicker {
        val closed = quote.marketState.equals("closed", true)
        val receivedAt = clock()
        return MarketTicker(
            symbol = canonicalBiquoteSymbol(requestedSymbol),
            price = quote.mid,
            changePercent = quote.dayDiffPercent ?: 0.0,
            high = quote.high ?: quote.mid,
            low = quote.low ?: quote.mid,
            spread = quote.spread,
            bias = quote.direction,
            confidence = 0,
            // Freshness in the app uses the local receive clock. The provider timestamp
            // remains available on BiquoteTick for provenance, but must not be compared with
            // the phone clock because server clock skew can demote a healthy live quote.
            lastUpdateMillis = receivedAt,
            isLive = quote.isLive(receivedAt),
            source = "BIQUOTE",
            bid = quote.bid,
            ask = quote.ask,
            hasRealSpread = true,
            kind = when { closed -> "POLLED_LAST"; quote.stale -> "STALE"; else -> "STREAM" },
            hasVerifiedChange = quote.dayDiffPercent != null,
            marketState = quote.marketState
        )
    }





    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.e(TAG, "Uncaught in repository scope: ${e.javaClass.simpleName}") })
    private data class CachedCandles(val candles: List<Candle>, val timestamp: Long)
    private val candleCache = mutableMapOf<String, CachedCandles>()
    private val dataSourceMap = mutableMapOf<String, String>()
    private val _candleSources = ConcurrentHashMap<String, String>()
    private val _candleRetrievedAtMs = ConcurrentHashMap<String, Long>()
    // Keep legacy symbol aliases separate from the Biquote quote and candle paths.
    override val candleSources: Map<String, String> get() = _candleSources
    override val candleRetrievedAtMs: Map<String, Long> get() = _candleRetrievedAtMs

    private val _tickers = MutableStateFlow<Map<String, MarketTicker>>(emptyMap())
    override val tickerFlow: StateFlow<Map<String, MarketTicker>> = _tickers.asStateFlow()
    private val _quoteDiagnostics = MutableStateFlow<Map<String, String>>(emptyMap())
    override val quoteDiagnostics: StateFlow<Map<String, String>> = _quoteDiagnostics.asStateFlow()
    override val selectedApiSource = MutableStateFlow("BIQUOTE")

    private val activeSource = ConcurrentHashMap<String, String>()
    private val lastSourceLog = ConcurrentHashMap<String, Long>()




    private val _candleFetchErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    override val candleFetchErrors: StateFlow<Map<String, String>> = _candleFetchErrors.asStateFlow()

    fun getCandleError(symbol: String, timeframe: String): String? = _candleFetchErrors.value["$symbol-$timeframe"]

    init {
        startLivePolling()
        startLiveStreams()
        
        // Expired streams remain visibly stale; they are never relabelled as fresh polled quotes.
        scope.launch {
            while (true) {
                delay(1000L)
                val now = clock()
                _tickers.update { current ->
                    current.mapValues { (sym, ticker) ->
                        if (ticker.kind == "STREAM" && !isTimestampFresh(ticker.lastUpdateMillis, now, 5_000L)) {
                            ticker.copy(kind = "STALE", isLive = false)
                        } else {
                            ticker
                        }
                    }
                }
            }
        }
    }

    /**
     * Cancels polling and streaming workers if dependency initialization fails after construction.
     * MyApplication calls this before exposing a retry path to avoid orphaned network loops.
     */
    fun close() {
        scope.cancel()
        derivMarketDataGateway?.disconnect()
    }

    private fun getTtlForTimeframe(timeframe: String): Long {
        val tf = com.destinedfx.core.marketdata.Timeframe.parse(timeframe) ?: return 300_000L
        return when (tf) {
            com.destinedfx.core.marketdata.Timeframe.M1, 
            com.destinedfx.core.marketdata.Timeframe.M5, 
            com.destinedfx.core.marketdata.Timeframe.M15, 
            com.destinedfx.core.marketdata.Timeframe.M30, 
            com.destinedfx.core.marketdata.Timeframe.H1 -> 30_000L
            com.destinedfx.core.marketdata.Timeframe.H4 -> 60_000L
            com.destinedfx.core.marketdata.Timeframe.D1, 
            com.destinedfx.core.marketdata.Timeframe.W1 -> 300_000L
        }
    }

    private suspend fun fetchBiquoteTicker(sym: String): MarketTicker? {
        val normalized = runCatching { com.example.data.market.BiquoteService.normalizeSymbol(sym) }.getOrNull()
            ?: return null
        val quote = biquoteService.getLatest(normalized) ?: return null
        if (quote.bid <= 0.0 || quote.ask <= 0.0 || quote.mid <= 0.0) return null
        return toBiquoteTicker(sym, quote)
    }

    private fun toQuoteView(t: MarketTicker) = com.destinedfx.core.marketdata.QuoteView(
        symbol = t.symbol,
        price = t.price,
        bid = t.bid,
        ask = t.ask,
        source = t.source,
        kind = t.kind,
        lastUpdateMillis = t.lastUpdateMillis,
        hasRealSpread = t.hasRealSpread
    )

    override fun updateLiveQuoteFromFeed(symbol: String, price: Double) {
        // Unverified chart values are display-only and cannot enter the canonical
        // quote flow. Verified adapters must submit a fully formed provider quote
        // through the normal arbiter path instead of this legacy scalar API.
    }

    private fun shouldUpdateTicker(symbol: String, newTicker: MarketTicker): Boolean {
        if (classifyQuoteFreshness(newTicker, clock()) != QuoteFreshness.LIVE) {
            Log.d(TAG, "Rejecting non-fresh quote for $symbol source=${newTicker.source} kind=${newTicker.kind}")
            return false
        }
        val existing = _tickers.value[symbol]?.let { toQuoteView(it) }
        val incoming = toQuoteView(newTicker)
        val active = activeSource[symbol]
        val lastUpdate = lastSourceUpdate[symbol] ?: 0L
        val decision = com.destinedfx.core.marketdata.QuoteArbiter.accept(
            existing, incoming, active, lastUpdate, 2_500L, clock()
        )
        
        return when (decision) {
            is com.destinedfx.core.marketdata.Decision.Accept -> {
                // Anchor the arbiter to the first accepted source. A genuine stream may
                // take over from polling; subsequent polls then respect stream freshness.
                if (active == null || active == newTicker.source || newTicker.kind == "STREAM") {
                    if (active != null && active != newTicker.source) {
                        Log.i(TAG, "Switching active source for $symbol to ${newTicker.source}")
                    }
                    activeSource[symbol] = newTicker.source
                    lastSourceUpdate[symbol] = clock()
                }
                true
            }
            is com.destinedfx.core.marketdata.Decision.SwitchSource -> {
                Log.i(TAG, "Switching active source for $symbol: ${decision.reason}")
                activeSource[symbol] = newTicker.source
                lastSourceUpdate[symbol] = clock()
                true
            }
            is com.destinedfx.core.marketdata.Decision.Reject -> {
                // Reject is authoritative. Never accept a malformed, stale, or wrong-source
                // quote merely because its timestamp is newer than the currently displayed one.
                Log.d(TAG, "Rejecting ticker for $symbol: ${decision.reason}")
                false
            }
        }
    }

    private val lastSourceUpdate = ConcurrentHashMap<String, Long>()

    private fun startLiveStreams() {
        // Read-only stream for market prices; no MT5 terminal session is queried.
        scope.launch {
            biquoteService.connectTickHub(com.example.data.market.BiquoteService.DEFAULT_SYMBOLS) { quote ->
                val symbol = canonicalBiquoteSymbol(quote.symbol)
                val ticker = toBiquoteTicker(symbol, quote)
                if (ticker.price > 0.0 && shouldUpdateTicker(symbol, ticker)) {
                    _tickers.update { current -> current + (symbol to ticker) }
                    _quoteDiagnostics.update { current -> current - symbol }
                }
            }.join()
        }
    }

    private suspend fun pollAllSymbolsParallel() {
        // One repeated-symbol batch request, never one HTTP request per watchlist symbol.
        val requested = com.example.data.market.BiquoteService.DEFAULT_SYMBOLS
        val rows = biquoteService.getLatest(requested)
        rows.forEach { quote ->
            val symbol = canonicalBiquoteSymbol(quote.symbol)
            val ticker = toBiquoteTicker(symbol, quote)
            if (ticker.price > 0.0 && shouldUpdateTicker(symbol, ticker)) {
                _tickers.update { current -> current + (symbol to ticker) }
                _quoteDiagnostics.update { current -> current - symbol }
            }
        }
    }

    override suspend fun refreshSymbol(symbol: String): MarketTicker? {
        val ticker = fetchBiquoteTicker(symbol) ?: return _tickers.value[symbol]
        val accepted = ticker.price > 0.0 && shouldUpdateTicker(symbol, ticker)
        if (accepted) {
            _tickers.update { current -> current + (symbol to ticker) }
            _quoteDiagnostics.update { current -> current - symbol }
        }
        return canonicalTickerAfterRefresh(_tickers.value[symbol], ticker, accepted)
    }

    private fun startLivePolling() {
        scope.launch {
            resilientPollingLoop(
                intervalMs = 1_000L,
                onError = { error -> Log.w(TAG, "Live polling pass failed: ${error.javaClass.simpleName}") },
                poll = { pollAllSymbolsParallel() }
            )
        }
    }

    private fun aggregateDailyCandlesToWeekly(source: List<Candle>): List<Candle> {
        val dayMs = 86_400_000L
        val weekMs = dayMs * 7L
        // 1970-01-05 was a Monday. Group real daily bars by Monday 00:00 UTC.
        val mondayOffsetMs = dayMs * 4L
        return source.filter { it.timestamp > 0L }
            .sortedBy { it.timestamp }
            .groupBy { Math.floorDiv(it.timestamp - mondayOffsetMs, weekMs) }
            .toSortedMap()
            .map { (weekIndex, bars) ->
                val ordered = bars.sortedBy { it.timestamp }
                val first = ordered.first()
                val last = ordered.last()
                Candle(
                    timestamp = weekIndex * weekMs + mondayOffsetMs,
                    open = first.open,
                    high = ordered.maxOf { it.high },
                    low = ordered.minOf { it.low },
                    close = last.close,
                    volume = ordered.sumOf { it.volume },
                    complete = ordered.all { it.complete }
                )
            }
    }

    private fun currentCandleOpenFor(nowMs: Long, timeframe: com.destinedfx.core.marketdata.Timeframe): Long {
        if (timeframe == com.destinedfx.core.marketdata.Timeframe.W1) {
            val weekMs = 7L * 86_400_000L
            val mondayOffsetMs = 4L * 86_400_000L
            return Math.floorDiv(nowMs - mondayOffsetMs, weekMs) * weekMs + mondayOffsetMs
        }
        return (nowMs / timeframe.millis) * timeframe.millis
    }

    override suspend fun getCandles(symbol: String, timeframe: String, count: Int): List<Candle> = withContext(Dispatchers.IO) {
        val key = candleSourceKey(symbol, timeframe)
        val candles = try {
            biquoteService.getCandles(symbol, timeframe, count)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }.map { row ->
            Candle(
                row.openTimeMs, row.open, row.high, row.low, row.close,
                row.volume, complete = row.complete
            )
        }.takeLast(count.coerceAtLeast(0))

        if (candles.isNotEmpty()) {
            val retrievedAt = clock()
            candleCache[key] = CachedCandles(candles, retrievedAt)
            dataSourceMap[key] = "BIQUOTE"
            _candleSources[key] = "BIQUOTE"
            _candleRetrievedAtMs[key] = retrievedAt
            _candleFetchErrors.update { it - key }
            return@withContext candles
        }

        val cached = candleCache[key]
        if (cached != null && cached.candles.isNotEmpty()) {
            return@withContext cached.candles.takeLast(count.coerceAtLeast(0))
        }
        _candleFetchErrors.update { it + (key to "No candle history is available right now.") }
        emptyList()
    }

    override suspend fun getLatestTick(symbol: String): Tick? = withContext(Dispatchers.IO) {
        val ticker = _tickers.value[symbol]
        if (ticker != null && ticker.price.isFinite() && ticker.price > 0.0 && ticker.lastUpdateMillis > 0L) {
            Tick(ticker.lastUpdateMillis, ticker.price, ticker.spread)
        } else {
            null
        }
    }

    override fun isFresh(symbol: String, maxAgeMillis: Long): Boolean {
        val ticker = _tickers.value[symbol] ?: return false
        return classifyQuoteFreshness(
            ticker, clock(), streamMaxAgeMs = minOf(maxAgeMillis, 5_000L),
            polledMaxAgeMs = minOf(maxAgeMillis, 15_000L)
        ) == QuoteFreshness.LIVE
    }

    fun getDataSource(symbol: String, timeframe: String): String {
        return dataSourceMap[candleSourceKey(symbol, timeframe)]
            ?: "UNAVAILABLE • No validated OHLC source is cached for $symbol $timeframe"
    }
}

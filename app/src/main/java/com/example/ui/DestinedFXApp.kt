package com.example.ui

import androidx.compose.animation.animateColorAsState

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.destinedfx.core.analysis.SignalState
import com.destinedfx.core.instrument.SpecRegistry
import com.destinedfx.core.strategy.StrategyRegistry
import com.example.ui.chart.TradingChartContainer
import com.example.ui.export.AnalysisExportSelectionDialog
import com.example.ui.workstations.CalendarTab
import com.example.ui.workstations.BotWorkstationTab
import com.example.ui.DestinedFXScreen
import com.example.ui.components.*
import com.example.ui.theme.*
import kotlinx.coroutines.delay
import java.util.Locale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import com.example.R
import com.example.BuildConfig
import com.example.MyApplication
import com.example.autobot.AutoBotRuntime
import com.example.ui.autobot.NotificationBell
import com.example.ui.autobot.NotificationSheet
import com.destinedfx.core.autobot.NotificationTarget

@Composable
fun DestinedFXApp(viewModel: DestinedFXViewModel) {
    SilentBridgeBootstrap(viewModel) {
        DestinedFXAppContent(viewModel)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DestinedFXAppContent(viewModel: DestinedFXViewModel) {

    val initStatus by viewModel.initStatus.collectAsStateWithLifecycle()

    if (initStatus !is MyApplication.InitState.Ready) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val isAppLocked by viewModel.isAppLocked.collectAsStateWithLifecycle()

    val selectedScreen by viewModel.selectedScreen.collectAsStateWithLifecycle()
    // Telegram account-picker link: route to the Bot tab; the Bot login
    // screen consumes the pending selection and prefills broker/mode/server.
    // Not cleared here, so a locked app still applies it after unlock.
    val pendingAccountSelection by viewModel.pendingAccountSelection.collectAsStateWithLifecycle()
    LaunchedEffect(pendingAccountSelection) {
        if (pendingAccountSelection != null) viewModel.selectScreen(DestinedFXScreen.Bot)
    }
    val activeSymbol by viewModel.selectedTicker.collectAsStateWithLifecycle()
    val selectedTimeframe by viewModel.selectedTimeframe.collectAsStateWithLifecycle()



    // 2. Only show BiometricLockScreen if the user explicitly engaged the lock manually
    if (isAppLocked) {
        BiometricLockScreen(
            viewModel = viewModel,
            onUnlocked = { viewModel.unlockApp() }
        )
        return
    }

    var showExportDialog by remember { mutableStateOf(false) }
    var showBotSettings by remember { mutableStateOf(false) }
    // Bumped after a settings logout so the Bot screen remounts with no
    // latched session, exactly as after ACCOUNT > LOGOUT.
    var botSessionEpoch by remember { mutableStateOf(0) }
    val botSnapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val pendingNotificationTarget by AutoBotRuntime.pendingTarget.collectAsStateWithLifecycle()
    LaunchedEffect(pendingNotificationTarget) {
        val target = pendingNotificationTarget ?: return@LaunchedEffect
        when (target) {
            NotificationTarget.ANALYZER -> viewModel.selectScreen(DestinedFXScreen.Analyzer)
            NotificationTarget.BOT -> viewModel.selectScreen(DestinedFXScreen.Bot)
            NotificationTarget.TRADE_REVIEW -> viewModel.selectScreen(DestinedFXScreen.TradeReview)
            NotificationTarget.SETTINGS -> {
                viewModel.selectScreen(DestinedFXScreen.Bot)
                showBotSettings = true
            }
        }
        AutoBotRuntime.pendingTarget.value = null
    }
    val botBroker by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val botMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    val dynamicAnalysis by viewModel.currentDynamicAnalysis.collectAsStateWithLifecycle()
    val tickers by viewModel.tickers.collectAsStateWithLifecycle()
    val marketDataStatus by viewModel.marketDataStatus.collectAsStateWithLifecycle()
    val currentTicker = tickers[activeSymbol]
    val hasFreshQuote = currentTicker?.let { it.isLive && it.price.isFinite() && it.price > 0.0 } == true &&
        viewModel.isDataFresh(activeSymbol)
    val headerPrice = currentTicker?.price?.takeIf { it.isFinite() && it > 0.0 && hasFreshQuote }
    val priceChange = currentTicker?.takeIf { it.hasVerifiedChange }?.changePercent
    val candlesAvailable = marketDataStatus.startsWith("READY", ignoreCase = true) ||
        marketDataStatus.startsWith("LIVE DATA", ignoreCase = true)
    val feedStatusColor = when {
        hasFreshQuote -> ProfitGreen
        (marketDataStatus.startsWith("UNAVAILABLE", ignoreCase = true) ||
            marketDataStatus.startsWith("NO LIVE CANDLES", ignoreCase = true) ||
            marketDataStatus.startsWith("NO VERIFIED LIVE DATA", ignoreCase = true) ||
            marketDataStatus.startsWith("ANALYSIS BLOCKED", ignoreCase = true)) -> LossRed
        else -> WarningAmber
    }
    val feedStatusLabel = when {
        hasFreshQuote -> "Live"
        else -> "Waiting for live feed"
    }
    val cdaHeader = when (selectedScreen) {
        DestinedFXScreen.Analyzer -> "ANALYZER"
        DestinedFXScreen.Bot -> "BOT"
        DestinedFXScreen.TradeReview -> "TRADE REVIEW"
        else -> ""
    }

    Scaffold(
        containerColor = DarkBackground,
        topBar = {
            Surface(
                color = DarkSurface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape)
                                .background(if (selectedScreen == DestinedFXScreen.Bot || hasFreshQuote) ProfitGreen else WarningAmber)
                                .testTag("feed_status_dot")
                        )
                        // MT5-style header: pair name and timeframe only.
                        Text(
                            text = cdaHeader.ifBlank { activeSymbol },
                            fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextPrimary,
                            modifier = Modifier.testTag("workspace_header_title")
                        )
                        if (cdaHeader.isBlank()) {
                            Text(
                                text = selectedTimeframe,
                                fontSize = 13.sp, fontWeight = FontWeight.Bold, color = ElectricCyan,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        if (!hasFreshQuote && selectedScreen != DestinedFXScreen.Bot) {
                            Text(
                                text = tr("Connecting...", "Connexion...", "Conectando..."),
                                fontSize = 11.sp, color = WarningAmber,
                                modifier = Modifier.testTag("market_feed_status")
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (selectedScreen == DestinedFXScreen.Bot) {
                            IconButton(
                                onClick = { showBotSettings = true },
                                modifier = Modifier.testTag("bot_settings_gear"),
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = "Bot settings", tint = TextSecondary)
                            }
                        }
                        LanguageButton()
                    }
                }
            }
        },
        bottomBar = {
            DestinedFXBottomBar(
                selectedScreen = selectedScreen.takeIf { it in DestinedFXScreen.primaryScreens },
                onSelect = { viewModel.selectScreen(it) },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LaunchedEffect(selectedScreen) {
                    val startedAt = viewModel.tabSwitchStartedAt
                    if (startedAt > 0L) {
                        androidx.compose.runtime.withFrameNanos { }
                        viewModel.tabSwitchStartedAt = 0L
                        com.example.autobot.AutoBotRuntime.timing(
                            "Tab switch to ${selectedScreen.title}",
                            android.os.SystemClock.uptimeMillis() - startedAt,
                            com.example.autobot.AutoBotRuntime.TAB_BUDGET_MS,
                        )
                    }
                }
                when (selectedScreen) {
                    DestinedFXScreen.Quotes -> QuotesTab(viewModel, onOpenLogin = { viewModel.selectScreen(DestinedFXScreen.Bot) })
                    DestinedFXScreen.Charts -> SimplifiedAnalyzerTab(viewModel, onExportAnalysis = { showExportDialog = true }, onOpenLogin = { viewModel.selectScreen(DestinedFXScreen.Bot) })
                    DestinedFXScreen.Analyzer -> SimplifiedAnalyzerTab(viewModel, onExportAnalysis = { showExportDialog = true }, onOpenLogin = { viewModel.selectScreen(DestinedFXScreen.Bot) })
                    DestinedFXScreen.ImageAnalyzer -> ChartImageAnalyzerTab(viewModel)
                    DestinedFXScreen.Strategies -> StrategiesTab(viewModel)
                    DestinedFXScreen.Calendar -> CalendarTab(viewModel)
                    DestinedFXScreen.Bot -> key(botSessionEpoch) { SimplifiedBotWorkstation(viewModel) }
                    DestinedFXScreen.TradeReview -> TradeReviewTab(viewModel, onOpenLogin = { viewModel.selectScreen(DestinedFXScreen.Bot) })
                    DestinedFXScreen.More -> MoreTab(viewModel)
                    DestinedFXScreen.Chat -> ChatWorkstationTab(viewModel)
                    DestinedFXScreen.Risk -> RiskManagementTab(viewModel)
                    DestinedFXScreen.About -> AboutDisclosureTab(viewModel)
                    DestinedFXScreen.Contact -> ContactWorkstationTab()
                }
            }
        }

        if (showBotSettings) {
            BotSettingsDialog(
                viewModel = viewModel,
                broker = botBroker,
                mode = botMode,
                botRunning = botSnapshot?.state in setOf("RUNNING", "PAUSED"),
                onDismiss = { showBotSettings = false },
                onLogout = {
                    // Same logout as ACCOUNT > LOGOUT: revoke the terminal
                    // session and wait for shutdown confirmation. Local
                    // tokens are cleared by revoke() only after the terminal
                    // is confirmed stopped, so a failed logout never orphans
                    // a running terminal or a running Bot.
                    if (viewModel.isPreview) {
                        "Preview only — no MT5 account is signed in."
                    } else {
                        val profile = "${botBroker}_${botMode}"
                        val client = com.example.data.trade.MT5RemoteBridgeClient(
                            viewModel.app.secretsManager, profile,
                            { com.example.security.AppSecurityGuard.authorizeSensitiveAction() },
                            accountMode = botMode, brokerBrand = botBroker,
                            modeArmingPolicy = viewModel.app.modeArmingPolicy,
                            managementIdentityAssertionProvider = { viewModel.issueBridgeIdentityAssertion() },
                        )
                        val error = performBotSettingsLogout(
                            hasPairing = client.hasPairing(),
                            clearLiveAuthorization = { client.clearLiveAuthorization() },
                            revoke = { client.revoke() },
                            clearMonitor = { viewModel.clearManagedMt5BridgeMonitor() },
                        )
                        if (error == null) {
                            showBotSettings = false
                            botSessionEpoch++
                            viewModel.selectScreen(DestinedFXScreen.Bot)
                        }
                        error
                    }
                },
            )
        }

        val currentAnalysis = dynamicAnalysis
        if (showExportDialog) {
            val exportAnalysis = currentAnalysis ?: DynamicAnalysisInfo(
                symbol = activeSymbol, direction = "WAIT", signalState = "DATA_UNAVAILABLE",
                blockReasons = listOf("No completed analysis is available yet. No prices are invented for this report.")
            )
            AnalysisExportSelectionDialog(
                analysis = exportAnalysis,
                onDismiss = { showExportDialog = false },
                onExportPdf = {
                    viewModel.exportPdfDossier(exportAnalysis)
                    showExportDialog = false
                },
                onExportImage = {
                    viewModel.exportImageSnapshot(exportAnalysis)
                    showExportDialog = false
                },
                isExporting = false
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SignalsAndChartTab(viewModel: DestinedFXViewModel, onExportAnalysis: () -> Unit = {}) {
    val activeSymbol by viewModel.selectedTicker.collectAsStateWithLifecycle()
    val selectedTimeframe by viewModel.selectedTimeframe.collectAsStateWithLifecycle()
    val tickers by viewModel.tickers.collectAsStateWithLifecycle()
    val quoteDiagnostics by viewModel.quoteDiagnostics.collectAsStateWithLifecycle()
    val analysis by viewModel.currentDynamicAnalysis.collectAsStateWithLifecycle()
    val isScanning by viewModel.isSignalScanning.collectAsStateWithLifecycle()
    val scanStage by viewModel.scanProgressStage.collectAsStateWithLifecycle()
    val selectedStrategyId by viewModel.selectedStrategyId.collectAsStateWithLifecycle()
    val selectedMtfTimeframes by viewModel.selectedMtfTimeframes.collectAsStateWithLifecycle()
    val marketDataStatus by viewModel.marketDataStatus.collectAsStateWithLifecycle()
    val ticker = tickers[activeSymbol]
    // Group canonical symbols into the same asset families traders expect from the website.
    // Every selection is shared by the embedded chart and deterministic analysis pipeline.
    val symbolGroups = linkedMapOf(
        "FOREX MAJORS" to listOf(
            "EUR/USD", "GBP/USD", "USD/JPY", "USD/CHF", "AUD/USD", "USD/CAD", "NZD/USD"
        ),
        "FOREX MINORS" to listOf(
            "EUR/GBP", "EUR/JPY", "GBP/JPY", "AUD/JPY", "EUR/AUD", "EUR/CAD", "EUR/CHF",
            "GBP/CHF", "GBP/AUD", "GBP/CAD", "CAD/JPY", "CHF/JPY", "USD/TRY", "USD/ZAR",
            "USD/MXN", "USD/SGD", "EUR/TRY", "GBP/NZD"
        ),
        "COMMODITIES" to listOf(
            "XAU/USD", "XAG/USD", "XPT/USD", "XPD/USD", "USOIL", "UKOIL", "NATGAS",
            "WHEAT", "CORN", "SOYBEANS", "COFFEE"
        ),
        "INDICES" to listOf("SPX500", "NAS100", "DJ30", "FTSE100", "DAX40"),
        "CRYPTO" to listOf("BTC/USD", "ETH/USD", "BNB/USD", "SOL/USD", "XRP/USD")
    )
    val allSymbols = symbolGroups.values.flatten().distinct()
    val categories = listOf("ALL MARKETS") + symbolGroups.keys.toList()
    var selectedAssetCategory by remember { mutableStateOf("ALL MARKETS") }
    val symbols = if (selectedAssetCategory == "ALL MARKETS") allSymbols
        else symbolGroups[selectedAssetCategory] ?: allSymbols
    val strategies = StrategyRegistry.allStrategies.filter { it.isImplemented }
    val activeStrategyName = strategies.firstOrNull { it.id == selectedStrategyId }?.name ?: selectedStrategyId
    val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1")
    var chartSymbolMenuExpanded by remember { mutableStateOf(false) }
    var chartTimeframeMenuExpanded by remember { mutableStateOf(false) }
    var strategyMenuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(selectedAssetCategory) {
        if (activeSymbol !in symbols) {
            symbols.firstOrNull()?.let { viewModel.selectTicker(it) }
        }
    }

    // Manual analysis control: Analysis is executed on-demand when the user taps 'RUN LIVE ANALYSIS' below.

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(DarkBackground),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("LIVE ALGORITHMIC ANALYZER", fontSize = 9.sp, color = ElectricCyan,
                        fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                    Text(activeSymbol, fontSize = 23.sp, color = TextPrimary, fontWeight = FontWeight.Black)
                    Text("Chart and rule-based analysis", fontSize = 10.sp, color = TextSecondary)
                }
                SignalBadge(state = analysis?.signalState ?: "WAIT")
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, CardBorder)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("INSTRUMENT", fontSize = 9.sp, fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace, color = TextSecondary)
                        Spacer(Modifier.weight(1f))
                        Text("Selected: $selectedTimeframe", fontSize = 10.sp, color = ElectricCyan,
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("MARKET CATEGORY", fontSize = 9.sp, fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace, color = TextSecondary)
                        Spacer(Modifier.weight(1f))
                        Text("ALL INSTRUMENTS AVAILABLE BELOW", fontSize = 8.sp, color = TextMuted)
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        items(categories) { category ->
                            FilterChip(
                                selected = selectedAssetCategory == category,
                                onClick = { selectedAssetCategory = category },
                                label = { Text(category, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ElectricCyan, selectedLabelColor = DarkBackground,
                                    containerColor = DarkSurfaceVariant, labelColor = TextSecondary
                                ),
                                modifier = Modifier.testTag(
                                    "market_category_" + category.lowercase().replace(" ", "_")
                                )
                            )
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(symbols) { sym ->
                            FilterChip(
                                selected = activeSymbol == sym,
                                onClick = { viewModel.selectTicker(sym) },
                                label = { Text(sym, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ElectricCyan, selectedLabelColor = DarkBackground,
                                    containerColor = DarkSurfaceVariant, labelColor = TextPrimary
                                ),
                                modifier = Modifier.testTag("symbol_chip_$sym")
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("STRATEGY", fontSize = 9.sp, fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace, color = TextSecondary)
                        Spacer(Modifier.weight(1f))
                        Box {
                            TextButton(
                                onClick = { strategyMenuExpanded = true },
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("analyzer_strategy_selector")
                            ) {
                                Text(
                                    activeStrategyName,
                                    fontSize = 10.sp,
                                    color = ElectricCyan,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
                                )
                                Icon(
                                    Icons.Default.ArrowDropDown,
                                    contentDescription = "Select strategy",
                                    tint = ElectricCyan,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = strategyMenuExpanded,
                                onDismissRequest = { strategyMenuExpanded = false }
                            ) {
                                strategies.forEach { strategy ->
                                    DropdownMenuItem(
                                        text = {
                                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(strategy.name, fontWeight = FontWeight.Bold)
                                                Text(
                                                    strategy.rulesSummary,
                                                    fontSize = 10.sp,
                                                    color = TextSecondary,
                                                    maxLines = 2
                                                )
                                            }
                                        },
                                        onClick = {
                                            strategyMenuExpanded = false
                                            viewModel.selectStrategy(strategy.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("TIMEFRAME", fontSize = 9.sp, fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace, color = TextSecondary)
                        Spacer(Modifier.weight(1f))
                        Text("M1 → W1", fontSize = 9.sp, color = TextMuted)
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        items(timeframes) { tf ->
                            FilterChip(
                                selected = selectedTimeframe == tf,
                                onClick = { viewModel.selectTimeframe(tf) },
                                label = { Text(tf, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                                    fontWeight = if (selectedTimeframe == tf) FontWeight.Black else FontWeight.Medium) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ElectricCyan, selectedLabelColor = DarkBackground,
                                    containerColor = DarkSurfaceVariant, labelColor = TextSecondary
                                ),
                                modifier = Modifier.testTag("tf_chip_$tf")
                            )
                        }
                    }
                    GoldGradientButton(
                        onClick = { viewModel.runSignalScan(activeSymbol, selectedTimeframe, selectedMtfTimeframes) },
                        enabled = !isScanning,
                        modifier = Modifier.fillMaxWidth().testTag("analyze_button")
                    ) {
                        if (isScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(17.dp), strokeWidth = 2.dp, color = DarkBackground)
                            Spacer(Modifier.width(9.dp))
                            Text(scanStage.ifBlank { "ANALYZING $activeSymbol..." }, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, maxLines = 1)
                        } else {
                            Icon(Icons.Default.QueryStats, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("RUN LIVE ANALYSIS", fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = { viewModel.refreshMarketData(activeSymbol, selectedTimeframe) },
                        modifier = Modifier.fillMaxWidth().height(40.dp).testTag("refresh_market_data"),
                        border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("REFRESH MARKET DATA", fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    }
                    OutlinedButton(
                        onClick = onExportAnalysis,
                        modifier = Modifier.fillMaxWidth().height(42.dp).testTag("export_analysis_button"),
                        border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.65f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("EXPORT ANALYSIS", fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth().height(470.dp).testTag("tradingview_chart_panel"),
                shape = RoundedCornerShape(12.dp), colors = CardDefaults.cardColors(containerColor = DarkBackground),
                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.45f))) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(modifier = Modifier.fillMaxWidth().background(DarkSurface).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("PRICE CHART",
                                fontSize = 11.sp, color = ElectricCyan, fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                Box {
                                    TextButton(onClick = { chartSymbolMenuExpanded = true }, contentPadding = PaddingValues(0.dp)) {
                                        Text(activeSymbol, fontSize = 10.sp, color = TextPrimary, fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold)
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Select chart symbol",
                                            tint = ElectricCyan, modifier = Modifier.size(17.dp))
                                    }
                                    DropdownMenu(expanded = chartSymbolMenuExpanded, onDismissRequest = { chartSymbolMenuExpanded = false }) {
                                        symbols.forEach { sym ->
                                            DropdownMenuItem(
                                                text = { Text(sym, fontFamily = FontFamily.Monospace) },
                                                onClick = { viewModel.selectTicker(sym); chartSymbolMenuExpanded = false }
                                            )
                                        }
                                    }
                                }
                                Text("•", fontSize = 10.sp, color = TextMuted)
                                Box {
                                    TextButton(onClick = { chartTimeframeMenuExpanded = true }, contentPadding = PaddingValues(0.dp)) {
                                        Text(selectedTimeframe, fontSize = 10.sp, color = ElectricCyan,
                                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Select chart timeframe",
                                            tint = ElectricCyan, modifier = Modifier.size(17.dp))
                                    }
                                    DropdownMenu(expanded = chartTimeframeMenuExpanded, onDismissRequest = { chartTimeframeMenuExpanded = false }) {
                                        timeframes.forEach { tf ->
                                            DropdownMenuItem(
                                                text = { Text(tf, fontFamily = FontFamily.Monospace) },
                                                onClick = { viewModel.selectTimeframe(tf); chartTimeframeMenuExpanded = false }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                onClick = { viewModel.refreshMarketData(activeSymbol, selectedTimeframe) },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "Refresh market data",
                                    tint = ElectricCyan, modifier = Modifier.size(15.dp))
                                Text("REFRESH", color = ElectricCyan, fontSize = 8.sp, fontWeight = FontWeight.Black)
                            }
                        }
                    }
                    TradingChartContainer(
                        activeSymbol = activeSymbol,
                        selectedTimeframe = selectedTimeframe,
                        currentSpotPrice = ticker?.takeIf {
                            com.example.data.market.classifyQuoteFreshness(it, System.currentTimeMillis()) ==
                                com.example.data.market.QuoteFreshness.LIVE
                        }?.price,
                        activeStrategy = selectedStrategyId,
                        dynamicAnalysis = analysis ?: DynamicAnalysisInfo(symbol = activeSymbol),
                        candles = viewModel.candlesForChart(activeSymbol, selectedTimeframe),
                        candleSource = viewModel.marketDataSource(activeSymbol, selectedTimeframe),
                        isRealTradingViewEnabled = false,
                        onToggleChartType = {},
                        onPriceUpdate = { sym, price -> viewModel.updatePriceFromChart(sym, price) },
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    )
                    // Keep status inside the bounded chart column so it cannot overflow the
                    // fixed-height panel and compress/clip the WebView's available space.
                    Text(
                        text = marketDataStatus,
                        fontSize = 9.sp,
                        color = when {
                            marketDataStatus.startsWith("READY") || marketDataStatus.startsWith("LIVE DATA") -> ProfitGreen
                            marketDataStatus.startsWith("UNAVAILABLE") -> LossRed
                            else -> WarningAmber
                        },
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tickerIsFreshLive = ticker?.let {
                    it.isLive && com.example.data.market.classifyQuoteFreshness(it, System.currentTimeMillis()) ==
                        com.example.data.market.QuoteFreshness.LIVE
                } == true
                StatChip(label = "QUOTE",
                    value = ticker?.price?.takeIf { tickerIsFreshLive && it.isFinite() && it > 0.0 }
                        ?.let { formatPrice(it, activeSymbol) } ?: "STALE / —",
                    modifier = Modifier.weight(1f), color = TextPrimary)
                StatChip(label = "STRUCTURE", value = if (tickerIsFreshLive) ticker?.bias ?: "UNKNOWN" else "UNKNOWN",
                    modifier = Modifier.weight(1f),
                    color = when {
                        (ticker?.bias ?: analysis?.direction.orEmpty()).contains("BULL", true) || analysis?.direction == "BUY" -> ProfitGreen
                        (ticker?.bias ?: analysis?.direction.orEmpty()).contains("BEAR", true) || analysis?.direction == "SELL" -> LossRed
                        else -> WarningAmber
                    })
                StatChip(label = "CONFLUENCE",
                    value = analysis?.confidencePct?.takeIf { it > 0 }?.let { "$it/100" } ?: "—",
                    modifier = Modifier.weight(1f), color = ElectricCyan)
            }
        }
        item {
            QuoteFreshnessIndicator(ticker, connecting = marketDataStatus.startsWith("WAIT"),
                diagnostic = viewModel.quoteDiagnosticForUi(activeSymbol))
        }
        item {
            val result = analysis
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface), border = BorderStroke(1.dp, CardBorder)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("TRADE PLAN", fontSize = 10.sp, color = ElectricCyan, fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                            Text("Validated levels only", fontSize = 10.sp, color = TextSecondary)
                        }
                        SignalBadge(state = result?.signalState ?: "WAIT")
                    }
                    if (isScanning) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                            border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = ElectricCyan, strokeWidth = 2.dp)
                                    Text("MARKET DATA VALIDATION IN PROGRESS", fontSize = 10.sp, fontWeight = FontWeight.Black, color = ElectricCyan, fontFamily = FontFamily.Monospace)
                                }
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = ElectricCyan)
                                Text(scanStage.ifBlank { "Multi-pass market structure scan in progress..." }, fontSize = 10.sp, color = TextPrimary, fontWeight = FontWeight.Bold)
                                Text("Validating closed OHLC candles, market structure, liquidity, strategy evidence, timeframe alignment and risk gates. A trade plan is shown only when every required check passes.", fontSize = 9.sp, color = TextSecondary, lineHeight = 13.sp)
                            }
                        }
                    }
                    val effectiveEntry = result?.entry?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                    val effectiveSl = if (result != null && result.stopLoss > 0.0) result.stopLoss else 0.0
                    val effectiveTp1 = if (result != null && result.tp1 > 0.0) result.tp1 else 0.0
                    val effectiveTp2 = result?.tp2 ?: 0.0
                    val effectiveTp3 = result?.tp3 ?: 0.0
                    val actualRr = result?.let {
                        validatedDisplayRewardRisk(it.signalState, it.direction, it.entry, it.stopLoss, it.tp1)
                    }
                    val hasValidatedPlan = actualRr != null

                    if (hasValidatedPlan) {
                        if (effectiveSl > 0.0 && effectiveTp1 > 0.0) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlanLevel("ENTRY", formatPrice(effectiveEntry, activeSymbol), TextPrimary, Modifier.weight(1f))
                                PlanLevel("STOP LOSS", formatPrice(effectiveSl, activeSymbol), LossRed, Modifier.weight(1f))
                                PlanLevel("TP1", formatPrice(effectiveTp1, activeSymbol), ProfitGreen, Modifier.weight(1f))
                            }
                        }
                        if (effectiveTp2 > 0.0 || effectiveTp3 > 0.0) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (effectiveTp2 > 0.0) {
                                    PlanLevel("TP2 (EXTENDED)", formatPrice(effectiveTp2, activeSymbol), ProfitGreen, Modifier.weight(1f))
                                }
                                if (effectiveTp3 > 0.0) {
                                    PlanLevel("TP3 (RUNWAY)", formatPrice(effectiveTp3, activeSymbol), ProfitGreen, Modifier.weight(1f))
                                }
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatChip(label = "REWARD / RISK", value = actualRr?.let { "1:${String.format(java.util.Locale.US, "%.2f", it)}" } ?: "N/A", modifier = Modifier.weight(1f), color = ProfitGreen)
                            StatChip(label = "CONFLUENCE", value = result?.confidencePct?.takeIf { it > 0 }?.let { "$it/100" } ?: "N/A", modifier = Modifier.weight(1f), color = ElectricCyan)
                        }
                        HorizontalDivider(color = CardBorder)
                        Text("Signal state: ${result?.signalState ?: "WAIT"}", fontSize = 10.sp, color = TextPrimary, fontWeight = FontWeight.Bold)
                        result?.slReason?.takeIf { it.isNotBlank() }?.let { Text("Stop rationale: $it", fontSize = 10.sp, color = TextSecondary) }
                        result?.tpReason?.takeIf { it.isNotBlank() }?.let { Text("Target rationale: $it", fontSize = 10.sp, color = TextSecondary) }
                    } else {
                        Text(result?.blockReasons?.firstOrNull() ?: result?.smcAnalysis?.takeIf { it.isNotBlank() }
                            ?: "WAIT — no validated setup is currently available for this symbol and timeframe.",
                            fontSize = 11.sp, color = WarningAmber, lineHeight = 17.sp)
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface), border = BorderStroke(1.dp, CardBorder)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("MULTI-TIMEFRAME MAP", fontSize = 10.sp, color = ElectricCyan, fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(listOf("M5", "M15", "M30", "H1", "H4", "D1", "W1")) { tf ->
                            val enabled = tf in selectedMtfTimeframes
                            val bias = if (!enabled) "OFF" else if (tf == selectedTimeframe) {
                                when (analysis?.direction?.uppercase()) {
                                    "BUY", "LONG", "BULLISH", "STRONG_BUY", "WEAK_BUY" -> "BULLISH"
                                    "SELL", "SHORT", "BEARISH", "STRONG_SELL", "WEAK_SELL" -> "BEARISH"
                                    "WAIT" -> "WAIT"
                                    else -> "N/A"
                                }
                            } else analysis?.getTfBias(tf) ?: "N/A"
                            val tone = when (bias) {
                                "BULLISH" -> ProfitGreen
                                "BEARISH" -> LossRed
                                "NEUTRAL" -> TextSecondary
                                "OFF" -> TextMuted
                                else -> WarningAmber
                            }
                            Column(
                                modifier = Modifier.width(72.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (enabled) ElectricCyan.copy(alpha = 0.08f) else DarkSurfaceVariant)
                                    .border(1.dp, if (enabled) ElectricCyan.copy(alpha = 0.7f) else CardBorder, RoundedCornerShape(9.dp))
                                    .clickable { viewModel.toggleMtfTimeframe(tf) }
                                    .padding(vertical = 10.dp, horizontal = 6.dp)
                                    .testTag("mtf_toggle_" + tf),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(tf, fontSize = 10.sp, color = if (enabled) ElectricCyan else TextSecondary,
                                    fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                Box(Modifier.size(7.dp).clip(CircleShape).background(tone))
                                Text(bias, fontSize = 8.sp, color = tone, fontWeight = FontWeight.Black)
                            }
                        }
                    }
                    Text("Tap timeframe cards to include/exclude them from MTF analysis. At least one context timeframe must remain enabled.",
                        fontSize = 9.sp, color = TextMuted, lineHeight = 14.sp)
                    Text(analysis?.mtfSummary?.takeIf { it.isNotBlank() } ?: "No multi-timeframe verdict available yet.",
                        fontSize = 11.sp, color = TextPrimary, lineHeight = 16.sp)
                }
            }
        }
        item { MarketStructureReport(analysis) }
        item { FullAnalysisReport(analysis) }
        item { PythonQuantitativeAnalysisPanel(analysis?.pythonAnalysis) }
        item { EngineInsightsPanel(viewModel) }
    }
}




@Composable
private fun MarketStructureReport(result: DynamicAnalysisInfo?) {
    InsightCard("MARKET STRUCTURE / KEY LEVELS") {
        if (result == null) {
            Text("Run live analysis to populate structure, order blocks and levels.", fontSize = 11.sp, color = TextSecondary)
        } else {
            Text(
                result.marketStructureNote.ifBlank { result.smcAnalysis.ifBlank { "No structural narrative was returned for this scan." } },
                fontSize = 11.sp, color = TextPrimary, lineHeight = 16.sp
            )
            HorizontalDivider(color = CardBorder)
            Text("ORDER BLOCKS", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
            if (result.orderBlocks.isEmpty()) {
                Text("No validated order blocks in the current analysis output.", fontSize = 10.sp, color = TextSecondary)
            } else {
                result.orderBlocks.take(8).forEach { block ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(block.type, color = if (block.type == "BULLISH") ProfitGreen else LossRed, fontSize = 10.sp, fontWeight = FontWeight.Black)
                        Text(block.zone, color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(block.strength, color = TextSecondary, fontSize = 9.sp)
                    }
                }
            }
            HorizontalDivider(color = CardBorder)
            Text("KEY LEVELS", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
            if (result.keyLevels.isEmpty()) {
                Text("No validated key levels returned.", fontSize = 10.sp, color = TextSecondary)
            } else {
                result.keyLevels.take(12).forEach { level ->
                    Text("• $level", color = TextPrimary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                }
            }
            Text("Wyckoff phase: ${result.wyckoffPhase}", color = TextSecondary, fontSize = 10.sp)
            Text("Elliott wave: ${result.elliottWave}", color = TextSecondary, fontSize = 10.sp)
            Text("Session bias: ${result.sessionBias.ifBlank { "Not supplied" }}", color = TextSecondary, fontSize = 10.sp)
        }
    }
}

@Composable
private fun FullAnalysisReport(result: DynamicAnalysisInfo?) {
    InsightCard("FULL ALGORITHMIC ANALYSIS REPORT") {
        if (result == null) {
            Text("No completed report yet. Run Live Analysis to populate every report field.", fontSize = 11.sp, color = TextSecondary)
            return@InsightCard
        }
        InsightLine("Instrument", result.symbol)
        InsightLine("Signal state", result.signalState.ifBlank { "UNKNOWN" })
        InsightLine("Direction", result.direction.ifBlank { "WAIT" })
        InsightLine("Confluence score (not a win probability)", result.confidencePct.takeIf { it > 0 }?.let { "$it/100" } ?: "Not scored")
        InsightLine("Market data", result.dataSource.ifBlank { "Not verified" })
        InsightLine("Ruleset version", result.strategyVersion.ifBlank { "Not supplied" })
        HorizontalDivider(color = CardBorder)
        Text("PYTHON QUANTITATIVE CANDIDATE", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        val python = result.pythonAnalysis
        InsightLine("Python state", python?.state ?: "UNAVAILABLE")
        InsightLine("Python direction", if (python?.state == "CANDIDATE") python.direction else "WAIT")
        InsightLine("Python entry", python?.entry?.let { formatPrice(it, result.symbol) } ?: "N/A")
        InsightLine("Python stop-loss", python?.stopLoss?.let { formatPrice(it, result.symbol) } ?: "N/A")
        InsightLine("Python take-profit", python?.takeProfit?.let { formatPrice(it, result.symbol) } ?: "N/A")
        InsightLine("Python R:R", python?.rewardToRisk?.let { "1:${String.format(Locale.US, "%.2f", it)}" } ?: "N/A")
        InsightLine("Python candle", python?.candleTimestampMs?.takeIf { it > 0L }?.let { java.util.Date(it).toString() } ?: "N/A")
        InsightLine("Python engine", python?.strategyId?.ifBlank { "Not initialized" } ?: "Not initialized")
        InsightLine("Python ruleset", python?.strategyVersion?.ifBlank { "Not supplied" } ?: "Not supplied")
        InsightLine("Parity", when { python == null -> "Not assessed"; python.conflict -> "CONFLICT"; else -> "Analysis only" })
        Text(python?.reason?.ifBlank { "No Python candidate reason returned." } ?: "Python analysis not available.", fontSize = 10.sp, color = TextSecondary, lineHeight = 15.sp)
        python?.evidence.orEmpty().take(6).forEach { evidence ->
            Text("• $evidence", color = TextPrimary, fontSize = 10.sp, lineHeight = 15.sp)
        }
        InsightLine("MTF state", result.mtfStatus.ifBlank { "WAIT" })
        InsightLine("MTF summary", result.mtfSummary.ifBlank { "No summary returned" })
        InsightLine("Risk gate", result.riskNote.ifBlank { "No risk note returned" })
        HorizontalDivider(color = CardBorder)
        Text("SETUP RATIONALE", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        Text(result.smcAnalysis.ifBlank { "No rationale returned for this scan." }, fontSize = 11.sp, color = TextPrimary, lineHeight = 16.sp)
        HorizontalDivider(color = CardBorder)
        Text("ENTRY / STOP / TARGET RATIONALE", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        InsightLine("Entry reason", result.entryReason.ifBlank { "Not supplied" })
        InsightLine("Stop-loss reason", result.slReason.ifBlank { "Not supplied" })
        InsightLine("Take-profit reason", result.tpReason.ifBlank { "Not supplied" })
        HorizontalDivider(color = CardBorder)
        Text("DETERMINISTIC STRATEGY SCORES", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        if (result.strategyScores.isEmpty()) {
            Text("No separate strategy scores returned for this scan.", fontSize = 10.sp, color = TextSecondary)
        } else {
            result.strategyScores.entries.sortedByDescending { it.value }.forEach { (name, score) ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(name, color = TextPrimary, fontSize = 10.sp, modifier = Modifier.weight(1f))
                    Text("$score / 100", color = ElectricCyan, fontFamily = FontFamily.Monospace, fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
            }
        }
        HorizontalDivider(color = CardBorder)
        Text("BLOCKERS / EXECUTION LIMITS", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        if (result.blockReasons.isEmpty()) {
            Text(
                "No explicit blocker strings were supplied. Execution still depends on live market health, broker authentication and RiskEngine validation.",
                color = TextSecondary, fontSize = 10.sp, lineHeight = 15.sp
            )
        } else {
            result.blockReasons.forEach { reason ->
                Text("• $reason", color = if (reason.contains("invalid", true) || reason.contains("unavailable", true)) LossRed else WarningAmber,
                    fontSize = 10.sp, lineHeight = 15.sp)
            }
        }
    }
}


@Composable
private fun PlanLevel(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier.clip(RoundedCornerShape(9.dp)).background(DarkSurfaceVariant).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 9.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        Text(value, fontSize = 12.sp, color = valueColor, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
    }
}

@Composable
fun StrategiesTab(viewModel: DestinedFXViewModel) {
    val selectedStrategyId by viewModel.selectedStrategyId.collectAsStateWithLifecycle()
    StrategyWorkbench(
        selectedStrategyId = selectedStrategyId,
        onSelect = viewModel::selectStrategy,
        onOpenAnalyzer = { viewModel.selectScreen(DestinedFXScreen.Analyzer) },
        backtestContent = { BacktestSection(viewModel) }
    )
}


@Composable
fun BacktestSection(viewModel: DestinedFXViewModel) {
    val backtestState by viewModel.backtestState.collectAsStateWithLifecycle()
    val report by viewModel.activeBacktestReport.collectAsStateWithLifecycle()
    val selectedStrategyId by viewModel.selectedStrategyId.collectAsStateWithLifecycle()

    Card(
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, TabBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("STRATEGY BACKTESTER (30D)", fontWeight = FontWeight.Black, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = CyanPrimary)
            
            if (backtestState == "RUNNING") {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = CyanPrimary)
                Text("Backtesting the last 30 days of historical candles...", fontSize = 11.sp, color = TextSecondary)
            } else {
                Button(
                    onClick = { viewModel.runBacktesting(selectedStrategyId) },
                    enabled = backtestState != "RUNNING",
                    colors = ButtonDefaults.buttonColors(containerColor = OrangeAccent),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Run 30-Day Simulation", color = DarkBackground, fontWeight = FontWeight.Bold)
                }
            }

            val currentReport = report
            if (currentReport != null && backtestState == "SUCCESS") {
                HorizontalDivider(color = TabBorder)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("Win Rate", fontSize = 10.sp, color = TextSecondary)
                        Text("${String.format(java.util.Locale.US, "%.1f", currentReport.winRate)}%", fontWeight = FontWeight.Bold, color = ProfitGreen)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Profit Factor", fontSize = 10.sp, color = TextSecondary)
                        Text(String.format(java.util.Locale.US, "%.2f", currentReport.profitFactor), fontWeight = FontWeight.Bold, color = TextPrimary)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Max Drawdown", fontSize = 10.sp, color = TextSecondary)
                        Text("${String.format(java.util.Locale.US, "%.1f", currentReport.maxDrawdown)}%", fontWeight = FontWeight.Bold, color = LossRed)
                    }
                }
                
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Net Profit:", fontSize = 11.sp, color = TextSecondary)
                    Text("${String.format(java.util.Locale.US, "%.2f", currentReport.netProfitPercent)}%", fontWeight = FontWeight.Black, color = ProfitGreen, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
fun SplashScreen(onFinished: () -> Unit, username: String) {
    LaunchedEffect(Unit) {
        delay(1500)
        onFinished()
    }
    Box(
        modifier = Modifier.fillMaxSize().background(DarkBackground),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(CyanPrimary),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.TrendingUp, contentDescription = null, tint = DarkBackground, modifier = Modifier.size(36.dp))
            }
            Text("Welcome", fontWeight = FontWeight.Bold, fontSize = 20.sp, color = TextPrimary)
            Text("Welcome back, $username", fontSize = 13.sp, color = CyanPrimary)
        }
    }
}

@Composable
fun BiometricLockScreen(viewModel: DestinedFXViewModel, onUnlocked: () -> Unit) {
    val context = LocalContext.current
    Box(
        modifier = Modifier.fillMaxSize().background(DarkBackground),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkSurface),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, TabBorder),
            modifier = Modifier.fillMaxWidth(0.85f).padding(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Icon(Icons.Default.Lock, contentDescription = null, tint = OrangeAccent, modifier = Modifier.size(48.dp))
                Text("TERMINAL SECURED", fontWeight = FontWeight.Black, fontSize = 16.sp, fontFamily = FontFamily.Monospace, color = TextPrimary)
                Text("Authentication required to access institutional trading desk.", fontSize = 11.sp, color = TextSecondary, textAlign = TextAlign.Center)

                Button(
                    onClick = {
                        (context as? com.example.MainActivity)?.showBiometricPrompt()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CyanPrimary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Unlock Terminal", color = DarkBackground, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}


@Composable
private fun MoreTab(viewModel: DestinedFXViewModel) {
    val routes = DestinedFXScreen.moreScreens
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(DarkBackground),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("DESTINEDFX TOOLS", fontSize = 9.sp, color = ElectricCyan,
                    fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                Text("More", fontSize = 26.sp, color = TextPrimary, fontWeight = FontWeight.Black)
                Text("Secondary workspaces and terminal settings.", fontSize = 11.sp, color = TextSecondary)
            }
        }
        items(routes, key = { it.tag }) { screen ->
            val description = when (screen) {
                DestinedFXScreen.ImageAnalyzer -> "Inspect chart screenshots with on-device image evidence."
                DestinedFXScreen.Risk -> "Review account sizing, stop-loss and exposure constraints."
                DestinedFXScreen.About -> "Learn how analysis works and review the full risk disclosure."
                DestinedFXScreen.Contact -> "Contact the support address published on the website."
                else -> "Open this DestinedFX workspace."
            }
            Card(
                modifier = Modifier.fillMaxWidth().clickable { viewModel.selectScreen(screen) }
                    .testTag(screen.tag),
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier.size(42.dp).clip(RoundedCornerShape(12.dp))
                            .background(ElectricCyan.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(screen.icon, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(22.dp))
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(screen.title, fontSize = 14.sp, color = TextPrimary, fontWeight = FontWeight.Bold)
                        Text(description, fontSize = 10.sp, color = TextSecondary, lineHeight = 14.sp)
                    }
                    Icon(Icons.Default.ChevronRight, contentDescription = "Open ${screen.title}",
                        tint = TextSecondary, modifier = Modifier.size(19.dp))
                }
            }
        }
    }
}


@Composable
private fun PythonQuantitativeAnalysisPanel(result: com.example.domain.model.PythonAnalysisReport?) {
    InsightCard("ON-DEVICE PYTHON QUANTITATIVE ANALYSIS") {
        Text("Execution state: ANALYSIS ONLY — Python output is never execution approval.",
            fontSize = 10.sp, color = WarningAmber, lineHeight = 15.sp)
        val outcome = when {
            result == null -> "PYTHON RUNTIME UNAVAILABLE"
            result.conflict || result.state == "KOTLIN_PYTHON_CONFLICT" -> "KOTLIN/PYTHON CONFLICT"
            result.state == "CANDIDATE" -> "PYTHON CANDIDATE"
            result.state == "WAITING" -> "PYTHON WAITING"
            result.state == "DATA_UNAVAILABLE" -> "PYTHON DATA UNAVAILABLE"
            !result.runtimeAvailable -> "PYTHON RUNTIME UNAVAILABLE"
            else -> "PYTHON RUNTIME UNAVAILABLE"
        }
        Text(outcome, fontSize = 11.sp,
            color = if (outcome.contains("UNAVAILABLE") || outcome.contains("CONFLICT")) LossRed else ElectricCyan,
            fontWeight = FontWeight.Black)
        if (result == null) {
            Text("No Python result was returned for this scan. The Kotlin SignalEngine is the identified analysis engine.",
                fontSize = 10.sp, color = TextSecondary, lineHeight = 15.sp)
            return@InsightCard
        }
        InsightLine("Runtime availability", when {
            result.runtimeAvailable -> "Chaquopy result received"
            result.state == "DATA_UNAVAILABLE" -> "Not invoked or no valid Python response; data/provenance blocked analysis"
            else -> "Unavailable; no Python result used"
        })
        InsightLine("Strategy", result.strategyId)
        InsightLine("Ruleset version", result.strategyVersion)
        InsightLine("Python state / direction", "${result.state} / ${result.direction}")
        InsightLine("Market data validation", if (result.source.isBlank()) "Not supplied" else "Verified provider snapshot")
        InsightLine("Closed-candle timestamp", if (result.candleTimestampMs > 0L)
            java.time.Instant.ofEpochMilli(result.candleTimestampMs).toString() else "Unavailable")
        InsightLine("Snapshot retrieved at", if (result.retrievedAtMs > 0L)
            java.time.Instant.ofEpochMilli(result.retrievedAtMs).toString() else "Unavailable")
        Text("EVIDENCE", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        Text(result.evidence.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "No supporting Python evidence returned.",
            fontSize = 10.sp, color = TextPrimary, lineHeight = 15.sp)
        if (result.scoreBasis.isNotEmpty()) InsightLine("Score basis", result.scoreBasis.joinToString(" · "))
        Text("REJECTION / WAITING REASONS", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black)
        Text(result.rejectionReasons.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: result.reason.ifBlank { "None returned." },
            fontSize = 10.sp, color = TextSecondary, lineHeight = 15.sp)
        if (result.state == "CANDIDATE" && result.entry != null && result.stopLoss != null && result.takeProfit != null) {
            HorizontalDivider(color = CardBorder)
            Text("RESEARCH CANDIDATE ONLY — NOT AN APPROVED TRADE", fontSize = 9.sp, color = WarningAmber, fontWeight = FontWeight.Black)
            InsightLine("Entry / stop / target", "${formatPrice(result.entry, result.symbol)} / ${formatPrice(result.stopLoss, result.symbol)} / ${formatPrice(result.takeProfit, result.symbol)}")
            InsightLine("Reward-to-risk proposal", result.rewardToRisk?.let { "${"%.2f".format(java.util.Locale.US, it)}R" } ?: "Not supplied")
        }
        if (result.conflict) Text("Automated execution is blocked until the configured engine-agreement policy resolves this conflict.",
            fontSize = 10.sp, color = LossRed, lineHeight = 15.sp)
    }
}


/**
 * Settings logout must be the ACCOUNT logout, not a local token wipe:
 * disarm LIVE, revoke the terminal session (which waits for confirmed
 * terminal shutdown and only then clears local tokens), and clear the
 * monitor last. Returns a human error, or null on confirmed logout.
 * On failure nothing local is cleared, so the session stays recoverable.
 */
internal suspend fun performBotSettingsLogout(
    hasPairing: Boolean,
    clearLiveAuthorization: suspend () -> Unit,
    revoke: suspend () -> Unit,
    clearMonitor: () -> Unit,
): String? {
    if (!hasPairing) return "No MT5 account is signed in on this phone."
    return try {
        clearLiveAuthorization()
        revoke()
        clearMonitor()
        null
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        "Logout did not complete. The terminal may still be running — " +
            "open the Bot tab, tap SIGN OUT ACTIVE ACCOUNT, and keep the app open until it confirms."
    }
}

/** Confirmation wording shared with ACCOUNT > LOGOUT. */
internal fun botSettingsLogoutWarning(botRunning: Boolean): String =
    if (botRunning) {
        "The Bot is running. Logging out shuts down the terminal and stops " +
            "the Bot. Open broker positions remain at your broker."
    } else {
        "The terminal will shut down. Open broker positions remain at your broker."
    }

@Composable
internal fun BotSettingsDialog(
    viewModel: DestinedFXViewModel,
    broker: String,
    mode: String,
    botRunning: Boolean = false,
    onDismiss: () -> Unit,
    onLogout: suspend () -> String?,
) {
    var status by remember { mutableStateOf("") }
    var confirmLogout by remember { mutableStateOf(false) }
    var loggingOut by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!loggingOut) onDismiss() },
        containerColor = DarkSurface,
        title = { Text("Bot settings", color = TextPrimary, fontWeight = FontWeight.Black) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            status = "Sending test notification..."
                            status = viewModel.sendTestNotification()
                        }
                    },
                    enabled = !loggingOut,
                    modifier = Modifier.fillMaxWidth().testTag("settings_test_notification"),
                ) { Text("SEND TEST NOTIFICATION") }
                Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", color = TextSecondary, fontSize = 12.sp)
                Text("$broker · $mode", color = TextMuted, fontSize = 11.sp)
                if (status.isNotBlank()) Text(
                    status,
                    color = if (status.contains("failed", true) || status.contains("blocked", true) ||
                        status.contains("not sent", true) || status.contains("did not complete", true) ||
                        status.contains("No MT5 account", true)) LossRed else ElectricCyan,
                    fontSize = 11.sp,
                    modifier = Modifier.testTag("settings_status"),
                )
                OutlinedButton(
                    onClick = { confirmLogout = true },
                    enabled = !loggingOut,
                    modifier = Modifier.fillMaxWidth().testTag("settings_logout"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = LossRed),
                ) { Text(if (loggingOut) "LOGGING OUT..." else "LOGOUT") }
                Text(
                    "Logout shuts down the MT5 terminal. Open positions stay at the broker.",
                    color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !loggingOut) { Text("CLOSE") }
        },
    )
    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { if (!loggingOut) confirmLogout = false },
            containerColor = DarkSurface,
            title = { Text("Log out of MT5?", color = TextPrimary, fontWeight = FontWeight.Black) },
            text = {
                Text(
                    botSettingsLogoutWarning(botRunning),
                    color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp,
                    modifier = Modifier.testTag("settings_logout_warning"),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !loggingOut,
                    onClick = {
                        loggingOut = true
                        status = "Logging out — shutting down the terminal..."
                        scope.launch {
                            val error = onLogout()
                            loggingOut = false
                            confirmLogout = false
                            if (error != null) status = error
                        }
                    },
                    modifier = Modifier.testTag("settings_logout_confirm"),
                ) { Text(if (loggingOut) "LOGGING OUT..." else "LOG OUT", color = LossRed) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmLogout = false },
                    enabled = !loggingOut,
                ) { Text("CANCEL") }
            },
        )
    }
}

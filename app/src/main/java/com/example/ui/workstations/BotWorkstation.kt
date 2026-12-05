package com.example.ui.workstations

import com.example.domain.risk.TradingSafetyLimits
import com.example.service.MT5AccountSessionService
import com.example.service.AccountSessionRegistry

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyRow
import com.example.ui.formatPrice
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.destinedfx.core.bot.BotLifecycleState
import com.example.data.broker.BrokerType
import com.example.data.broker.BrokerConnectionStatus
import com.example.data.broker.BrokerCapabilityMatrix
import com.example.data.broker.CapabilityStatus
import com.example.MainActivity
import com.example.ui.DestinedFXViewModel
import com.example.ui.InsightCard
import com.example.ui.InsightLine
import com.example.ui.theme.*
import com.example.ui.components.TerminalPageHeader
import com.example.ui.components.StatChip
import com.example.service.DerivBotServiceStatePolicy
import androidx.compose.ui.platform.LocalContext
import com.example.security.AppSecurityGuard
import com.destinedfx.core.news.HighImpactNewsSentry
import com.destinedfx.core.strategy.StrategyRegistry
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.codespaces.CodespacesLifecycleClient
import com.example.util.TradeReportManager
import com.example.service.DerivDemoBotService
import com.example.data.deriv.DerivMultiplierRules
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun BotWorkstationTab(viewModel: DestinedFXViewModel) {
    val bridgeSecrets = viewModel.app.secretsManager
    val marketTickers by viewModel.tickers.collectAsStateWithLifecycle()
    var selectedAccountMode by remember { mutableStateOf(bridgeSecrets.getManagedMT5SelectedProfile()) }
    var selectedBrokerBrand by remember { mutableStateOf(bridgeSecrets.getSelectedMT5BrokerBrand()) }
    val bridgeProfileKey = "${selectedBrokerBrand}_${selectedAccountMode}"
    val selectedBrokerCompanyName = com.example.data.broker.BrokerDirectory.byBrandId(selectedBrokerBrand)?.name
        ?: "Unsupported MT5 broker"
    val bridgeClient = remember(bridgeSecrets, bridgeProfileKey, selectedAccountMode, selectedBrokerBrand) {
        MT5RemoteBridgeClient(
            bridgeSecrets, bridgeProfileKey,
            { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = selectedAccountMode,
            brokerBrand = selectedBrokerBrand,
            managementIdentityAssertionProvider = { viewModel.issueBridgeIdentityAssertion() }
        )
    }
    val codespacesLifecycleClient = remember(bridgeSecrets) { CodespacesLifecycleClient(bridgeSecrets) }
    val reportContext = LocalContext.current
    var mainBridgeDiscovery by remember { mutableStateOf(MT5RemoteBridgeClient.BridgeDiscovery("OFFLINE")) }
    var mainBridgeWakeMessage by remember { mutableStateOf("Auto-wake: ON") }
    var bridgeMode by remember(bridgeProfileKey) {
        mutableStateOf(bridgeSecrets.getMT5BridgeAccountAppToken(bridgeProfileKey).isNotBlank() &&
            !bridgeSecrets.isMT5ProfileReauthenticationRequired(bridgeProfileKey))
    }
    var bridgeCode by remember(bridgeProfileKey) { mutableStateOf("") }
    var ownerBootstrapCodeInput by remember(bridgeProfileKey) { mutableStateOf("") }
    var bridgeMessage by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getMT5BridgeAccountPendingCommandId(bridgeProfileKey).let { id -> if (id.isBlank()) "SETUP REQUIRED" else "Unresolved saved request $id; checking its acknowledgement. Do not resend." }) }
    var bridgeSnapshot by remember(bridgeProfileKey) { mutableStateOf<MT5RemoteBridgeClient.Snapshot?>(null) }
    var liveAccountSnapshot by remember(bridgeProfileKey) { mutableStateOf<JSONObject?>(null) }
    var liveAccountStatus by remember(bridgeProfileKey) { mutableStateOf("Waiting for authenticated $selectedAccountMode MT5 account snapshot") }
    var bridgeServiceReadiness by remember(bridgeProfileKey) { mutableStateOf<MT5RemoteBridgeClient.ServiceReadiness?>(null) }
    var bridgeProbeInProgress by remember(bridgeProfileKey) { mutableStateOf(false) }
    var bridgeBusy by remember { mutableStateOf(false) }
    var bridgePendingId by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getMT5BridgeAccountPendingCommandId(bridgeProfileKey)) }
    var bridgePendingAction by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getMT5BridgeAccountPendingCommandAction(bridgeProfileKey)) }
    var bridgeCommandPending by remember(bridgeProfileKey) { mutableStateOf(bridgePendingId.isNotBlank() && bridgePendingAction.isNotBlank()) }
    var bridgePendingServerId by remember(bridgeProfileKey) { mutableStateOf("") }
    var bridgeTradePendingTickets by remember(bridgeProfileKey) { mutableStateOf(emptyList<String>()) }
    var closeoutPendingHeartbeat by remember(bridgeProfileKey) {
        mutableStateOf(bridgeSecrets.getMT5BridgeCloseoutPendingHeartbeat(bridgeProfileKey))
    }
    var closeoutInProgress by remember(bridgeProfileKey) { mutableStateOf(false) }
    var reportStatus by remember(bridgeProfileKey) { mutableStateOf("Trade reports: waiting for authenticated broker ledger") }
    var bridgeBalanceBeforeAction by remember(bridgeProfileKey) { mutableStateOf<Double?>(null) }
    var bridgeBalanceAfterAction by remember(bridgeProfileKey) { mutableStateOf<Double?>(null) }
    var bridgeExpectedState by remember(bridgeProfileKey) { mutableStateOf(when (bridgePendingAction) { "START", "RESUME" -> "RUNNING"; "PAUSE" -> "PAUSED"; "STOP", "EMERGENCY_STOP" -> "STOPPED"; else -> "" }) }
    var showLiveAuthorizationDialog by remember(bridgeProfileKey) { mutableStateOf(false) }
    var showCloseAllDialog by remember(bridgeProfileKey) { mutableStateOf(false) }
    var showBridgeDetails by remember(bridgeProfileKey) { mutableStateOf(false) }
    val bridgeToken = bridgeSecrets.getMT5BridgeAccountAppToken(bridgeProfileKey)
    // Shared fresh/profile-bound snapshot; Compose LazyColumn items have separate local scopes.
    val verifiedRemoteSnapshotForBot = bridgeSnapshot?.takeIf { snapshot ->
        bridgeMode && isUsableMt5Snapshot(
            snapshot, selectedAccountMode,
            bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey),
            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
        )
    }
    val bridgeIdentityFresh = bridgeSnapshot?.let {
        bridgeMode && it.connected && it.terminalOnline && it.heartbeatFresh && it.terminalConnected &&
            it.accountVerified && it.brokerIdentityVerified && it.actualCompany.isNotBlank() &&
            it.balance != null && it.balance > 0.0 && it.equity != null && it.equity > 0.0 &&
            it.actualAccountMode == selectedAccountMode &&
            it.actualLogin == bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey) &&
            it.actualServer == bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
    } == true
    val bridgeReachabilityLabel = when {
        bridgeProbeInProgress -> "CONNECTING"
        bridgeServiceReadiness?.httpReachable == true -> "REACHABLE"
        bridgeServiceReadiness?.httpReachable == false -> "UNREACHABLE"
        else -> "NOT CHECKED"
    }
    val bridgeHostRuntimeLabel = when {
        bridgeServiceReadiness == null -> "NOT CHECKED"
        bridgeServiceReadiness?.hostRuntimeReady == true -> "READY"
        bridgeServiceReadiness?.httpReachable == true -> "NOT READY"
        else -> "UNKNOWN"
    }
    val authenticatedPairingLabel = when {
        bridgeToken.isBlank() -> "NOT PAIRED"
        bridgeSnapshot?.raw?.optString("pairing_id")?.isNotBlank() == true ->
            "AUTHENTICATED · PAIRING VERIFIED"
        else -> "TOKEN STORED · NOT VERIFIED"
    }
    val terminalHeartbeatLabel = when {
        bridgeSnapshot?.connected == true -> "FRESH · IDENTITY VERIFIED"
        bridgeSnapshot?.heartbeatFresh == true && bridgeSnapshot?.terminalConnected == true ->
            "FRESH · ACCOUNT IDENTITY UNVERIFIED"
        bridgeSnapshot?.terminalOnline == true -> "STALE"
        else -> "NOT VERIFIED"
    }
    val bridgeTerminalFresh = bridgeIdentityFresh
    val bridgeTerminalReady = bridgeSnapshot?.let { snapshot ->
        MT5RemoteBridgeClient.canStart(selectedAccountMode, snapshot.managedState, snapshot.accessType, snapshot.actualAccountMode,
            bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey), snapshot.actualLogin,
            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey), snapshot.actualServer,
            snapshot.state,
            snapshot.heartbeatFresh, snapshot.terminalConnected, snapshot.tradeAllowed, snapshot.accountVerified, snapshot.liveAuthorized,
            snapshot.newsVerdict?.optString("status", "UNKNOWN") == "CLEAR")
    } == true
    val bridgeProfileReady = bridgeSnapshot?.let { snapshot ->
        MT5RemoteBridgeClient.canStart(selectedAccountMode, snapshot.managedState, snapshot.accessType, snapshot.actualAccountMode,
            bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey), snapshot.actualLogin,
            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey), snapshot.actualServer,
            snapshot.state,
            snapshot.heartbeatFresh, snapshot.terminalConnected, snapshot.tradeAllowed, snapshot.accountVerified, true,
            snapshot.newsVerdict?.optString("status", "UNKNOWN") == "CLEAR")
    } == true
    val bridgeCanManagePositions = bridgeSnapshot?.let { snapshot ->
        MT5RemoteBridgeClient.canManageSnapshot(selectedAccountMode, bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey),
            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey), snapshot)
    } == true

    val displaySnapshot = bridgeSnapshot
    val bridgeDisplayState = when {
        !bridgeClient.managedConfigured() -> "CONFIGURATION_REQUIRED"
        bridgeToken.isBlank() -> "SETUP REQUIRED"
        !bridgeMode -> "REMOTE CONTROL DISABLED"
        bridgeCommandPending && bridgePendingAction in setOf("START", "RESUME") -> "STARTING / AWAITING ACK"
        bridgeCommandPending && bridgePendingAction in setOf("STOP", "EMERGENCY_STOP") -> "STOPPING / AWAITING ACK"
        displaySnapshot != null && !displaySnapshot.connected -> "MT5 is reconnecting. Waiting for a fresh authenticated broker snapshot."
        verifiedRemoteSnapshotForBot != null -> when (displaySnapshot?.state?.uppercase()) {
            "ERROR", "FAILED", "EXCEPTION" -> "NEEDS ATTENTION"
            else -> displaySnapshot?.state?.replace('_', ' ') ?: "STATUS UNAVAILABLE"
        }
        bridgeIdentityFresh -> displaySnapshot?.managedState?.ifBlank { "PROVISIONING" } ?: "PROVISIONING"
        displaySnapshot != null -> "STALE / UNVERIFIED"
        else -> "OFFLINE"
    }
    val bridgeStatusColor = when {
        bridgeDisplayState == "RUNNING" -> ProfitGreen
        bridgeDisplayState == "READY" -> ElectricCyan
        bridgeDisplayState == "PAUSED" -> OrangeAccent
        bridgeDisplayState.startsWith("NOT CONNECTED") || bridgeDisplayState.contains("STALE") ||
            bridgeDisplayState == "ERROR" || bridgeDisplayState == "FAILED" || bridgeDisplayState == "OFFLINE" -> LossRed
        else -> WarningAmber
    }
    val botSummary by viewModel.botStatusSummary.collectAsStateWithLifecycle()
    val botActive by viewModel.botActive.collectAsStateWithLifecycle()
    val derivServiceState by DerivDemoBotService.state.collectAsStateWithLifecycle()
    // Android 13+ hides the foreground-service notification (the bot's visible status and STOP surface) until granted.
    val notificationPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* the bot starts regardless; the in-app status card is the primary indicator */ }
    val derivAccount by viewModel.app.derivBrokerGateway.accountInfo.collectAsStateWithLifecycle()
    val activeBrokerType by viewModel.activeBrokerType.collectAsStateWithLifecycle()
    val activeBrokerGateway by viewModel.activeBrokerGateway.collectAsStateWithLifecycle()
    val brokerConnStatus by activeBrokerGateway.connectionStatus.collectAsStateWithLifecycle()
    val accountMetrics by activeBrokerGateway.accountMetrics.collectAsStateWithLifecycle()
    val openPositions by activeBrokerGateway.openPositions.collectAsStateWithLifecycle()

    val activeSymbol by viewModel.botSelectedTicker.collectAsStateWithLifecycle()
    val selectedStrategyId by viewModel.botSelectedStrategyId.collectAsStateWithLifecycle()
    val selectedTimeframe by viewModel.botSelectedTimeframe.collectAsStateWithLifecycle()
    val riskPercent by viewModel.botRiskPercent.collectAsStateWithLifecycle()

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var brokerConnectionMessage by remember { mutableStateOf<String?>(null) }
    var mt5LoginInput by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey)) }
    var mt5AccessType by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getManagedMT5AccountAccessType(bridgeProfileKey)) }
    var mt5PasswordInput by remember(bridgeProfileKey) {
        mutableStateOf(if (mt5AccessType == "INVESTOR") "" else bridgeSecrets.getManagedMT5AccountPassword(bridgeProfileKey))
    }
    var mt5InvestorPasswordInput by remember(bridgeProfileKey) {
        mutableStateOf(if (mt5AccessType == "INVESTOR") bridgeSecrets.getManagedMT5AccountPassword(bridgeProfileKey) else "")
    }
    var mt5ServerInput by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)) }
    var mt5CostModel by remember(bridgeProfileKey) { mutableStateOf("OBSERVED_ROUND_TURN") }
    var mt5CommissionPerLot by remember(bridgeProfileKey) { mutableStateOf("") }
    var mt5CostEvidence by remember(bridgeProfileKey) { mutableStateOf("") }
    var managedCredentialConsent by remember(bridgeProfileKey) { mutableStateOf(false) }
    var showMt5Password by remember { mutableStateOf(false) }
    var isConnectingBroker by remember { mutableStateOf(false) }
    var showPostLoginPairSelectorModal by remember { mutableStateOf(false) }
    val tickers by viewModel.tickers.collectAsStateWithLifecycle()
    var instantLotSize by remember { mutableStateOf(0.01) }
    var brokerQuoteSearch by remember(bridgeProfileKey) { mutableStateOf("") }
    var instantSlPips by remember { mutableStateOf("20") }
    var instantTpPips by remember { mutableStateOf("50") }
    var instantExecutionStatus by remember { mutableStateOf<String?>(null) }
    var manualOrderSide by remember(bridgeProfileKey) { mutableStateOf("BUY") }
    var manualOrderStopLoss by remember(bridgeProfileKey) { mutableStateOf("") }
    var manualOrderTakeProfit by remember(bridgeProfileKey) { mutableStateOf("") }
    var manualOrderRiskPercent by remember(bridgeProfileKey) { mutableStateOf("0.25") }
    var manualOrderVolume by remember(bridgeProfileKey) { mutableStateOf("0.01") }
    var showManualOrderConfirm by remember(bridgeProfileKey) { mutableStateOf(false) }
    var positionStopTicket by remember(bridgeProfileKey) { mutableStateOf("") }
    var positionStopDraft by remember(bridgeProfileKey) { mutableStateOf("") }
    var showPositionStopConfirm by remember(bridgeProfileKey) { mutableStateOf(false) }
    val terminalSymbol = viewModel.app.secretsManager.getBrokerSymbolOverrides()[activeSymbol]
        ?.trim()?.takeIf { it.isNotEmpty() } ?: activeSymbol.replace("/", "").replace(" ", "")
    val coroutineScope = rememberCoroutineScope()

    fun selectBridgeProfile(profile: String) {
        if (profile !in setOf("DEMO", "LIVE") || profile == selectedAccountMode) return
        if (bridgeBusy || isConnectingBroker || bridgeCommandPending ||
            closeoutPendingHeartbeat.isNotBlank() || closeoutInProgress) return
        val targetProfile = "${selectedBrokerBrand}_$profile"
        if (bridgeSecrets.getMT5BridgeCloseoutPendingHeartbeat(targetProfile).isNotBlank()) {
            bridgeMessage = "The $profile profile has an unresolved close-out. Reconcile its broker heartbeat before switching."
            return
        }
        bridgeMessage = "Verifying the current account is STOPPED and empty before logout and mode switch."
        bridgeBusy = true
        coroutineScope.launch {
            try {
                if (bridgeSecrets.getMT5BridgeAccountAppToken(bridgeProfileKey).isNotBlank()) {
                    val current = bridgeClient.state()
                    require(current.snapshotsValid && current.heartbeatFresh &&
                        current.actualAccountMode == selectedAccountMode &&
                        current.actualLogin == bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey) &&
                        current.actualServer == bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey) &&
                        current.state == "STOPPED" && current.positions?.isEmpty() == true &&
                        current.activeOrders?.isEmpty() == true) {
                        "Mode switch blocked: the current account must be STOPPED with zero open positions and pending orders."
                    }
                    if (selectedAccountMode == "LIVE") bridgeClient.clearLiveAuthorization()
                    bridgeClient.revoke()
                }
                val targetToken = bridgeSecrets.getMT5BridgeAccountAppToken(targetProfile)
                if (targetToken.isNotBlank()) {
                    val targetClient = MT5RemoteBridgeClient(
                        bridgeSecrets, targetProfile,
                        { AppSecurityGuard.authorizeSensitiveAction() },
                        accountMode = profile,
                        brokerBrand = selectedBrokerBrand,
                        managementIdentityAssertionProvider = { viewModel.issueBridgeIdentityAssertion() }
                    )
                    val targetState = targetClient.state()
                    require(targetState.snapshotsValid && targetState.heartbeatFresh &&
                        targetState.actualAccountMode == profile &&
                        targetState.actualLogin == bridgeSecrets.getManagedMT5AccountLogin(targetProfile) &&
                        targetState.actualServer == bridgeSecrets.getManagedMT5AccountServer(targetProfile) &&
                        targetState.state == "STOPPED" && targetState.positions?.isEmpty() == true &&
                        targetState.activeOrders?.isEmpty() == true) {
                        "Mode switch blocked: the saved $profile account is not verified STOPPED and empty. Manage its trades before switching."
                    }
                    if (profile == "LIVE") targetClient.clearLiveAuthorization()
                    targetClient.revoke()
                }
                check(bridgeSecrets.setMT5ProfileReauthenticationRequired(targetProfile, true)) {
                    "Secure storage could not require a fresh $profile login; mode switch was refused."
                }
                selectedAccountMode = profile
                bridgeMode = false
                bridgeSnapshot = null
                liveAccountSnapshot = null
                liveAccountStatus = "Re-login required for $profile; previous account telemetry was cleared."
                bridgeMessage = "$profile selected. Previous pairing logged out; authenticate the selected profile again."
                bridgeSecrets.saveManagedMT5SelectedProfile(profile)
            } catch (error: Exception) {
                bridgeMessage = "Mode switch is blocked. The current profile remains selected until logout and status are verified."
            } finally {
                bridgeBusy = false
            }
        }
    }

    LaunchedEffect(activeBrokerType) {
        brokerConnectionMessage = null
        statusMessage = null
        isConnectingBroker = false
    }

    // Render Support is the only discovery origin. Main URL changes are persisted
    // into encrypted app storage automatically; every client request uses Main only.
    LaunchedEffect(bridgeClient, codespacesLifecycleClient) {
        var lastWakeAttempt = 0L
        while (true) {
            mainBridgeDiscovery = bridgeClient.refreshMainBridgeDiscovery()
            if (mainBridgeDiscovery.status == "ONLINE") {
                mainBridgeWakeMessage = "Auto-wake: ON"
                val configuration = runCatching { bridgeClient.checkServiceConfiguration() }.getOrNull()
                val readiness = runCatching { bridgeClient.checkServiceReadiness() }.getOrNull()
                if (configuration != null && readiness != null) {
                    bridgeServiceReadiness = readiness.copy(
                        perUserTerminalIsolation = configuration.perUserTerminalIsolation,
                        hostProfile = configuration.hostProfile,
                        backupStatus = configuration.backupStatus,
                        isolatedSlots = configuration.isolatedSlots,
                        maxIsolatedSlots = configuration.maxIsolatedSlots,
                        bridgeRole = configuration.bridgeRole,
                        liveExecutionConfigured = configuration.liveExecutionConfigured,
                        liveExecutionEnabled = configuration.liveExecutionEnabled
                    )
                } else {
                    bridgeServiceReadiness = null
                }
            } else {
                bridgeServiceReadiness = null
                mainBridgeWakeMessage = mainBridgeDiscovery.message.ifBlank { "Main Bridge OFFLINE - Auto-wake in progress" }
                val now = System.currentTimeMillis()
                if (now - lastWakeAttempt >= 60_000L) {
                    lastWakeAttempt = now
                    runCatching { codespacesLifecycleClient.startRepositoryCodespace() }
                        .onFailure { mainBridgeWakeMessage = "GitHub authorization is needed before Codespaces can be started. DestinedFX will keep the existing broker connection unchanged." }
                }
            }
            delay(5_000L)
        }
    }

    LaunchedEffect(bridgeMode, bridgeToken, bridgeProfileKey, selectedAccountMode, bridgeClient.baseUrl(), mainBridgeDiscovery.status) {
        if (bridgeMode && bridgeClient.baseUrl().isNotBlank() && bridgeToken.isNotBlank()) {
            runCatching { MT5AccountSessionService.start(reportContext) }
            var lastProcessedSessionSnapshot = ""
            while (true) {
                try {
                    val fresh = runCatching { viewModel.refreshManagedMt5Bridge(bridgeClient) }.getOrNull()
                    if (fresh == null) {
                        bridgeSnapshot = null
                        liveAccountSnapshot = null
                        liveAccountStatus = "Reconnecting automatically..."
                        delay(5_000)
                        continue
                    }
                    bridgeSnapshot = fresh
                    val savedCloseoutHeartbeat = bridgeSecrets.getMT5BridgeCloseoutPendingHeartbeat(bridgeProfileKey)
                    val latestHeartbeat = fresh.raw.optString("last_heartbeat_at", "")
                    val closeoutIdentityMatches =
                        fresh.actualAccountMode == selectedAccountMode &&
                            fresh.actualLogin == bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey) &&
                            fresh.actualServer == bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                    if (savedCloseoutHeartbeat.isNotBlank() && latestHeartbeat.isNotBlank() &&
                        latestHeartbeat != savedCloseoutHeartbeat && fresh.heartbeatFresh && fresh.snapshotsValid &&
                        closeoutIdentityMatches && fresh.state == "STOPPED" &&
                        fresh.positions?.isEmpty() == true && fresh.activeOrders?.isEmpty() == true) {
                        if (bridgeSecrets.clearMT5BridgeCloseoutPending(bridgeProfileKey)) {
                            closeoutPendingHeartbeat = ""
                            bridgeMessage = "Close-out reconciled: newer authenticated MT5 heartbeat confirms zero positions and zero pending orders."
                        }
                    }
                    val liveAccount = runCatching { bridgeClient.liveAccount() }.getOrNull()
                    val expectedLiveLogin = bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey)
                    val expectedLiveServer = bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                    val liveBalance = liveAccount?.optDouble("balance", Double.NaN) ?: Double.NaN
                    val liveEquity = liveAccount?.optDouble("equity", Double.NaN) ?: Double.NaN
                    val liveIdentityMatches = liveAccount?.optBoolean("success", false) == true &&
                        liveAccount.optBoolean("fresh", false) &&
                        liveAccount.optString("login") == expectedLiveLogin &&
                        liveAccount.optString("server") == expectedLiveServer &&
                        liveAccount.optString("account_mode").equals(selectedAccountMode, ignoreCase = true) &&
                        liveBalance.isFinite() && liveBalance > 0.0 &&
                        liveEquity.isFinite() && liveEquity > 0.0
                    if (liveIdentityMatches) {
                        liveAccountSnapshot = liveAccount
                        liveAccountStatus = "$selectedAccountMode MT5 account verified · heartbeat ${liveAccount?.optInt("heartbeat_age_seconds", -1)}s"
                    } else {
                        liveAccountSnapshot = null
                        liveAccountStatus = "Reconnecting automatically... waiting for a fresh matching MT5 account heartbeat."
                    }
                    val sessionSnapshotKey = fresh.raw.optString("last_heartbeat_at", "") + ":" +
                        (fresh.raw.optJSONObject("last_command")?.toString() ?: "")
                    if (sessionSnapshotKey.isBlank() || sessionSnapshotKey == lastProcessedSessionSnapshot) {
                        delay(5_000)
                        continue
                    }
                    lastProcessedSessionSnapshot = sessionSnapshotKey
                    runCatching {
                        val secureStore = viewModel.app.secretsManager
                        val records = mutableListOf<JSONObject>()
                        var cursor = secureStore.getTradeSyncCursor(bridgeProfileKey)
                        val updatedAfter = secureStore.getTradeSyncWatermark(bridgeProfileKey)
                        var next: Int
                        var watermark = updatedAfter
                        do {
                            val page = bridgeClient.tradeHistory(cursor, updatedAfter)
                            next = page.cursor
                            watermark = maxOf(watermark, page.watermark)
                            records += page.trades
                            if (next <= cursor) break
                            cursor = next
                        } while (true)
                        val result = TradeReportManager.sync(reportContext, records)
                        check(secureStore.saveTradeSyncProgress(bridgeProfileKey, cursor, watermark)) {
                            "Encrypted trade synchronization checkpoint could not be saved."
                        }
                        reportStatus = "Trade reports: ${result.generated} synchronized/generated, ${result.failed} failed"
                    }.onFailure { reportStatus = "Trade reports: sync unavailable; retrying (${it.javaClass.simpleName})" }
                    val cmd = fresh.raw.optJSONObject("last_command")
                    val observedServerId = cmd?.let { MT5RemoteBridgeClient.serverCommandId(it) }.orEmpty()
                    if (bridgeCommandPending && cmd != null && cmd.optString("request_id") == bridgePendingId &&
                        cmd.optString("action") == bridgePendingAction && (bridgePendingServerId.isBlank() || observedServerId == bridgePendingServerId) && cmd.optString("status") == "ACKNOWLEDGED") {
                        if (bridgePendingAction in (MT5RemoteBridgeClient.OPENING_ACTIONS + MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS)) {
                            val signal = fresh.lastSignal
                            val expectedSignalKey = if (bridgePendingAction in MT5RemoteBridgeClient.OPENING_ACTIONS) {
                                "MANUAL-$bridgePendingId"
                            } else {
                                "TIGHTEN-$bridgePendingId"
                            }
                            val signalMatches = signal?.optString("signal_key") == expectedSignalKey
                            val executionState = signal?.optString("execution_state").orEmpty().uppercase()
                            when (cmd.optString("outcome").uppercase()) {
                                "REJECTED" -> {
                                    val action = bridgePendingAction
                                    bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey)
                                    bridgeCommandPending = false
                                    bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""
                                    bridgeTradePendingTickets = emptyList()
                                    bridgeMessage = "$action rejected by the remote MT5 EA before a broker change was confirmed: ${cmd.optString("message", "No reason supplied")}"
                                }
                                "APPLIED", "UNKNOWN" -> {
                                    val marketOrderStates = setOf(
                                        "FILLED", "PARTIALLY_FILLED", "ORDER_SUBMITTED",
                                        "POSITION_RECONCILED_SLTP_VERIFIED", "POSITION_RECONCILED_SLTP_UNVERIFIED",
                                        "CLOSED_DEAL_RECONCILED", "CANCELLED_OR_EXPIRED"
                                    )
                                    val positionTicket = signal?.optString("position").orEmpty()
                                    val signalStop = signal?.optDouble("stop_loss", Double.NaN) ?: Double.NaN
                                    val signalTake = signal?.optDouble("take_profit", Double.NaN) ?: Double.NaN
                                    val openPositions = (fresh.raw.optJSONArray("open_positions") ?: fresh.raw.optJSONArray("positions"))
                                    val confirmedStop = if (bridgePendingAction in MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS) {
                                        val selected = (0 until (openPositions?.length() ?: 0)).mapNotNull { openPositions?.optJSONObject(it) }
                                            .firstOrNull { it.optString("ticket") == positionTicket }
                                        val actualStop = selected?.optDouble("stop_loss", Double.NaN) ?: Double.NaN
                                        val actualTake = selected?.optDouble("take_profit", Double.NaN) ?: Double.NaN
                                        actualStop.isFinite() && actualTake.isFinite() && signalStop.isFinite() &&
                                            signalTake.isFinite() && kotlin.math.abs(actualStop - signalStop) <= 1e-8 &&
                                            kotlin.math.abs(actualTake - signalTake) <= 1e-8
                                    } else false
                                    val confirmed = if (bridgePendingAction in MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS) {
                                        executionState == "POSITION_SL_TIGHTENED" && confirmedStop
                                    } else {
                                        executionState in marketOrderStates
                                    }
                                    val actionConfirmed = if (bridgePendingAction in MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS) {
                                        executionState == "POSITION_SL_TIGHTENED" && confirmedStop
                                    } else {
                                        executionState in setOf(
                                            "FILLED", "PARTIALLY_FILLED", "ORDER_SUBMITTED",
                                            "POSITION_RECONCILED_SLTP_VERIFIED", "POSITION_RECONCILED_SLTP_UNVERIFIED",
                                            "CLOSED_DEAL_RECONCILED", "CANCELLED_OR_EXPIRED"
                                        )
                                    }
                                    val stopNotApplied = bridgePendingAction in MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS &&
                                        executionState in setOf("POSITION_SL_NOT_APPLIED", "REJECTED") &&
                                        fresh.heartbeatFresh && signalMatches
                                    if (stopNotApplied) {
                                        val completedAction = bridgePendingAction
                                        bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey)
                                        bridgeCommandPending = false
                                        bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""
                                        bridgeTradePendingTickets = emptyList()
                                        bridgeMessage = "$completedAction reconciled by the MT5 EA: no stop change was made; the existing broker SL and TP remain unchanged."
                                    } else if (fresh.heartbeatFresh && signalMatches && actionConfirmed) {
                                        val completedAction = bridgePendingAction
                                        if (completedAction in setOf("PLACE_MARKET_ORDER", "CLOSE_POSITION_SELECTED", "CLOSE_ALL")) bridgeBalanceAfterAction = fresh.balance?.takeIf { fresh.connected && it > 0.0 }
                                        val order = signal?.optString("order").orEmpty()
                                        val deal = signal?.optString("deal").orEmpty()
                                        val executed = signal?.optString("executed_volume").orEmpty()
                                        bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey)
                                        bridgeCommandPending = false
                                        bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""
                                        bridgeTradePendingTickets = emptyList()
                                        bridgeMessage = if (completedAction in MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS) {
                                            "MT5 confirmed tighter SL for position $positionTicket at $signalStop; existing TP was preserved."
                                        } else {
                                            "MT5 broker response reconciled for $executionState · order ${order.ifBlank { "—" }} · deal ${deal.ifBlank { "—" }} · executed volume ${executed.ifBlank { "0" }}. ORDER_SUBMITTED is not a confirmed fill."
                                        }
                                    } else {
                                        bridgeMessage = "$bridgePendingAction acknowledged as ${cmd.optString("outcome")}; waiting for a fresh heartbeat correlated to this exact request. Signal correlation=${if (signalMatches) "MATCHED" else "PENDING"}, execution=$executionState. Do not resend."
                                    }
                                }
                                else -> bridgeMessage = "$bridgePendingAction acknowledgement is unresolved; do not resend request $bridgePendingId."
                            }
                        } else if (bridgePendingAction in MT5RemoteBridgeClient.TRADE_ACTIONS) {
                            val results = cmd.optJSONArray("results")
                            val statuses = linkedMapOf<String, String>()
                            val resultDetails = linkedMapOf<String, String>()
                            for (i in 0 until (results?.length() ?: 0)) {
                                val result = results?.optJSONObject(i) ?: continue
                                MT5RemoteBridgeClient.exactIdentifier(result, "ticket")?.let { ticket ->
                                    statuses[ticket] = result.optString("status", "UNKNOWN").uppercase().ifBlank { "UNKNOWN" }
                                    val remaining = result.opt("remaining_volume")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
                                    resultDetails[ticket] = buildString {
                                        append("$ticket: ${statuses[ticket]}")
                                        if (remaining != null) append(" · remaining volume $remaining")
                                        result.optString("message").takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                    }
                                }
                            }
                            val resultTickets = if (bridgeTradePendingTickets.isNotEmpty()) bridgeTradePendingTickets else statuses.keys.toList()
                            if (bridgeTradePendingTickets.isEmpty() && resultTickets.isNotEmpty()) bridgeTradePendingTickets = resultTickets
                            val terminalResults = resultTickets.isNotEmpty() && resultTickets.all { statuses[it] in setOf("APPLIED", "REJECTED") }
                            val applied = resultTickets.filter { statuses[it] == "APPLIED" }
                            val rejected = resultTickets.filter { statuses[it] == "REJECTED" }
                            val appliedGone = applied.isEmpty() || MT5RemoteBridgeClient.effectConfirmed(bridgePendingAction, fresh, applied)
                            val perTicket = (if (resultTickets.isNotEmpty()) resultTickets else bridgeTradePendingTickets).joinToString("; ") { ticket ->
                                resultDetails[ticket] ?: "$ticket: ${statuses[ticket] ?: "PENDING"}"
                            }.ifBlank { "Waiting for server per-ticket results" }
                            if (terminalResults && appliedGone && fresh.heartbeatFresh) {
                                val action = bridgePendingAction
                                if (action in setOf("CLOSE_POSITION_SELECTED", "CLOSE_ALL")) bridgeBalanceAfterAction = fresh.balance?.takeIf { fresh.connected && it > 0.0 }
                                bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey)
                                bridgeSecrets.clearMT5BridgeAccountSafetyStop(bridgeProfileKey)
                                bridgeCommandPending = false; bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""; bridgeTradePendingTickets = emptyList()
                                bridgeMessage = "$action reconciled from server command $observedServerId and fresh account telemetry: ${applied.size} applied, ${rejected.size} rejected. $perTicket"
                            } else {
                                val partial = statuses.values.any { it == "PARTIAL" }
                                bridgeMessage = "${bridgePendingAction} command $observedServerId ${if (partial) "partially applied; unresolved volume remains" else "acknowledged; awaiting terminal per-ticket results and fresh telemetry"}. $perTicket. Pending request is retained; no close success is assumed."
                            }
                        } else when (cmd.optString("outcome")) {
                            "REJECTED" -> {
                                val action = bridgePendingAction
                                val original = bridgeSecrets.getMT5BridgeAccountSafetyOriginalId(bridgeProfileKey)
                                val originalAction = bridgeSecrets.getMT5BridgeAccountSafetyOriginalAction(bridgeProfileKey).takeIf { original.isNotBlank() }.orEmpty()
                                bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey)
                                if (original.isNotBlank()) { bridgeSecrets.saveMT5BridgeAccountPendingCommand(original, originalAction, bridgeProfileKey); bridgeSecrets.clearMT5BridgeAccountSafetyStop(bridgeProfileKey); bridgePendingId = original; bridgePendingAction = originalAction; bridgeExpectedState = when (originalAction) { "START", "RESUME" -> "RUNNING"; "PAUSE" -> "PAUSED"; else -> "STOPPED" }; bridgePendingServerId = ""; bridgeTradePendingTickets = emptyList(); bridgeCommandPending = true; bridgeMessage = "Safety STOP was rejected; original $originalAction request $original remains unresolved. Terminal state is unknown." }
                                else { bridgeCommandPending = false; bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""; bridgeTradePendingTickets = emptyList(); bridgeMessage = "$action rejected by EA: ${cmd.optString("message", "No reason supplied")}" }
                            }
                            "APPLIED" -> if (fresh.heartbeatFresh) {
                                val action = bridgePendingAction
                                val expected = bridgeExpectedState
                                val confirmed = fresh.state == expected && cmd.optString("state") == expected
                                if (confirmed) {
                                    bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey); bridgeSecrets.clearMT5BridgeAccountSafetyStop(bridgeProfileKey); bridgeCommandPending = false; bridgePendingId = ""; bridgePendingAction = ""; bridgePendingServerId = ""; bridgeTradePendingTickets = emptyList()
                                    bridgeMessage = "$action applied; fresh EA heartbeat confirms ${fresh.state}."
                                } else {
                                    bridgeMessage = "$action acknowledged as applied, but fresh EA heartbeat reports actual state ${fresh.state}; target state is not confirmed. Safety reconciliation remains pending."
                                }
                            }
                        }
                    }
                }
                catch (_: Exception) {
                    bridgeSnapshot = null
                    liveAccountSnapshot = null
                    liveAccountStatus = "Reconnecting automatically..."
                    bridgeMessage = if (bridgeCommandPending) "UNKNOWN request $bridgePendingId: bridge unreachable or authorization required. Do not resend; reconcile or revoke pairing." else "Bridge unreachable or authorization required"
                }
                delay(5_000)
            }
        }
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .padding(16.dp)
            .imePadding()
            .testTag("bot_workstation_root"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), modifier = Modifier.fillMaxWidth().testTag("mt5_remote_bridge_card")) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("REMOTE MT5 EA BRIDGE", modifier = Modifier.weight(1f), color = ElectricCyan, fontWeight = FontWeight.Bold)
                        Switch(checked = bridgeMode, enabled = !bridgeBusy && !bridgeCommandPending && (bridgeToken.isBlank() || !bridgeMode), onCheckedChange = { bridgeMode = it })
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("DEMO", "LIVE").forEach { mode ->
                            OutlinedButton(onClick = { selectBridgeProfile(mode) }, modifier = Modifier.weight(1f), enabled = !bridgeBusy && !bridgeCommandPending && !isConnectingBroker &&
                                    closeoutPendingHeartbeat.isBlank() && !closeoutInProgress) {
                                Text(if (mode == selectedAccountMode) "$mode PROFILE · SELECTED" else "$mode PROFILE", fontSize = 9.sp, color = if (mode == selectedAccountMode) ElectricCyan else TextSecondary)
                            }
                        }
                    }
                    Card(
                        colors = CardDefaults.cardColors(containerColor =
                            if (selectedAccountMode == "DEMO") Color(0xFFFFD54F) else Color(0xFFB71C1C)),
                        border = BorderStroke(2.dp,
                            if (selectedAccountMode == "DEMO") Color(0xFFFFA000) else Color(0xFFFF5252)),
                        modifier = Modifier.fillMaxWidth().testTag("mt5_account_mode_banner")
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Text(if (selectedAccountMode == "DEMO") "DEMO ACCOUNT · SIMULATED FUNDS" else "LIVE ACCOUNT · REAL MONEY",
                                color = if (selectedAccountMode == "DEMO") Color(0xFF3E2723) else Color.White,
                                fontSize = 16.sp, fontWeight = FontWeight.Black)
                            Text(if (selectedAccountMode == "DEMO") "DEMO only. Confirm the connected broker terminal also reports DEMO."
                                else "REAL-MONEY trading. Verify exact broker login, server, and LIVE terminal identity before trading.",
                                color = if (selectedAccountMode == "DEMO") Color(0xFF3E2723) else Color.White,
                                fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text("DEMO is the default. LIVE requires a persistent host and verified backups; Codespaces is DEMO-only.", color = WarningAmber, fontSize = 10.sp, modifier = Modifier.testTag("live_host_rule"))
                    val cardSnapshot = bridgeSnapshot
                    Text("Bridge: $bridgeReachabilityLabel · Host runtime: $bridgeHostRuntimeLabel",
                        color = TextPrimary, fontSize = 11.sp, modifier = Modifier.testTag("mt5_bridge_health_state"))
                    Text("Authenticated pairing: $authenticatedPairingLabel · MT5 heartbeat: $terminalHeartbeatLabel · EA: ${if (bridgeIdentityFresh) cardSnapshot?.state ?: "UNKNOWN" else "UNVERIFIED"}",
                        color = TextPrimary, fontSize = 11.sp, modifier = Modifier.testTag("mt5_pairing_terminal_state"))
                    val liveBalanceCard = liveAccountSnapshot
                    if (liveBalanceCard != null) {
                        Text(
                            "$selectedAccountMode MT5 TELEMETRY · Balance ${String.format(java.util.Locale.US, "%.2f", liveBalanceCard.optDouble("balance"))} ${liveBalanceCard.optString("currency")} · Equity ${String.format(java.util.Locale.US, "%.2f", liveBalanceCard.optDouble("equity"))} · Open positions ${liveBalanceCard.optInt("open_position_count")} · Active orders ${liveBalanceCard.optInt("active_order_count")}",
                            color = ProfitGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("mt5_live_account_snapshot")
                        )
                    } else {
                        Text(liveAccountStatus, color = WarningAmber, fontSize = 10.sp,
                            modifier = Modifier.testTag("mt5_live_account_snapshot"))
                    }
                    if (cardSnapshot != null && !cardSnapshot.connected) {
                        Text(com.example.ui.UiErrorMessages.safeDetail(cardSnapshot.connectionWarning, "MT5 is reconnecting. Waiting for a fresh authenticated account snapshot."), color = LossRed, fontSize = 11.sp,
                            fontWeight = FontWeight.Black, modifier = Modifier.testTag("mt5_not_connected_warning"))
                    }
                    val observedHostProfile = cardSnapshot?.hostProfile?.name ?: "UNKNOWN"
                    Text(
                        "HOST PROFILE: $observedHostProfile · LIVE GATE: " +
                            if (observedHostProfile == "PERSISTENT") "PERSISTENT HOST EVIDENCE PRESENT" else "BLOCKED — PERSISTENT HOST NOT VERIFIED",
                        color = if (observedHostProfile == "PERSISTENT") ProfitGreen else WarningAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                    OutlinedButton(onClick = { showBridgeDetails = !showBridgeDetails }, modifier = Modifier.fillMaxWidth().testTag("bridge_setup_details_toggle")) {
                        Text(if (showBridgeDetails) "HIDE CONNECTION DETAILS" else "CONNECTION SETUP & POSITION DETAILS", fontSize = 10.sp)
                    }
                    // Codespaces START/DISCOVER is an authenticated host lifecycle operation,
                    // not a manual URL override. Keep it available in endpoint-locked APKs;
                    // MT5RemoteBridgeClient accepts only the verified GitHub-forwarded host shape.
                    CodespacesHostControls(
                        secrets = bridgeSecrets,
                        bridgeClient = bridgeClient
                    )
                    if (showBridgeDetails) {
                    val news = bridgeSnapshot?.newsVerdict.takeIf { verifiedRemoteSnapshotForBot != null }
                    val newsStatus = news?.optString("status", "UNKNOWN")?.uppercase() ?: "UNKNOWN"
                    Text(if (newsStatus == "CLEAR") "NEWS CLEAR · ${news?.optString("source", "provider")}" else if (newsStatus == "HIGH_IMPACT_WINDOW") "HIGH-IMPACT NEWS — TRADING BLOCKED" else "NEWS UNKNOWN — TRADING BLOCKED", color = if (newsStatus == "CLEAR") ProfitGreen else LossRed, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    Text("News: ${news?.optString("detail", "Authenticated news verdict unavailable") ?: "Authenticated news verdict unavailable"} · retrieved ${news?.optString("retrieved_at_ms", "unavailable") ?: "unavailable"} · event ${news?.optString("event_time_ms", "unavailable") ?: "unavailable"}", color = TextSecondary, fontSize = 10.sp)
                    Text(reportStatus, color = TextSecondary, fontSize = 10.sp)
                    Text("Selected profile: $selectedAccountMode · Verified terminal: ${if (bridgeIdentityFresh) bridgeSnapshot?.account?.ifBlank { "not verified" } ?: "not verified" else "STALE / UNVERIFIED"} · Actual mode: ${if (bridgeIdentityFresh) bridgeSnapshot?.actualAccountMode?.ifBlank { "UNVERIFIED" } ?: "UNVERIFIED" else "UNVERIFIED"}", color = TextSecondary, fontSize = 10.sp)
                    Text("Main: ${if (mainBridgeDiscovery.status == "ONLINE") "ONLINE via Codespaces" else "OFFLINE"}", color = if (mainBridgeDiscovery.status == "ONLINE") ProfitGreen else WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text("Support: ${if (mainBridgeDiscovery.supportOnline) "ONLINE via Render" else "UNREACHABLE"} · Auto-wake: ON", color = if (mainBridgeDiscovery.supportOnline) TextSecondary else WarningAmber, fontSize = 10.sp)
                    Text("Main heartbeat: ${mainBridgeDiscovery.lastHeartbeat.ifBlank { "waiting" }} · ${mainBridgeWakeMessage}", color = TextSecondary, fontSize = 9.sp)
                    if (mainBridgeDiscovery.status != "ONLINE") {
                        OutlinedButton(enabled = !bridgeBusy, onClick = {
                            coroutineScope.launch {
                                mainBridgeWakeMessage = runCatching {
                                    val result = codespacesLifecycleClient.startRepositoryCodespace()
                                    result.message
                                }.getOrElse { "GitHub authorization could not be verified. Check the one-time device approval and reconnect." }
                            }
                        }, modifier = Modifier.testTag("wake_main_bridge")) { Text("WAKE MAIN BRIDGE") }
                    }
                    if (bridgeSecrets.getMT5BridgeAccountAppToken(bridgeProfileKey).isBlank()) {
                        OutlinedTextField(
                            value = ownerBootstrapCodeInput,
                            onValueChange = { ownerBootstrapCodeInput = it },
                            modifier = Modifier.fillMaxWidth().testTag("managed_bridge_owner_bootstrap"),
                            enabled = !bridgeBusy && !isConnectingBroker,
                            label = { Text("Optional owner bootstrap code (manual recovery)") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            supportingText = {
                                Text("Leave blank for automatic one-use issuance using your signed management identity. Manual recovery only; expires in 10 minutes and is not saved.")
                            }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(enabled = !bridgeBusy && bridgeClient.managedConfigured(), onClick = {
                            coroutineScope.launch {
                                bridgeBusy = true
                                bridgeProbeInProgress = true
                                try {
                                    val readiness = bridgeClient.checkServiceReadiness()
                                    val configuration = bridgeClient.checkServiceConfiguration()
                                    bridgeServiceReadiness = readiness.copy(
                                        perUserTerminalIsolation = configuration.perUserTerminalIsolation,
                                        hostProfile = configuration.hostProfile,
                                        backupStatus = configuration.backupStatus,
                                        isolatedSlots = configuration.isolatedSlots,
                                        maxIsolatedSlots = configuration.maxIsolatedSlots,
                                        bridgeRole = configuration.bridgeRole,
                                        liveExecutionConfigured = configuration.liveExecutionConfigured,
                                        liveExecutionEnabled = configuration.liveExecutionEnabled
                                    )
                                    if (!readiness.httpReachable) {
                                        bridgeSnapshot = null
                                        bridgeMessage = "Bridge did not return an HTTP response. Host, pairing and terminal state remain unverified."
                                    } else if (bridgeToken.isBlank()) {
                                        bridgeSnapshot = null
                                        bridgeMessage = if (readiness.hostRuntimeReady) {
                                            "Bridge is reachable and its host runtime is ready. No authenticated pairing is stored; terminal heartbeat is not verified."
                                        } else {
                                            "Bridge is reachable, but host runtime readiness is blocked. No authenticated pairing or terminal heartbeat is verified."
                                        }
                                    } else {
                                        val snapshot = bridgeClient.state()
                                        bridgeSnapshot = snapshot
                                        bridgeMessage = when {
                                            snapshot.connected -> "Bridge reachable; authenticated pairing and fresh account/terminal identity are verified."
                                            !snapshot.heartbeatFresh -> "Bridge reachable; pairing authenticated, but the terminal heartbeat is missing or stale."
                                            else -> "Bridge reachable; pairing authenticated, but account or broker identity checks are incomplete."
                                        }
                                    }
                                } catch (e: Exception) {
                                    bridgeSnapshot = null
                                    bridgeMessage = MT5RemoteBridgeClient.connectionFailureMessage(e)
                                } finally {
                                    bridgeProbeInProgress = false
                                    bridgeBusy = false
                                }
                            }
                        }) { Text(if (bridgeProbeInProgress) "CONNECTING…" else "CHECK CONNECTION") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(enabled = !bridgeBusy && bridgeSecrets.getMT5BridgeAccountAppToken(bridgeProfileKey).isNotBlank(), onClick = { coroutineScope.launch { bridgeBusy = true; try { bridgeClient.revoke(); bridgeSecrets.clearMT5BridgeAccountPendingCommand(bridgeProfileKey); bridgeCommandPending = false; bridgePendingId = ""; bridgePendingAction = ""; bridgeExpectedState = ""; bridgeSnapshot = null; liveAccountSnapshot = null; liveAccountStatus = "$selectedAccountMode account disconnected; balance is hidden until a new verified login."; bridgeMode = false; bridgeCode = ""; bridgeMessage = "$selectedAccountMode pairing revoked" } catch (_: Exception) { bridgeMessage = "Revoke not confirmed; last verified state is retained until account status is checked." }; bridgeBusy = false } }) { Text("Revoke $selectedAccountMode") }
                    }
                    if (bridgeMessage.isNotBlank()) Text(bridgeMessage, color = WarningAmber, fontSize = 10.sp)
                    val provisioning = bridgeSnapshot?.raw?.optJSONObject("managed_execution")
                    val provisioningErrorCode = provisioning?.optString("error_code").orEmpty()
                    val provisioningError = provisioning?.optString("error_message").orEmpty()
                    if (provisioningErrorCode.isNotBlank() || provisioningError.isNotBlank()) {
                        Text(
                            com.example.ui.UiErrorMessages.brokerLogin(provisioningErrorCode, provisioningError),
                            color = LossRed, fontSize = 10.sp
                        )
                    }
                    val bridgeReady = bridgeTerminalReady && closeoutPendingHeartbeat.isBlank() && !closeoutInProgress
                    val supportedStrategy = selectedStrategyId in StrategyRegistry.managedStrategyIds
                    val validBridgeRisk = MT5RemoteBridgeClient.isValidRiskPercent(riskPercent)
                    if (selectedAccountMode == "LIVE") {
                        val liveMainBridgeReady = bridgeServiceReadiness?.hostRuntimeReady == true &&
                            bridgeServiceReadiness?.bridgeRole == "MAIN" &&
                            bridgeServiceReadiness?.liveExecutionConfigured == true &&
                            bridgeServiceReadiness?.liveExecutionEnabled == true
                        val liveIsolationReady = bridgeServiceReadiness?.perUserTerminalIsolation.equals("VERIFIED", ignoreCase = true) &&
                            (bridgeServiceReadiness?.maxIsolatedSlots ?: 0) >= 2 &&
                            (bridgeServiceReadiness?.isolatedSlots ?: 0) >= 1
                        val liveBrokerVerified = bridgeIdentityFresh &&
                            cardSnapshot?.actualAccountMode == "LIVE" &&
                            cardSnapshot?.accessType.equals("MASTER", ignoreCase = true)
                        val liveRiskAccepted = cardSnapshot?.liveAuthorized == true
                        val liveChecklist = listOf(
                            "Codespaces Main lease" to liveMainBridgeReady,
                            "Separate DEMO/LIVE terminals" to liveIsolationReady,
                            "Broker LIVE MASTER" to liveBrokerVerified,
                            "RISK confirmation" to liveRiskAccepted
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .border(1.dp, if (liveChecklist.all { it.second }) ProfitGreen else LossRed, RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text("LIVE READINESS CHECKLIST", color = if (liveChecklist.all { it.second }) ProfitGreen else LossRed, fontWeight = FontWeight.Black, fontSize = 11.sp)
                            liveChecklist.forEach { (label, passed) ->
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(label, color = if (passed) ProfitGreen else LossRed, fontWeight = FontWeight.Bold, fontSize = 10.sp)
                                    Text(if (passed) "✅ PASS" else "❌ BLOCKED", color = if (passed) ProfitGreen else LossRed, fontWeight = FontWeight.Black, fontSize = 10.sp)
                                }
                            }
                            Text("Isolated terminals active: ${bridgeServiceReadiness?.isolatedSlots ?: 0}/${bridgeServiceReadiness?.maxIsolatedSlots ?: 0} · DEMO and LIVE must use separate per-account slots.",
                                color = if (liveIsolationReady) ProfitGreen else LossRed, fontSize = 9.sp)
                            Text("Any red item blocks LIVE. Codespaces Main must own the active 75-second lease; Render Support is never an execution host.",
                                color = LossRed, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                        }
                        if (!liveMainBridgeReady || !liveIsolationReady) {
                            Text(
                                "LIVE IS BLOCKED: Codespaces Main lease or independently verified separate-account terminal isolation is not ready. Render Support cannot execute trades.",
                                color = LossRed, fontSize = 10.sp, fontWeight = FontWeight.Bold
                            )
                        }
                        Text("LIVE authorization: ${if (bridgeSnapshot?.liveAuthorized == true) "ACTIVE (server-verified, short-lived)" else "NOT AUTHORIZED"}", color = if (bridgeSnapshot?.liveAuthorized == true) WarningAmber else LossRed, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Button(enabled = !bridgeBusy && bridgeProfileReady && liveChecklist.dropLast(1).all { it.second } && bridgeSnapshot?.liveAuthorized != true, onClick = { showLiveAuthorizationDialog = true }) {
                            Text("OPEN LIVE RISK CONFIRMATION")
                        }
                        if (bridgeSnapshot?.liveAuthorized == true) {
                            OutlinedButton(enabled = !bridgeBusy, onClick = { coroutineScope.launch { bridgeBusy = true; try { bridgeClient.clearLiveAuthorization(); bridgeSnapshot = bridgeClient.state(); bridgeMessage = "LIVE authorization revoked; new START/RESUME is blocked." } catch (_: Exception) { bridgeMessage = "LIVE authorization revocation not confirmed." }; bridgeBusy = false } }) { Text("REVOKE LIVE AUTHORIZATION") }
                        }
                        if (showLiveAuthorizationDialog) AlertDialog(
                            onDismissRequest = { showLiveAuthorizationDialog = false },
                            title = { Text("Authorize LIVE trading?") },
                            text = { Text("This confirms LIVE profile ${bridgeSecrets.getManagedMT5AccountLogin("${selectedBrokerBrand}_LIVE")} at ${bridgeSecrets.getManagedMT5AccountServer("${selectedBrokerBrand}_LIVE")} for up to 15 minutes. The connected MT5 terminal must independently report this exact account as LIVE with MASTER access and fresh readiness. This permits real-money entries after all risk checks; it does not liquidate positions or guarantee outcomes.") },
                            confirmButton = { TextButton(onClick = { showLiveAuthorizationDialog = false; bridgeMessage = "LIVE authorization requires the server challenge, exact typed phrase, and management reauthentication in the primary MT5 workspace." }) { Text("OPEN PRIMARY WORKSPACE") } },
                            dismissButton = { TextButton(onClick = { showLiveAuthorizationDialog = false }) { Text("CANCEL") } }
                        )
                    }
                    Text(
                        "NEW MT5 ENTRIES: START activates the selected managed EA strategy. The EA submits broker Buy/Sell only after its own fresh-quote, account-identity, heartbeat, news, cost and risk checks. This phone UI does not send an arbitrary manual market order.",
                        color = WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        "A queued/acknowledged command is not a fill. The Bot waits for EA acknowledgement and a fresh terminal snapshot; unresolved results stay UNKNOWN and are not blindly resent.",
                        color = TextSecondary, fontSize = 10.sp
                    )
                    Text("Managed EA strategy support is registry-validated; support does not imply profitability or real-broker testing.", color = WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    BridgeTelemetry(
                        if (bridgeMode) bridgeSnapshot else null, selectedAccountMode,
                        bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey),
                        bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                    )
                    val actionSnapshot = if (bridgeMode) bridgeSnapshot else null
                    val verifiedActionSnapshot = actionSnapshot?.takeIf { snapshot ->
                        isUsableMt5Snapshot(
                            snapshot, selectedAccountMode,
                            bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey),
                            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                        )
                    }
                    val actionSnapshotVerified = verifiedActionSnapshot != null
                    val actionsReady = bridgeMode && bridgeCanManagePositions && actionSnapshotVerified &&
                        !bridgeBusy && !bridgeCommandPending && closeoutPendingHeartbeat.isBlank() && !closeoutInProgress
                    Text("SNAPSHOT-BOUND MANAGEMENT · $selectedAccountMode", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("mt5_snapshot_management_header"))
                    val currentBrokerSnapshot = bridgeSnapshot
                    val marketRows = marketTickers.values
                        .filter { brokerQuoteSearch.isBlank() || it.symbol.contains(brokerQuoteSearch.trim(), ignoreCase = true) }
                        .sortedBy { it.symbol }
                    Text("LIVE MARKET PRICES", color = ElectricCyan, fontSize = 11.sp,
                        fontWeight = FontWeight.Bold, modifier = Modifier.testTag("market_quotes_header"))
                    ManagedMt5AccountMetrics(currentBrokerSnapshot, "account")
                    Text(
                        if (selectedAccountMode == "DEMO") "DEMO ACCOUNT · CONFIRM EACH ORDER BEFORE SEND"
                        else "LIVE ACCOUNT · REAL-MONEY WARNING · CONFIRM EACH ORDER",
                        color = if (selectedAccountMode == "DEMO") ElectricCyan else LossRed,
                        fontSize = 9.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("mt5_account_mode_warning")
                    )
                    OutlinedTextField(
                        value = brokerQuoteSearch,
                        onValueChange = { brokerQuoteSearch = it },
                        modifier = Modifier.fillMaxWidth().testTag("mt5_broker_quote_search"),
                        label = { Text("Search market symbols") },
                        singleLine = true
                    )
                    if (marketRows.isEmpty()) {
                        Text("Market prices reconnecting...", color = WarningAmber, fontSize = 9.sp,
                            modifier = Modifier.testTag("market_quotes_status"))
                    } else {
                        marketRows.forEach { ticker ->
                            val bid = ticker.bid?.takeIf { it.isFinite() && it > 0.0 }
                            val ask = ticker.ask?.takeIf { it.isFinite() && it > 0.0 }
                            val live = com.example.data.market.classifyQuoteFreshness(
                                ticker, System.currentTimeMillis()
                            ) == com.example.data.market.QuoteFreshness.LIVE
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    viewModel.selectTicker(ticker.symbol)
                                    viewModel.selectScreen(com.example.ui.DestinedFXScreen.Analyzer)
                                }.testTag("market_quote_${ticker.symbol}"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(ticker.symbol, color = TextPrimary, fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                    Text(
                                        "BID ${bid?.let { formatPrice(it, ticker.symbol) } ?: "—"} · ASK ${ask?.let { formatPrice(it, ticker.symbol) } ?: "—"}",
                                        color = if (ticker.marketState.equals("closed", true)) Color.Gray else ProfitGreen,
                                        fontSize = 10.sp, fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        if (ticker.marketState.equals("closed", true)) "Market Closed"
                                        else if (live) "Live" else "Reconnecting...",
                                        color = if (ticker.marketState.equals("closed", true)) Color.Gray
                                            else if (live) ProfitGreen else WarningAmber,
                                        fontSize = 9.sp
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(formatPrice(ticker.price, ticker.symbol), color = TextPrimary,
                                        fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    val pip = when {
                                        ticker.symbol.contains("JPY", true) -> 0.01
                                        ticker.symbol.startsWith("XAU", true) -> 0.1
                                        ticker.symbol.startsWith("XAG", true) -> 0.01
                                        ticker.symbol in setOf("US30", "US100", "NAS100", "DE30", "DJ30", "SPX500") -> 1.0
                                        ticker.symbol.startsWith("BTC", true) || ticker.symbol.startsWith("ETH", true) -> 1.0
                                        else -> 0.0001
                                    }
                                    Text("SPREAD ${String.format(java.util.Locale.US, "%.1f", ticker.spread / pip)} pips",
                                        color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                                    Text(
                                        ticker.lastUpdateMillis.takeIf { it > 0L }?.let {
                                            "${((System.currentTimeMillis() - it).coerceAtLeast(0L) / 1_000L)}s ago"
                                        } ?: "—",
                                        color = TextSecondary, fontSize = 8.sp
                                    )
                                }
                            }
                        }
                    }

                    if (bridgeMode) {
                        val configuredSymbols = currentBrokerSnapshot?.raw?.optJSONObject("configuration")?.optJSONArray("symbols")
                        val phoneOrderSymbol = configuredSymbols?.takeIf { it.length() > 0 }?.optString(0).orEmpty()
                        val phoneOrderQuote = marketTickers.values.firstOrNull {
                            runCatching { com.example.data.market.BiquoteService.normalizeSymbol(it.symbol) }.getOrNull() ==
                                runCatching { com.example.data.market.BiquoteService.normalizeSymbol(phoneOrderSymbol) }.getOrNull()
                        }
                        val phoneBid = phoneOrderQuote?.bid?.takeIf { it.isFinite() && it > 0.0 }
                        val phoneAsk = phoneOrderQuote?.ask?.takeIf { it.isFinite() && it > 0.0 }
                        val phoneOrderQuoteFresh = phoneOrderQuote != null &&
                            com.example.data.market.classifyQuoteFreshness(phoneOrderQuote, System.currentTimeMillis()) ==
                                com.example.data.market.QuoteFreshness.LIVE &&
                            !phoneOrderQuote.marketState.equals("closed", true) && phoneBid != null && phoneAsk != null
                        val phoneRiskCap = currentBrokerSnapshot?.raw?.optJSONObject("risk_controls")?.optDouble("risk_percent", Double.NaN) ?: Double.NaN
                        val phoneVolumeMax = currentBrokerSnapshot?.raw?.optJSONObject("configuration")
                            ?.optDouble("effective_max_volume", Double.NaN) ?: Double.NaN
                        Card(
                            modifier = Modifier.fillMaxWidth().testTag("mt5_phone_market_order_card"),
                            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                            border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.35f))
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("PHONE → MT5 MARKET ORDER", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    if (phoneOrderQuoteFresh && phoneBid != null && phoneAsk != null)
                                        "${phoneOrderSymbol} · BID ${formatPrice(phoneBid, phoneOrderSymbol)} · ASK ${formatPrice(phoneAsk, phoneOrderSymbol)} · SPREAD ${formatPrice(phoneAsk - phoneBid, phoneOrderSymbol)} · LAST UPDATE ${((System.currentTimeMillis() - phoneOrderQuote!!.lastUpdateMillis).coerceAtLeast(0L) / 1_000L)}s ago"
                                    else
                                        "Waiting for a fresh market quote for ${phoneOrderSymbol}.",
                                    color = if (phoneOrderQuoteFresh) ProfitGreen else WarningAmber,
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    "Choose volume (lots) up to the live EA volume ceiling. Before sending, the EA recalculates the exact safe size from this quote, stop distance, verified costs, margin and risk budget; a request above that risk-safe size is rejected. Only this first configured symbol has a current EA news verdict.",
                                    color = TextSecondary, fontSize = 9.sp
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        enabled = !bridgeBusy && !bridgeCommandPending,
                                        onClick = { manualOrderSide = "BUY" },
                                        modifier = Modifier.weight(1f).height(52.dp).testTag("mt5_phone_order_buy_side")
                                    ) { Text(if (manualOrderSide == "BUY") "BUY · SELECTED" else "BUY", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                                    OutlinedButton(
                                        enabled = !bridgeBusy && !bridgeCommandPending,
                                        onClick = { manualOrderSide = "SELL" },
                                        modifier = Modifier.weight(1f).height(52.dp).testTag("mt5_phone_order_sell_side")
                                    ) { Text(if (manualOrderSide == "SELL") "SELL · SELECTED" else "SELL", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = manualOrderStopLoss,
                                        onValueChange = { manualOrderStopLoss = it },
                                        modifier = Modifier.weight(1f).testTag("mt5_phone_order_stop_loss"),
                                        label = { Text("Stop loss price") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                    )
                                    OutlinedTextField(
                                        value = manualOrderTakeProfit,
                                        onValueChange = { manualOrderTakeProfit = it },
                                        modifier = Modifier.weight(1f).testTag("mt5_phone_order_take_profit"),
                                        label = { Text("Take profit price") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                    )
                                }
                                OutlinedTextField(
                                    value = manualOrderRiskPercent,
                                    onValueChange = { manualOrderRiskPercent = it },
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_phone_order_risk_percent"),
                                    label = { Text("Risk per trade (%) · EA cap ${if (phoneRiskCap.isFinite()) phoneRiskCap else "unknown"}") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                                OutlinedTextField(
                                    value = manualOrderVolume,
                                    onValueChange = { manualOrderVolume = it },
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_phone_order_volume"),
                                    label = {
                                        Text("Volume (lots) · min 0.01 · EA max ${if (phoneVolumeMax.isFinite()) String.format(java.util.Locale.US, "%.4f", phoneVolumeMax) else "unknown"}")
                                    },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                                val requestedVolume = manualOrderVolume.toDoubleOrNull()
                                val requestedRisk = manualOrderRiskPercent.toDoubleOrNull()
                                val requestedSl = manualOrderStopLoss.toDoubleOrNull()
                                val requestedTp = manualOrderTakeProfit.toDoubleOrNull()
                                val orderInputValid = phoneOrderQuoteFresh && phoneBid != null && phoneAsk != null &&
                                    requestedVolume != null && requestedVolume.isFinite() && requestedVolume >= 0.01 &&
                                    phoneVolumeMax.isFinite() && phoneVolumeMax >= 0.01 &&
                                    requestedVolume <= phoneVolumeMax + 1e-9 &&
                                    requestedRisk != null && requestedRisk.isFinite() && requestedRisk > 0.0 &&
                                    requestedSl != null && requestedSl.isFinite() && requestedSl > 0.0 &&
                                    requestedTp != null && requestedTp.isFinite() && requestedTp > 0.0 &&
                                    if (manualOrderSide == "BUY") requestedSl < phoneAsk!! && requestedTp > phoneAsk!!
                                    else requestedTp < phoneBid!! && requestedSl > phoneBid!!
                                Button(
                                    enabled = actionsReady && orderInputValid && !bridgeCommandPending &&
                                        (selectedAccountMode != "LIVE" || verifiedRemoteSnapshotForBot?.liveAuthorized == true),
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_phone_market_order_review"),
                                    onClick = { showManualOrderConfirm = true }
                                ) {
                                    Text("REVIEW ${manualOrderSide} MARKET ORDER", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                                if (selectedAccountMode == "LIVE" && verifiedRemoteSnapshotForBot?.liveAuthorized != true) {
                                    Text("LIVE ORDER BLOCKED · arm the current account-bound LIVE lease first.", color = WarningAmber, fontSize = 9.sp)
                                }
                            }
                        }

                        val stopEditPositions = (currentBrokerSnapshot?.raw?.optJSONArray("open_positions") ?: currentBrokerSnapshot?.raw?.optJSONArray("positions"))
                                val selectedStopPosition = (0 until (stopEditPositions?.length() ?: 0))
                                    .mapNotNull { stopEditPositions?.optJSONObject(it) }
                                    .singleOrNull { it.optString("ticket") == positionStopTicket }
                                val selectedStopQuote = selectedStopPosition?.let { position ->
                                    val wanted = runCatching { com.example.data.market.BiquoteService.normalizeSymbol(position.optString("symbol")) }.getOrNull()
                                    marketTickers.values.firstOrNull { ticker ->
                                        runCatching { com.example.data.market.BiquoteService.normalizeSymbol(ticker.symbol) }.getOrNull() == wanted
                                    }
                                }
                                val proposedStopLoss = positionStopDraft.toDoubleOrNull()
                                val currentStopLoss = selectedStopPosition?.optDouble("stop_loss", Double.NaN) ?: Double.NaN
                                val selectedStopSide = selectedStopPosition?.optString("direction")?.uppercase().orEmpty()
                                val stopQuoteFresh = selectedStopQuote != null &&
                                    com.example.data.market.classifyQuoteFreshness(selectedStopQuote, System.currentTimeMillis()) ==
                                        com.example.data.market.QuoteFreshness.LIVE &&
                                    !selectedStopQuote.marketState.equals("closed", true)
                                val stopSideValid = stopQuoteFresh &&
                                    proposedStopLoss != null && proposedStopLoss.isFinite() && proposedStopLoss > 0.0 &&
                                    currentStopLoss.isFinite() &&
                                    if (selectedStopSide == "BUY")
                                        (currentStopLoss <= 0.0 || proposedStopLoss > currentStopLoss) && proposedStopLoss < (selectedStopQuote?.bid ?: Double.NaN)
                                    else
                                        selectedStopSide == "SELL" &&
                                            (currentStopLoss <= 0.0 || proposedStopLoss < currentStopLoss) && proposedStopLoss > (selectedStopQuote?.ask ?: Double.NaN)
                        Card(
                            modifier = Modifier.fillMaxWidth().testTag("mt5_position_stop_tighten_card"),
                            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                            border = BorderStroke(1.dp, WarningAmber.copy(alpha = 0.35f))
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Text("PROTECT AN OPEN POSITION", color = WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text("TIGHTEN SL ONLY · A stop can only move closer to market. Existing TP is preserved; widening/removing protection is blocked.", color = TextSecondary, fontSize = 9.sp)
                                val stopEditCount = stopEditPositions?.length() ?: 0
                                for (positionIndex in 0 until stopEditCount) {
                                    val item = stopEditPositions?.optJSONObject(positionIndex) ?: continue
                                    val itemTicket = item.optString("ticket")
                                    val itemSymbol = item.optString("symbol")
                                    val itemSide = item.optString("direction").uppercase()
                                    val itemStop = item.optDouble("stop_loss", 0.0)
                                    val itemTp = item.optDouble("take_profit", 0.0)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("$itemSide $itemSymbol · ticket $itemTicket", color = TextPrimary, fontSize = 10.sp)
                                            Text("Current SL $itemStop · TP $itemTp", color = TextSecondary, fontSize = 9.sp)
                                        }
                                        OutlinedButton(
                                            enabled = !bridgeBusy && !bridgeCommandPending,
                                            onClick = {
                                                positionStopTicket = itemTicket
                                                positionStopDraft = ""
                                            },
                                            modifier = Modifier.testTag("mt5_select_position_for_stop_$itemTicket")
                                        ) { Text(if (positionStopTicket == itemTicket) "SELECTED" else "SELECT", fontSize = 9.sp) }
                                    }
                                }
                                OutlinedTextField(
                                    value = positionStopTicket,
                                    onValueChange = { positionStopTicket = it },
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_position_stop_ticket"),
                                    label = { Text("Selected MT5 position ticket") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                                OutlinedTextField(
                                    value = positionStopDraft,
                                    onValueChange = { positionStopDraft = it },
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_position_new_stop"),
                                    label = { Text("New tighter stop-loss price") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                                )
                                Button(
                                    enabled = actionsReady && selectedStopPosition != null && stopSideValid && (selectedAccountMode != "LIVE" || verifiedRemoteSnapshotForBot?.liveAuthorized == true) &&
                                        !bridgeCommandPending,
                                    modifier = Modifier.fillMaxWidth().testTag("mt5_position_stop_review"),
                                    onClick = { showPositionStopConfirm = true }
                                ) { Text("REVIEW TIGHTER STOP", fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                                if (selectedAccountMode == "LIVE" && verifiedRemoteSnapshotForBot?.liveAuthorized != true) {
                                    Text("LIVE PROTECTION EDIT BLOCKED · arm the current account-bound LIVE lease first.", color = WarningAmber, fontSize = 9.sp)
                                }
                                if (positionStopTicket.isNotBlank() && selectedStopPosition == null) {
                                    Text("The selected ticket is not in the current verified open-position snapshot.", color = WarningAmber, fontSize = 9.sp)
                                }
                            }
                        }
                        if (showPositionStopConfirm) AlertDialog(
                            onDismissRequest = { if (!bridgeBusy) showPositionStopConfirm = false },
                            title = { Text("Confirm stop-loss tightening?") },
                            text = {
                                Text(
                                    "${selectedBrokerBrand} ${selectedAccountMode} · ${currentBrokerSnapshot?.actualLogin} @ ${currentBrokerSnapshot?.actualServer}\n" +
                                    "${selectedStopSide} ${selectedStopPosition?.optString("symbol", "—")} · ticket ${positionStopTicket}\n" +
                                    "Current SL ${currentStopLoss} → proposed SL ${positionStopDraft}\n" +
                                    "TP ${selectedStopPosition?.optString("take_profit", "unavailable")} will remain unchanged.\n\n" +
                                    "This request can only tighten protection. It cannot widen/remove a stop or change TP. The Windows EA re-checks both position identifiers, current SL, broker quote and stop/freeze levels before applying it."
                                )
                            },
                            confirmButton = {
                                TextButton(enabled = !bridgeBusy && !bridgeCommandPending, onClick = {
                                    showPositionStopConfirm = false
                                    if (bridgeBusy || bridgeCommandPending) return@TextButton
                                    bridgeBusy = true
                                    coroutineScope.launch {
                                        try {
                                            val fresh = bridgeClient.state()
                                            bridgeSnapshot = fresh
                                            val stop = positionStopDraft.toDoubleOrNull()
                                                ?: error("New stop-loss price is invalid.")
                                            val config = MT5RemoteBridgeClient.positionStopTightenConfig(
                                                fresh, positionStopTicket, stop
                                            )
                                            sendBridgeTradeCommand(
                                                bridgeClient, "TIGHTEN_POSITION_SL", config, emptyList(),
                                                bridgeSecrets, bridgeProfileKey,
                                                { bridgeBusy = it }, { bridgeCommandPending = it },
                                                { bridgePendingId = it }, { bridgePendingAction = it },
                                                { bridgePendingServerId = it }, { bridgeTradePendingTickets = it },
                                                { bridgeMessage = it }
                                            )
                                        } catch (e: Exception) {
                                            bridgeMessage = "Position stop edit was not sent. Existing stop-loss and take-profit values remain unchanged."
                                            bridgeBusy = false
                                        }
                                    }
                                }) { Text("TIGHTEN SL") }
                            },
                            dismissButton = { TextButton(onClick = { showPositionStopConfirm = false }) { Text("CANCEL") } }
                        )

                        if (showManualOrderConfirm) AlertDialog(
                            onDismissRequest = { if (!bridgeBusy) showManualOrderConfirm = false },
                            title = { Text(if (selectedAccountMode == "DEMO") "Confirm DEMO Order?" else "REAL MONEY ORDER — CONFIRM?") },
                            text = {
                                Text(
                                    "${selectedBrokerBrand} ${selectedAccountMode} · ${currentBrokerSnapshot?.actualLogin} @ ${currentBrokerSnapshot?.actualServer}\n" +
                                    "${phoneOrderSymbol} · " +
                                    "${if (manualOrderSide == "BUY") "ASK ${phoneAsk}" else "BID ${phoneBid}"}\n" +
                                    "Volume ${manualOrderVolume} lots · SL ${manualOrderStopLoss} · TP ${manualOrderTakeProfit} · risk ${manualOrderRiskPercent}%\n\n" +
                                    (if (selectedAccountMode == "LIVE") "WARNING: This order can use real money and cause a financial loss. LIVE lease and final account/price/risk checks are required. " else "DEMO only: this order is sent to the selected demo account. ") +
                                    "The Windows MT5 EA rechecks the requested volume against its live risk-, cost-, margin- and broker-step limits. An unsafe size is rejected; a queued request is not a fill."
                                )
                            },
                            confirmButton = {
                                TextButton(enabled = !bridgeBusy && !bridgeCommandPending, onClick = {
                                    showManualOrderConfirm = false
                                    if (bridgeBusy || bridgeCommandPending) return@TextButton
                                    bridgeBusy = true
                                    coroutineScope.launch {
                                        try {
                                            val fresh = bridgeClient.state()
                                            bridgeSnapshot = fresh
                                            val risk = manualOrderRiskPercent.toDoubleOrNull()
                                                ?: error("Risk percentage is invalid.")
                                            val volume = manualOrderVolume.toDoubleOrNull()
                                                ?: error("Volume is invalid.")
                                            val sl = manualOrderStopLoss.toDoubleOrNull()
                                                ?: error("Stop-loss price is invalid.")
                                            val tp = manualOrderTakeProfit.toDoubleOrNull()
                                                ?: error("Take-profit price is invalid.")
                                            val config = MT5RemoteBridgeClient.marketOrderConfig(
                                                fresh, manualOrderSide, sl, tp, risk, volume
                                            )
                                            sendBridgeTradeCommand(
                                                bridgeClient, "PLACE_MARKET_ORDER", config, emptyList(),
                                                bridgeSecrets, bridgeProfileKey,
                                                { bridgeBusy = it }, { bridgeCommandPending = it },
                                                { bridgePendingId = it }, { bridgePendingAction = it },
                                                { bridgePendingServerId = it }, { bridgeTradePendingTickets = it },
                                                { bridgeMessage = it },
                                                balanceBefore = { balance -> bridgeBalanceBeforeAction = balance; bridgeBalanceAfterAction = null }
                                            )
                                        } catch (e: Exception) {
                                            bridgeMessage = "MT5 order request could not be confirmed. Check broker order history before sending another request."
                                            bridgeBusy = false
                                        }
                                    }
                                }) { Text("SEND TO MT5") }
                            },
                            dismissButton = { TextButton(onClick = { showManualOrderConfirm = false }) { Text("CANCEL") } }
                        )
                    }
                    if (verifiedActionSnapshot != null) {
                        val verifiedOrders = verifiedActionSnapshot.activeOrders.orEmpty()
                        Text("PENDING ORDERS (${verifiedOrders.size})", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("mt5_pending_orders_section"))
                        if (verifiedOrders.isEmpty()) Text("No pending orders confirmed for this account.", color = TextSecondary, fontSize = 10.sp)
                        verifiedOrders.forEach { order ->
                            val orderTicket = MT5RemoteBridgeClient.exactIdentifier(order, "ticket")
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${order.optString("direction", "TYPE UNKNOWN")} ${order.optString("symbol", "?")} · ticket ${orderTicket ?: "unavailable"} · ${order.optString("state", "state unavailable")}", color = TextPrimary, fontSize = 10.sp)
                                    Text("Remaining ${order.optString("remaining_volume", "unavailable")} · SL ${order.optString("stop_loss", "unavailable")} · TP ${order.optString("take_profit", "unavailable")} · EA ownership ${if (order.opt("managed_by_ea") is Boolean) if (order.optBoolean("managed_by_ea")) "MANAGED" else "NOT MANAGED" else "UNVERIFIED"}", color = TextSecondary, fontSize = 9.sp)
                                }
                                OutlinedButton(
                                    enabled = actionsReady && orderTicket != null,
                                    modifier = Modifier.testTag("mt5_cancel_order_${orderTicket ?: "unavailable"}"),
                                    onClick = {
                                    if (bridgeBusy || bridgeCommandPending || orderTicket == null) return@OutlinedButton
                                    bridgeBusy = true
                                    coroutineScope.launch {
                                        try {
                                            val fresh = bridgeClient.state(); bridgeSnapshot = fresh
                                            val config = MT5RemoteBridgeClient.actionConfig(fresh, "CANCEL_PENDING_SELECTED", listOf(orderTicket))
                                            sendBridgeTradeCommand(bridgeClient, "CANCEL_PENDING_SELECTED", config, listOf(orderTicket), bridgeSecrets, bridgeProfileKey,
                                                { bridgeBusy = it }, { bridgeCommandPending = it }, { bridgePendingId = it }, { bridgePendingAction = it }, { bridgePendingServerId = it }, { bridgeTradePendingTickets = it }, { bridgeMessage = it })
                                        } catch (_: Exception) { bridgeMessage = "Order cancellation is not confirmed. Refresh the broker snapshot before another action."; bridgeBusy = false }
                                    }
                                }) { Text("CANCEL", fontSize = 9.sp) }
                            }
                        }
                        val managedTicketsAvailable = MT5RemoteBridgeClient.managedOrderTicketList(verifiedActionSnapshot)
                        val orderOwnershipKnown = verifiedActionSnapshot.activeOrders != null && verifiedActionSnapshot.activeOrders.orEmpty().all {
                            it.has("managed_by_ea") && it.opt("managed_by_ea") is Boolean
                        }
                        OutlinedButton(
                            enabled = actionsReady && managedTicketsAvailable != null,
                            modifier = Modifier.testTag("mt5_cancel_ea_pending_orders"),
                            onClick = {
                                if (bridgeBusy || bridgeCommandPending || managedTicketsAvailable == null) return@OutlinedButton
                                bridgeBusy = true
                                coroutineScope.launch {
                                    try {
                                        val fresh = bridgeClient.state(); bridgeSnapshot = fresh
                                        val tickets = MT5RemoteBridgeClient.managedOrderTicketList(fresh)
                                            ?: error("Fresh EA-owned pending-order identifiers are unavailable.")
                                        val config = MT5RemoteBridgeClient.actionConfig(fresh, "CANCEL_EA_PENDING")
                                        sendBridgeTradeCommand(bridgeClient, "CANCEL_EA_PENDING", config, tickets, bridgeSecrets, bridgeProfileKey,
                                            { bridgeBusy = it }, { bridgeCommandPending = it }, { bridgePendingId = it }, { bridgePendingAction = it }, { bridgePendingServerId = it }, { bridgeTradePendingTickets = it }, { bridgeMessage = it })
                                    } catch (_: Exception) { bridgeMessage = "EA pending-order cancellation is not confirmed. Refresh the broker snapshot before another action."; bridgeBusy = false }
                                }
                            }
                        ) {
                            Text(
                                text = when {
                                    !orderOwnershipKnown -> "CANCEL EA PENDING ORDERS — OWNERSHIP UNKNOWN"
                                    managedTicketsAvailable == null -> "CANCEL EA PENDING ORDERS — NONE CONFIRMED"
                                    else -> "CANCEL EA PENDING ORDERS (${managedTicketsAvailable.size})"
                                },
                                fontSize = 9.sp
                            )
                        }
                        val verifiedPositions = verifiedActionSnapshot.positions.orEmpty()
                        ManagedMt5AccountMetrics(currentBrokerSnapshot, "positions")
                        Text("OPEN POSITIONS (${verifiedPositions.size})", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("mt5_open_positions_section"))
                        if (verifiedPositions.isEmpty()) Text("No open positions confirmed for this account.", color = TextSecondary, fontSize = 10.sp)
                        verifiedPositions.forEach { position ->
                            val positionTicket = MT5RemoteBridgeClient.exactIdentifier(position, "ticket")
                            val positionId = MT5RemoteBridgeClient.exactIdentifier(position, "position_id")
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${position.optString("direction", "TYPE UNKNOWN")} ${position.optString("symbol", "?")} · ticket ${positionTicket ?: "unavailable"}", color = TextPrimary, fontSize = 10.sp)
                                    Text("Volume ${position.optString("volume", "unavailable")} · P/L ${position.optString("floating_profit", "unavailable")} · SL ${position.optString("stop_loss", "unavailable")} · TP ${position.optString("take_profit", "unavailable")} · EA ownership ${if (position.opt("managed_by_ea") is Boolean) if (position.optBoolean("managed_by_ea")) "MANAGED" else "NOT MANAGED" else "UNVERIFIED"}", color = TextSecondary, fontSize = 9.sp)
                                }
                                OutlinedButton(
                                    enabled = actionsReady && positionId != null,
                                    modifier = Modifier.testTag("mt5_close_position_${positionId ?: "unavailable"}"),
                                    onClick = {
                                    if (bridgeBusy || bridgeCommandPending || positionId == null) return@OutlinedButton
                                    bridgeBusy = true
                                    coroutineScope.launch {
                                        try {
                                            val fresh = bridgeClient.state(); bridgeSnapshot = fresh
                                            val config = MT5RemoteBridgeClient.actionConfig(fresh, "CLOSE_POSITION_SELECTED", listOf(positionId))
                                            sendBridgeTradeCommand(bridgeClient, "CLOSE_POSITION_SELECTED", config, listOf(positionId), bridgeSecrets, bridgeProfileKey,
                                                { bridgeBusy = it }, { bridgeCommandPending = it }, { bridgePendingId = it }, { bridgePendingAction = it }, { bridgePendingServerId = it }, { bridgeTradePendingTickets = it }, { bridgeMessage = it })
                                        } catch (_: Exception) { bridgeMessage = "Position close is not confirmed. Check the broker snapshot before another action."; bridgeBusy = false }
                                    }
                                }) { Text("CLOSE", fontSize = 9.sp) }
                            }
                        }
                        val currentPositionIds = MT5RemoteBridgeClient.positionIdList(verifiedActionSnapshot)
                        val currentOrderTickets = MT5RemoteBridgeClient.orderTicketList(verifiedActionSnapshot)
                        val accountHasExposure = currentPositionIds?.isNotEmpty() == true || currentOrderTickets?.isNotEmpty() == true
                        Button(
                            enabled = actionsReady && currentPositionIds != null && currentOrderTickets != null &&
                                accountHasExposure && closeoutPendingHeartbeat.isBlank() && !closeoutInProgress && !bridgeBusy && !bridgeCommandPending,
                            onClick = { if (actionsReady && currentPositionIds != null && verifiedActionSnapshot.activeOrders != null) showCloseAllDialog = true },
                            modifier = Modifier.fillMaxWidth().testTag("mt5_stop_all_close_all")
                        ) {
                            when {
                                closeoutInProgress -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Text("STOPPING AND CLOSING…", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                                closeoutPendingHeartbeat.isNotBlank() -> Text(
                                    "UNRESOLVED — WAITING FOR MT5 CONFIRMATION; DO NOT RETRY",
                                    fontSize = 9.sp, fontWeight = FontWeight.Bold, color = WarningAmber
                                )
                                else -> Text("STOP ALL + CLOSE ALL", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    } else {
                        Text("PENDING ORDERS · UNAVAILABLE", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("mt5_pending_orders_section"))
                        Text("Order actions require a fresh, verified terminal snapshot.", color = WarningAmber, fontSize = 10.sp)
                        OutlinedButton(enabled = false, onClick = {}, modifier = Modifier.testTag("mt5_cancel_ea_pending_orders")) { Text("CANCEL EA PENDING ORDERS") }
                        Text("OPEN POSITIONS · UNAVAILABLE", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("mt5_open_positions_section"))
                        Text("Position actions require a fresh, verified terminal snapshot.", color = WarningAmber, fontSize = 10.sp)
                        Button(enabled = false, onClick = {}, modifier = Modifier.fillMaxWidth().testTag("mt5_stop_all_close_all")) { Text("STOP ALL + CLOSE ALL — VERIFY CONNECTION", fontSize = 10.sp) }
                    }
                    if (showCloseAllDialog) AlertDialog(
                        onDismissRequest = { if (!bridgeBusy) showCloseAllDialog = false },
                        title = { Text("STOP ALL + CLOSE ALL?") },
                        text = { Text("Account ${actionSnapshot?.actualLogin?.takeIf { it.isNotBlank() } ?: "unverified"} @ ${actionSnapshot?.actualServer?.takeIf { it.isNotBlank() } ?: "unverified"} · profile $selectedAccountMode · positions ${actionSnapshot?.positions?.size ?: "unavailable"} · pending orders ${actionSnapshot?.activeOrders?.size ?: "unavailable"}. This blocks new Bot entries, cancels every pending order and closes every open position, including profitable and losing positions. Irreversible. No success is shown until a fresh MT5 heartbeat confirms zero positions and zero pending orders.") },
                        confirmButton = { TextButton(enabled = !bridgeBusy && !bridgeCommandPending &&
                            closeoutPendingHeartbeat.isBlank() && !closeoutInProgress, onClick = {
                            showCloseAllDialog = false
                            if (bridgeBusy || bridgeCommandPending || closeoutPendingHeartbeat.isNotBlank() || closeoutInProgress) return@TextButton
                            bridgeBusy = true
                            closeoutInProgress = true
                            coroutineScope.launch {
                                val startedAt = android.os.SystemClock.elapsedRealtime()
                                try {
                                    kotlinx.coroutines.withTimeout(15_000L) {
                                        val initial = bridgeClient.state()
                                        require(initial.snapshotsValid && initial.heartbeatFresh &&
                                            initial.positions != null && initial.activeOrders != null) {
                                            "Complete fresh MT5 positions and pending-order snapshots are required."
                                        }
                                        val initialHeartbeat = initial.raw.optString("last_heartbeat_at", "")
                                        require(initialHeartbeat.isNotBlank()) { "Starting MT5 heartbeat missing; no close commands were sent." }
                                        val orderTickets = MT5RemoteBridgeClient.orderTicketList(initial)
                                            ?: error("Pending-order ticket snapshot is incomplete or ambiguous.")
                                        val positionCount = initial.positions.size
                                        check(bridgeSecrets.saveMT5BridgeCloseoutPending(bridgeProfileKey, initialHeartbeat)) {
                                            "Secure close-out latch could not be saved; no close commands were sent."
                                        }
                                        closeoutPendingHeartbeat = initialHeartbeat
                                        val stopResult = runCatching {
                                            bridgeClient.command(java.util.UUID.randomUUID().toString(), "STOP", JSONObject())
                                        }.getOrNull()
                                        val stopAccepted = stopResult?.queued == true
                                        val ticketFailures = kotlinx.coroutines.supervisorScope {
                                            orderTickets.map { ticket -> async {
                                                runCatching {
                                                    val config = MT5RemoteBridgeClient.actionConfig(initial, "CANCEL_PENDING_SELECTED", listOf(ticket))
                                                    val result = bridgeClient.command(java.util.UUID.randomUUID().toString(), "CANCEL_PENDING_SELECTED", config)
                                                    if (result.queued) null else "$ticket: cancellation was not accepted by the Bridge"
                                                }.getOrElse { "$ticket: close or cancellation was not confirmed" }
                                            } }.awaitAll()
                                        }.filterNotNull().toMutableList()
                                        if (!stopAccepted) ticketFailures.add("STOP: command was not accepted or a fresh STOPPED heartbeat was not confirmed")
                                        var closeAccepted = positionCount == 0
                                        if (positionCount > 0) {
                                            val fresh = bridgeClient.state()
                                            bridgeSnapshot = fresh
                                            require(fresh.snapshotsValid && fresh.heartbeatFresh && fresh.positions != null) {
                                                "Fresh MT5 position snapshot is unavailable after pending-order cancellation."
                                            }
                                            if (fresh.positions.isNotEmpty()) {
                                                val closeResult = runCatching {
                                                    val confirmation = bridgeClient.requestCloseAllConfirmation()
                                                    val config = MT5RemoteBridgeClient.actionConfig(fresh, "CLOSE_ALL", confirmation.tickets, confirmation.token)
                                                    bridgeClient.command(java.util.UUID.randomUUID().toString(), "CLOSE_ALL", config)
                                                }.getOrNull()
                                                closeAccepted = closeResult?.queued == true
                                                if (!closeAccepted) ticketFailures.add("CLOSE_ALL: ${closeResult?.detail?.ifBlank { "request rejected" } ?: "request outcome unknown"}")
                                            } else closeAccepted = true
                                        }
                                        var confirmed = false
                                        while (android.os.SystemClock.elapsedRealtime() - startedAt < 14_500L) {
                                            val observed = bridgeClient.state()
                                            bridgeSnapshot = observed
                                            val lastCommand = observed.raw.optJSONObject("last_command")
                                            val closeResults = lastCommand?.takeIf { it.optString("action") == "CLOSE_ALL" }?.optJSONArray("results")
                                            if (closeResults != null) for (i in 0 until closeResults.length()) {
                                                val item = closeResults.optJSONObject(i) ?: continue
                                                if (item.optString("status") != "APPLIED") {
                                                    val ticketFailure = "${item.optString("ticket", "unknown ticket")}: ${item.optString("message", "broker close not confirmed")}"
                                                    if (ticketFailure !in ticketFailures) ticketFailures.add(ticketFailure)
                                                }
                                            }
                                            val heartbeat = observed.raw.optString("last_heartbeat_at", "")
                                            val identityMatches =
                                                observed.actualAccountMode == selectedAccountMode &&
                                                observed.actualLogin == bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey) &&
                                                observed.actualServer == bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                                            if (heartbeat.isNotBlank() && heartbeat != initialHeartbeat &&
                                                observed.heartbeatFresh && observed.snapshotsValid && identityMatches &&
                                                observed.state == "STOPPED" && observed.positions?.isEmpty() == true &&
                                                observed.activeOrders?.isEmpty() == true && stopAccepted && closeAccepted &&
                                                ticketFailures.isEmpty()) {
                                                confirmed = true
                                                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                                                check(bridgeSecrets.clearMT5BridgeCloseoutPending(bridgeProfileKey)) {
                                                    "Broker confirms empty STOPPED account but the secure latch could not be cleared. Do not retry."
                                                }
                                                closeoutPendingHeartbeat = ""
                                                bridgeMessage = "All Closed - $positionCount trades closed in ${elapsed}ms; ${orderTickets.size} pending orders cancelled."
                                                break
                                            }
                                            delay(150L)
                                        }
                                        check(confirmed) {
                                            "Close-out unresolved: ${ticketFailures.joinToString("; ").ifBlank { "broker confirmation is pending" }}. Keep the Bridge online; do not retry."
                                        }
                                    }
                                } catch (e: Exception) {
                                    bridgeMessage = "Close-out is unresolved. Keep Codespaces online and verify each ticket before another close request."
                                } finally {
                                    closeoutInProgress = false
                                    bridgeBusy = false
                                }
                            }
                        }) { Text("STOP ALL + CLOSE ALL") } },
                        dismissButton = { TextButton(onClick = { showCloseAllDialog = false }) { Text("CANCEL") } }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("PAUSE", "RESUME", "STOP", "EMERGENCY_STOP").forEach { action ->
                            val needsTradingReady = action == "PAUSE" || action == "RESUME"
                            val safetyOverride = bridgeCommandPending && action == "STOP"
                            OutlinedButton(enabled = bridgeMode && (if (needsTradingReady) bridgeReady else bridgeSnapshot?.connected == true) && !bridgeBusy && (!bridgeCommandPending || safetyOverride), onClick = {
                                coroutineScope.launch { sendBridgeCommand(bridgeClient, action, JSONObject(), bridgeSecrets, bridgeProfileKey, { bridgeBusy = it }, { bridgeCommandPending = it }, { bridgePendingId = it }, { bridgePendingAction = it }, { bridgeExpectedState = it }, { bridgeMessage = it }) }
                            }) { Text(action.replace('_', ' '), fontSize = 9.sp) }
                        }
                    }
                    Text("POSITION SAFETY: STOP, PAUSE and EMERGENCY STOP block new entries only. They do not close existing positions or move broker SL/TP; manage open positions directly on the MT5 terminal.", color = WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    if (!viewModel.app.secretsManager.isSecureStorageAvailable) Text("Secure storage unavailable; pairing and app-token persistence are disabled.", color = LossRed, fontSize = 10.sp)
                    if (bridgeMode && !bridgeReady) Text("SETUP REQUIRED — START needs a verified account, connected/trading-ready terminal and fresh heartbeat.", color = LossRed, fontSize = 10.sp)
                    if (bridgeMode && !supportedStrategy) Text("START BLOCKED — selected strategy is not in the managed EA registry.", color = LossRed, fontSize = 10.sp)
                    if (bridgeMode && !validBridgeRisk) Text("START BLOCKED — risk must be finite and greater than 0 and no more than 1%; no clamping is applied.", color = LossRed, fontSize = 10.sp)
                    if (bridgeCommandPending && bridgeMessage.contains("No confirmed response")) Text("UNKNOWN request $bridgePendingId — do not resend. Refresh/reconcile this ID with bridge last_command or recover manually; no duplicate was sent.", color = LossRed, fontSize = 10.sp)
                    Text(if (bridgeMode) "Bridge control operates on the remote terminal; the terminal must stay online independently." else "Bridge mode off; current broker mode unchanged.", color = TextSecondary, fontSize = 10.sp)
                    }
                }
            }
        }
        item {
            val isConnected = if (bridgeMode) bridgeTerminalFresh else brokerConnStatus == BrokerConnectionStatus.CONNECTED
            val statusColor = if (bridgeMode) bridgeStatusColor else when (botSummary.state) {
                BotLifecycleState.ACTIVE_SCANNING -> ProfitGreen
                BotLifecycleState.EXECUTING -> ElectricCyan
                BotLifecycleState.CONNECTING_BROKER -> OrangeAccent
                BotLifecycleState.ERROR -> LossRed
                else -> if (isConnected) ProfitGreen else WarningAmber
            }
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                border = BorderStroke(1.dp, statusColor.copy(alpha = 0.42f))) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)).background(statusColor.copy(alpha = 0.13f)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Memory, contentDescription = null, tint = statusColor, modifier = Modifier.size(19.dp))
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("BOT TERMINAL", fontSize = 9.sp, color = ElectricCyan, fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                            Text("${if (bridgeMode) "MT5 EA" else activeBrokerType.name} · ${if (bridgeMode) selectedAccountMode else "LOCAL"}", fontSize = 16.sp, color = TextPrimary, fontWeight = FontWeight.Black)
                            Text("$activeSymbol · $selectedTimeframe · $selectedStrategyId",
                                fontSize = 9.sp, color = TextSecondary, fontFamily = FontFamily.Monospace)
                        }
                        Box(Modifier.clip(RoundedCornerShape(7.dp)).background(statusColor.copy(alpha = 0.14f))
                            .padding(horizontal = 7.dp, vertical = 4.dp)) {
                            Text(if (isConnected) "CONNECTED" else "OFFLINE", fontSize = 8.sp, color = statusColor,
                                fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                        }
                    }
                    HorizontalDivider(color = CardBorder)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("BOT STATE", fontSize = 9.sp, color = TextSecondary, fontWeight = FontWeight.Bold)
                            Text(
                            if (bridgeMode) bridgeDisplayState
                            else if (botSummary.state == BotLifecycleState.ERROR) "NEEDS ATTENTION"
                            else botSummary.state.name.replace('_', ' '),
                            fontSize = 12.sp, color = statusColor,
                                fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("BROKER", fontSize = 9.sp, color = TextSecondary, fontWeight = FontWeight.Bold)
                            Text(if (bridgeMode) "MT5 EA" else activeBrokerType.name, fontSize = 12.sp, color = TextPrimary,
                                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("RISK LIMIT", fontSize = 9.sp, color = TextSecondary, fontWeight = FontWeight.Bold)
                            Text("${riskPercent}% (max 1%)", fontSize = 12.sp, color = WarningAmber,
                                fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Text(if (bridgeMode) "Account: ${bridgeSnapshot?.actualLogin?.takeIf { bridgeIdentityFresh } ?: "—"} · ${bridgeSnapshot?.actualServer?.takeIf { bridgeIdentityFresh } ?: "server unverified"}"
                        else "Connection: ${brokerConnStatus.name.replace('_', ' ')} · metrics appear when available",
                        fontSize = 9.sp, color = TextSecondary, fontFamily = FontFamily.Monospace)
                    if (bridgeMode) ManagedMt5AccountMetrics(verifiedRemoteSnapshotForBot, "trade")
                    if (bridgeMode) {
                        val liveAccountSnapshot = bridgeSnapshot?.takeIf { bridgeIdentityFresh }
                        val company = liveAccountSnapshot?.raw?.optJSONObject("account")?.optString("company").orEmpty()
                        val leverage = liveAccountSnapshot?.leverage?.let { "1:$it" } ?: "—"
                        Text(
                            "Company: ${company.ifBlank { "—" }} · Currency: ${liveAccountSnapshot?.currency?.ifBlank { "—" } ?: "—"} · Leverage: $leverage · Mode: $selectedAccountMode",
                            fontSize = 9.sp, color = TextSecondary, fontFamily = FontFamily.Monospace
                        )
                    }
                    val verifiedLocalMetrics = accountMetrics.takeIf { !bridgeMode && isConnected }
                    val verifiedBridgeMetrics = verifiedRemoteSnapshotForBot.takeIf { bridgeMode }
                    val currency = verifiedBridgeMetrics?.currency ?: verifiedLocalMetrics?.currency.orEmpty()
                    val balance = verifiedBridgeMetrics?.balance ?: verifiedLocalMetrics?.balance
                    val equity = verifiedBridgeMetrics?.equity ?: verifiedLocalMetrics?.equity
                    val freeMargin = verifiedBridgeMetrics?.freeMargin ?: verifiedLocalMetrics?.freeMargin
                    val positionCount = if (bridgeMode) verifiedBridgeMetrics?.positions?.size else openPositions.size.takeIf { isConnected }
                    val liveMt5MetricsAvailable = verifiedBridgeMetrics?.let { snapshot ->
                        snapshot.actualAccountMode == "LIVE" && snapshot.terminalConnected && snapshot.heartbeatFresh &&
                            listOf(snapshot.balance, snapshot.equity, snapshot.margin, snapshot.freeMargin, snapshot.marginLevel)
                                .all { value -> value?.isFinite() == true } && snapshot.positions != null
                    } == true
                    if (bridgeMode && selectedAccountMode == "LIVE" && !liveMt5MetricsAvailable) {
                        Text("MT5 NOT CONNECTED — balance/margin data is not confirmed by the live MT5 terminal.",
                            color = LossRed, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("live_mt5_metrics_unavailable"))
                    }
                    if (bridgeMode && bridgeBalanceBeforeAction != null && bridgeBalanceAfterAction != null) {
                        val before = bridgeBalanceBeforeAction!!
                        val after = bridgeBalanceAfterAction!!
                        Text("Balance before/after: $currency ${String.format(java.util.Locale.US, "%.2f", before)} → $currency ${String.format(java.util.Locale.US, "%.2f", after)} · MT5 Bridge",
                            color = ElectricCyan, fontSize = 9.sp, modifier = Modifier.testTag("mt5_balance_before_after"))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        StatChip(if (bridgeMode && selectedAccountMode == "LIVE") "REAL BALANCE" else "BALANCE", balance?.let { "$currency ${String.format(java.util.Locale.US, "%.2f", it)}" } ?: "—",
                            Modifier.weight(1f), TextPrimary)
                        StatChip("EQUITY", equity?.let { "$currency ${String.format(java.util.Locale.US, "%.2f", it)}" } ?: "—",
                            Modifier.weight(1f), TextPrimary)
                        StatChip("MARGIN", verifiedBridgeMetrics?.margin?.let { "$currency ${String.format(java.util.Locale.US, "%.2f", it)}" } ?: "—", Modifier.weight(1f), TextPrimary)
                        StatChip("FREE MARGIN", freeMargin?.let { "$currency ${String.format(java.util.Locale.US, "%.2f", it)}" } ?: "—",
                            Modifier.weight(1f), TextPrimary)
                        StatChip("POSITIONS", positionCount?.toString() ?: "—",
                            Modifier.weight(0.8f), ElectricCyan)
                    }
                    if (bridgeMode && selectedAccountMode == "LIVE") {
                        val marginLevel = verifiedBridgeMetrics?.marginLevel?.takeIf { it.isFinite() }
                        Text("MARGIN LEVEL: ${marginLevel?.let { String.format(java.util.Locale.US, "%.2f%%", it) } ?: "—"} · OPEN POSITIONS: ${positionCount?.toString() ?: "—"}",
                            color = if (liveMt5MetricsAvailable) TextSecondary else LossRed, fontSize = 9.sp,
                            modifier = Modifier.testTag("live_mt5_margin_level"))
                    }
                }
            }
        }
        item {
            DerivDemoAccountCard(viewModel)
        }
        // Master Bot Control Card
        item {
            val derivServiceActive = DerivBotServiceStatePolicy.isSwitchChecked(derivServiceState)
            val isRunning = if (bridgeMode) bridgeDisplayState in setOf("RUNNING", "PAUSED") else if (activeBrokerType == BrokerType.DERIV) derivServiceActive else botSummary.isRunning || botActive
            val bridgeFresh = bridgeTerminalFresh
            val bridgeReady = bridgeTerminalReady
            val bridgeCanStart = bridgeReady && closeoutPendingHeartbeat.isBlank() && !closeoutInProgress &&
                (bridgeSnapshot?.state == "READY" || bridgeSnapshot?.state == "STOPPED")
            val supportedStrategy = selectedStrategyId in StrategyRegistry.managedStrategyIds
            val validBridgeRisk = MT5RemoteBridgeClient.isValidRiskPercent(riskPercent)
            val derivExecutionMode = activeBrokerType == BrokerType.DERIV
            val derivSymbolSupported = DerivMultiplierRules.isSupportedUnderlying(activeSymbol)
            val statusColor = if (bridgeMode) bridgeStatusColor else if (activeBrokerType == BrokerType.DERIV) when (derivServiceState) {
                "RUNNING" -> ProfitGreen
                "CONNECTING", "RECONCILING", "PAUSED" -> OrangeAccent
                "ERROR" -> LossRed
                else -> TextSecondary
            } else when (botSummary.state) {
                BotLifecycleState.ACTIVE_SCANNING -> ProfitGreen
                BotLifecycleState.EXECUTING -> CyanPrimary
                BotLifecycleState.CONNECTING_BROKER -> OrangeAccent
                BotLifecycleState.ERROR -> LossRed
                else -> if (isRunning) ProfitGreen else TextSecondary
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, if (isRunning) statusColor.copy(alpha = 0.6f) else TabBorder),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("bot_master_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                            )
                            Text(
                                text = "BOT STATUS: ${if (bridgeMode) bridgeDisplayState else if (activeBrokerType == BrokerType.DERIV) derivServiceStateLabel(derivServiceState) else if (botSummary.state == BotLifecycleState.ERROR) "NEEDS ATTENTION" else botSummary.state.name.replace('_', ' ')}",
                                fontWeight = FontWeight.Black,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = statusColor
                            )
                        }

                        Switch(
                            checked = isRunning,
                            enabled = if (bridgeMode) (!bridgeBusy && !bridgeCommandPending && (if (isRunning) bridgeFresh else bridgeCanStart && supportedStrategy && validBridgeRisk)) else if (derivExecutionMode) {
                                if (isRunning) DerivBotServiceStatePolicy.canStop(derivServiceState)
                                else DerivBotServiceStatePolicy.canStart(derivServiceState)
                            } else true,
                            onCheckedChange = { active ->
                                if (active && !AppSecurityGuard.authorizeSensitiveAction()) {
                                    statusMessage = "REAUTHENTICATION REQUIRED — authenticate before starting or resuming trading."
                                    (reportContext as? com.example.MainActivity)?.showBiometricPrompt()
                                } else if (bridgeMode) coroutineScope.launch {
                                    bridgeBusy = true
                                    val action = if (active) "START" else "STOP"
                                    val config = JSONObject()
                                        .put("strategy", selectedStrategyId)
                                        .put("symbols", JSONArray().put("AUTO"))
                                        .put("timeframes", JSONArray().put("M5").put("M15").put("M30").put("H1").put("H4").put("D1"))
                                        .put("risk_percent", riskPercent)
                                        .put("max_daily_loss_percent", TradingSafetyLimits.MAX_DAILY_LOSS_PERCENT)
                                        .put("max_concurrent_positions", TradingSafetyLimits.MAX_CONCURRENT_POSITIONS)
                                    if (active && !supportedStrategy) { bridgeMessage = "Blocked: selected strategy is not in the managed EA registry."; bridgeBusy = false; return@launch }
                                    if (active && (!MT5RemoteBridgeClient.isValidRiskPercent(riskPercent))) { bridgeMessage = "Blocked: risk must be finite and in (0, 1]%; no clamping applied."; bridgeBusy = false; return@launch }
                                    if (active && !bridgeCanStart) { bridgeMessage = "Blocked: verified account must be READY or STOPPED with a fresh, trade-authorized heartbeat."; bridgeBusy = false; return@launch }
                                    sendBridgeCommand(bridgeClient, action, config, bridgeSecrets, bridgeProfileKey, { bridgeBusy = it }, { bridgeCommandPending = it }, { bridgePendingId = it }, { bridgePendingAction = it }, { bridgeExpectedState = it }, { bridgeMessage = it })
                                } else if (derivExecutionMode) {
                                    if (active) {
                                        when {
                                            derivAccount == null || !DerivMultiplierRules.isVerifiedAccount(derivAccount) -> statusMessage = "START BLOCKED — verify the selected active Deriv account first."
                                            derivAccount?.mode == "real" && !bridgeSecrets.isDerivRealExecutionEnabled() -> statusMessage = "START BLOCKED — ARM LIVE TRADING for ${derivAccount?.loginId} first."
                                            !derivSymbolSupported -> statusMessage = "START BLOCKED — $activeSymbol is a Forex/CFD symbol, not a supported Deriv Multiplier underlying. Select an available synthetic index."
                                            else -> {
                                                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                                                    androidx.core.content.ContextCompat.checkSelfPermission(reportContext, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                                                ) {
                                                    notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                                }
                                                DerivDemoBotService.start(reportContext, activeSymbol, selectedStrategyId, selectedTimeframe)
                                                statusMessage = "START REQUESTED — waiting for the foreground service to verify the selected ${derivAccount?.mode?.uppercase()} account and broker state."
                                            }
                                        }
                                    } else {
                                        DerivDemoBotService.stop(reportContext)
                                        statusMessage = "STOP REQUESTED — no new entry requests will be generated; known contracts remain broker-tracked."
                                    }
                                } else viewModel.setBotStatus(active) { success, err ->
                                    statusMessage = if (success) { if (active) "24/7 Surveillance Engine activated" else "Surveillance stopped" } else err ?: "Failed to change engine state"
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = DarkBackground,
                                checkedTrackColor = ProfitGreen,
                                uncheckedThumbColor = TextSecondary,
                                uncheckedTrackColor = DarkSurfaceVariant
                            ),
                            modifier = Modifier.testTag("bot_toggle_switch")
                        )
                    }

                    HorizontalDivider(color = TabBorder)
                    if (derivExecutionMode) {
                        Text(
                            "DERIV MULTIPLIER: ${derivServiceStateLabel(derivServiceState)} · supports only MULTUP/MULTDOWN on a verified DEMO or explicitly armed REAL synthetic account. Forex/CFD plans and MT5 execution remain blocked.",
                            color = WarningAmber,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                    }

                    // Last Action & Logs
                    Text(
                        text = "LAST ACTION: ${botSummary.lastAction}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TextPrimary
                    )

                    if (botSummary.lastError != null) {
                        Text(
                            text = "Bot action needs attention. Check the account status and broker history before another action.",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = LossRed
                        )
                    }

                    val msg = statusMessage
                    if (msg != null) {
                        Text(
                            text = msg,
                            fontSize = 10.sp,
                            color = CyanPrimary
                        )
                    }
                }
            }
        }

        // Target Pair Selection & Autonomous Balance & Free Margin Audit
        item {
            val dynamicAnalysis by viewModel.currentDynamicAnalysis.collectAsStateWithLifecycle()
            val ticker = viewModel.tickers.collectAsStateWithLifecycle().value[activeSymbol]
            val cmp = ticker?.price?.takeIf { it.isFinite() && it > 0.0 && viewModel.isDataFresh(activeSymbol) } ?: 0.0
            val isBullish = (dynamicAnalysis?.direction ?: "BUY").contains("BUY", true) || (dynamicAnalysis?.direction ?: "").contains("LONG", true)
            val effectiveEntry = if (dynamicAnalysis != null && dynamicAnalysis!!.entry > 0.0) dynamicAnalysis!!.entry else cmp
            val effectiveSl = if (dynamicAnalysis != null && dynamicAnalysis!!.stopLoss > 0.0) dynamicAnalysis!!.stopLoss else 0.0
            val effectiveTp1 = if (dynamicAnalysis != null && dynamicAnalysis!!.tp1 > 0.0) dynamicAnalysis!!.tp1 else 0.0
            val effectiveTp2 = dynamicAnalysis?.tp2 ?: 0.0
            val effectiveTp3 = dynamicAnalysis?.tp3 ?: 0.0

            var reqMarginState by remember(activeSymbol, cmp, brokerConnStatus, bridgeMode) { mutableStateOf(0.0) }
            var reqMarginVerified by remember(activeSymbol, cmp, brokerConnStatus, bridgeMode) { mutableStateOf(false) }
            LaunchedEffect(activeSymbol, cmp, brokerConnStatus, bridgeMode) {
                reqMarginState = 0.0
                reqMarginVerified = false
                if (cmp <= 0.0 || !cmp.isFinite()) return@LaunchedEffect
                // A local margin result is verified only when returned by a connected broker.
                // Remote MT5 performs its own final margin check in the EA before each order.
                if (!bridgeMode && brokerConnStatus == BrokerConnectionStatus.CONNECTED) {
                    val result = runCatching { activeBrokerGateway.calculateRequiredMargin(activeSymbol, 0.01) }.getOrNull()
                    val margin = result?.getOrNull()
                    if (result?.isSuccess == true && margin != null && margin.isFinite() && margin > 0.0) {
                        reqMarginState = margin
                        reqMarginVerified = true
                    }
                }
            }

            val availablePairs = listOf("EUR/USD", "GBP/USD", "XAU/USD", "BTC/USD", "NAS100", "SPX500", "USD/JPY", "USD/CAD", "USD/CHF")

            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().testTag("bot_pair_margin_audit_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "BOT INSTRUMENT SELECTION & MARGIN CHECK",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = ElectricCyan
                            )
                            Text(
                                text = "Select a pair • broker-confirmed margin is required for a pass state",
                                fontSize = 10.sp,
                                color = TextSecondary
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background((when {
                                    reqMarginVerified -> ProfitGreen
                                    bridgeMode && verifiedRemoteSnapshotForBot != null -> ElectricCyan
                                    else -> WarningAmber
                                }).copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = when {
                                    reqMarginVerified -> "BROKER VERIFIED"
                                    bridgeMode && verifiedRemoteSnapshotForBot != null -> "MT5 EA CHECKS MARGIN"
                                    else -> "UNVERIFIED"
                                },
                                fontSize = 8.sp,
                                color = when {
                                    reqMarginVerified -> ProfitGreen
                                    bridgeMode && verifiedRemoteSnapshotForBot != null -> ElectricCyan
                                    else -> WarningAmber
                                },
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    Text(
                        text = "1. TARGET TRADING INSTRUMENT",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary
                    )

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(availablePairs) { pair ->
                            val isSelected = pair == activeSymbol
                            FilterChip(
                                selected = isSelected,
                                onClick = { viewModel.selectBotTicker(pair) },
                                label = {
                                    Text(
                                        text = pair,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ElectricCyan,
                                    selectedLabelColor = DarkBackground,
                                    containerColor = DarkSurfaceVariant,
                                    labelColor = TextPrimary
                                ),
                                modifier = Modifier.testTag("bot_pair_chip_$pair")
                            )
                        }
                    }

                    Text("2. BOT STRATEGY • changes apply on the next explicit start", fontSize = 9.sp,
                        fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = TextSecondary)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(StrategyRegistry.allStrategies.filter { it.botExecutionEligible }) { strategy ->
                            FilterChip(
                                selected = selectedStrategyId == strategy.id,
                                onClick = { viewModel.selectBotStrategy(strategy.id) },
                                label = { Text(strategy.name, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                                modifier = Modifier.testTag("bot_strategy_chip_${strategy.id}")
                            )
                        }
                    }

                    Text("3. BOT PRIMARY TIMEFRAME • running Bot keeps its captured timeframe", fontSize = 9.sp,
                        fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = TextSecondary)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(listOf("M15", "M30", "H1", "H4", "D1", "W1")) { timeframe ->
                            FilterChip(
                                selected = selectedTimeframe == timeframe,
                                onClick = { viewModel.selectBotTimeframe(timeframe) },
                                label = { Text(timeframe, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                                modifier = Modifier.testTag("bot_timeframe_chip_$timeframe")
                            )
                        }
                    }

                    Text("4. BOT RISK PER TRADE • hard maximum 1%", fontSize = 9.sp,
                        fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.25, 0.5, 1.0).forEach { risk ->
                            FilterChip(
                                selected = riskPercent == risk,
                                onClick = { viewModel.setBotRiskPercent(risk) },
                                label = { Text("$risk%", fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                                modifier = Modifier.testTag("bot_risk_chip_$risk")
                            )
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    Text(
                        text = "5. ACCOUNT BALANCE, EQUITY & AUTO LOT AUDIT",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary
                    )

                    val remoteMetrics = bridgeSnapshot.takeIf { snapshot ->
                        bridgeMode && isUsableMt5Snapshot(
                            snapshot, selectedAccountMode,
                            bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey),
                            bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey)
                        )
                    }
                    val localMetricsVerified = !bridgeMode && brokerConnStatus == BrokerConnectionStatus.CONNECTED && accountMetrics != null
                    val localFreeMargin = if (localMetricsVerified) accountMetrics!!.freeMargin.takeIf { it.isFinite() && it >= 0.0 } else null
                    val remoteFreeMargin = remoteMetrics?.freeMargin?.takeIf { it.isFinite() && it >= 0.0 }
                    val verifiedFreeMargin = remoteFreeMargin ?: localFreeMargin
                    val freeMarginVal = verifiedFreeMargin ?: 0.0
                    val marginAccountVerified = verifiedFreeMargin != null
                    val verifiedBalance = remoteMetrics?.balance?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: if (localMetricsVerified) accountMetrics!!.balance.takeIf { it.isFinite() && it >= 0.0 } else null
                    val verifiedEquity = remoteMetrics?.equity?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: if (localMetricsVerified) accountMetrics!!.equity.takeIf { it.isFinite() && it >= 0.0 } else null
                    val verifiedLeverage = remoteMetrics?.leverage ?: if (localMetricsVerified) accountMetrics!!.leverage.takeIf { it > 0 } else null
                    val sizingInputsVerified = verifiedFreeMargin != null && cmp > 0.0 &&
                        effectiveEntry.isFinite() && effectiveEntry > 0.0 && effectiveSl.isFinite() && effectiveSl > 0.0
                    val sizedResult = remember(activeSymbol, verifiedFreeMargin, riskPercent, effectiveEntry, effectiveSl, sizingInputsVerified) {
                        if (sizingInputsVerified) viewModel.sizeFor(activeSymbol, verifiedFreeMargin!!, riskPercent, effectiveEntry, effectiveSl) else null
                    }
                    val lotDisplay = when {
                        verifiedFreeMargin == null -> "UNVERIFIED"
                        !sizingInputsVerified -> "PLAN / PRICE REQUIRED"
                        sizedResult is com.destinedfx.core.risk.SizingResult.Sized -> "%.2f Lots".format(sizedResult.lots)
                        else -> "BLOCKED"
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        StatChip(
                            label = "BALANCE",
                            value = verifiedBalance?.let { String.format(java.util.Locale.US, "%,.2f", it) } ?: "UNVERIFIED",
                            modifier = Modifier.weight(1f),
                            color = if (verifiedBalance != null) TextPrimary else WarningAmber
                        )
                        StatChip(
                            label = "EQUITY",
                            value = verifiedEquity?.let { String.format(java.util.Locale.US, "%,.2f", it) } ?: "UNVERIFIED",
                            modifier = Modifier.weight(1f),
                            color = if (verifiedEquity != null) TextPrimary else WarningAmber
                        )
                        StatChip(
                            label = "LEVERAGE",
                            value = verifiedLeverage?.let { "1:${it}" } ?: "UNVERIFIED",
                            modifier = Modifier.weight(1f),
                            color = if (verifiedLeverage != null) CyanPrimary else WarningAmber
                        )
                        StatChip(
                            label = "AUTO LOT",
                            value = lotDisplay,
                            modifier = Modifier.weight(1f),
                            color = ElectricCyan
                        )
                    }

                    val isMarginSafe = marginAccountVerified && reqMarginVerified && verifiedFreeMargin != null &&
                        verifiedFreeMargin >= reqMarginState && reqMarginState > 0.0
                    val marginStatusColor = when {
                        isMarginSafe -> ProfitGreen
                        marginAccountVerified && reqMarginVerified -> LossRed
                        bridgeMode && verifiedRemoteSnapshotForBot != null -> ElectricCyan
                        else -> WarningAmber
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(marginStatusColor.copy(alpha = 0.12f))
                            .border(1.dp, marginStatusColor.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when {
                                    !marginAccountVerified -> "MARGIN UNVERIFIED • FRESH ACCOUNT SNAPSHOT REQUIRED"
                                    !reqMarginVerified && bridgeMode && verifiedRemoteSnapshotForBot != null -> "MT5 EA VALIDATES MARGIN BEFORE EVERY ORDER"
                                    !reqMarginVerified -> "REQUIRED MARGIN UNVERIFIED • BROKER CHECK REQUIRED"
                                    isMarginSafe -> "BROKER MARGIN CHECK PASSED"
                                    else -> "INSUFFICIENT FREE MARGIN"
                                },
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = marginStatusColor
                            )
                            Text(
                                text = when {
                                    !marginAccountVerified -> "No fresh account-bound free-margin snapshot is available. Saved capital is never treated as live free margin."
                                    !reqMarginVerified && bridgeMode && verifiedRemoteSnapshotForBot != null -> "Free margin is from a fresh verified MT5 snapshot. The remote EA must confirm required margin at the actual order boundary; this panel does not declare an entry safe."
                                    !reqMarginVerified -> "Required margin could not be verified by the connected broker. No margin pass is declared."
                                    isMarginSafe -> "Verified free margin (${String.format(java.util.Locale.US, "%.2f", freeMarginVal)}) covers broker-reported required margin (${String.format(java.util.Locale.US, "%.2f", reqMarginState)}). The terminal still performs final risk checks."
                                    else -> "Verified free margin (${String.format(java.util.Locale.US, "%.2f", freeMarginVal)}) is below broker-reported required margin (${String.format(java.util.Locale.US, "%.2f", reqMarginState)}). New entries must remain blocked."
                                },
                                fontSize = 10.sp,
                                color = TextPrimary
                            )
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    Text(
                        text = "3. BOT ENTRY, STOP LOSS & TARGET PLAN",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        color = TextSecondary
                    )

                    if (effectiveEntry > 0.0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(DarkSurfaceVariant).padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text("ENTRY / CMP", fontSize = 8.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                Text(formatPrice(effectiveEntry, activeSymbol), fontSize = 11.sp, color = TextPrimary, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                            }
                            Column(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(DarkSurfaceVariant).padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text("STOP LOSS", fontSize = 8.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                Text(if (effectiveSl > 0.0) formatPrice(effectiveSl, activeSymbol) else "AWAITING SMC", fontSize = 11.sp, color = LossRed, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                            }
                            Column(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(DarkSurfaceVariant).padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text("TP1", fontSize = 8.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                Text(if (effectiveTp1 > 0.0) formatPrice(effectiveTp1, activeSymbol) else "AWAITING SMC", fontSize = 11.sp, color = ProfitGreen, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                            }
                        }

                        if (effectiveTp2 > 0.0 || effectiveTp3 > 0.0) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (effectiveTp2 > 0.0) {
                                    Column(
                                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(DarkSurfaceVariant).padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text("TP2 (EXTENDED)", fontSize = 8.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                        Text(formatPrice(effectiveTp2, activeSymbol), fontSize = 11.sp, color = ProfitGreen, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                                    }
                                }
                                if (effectiveTp3 > 0.0) {
                                    Column(
                                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(DarkSurfaceVariant).padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text("TP3 (RUNWAY)", fontSize = 8.sp, color = TextSecondary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                        Text(formatPrice(effectiveTp3, activeSymbol), fontSize = 11.sp, color = ProfitGreen, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }

                        Text(
                            text = "Break-Even Guidance: Shift Stop Loss to Entry (${formatPrice(effectiveEntry, activeSymbol)}) once price reaches TP1.",
                            fontSize = 9.5.sp,
                            color = ElectricCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else {
                        Text(
                            text = "Awaiting market quote and analysis setup for $activeSymbol...",
                            fontSize = 10.sp,
                            color = WarningAmber
                        )
                    }
                }
            }
        }

        // Engine Safeguards & Quantitative Controls
        item {
            val capital by viewModel.accountCapital.collectAsStateWithLifecycle()
            val strat by viewModel.activeStrategy.collectAsStateWithLifecycle()
            val nfpArmed by viewModel.nfpProtectionArmed.collectAsStateWithLifecycle()
            val isHalted by viewModel.showHaltNotification.collectAsStateWithLifecycle()
            val isMultiScanning by viewModel.isMultiTimeframeAnalysisScanning.collectAsStateWithLifecycle()
            val consensusStatus by viewModel.multiTimeframeAnalysisStatus.collectAsStateWithLifecycle()

            InsightCard("ENGINE SAFEGUARDS & QUANT CONTROLS") {
                InsightLine("Active Strategy", strat)
                val verifiedDisplayBalance = verifiedRemoteSnapshotForBot?.balance?.takeIf { it.isFinite() && it >= 0.0 }
                if (verifiedDisplayBalance != null) {
                    InsightLine(
                        "Verified MT5 Balance",
                        "${verifiedRemoteSnapshotForBot?.currency?.takeIf { it.isNotBlank() } ?: "Currency"} ${java.lang.String.format(java.util.Locale.US, "%.2f", verifiedDisplayBalance)}"
                    )
                } else {
                    InsightLine("MT5 Broker Balance", "UNAVAILABLE — fresh authenticated terminal snapshot required")
                    InsightLine(
                        "Configured sizing capital (not broker data)",
                        java.lang.String.format(java.util.Locale.US, "%.2f", capital)
                    )
                }
                InsightLine("NFP Safeguard", if (nfpArmed) "ARMED (High-Impact Guard Active)" else "DISARMED")
                InsightLine("News / Halt Guard", if (isHalted) "HALTED (News Filter Lock)" else "No engine halt; broker/risk checks still apply")
                InsightLine("Deterministic MTF Scan", if (isMultiScanning) "SCANNING (H1 / M15 / H4)" else consensusStatus)
                if (isHalted) {
                    Text(
                        text = "Trading halted due to high-impact economic event window.",
                        color = LossRed,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // HARDENED APP SHIELD & HIGH-IMPACT NEWS PROTECTION
        item {
            val context = LocalContext.current
            val isSecureStorageAvailable by viewModel.secureStorageAvailable.collectAsStateWithLifecycle()
            val secReport = remember(isSecureStorageAvailable) {
                AppSecurityGuard.auditAppSecurity(context, isSecureStorageAvailable)
            }
            val newsAlert by HighImpactNewsSentry.sentryAlert.collectAsStateWithLifecycle()
            var autoExitNewsEnabled by remember { mutableStateOf(true) }

            // Periodically check high-impact news for selected asset
            LaunchedEffect(activeSymbol, brokerConnStatus) {
                while (true) {
                    try {
                        HighImpactNewsSentry.auditAndProtectPositions(
                            symbol = activeSymbol,
                            gateway = activeBrokerGateway,
                            calendarResult = null, // Will use cached/real calendar if available
                            autoExitEnabled = autoExitNewsEnabled
                        )
                    } catch (_: Exception) {}
                    kotlinx.coroutines.delay(10_000L)
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, ProfitGreen.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("app_security_news_shield_card")
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.Shield, contentDescription = null, tint = ProfitGreen, modifier = Modifier.size(20.dp))
                            Text(
                                text = "HARDENED APP SHIELD & NEWS SENTRY",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = ProfitGreen
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(ProfitGreen.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "SHIELD ACTIVE",
                                fontSize = 8.sp,
                                color = ProfitGreen,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    Text(
                        text = secReport.statusMessage,
                        fontSize = 10.sp,
                        color = TextPrimary,
                        fontFamily = FontFamily.Monospace
                    )

                    HorizontalDivider(color = CardBorder)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("HIGH-IMPACT NEWS SENTRY", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = ElectricCyan)
                            Text("Auto-exit positions on high impact releases (NFP, CPI, FOMC)", fontSize = 9.sp, color = TextSecondary)
                        }
                        Switch(
                            checked = autoExitNewsEnabled,
                            onCheckedChange = { autoExitNewsEnabled = it },
                            colors = SwitchDefaults.colors(checkedThumbColor = DarkBackground, checkedTrackColor = ElectricCyan)
                        )
                    }

                    newsAlert?.let { alert ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(LossRed.copy(alpha = 0.15f))
                                .border(1.dp, LossRed.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = alert.detailMessage,
                                fontSize = 10.sp,
                                color = LossRed,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // MetaTrader 5 Native Architecture: Account Management, Real Balance & Direct Broker Gateway
        item {
            var showBrokerSearchDialog by remember { mutableStateOf(false) }
            var brokerSearchQuery by remember { mutableStateOf("") }
            var savePasswordChecked by remember(bridgeProfileKey) { mutableStateOf(bridgeSecrets.isManagedMT5AccountPasswordSaveEnabled(bridgeProfileKey)) }
            var showOpenDemoDialog by remember { mutableStateOf(false) }
            var showOpenRealDialog by remember { mutableStateOf(false) }

            var selectedLeverage by remember { mutableStateOf(viewModel.app.secretsManager.getMT5Leverage().takeIf { it > 0 } ?: 0) }
            var expandedLeverage by remember { mutableStateOf(false) }
            val currentSessionStatus = viewModel.app.secretsManager.getMT5SessionStatus()
            val hasSavedLogin = bridgeSecrets.getManagedMT5AccountLogin(bridgeProfileKey).isNotBlank() && bridgeSecrets.getManagedMT5AccountServer(bridgeProfileKey).isNotBlank()
            val isSessionExpired = currentSessionStatus == "SESSION_EXPIRED"
            var isEditingCredentials by remember(bridgeProfileKey) {
                mutableStateOf(!hasSavedLogin || bridgeSecrets.isMT5ProfileReauthenticationRequired(bridgeProfileKey))
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, Color(0xFF2196F3).copy(alpha = 0.6f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("mt5_native_login_card")
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.AccountBalance, contentDescription = null, tint = Color(0xFF2196F3), modifier = Modifier.size(20.dp))
                            Text(
                                text = "FBS / EXNESS / DERIV / HFM • MT5 ACCOUNT ARCHITECTURE",
                                fontWeight = FontWeight.Black,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF2196F3)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF2196F3).copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "DESTINEDFX MANAGED BRIDGE",
                                fontSize = 8.sp,
                                color = Color(0xFF2196F3),
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    // Session Expiry Alert Banner
                    if (isSessionExpired) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = LossRed.copy(alpha = 0.15f)),
                            border = BorderStroke(1.dp, LossRed.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth().testTag("mt5_session_expired_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp).fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Warning, contentDescription = null, tint = LossRed, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text("MANAGED SESSION EXPIRED", fontSize = 11.sp, fontWeight = FontWeight.Black, color = LossRed)
                                        Text("Managed execution authorization expired for account ${viewModel.getMT5Login()}. Re-enter credentials to provision it again.", fontSize = 9.sp, color = TextPrimary)
                                    }
                                }
                                Button(
                                    onClick = {
                                        brokerConnectionMessage = "Re-enter broker credentials and consent to reconnect through the DestinedFX managed bridge."
                                        isEditingCredentials = true
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White),
                                    shape = RoundedCornerShape(6.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("RE-ENTER", fontSize = 10.sp, fontWeight = FontWeight.Black)
                                }
                            }
                        }
                    }

                    // Active MT5 Account Overview (Official MT5 Account Card)
                    if (!bridgeMode && brokerConnStatus == BrokerConnectionStatus.CONNECTED && accountMetrics != null && !isEditingCredentials) {
                        val activeLogin = viewModel.getMT5Login()
                        val activeServer = viewModel.getMT5BrokerServer()
                        val verifiedMetrics = accountMetrics!!
                        val bal = verifiedMetrics.balance
                        val eq = verifiedMetrics.equity
                        val margin = verifiedMetrics.margin
                        val freeMargin = verifiedMetrics.freeMargin
                        val marginLevel = verifiedMetrics.marginLevel
                        val ccy = verifiedMetrics.currency

                        Card(
                            colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth().testTag("active_mt5_account_card")
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = activeServer,
                                            fontWeight = FontWeight.Black,
                                            fontSize = 13.sp,
                                            color = TextPrimary
                                        )
                                        Text(
                                            text = "Account: $activeLogin",
                                            fontSize = 11.sp,
                                            color = TextSecondary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                .background(if (selectedAccountMode == "LIVE") ProfitGreen.copy(alpha = 0.2f) else ElectricCyan.copy(alpha = 0.2f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = "MODE NOT VERIFIED",
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = ElectricCyan
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(DarkBackground)
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = if (verifiedMetrics.leverage > 0) "1:${verifiedMetrics.leverage}" else "Leverage unavailable",
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = TextSecondary
                                            )
                                        }
                                    }
                                }

                                HorizontalDivider(color = CardBorder)

                                // Account Financial Metrics (Real Balance & Live Floating Equity)
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column {
                                        Text("Balance:", fontSize = 9.sp, color = TextSecondary)
                                        Text(
                                            text = "$${String.format(java.util.Locale.US, "%,.2f", bal)} $ccy",
                                            fontWeight = FontWeight.Black,
                                            fontSize = 13.sp,
                                            color = TextPrimary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Equity (Floating):", fontSize = 9.sp, color = TextSecondary)
                                        Text(
                                            text = "$${String.format(java.util.Locale.US, "%,.2f", eq)} $ccy",
                                            fontWeight = FontWeight.Black,
                                            fontSize = 13.sp,
                                            color = if (eq >= bal) ProfitGreen else LossRed,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }

                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column {
                                        Text("Free Margin:", fontSize = 9.sp, color = TextSecondary)
                                        Text(
                                            text = if (freeMargin.isFinite()) "$${String.format(java.util.Locale.US, "%,.2f", freeMargin)}" else "Unavailable",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = ElectricCyan,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("Margin Used:", fontSize = 9.sp, color = TextSecondary)
                                        Text(
                                            text = if (margin.isFinite()) "$${String.format(java.util.Locale.US, "%,.2f", margin)}" else "Unavailable",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = TextPrimary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Margin Level:", fontSize = 9.sp, color = TextSecondary)
                                        Text(
                                            text = if (margin.isFinite() && marginLevel.isFinite() && margin > 0.0) "${String.format(java.util.Locale.US, "%.1f", marginLevel)}%" else "—",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = if (marginLevel.isFinite() && marginLevel >= 100.0) ProfitGreen else TextSecondary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }

                                HorizontalDivider(color = CardBorder)

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Box(
                                            modifier = Modifier.size(8.dp).clip(CircleShape).background(if (brokerConnStatus == BrokerConnectionStatus.CONNECTED) ProfitGreen else LossRed)
                                        )
                                        Text(
                                            text = if (brokerConnStatus == BrokerConnectionStatus.CONNECTED) "Connected (Real Quotes)" else "Offline",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (brokerConnStatus == BrokerConnectionStatus.CONNECTED) ProfitGreen else TextSecondary
                                        )
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { isEditingCredentials = true },
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
                                            shape = RoundedCornerShape(6.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text("Change Settings", fontSize = 10.sp)
                                        }

                                        Button(
                                            onClick = {
                                                coroutineScope.launch {
                                                    activeBrokerGateway.disconnect()
                                                    isEditingCredentials = true
                                                }
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = DarkSurface, contentColor = LossRed),
                                            shape = RoundedCornerShape(6.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.testTag("bot_disconnect_button")
                                        ) {
                                            Text("Disconnect", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                        TextButton(
                                            onClick = {
                                                coroutineScope.launch {
                                                    activeBrokerGateway.disconnect()
                                                    viewModel.app.secretsManager.clearMT5Credentials()
                                                    mt5LoginInput = ""
                                                    mt5PasswordInput = ""
                                                    mt5ServerInput = ""
                                                    isEditingCredentials = true
                                                }
                                            },
                                            modifier = Modifier.testTag("bot_remove_mt5_account")
                                        ) {
                                            Text("Remove", fontSize = 10.sp, color = LossRed)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Broker Login & Configuration Inputs (Only shown when editing or disconnected)
                    if (isEditingCredentials || brokerConnStatus != BrokerConnectionStatus.CONNECTED) {
                        // Top Broker Company Search Header
                        Row(
                            modifier = Modifier.fillMaxWidth().background(DarkSurfaceVariant, RoundedCornerShape(8.dp)).padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.Business, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(20.dp))
                                Column {
                                    Text(selectedBrokerCompanyName, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                                    Text("Select your broker; enter the exact server issued for this account", fontSize = 9.sp, color = TextSecondary)
                                }
                            }
                            Button(
                                onClick = { showBrokerSearchDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.testTag("search_broker_button")
                            ) {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Find Broker", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        // Open Demo / Real Helper Row
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Card(
                                onClick = { showOpenDemoDialog = true },
                                colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).testTag("open_demo_account_card")
                            ) {
                                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Default.School, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text("Open Demo Account", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                                        Text("Open via your broker", fontSize = 8.5.sp, color = TextSecondary)
                                    }
                                }
                            }

                            Card(
                                onClick = { showOpenRealDialog = true },
                                colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).testTag("open_real_account_card")
                            ) {
                                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Default.TrendingUp, contentDescription = null, tint = ProfitGreen, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text("Open Real Account", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                                        Text("Live trading verification", fontSize = 8.5.sp, color = TextSecondary)
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = CardBorder)

                        Text(
                            text = "LOGIN TO YOUR MT5 ACCOUNT",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF2196F3),
                            fontFamily = FontFamily.Monospace
                        )

                        // Mode Selector: DEMO vs REAL
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !isConnectingBroker && !bridgeBusy && !bridgeCommandPending &&
                                    closeoutPendingHeartbeat.isBlank() && !closeoutInProgress,
                                onClick = { selectBridgeProfile("DEMO") },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selectedAccountMode == "DEMO") Color(0xFFFFD54F) else DarkSurfaceVariant,
                                    contentColor = if (selectedAccountMode == "DEMO") Color(0xFF3E2723) else TextSecondary
                                ),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.weight(1f).height(38.dp)
                            ) {
                                Text("DEMO ACCOUNT", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            Button(
                                enabled = !isConnectingBroker && !bridgeBusy && !bridgeCommandPending &&
                                    closeoutPendingHeartbeat.isBlank() && !closeoutInProgress,
                                onClick = { selectBridgeProfile("LIVE") },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selectedAccountMode == "LIVE") Color(0xFFD32F2F) else DarkSurfaceVariant,
                                    contentColor = if (selectedAccountMode == "LIVE") Color.White else TextSecondary
                                ),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.weight(1f).height(38.dp)
                            ) {
                                Text("REAL ACCOUNT", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        // Account / Client ID Input
                        OutlinedTextField(
                            value = mt5LoginInput, onValueChange = { mt5LoginInput = it.filter(Char::isDigit) },
                            label = { Text("Trade account / Client ID") },
                            placeholder = { Text("e.g. 50123456") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            enabled = !isConnectingBroker,
                            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("bot_mt5_login")
                        )

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("MASTER" to "MASTER · TRADING", "INVESTOR" to "INVESTOR · READ ONLY").forEach { (access, label) ->
                                OutlinedButton(onClick = { mt5AccessType = access }, modifier = Modifier.weight(1f)) {
                                    Text(label, fontSize = 9.sp, color = if (mt5AccessType == access) ElectricCyan else TextSecondary)
                                }
                            }
                        }
                        Text(if (mt5AccessType == "INVESTOR") "Investor access can view account data but cannot trade. START will remain blocked." else "Master access permits trading; START remains blocked until a live terminal is verified.", fontSize = 9.sp, color = WarningAmber)
                        OutlinedTextField(
                            value = mt5PasswordInput,
                            onValueChange = { mt5PasswordInput = it },
                            label = { Text("MT5 trading password") },
                            placeholder = { Text("Enter the master trading password") },
                            visualTransformation = if (showMt5Password) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            enabled = !isConnectingBroker,
                            modifier = Modifier.fillMaxWidth().testTag("bot_mt5_password"),
                            trailingIcon = {
                                IconButton(onClick = { showMt5Password = !showMt5Password }) {
                                    Icon(if (showMt5Password) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = if (showMt5Password) "Hide password" else "Show password")
                                }
                            }
                        )
                        OutlinedTextField(
                            value = mt5InvestorPasswordInput,
                            onValueChange = { mt5InvestorPasswordInput = it },
                            label = { Text("Investor password (optional)") },
                            placeholder = { Text("Used for read-only INVESTOR access when supplied") },
                            visualTransformation = if (showMt5Password) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("bot_mt5_investor_password")
                        )
                        Text(
                            "For INVESTOR access, the optional investor password is preferred when provided. The bridge independently blocks all trading commands for INVESTOR profiles.",
                            fontSize = 9.sp, color = TextSecondary
                        )
                        Text("The selected account mode is checked against the authenticated MT5 terminal before trading is enabled.", fontSize = 9.sp, color = TextSecondary)
                        OutlinedTextField(
                            value = mt5ServerInput,
                            onValueChange = { mt5ServerInput = it },
                            label = { Text("Exact MT5 server") },
                            placeholder = { Text("Enter the server issued by your broker") },
                            modifier = Modifier.fillMaxWidth().testTag("bot_mt5_server"),
                            singleLine = true
                        )

                        Text("Server names are not guessed or prefilled. Listed broker names are discovery aids only; the managed terminal must authenticate the exact server you enter.", fontSize = 9.sp, color = WarningAmber)
                        Text("TRANSACTION COST MODEL", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                        Text("Choose the model that matches your broker's published pricing. Incorrect cost inputs can make risk calculations unsafe.", fontSize = 9.sp, color = WarningAmber)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(
                                listOf("OBSERVED_ROUND_TURN" to "Observed history", "CONFIGURED_ROUND_TURN" to "Round-turn commission"),
                                listOf("CONFIGURED_PER_SIDE" to "Per-side commission", "ZERO_COMMISSION_SPREAD_ONLY" to "Zero commission + spread")
                            ).forEach { group ->
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    group.forEach { (model, label) ->
                                        OutlinedButton(
                                            onClick = {
                                                mt5CostModel = model
                                                if (model == "OBSERVED_ROUND_TURN") {
                                                    mt5CommissionPerLot = ""
                                                    mt5CostEvidence = ""
                                                }
                                            },
                                            modifier = Modifier.weight(1f),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = if (mt5CostModel == model) ElectricCyan else TextSecondary)
                                        ) {
                                            Text(if (mt5CostModel == model) "✓ $label" else label, fontSize = 8.sp, maxLines = 2)
                                        }
                                    }
                                }
                            }
                        }
                        if (mt5CostModel == "CONFIGURED_ROUND_TURN" || mt5CostModel == "CONFIGURED_PER_SIDE") {
                            OutlinedTextField(
                                value = mt5CommissionPerLot,
                                onValueChange = { mt5CommissionPerLot = it.filter { ch -> ch.isDigit() || ch == '.' } },
                                label = { Text(if (mt5CostModel == "CONFIGURED_PER_SIDE") "Commission per side / 1.00 lot" else "Round-turn commission / 1.00 lot") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("bot_cost_commission")
                            )
                        }
                        if (mt5CostModel != "OBSERVED_ROUND_TURN") {
                            OutlinedTextField(
                                value = mt5CostEvidence,
                                onValueChange = { mt5CostEvidence = it.filter { ch -> ch.code >= 32 && ch.code != 127 }.take(512) },
                                label = { Text("Broker pricing evidence reference") },
                                placeholder = { Text("Official schedule / contract-spec section") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("bot_cost_evidence")
                            )
                            Text("Use an actual broker fee schedule or contract specification you have checked. This reference text is not independently verified by the app. Amounts are in account currency per standard lot.", fontSize = 9.sp, color = TextSecondary)
                        } else {
                            Text("Observed-history mode requires representative completed EA trades on this symbol; a fresh account may be blocked until valid history exists.", fontSize = 9.sp, color = TextSecondary)
                        }
                        Text("Balance, equity, margin, currency and leverage appear only after a verified broker account snapshot.", fontSize = 9.sp, color = TextSecondary)
                        // Leverage Selector
                        Box(modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = "1:$selectedLeverage",
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("Account Leverage") },
                                trailingIcon = {
                                    IconButton(onClick = { expandedLeverage = !expandedLeverage }) {
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag("bot_mt5_leverage"),
                                singleLine = true
                            )
                            DropdownMenu(
                                expanded = expandedLeverage,
                                onDismissRequest = { expandedLeverage = false },
                                modifier = Modifier.fillMaxWidth(0.85f)
                            ) {
                                listOf(100, 200, 500, 1000).forEach { lev ->
                                    DropdownMenuItem(
                                        text = { Text("1:$lev", fontWeight = FontWeight.Bold) },
                                        onClick = {
                                            selectedLeverage = lev
                                            expandedLeverage = false
                                        }
                                    )
                                }
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(checked = managedCredentialConsent, onCheckedChange = { managedCredentialConsent = it })
                            Text("I consent to send these broker credentials over HTTPS to DestinedFX managed execution for encrypted storage and MT5 terminal login.", fontSize = 10.sp, color = TextPrimary)
                        }

                        // Local password persistence remains opt-in and separate from hosted credential storage consent.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Checkbox(
                                checked = savePasswordChecked,
                                onCheckedChange = { savePasswordChecked = it },
                                colors = CheckboxDefaults.colors(checkedColor = Color(0xFF2196F3))
                            )
                            Text("Also save password on this device", fontSize = 11.sp, color = TextPrimary)
                        }

                        // Prominent MT5 Blue Login Button (#2196F3)
                        Button(
                            onClick = {
                                if (isConnectingBroker || bridgeBusy || bridgeCommandPending ||
                                    closeoutPendingHeartbeat.isNotBlank()) return@Button
                                if (mt5LoginInput.isBlank()) {
                                    brokerConnectionMessage = "Please enter your Trade Account / Login ID."
                                    return@Button
                                }
                                val selectedTerminalPassword = if (mt5AccessType == "INVESTOR") {
                                    mt5InvestorPasswordInput.trim().ifBlank { mt5PasswordInput }
                                } else {
                                    mt5PasswordInput
                                }
                                if (selectedTerminalPassword.isBlank()) {
                                    brokerConnectionMessage = "Enter a password for the selected MT5 access profile."
                                    return@Button
                                }
                                if (mt5ServerInput.isBlank()) {
                                    brokerConnectionMessage = "Please enter or select a broker server."
                                    return@Button
                                }
                                if (!managedCredentialConsent) {
                                    brokerConnectionMessage = "Consent is required before sending credentials to managed execution."
                                    return@Button
                                }
                                val selectedCostModel = mt5CostModel
                                val selectedCommission = when (selectedCostModel) {
                                    "OBSERVED_ROUND_TURN", "ZERO_COMMISSION_SPREAD_ONLY" -> 0.0
                                    else -> mt5CommissionPerLot.trim().toDoubleOrNull()
                                }
                                val selectedCostEvidence = if (selectedCostModel == "OBSERVED_ROUND_TURN") "" else mt5CostEvidence.trim()
                                if (selectedCommission == null || !selectedCommission.isFinite() || selectedCommission < 0.0) {
                                    brokerConnectionMessage = "Enter a valid finite commission value from the broker's pricing schedule."
                                    return@Button
                                }
                                if (selectedCostModel in setOf("CONFIGURED_ROUND_TURN", "CONFIGURED_PER_SIDE") && selectedCommission <= 0.0) {
                                    brokerConnectionMessage = "Configured commission must be greater than zero; choose zero-commission mode only when broker pricing confirms it."
                                    return@Button
                                }
                                if (selectedCostModel == "ZERO_COMMISSION_SPREAD_ONLY" && selectedCommission != 0.0) {
                                    brokerConnectionMessage = "Zero-commission mode must use a commission value of zero."
                                    return@Button
                                }
                                if (selectedCostModel != "OBSERVED_ROUND_TURN" && (selectedCostEvidence.length < 8 || selectedCostEvidence.any { ch -> ch.code < 32 || ch.code == 127 })) {
                                    brokerConnectionMessage = "Enter a reference to the actual broker pricing or contract specification (at least 8 characters)."
                                    return@Button
                                }
                                val activity = reportContext as? MainActivity
                                if (activity == null) {
                                    brokerConnectionMessage = "Authentication is unavailable; sensitive action denied."
                                    return@Button
                                }
                                isConnectingBroker = true
                                activity.requestSensitiveAuthentication(
                                    onSuccess = {
                                        brokerConnectionMessage = null
                                        coroutineScope.launch {
                                    val secret = selectedTerminalPassword
                                    try {
                                        if (!bridgeClient.managedConfigured()) {
                                            brokerConnectionMessage = "CONFIGURATION_REQUIRED"
                                        } else {
                                            bridgeMode = true
                                            val snapshot = bridgeClient.registerManagedAccount(
                                                mt5LoginInput, secret, mt5ServerInput, mt5AccessType, managedCredentialConsent,
                                                savePasswordChecked, selectedCostModel, selectedCommission, selectedCostEvidence,
                                                ownerBootstrapCodeInput.trim()
                                            )
                                            check(bridgeSecrets.setMT5ProfileReauthenticationRequired(bridgeProfileKey, false)) {
                                                "Secure profile reauthentication state could not be cleared; trading remains disabled."
                                            }
                                            bridgeMode = true
                                            runCatching { MT5AccountSessionService.start(reportContext) }
                                            bridgeSnapshot = snapshot
                                            bridgeMessage = snapshot.managedState.ifBlank { "PROVISIONING" }
                                            brokerConnectionMessage = "${snapshot.managedState.ifBlank { "PROVISIONING" }} — broker connection is not confirmed until a fresh authenticated EA heartbeat."
                                            isEditingCredentials = false
                                        }
                                    } catch (e: Exception) {
                                        val bridgeFailure = e as? MT5RemoteBridgeClient.BridgeHttpException
                                            brokerConnectionMessage = com.example.ui.UiErrorMessages.brokerLogin(
                                                bridgeFailure?.safeDescription,
                                                bridgeFailure?.safeDescription
                                            )
                                    } finally {
                                        ownerBootstrapCodeInput = ""
                                        mt5PasswordInput = ""
                                        mt5InvestorPasswordInput = ""
                                        managedCredentialConsent = false
                                        isConnectingBroker = false
                                    }
                                        }
                                    },
                                    onFailure = { message ->
                                        brokerConnectionMessage = message
                                        isConnectingBroker = false
                                    }
                                )
                            },
                            enabled = !isConnectingBroker && !bridgeBusy && !bridgeCommandPending &&
                                closeoutPendingHeartbeat.isBlank() && !closeoutInProgress,
                            modifier = Modifier.fillMaxWidth().height(50.dp).testTag("bot_connect_mt5"),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2196F3),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            if (isConnectingBroker) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                            } else {
                                Text("CONNECT", fontWeight = FontWeight.Black, fontSize = 14.sp, letterSpacing = 1.sp)
                            }
                        }
                    }

                    // Search listed broker/server suggestions Dialog
                    if (showBrokerSearchDialog) {
                        AlertDialog(
                            onDismissRequest = { showBrokerSearchDialog = false },
                            title = { Text("Listed broker names", fontWeight = FontWeight.Bold) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Names are not verification. No server, demo login, or execution capability is assumed until the managed MT5 terminal returns a fresh authenticated heartbeat.", fontSize = 10.sp, color = WarningAmber)
                                    OutlinedTextField(
                                        value = brokerSearchQuery,
                                        onValueChange = { brokerSearchQuery = it },
                                        label = { Text("Choose FBS, Exness, Deriv MT5 or HFM") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    val results = remember(brokerSearchQuery) {
                                        com.example.data.broker.BrokerDirectory.searchBrokers(brokerSearchQuery)
                                    }
                                    LazyColumn(modifier = Modifier.height(260.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        items(results) { broker ->
                                            Card(
                                                onClick = {
                                                    selectedBrokerBrand = broker.brandId
                                                    bridgeSecrets.saveSelectedMT5BrokerBrand(broker.brandId)
                                                    if (mt5ServerInput.isBlank()) {
                                                        mt5ServerInput = broker.servers.firstOrNull().orEmpty()
                                                    }
                                                    showBrokerSearchDialog = false
                                                },
                                                colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                    Text(broker.name, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = ElectricCyan)
                                                    Text("Listed only · enter the exact broker-issued server manually", fontSize = 9.sp, color = TextSecondary)
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showBrokerSearchDialog = false }) {
                                    Text("Close")
                                }
                            }
                        )
                    }

                    // Open Demo / Real Account Dialogs
                    if (showOpenDemoDialog) {
                        AlertDialog(
                            onDismissRequest = { showOpenDemoDialog = false },
                            title = { Text("Open Demo Account") },
                            text = { Text("Demo accounts must be created through your broker. This app cannot create or simulate an account.") },
                            confirmButton = { TextButton(onClick = { showOpenDemoDialog = false }) { Text("OK") } },
                            dismissButton = {
                                TextButton(onClick = { showOpenDemoDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    if (showOpenRealDialog) {
                        AlertDialog(
                            onDismissRequest = { showOpenRealDialog = false },
                            title = { Text("Open Real Account") },
                            text = { Text("Real trading accounts with $selectedBrokerCompanyName require verification and live deposits through your broker portal. Enter your verified account credentials and exact starting balance once issued.") },
                            confirmButton = {
                                TextButton(onClick = {
                                    showOpenRealDialog = false
                                    selectBridgeProfile("LIVE")
                                }) { Text("OK") }
                            }
                        )
                    }

                    brokerConnectionMessage?.let { message ->
                        Text(
                            text = message, fontSize = 10.sp,
                            color = if (message.contains("failed", true) || message.contains("error", true)) LossRed else ElectricCyan,
                            lineHeight = 15.sp, modifier = Modifier.testTag("bot_broker_connection_status")
                        )
                    }
                }
            }
        }

        // Target Configuration Parameters Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, TabBorder),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "AUTONOMOUS PARAMETERS & SAFETY CONSTRAINTS",
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = CyanPrimary
                    )

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Instrument:", fontSize = 11.sp, color = TextSecondary)
                        Text(activeSymbol, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Strategy:", fontSize = 11.sp, color = TextSecondary)
                        Text(selectedStrategyId, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Timeframe:", fontSize = 11.sp, color = TextSecondary)
                        Text(selectedTimeframe, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Max Risk per Trade:", fontSize = 11.sp, color = TextSecondary)
                        Text("${riskPercent}% (Capped strictly <= 1.0%)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProfitGreen)
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Minimum Executable RR:", fontSize = 11.sp, color = TextSecondary)
                        Text("1:2.0 (Absolute minimum)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProfitGreen)
                    }
                }
            }
        }

        // MetaTrader 5 Instant 1-Tap Market Execution (One-Click Trading)
        item {
            val currentTicker = tickers[activeSymbol]
            val currentPrice = currentTicker?.price ?: 0.0
            val bidPrice = currentTicker?.bid ?: currentPrice
            val askPrice = currentTicker?.ask ?: currentPrice
            val spreadVal = if (currentTicker?.bid != null && currentTicker?.ask != null && currentTicker.hasRealSpread) {
                (currentTicker.ask - currentTicker.bid)
            } else currentTicker?.spread

            val spec = com.destinedfx.core.instrument.SpecRegistry.get(activeSymbol)
            val pipUnit = spec?.pipSize ?: if (activeSymbol.contains("JPY", true)) 0.01 else if (activeSymbol.contains("XAU", true)) 0.1 else 0.0001
            val slPipsNum = (instantSlPips.toDoubleOrNull() ?: 20.0).coerceAtLeast(5.0)
            val tpPipsNum = (instantTpPips.toDoubleOrNull() ?: 50.0).coerceAtLeast(10.0)
            val rrRatio = if (slPipsNum > 0.0) tpPipsNum / slPipsNum else 2.5

            val buySl = if (askPrice > 0.0) askPrice - (slPipsNum * pipUnit) else 0.0
            val buyTp = if (askPrice > 0.0) askPrice + (tpPipsNum * pipUnit) else 0.0
            val sellSl = if (bidPrice > 0.0) bidPrice + (slPipsNum * pipUnit) else 0.0
            val sellTp = if (bidPrice > 0.0) bidPrice - (tpPipsNum * pipUnit) else 0.0

            val isConnected = brokerConnStatus == BrokerConnectionStatus.CONNECTED

            Card(
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("instant_execution_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(ElectricCyan.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Bolt, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(18.dp))
                            }
                            Column {
                                Text(
                                    text = "INSTANT MARKET EXECUTION",
                                    fontWeight = FontWeight.Black,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = ElectricCyan
                                )
                                Text(
                                    text = "MetaTrader 5 One-Click Deal Protocol",
                                    fontSize = 9.sp,
                                    color = TextSecondary
                                )
                            }
                        }

                        Box(
                            Modifier.clip(RoundedCornerShape(6.dp))
                                .background(if (isConnected) ProfitGreen.copy(alpha = 0.15f) else LossRed.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (isConnected) "MT5 LIVE GATEWAY" else "OFFLINE",
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = if (isConnected) ProfitGreen else LossRed
                            )
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    // Symbol & Real-Time Price Overview
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(activeSymbol, fontSize = 18.sp, fontWeight = FontWeight.Black, color = TextPrimary)
                            Text("Active Order Symbol", fontSize = 10.sp, color = TextSecondary)
                        }

                        if (spreadVal != null && spreadVal > 0.0) {
                            val spreadPips = spreadVal / pipUnit
                            Box(
                                Modifier.clip(RoundedCornerShape(6.dp)).background(DarkSurfaceVariant)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "Spread: ${String.format(java.util.Locale.US, "%.1f", spreadPips)} pips",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextSecondary,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }

                    // Lot Size Selector & Stepper
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Order Volume (Lots):", fontSize = 11.sp, color = TextSecondary)
                            Text(
                                text = "${String.format(java.util.Locale.US, "%.2f", instantLotSize)} Lot",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = TextPrimary
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    instantLotSize = (instantLotSize - 0.01).coerceAtLeast(0.01)
                                },
                                modifier = Modifier.size(36.dp),
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("-", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                            }

                            val lotPresets = listOf(0.01, 0.02, 0.05, 0.10, 0.50, 1.00)
                            LazyRow(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(lotPresets) { lot ->
                                    val isSelected = Math.abs(instantLotSize - lot) < 0.001
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (isSelected) ElectricCyan else DarkSurfaceVariant)
                                            .border(1.dp, if (isSelected) ElectricCyan else CardBorder, RoundedCornerShape(6.dp))
                                            .clickable { instantLotSize = lot }
                                            .padding(horizontal = 10.dp, vertical = 8.dp)
                                    ) {
                                        Text(
                                            text = String.format(java.util.Locale.US, "%.2f", lot),
                                            fontSize = 11.sp,
                                            fontWeight = if (isSelected) FontWeight.Black else FontWeight.Normal,
                                            color = if (isSelected) DarkBackground else TextPrimary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    instantLotSize = (instantLotSize + 0.01).coerceAtMost(10.0)
                                },
                                modifier = Modifier.size(36.dp),
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("+", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                            }
                        }
                    }

                    // SL / TP pip settings
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = instantSlPips,
                            onValueChange = { instantSlPips = it },
                            label = { Text("SL (Pips)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = instantTpPips,
                            onValueChange = { instantTpPips = it },
                            label = { Text("TP (Pips)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }

                    // RR calculation info
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Projected RR: 1:${String.format(java.util.Locale.US, "%.1f", rrRatio)}",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (rrRatio >= 2.0) ProfitGreen else WarningAmber,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = if (rrRatio >= 2.0) "Passes SMC Filter (>= 1:2.0)" else "SMC Warning: RR < 1:2.0",
                            fontSize = 10.sp,
                            color = if (rrRatio >= 2.0) ProfitGreen else WarningAmber
                        )
                    }

                    val directDemoOrderCapability = BrokerCapabilityMatrix.forBroker(activeBrokerType)
                        .capability("demo_orders")?.status == CapabilityStatus.IMPLEMENTED
                    Text(
                        if (directDemoOrderCapability) "Broker reports a demo-order route; live quote, account identity, risk, and final gateway validation are still required."
                        else "Instant orders unavailable: this broker has no implemented and verified direct demo-order capability. Use only its supported, separately validated workflow.",
                        color = if (directDemoOrderCapability) WarningAmber else LossRed, fontSize = 10.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // SELL BUTTON
                        Button(
                            enabled = directDemoOrderCapability && isConnected,
                            onClick = {
                                if (!directDemoOrderCapability) {
                                    instantExecutionStatus = "Blocked: no implemented and verified direct demo-order capability for ${activeBrokerType.name}."
                                } else if (!isConnected) {
                                    instantExecutionStatus = "Blocked: selected broker is not connected."
                                } else if (bidPrice <= 0.0) {
                                    instantExecutionStatus = "⚠️ Waiting for live bid quote on $activeSymbol..."
                                } else {
                                    instantExecutionStatus = "Unavailable: no verified direct demo-order submission route exists for ${activeBrokerType.name}."
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = LossRed),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f).height(62.dp).testTag("instant_sell_button")
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("SELL BY MARKET", fontWeight = FontWeight.Black, fontSize = 12.sp, color = Color.White)
                                Text(
                                    text = if (bidPrice > 0.0) formatPrice(bidPrice, activeSymbol) else "—",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Color.White
                                )
                                Text("BID", fontSize = 8.sp, color = Color.White.copy(alpha = 0.7f))
                            }
                        }

                        // BUY BUTTON
                        Button(
                            enabled = directDemoOrderCapability && isConnected,
                            onClick = {
                                if (!directDemoOrderCapability) {
                                    instantExecutionStatus = "Blocked: no implemented and verified direct demo-order capability for ${activeBrokerType.name}."
                                } else if (!isConnected) {
                                    instantExecutionStatus = "Blocked: selected broker is not connected."
                                } else if (askPrice <= 0.0) {
                                    instantExecutionStatus = "⚠️ Waiting for live ask quote on $activeSymbol..."
                                } else {
                                    instantExecutionStatus = "Unavailable: no verified direct demo-order submission route exists for ${activeBrokerType.name}."
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f).height(62.dp).testTag("instant_buy_button")
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("BUY BY MARKET", fontWeight = FontWeight.Black, fontSize = 12.sp, color = Color.White)
                                Text(
                                    text = if (askPrice > 0.0) formatPrice(askPrice, activeSymbol) else "—",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Color.White
                                )
                                Text("ASK", fontSize = 8.sp, color = Color.White.copy(alpha = 0.7f))
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // No deterministic strategy-plan-to-broker execution flow exists for this shortcut.
                    Button(
                        enabled = false,
                        onClick = { instantExecutionStatus = "Unavailable: no broker-validated strategy plan is available." },
                        colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp).testTag("full_auto_execute_button")
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = DarkBackground)
                            Text(
                                text = "FULL-AUTO ORDERING UNAVAILABLE — VERIFIED PLAN REQUIRED",
                                fontWeight = FontWeight.Black,
                                fontSize = 11.sp,
                                color = DarkBackground,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    // Execution status / alert message
                    instantExecutionStatus?.let { msg ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(DarkSurfaceVariant)
                                .border(1.dp, if (msg.startsWith("✅")) ProfitGreen.copy(alpha = 0.5f) else WarningAmber.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = msg,
                                fontSize = 10.sp,
                                color = if (msg.startsWith("✅")) ProfitGreen else WarningAmber,
                                lineHeight = 14.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }

        if (!bridgeMode) {
        // Open Positions Section
        item {
            Text(
                text = "OPEN POSITIONS (${openPositions.size})",
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = TextPrimary
            )
        }

        if (openPositions.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = DarkSurface),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "No open positions currently active on ${activeBrokerGateway.displayName}.",
                        fontSize = 11.sp,
                        color = TextSecondary,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(openPositions) { pos ->
                val ticker = viewModel.tickers.collectAsStateWithLifecycle().value[pos.symbol]
                val freshCmp = ticker?.price?.takeIf { it.isFinite() && it > 0.0 && viewModel.isDataFresh(pos.symbol) }
                val isLong = pos.direction == com.example.domain.model.SignalDirection.LONG
                val liveFloatingPnl = if (activeBrokerType != BrokerType.DERIV && freshCmp != null && pos.entryPrice > 0.0) {
                    val mult = if (isLong) 1.0 else -1.0
                    val spec = com.destinedfx.core.instrument.SpecRegistry.get(pos.symbol)
                    val contractSize = spec?.contractSize
                    if (contractSize != null && contractSize.isFinite() && contractSize > 0.0) {
                        ((freshCmp - pos.entryPrice) * mult * contractSize * pos.lotSize).takeIf { it.isFinite() }
                    } else pos.currentProfit.takeIf { it.isFinite() }
                } else pos.currentProfit.takeIf { it.isFinite() }
                val isProfitable = liveFloatingPnl?.let { it >= 0.0 }
                val pnlCurrency = accountMetrics?.currency?.takeIf { it.isNotBlank() } ?: "CCY UNKNOWN"
                val positionLabel = if (activeBrokerType == BrokerType.DERIV) {
                    "${if (isLong) "MULTUP" else "MULTDOWN"} ${pos.symbol}"
                } else {
                    "${if (isLong) "BUY" else "SELL"} ${pos.lotSize} ${pos.symbol}"
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = DarkSurface),
                    border = BorderStroke(1.dp, when (isProfitable) {
                        true -> ProfitGreen.copy(alpha = 0.5f)
                        false -> LossRed.copy(alpha = 0.5f)
                        null -> WarningAmber.copy(alpha = 0.5f)
                    }),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().testTag("position_card_${pos.id}")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = positionLabel,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = if (isLong) ProfitGreen else LossRed
                                )
                                Text(
                                    text = liveFloatingPnl?.let {
                                        "${if (it >= 0.0) "+" else ""}${String.format(java.util.Locale.US, "%.2f", it)} $pnlCurrency"
                                    } ?: "P/L UNAVAILABLE",
                                    fontWeight = FontWeight.Black,
                                    fontSize = 12.sp,
                                    color = when (isProfitable) {
                                        true -> ProfitGreen
                                        false -> LossRed
                                        null -> WarningAmber
                                    },
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Text(
                                text = "Entry: ${formatPrice(pos.entryPrice, pos.symbol)} → CMP: ${freshCmp?.let { formatPrice(it, pos.symbol) } ?: "STALE / UNAVAILABLE"}",
                                fontSize = 10.sp,
                                color = TextPrimary,
                                fontFamily = FontFamily.Monospace
                            )
                            if (pos.stopLoss > 0.0 || pos.takeProfit > 0.0) {
                                Text(
                                    text = "SL: ${if (pos.stopLoss > 0.0) formatPrice(pos.stopLoss, pos.symbol) else "—"} | TP: ${if (pos.takeProfit > 0.0) formatPrice(pos.takeProfit, pos.symbol) else "—"}",
                                    fontSize = 9.sp,
                                    color = TextSecondary,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }

                        if (activeBrokerType == BrokerType.MT5) {
                            Column(horizontalAlignment = Alignment.End) {
                                Button(enabled = false, onClick = {}, colors = ButtonDefaults.buttonColors(containerColor = LossRed),
                                    shape = RoundedCornerShape(4.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("close_position_${pos.id}")) {
                                    Text("Remote bridge only", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                }
                                Text("Use matching verified snapshot action above; local MT5 close is disabled.", color = WarningAmber, fontSize = 8.sp)
                            }
                        } else Button(
                            onClick = {
                                coroutineScope.launch {
                                    activeBrokerGateway.closePosition(pos.id)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = LossRed),
                            shape = RoundedCornerShape(4.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("close_position_${pos.id}")
                        ) {
                            Text("Close", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        }
    }

    if (showPostLoginPairSelectorModal) {
        AlertDialog(
            onDismissRequest = { showPostLoginPairSelectorModal = false },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = ProfitGreen,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "BROKER CONNECTED SUCCESSFULLY",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        color = ProfitGreen
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Select a pair for bot analysis. Account figures shown here come only from the authenticated broker snapshot; execution still requires risk and market-data checks.",
                        fontSize = 11.sp,
                        color = TextPrimary,
                        lineHeight = 16.sp
                    )

                    HorizontalDivider(color = CardBorder)

                    Text(
                        text = "CHOOSE PAIR TO AUTOMATE:",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        color = ElectricCyan
                    )

                    val selectPairs = listOf(
                        "EUR/USD" to "Forex Major",
                        "GBP/USD" to "Forex Major",
                        "XAU/USD" to "Gold Commodity",
                        "BTC/USD" to "Crypto Asset",
                        "NAS100" to "US Tech Index",
                        "SPX500" to "US SP500 Index",
                        "USD/JPY" to "Forex Major",
                        "USD/CAD" to "Forex Major",
                        "USD/CHF" to "Forex Major"
                    )

                    LazyColumn(
                        modifier = Modifier.height(240.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(selectPairs) { (pair, category) ->
                            Card(
                                onClick = {
                                    viewModel.selectBotTicker(pair)
                                    showPostLoginPairSelectorModal = false
                                    statusMessage = "Bot configured for $pair. Verified account metrics are used when available; live execution requires all safety checks."
                                },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (pair == activeSymbol) ElectricCyan.copy(alpha = 0.15f) else DarkSurfaceVariant
                                ),
                                border = BorderStroke(1.dp, if (pair == activeSymbol) ElectricCyan else CardBorder),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth().testTag("modal_pair_$pair")
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(pair, fontWeight = FontWeight.Black, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = TextPrimary)
                                        Text(category, fontSize = 9.sp, color = TextSecondary)
                                    }
                                    if (pair == activeSymbol) {
                                        Text("ACTIVE", fontSize = 9.sp, fontWeight = FontWeight.Black, color = ElectricCyan, fontFamily = FontFamily.Monospace)
                                    } else {
                                        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { showPostLoginPairSelectorModal = false },
                    colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground)
                ) {
                    Text("Confirm $activeSymbol", fontWeight = FontWeight.Black, fontSize = 11.sp)
                }
            }
        )
    }
}


private fun derivServiceStateLabel(state: String): String =
    if (state.equals("ERROR", ignoreCase = true) || state.equals("FAILED", ignoreCase = true)) "NEEDS ATTENTION"
    else state.replace('_', ' ')

private fun isUsableMt5Snapshot(
    snapshot: MT5RemoteBridgeClient.Snapshot?,
    profile: String,
    expectedLogin: String,
    expectedServer: String
): Boolean = snapshot?.let {
    it.connected && it.terminalOnline && it.heartbeatFresh && it.terminalConnected &&
        it.accountVerified && it.brokerIdentityVerified && it.actualCompany.isNotBlank() &&
        it.balance != null && it.balance > 0.0 && it.equity != null && it.equity > 0.0 &&
        it.snapshotsValid && it.tradeAllowed && it.managedState == "READY" &&
        profile in setOf("DEMO", "LIVE") && it.profileMode == profile &&
        it.actualAccountMode == profile && expectedLogin.isNotBlank() && it.actualLogin == expectedLogin &&
        expectedServer.isNotBlank() && it.actualServer == expectedServer
} == true

@Composable
private fun BridgeTelemetry(
    snapshot: MT5RemoteBridgeClient.Snapshot?,
    selectedProfile: String,
    expectedLogin: String,
    expectedServer: String
) {
    val verified = isUsableMt5Snapshot(snapshot, selectedProfile, expectedLogin, expectedServer)
    val current = snapshot.takeIf { verified }
    val unavailable = when {
        snapshot == null -> "Unavailable"
        !snapshot.connected -> "MT5 is reconnecting. Account details remain unverified until the next authenticated heartbeat."
        else -> "STALE / UNVERIFIED"
    }
    val currency = current?.currency?.ifBlank { unavailable } ?: unavailable
    Text("ACTUAL TERMINAL ACCOUNT · $currency", color = ElectricCyan, fontWeight = FontWeight.Bold, fontSize = 11.sp)
    Text(
        "SNAPSHOT: ${if (verified) "FRESH · ACCOUNT VERIFIED" else if (snapshot == null) "UNAVAILABLE" else "STALE / PROFILE OR IDENTITY MISMATCH"}",
        color = if (verified) ProfitGreen else WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold
    )
    Text(
        "Balance: ${current?.balance?.toString() ?: unavailable} ${current?.currency.orEmpty()} · Equity: ${current?.equity?.toString() ?: unavailable} ${current?.currency.orEmpty()}",
        color = TextPrimary, fontSize = 11.sp
    )
    Text(
        "Margin: ${current?.margin?.toString() ?: unavailable} · Free margin: ${current?.freeMargin?.toString() ?: unavailable} · Margin level: ${current?.marginLevel?.toString() ?: unavailable} · Leverage: ${current?.leverage?.let { "1:$it" } ?: unavailable}",
        color = TextPrimary, fontSize = 10.sp
    )
    val positions = current?.positions
    val floatingValues = positions.orEmpty().mapNotNull { p ->
        if (p.has("floating_profit") && !p.isNull("floating_profit")) p.optDouble("floating_profit").takeIf { it.isFinite() } else null
    }
    val floatingTotal = when {
        current == null || positions == null -> unavailable
        positions.isEmpty() -> "0.0"
        floatingValues.size == positions.size -> floatingValues.sum().toString()
        else -> unavailable
    }
    Text("Floating P/L: $floatingTotal ${current?.currency.orEmpty()}", color = TextPrimary, fontSize = 11.sp)
    Text("OPEN POSITIONS (${positions?.size ?: unavailable})", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    if (positions == null || positions.isEmpty()) {
        Text(if (current != null && positions?.isEmpty() == true) "No open positions confirmed" else unavailable, color = TextSecondary, fontSize = 10.sp)
    }
    positions.orEmpty().forEach { p ->
        Text(
            "#${p.optString("ticket", unavailable)} / ${p.optString("position_id", unavailable)} · ${p.optString("symbol", unavailable)} ${p.optString("direction", unavailable)} · volume ${p.optString("volume", unavailable)} · entry ${p.optString("open_price", unavailable)} · current broker P/L ${p.optString("floating_profit", unavailable)} · SL ${p.optString("stop_loss", unavailable)} · TP ${p.optString("take_profit", unavailable)} · swap ${p.optString("swap", unavailable)}",
            color = TextPrimary, fontSize = 10.sp
        )
    }
    val activeOrders = current?.activeOrders
    Text("PENDING BROKER ORDERS (${activeOrders?.size ?: unavailable})", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    if (activeOrders == null || activeOrders.isEmpty()) {
        Text(if (current != null && activeOrders?.isEmpty() == true) "No pending orders confirmed" else unavailable, color = TextSecondary, fontSize = 10.sp)
    }
    activeOrders.orEmpty().forEach { order ->
        Text(
            "#${order.optString("ticket", unavailable)} · ${order.optString("symbol", unavailable)} ${order.optString("direction", unavailable)} · remaining ${order.optString("remaining_volume", unavailable)} · price ${order.optString("open_price", unavailable)} · SL ${order.optString("stop_loss", unavailable)} · TP ${order.optString("take_profit", unavailable)} · state ${order.optString("state", unavailable)}",
            color = TextPrimary, fontSize = 10.sp
        )
    }
    val deals = current?.closedDeals
    val netValue = if (deals == null) null
        else MT5RemoteBridgeClient.recentClosedDealNetPnl(deals, System.currentTimeMillis())
    Text(
        "REALIZED DEAL NET (last 7 days, including fees): ${netValue?.toString() ?: unavailable} ${current?.currency.orEmpty()}",
        color = TextPrimary, fontSize = 10.sp
    )
    deals.orEmpty().take(10).forEach { deal ->
        val feeValue = if (deal.has("fees") && !deal.isNull("fees")) deal.opt("fees") else null
        val fees = feeValue?.toString() ?: unavailable
        Text(
            "Closed deal #${deal.optString("ticket", unavailable)} / position ${deal.optString("position_id", unavailable)} · ${deal.optString("symbol", unavailable)} · closed ${deal.optString("closed_at", unavailable)} · realized ${deal.optString("profit", unavailable)} · commission ${deal.optString("commission", unavailable)} · swap ${deal.optString("swap", unavailable)} · fees $fees",
            color = TextSecondary, fontSize = 10.sp
        )
    }
    val lastSignal = current?.lastSignal
    val signalState = lastSignal?.optString("execution_state")?.takeIf { it.isNotBlank() }
        ?: lastSignal?.optString("state")?.takeIf { it.isNotBlank() }
        ?: unavailable
    Text(
        "Last signal: $signalState · requested ${lastSignal?.optString("requested_volume", unavailable) ?: unavailable} · executed ${lastSignal?.optString("executed_volume", unavailable) ?: unavailable} · order ${lastSignal?.optString("order", unavailable) ?: unavailable} · deal ${lastSignal?.optString("deal", unavailable) ?: unavailable}",
        color = TextSecondary, fontSize = 10.sp
    )
    current?.raw?.optString("last_error")?.takeIf { it.isNotBlank() }?.let {
        Text("MT5 reported a terminal issue. The next heartbeat will refresh this status.", color = LossRed, fontSize = 10.sp)
    }
}

private suspend fun sendBridgeCommand(
    client: MT5RemoteBridgeClient, action: String, config: JSONObject, secrets: com.example.security.SecretsManager,
    profile: String,
    busy: (Boolean) -> Unit, pending: (Boolean) -> Unit, requestId: (String) -> Unit,
    pendingAction: (String) -> Unit, expected: (String) -> Unit, message: (String) -> Unit
) {
    val unresolvedId = secrets.getMT5BridgeAccountPendingCommandId(profile)
    if (unresolvedId.isNotBlank() && action != "STOP") {
        pending(true); requestId(unresolvedId); pendingAction(secrets.getMT5BridgeAccountPendingCommandAction(profile))
        message("A bridge command is already unresolved. Reconcile its saved request ID or use STOP as the one safety override; no other command was sent.")
        busy(false)
        return
    }
    val id = java.util.UUID.randomUUID().toString()
    if (unresolvedId.isNotBlank() && action == "STOP" && !secrets.saveMT5BridgeAccountSafetyStop(unresolvedId, secrets.getMT5BridgeAccountPendingCommandAction(profile), id, profile)) {
        message("Secure safety-stop storage failed; no STOP command was sent.")
        busy(false)
        return
    }
    if (!secrets.saveMT5BridgeAccountPendingCommand(id, action, profile)) {
        message("Secure pending-command storage failed; no command was sent.")
        busy(false)
        return
    }
    requestId(id); pendingAction(action)
    expected(when (action) { "START", "RESUME" -> "RUNNING"; "PAUSE" -> "PAUSED"; else -> "STOPPED" })
    pending(true)
    busy(true)

    fun handleDefinitiveRejection() {
        val original = secrets.getMT5BridgeAccountSafetyOriginalId(profile)
        val originalAction = secrets.getMT5BridgeAccountSafetyOriginalAction(profile)
        if (action == "STOP" && original.isNotBlank() && originalAction.isNotBlank()) {
            secrets.saveMT5BridgeAccountPendingCommand(original, originalAction, profile)
            secrets.clearMT5BridgeAccountSafetyStop(profile)
            requestId(original)
            pendingAction(originalAction)
            expected(when (originalAction) { "START", "RESUME" -> "RUNNING"; "PAUSE" -> "PAUSED"; else -> "STOPPED" })
            pending(true)
        } else {
            secrets.clearMT5BridgeAccountPendingCommand(profile)
            pending(false); requestId(""); pendingAction("")
        }
        message("Bridge did not accept $action. No broker execution is claimed; refresh account status before retrying.")
    }

    try {
        val result = client.command(id, action, config)
        if (result.rejected) {
            handleDefinitiveRejection()
        } else {
            message(if (result.queued) "$action queued (request ${result.requestId}); awaiting matching acknowledgement and fresh heartbeat; not confirmed."
                else "This request has no confirmed result. Do not resend; check the saved request and broker history.")
        }
    } catch (e: Exception) {
        val bridgeError = e as? MT5RemoteBridgeClient.BridgeHttpException
        if (bridgeError != null && bridgeError.status in 400..499) {
            handleDefinitiveRejection()
        } else {
            // A timeout/5xx can follow server acceptance. Keep this exact ID and never resend automatically.
            pending(true); requestId(id); pendingAction(action)
            message("The command has no confirmed result. Do not resend; reconcile the saved request and broker history.")
        }
    } finally {
        busy(false)
    }
}

@Composable
private fun ManagedMt5AccountMetrics(snapshot: MT5RemoteBridgeClient.Snapshot?, surface: String) {
    val metrics = snapshot?.takeIf {
        it.connected && it.heartbeatFresh && it.accountVerified && it.brokerIdentityVerified &&
            it.balance != null && it.balance > 0.0 && it.equity != null && it.equity > 0.0 && it.margin != null && it.freeMargin != null
    }
    if (metrics == null) {
        val warning = "MT5 is reconnecting. Balance and account figures remain unavailable until a fresh authenticated snapshot arrives."
        Text(warning, color = LossRed, fontSize = 11.sp, fontWeight = FontWeight.Black,
            modifier = Modifier.fillMaxWidth().testTag("mt5_${surface}_metrics_disconnected"))
        return
    }
    val currency = metrics.currency.ifBlank { "—" }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        StatChip("BALANCE", "$currency ${String.format(java.util.Locale.US, "%.2f", metrics.balance)}", Modifier.weight(1f), TextPrimary)
        StatChip("EQUITY", "$currency ${String.format(java.util.Locale.US, "%.2f", metrics.equity)}", Modifier.weight(1f), TextPrimary)
        StatChip("MARGIN", "$currency ${String.format(java.util.Locale.US, "%.2f", metrics.margin)}", Modifier.weight(1f), TextPrimary)
        StatChip("FREE MARGIN", "$currency ${String.format(java.util.Locale.US, "%.2f", metrics.freeMargin)}", Modifier.weight(1f), TextPrimary)
    }
}
private suspend fun sendBridgeTradeCommand(
    client: MT5RemoteBridgeClient, action: String, config: JSONObject, targetTickets: List<String>,
    secrets: com.example.security.SecretsManager, profile: String,
    busy: (Boolean) -> Unit, pending: (Boolean) -> Unit, requestId: (String) -> Unit,
    pendingAction: (String) -> Unit, serverId: (String) -> Unit, pendingTickets: (List<String>) -> Unit,
    message: (String) -> Unit,
    balanceBefore: (Double?) -> Unit = {}
) {
    val unresolvedId = secrets.getMT5BridgeAccountPendingCommandId(profile)
    if (unresolvedId.isNotBlank()) {
        pending(true); requestId(unresolvedId); pendingAction(secrets.getMT5BridgeAccountPendingCommandAction(profile))
        message("A bridge command is unresolved. Reconcile its request ID before sending any position/order action.")
        busy(false)
        return
    }
    if (action == "PLACE_MARKET_ORDER") {
        balanceBefore(runCatching { client.state().takeIf { it.connected }?.balance?.takeIf { it > 0.0 } }.getOrNull())
    }
    val id = java.util.UUID.randomUUID().toString()
    if (!secrets.saveMT5BridgeAccountPendingCommand(id, action, profile)) {
        message("Secure pending-command storage failed; no position/order command was sent.")
        busy(false)
        return
    }
    requestId(id); pendingAction(action); serverId(""); pendingTickets(targetTickets); pending(true); busy(true)

    try {
        val result = client.command(id, action, config)
        // Use the server's canonical target list. CANCEL_EA_PENDING may expand
        // between the phone snapshot and server validation; never reconcile only a stale subset.
        pendingTickets(result.targetTickets)
        when {
            result.rejected -> {
                secrets.clearMT5BridgeAccountPendingCommand(profile)
                pending(false); requestId(""); pendingAction(""); serverId(""); pendingTickets(emptyList())
                message("The Bridge rejected this request. Check account and host readiness; no broker execution is claimed.")
            }
            result.queued -> {
                serverId(result.serverCommandId)
                message(if (action in (MT5RemoteBridgeClient.OPENING_ACTIONS + MT5RemoteBridgeClient.POSITION_MANAGEMENT_ACTIONS)) "$action queued as server command ${result.serverCommandId} (request ${result.requestId}); awaiting a correlated fresh MT5 heartbeat. Not confirmed." else "$action queued as server command ${result.serverCommandId} (request ${result.requestId}); awaiting matching per-ticket results and fresh telemetry. Not confirmed.")
            }
            else -> {
                serverId(result.serverCommandId)
                message("The trade request has no confirmed result. Do not resend; reconcile the saved request and broker history.")
            }
        }
    } catch (e: Exception) {
        val bridgeError = e as? MT5RemoteBridgeClient.BridgeHttpException
        if (bridgeError != null && bridgeError.status in 400..499) {
            secrets.clearMT5BridgeAccountPendingCommand(profile)
            pending(false); requestId(""); pendingAction(""); serverId(""); pendingTickets(emptyList())
            message("Bridge did not accept $action. No broker result is claimed.")
        } else {
            // Keep the generated request ID because the server may have accepted the command before the timeout.
            pending(true); requestId(id); pendingAction(action); serverId(""); pendingTickets(targetTickets)
            message("UNKNOWN $action request $id: no confirmed response. It may have been accepted; do not resend. Reconcile this same request ID.")
        }
    } finally {
        busy(false)
    }
}

package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.data.codespaces.GitHubCodespacesClient
import com.example.data.codespaces.CodespacesLifecycleClient
import com.example.data.codespaces.isSafeHostStopPreflight
import com.example.data.broker.BrokerType
import com.example.data.broker.BrokerEndpointVerifier
import com.example.data.broker.BrokerEndpointStatus
import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.mt5.MT5AccountSlot
import com.example.data.ctrader.CTraderAccountOption
import com.example.data.ctrader.CTraderVerifiedAccount
import com.example.data.ctrader.CTraderSymbolMetadata
import com.example.data.deriv.DerivConnectionFailureMapper
import com.example.data.deriv.DerivDemoVerificationResult
import com.example.data.deriv.verifyFreshDerivPublicTick
import com.example.data.deriv.derivDemoVerificationLabel
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.service.DerivDemoBotService
import com.example.security.AppSecurityGuard
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.GoldPrimary
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import com.example.ui.bot.ConnectOutcome
import com.example.ui.bot.BotTradingDashboard
import com.example.ui.bot.botTradingUi
import com.example.ui.bot.loadBotHistory
import com.example.ui.bot.DerivOptionsLoginVerifier
import com.example.ui.bot.CTraderLoginVerifier
import com.example.ui.bot.ActiveMt5AccountUi
import com.example.ui.bot.Mt5AccountPickerScreen
import com.example.ui.bot.Mt5BrokerLoginScreen
import com.example.ui.bot.Mt5BotBrokerIds
import com.example.ui.bot.mt5BotBrokerName
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.Locale
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private fun formatDestinedFxWat(epochSeconds: Long): String =
    SimpleDateFormat("dd MMM yyyy, hh:mm a 'WAT'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("Africa/Lagos")
    }.format(Date(epochSeconds.coerceAtLeast(0L) * 1000L))

private fun formatDestinedFxDuration(totalSeconds: Long): String {
    val seconds = totalSeconds.coerceAtLeast(0L)
    val hours = seconds / 3600L
    val minutes = (seconds % 3600L) / 60L
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes}m ${seconds % 60L}s"
}

sealed interface BotUiState {
    val label: String
    data object NOT_CONFIGURED : BotUiState { override val label = "Disconnected" }
    data object CONNECTING : BotUiState { override val label = "Logging in..." }
    data object PAIRING_REQUIRED : BotUiState { override val label = "Disconnected" }
    data object CONNECTED : BotUiState { override val label = "Connected" }
    data object TERMINAL_OFFLINE : BotUiState { override val label = "Disconnected" }
    data object EA_OFFLINE : BotUiState { override val label = "Disconnected" }
    data object READY : BotUiState { override val label = "Connected" }
    data object RUNNING : BotUiState { override val label = "Running" }
    data object PAUSED : BotUiState { override val label = "Paused" }
    data object STOPPED : BotUiState { override val label = "Stopped" }
    data object ERROR : BotUiState { override val label = "Needs attention" }
    data object BLOCKED : BotUiState { override val label = "Blocked" }
}

fun deriveBotUiState(
    busy: Boolean,
    connected: Boolean,
    pairingRequired: Boolean,
    terminalOnline: Boolean?,
    heartbeatFresh: Boolean?,
    terminalState: String?,
    blocked: Boolean,
    error: Boolean = false,
): BotUiState = when {
    blocked -> BotUiState.BLOCKED
    error -> BotUiState.ERROR
    busy && !connected -> BotUiState.CONNECTING
    pairingRequired -> BotUiState.PAIRING_REQUIRED
    terminalOnline == false -> BotUiState.TERMINAL_OFFLINE
    heartbeatFresh == false -> BotUiState.EA_OFFLINE
    terminalState == "PAUSED" -> BotUiState.PAUSED
    terminalState == "STOPPED" -> BotUiState.STOPPED
    terminalState == "RUNNING" -> BotUiState.RUNNING
    connected && terminalState == "READY" -> BotUiState.READY
    connected -> BotUiState.CONNECTED
    else -> BotUiState.NOT_CONFIGURED
}

fun isVerifiedMt5Connection(
    snapshotConnected: Boolean,
    workerReady: Boolean,
    terminalOnline: Boolean,
    heartbeatFresh: Boolean,
    accountVerified: Boolean,
    brokerIdentityVerified: Boolean,
    actualMode: String,
    expectedMode: String,
    actualLogin: String,
    expectedLogin: String,
    actualServer: String,
    expectedServer: String,
): Boolean = snapshotConnected && workerReady && terminalOnline && heartbeatFresh && accountVerified &&
    brokerIdentityVerified && actualMode == expectedMode && actualLogin.isNotBlank() && actualLogin == expectedLogin &&
    actualServer.isNotBlank() && actualServer == expectedServer

fun isValidDemoPassEvidence(
    expectedBroker: String,
    expectedLogin: String,
    expectedServer: String,
    broker: String,
    mode: String,
    status: String,
    login: String,
    server: String,
    soakDays: Int,
    orderLifecyclePass: Boolean,
    dailyReconciliationPass: Boolean,
    restartTestPass: Boolean,
    riskControlsPass: Boolean,
    evidencePathCount: Int,
): Boolean = broker == expectedBroker && mode == "DEMO" && status == "PASS" &&
    expectedLogin.isNotBlank() && login == expectedLogin && expectedServer.isNotBlank() && server == expectedServer &&
    soakDays in 5..7 && orderLifecyclePass && dailyReconciliationPass && restartTestPass && riskControlsPass && evidencePathCount > 0

fun canSelectMt5Mode(mode: String, broker: String, acceptedDemoPassDigests: Map<String, String>): Boolean = true

/**
 * The Bot can trade one exact symbol from the live terminal. The EA accepts an
 * exact broker symbol, so the app sends the chosen name only when a fresh quote
 * proves it exists in this account's Market Watch. Otherwise it keeps the safe
 * Market Watch AUTO scan.
 */
/**
 * Exact START config sent to Bridge/EA. Normal START trades
 * (scan_only=false). Scan-only START (scan_only=true) is the reachable
 * in-app proof path for unproven brokers / zero-balance Live: the EA
 * scans and ranks every symbol but Place() refuses every order, and the
 * bridge exempts it from the broker-proof and LIVE-confirmation gates.
 * Daily-loss cap is 2% (client and EA both reject anything higher).
 */
internal fun botStartConfig(
    bot: BotStartConfiguration,
    brokerSymbols: List<String>,
    scanOnly: Boolean = false,
): JSONObject =
    JSONObject()
        .put("strategy", bot.strategyId)
        // Scan-only proves the whole 17-symbol universe, not one symbol.
        .put("symbols", if (scanOnly) JSONArray().put("AUTO")
            else botStartSymbols(bot.symbol, brokerSymbols))
        .put("timeframes", botStartTimeframes(bot.timeframe))
        .put("risk_percent", bot.riskPercent)
        .put("initial_volume", bot.lot)
        .put("max_volume", bot.lot)
        .put("scaling_enabled", false)
        .put("max_daily_loss_percent", 1.0) // locked spec
        .put("max_concurrent_positions", 1)
        .put("scan_only", scanOnly)

internal fun botStartSymbols(selected: String, brokerSymbols: List<String>): JSONArray {
    // The symbol picked on the Bot screen is the symbol the Bot trades.
    // AUTO (scan every Market Watch instrument) is only the fallback when no
    // usable selected symbol exists; the EA validates symbols before scanning.
    val clean = selected.trim().replace("/", "").uppercase()
    val available = brokerSymbols.map { it.trim().uppercase() }
    return if (clean.isNotBlank() && clean != "AUTO" &&
        (available.isEmpty() || clean in available)
    ) {
        JSONArray().put(clean)
    } else {
        JSONArray().put("AUTO")
    }
}

/** Selected timeframe first, then the standard confirmation set. */
internal fun botStartTimeframes(selected: String): JSONArray {
    val clean = selected.trim().uppercase()
    val ordered = (listOf(clean) + listOf("M5", "M15", "M30", "H1", "H4", "D1"))
        .filter { it in setOf("M1", "M5", "M15", "M30", "H1", "H4", "D1", "W1") }
        .distinct()
    val array = JSONArray()
    ordered.forEach { array.put(it) }
    return array
}

fun liveLeaseStatusLabel(serverLeaseActive: Boolean): String = if (serverLeaseActive) {
    "LIVE ON"
} else {
    "LIVE OFF"
}

/**
 * Single gate for START/RESUME, enforced in runBotCommand itself (not only
 * by the dashboard button) so no caller or stale UI state can bypass it:
 *  - duplicate START: blocked while a START is in flight or the terminal
 *    already reports RUNNING/PAUSED;
 *  - LIVE typed confirmation: if the selected profile OR the terminal's
 *    actual account is LIVE, START/RESUME is blocked until the typed
 *    "CONFIRM REAL TRADE" authorization is active (liveAuthorized).
 * Returns the user-facing block reason, or null when the command may proceed.
 */
internal fun botStartBlockReason(
    command: String,
    selectedMode: String,
    actualMode: String?,
    liveAuthorized: Boolean,
    terminalState: String?,
    startInFlight: Boolean,
    scanOnly: Boolean = false,
): String? {
    val cmd = command.trim().uppercase()
    if (cmd != "START" && cmd != "RESUME") return null
    val state = terminalState?.trim()?.uppercase().orEmpty()
    if (cmd == "START" && startInFlight) {
        return "START already sent — waiting for the terminal to confirm. Duplicate START ignored."
    }
    if (cmd == "START" && state in setOf("RUNNING", "PAUSED")) {
        return "Bot is already $state. Duplicate START ignored."
    }
    if (cmd == "RESUME" && state == "RUNNING") {
        return "Bot is already RUNNING. Duplicate CONTINUE ignored."
    }
    // Scan-only START places no order (EA-enforced), so it needs no typed
    // LIVE confirmation — that is what makes Live/unproven-broker proof
    // reachable in-app. Duplicate-START above still applies.
    val live = selectedMode.equals("LIVE", true) || actualMode.equals("LIVE", true)
    if (live && !liveAuthorized && !scanOnly) {
        return "Confirm real trading for this live account first (type $LIVE_TYPED_CONFIRMATION_PHRASE), then press START BOT again."
    }
    return null
}

/** Manual (ticket) orders get the same no-bypass LIVE gate as START. */
internal fun manualLiveOrderBlockReason(
    selectedMode: String,
    actualMode: String?,
    liveAuthorized: Boolean,
): String? {
    val live = selectedMode.equals("LIVE", true) || actualMode.equals("LIVE", true)
    return if (live && !liveAuthorized) {
        "Order rejected: confirm real trading for this live account first (type $LIVE_TYPED_CONFIRMATION_PHRASE), then place the order again."
    } else null
}

private suspend fun stopManagedMt5AndConfirm(
    client: MT5RemoteBridgeClient,
    action: String,
    onSnapshot: (MT5RemoteBridgeClient.Snapshot) -> Unit
): String {
    val submitted = client.command(UUID.randomUUID().toString(), action)
    if (!submitted.queued) return submitted.detail.ifBlank { "STOPPED - MT5 close was not confirmed." }
    var lastSnapshot: MT5RemoteBridgeClient.Snapshot? = null
    for (attempt in 0 until 60) {
        delay(1_000L)
        val fresh = client.state()
        onSnapshot(fresh)
        lastSnapshot = fresh
        val botPositions = fresh.positions.orEmpty().filter { it.optBoolean("managed_by_ea", false) }
        val botOrders = fresh.activeOrders.orEmpty().filter { it.optBoolean("managed_by_ea", false) }
        if (fresh.connected && fresh.heartbeatFresh && fresh.snapshotsValid && fresh.state == "STOPPED" &&
            botPositions.isEmpty() && botOrders.isEmpty()) {
            return "STOPPED - All trades closed"
        }
    }
    val finalState = lastSnapshot
        ?: return "Stop not confirmed. No fresh MT5 data."
    val remainingPositions = finalState.positions.orEmpty().count { it.optBoolean("managed_by_ea", false) }
    val remainingOrders = finalState.activeOrders.orEmpty().count { it.optBoolean("managed_by_ea", false) }
    return "Stop not confirmed. $remainingPositions open trade(s) and $remainingOrders pending order(s) remain. Keep MT5 connected."
}

/**
 * DEMO/REAL switches are account logouts, not UI-only selection changes.
 * Close and verify every Bot-owned position/order before revoking the old
 * pairing; otherwise the new profile must not become active.
 */
internal suspend fun stopAndRevokeManagedMt5ForSwitch(
    accountMode: String,
    revocationPending: suspend () -> Boolean,
    clearLiveAuthorization: suspend () -> Unit,
    stopAndConfirm: suspend () -> String,
    revoke: suspend () -> Unit,
) {
    require(accountMode == "DEMO" || accountMode == "LIVE") {
        "Connect a verified DEMO or LIVE account first."
    }
    // A prior attempt may have stopped the Bot and queued terminal teardown before
    // the app was closed. Resume that exact worker hand-off instead of issuing a
    // command to the already-revoked terminal.
    if (!revocationPending()) {
        if (accountMode == "LIVE") clearLiveAuthorization()
        val stopResult = stopAndConfirm()
        check(stopResult == "STOPPED - All trades closed") {
            "Account switch blocked because the previous MT5 account did not confirm trade close: $stopResult"
        }
    }
    revoke()
}

@Composable
fun SimplifiedBotWorkstation(viewModel: DestinedFXViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeBroker by viewModel.activeBrokerType.collectAsStateWithLifecycle()
    val gateway by viewModel.activeBrokerGateway.collectAsStateWithLifecycle()
    val connectionStatus by gateway.connectionStatus.collectAsStateWithLifecycle()
    val accountMetrics by gateway.accountMetrics.collectAsStateWithLifecycle()
    val botSymbol by viewModel.botSelectedTicker.collectAsStateWithLifecycle()
    val botTimeframe by viewModel.botSelectedTimeframe.collectAsStateWithLifecycle()
    val botStrategyId by viewModel.botSelectedStrategyId.collectAsStateWithLifecycle()
    val botRiskPercent by viewModel.botRiskPercent.collectAsStateWithLifecycle()
    val botLot by viewModel.botLot.collectAsStateWithLifecycle()
    val botActive by viewModel.botActive.collectAsStateWithLifecycle()
    val derivAccount by viewModel.app.derivBrokerGateway.accountInfo.collectAsStateWithLifecycle()
    val derivState by viewModel.app.derivBrokerGateway.connectionState.collectAsStateWithLifecycle()
    val derivAccounts by viewModel.app.derivBrokerGateway.availableAccounts.collectAsStateWithLifecycle()
    val derivPortfolio by viewModel.app.derivBrokerGateway.portfolioSnapshot.collectAsStateWithLifecycle()
    val derivBalanceUpdatedAt by viewModel.app.derivBrokerGateway.accountMetricsUpdatedAtMs.collectAsStateWithLifecycle()
    val derivExecutionRecords by viewModel.app.db.derivExecutionDao().observeAll().collectAsStateWithLifecycle(emptyList<com.example.data.deriv.DerivExecutionEntity>())
    val derivBotServiceState by DerivDemoBotService.state.collectAsStateWithLifecycle()
    val derivBotServiceReason by DerivDemoBotService.statusReason.collectAsStateWithLifecycle()
    var batteryOptimizationExempt by remember { mutableStateOf(false) }
    var broker by remember(activeBroker) { mutableStateOf(activeBroker) }
    val selectedMt5ModeFromViewModel by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    val selectedMt5BrokerFromViewModel by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    var mt5Mode by remember { mutableStateOf(selectedMt5ModeFromViewModel) }
    var selectedMt5Broker by remember { mutableStateOf(selectedMt5BrokerFromViewModel) }
    var showAccountPicker by remember { mutableStateOf(true) }
    var savedAccounts by remember { mutableStateOf<List<MT5AccountSlot>>(emptyList()) }
    // Telegram account-picker deep link (destinedfx://account?...): the
    // pending selection is consumed once below. deepLinkServer keeps the
    // link's exact server winning over the saved-slot reseed for that
    // profile; the epoch remounts the login screen so its password field
    // always starts blank even if the same broker/mode was already open.
    var deepLinkServer by remember { mutableStateOf<Pair<String, String>?>(null) }
    var accountDeepLinkEpoch by remember { mutableStateOf(0) }
    val pendingAccountSelection by viewModel.pendingAccountSelection.collectAsStateWithLifecycle()
    LaunchedEffect(selectedMt5ModeFromViewModel) { mt5Mode = selectedMt5ModeFromViewModel }
    LaunchedEffect(selectedMt5BrokerFromViewModel) { selectedMt5Broker = selectedMt5BrokerFromViewModel }
    val mt5Profile = "${selectedMt5Broker}_${mt5Mode}"
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var endpointVerification by remember(selectedMt5Broker, mt5Mode, server) { mutableStateOf<com.example.data.broker.BrokerEndpointVerification?>(null) }
    var endpointVerificationBusy by remember { mutableStateOf(false) }
    var accessType by remember { mutableStateOf("MASTER") }
    var derivToken by remember { mutableStateOf("") }
    var derivSaveToken by remember { mutableStateOf(false) }
    var derivAppId by remember { mutableStateOf("") }
    var derivMode by remember { mutableStateOf("demo") }
    var selectedDerivAccountId by remember { mutableStateOf("") }
    var derivDemoVerification by remember { mutableStateOf<DerivDemoVerificationResult?>(null) }
    var savePassword by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var serviceUrl by remember { mutableStateOf("") }
    var cloudflareClientId by remember { mutableStateOf("") }
    var cloudflareClientSecret by remember { mutableStateOf("") }
    var serviceReadiness by remember { mutableStateOf<MT5RemoteBridgeClient.ServiceReadiness?>(null) }
    var hostReadinessBusy by remember { mutableStateOf(false) }
    var showAdvancedConnection by remember { mutableStateOf(false) }
    var mt5Snapshot by remember { mutableStateOf<MT5RemoteBridgeClient.Snapshot?>(null) }
    var mt5SnapshotReceivedAtMs by remember { mutableStateOf(0L) }
    // Session latch: once verified connected, a transient heartbeat/identity
    // flip must not bounce the user back to the login screen ("logged out
    // immediately"). Dashboard stays with a reconnecting banner; only
    // explicit logout/switch or a different account clears it.
    var sessionLatched by remember { mutableStateOf(false) }
    var liveHostLifecycle by remember { mutableStateOf<MT5RemoteBridgeClient.HostLifecycle?>(null) }
    var liveHostLifecycleFetchedAtMs by remember { mutableStateOf(0L) }
    val appOpenedAtEpochSeconds = viewModel.app.appOpenedAtEpochSeconds
    var hostCountdownNowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            hostCountdownNowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    LaunchedEffect(viewModel.managedMt5BridgeSnapshot) {
        viewModel.managedMt5BridgeSnapshot.collect { snapshot ->
            mt5Snapshot = snapshot
            mt5SnapshotReceivedAtMs = System.currentTimeMillis()
        }
    }
    var verifyMessage by remember { mutableStateOf("Tap VERIFY to retrieve the latest MT5 account and trade details.") }
    var commandPending by remember { mutableStateOf(false) }
    var botStartInFlight by remember { mutableStateOf(false) }
    var demoPassDigests by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingMt5DemoPassDigest by remember { mutableStateOf<String?>(null) }
    var pendingMt5DemoPassDocument by remember { mutableStateOf<String?>(null) }
    var pendingMt5DemoPassIdentity by remember { mutableStateOf<com.example.data.broker.ModeAccountIdentity?>(null) }
    val secrets = viewModel.app.secretsManager
    fun refreshSavedAccounts() {
        savedAccounts = secrets.getManagedMT5AccountRegistry()
            .filter { it.broker in Mt5BotBrokerIds }
            .sortedWith(compareBy({ Mt5BotBrokerIds.indexOf(it.broker) }, { if (it.accountMode == "DEMO") 0 else 1 }))
    }
    fun defaultServer(brand: String, mode: String): String {
        val loginMode = if (mode == "LIVE") LoginMode.LIVE else LoginMode.DEMO
        return Mt5ServerCatalog.defaultLabel(brand, loginMode)
    }
    LaunchedEffect(Unit) {
        refreshSavedAccounts()
        runCatching { viewModel.app.prewarmManagedMt5Host() }
    }
    fun mt5Client(profile: String, mode: String, brand: String): MT5RemoteBridgeClient =
        MT5RemoteBridgeClient(
            secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = mode, brokerBrand = brand,
            modeArmingPolicy = viewModel.app.modeArmingPolicy,
            managementIdentityAssertionProvider = { viewModel.issueBridgeIdentityAssertion() }
        )
    val cTraderGateway = viewModel.app.cTraderGateway
    val cTraderCallback by viewModel.app.cTraderCallback.collectAsStateWithLifecycle()
    val cTraderQuote by cTraderGateway.quotes.collectAsStateWithLifecycle()
    var cTraderClientId by remember { mutableStateOf(secrets.getCTraderClientId()) }
    var cTraderClientSecret by remember { mutableStateOf(secrets.getCTraderClientSecret()) }
    var cTraderSpotwareApproved by remember { mutableStateOf(false) }
    var cTraderRedirectUri by remember { mutableStateOf(secrets.getCTraderRedirectUri().ifBlank { "destinedfx://ctrader-callback" }) }
    var cTraderBroker by remember { mutableStateOf("") }
    var cTraderLive by remember { mutableStateOf(false) }
    var cTraderSymbolId by remember { mutableStateOf(0L) }
    var cTraderSymbolName by remember { mutableStateOf("") }
    var cTraderSymbolMetadata by remember { mutableStateOf<CTraderSymbolMetadata?>(null) }
    var cTraderAccounts by remember { mutableStateOf<List<CTraderAccountOption>>(emptyList()) }
    var cTraderSelectedAccountId by remember { mutableStateOf<Long?>(null) }
    var cTraderVerification by remember { mutableStateOf<CTraderVerifiedAccount?>(null) }
    var cTraderFailure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(cTraderCallback) {
        val callback = cTraderCallback ?: return@LaunchedEffect
        viewModel.app.clearCTraderCallback()
        if (!cTraderSpotwareApproved) {
            cTraderFailure = "WAITING FOR SPOTWARE APPROVAL. Confirm the approval email before authorizing this application."
            return@LaunchedEffect
        }
        val code = viewModel.app.cTraderOAuthClient.consumeAuthorizationCallback(callback)
            .getOrElse { cTraderFailure = it.message ?: "cTrader callback was rejected."; return@LaunchedEffect }
        busy = true
        viewModel.app.cTraderOAuthClient.exchangeAuthorizationCode(code).onSuccess {
            message = "cTrader authorization saved in encrypted device storage. Load the account list before verification."
        }.onFailure { cTraderFailure = it.message ?: "cTrader authorization exchange failed." }
        busy = false
    }
    LaunchedEffect(secrets) {
        serviceUrl = MT5RemoteBridgeClient.initialServiceUrl(
            secrets.getManagedMT5ServiceUrl(),
            com.example.BuildConfig.MT5_MANAGED_SERVICE_URL,
            com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED,
            com.example.BuildConfig.DESTINEDFX_CODESPACES_HOST_DISCOVERY
        )
        cloudflareClientId = if (com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED) "" else secrets.getCloudflareAccessClientId()
        cloudflareClientSecret = if (com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED) "" else secrets.getCloudflareAccessClientSecret()
        derivMode = secrets.getDerivAccountMode()
        derivToken = secrets.getDerivApiToken(derivMode)
        derivAppId = secrets.getDerivAppId()
        derivSaveToken = secrets.isDerivApiTokenSaveEnabled()
    }
    // LightningPairingGate owns first-run pairing. This screen never calls the
    // Render discovery relay or starts a 179-second wake loop.
    LaunchedEffect(context) {
        DerivDemoBotService.restorePersistedStatus(context)
        while (true) {
            batteryOptimizationExempt = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M ||
                context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
            delay(5_000L)
        }
    }
    LaunchedEffect(context, selectedMt5Broker, derivAccount?.loginId, derivAccount?.credentialGeneration) {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channelId = "live_lease_renewal"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            manager?.createNotificationChannel(android.app.NotificationChannel(
                channelId, "LIVE renewal reminders", android.app.NotificationManager.IMPORTANCE_HIGH
            ))
        }
        while (true) {
            val now = System.currentTimeMillis()
            val activeLeases = buildList {
                listOf("FBS", "EXNESS", "HFM", "DERIV", "XS").forEach { brand ->
                    val generation = secrets.getManagedMT5CredentialGeneration("${brand}_LIVE")
                    val identity = com.example.data.broker.ModeAccountIdentity(
                        com.example.data.broker.ModePath.valueOf("${brand}_MT5"), brand,
                        secrets.getManagedMT5AccountLogin("${brand}_LIVE"),
                        secrets.getManagedMT5AccountServer("${brand}_LIVE"),
                        com.example.data.broker.AccountMode.LIVE, generation
                    )
                    viewModel.app.modeArmingPolicy.liveLease(
                        identity, now, mt5Snapshot?.hostProfile ?: com.example.data.broker.HostProfile.EPHEMERAL
                    )?.let(::add)
                }
                val account = derivAccount?.takeIf { it.mode.equals("real", true) && it.accountType.equals("real", true) }
                if (account != null) {
                    val identity = com.example.data.broker.ModeAccountIdentity(
                        com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                        com.example.data.broker.AccountMode.LIVE, secrets.getDerivCredentialGeneration("real")
                    )
                    viewModel.app.modeArmingPolicy.liveLease(identity, now)?.let(::add)
                }
            }
            activeLeases.filter { it.expiresAtMs - now in 1..120_000L }.forEach { lease ->
                val reminderKey = lease.identity.fingerprint() + ":" + lease.expiresAtMs
                val reminderSent = secrets.wasLiveLeaseRenewalReminderSent(
                    lease.identity.fingerprint(), lease.expiresAtMs
                )
                val reminderRecorded = reminderSent || secrets.markLiveLeaseRenewalReminderSent(
                    lease.identity.fingerprint(), lease.expiresAtMs
                )
                if (!reminderSent && reminderRecorded && DerivDemoBotService.hasNotificationPermission(context)) {
                    val openApp = android.app.PendingIntent.getActivity(
                        context, reminderKey.hashCode(),
                        Intent(context, com.example.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    val minutes = ((lease.expiresAtMs - now + 59_999L) / 60_000L).coerceAtLeast(1L)
                    manager?.notify(reminderKey.hashCode(), androidx.core.app.NotificationCompat.Builder(context, channelId)
                        .setSmallIcon(com.example.R.drawable.ic_stat_destinedfx)
                        .setContentTitle("DestinedFX · LIVE renewal")
                        .setContentText("${lease.identity.broker}: $minutes min left. Tap to renew.")
                        .setContentIntent(openApp).setAutoCancel(true)
                        .addAction(0, "Review renewal", openApp)
                        .setCategory(androidx.core.app.NotificationCompat.CATEGORY_STATUS).build())
                }
            }
            delay(10_000L)
        }
    }
    val autoPairStartupStatus by viewModel.bridgePairingStartupStatus.collectAsStateWithLifecycle()
    val bridge = remember(mt5Profile, selectedMt5Broker, mt5Mode) {
        if (selectedMt5Broker in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS")) {
            mt5Client(mt5Profile, mt5Mode, selectedMt5Broker)
        } else null
    }

    LaunchedEffect(bridge) {
        val client = bridge ?: return@LaunchedEffect
        while (true) {
            if (client.hasPairing()) {
                runCatching { client.touchHostActivity() }
            }
            liveHostLifecycle = runCatching { client.hostLifecycle() }.getOrNull()
            liveHostLifecycleFetchedAtMs = System.currentTimeMillis()
            delay(5 * 60 * 1_000L)
        }
    }
    suspend fun refreshManagedHostReadiness(client: MT5RemoteBridgeClient): MT5RemoteBridgeClient.ServiceReadiness {
        val runtime = client.checkServiceReadiness()
        val configuration = client.checkServiceConfiguration()
        val merged = runtime.copy(
            perUserTerminalIsolation = configuration.perUserTerminalIsolation
                .takeIf { it.isNotBlank() && it != "unknown" } ?: runtime.perUserTerminalIsolation,
            hostProfile = configuration.hostProfile
                .takeIf { it.isNotBlank() && it != "UNKNOWN" } ?: runtime.hostProfile,
            backupStatus = configuration.backupStatus,
            isolatedSlots = maxOf(runtime.isolatedSlots, configuration.isolatedSlots),
            maxIsolatedSlots = maxOf(runtime.maxIsolatedSlots, configuration.maxIsolatedSlots)
        )
        serviceReadiness = merged
        return merged
    }

    LaunchedEffect(bridge?.baseUrl(), mt5Profile) {
        val client = bridge ?: return@LaunchedEffect
        if (!client.managedConfigured()) {
            serviceReadiness = null
            return@LaunchedEffect
        }
        hostReadinessBusy = true
        try {
            refreshManagedHostReadiness(client)
        } finally {
            hostReadinessBusy = false
        }
    }

    val githubCodespacesClient = remember(secrets) { GitHubCodespacesClient(secrets) }
    // Shares the same Keystore-backed GitHub App token pair, but performs
    // verified forwarded Bridge discovery after GitHub reports the Codespace Available.
    val codespacesLifecycleClient = remember(secrets) { CodespacesLifecycleClient(secrets) }
    var githubCodespacesClientId by remember {
        mutableStateOf(secrets.getCodespacesGitHubClientId().ifBlank { BuildConfig.CODESPACES_GITHUB_CLIENT_ID })
    }
    var githubDeviceAuthorization by remember { mutableStateOf<GitHubCodespacesClient.DeviceAuthorization?>(null) }
    var githubCodespaces by remember { mutableStateOf<List<GitHubCodespacesClient.Codespace>>(emptyList()) }
    var selectedGithubCodespace by remember { mutableStateOf<GitHubCodespacesClient.Codespace?>(null) }
    var githubHostMessage by remember { mutableStateOf("Sign in to keep the connection alive.") }
    var showTradeHelp by remember { mutableStateOf(false) }
    var hostLifecycleBusy by remember { mutableStateOf(false) }
    var showHostStopConfirmation by remember { mutableStateOf(false) }
    var hostApiStatus by remember { mutableStateOf<JSONObject?>(null) }
    var githubHostOperationState by remember { mutableStateOf("UNKNOWN") }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val reason = if (granted) "NOT RUNNING — notifications are enabled. Tap START again."
        else "NOT RUNNING — allow notifications in Android Settings, then tap START again."
        DerivDemoBotService.recordStartBlocked(context, reason)
        message = reason
    }
    val testNotificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            com.example.data.trade.BridgeNotificationPoller.postTest(context)
            message = "Test notification sent. Check the Android notification shade."
        } else {
            message = "Allow notifications in Android Settings, then tap SEND TEST NOTIFICATION again."
        }
    }
    val demoPassLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            message = "No DEMO evidence file was selected. REAL MT5 account authorization is separate."
        } else {
            val result = runCatching {
                val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                require(bytes.size in 1..65536) { "Evidence file must be between 1 byte and 64 KiB." }
                val evidenceDocument = String(bytes, StandardCharsets.UTF_8)
                require(evidenceDocument.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) {
                    "DEMO PASS file must be valid UTF-8 JSON."
                }
                val evidence = JSONObject(evidenceDocument)
                val broker = selectedMt5Broker
                val demoLogin = secrets.getManagedMT5AccountLogin("${broker}_DEMO")
                val demoServer = secrets.getManagedMT5AccountServer("${broker}_DEMO")
                val paths = evidence.optJSONArray("evidence_paths")
                val valid = isValidDemoPassEvidence(
                    expectedBroker = broker,
                    expectedLogin = demoLogin,
                    expectedServer = demoServer,
                    broker = evidence.optString("broker"),
                    mode = evidence.optString("mode"),
                    status = evidence.optString("status"),
                    login = evidence.optString("account_login"),
                    server = evidence.optString("server"),
                    soakDays = evidence.optInt("soak_days", -1),
                    orderLifecyclePass = evidence.optBoolean("order_lifecycle_pass", false),
                    dailyReconciliationPass = evidence.optBoolean("daily_reconciliation_pass", false),
                    restartTestPass = evidence.optBoolean("restart_test_pass", false),
                    riskControlsPass = evidence.optBoolean("risk_controls_pass", false),
                    evidencePathCount = paths?.length() ?: 0,
                )
                require(valid) { "DEMO PASS evidence is incomplete or does not match the selected broker's saved DEMO account." }
                require(mt5Mode == "DEMO") { "Select and verify the DEMO slot before importing a DEMO PASS." }
                val fresh = mt5Snapshot ?: throw IllegalStateException("Connect MT5 before DEMO acceptance.")
                require(isVerifiedMt5Connection(
                    snapshotConnected = fresh.connected,
                    workerReady = fresh.workerStatus == "READY",
                    terminalOnline = fresh.terminalOnline,
                    heartbeatFresh = fresh.heartbeatFresh,
                    accountVerified = fresh.accountVerified,
                    brokerIdentityVerified = fresh.brokerIdentityVerified,
                    actualMode = fresh.actualAccountMode,
                    expectedMode = "DEMO",
                    actualLogin = fresh.actualLogin,
                    expectedLogin = demoLogin,
                    actualServer = fresh.actualServer,
                    expectedServer = demoServer
                ) && fresh.snapshotsValid) { "The connected MT5 account does not match the selected DEMO account." }
                val generation = secrets.getManagedMT5CredentialGeneration("${broker}_DEMO")
                require(generation.isNotBlank()) { "Current MT5 credential generation is unavailable; log in to the DEMO account again." }
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                val modeIdentity = com.example.data.broker.ModeAccountIdentity(
                    path = com.example.data.broker.ModePath.valueOf("${broker}_MT5"),
                    broker = broker, accountId = demoLogin, server = demoServer,
                    mode = com.example.data.broker.AccountMode.DEMO, credentialGeneration = generation
                )
                Triple(modeIdentity, digest, evidenceDocument)
            }
            result.onSuccess { (identity, digest, evidenceDocument) ->
                pendingMt5DemoPassIdentity = identity
                pendingMt5DemoPassDigest = digest
                pendingMt5DemoPassDocument = evidenceDocument
                message = "DEMO PASS evidence validated read-only for $selectedMt5Broker. Explicit owner acceptance is still required; no execution was enabled."
            }.onFailure {
                message = "DEMO PASS file rejected: ${it.message?.take(180) ?: "invalid evidence"}. This does not alter the separate REAL MT5 login/confirmation flow."
            }
        }
    }
    val selectMt5Slot: (String, String) -> Unit = { brand, mode ->
        val changed = selectedMt5Broker != brand || mt5Mode != mode
        val previousBridge = bridge
        val applySelection = selection@{
            if (!viewModel.selectMt5AccountProfile(brand, mode)) {
                message = "Could not save the MT5 account."
                return@selection
            }
            selectedMt5Broker = brand; mt5Mode = mode
            broker = BrokerType.forBrand(brand); viewModel.selectBroker(BrokerType.forBrand(brand))
            message = if (mode == "LIVE") {
                "REAL MT5 selected. Log in to the REAL account, then press CONFIRM REAL TRADE."
            } else null
        }
        if (changed && (broker.usesManagedMt5Terminal || broker == BrokerType.DERIV) && previousBridge?.hasPairing() == true) {
            scope.launch {
                if (busy) { message = "Wait for the current account action before switching slots."; return@launch }
                busy = true
                try {
                    stopAndRevokeManagedMt5ForSwitch(
                        accountMode = mt5Mode,
                        revocationPending = { requireNotNull(previousBridge).isRevocationPending() },
                        clearLiveAuthorization = { requireNotNull(previousBridge).clearLiveAuthorization() },
                        stopAndConfirm = {
                            stopManagedMt5AndConfirm(requireNotNull(previousBridge), "STOP") { mt5Snapshot = it }
                        },
                        revoke = { requireNotNull(previousBridge).revoke() },
                    )
                    applySelection()
                } catch (e: Exception) {
                    message = "Slot switch is blocked. The previous account remains selected until STOP and logout are verified."
                } finally { busy = false }
            }
        } else applySelection()
    }
    val selectBrokerType: (BrokerType) -> Unit = { type ->
        val previousBridge = bridge
        if (type != broker && (broker.usesManagedMt5Terminal || broker == BrokerType.DERIV) && previousBridge?.hasPairing() == true) {
            scope.launch {
                if (busy) { message = "Wait for the current account action before switching brokers."; return@launch }
                busy = true
                try {
                    stopAndRevokeManagedMt5ForSwitch(
                        accountMode = mt5Mode,
                        revocationPending = { requireNotNull(previousBridge).isRevocationPending() },
                        clearLiveAuthorization = { requireNotNull(previousBridge).clearLiveAuthorization() },
                        stopAndConfirm = {
                            stopManagedMt5AndConfirm(requireNotNull(previousBridge), "STOP") { mt5Snapshot = it }
                        },
                        revoke = { requireNotNull(previousBridge).revoke() },
                    )
                    broker = type
                    viewModel.selectBroker(type)
                    message = null
                } catch (e: Exception) {
                    message = "Broker switch is blocked. The previous account remains selected until STOP and logout are verified."
                } finally { busy = false }
            }
        } else { broker = type; viewModel.selectBroker(type); message = null }
    }
    val derivUnresolvedCount = derivAccount?.let { account ->
        derivExecutionRecords.count { it.accountId == account.loginId && it.accountMode.equals(account.mode, true) && it.status in setOf("ORDER_SUBMITTING", "ORDER_PENDING", "EXECUTION_UNKNOWN", "RECONCILIATION_REQUIRED") }
    } ?: 0
    val derivAccountReady = derivAccount?.let { viewModel.app.derivBrokerGateway.isAccountReadyForTrading(it, derivUnresolvedCount) } == true
    val derivDemoAccepted = derivAccount?.let { account ->
        account.mode.equals("demo", true) && secrets.hasCurrentDerivDemoAcceptance(
            account.loginId, account.currency, account.authenticatedSessionId, account.credentialGeneration
        )
    } == true
    val derivLifecycleLabel = when {
        derivState == com.example.data.deriv.DerivConnectionState.AUTH_FAILED -> "AUTH FAILED"
        derivState in setOf(com.example.data.deriv.DerivConnectionState.CONNECTING, com.example.data.deriv.DerivConnectionState.AUTHENTICATING, com.example.data.deriv.DerivConnectionState.ACCOUNT_VERIFICATION, com.example.data.deriv.DerivConnectionState.SYNCHRONIZING, com.example.data.deriv.DerivConnectionState.RECONNECTING) -> "SYNCHRONIZING"
        derivAccountReady -> "READY"
        else -> "NOT READY"
    }

    LaunchedEffect(broker, mt5Profile, mt5Mode, autoPairStartupStatus) {
        if (selectedMt5Broker in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS")) {
            login = secrets.getManagedMT5AccountLogin(mt5Profile)
            server = deepLinkServer?.takeIf { it.first == mt5Profile }?.second
                ?: secrets.getManagedMT5AccountServer(mt5Profile)
            accessType = "MASTER"
            savePassword = secrets.isManagedMT5AccountPasswordSaveEnabled(mt5Profile)
            password = if (savePassword) secrets.getManagedMT5AccountPassword(mt5Profile) else ""
        }
        if ((broker.usesManagedMt5Terminal || broker == BrokerType.DERIV) && bridge?.managedConfigured() == true && bridge.hasPairing()) {
            // The ViewModel owns this poller so Telegram alerts continue across app tabs.
            viewModel.startManagedMt5BridgeMonitor(bridge, mt5Profile, mt5Mode)
            while (true) {
                hostApiStatus = runCatching { bridge.hostStatus() }.getOrNull()
                delay(5_000L)
            }
        } else {
            viewModel.clearManagedMt5BridgeMonitor()
        }
    }

    val connected = when (broker) {
        in setOf(BrokerType.MT5, BrokerType.FBS, BrokerType.EXNESS, BrokerType.HFM, BrokerType.XS) -> mt5Snapshot?.let {
            isVerifiedMt5Connection(
                snapshotConnected = it.connected,
                workerReady = it.workerStatus == "READY",
                terminalOnline = it.terminalOnline,
                heartbeatFresh = it.heartbeatFresh,
                accountVerified = it.accountVerified,
                brokerIdentityVerified = it.brokerIdentityVerified,
                actualMode = it.actualAccountMode,
                expectedMode = mt5Mode,
                actualLogin = it.actualLogin,
                expectedLogin = secrets.getManagedMT5AccountLogin(mt5Profile),
                actualServer = it.actualServer,
                expectedServer = secrets.getManagedMT5AccountServer(mt5Profile),
            )
        } == true
        BrokerType.DERIV -> (mt5Snapshot?.let {
            isVerifiedMt5Connection(
                snapshotConnected = it.connected,
                workerReady = it.workerStatus == "READY",
                terminalOnline = it.terminalOnline,
                heartbeatFresh = it.heartbeatFresh,
                accountVerified = it.accountVerified,
                brokerIdentityVerified = it.brokerIdentityVerified,
                actualMode = it.actualAccountMode,
                expectedMode = mt5Mode,
                actualLogin = it.actualLogin,
                expectedLogin = secrets.getManagedMT5AccountLogin(mt5Profile),
                actualServer = it.actualServer,
                expectedServer = secrets.getManagedMT5AccountServer(mt5Profile),
            )
        } == true)
        // Deriv Options API readiness is a separate path: it must not
        // satisfy MT5 connected/dashboard for any broker/mode.
        else -> connectionStatus == com.example.data.broker.BrokerConnectionStatus.CONNECTED
    }
    val identityConnected = mt5Snapshot?.let {
        it.identityConnected && it.terminalOnline && it.heartbeatFresh &&
            it.actualAccountMode == mt5Mode &&
            it.actualLogin == secrets.getManagedMT5AccountLogin(mt5Profile) &&
            it.actualServer == secrets.getManagedMT5AccountServer(mt5Profile)
    } == true
    LaunchedEffect(connected, identityConnected, mt5Snapshot?.actualLogin, mt5Snapshot?.actualServer) {
        if (connected || identityConnected) sessionLatched = true
        val snap = mt5Snapshot
        if (snap != null && snap.actualLogin.isNotBlank() && (
            snap.actualLogin != secrets.getManagedMT5AccountLogin(mt5Profile) ||
                snap.actualServer != secrets.getManagedMT5AccountServer(mt5Profile) ||
                snap.actualAccountMode != mt5Mode
            )) sessionLatched = false
        refreshSavedAccounts()
    }
    // Consume a Telegram account-picker selection once: prefill the login
    // screen exactly like a picker tap (saved-slot login, blank password,
    // link server). FBS demo/live open the same secure sign-in form. The selected
    // profile is adopted for real only after verified sign-in (existing
    // adoptVerifiedMt5AccountProfile), so Trade Review never moves early.
    // A live/latched session is never switched or stopped by a link.
    LaunchedEffect(pendingAccountSelection, busy, connected, sessionLatched) {
        val selection = pendingAccountSelection ?: return@LaunchedEffect
        // Wait out an in-flight sign-in; this effect reruns when busy clears.
        if (busy) return@LaunchedEffect
        viewModel.clearPendingAccountSelection()
        if (connected || sessionLatched) {
            if (selection.broker != selectedMt5Broker || selection.mode != mt5Mode) {
                message = "Telegram selected ${mt5BotBrokerName(selection.broker)} " +
                    "${if (selection.mode == "LIVE") "Live" else "Demo"} (${selection.server}). " +
                    "Sign out of the current account first to switch \u2014 nothing was changed."
            }
            return@LaunchedEffect
        }
        deepLinkServer = selection.profile to selection.server
        accountDeepLinkEpoch++
        selectedMt5Broker = selection.broker
        mt5Mode = selection.mode
        broker = BrokerType.forBrand(selection.broker)
        viewModel.selectBroker(BrokerType.forBrand(selection.broker))
        viewModel.selectMt5AccountProfile(selection.broker, selection.mode)
        login = secrets.getManagedMT5AccountLogin(selection.profile)
        server = selection.server
        password = ""
        message = null
        showAccountPicker = false
    }
    val running = when (broker) {
        in setOf(BrokerType.MT5, BrokerType.FBS, BrokerType.EXNESS, BrokerType.HFM, BrokerType.XS) -> mt5Snapshot?.state in setOf("RUNNING", "PAUSED")
        BrokerType.DERIV -> mt5Snapshot?.state in setOf("RUNNING", "PAUSED") ||
            derivBotServiceState in setOf("RUNNING", "PAUSED")
        else -> botActive
    }
    val botUiState = deriveBotUiState(
        busy = busy,
        connected = connected,
        pairingRequired = (broker.usesManagedMt5Terminal || broker == BrokerType.DERIV) && !bridge?.hasPairing().orFalse(),
        terminalOnline = if ((broker.usesManagedMt5Terminal || broker == BrokerType.DERIV)) mt5Snapshot?.terminalOnline else null,
        heartbeatFresh = if ((broker.usesManagedMt5Terminal || broker == BrokerType.DERIV)) mt5Snapshot?.heartbeatFresh else null,
        terminalState = if ((broker.usesManagedMt5Terminal || broker == BrokerType.DERIV)) mt5Snapshot?.state else if (running) "RUNNING" else null,
        blocked = (broker.usesManagedMt5Terminal || broker == BrokerType.DERIV) && mt5Mode == "LIVE" && mt5Snapshot?.liveAuthorized != true,
        error = message?.contains("failed", ignoreCase = true) == true,
    )

    suspend fun wakeCodespacesHostForMt5(
        client: MT5RemoteBridgeClient,
        reportStage: (com.example.ui.bot.ConnectStage) -> Unit,
    ) {
        reportStage(com.example.ui.bot.ConnectStage.WAKING_ENGINE)
        val readiness = viewModel.app.awaitManagedMt5Host()
        check(client.managedConfigured() && readiness.hostRuntimeReady &&
            readiness.database.equals("ok", ignoreCase = true) &&
            readiness.managedExecution.equals("configured", ignoreCase = true) &&
            readiness.perUserTerminalIsolation.equals("VERIFIED", ignoreCase = true)) {
            "Connection is not ready. Your login was not sent."
        }
        serviceUrl = secrets.getManagedMT5ServiceUrl()
        serviceReadiness = readiness
        githubHostOperationState = "ACTIVE"
        githubHostMessage =
            "Connection ready. Continue with your MT5 login."
    }

    suspend fun runBotCommand(action: String, scanOnly: Boolean = false): String {
        val client = bridge ?: return "Select a broker account and sign in first."
        if (!client.hasPairing()) return "Sign in to your MT5 account first."
        val snapshot = mt5Snapshot
        // Scan-only START/RESUME may run on an identity-verified zero-
        // balance account whose execution snapshot is not "connected".
        val scanPath = (scanOnly && action == "START") ||
            (action == "CONTINUE" && snapshot?.scanOnly == true)
        if (snapshot == null || !snapshot.terminalOnline ||
            (!snapshot.connected && !(scanPath && snapshot.identityConnected))) {
            return "Not connected: " + com.example.data.trade.maskedMt5ErrorDetail(
                snapshot?.connectionErrorCode?.ifBlank { snapshot.connectionWarning }
                    ?: snapshot?.connectionWarning.orEmpty()
            ).ifBlank { "no fresh terminal state" } + ". Try again in a few seconds."
        }
        val command = if (action == "CONTINUE") "RESUME" else action
        // Duplicate-START + LIVE typed-confirmation gate, enforced here so it
        // cannot be bypassed by a double tap, recomposition, or stale UI.
        botStartBlockReason(
            command = command,
            selectedMode = mt5Mode,
            actualMode = snapshot.actualAccountMode,
            liveAuthorized = snapshot.liveAuthorized,
            terminalState = snapshot.state,
            startInFlight = botStartInFlight,
            scanOnly = (scanOnly && command == "START") ||
                (command == "RESUME" && snapshot.scanOnly),
        )?.let { return it }
        if (command == "START") botStartInFlight = true
        try {
        if (command == "STOP") {
            return stopManagedMt5AndConfirm(client, "STOP") { mt5Snapshot = it }
        }
        if (command == "EMERGENCY_STOP") {
            return stopManagedMt5AndConfirm(client, "EMERGENCY_STOP") { mt5Snapshot = it }
        }
        val config = if (command == "START") {
            val bot = runCatching { viewModel.findBestBotOpportunity() }.getOrElse {
                return it.message ?: "Bot configuration is not ready. Check strategy, symbol, risk and lot."
            }
            botStartConfig(bot, snapshot.brokerQuotes.orEmpty().map { it.symbol }, scanOnly = scanOnly)
        } else if (command == "RESUME" && snapshot.scanOnly) {
            JSONObject().put("scan_only", true)
        } else JSONObject()
        val result = client.command(UUID.randomUUID().toString(), command, config)
        // Poll for the terminal ack so RUNNING shows as soon as the terminal
        // confirms, instead of waiting for the next monitor cycle (START lag).
        var ackedState = ""
        if (result.queued && command in setOf("START", "RESUME")) {
            repeat(18) {
                if (ackedState in setOf("RUNNING", "PAUSED")) return@repeat
                runCatching { client.state() }.getOrNull()?.let {
                    mt5Snapshot = it
                    mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                    ackedState = it.state.uppercase()
                }
                if (ackedState !in setOf("RUNNING", "PAUSED")) delay(350L)
            }
        } else {
            runCatching { client.state() }.getOrNull()?.let {
                mt5Snapshot = it
                mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                ackedState = it.state.uppercase()
            }
        }
        val outcome = when {
            !result.queued -> cleanBotCommandError(result.detail, command)
            command == "START" && scanOnly && ackedState in setOf("RUNNING", "PAUSED") ->
                "Scan-only started on $selectedMt5Broker $mt5Mode. It scans and ranks symbols; no order will be placed."
            command == "START" && ackedState in setOf("RUNNING", "PAUSED") ->
                "Bot started on $selectedMt5Broker $mt5Mode. It trades the selected strategy; every action is logged and notified."
            command == "START" ->
                "START sent to the terminal — waiting for it to confirm RUNNING. Status updates automatically."
            command == "RESUME" -> "Bot continued."
            else -> "Bot stopped."
        }
        if (result.queued && command in setOf("START", "RESUME", "STOP")) {
            com.example.autobot.AutoBotRuntime.post(
                com.destinedfx.core.autobot.NotificationCategory.BOT_TRADES,
                if (command == "STOP") com.destinedfx.core.autobot.NotificationTone.WARNING
                else com.destinedfx.core.autobot.NotificationTone.PROFIT,
                if (command == "STOP") "Bot stopped"
                else if (scanOnly) "Scan-only started (no trades)" else "Bot started",
                outcome,
                com.destinedfx.core.autobot.NotificationTarget.BOT,
            )
        }
        return outcome
        } finally {
            if (command == "START") botStartInFlight = false
        }
    }

    // Active terminal account that is NOT the selected slot: visible on
    // the picker/login screens with a working sign-out, for every
    // broker/mode. Without this the 409 error directed users to a
    // dashboard ACCOUNT tab that only exists once connected.
    val activeMt5Account: ActiveMt5AccountUi? = mt5Snapshot?.takeIf { snap ->
        snap.actualLogin.isNotBlank() && snap.terminalOnline && (
            snap.actualLogin != secrets.getManagedMT5AccountLogin(mt5Profile) ||
                snap.actualServer != secrets.getManagedMT5AccountServer(mt5Profile) ||
                snap.actualAccountMode != mt5Mode
            )
    }?.let { snap ->
        ActiveMt5AccountUi(
            brokerLabel = snap.actualCompany.ifBlank {
                com.example.ui.bot.mt5BotBrokerName(selectedMt5Broker)
            },
            modeLabel = when (snap.actualAccountMode.uppercase()) {
                "LIVE" -> "Live"; "DEMO" -> "Demo"; else -> snap.actualAccountMode
            },
            server = snap.actualServer,
            maskedLogin = MT5RemoteBridgeClient.maskedLogin(snap.actualLogin),
            botState = snap.state,
            positionCount = snap.positions?.size,
            orderCount = snap.activeOrders?.size,
        )
    }
    // If the terminal identity is not yet readable (provisioning/unknown
    // state) the error still directs to SIGN OUT ACTIVE ACCOUNT, so the
    // panel must exist with a generic identity rather than dead-end.
    val activeMt5AccountPanel: ActiveMt5AccountUi? = activeMt5Account
        ?: if (message?.contains("SIGN OUT ACTIVE ACCOUNT", ignoreCase = true) == true) {
            ActiveMt5AccountUi(
                brokerLabel = "MT5", modeLabel = "", server = "active account",
                maskedLogin = "***", botState = mt5Snapshot?.state.orEmpty(),
                positionCount = mt5Snapshot?.positions?.size,
                orderCount = mt5Snapshot?.activeOrders?.size,
            )
        } else null
    val signOutActiveMt5Account: () -> Unit = {
        if (!busy) scope.launch {
            busy = true
            try {
                // The pairing token may live under another broker/mode
                // slot (one shared terminal): find whichever slot holds it.
                val client = bridge?.takeIf { it.hasPairing() }
                    ?: listOf("DERIV", "FBS", "EXNESS", "HFM", "XS").firstNotNullOfOrNull { brand ->
                        listOf("DEMO", "LIVE").firstNotNullOfOrNull { mode ->
                            mt5Client("${brand}_$mode", mode, brand)
                                .takeIf { it.hasPairing() }
                        }
                    }
                    ?: bridge
                if (client == null || !client.hasPairing()) {
                    message = "No active MT5 session found on this phone. Tap SIGN IN to continue."
                } else {
                    if (mt5Snapshot?.actualAccountMode == "LIVE") {
                        runCatching { client.clearLiveAuthorization(force = true) }
                    }
                    client.revoke()
                    viewModel.clearManagedMt5BridgeMonitor()
                    mt5Snapshot = null
                    sessionLatched = false
                    message = "Active account signed out. Sign in to any Demo or Live account now."
                }
            } catch (e: Exception) {
                message = "Sign-out did not complete: ${e.message?.take(160) ?: "unknown error"}"
            } finally {
                busy = false
            }
        }
    }
    if (!connected && !identityConnected && !sessionLatched) {
        if (showAccountPicker) {
            Mt5AccountPickerScreen(
                activeAccount = activeMt5AccountPanel,
                activeAccountBusy = busy,
                onSignOutActive = signOutActiveMt5Account,
                onSelectBroker = { brand, mode ->
                    // Simple login: Demo list / Live list row seeds that
                    // slot's own saved login/server, password blank.
                    selectedMt5Broker = brand
                    mt5Mode = mode
                    broker = BrokerType.forBrand(brand)
                    viewModel.selectBroker(BrokerType.forBrand(brand))
                    if (mode != selectedMt5ModeFromViewModel) viewModel.selectMt5Mode(mode)
                    viewModel.selectMt5AccountProfile(brand, mode)
                    val profile = "${brand}_$mode"
                    login = secrets.getManagedMT5AccountLogin(profile)
                    server = secrets.getManagedMT5AccountServer(profile).ifBlank { defaultServer(brand, mode) }
                    message = null
                    showAccountPicker = false
                },
            )
        } else {
            // Keyed by broker+mode: toggling DEMO<->LIVE reseeds that
            // slot's saved login/server and always starts password blank,
            // so demo credentials never carry into live (or back).
            androidx.compose.runtime.key(selectedMt5Broker, mt5Mode, accountDeepLinkEpoch) {
                Mt5BrokerLoginScreen(
                    brand = selectedMt5Broker,
                    mode = mt5Mode,
                    initialLogin = login,
                    initialServer = server,
                    busy = busy,
                    message = message,
                    onModeChange = { mode ->
                        mt5Mode = mode
                        if (mode != selectedMt5ModeFromViewModel) viewModel.selectMt5Mode(mode)
                        // Seed the target slot exactly as saved (login +
                        // exact server), not the other mode's values and
                        // not a catalog default over a saved exact server.
                        val profile = "${selectedMt5Broker}_$mode"
                        login = secrets.getManagedMT5AccountLogin(profile)
                        server = secrets.getManagedMT5AccountServer(profile)
                            .ifBlank { defaultServer(selectedMt5Broker, mode) }
                        message = null
                    },
                    onBack = {
                        showAccountPicker = true
                        message = null
                    },
                    activeAccount = activeMt5AccountPanel,
                    onSignOutActive = signOutActiveMt5Account,
                    onSignIn = { typedLogin, typedPassword, typedServer, save ->
                        if (!busy) scope.launch {
                            busy = true
                            message = null
                                val startedAt = System.currentTimeMillis()
                            val brand = selectedMt5Broker
                            val mode = mt5Mode
                            val profile = "${brand}_$mode"
                            try {
                                // Do NOT adopt the profile before verification: a
                                // wrong password must not move the selected
                                // account away from the session that is actually
                                // signed in (Trade Review then said "login to
                                // see" for a logged-in user).
                                viewModel.selectBroker(BrokerType.forBrand(brand))
                                broker = BrokerType.forBrand(brand)
                                val client = mt5Client(profile, mode, brand)
                                // Terminal recovering (e.g. 4-hour cycle): retry once
                                // automatically instead of dead-ending the sign-in.
                                var snapshot = try {
                                    client.registerManagedAccount(
                                    login = typedLogin,
                                    password = typedPassword,
                                    server = typedServer,
                                    accessType = "MASTER",
                                    consent = true,
                                    savePasswordLocally = save,
                                    )
                                } catch (first: Exception) {
                                    // Definitive terminal answers are never auto-retried
                                    // (that would just resend the password): wrong
                                    // credentials, a server missing from the terminal
                                    // server list, disabled account.
                                    if (!mt5LoginRetryable(first)) throw first
                                    message = "Sign-in service did not answer. Retrying once automatically…"
                                    delay(2_000L)
                                    // Transport close after the login POST may
                                    // mean the bridge already queued this exact
                                    // job: guard with state() before any
                                    // re-POST. Active same-identity job ->
                                    // poll it, never resend the password.
                                    // Guard itself unreachable -> surface the
                                    // transport error, no blind re-POST.
                                    val guarded = if (mt5LoginRetryNeedsJobGuard(first)) {
                                        val guardState = runCatching { client.state() }
                                            .getOrElse { throw first }
                                        val managed = guardState.raw
                                            .optJSONObject("managed_execution")
                                        // A definitive FAILED verdict for this
                                        // attempt must not earn a password
                                        // re-POST either.
                                        if (guardState.workerStatus.uppercase() == "FAILED" &&
                                            guardState.connectionErrorCode.uppercase() in setOf(
                                                "WRONG_CREDENTIALS", "INVALID_ACCOUNT",
                                                "INVALID_LOGIN", "AUTH_FAILED",
                                                "SERVER_NOT_FOUND", "ACCOUNT_DISABLED",
                                                "PLATFORM_MT4_UNSUPPORTED",
                                                "LOGIN_FAILED_UNCLASSIFIED",
                                                "MT5_ACCOUNT_PROFILE_MISMATCH",
                                            )
                                        ) {
                                            throw IllegalStateException(
                                                guardState.connectionErrorCode + " " +
                                                    guardState.connectionWarning
                                            )
                                        }
                                        if (MT5RemoteBridgeClient.activeJobMatchesIdentity(
                                                workerStatus = guardState.workerStatus,
                                                managedBrand = managed?.optString("broker_brand").orEmpty(),
                                                managedMode = managed?.optString("account_mode").orEmpty(),
                                                requestedLogin = managed?.optString("requested_login").orEmpty(),
                                                requestedServer = managed?.optString("requested_server").orEmpty(),
                                                brand = brand, mode = mode,
                                                login = typedLogin, server = typedServer,
                                            )
                                        ) guardState else null
                                    } else null
                                    // Same client (pending profile survives) +
                                    // forced rediscovery: the first attempt
                                    // may have skipped the health probe on a
                                    // saved Funnel origin, so a stale/blocked
                                    // tunnel URL must not strand sign-in.
                                    guarded ?: client.registerManagedAccount(
                                        login = typedLogin,
                                        password = typedPassword,
                                        server = typedServer,
                                        accessType = "MASTER",
                                        consent = true,
                                        savePasswordLocally = save,
                                        forceBridgeRediscovery = true,
                                    )
                                }
                                mt5Snapshot = snapshot
                                mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                                viewModel.startManagedMt5BridgeMonitor(client, profile, mode)
                                // Poll until a terminal job state or the
                                // 90 s budget: worker auth can take far
                                // longer than the old 10 s, which then
                                // misreported AUTHENTICATING as a profile
                                // mismatch. Stage text keeps it alive;
                                // poll transport errors surface as
                                // transport, never mismatch.
                                var lastPollFailure: Exception? = null
                                val deadline = System.currentTimeMillis() + MT5_SIGN_IN_POLL_BUDGET_MS
                                while (System.currentTimeMillis() < deadline) {
                                    if ((snapshot.connected || snapshot.identityConnected) && snapshot.terminalOnline && snapshot.heartbeatFresh) break
                                    if (mt5SignInTerminalFailure(
                                            snapshot.workerStatus, snapshot.managedState,
                                            snapshot.connectionErrorCode,
                                        )
                                    ) break
                                    message = mt5SignInStageMessage(
                                        brand = brand, mode = mode, server = typedServer,
                                        workerStatus = snapshot.workerStatus,
                                        managedState = snapshot.managedState,
                                        elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000L,
                                    )
                                    delay(750L)
                                    try {
                                        snapshot = client.state()
                                        lastPollFailure = null
                                        mt5Snapshot = snapshot
                                        mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                                    } catch (pollFailure: Exception) {
                                        if (!mt5LoginRetryable(pollFailure) &&
                                            pollFailure !is MT5RemoteBridgeClient.BridgeTransportException
                                        ) throw pollFailure
                                        lastPollFailure = pollFailure
                                        message = friendlyMt5LoginError(
                                            pollFailure, brand = brand,
                                            server = typedServer, mode = mode,
                                        ) + " Still checking…"
                                    }
                                }
                                if ((snapshot.connected || snapshot.identityConnected) &&
                                    snapshot.terminalOnline &&
                                    snapshot.actualLogin == typedLogin) {
                                    // Terminal verified this exact login connected:
                                    // only now does the selected profile follow it
                                    // everywhere (no fake success on a queued or
                                    // failed attempt, FBS included).
                                    viewModel.adoptVerifiedMt5AccountProfile(brand, mode)
                                }
                                if ((snapshot.connected || snapshot.identityConnected) &&
                                    snapshot.terminalOnline && snapshot.heartbeatFresh &&
                                    snapshot.actualLogin == typedLogin &&
                                    snapshot.actualServer == typedServer &&
                                    snapshot.actualAccountMode == mode) {
                                                login = typedLogin
                                    server = typedServer
                                    val elapsed = System.currentTimeMillis() - startedAt
                                    message = "Signed in in ${String.format(Locale.US, "%.1f", elapsed / 1000.0)}s"
                                    com.example.autobot.AutoBotRuntime.loginAudit(
                                        broker = brand, server = typedServer, login = typedLogin,
                                        elapsedMs = elapsed, failureReason = null,
                                        startedAtMillis = startedAt,
                                    )
                                    refreshSavedAccounts()
                                    showAccountPicker = false
                                } else {
                                    message = when {
                                        lastPollFailure != null -> friendlyMt5LoginError(
                                            lastPollFailure!!,
                                            brand = brand, server = typedServer, mode = mode,
                                        )
                                        MT5RemoteBridgeClient.signInInProgress(
                                            snapshot.workerStatus, snapshot.managedState,
                                        ) -> mt5SignInStageTimeoutMessage(
                                            brand = brand, mode = mode, server = typedServer,
                                            workerStatus = snapshot.workerStatus,
                                            managedState = snapshot.managedState,
                                        )
                                        else -> friendlyMt5LoginError(
                                            IllegalStateException(
                                                snapshot.connectionErrorCode.ifBlank {
                                                    snapshot.connectionWarning.ifBlank {
                                                        "NO_ERROR_DETAIL"
                                                    }
                                                } + " " + snapshot.connectionWarning
                                            ),
                                            brand = brand, server = typedServer, mode = mode,
                                        )
                                    } + if (snapshot.catalogueSeedReason.startsWith("CATALOGUE_SEED")) {
                                        " Server-list seed failed (${snapshot.catalogueSeedReason})."
                                    } else ""
                                    com.example.autobot.AutoBotRuntime.loginAudit(
                                        broker = brand, server = typedServer, login = typedLogin,
                                        elapsedMs = System.currentTimeMillis() - startedAt,
                                        failureReason = message, startedAtMillis = startedAt,
                                    )
                                }
                            } catch (failure: Exception) {
                                message = friendlyMt5LoginError(
                                    failure, brand = brand, server = typedServer, mode = mode,
                                )
                                com.example.autobot.AutoBotRuntime.loginAudit(
                                    broker = brand, server = typedServer, login = typedLogin,
                                    elapsedMs = System.currentTimeMillis() - startedAt,
                                    failureReason = message, startedAtMillis = startedAt,
                                )
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
        return
    }

        if (connected || (broker.usesManagedMt5Terminal || broker == BrokerType.DERIV)) {
            val tradingUi = botTradingUi(mt5Snapshot)
            BotTradingDashboard(
                ui = tradingUi,
                busy = busy,
                message = message,
                selectedMode = mt5Mode,
                onPoll = {
                    val client = bridge
                    if (client != null) {
                        runCatching { client.state() }.getOrNull()?.let {
                            mt5Snapshot = it
                            mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                        }
                    }
                },
                onRefreshHistory = { loadBotHistory(bridge, mt5Snapshot) },
                onClosePosition = { ticket -> viewModel.closeAnalyzerPosition(ticket) },
                onTightenStop = { ticket, newStopLoss -> viewModel.tightenAnalyzerStop(ticket, newStopLoss) },
                onPlaceOrder = { side, volume, sl, tp ->
                    val liveBlock = manualLiveOrderBlockReason(
                        selectedMode = mt5Mode,
                        actualMode = mt5Snapshot?.actualAccountMode,
                        liveAuthorized = mt5Snapshot?.liveAuthorized == true,
                    )
                    if (liveBlock != null) {
                        liveBlock
                    } else {
                    val symbol = tradingUi.primarySymbol.ifBlank { botSymbol }
                        .ifBlank { tradingUi.quotes.firstOrNull()?.symbol.orEmpty() }
                    if (symbol.isBlank()) {
                        "Order rejected: no live symbol is available."
                    } else {
                        runCatching {
                            viewModel.placeAnalyzerMarketOrder(symbol, side, volume, sl, tp)
                        }.getOrElse { "Order rejected: ${it.message ?: "unknown error"}" }
                    }
                    }
                },
                botState = mt5Snapshot?.state ?: "STOPPED",
                botStrategyId = botStrategyId,
                botSymbol = botSymbol.replace("/", ""),
                botRiskPercent = botRiskPercent,
                botLot = botLot,
                onBotConfigChange = { strategyId, symbol, risk, lot ->
                    viewModel.selectBotStrategy(strategyId)
                    if (symbol.isNotBlank()) viewModel.selectBotTicker(symbol)
                    viewModel.setBotRiskPercent(risk)
                    viewModel.setBotLot(lot)
                },
                onStartBot = { runBotCommand("START") },
                onStartScanOnly = { runBotCommand("START", scanOnly = true) },
                onAuthorizeLive = { typedConfirmation ->
                    val client = bridge ?: error("Sign in to your MT5 account first.")
                    // Exact typed phrase only — no trim/case/empty bypass, and
                    // a wrong phrase must not fetch or burn a server challenge.
                    require(typedConfirmation == LIVE_TYPED_CONFIRMATION_PHRASE) {
                        "Type the exact phrase shown to confirm real trading."
                    }
                    val challenge = client.liveChallenge()
                    require(isExactLiveTypedConfirmation(typedConfirmation, challenge.typedConfirmation)) {
                        "Type the exact phrase shown to confirm real trading."
                    }
                    client.authorizeLiveSession(challenge.challengeId, typedConfirmation)
                    runCatching { client.state() }.getOrNull()?.let {
                        mt5Snapshot = it
                        mt5SnapshotReceivedAtMs = System.currentTimeMillis()
                    }
                    "Live trading confirmed for this account session."
                },
                onStopBot = { runBotCommand("STOP") },
                onContinueBot = { runBotCommand("CONTINUE") },
                onLogout = {
                    scope.launch {
                        busy = true
                        try {
                            val client = bridge
                            if (client != null) {
                                client.revoke()
                                viewModel.clearManagedMt5BridgeMonitor()
                                mt5Snapshot = null
                                sessionLatched = false
                                showAccountPicker = true
                                message = "Logged out. MT5 terminal shut down; open positions remain at the broker."
                            } else {
                                message = "No MT5 session to log out."
                            }
                        } catch (e: Exception) {
                            message = "Logout did not complete: ${e.message?.take(160) ?: "unknown error"}"
                        } finally {
                            busy = false
                        }
                    }
                },
                onSwitchAccount = {
                    scope.launch {
                        busy = true
                        try {
                            val client = bridge
                            if (client != null) {
                                client.revoke()
                                viewModel.clearManagedMt5BridgeMonitor()
                                mt5Snapshot = null
                                sessionLatched = false
                                showAccountPicker = true
                                message = "Account switched. Log in with the account you want to use."
                            } else {
                                message = "No MT5 session to switch."
                            }
                        } catch (e: Exception) {
                            message = "Switch did not complete: ${e.message?.take(160) ?: "unknown error"}"
                        } finally {
                            busy = false
                        }
                    }
                },
                onShowTradeHelp = { showTradeHelp = true },
                onTestNotification = {
                    if (com.example.data.trade.BridgeNotificationChannels.canPost(context)) {
                        val posted = com.example.data.trade.BridgeNotificationPoller.postTest(context)
                        if (posted) "Test notification sent. Check the Android notification shade."
                        else "Test notification failed. Check notification permission."
                    } else {
                        testNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        "Requesting notification permission..."
                    }
                },
            )
        }
    if (showTradeHelp) {
        AlertDialog(
            onDismissRequest = { if (!busy) showTradeHelp = false },
            title = { Text("How trade works", fontWeight = FontWeight.Black) },
            text = {
                Column(
                    Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "1. LOGIN — enter your MT5 account number, password and server, then tap SIGN IN.",
                        "2. TRADE — live balance, equity, margin and open positions update from MT5 every second.",
                        "3. CLOSE — tap CLOSE on one position to send the close request to MT5.",
                        "4. NEW ORDER — choose volume, SL and TP, then BUY BY MARKET or SELL BY MARKET.",
                        "5. HISTORY — closed trades come from MT5 history. Tap a row for full details.",
                        "6. ACCOUNT — live metrics, LOGOUT and SWITCH ACCOUNT are on this tab.",
                        "Never send your password in chat or email. Login happens only inside this app."
                    ).forEach { step ->
                        Text(step, fontSize = 11.sp, color = TextPrimary, lineHeight = 16.sp)
                    }
                    HorizontalDivider(color = CardBorder)
                    Text(
                        "Connection runs automatically in the background. If it fails, check your internet and try again.",
                        fontSize = 10.sp, color = TextSecondary, lineHeight = 14.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { if (!busy) showTradeHelp = false }) { Text("CLOSE") }
            }
        )
    }
}

internal fun cleanBotCommandError(detail: String, command: String): String {
    val raw = detail.trim()
    return when {
        raw.contains("LIVE_CONFIRMATION_REQUIRED", true) ->
            "Confirm real trading for this live account first, then press START BOT again."
        raw.contains("REAUTHENTICATION_REQUIRED", true) ->
            "Sign in again to confirm this trading action."
        raw.contains("HOST_SHUTDOWN_PENDING", true) ->
            "Terminal is restarting. Wait a few seconds and press START BOT again."
        raw.contains("BROKER_NOT_PROVEN", true) ->
            "Entries are blocked until this exact account is proven connected with balance and all 17 symbols resolved. Scan-only START is allowed; no order was sent."
        raw.contains("MODE_ARMING_BLOCKED", true) || raw.contains("MODE_POLICY", true) ->
            "This account is not verified for bot trading yet. Sign in again and retry."
        raw.isBlank() -> "MT5 did not accept $command. Check the account is connected and try again."
        else -> raw.substringAfter(": ").take(200)
    }
}

/**
 * True only for a transient transport failure worth one automatic retry
 * (which resends the password): service unreachable/offline, a gateway
 * 502/503/504, or a socket timeout. Definitive answers (credentials,
 * server, platform, account state) and configuration/management errors
 * are never retried — retrying cannot fix them and only resends the
 * password. Previously any BridgeHttpException was retried and then
 * collapsed to a generic "Reconnecting…" message.
 */
internal fun mt5LoginRetryable(failure: Throwable): Boolean {
    val raw = failure.message.orEmpty()
    if (failure is MT5RemoteBridgeClient.BridgeHttpException) {
        return failure.status in setOf(502, 503, 504) &&
            listOf("BRIDGE_UNREACHABLE", "MAIN_BRIDGE_OFFLINE", "HOST_STATUS_UNAVAILABLE")
                .any { raw.contains(it, true) }
    }
    return listOf(
        "BRIDGE_UNREACHABLE", "MAIN_BRIDGE_OFFLINE", "BRIDGE_TRANSPORT_CLOSED",
        "connection closed", "connection reset", "connection aborted",
        "unexpected end of stream", "broken pipe",
    ).any { raw.contains(it, true) } ||
        failure is MT5RemoteBridgeClient.BridgeTransportException ||
        failure is java.net.SocketTimeoutException ||
        failure is java.net.UnknownHostException ||
        failure is java.net.ConnectException ||
        failure is java.net.SocketException ||
        failure is java.io.EOFException ||
        failure is javax.net.ssl.SSLException ||
        failure is java.io.InterruptedIOException
}

/**
 * True when a retryable failure may already have delivered the login
 * POST to the bridge (transport closed/reset/EOF/SSL at or after the
 * POST), so a state() job guard must pass before any re-POST.
 * Pre-password failures (DNS/unreachable at health/discovery) need no
 * guard: the password was not sent.
 */
internal fun mt5LoginRetryNeedsJobGuard(failure: Throwable): Boolean {
    if (failure is MT5RemoteBridgeClient.BridgeTransportException) return true
    val raw = failure.message.orEmpty()
    return listOf(
        "BRIDGE_TRANSPORT_CLOSED", "connection closed", "connection reset",
        "connection aborted", "unexpected end of stream", "broken pipe",
    ).any { raw.contains(it, true) } ||
        failure is java.io.EOFException ||
        failure is javax.net.ssl.SSLException ||
        failure is java.net.SocketException
}

/** Sign-in poll budget: worker auth budget is minutes, not 10 s. */
internal const val MT5_SIGN_IN_POLL_BUDGET_MS = 90_000L

/**
 * True only for a terminal sign-in verdict worth stopping the poll
 * for: a FAILED/REVOKED job, or a definitive error code once the job
 * is no longer queued/authenticating. In-progress states and
 * transient heartbeat/offline codes keep polling.
 */
internal fun mt5SignInTerminalFailure(
    workerStatus: String,
    managedState: String,
    connectionErrorCode: String,
): Boolean {
    if (workerStatus.uppercase() in setOf("FAILED", "REVOKED") ||
        managedState.uppercase() in setOf("FAILED", "REVOKED")
    ) return true
    if (MT5RemoteBridgeClient.signInInProgress(workerStatus, managedState)) return false
    return connectionErrorCode.uppercase() in setOf(
        "WRONG_CREDENTIALS", "INVALID_ACCOUNT", "INVALID_LOGIN", "AUTH_FAILED",
        "SERVER_NOT_FOUND", "ACCOUNT_DISABLED", "PLATFORM_MT4_UNSUPPORTED",
        "LOGIN_FAILED_UNCLASSIFIED", "NO_CONNECTION", "TERMINAL_AUTH_TIMEOUT",
        "ACCOUNT_OR_SERVER_MISMATCH", "MT5_ACCOUNT_PROFILE_MISMATCH",
        "TERMINAL_IDENTITY_MISMATCH", "ACCOUNT_MODE_UNVERIFIED",
        "TERMINAL_VERSION_UNSUPPORTED", "PAIRING_TERMINAL_ALREADY_ACTIVE",
    )
}

private fun mt5SignInStageLabel(workerStatus: String, managedState: String): String =
    when {
        workerStatus.uppercase() == "AUTHENTICATING" ||
            managedState.uppercase() == "AUTHENTICATING" -> "terminal authenticating"
        workerStatus.uppercase() in setOf("PROVISIONING", "LEASED") ||
            managedState.uppercase() in setOf("PROVISIONING", "LEASED") -> "terminal starting"
        workerStatus.uppercase() == "READY" || managedState.uppercase() == "READY" ->
            "verifying account"
        else -> "waiting for terminal"
    }

/** Alive stage text while sign-in polls; never a mismatch verdict. */
internal fun mt5SignInStageMessage(
    brand: String,
    mode: String,
    server: String,
    workerStatus: String,
    managedState: String,
    elapsedSeconds: Long,
): String {
    val broker = com.example.ui.bot.mt5BotBrokerName(brand.ifBlank { "MT5" })
    val modeName = if (mode.uppercase() == "LIVE") "Live" else "Demo"
    val onServer = server.trim().takeIf {
        it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
    }?.let { " $it" }.orEmpty()
    return "Signing in to $broker $modeName$onServer — " +
        "${mt5SignInStageLabel(workerStatus, managedState)}… ${elapsedSeconds}s"
}

/** Poll budget exhausted while still queued/authenticating. */
internal fun mt5SignInStageTimeoutMessage(
    brand: String,
    mode: String,
    server: String,
    workerStatus: String,
    managedState: String,
): String {
    val broker = com.example.ui.bot.mt5BotBrokerName(brand.ifBlank { "MT5" })
    val modeName = if (mode.uppercase() == "LIVE") "Live" else "Demo"
    val onServer = server.trim().takeIf {
        it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
    }?.let { " $it" }.orEmpty()
    return "Sign-in is still ${mt5SignInStageLabel(workerStatus, managedState)} " +
        "for $broker $modeName$onServer after 90s and has not completed. " +
        "Tap SIGN IN again — you are not signed in."
}

/**
 * Exact, human, masked sign-in error. Every known code keeps its exact
 * meaning and code; unknown detail is shown masked (login IDs become
 * bullets). Nothing is dressed up as a generic "Reconnecting…" — that
 * hid the true Deriv-Demo failure cause. "MT5 said" is used only for a
 * genuine terminal detail with no known code.
 */
internal fun friendlyMt5LoginError(
    failure: Throwable,
    brand: String = "",
    server: String = "",
    mode: String = "",
): String {
    val raw = failure.message.orEmpty()
    val broker = com.example.ui.bot.mt5BotBrokerName(brand.ifBlank { "MT5" })
    val modeName = if (mode.uppercase() == "LIVE") "Live" else "Demo"
    val exactServer = server.trim().takeIf {
        it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
    }
    val onServer = exactServer?.let { " $it" }.orEmpty()
    val http = (failure as? MT5RemoteBridgeClient.BridgeHttpException)?.status
    fun code(name: String) = raw.contains(name, true)
    return when {
        code("PLATFORM_MT4_UNSUPPORTED") ->
            com.example.ui.bot.mt5PlatformBlockMessage(brand, server, mode)
        code("SERVER_NOT_FOUND") || code("could not find the requested server") ->
            "Server not found:$onServer is not the exact server for this " +
                "$broker $modeName account. " +
                "Check the exact server and Demo/Live mode from your $broker " +
                "account, then tap SIGN IN again. You are not signed in."
        code("WRONG_CREDENTIALS") || code("INVALID_ACCOUNT") ||
            code("INVALID_LOGIN") || code("AUTH_FAILED") ->
            "Password not matched. Check your login ID, password and server, then try again."
        code("ACCOUNT_DISABLED") ->
            "$broker reported this account as disabled. Check the account in your $broker area, then try again."
        code("NO_CONNECTION") ->
            "Terminal could not connect to $broker$onServer. Check the exact server and mode, then tap SIGN IN again. You are not signed in."
        // Transport close (bridge never answered) is not a terminal
        // verdict: never "MT5 said: connection closed".
        code("BRIDGE_TRANSPORT_CLOSED") ||
            code("connection closed") || code("connection reset") ||
            code("connection aborted") || code("unexpected end of stream") ||
            code("broken pipe") ||
            failure is MT5RemoteBridgeClient.BridgeTransportException ||
            failure is java.io.EOFException ||
            failure is javax.net.ssl.SSLException ||
            failure is java.net.SocketException ->
            "Connection closed before sign-in completed for $broker $modeName$onServer. " +
                "Tap SIGN IN again — you are not signed in."
        code("MT5_SIGN_IN_IN_PROGRESS") ->
            "Sign-in is still in progress for $broker $modeName$onServer. " +
                "Wait for the terminal to finish, then tap SIGN IN again — you are not signed in yet."
        code("CATALOGUE_SEED") ->
            "Server list could not be prepared for $broker $modeName$onServer " +
                "(${com.example.data.trade.maskedMt5ErrorDetail(raw).take(60)}). " +
                "Tap SIGN IN again. You are not signed in."
        code("ACCOUNT_OR_SERVER_MISMATCH") || code("MT5_ACCOUNT_PROFILE_MISMATCH") ||
            code("TERMINAL_IDENTITY_MISMATCH") ->
            "Terminal account or server did not match this $broker $modeName sign-in$onServer. " +
                "Tap SIGN OUT ACTIVE ACCOUNT on this screen, then tap SIGN IN again. You are not signed in."
        code("ACCOUNT_MODE_UNVERIFIED") ->
            "Terminal could not verify whether this account is Demo or Live. Check the mode and exact server, then try again."
        code("TERMINAL_VERSION_UNSUPPORTED") ->
            "The terminal or $broker version is unsupported for this sign-in. You are not signed in."
        code("LOGIN_FAILED_UNCLASSIFIED") ->
            "$broker sign-in failed on the terminal for an unclassified reason. " +
                "Check login ID, password, mode and exact server$onServer, then try again. You are not signed in."
        code("PAIRING_TERMINAL_ALREADY_ACTIVE") || code("TERMINAL_BUSY") ->
            // Client message already names the active identity, reason and
            // the on-screen sign-out action; keep it, masked.
            com.example.data.trade.maskedMt5ErrorDetail(
                raw.substringAfter("PAIRING_TERMINAL_ALREADY_ACTIVE:").trim()
                    .ifBlank { raw }, maxLength = 420
            ).let { detail ->
                if (detail.contains("SIGN OUT ACTIVE ACCOUNT", true)) detail
                else "Another MT5 account is active, so $broker $modeName$onServer was not signed in. " +
                    "Tap SIGN OUT ACTIVE ACCOUNT on this screen, then tap SIGN IN again."
            }
        code("PAIRING_MIGRATION_PENDING") ->
            "Previous MT5 terminal is still shutting down. Wait for cleanup to finish, then tap SIGN IN again. You are not signed in."
        code("PAIRING_MIGRATION_FAILED") || code("PAIRING_MIGRATION_UNVERIFIED") ||
            code("PAIRING_MIGRATION_STATUS_UNKNOWN") ->
            "Previous MT5 terminal shutdown could not be verified, so sign-in was not sent. " +
                "Wait a minute and tap SIGN IN again. You are not signed in."
        code("MT5_TERMINAL_OFFLINE") || code("TERMINAL_OFFLINE") ->
            "MT5 terminal is offline for this $broker $modeName account (no fresh terminal heartbeat). " +
                "Wait for the terminal to recover, then tap SIGN IN again. You are not signed in."
        code("MT5_HEARTBEAT_STALE") || code("TERMINAL_HEARTBEAT_STALE") ->
            "MT5 terminal heartbeat is stale for this $broker $modeName account. " +
                "Wait a few seconds, then tap SIGN IN again. You are not signed in."
        code("MT5_TERMINAL_DISCONNECTED") ->
            "MT5 terminal reports disconnected from $broker$onServer. Check the exact server and mode, then tap SIGN IN again. You are not signed in."
        code("MT5_BROKER_IDENTITY_UNVERIFIED") ->
            "Broker company/server identity did not pass validation for $broker$onServer. " +
                "Check the exact server from your $broker account, then try again. You are not signed in."
        code("MT5_ACCOUNT_IDENTITY_UNVERIFIED") ->
            "Broker account identity is not verified for this $broker $modeName sign-in. " +
                "Check login ID, mode and exact server$onServer, then try again. You are not signed in."
        code("ACCOUNT_BALANCE_UNAVAILABLE") ->
            "Signed in to $broker$onServer, but balance/equity is missing or zero, so trading is blocked. " +
                "Check the account in your $broker area."
        code("ACCOUNT_FINANCIAL_SNAPSHOT_UNAVAILABLE") ->
            "Signed in to $broker$onServer, but balance/equity/margin data is incomplete, so trading is blocked."
        code("TERMINAL_AUTH_TIMEOUT") ->
            "Terminal did not authenticate this $broker $modeName account in time. Tap SIGN IN again. You are not signed in."
        code("TERMINAL_LAUNCH_FAILED") || code("terminal_launch_failed") ->
            "MT5 terminal failed to launch for this sign-in. Wait a minute, then tap SIGN IN again. You are not signed in."
        code("EA_OFFLINE") ->
            "MT5 terminal is up but its trading component is offline, so sign-in cannot be verified yet. " +
                "Wait a few seconds, then tap SIGN IN again. You are not signed in."
        code("ALGO_TRADING_DISABLED") ->
            "Algorithmic trading is disabled in the MT5 terminal, so the bot cannot trade this account yet."
        code("WEBREQUEST_NOT_ALLOWED") ->
            "MT5 terminal WebRequest allowlist is not configured, so sign-in cannot be verified yet. You are not signed in."
        code("HOST_SHUTDOWN_PENDING") ->
            "Terminal host is restarting. Wait a few seconds, then tap SIGN IN again. You are not signed in."
        code("BRIDGE_UNREACHABLE") || code("MAIN_BRIDGE_OFFLINE") || code("HOST_STATUS_UNAVAILABLE") ||
            failure is java.net.UnknownHostException ->
            if (code("DNS") || failure is java.net.UnknownHostException) {
                "Sign-in service address could not be resolved (DNS) for $broker $modeName$onServer " +
                    "at the health/discovery stage. Your password was not sent. " +
                    "Check your internet connection, turn off VPN/private DNS if it blocks " +
                    "the service, then tap SIGN IN again. You are not signed in."
            } else {
                "Sign-in service unreachable for $broker $modeName$onServer" +
                    (http?.let { " (HTTP $it)" }.orEmpty()) +
                    ": " + com.example.data.trade.maskedMt5ErrorDetail(raw).take(100) +
                    ". Check your internet, then tap SIGN IN again. You are not signed in."
            }
        code("SERVICE_CONFIGURATION_NOT_READY") || code("CONFIGURATION_REQUIRED") ||
            code("PER_USER_TERMINAL_ISOLATION") || code("MANAGEMENT_API_ORIGIN") ||
            code("not configured in this APK") || code("INVALID_RESPONSE") ||
            code("MANAGEMENT_SIGN_IN_REQUIRED") || code("MANAGEMENT_IDENTITY") ->
            "Sign-in service is not ready for $broker $modeName" +
                (http?.let { " (HTTP $it)" }.orEmpty()) +
                ": " + com.example.data.trade.maskedMt5ErrorDetail(raw).take(100) +
                ". Your password was not accepted; tap SIGN IN again in a minute. You are not signed in."
        code("NO_ERROR_DETAIL") ->
            "Sign-in did not complete for $broker $modeName$onServer and the terminal returned no error detail. " +
                "Tap SIGN IN again; if it repeats, tap SIGN OUT ACTIVE ACCOUNT on this screen and sign in fresh. You are not signed in."
        failure is MT5RemoteBridgeClient.BridgeHttpException ->
            "Sign-in failed for $broker $modeName$onServer (HTTP ${failure.status}): " +
                com.example.data.trade.maskedMt5ErrorDetail(raw).take(100) +
                ". You are not signed in."
        code("timeout") || code("timed out") ||
            failure is java.net.SocketTimeoutException ->
            "Terminal did not answer in time for $broker $modeName$onServer. " +
                "Tap SIGN IN again. You are not signed in."
        raw.isNotBlank() ->
            "MT5 said: " + com.example.data.trade.maskedMt5ErrorDetail(raw)
        else ->
            "Sign-in did not complete for $broker $modeName$onServer and no error detail was returned. " +
                "Tap SIGN IN again. You are not signed in."
    }
}

@Composable
private fun LoginField(label: String, value: String, onChange: (String) -> Unit, keyboardType: KeyboardType, password: Boolean = false) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = keyboardType), visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
}

private fun maskAccountId(value: String?): String {
    val normalized = value?.trim().orEmpty()
    if (normalized.isBlank()) return "unverified"
    return if (normalized.length <= 4) "••••" else "••••${normalized.takeLast(4)}"
}

private fun Boolean?.orFalse(): Boolean = this == true

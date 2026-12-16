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
import com.example.data.broker.LoginConnector
import com.example.data.broker.LoginMode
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
import com.example.ui.bot.ConnectUseCase
import com.example.ui.bot.MT5BridgeConnectBackend
import com.example.ui.bot.MetaTraderBrokerFlow
import com.example.ui.bot.ProviderConnectBackend
import com.example.ui.bot.DerivOptionsLoginVerifier
import com.example.ui.bot.CTraderLoginVerifier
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
internal fun botStartSymbols(selected: String, brokerSymbols: List<String>): JSONArray {
    val clean = selected.trim()
    val exact = brokerSymbols.firstOrNull { it.equals(clean, ignoreCase = true) }
    return JSONArray().put(exact ?: "AUTO")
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
    var mt5Mode by remember { mutableStateOf(viewModel.selectedMt5Mode.value) }
    var selectedMt5Broker by remember { mutableStateOf(viewModel.selectedMt5BrokerBrand.value) }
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
    var demoPassDigests by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingMt5DemoPassDigest by remember { mutableStateOf<String?>(null) }
    var pendingMt5DemoPassDocument by remember { mutableStateOf<String?>(null) }
    var pendingMt5DemoPassIdentity by remember { mutableStateOf<com.example.data.broker.ModeAccountIdentity?>(null) }
    val secrets = viewModel.app.secretsManager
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
    // Lightning: pair on open with no URL field and no tap. A saved Lightning
    // origin is used first; otherwise the Render discovery relay finds the host.
    // Retry quietly while a sleeping/waking studio is still coming up.
    LaunchedEffect(Unit) {
        repeat(12) { attempt ->
            val client = MT5RemoteBridgeClient(secrets, "FBS_DEMO", accountMode = "DEMO", brokerBrand = "FBS")
            val paired = runCatching { client.autoConnect() }.getOrNull()
            if (paired != null) {
                serviceUrl = paired.bridgeUrl
                message = "Connected."
                return@LaunchedEffect
            }
            if (attempt < 11) delay(5_000L)
        }
        message = "Waiting for the studio Bridge. Start the studio; this screen will pair automatically."
    }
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
                listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { brand ->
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
                        .setSmallIcon(com.example.R.drawable.ic_launcher_foreground)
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
        if (selectedMt5Broker in setOf("FBS", "EXNESS", "HFM", "DERIV")) {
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

    val liveLoginHostProfile = if (serviceReadiness?.hostProfile.equals("PERSISTENT", ignoreCase = true))
        com.example.data.broker.HostProfile.PERSISTENT else com.example.data.broker.HostProfile.EPHEMERAL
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
            broker = BrokerType.FBS; viewModel.selectBroker(BrokerType.FBS)
            message = if (mode == "LIVE") {
                "REAL MT5 selected. Log in to the REAL account, then press CONFIRM REAL TRADE."
            } else null
        }
        if (changed && broker.usesManagedMt5Terminal && previousBridge?.hasPairing() == true) {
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
        if (type != broker && broker.usesManagedMt5Terminal && previousBridge?.hasPairing() == true) {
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
        if (selectedMt5Broker in setOf("FBS", "EXNESS", "HFM", "DERIV")) {
            login = secrets.getManagedMT5AccountLogin(mt5Profile)
            server = secrets.getManagedMT5AccountServer(mt5Profile)
            accessType = "MASTER"
            savePassword = secrets.isManagedMT5AccountPasswordSaveEnabled(mt5Profile)
            password = if (savePassword) secrets.getManagedMT5AccountPassword(mt5Profile) else ""
        }
        if (broker.usesManagedMt5Terminal && bridge?.managedConfigured() == true && bridge.hasPairing()) {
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
        in setOf(BrokerType.MT5, BrokerType.FBS, BrokerType.EXNESS, BrokerType.HFM) -> mt5Snapshot?.let {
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
        BrokerType.DERIV -> derivAccountReady &&
            derivAccount?.let { it.mode.equals(derivMode, true) && it.accountType.equals(derivMode, true) &&
                (selectedDerivAccountId.isBlank() || selectedDerivAccountId == it.loginId) } == true
        else -> connectionStatus == com.example.data.broker.BrokerConnectionStatus.CONNECTED
    }
    val running = when (broker) {
        in setOf(BrokerType.MT5, BrokerType.FBS, BrokerType.EXNESS, BrokerType.HFM) -> mt5Snapshot?.state in setOf("RUNNING", "PAUSED")
        BrokerType.DERIV -> derivBotServiceState in setOf("RUNNING", "PAUSED")
        else -> botActive
    }
    val botUiState = deriveBotUiState(
        busy = busy,
        connected = connected,
        pairingRequired = broker.usesManagedMt5Terminal && !bridge?.hasPairing().orFalse(),
        terminalOnline = if (broker.usesManagedMt5Terminal) mt5Snapshot?.terminalOnline else null,
        heartbeatFresh = if (broker.usesManagedMt5Terminal) mt5Snapshot?.heartbeatFresh else null,
        terminalState = if (broker.usesManagedMt5Terminal) mt5Snapshot?.state else if (running) "RUNNING" else null,
        blocked = broker.usesManagedMt5Terminal && mt5Mode == "LIVE" && mt5Snapshot?.liveAuthorized != true,
        error = message?.contains("failed", ignoreCase = true) == true,
    )

    if (broker.usesManagedMt5Terminal && !connected) {
        Text("Disconnected", color = LossRed, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
    }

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

    if (!connected) {
        MetaTraderBrokerFlow(
            secrets = secrets,
            context = context,
            hostProfile = liveLoginHostProfile,
            initialMode = LoginMode.valueOf(mt5Mode),
            onGrantAccess = { _, form ->
                if (!secrets.isSecureStorageAvailable) {
                    "Secure storage is unavailable; cTrader authorization is blocked."
                } else {
                    val storedSecret = if (form.token.isBlank()) {
                        if (!AppSecurityGuard.authorizeSensitiveAction()) {
                            return@MetaTraderBrokerFlow "REAUTHENTICATION_REQUIRED: authenticate to use the encrypted cTrader application secret"
                        }
                        secrets.getCTraderClientSecret()
                    } else form.token
                    if (storedSecret.isBlank() || !secrets.saveCTraderApplication(form.appId, storedSecret, cTraderRedirectUri)) {
                    "cTrader application details were not saved to encrypted storage."
                    } else {
                        cTraderSpotwareApproved = true
                        try {
                            context.startActivity(Intent(
                                Intent.ACTION_VIEW,
                                viewModel.app.cTraderOAuthClient.authorizationUri(com.example.data.ctrader.CTraderOAuthClient.VIEW_SCOPE),
                            ))
                            null
                        } catch (_: Exception) {
                            "Could not open the cTrader authorization page."
                        }
                    }
                }
            },
            onSearchServers = { spec, mode, query ->
                val brand = spec.id.removeSuffix("_MT5")
                mt5Client("${brand}_${mode.name}", mode.name, brand).searchServerCatalog(mode.name, query)
            },
            onStoredServers = { spec, mode, query ->
                val brand = spec.id.removeSuffix("_MT5")
                runCatching {
                    val payload = mt5Client("${brand}_${mode.name}", mode.name, brand)
                        .servers(brand, mode.name, query)
                    val rows = payload.optJSONArray("servers") ?: org.json.JSONArray()
                    (0 until rows.length()).mapNotNull { index ->
                        rows.optJSONObject(index)?.optString("server")?.takeIf(String::isNotBlank)
                    }
                }.getOrDefault(emptyList())
            },
            onSaveServer = { spec, mode, server ->
                val brand = spec.id.removeSuffix("_MT5")
                try {
                    mt5Client("${brand}_${mode.name}", mode.name, brand)
                        .createServer(brand, server, "", mode.name)
                    null
                } catch (already: com.example.data.trade.MT5RemoteBridgeClient.BridgeHttpException) {
                    if (already.status == 409) null
                    else com.example.data.trade.MT5RemoteBridgeClient.connectionFailureMessage(already)
                } catch (failure: Exception) {
                    com.example.data.trade.MT5RemoteBridgeClient.connectionFailureMessage(failure)
                }
            },
            onConnect = { spec, form, onStage ->
                when (spec.connector) {
                    LoginConnector.DERIV_OPTIONS -> {
                        val outcome = ConnectUseCase(
                        ProviderConnectBackend(DerivOptionsLoginVerifier(secrets, viewModel.app.derivBrokerGateway))
                        ).connect(spec, form, onStage)
                        if (outcome is com.example.ui.bot.ConnectOutcome.Verified) {
                            outcome.copy(account = outcome.account?.copy(engineState = derivBotServiceState))
                        } else outcome
                    }
                    LoginConnector.CTRADER -> ConnectUseCase(
                        ProviderConnectBackend(CTraderLoginVerifier(
                            secrets, viewModel.app.cTraderOAuthClient, viewModel.app.cTraderGateway,
                        ))
                    ).connect(spec, form, onStage)
                    LoginConnector.MT5_TERMINAL -> {
                        val brand = spec.id.removeSuffix("_MT5")
                        val mode = form.mode.name
                        val client = mt5Client("${brand}_${mode}", mode, brand)
                        val outcome = ConnectUseCase(
                            MT5BridgeConnectBackend(
                                client = client,
                                managementHealthCheck = { viewModel.requireManagementApiHealth() },
                                wakeHost = { reportStage -> wakeCodespacesHostForMt5(client, reportStage) },
                            )
                        ).connect(spec, form, onStage)
                        if (outcome is ConnectOutcome.Verified &&
                            !outcome.modeMismatch && outcome.accountMode.equals(mode, ignoreCase = true)
                        ) {
                            viewModel.selectAnalyzerMt5AccountProfile(brand, mode)
                        }
                        outcome
                    }
                }
            },
            onRefreshAccount = { spec, loginForm ->
                when (spec.connector) {
                    LoginConnector.MT5_TERMINAL -> {
                        val brand = spec.id.removeSuffix("_MT5")
                        val mode = loginForm.mode.name
                        val profile = "${brand}_${mode}"
                        val client = mt5Client(profile, mode, brand)
                        val snapshot = client.state()
                        val matchedMode = snapshot.connected && snapshot.accountVerified &&
                            snapshot.brokerIdentityVerified && snapshot.heartbeatFresh &&
                            snapshot.actualLogin == loginForm.login && snapshot.actualServer == loginForm.server &&
                            snapshot.actualAccountMode == mode
                        val verifiedMismatch = com.example.ui.bot.hasVerifiedModeMismatchEvidence(
                            requestedMode = mode,
                            actualMode = snapshot.actualAccountMode,
                            requestedLogin = loginForm.login,
                            actualLogin = snapshot.actualLogin,
                            requestedServer = loginForm.server,
                            actualServer = snapshot.actualServer,
                            workerReady = snapshot.workerStatus == "READY",
                            terminalOnline = snapshot.terminalOnline,
                            terminalConnected = snapshot.terminalConnected,
                            heartbeatFresh = snapshot.heartbeatFresh,
                            brokerIdentityVerified = snapshot.brokerIdentityVerified,
                        )
                        if (!matchedMode && !verifiedMismatch) {
                            null
                        } else {
                            val heartbeatAgeMs = snapshot.raw.optLong("heartbeat_age_seconds", 0L).coerceAtLeast(0L) * 1_000L
                            com.example.ui.bot.VerifiedAccountDetails(
                                login = snapshot.actualLogin,
                                server = snapshot.actualServer,
                                mode = snapshot.actualAccountMode,
                                currency = snapshot.currency.takeIf { it.isNotBlank() },
                                balance = snapshot.balance,
                                equity = snapshot.equity,
                                freeMargin = snapshot.freeMargin,
                                marginLevel = snapshot.marginLevel,
                                leverage = snapshot.leverage,
                                retrievedAtMs = System.currentTimeMillis() - heartbeatAgeMs,
                                positions = snapshot.positions.takeIf { snapshot.snapshotsValid },
                                pendingOrders = snapshot.activeOrders.takeIf { snapshot.snapshotsValid },
                                deals = snapshot.closedDeals.takeIf { snapshot.snapshotsValid },
                                hostProfile = snapshot.hostProfile,
                                engineState = snapshot.state,
                            )
                        }
                    }
                    LoginConnector.DERIV_OPTIONS -> {
                        val gateway = viewModel.app.derivBrokerGateway
                        val account = gateway.accountInfo.value
                        val metrics = gateway.accountMetrics.value
                        val retrievedAt = gateway.accountMetricsUpdatedAtMs.value
                        val expectedMode = if (loginForm.mode == LoginMode.DEMO) "demo" else "real"
                        if (gateway.connectionState.value != com.example.data.deriv.DerivConnectionState.READY ||
                            account == null || account.mode != expectedMode || account.accountType != expectedMode ||
                            (loginForm.login.isNotBlank() && account.loginId != loginForm.login) ||
                            (loginForm.accountId != null && account.loginId != loginForm.accountId) ||
                            retrievedAt <= 0L || System.currentTimeMillis() - retrievedAt !in 0..15_000L ||
                            metrics?.balance?.isFinite() != true || metrics.balance < 0.0
                        ) {
                            null
                        } else {
                            com.example.ui.bot.VerifiedAccountDetails(
                                login = account.loginId,
                                server = "",
                                mode = if (expectedMode == "demo") "DEMO" else "LIVE",
                                currency = metrics.currency,
                                balance = metrics.balance,
                                equity = null,
                                freeMargin = null,
                                marginLevel = null,
                                leverage = null,
                                retrievedAtMs = retrievedAt,
                                engineState = derivBotServiceState,
                            )
                        }
                    }
                    LoginConnector.CTRADER -> CTraderLoginVerifier(
                        secrets, viewModel.app.cTraderOAuthClient, viewModel.app.cTraderGateway,
                    ).verify(spec, loginForm).account
                }
            },
            onAccountCommand = { spec, loginForm, action, ticket ->
                if (spec.connector == LoginConnector.MT5_TERMINAL) {
                    val brand = spec.id.removeSuffix("_MT5")
                    val mode = loginForm.mode.name
                    val profile = "${brand}_${mode}"
                    val client = mt5Client(profile, mode, brand)
                    when (action) {
                        "CHECK_MODE" -> {
                            val snapshot = client.state()
                            val path = com.example.data.broker.ModePath.valueOf("${brand}_MT5")
                            val identity = com.example.data.broker.ModeAccountIdentity(
                                path,
                                brand,
                                snapshot.actualLogin,
                                snapshot.actualServer,
                                com.example.data.broker.AccountMode.valueOf(mode),
                                secrets.getManagedMT5CredentialGeneration(profile),
                            )
                            val verification = com.example.data.broker.ModeReadOnlyVerification(
                                identity,
                                System.currentTimeMillis(),
                                authenticatedSession = snapshot.connected && snapshot.terminalConnected,
                                freshAccountData = snapshot.snapshotsValid,
                                freshQuote = false,
                                freshHeartbeat = snapshot.heartbeatFresh,
                                accountIdentityMatched = snapshot.accountVerified && snapshot.brokerIdentityVerified &&
                                    snapshot.actualLogin == loginForm.login && snapshot.actualServer == loginForm.server &&
                                    snapshot.actualAccountMode == mode,
                            )
                            val decision = if (mode == "DEMO") {
                                viewModel.app.modeArmingPolicy.demoDecision(
                                    identity,
                                    verification,
                                    secrets.getPathDemoAcceptance(identity),
                                    identity.credentialGeneration,
                                )
                            } else {
                                viewModel.app.modeArmingPolicy.liveDecision(identity, hostProfile = snapshot.hostProfile)
                            }
                            "${decision.status}: ${decision.reason}"
                        }
                        "START" -> {
                            val botConfig = viewModel.findBestBotOpportunity()
                            val brokerSymbols = mt5Snapshot?.brokerQuotes.orEmpty().map { it.symbol }
                            val symbols = botStartSymbols(botConfig.symbol, brokerSymbols)
                            val config = JSONObject()
                                .put("strategy", botConfig.strategyId)
                                .put("symbols", symbols)
                                .put("timeframes", botStartTimeframes(botConfig.timeframe))
                                .put("risk_percent", botConfig.riskPercent)
                                .put("initial_volume", botConfig.lot)
                                .put("max_volume", botConfig.lot)
                                .put("scaling_enabled", false)
                                .put("max_daily_loss_percent", 5.0)
                                .put("max_concurrent_positions", 2)
                            val result = client.command(UUID.randomUUID().toString(), "START", config)
                            if (result.queued) "Start requested for ${symbols.optString(0)} on ${botConfig.timeframe}." else "MT5 did not accept the start request."
                        }
                        "STOP" -> stopManagedMt5AndConfirm(client, "STOP") { mt5Snapshot = it }
                        "CLOSE_POSITION_SELECTED", "CANCEL_PENDING_SELECTED" -> {
                            val target = ticket?.takeIf { it.isNotBlank() }
                                ?: return@MetaTraderBrokerFlow "ACTION_BLOCKED: selected broker ticket is unavailable"
                            val config = JSONObject().put("tickets", JSONArray().put(target))
                            val result = client.command(UUID.randomUUID().toString(), action, config)
                            if (result.queued) "Sent. Waiting for MT5 confirmation." else "MT5 did not accept this action."
                        }
                        else -> {
                            val result = client.command(UUID.randomUUID().toString(), action)
                            if (result.queued) "$action sent. Waiting for MT5 confirmation." else "MT5 did not accept this action."
                        }
                    }
                } else if (spec.connector == LoginConnector.DERIV_OPTIONS) {
                    val gateway = viewModel.app.derivBrokerGateway
                    val account = gateway.accountInfo.value
                    val expectedMode = if (loginForm.mode == LoginMode.DEMO) "demo" else "real"
                    when (action) {
                        "CHECK_MODE" -> {
                            if (account == null || !account.mode.equals(expectedMode, true) ||
                                !account.accountType.equals(expectedMode, true) ||
                                (loginForm.login.isNotBlank() && account.loginId != loginForm.login) ||
                                (loginForm.accountId != null && account.loginId != loginForm.accountId)
                            ) {
                                "Account does not match the selected $expectedMode account."
                            } else {
                                val now = System.currentTimeMillis()
                                val retrievedAt = gateway.accountMetricsUpdatedAtMs.value
                                val metrics = gateway.accountMetrics.value
                                val freshAccount = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY &&
                                    retrievedAt > 0L && retrievedAt <= now && now - retrievedAt <= 15_000L &&
                                    metrics?.balance?.isFinite() == true && metrics.balance >= 0.0
                                val quote = gateway.getQuote("R_100").getOrNull()
                                val freshQuote = quote?.timestampMs?.let { it > 0L && it <= now && now - it <= 15_000L } == true
                                val identity = com.example.data.broker.ModeAccountIdentity(
                                    com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                                    com.example.data.broker.AccountMode.valueOf(loginForm.mode.name),
                                    account.credentialGeneration,
                                )
                                val verification = com.example.data.broker.ModeReadOnlyVerification(
                                    identity, now,
                                    authenticatedSession = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY,
                                    freshAccountData = freshAccount,
                                    freshQuote = freshQuote,
                                    freshHeartbeat = false,
                                    accountIdentityMatched = account.loginId == identity.accountId &&
                                        account.mode.equals(expectedMode, true) && account.accountType.equals(expectedMode, true),
                                )
                                val decision = if (loginForm.mode == LoginMode.DEMO) {
                                    viewModel.app.modeArmingPolicy.demoDecision(
                                        identity, verification, secrets.getPathDemoAcceptance(identity),
                                        identity.credentialGeneration, now,
                                    )
                                } else {
                                    viewModel.app.modeArmingPolicy.liveDecision(
                                        identity,
                                        now,
                                        mt5Snapshot?.hostProfile ?: com.example.data.broker.HostProfile.EPHEMERAL,
                                    )
                                }
                                "${decision.status}: ${decision.reason}"
                            }
                        }
                        "START" -> {
                            if (loginForm.mode != LoginMode.DEMO) {
                                "LIVE_START_BLOCKED: LIVE remains gated by ModeArmingPolicy and the existing owner execution path"
                            } else {
                                val current = requireNotNull(account) { "START_BLOCKED: Deriv account is unavailable" }
                                require(current.mode.equals("demo", true) && current.accountType.equals("demo", true) &&
                                    (loginForm.login.isBlank() || current.loginId == loginForm.login) &&
                                    (loginForm.accountId == null || current.loginId == loginForm.accountId)
                                ) { "START_BLOCKED: an exact authenticated Deriv DEMO account is required" }
                                val unresolved = viewModel.app.db.derivExecutionDao().unresolved(current.loginId, "DEMO").size
                                val ready = gateway.isAccountReadyForTrading(current, unresolved)
                                require(ready) { "START_BLOCKED: Deriv DEMO needs fresh authenticated balance, account-matched portfolio, and clear reconciliation" }
                                val now = System.currentTimeMillis()
                                val quote = gateway.getQuote("R_100").getOrNull()
                                val quoteFresh = quote?.timestampMs?.let { it > 0L && it <= now && now - it <= 15_000L } == true
                                val identity = com.example.data.broker.ModeAccountIdentity(
                                    com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", current.loginId, "",
                                    com.example.data.broker.AccountMode.DEMO, current.credentialGeneration,
                                )
                                val verification = com.example.data.broker.ModeReadOnlyVerification(
                                    identity, now,
                                    authenticatedSession = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY,
                                    freshAccountData = ready,
                                    freshQuote = quoteFresh,
                                    freshHeartbeat = false,
                                    accountIdentityMatched = current.mode.equals("demo", true) &&
                                        current.accountType.equals("demo", true) &&
                                        secrets.getDerivCredentialGeneration("demo") == current.credentialGeneration,
                                )
                                val decision = viewModel.app.modeArmingPolicy.demoDecision(
                                    identity, verification, secrets.getPathDemoAcceptance(identity),
                                    secrets.getDerivCredentialGeneration("demo"), now,
                                )
                                require(decision.allowed && secrets.hasCurrentDerivDemoAcceptance(
                                    current.loginId, current.currency, current.authenticatedSessionId, current.credentialGeneration,
                                )) { "START_BLOCKED: ${decision.reason}" }
                                if (!DerivDemoBotService.hasNotificationPermission(context)) {
                                    val reason = "START_BLOCKED: notification permission is required for the persistent DEMO service"
                                    DerivDemoBotService.recordStartBlocked(context, reason)
                                    if (android.os.Build.VERSION.SDK_INT >= 33) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    return@MetaTraderBrokerFlow reason
                                }
                                val botConfig = viewModel.findBestBotOpportunity()
                                DerivDemoBotService.start(context, botConfig.symbol, botConfig.strategyId, botConfig.timeframe, botConfig.riskPercent)
                                "DEMO start requested for ${botConfig.symbol} ${botConfig.timeframe}."
                            }
                        }
                        "PAUSE" -> {
                            DerivDemoBotService.pause(context)
                            "DEMO paused; monitoring continues and no new entries will be submitted."
                        }
                        "RESUME" -> {
                            DerivDemoBotService.resume(context)
                            "DEMO resume requested; the service will re-run its safety checks."
                        }
                        "STOP" -> {
                            DerivDemoBotService.stop(context)
                            viewModel.setBotStatus(false)
                            "Stop requested. Open trades stay open."
                        }
                        else -> "This action is not available for this account."
                    }
                } else {
                    "CTRADER_TRADING_NOT_IMPLEMENTED: cTrader account verification is read-only"
                }
            },
            onEmergencyStop = { spec, loginForm ->
                val disarmed = viewModel.app.modeArmingPolicy.emergencyStop()
                val derivResult = runCatching {
                    DerivDemoBotService.stop(context)
                    secrets.invalidateDerivRealAuthorization()
                    viewModel.setBotStatus(false)
                    "Deriv service stop requested"
                }.getOrElse { "Deriv service stop failed: verify and stop manually" }
                val mt5Result = if (spec.connector == LoginConnector.MT5_TERMINAL) {
                    runCatching {
                        val brand = spec.id.removeSuffix("_MT5")
                        val mode = loginForm.mode.name
                        val client = mt5Client("${brand}_${mode}", mode, brand)
                        stopManagedMt5AndConfirm(client, "EMERGENCY_STOP") { }
                    }.fold(
                        { it },
                        { "Stop failed. Check MT5." },
                    )
                } else "No MT5 account selected in this flow"
                "Emergency stop sent. $derivResult. $mt5Result"
            },
            onAcceptDemo = { spec, loginForm ->
                when (spec.connector) {
                    LoginConnector.MT5_TERMINAL -> {
                        val brand = spec.id.removeSuffix("_MT5")
                        val profile = "${brand}_DEMO"
                        val path = com.example.data.broker.ModePath.valueOf("${brand}_MT5")
                        val identity = com.example.data.broker.ModeAccountIdentity(
                            path, brand,
                            secrets.getManagedMT5AccountLogin(profile),
                            secrets.getManagedMT5AccountServer(profile),
                            com.example.data.broker.AccountMode.DEMO,
                            secrets.getManagedMT5CredentialGeneration(profile),
                        )
                        val digest = pendingMt5DemoPassDigest
                        require(identity.isValid() && pendingMt5DemoPassIdentity == identity && !digest.isNullOrBlank()) {
                            "DEMO_ACCEPTANCE_BLOCKED: import and validate the matching broker-specific DEMO PASS first"
                        }
                        val demoClient = mt5Client(profile, "DEMO", brand)
                        val snapshot = demoClient.state()
                        require(snapshot.managedState == "READY" && snapshot.accountVerified && snapshot.brokerIdentityVerified &&
                            snapshot.heartbeatFresh && snapshot.actualLogin == identity.accountId && snapshot.actualServer == identity.server &&
                            snapshot.actualAccountMode == "DEMO"
                        ) { "DEMO not ready. Connect the DEMO account again." }
                        val passDocument = requireNotNull(pendingMt5DemoPassDocument) {
                            "DEMO confirmation expired. Import the file again."
                        }
                        val serverAcceptance = demoClient.acceptDemo(digest, passDocument)
                        require(serverAcceptance.identity == identity &&
                            serverAcceptance.evidenceDigest.equals(digest, ignoreCase = true)) {
                            "DEMO confirmation does not match this account."
                        }
                        require(secrets.savePathDemoAcceptance(identity, digest)) {
                            "Could not save DEMO confirmation."
                        }
                        demoPassDigests = demoPassDigests + (brand to digest)
                        pendingMt5DemoPassDigest = null
                        pendingMt5DemoPassDocument = null
                        pendingMt5DemoPassIdentity = null
                        "DEMO enabled for the verified $brand account."
                    }
                    LoginConnector.DERIV_OPTIONS -> {
                        require(loginForm.mode == LoginMode.DEMO) { "Verify the Deriv DEMO account first." }
                        val gateway = viewModel.app.derivBrokerGateway
                        val account = requireNotNull(gateway.accountInfo.value) { "DEMO_ACCEPTANCE_BLOCKED: authenticated Deriv account is unavailable" }
                        val metrics = gateway.accountMetrics.value
                        val now = System.currentTimeMillis()
                        val retrievedAt = gateway.accountMetricsUpdatedAtMs.value
                        require(gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY &&
                            account.mode.equals("demo", true) && account.accountType.equals("demo", true) &&
                            (loginForm.login.isBlank() || account.loginId == loginForm.login) &&
                            (loginForm.accountId == null || account.loginId == loginForm.accountId) &&
                            retrievedAt > 0L && retrievedAt <= now && now - retrievedAt <= 15_000L &&
                            metrics?.balance?.isFinite() == true && metrics.balance >= 0.0
                        ) { "DEMO_ACCEPTANCE_BLOCKED: fresh identity-matched Deriv DEMO account data is required" }
                        val quote = gateway.getQuote("R_100").getOrElse {
                            throw IllegalStateException("DEMO_ACCEPTANCE_BLOCKED: fresh Deriv quote is unavailable")
                        }
                        require(quote.timestampMs > 0L && quote.timestampMs <= now && now - quote.timestampMs <= 15_000L) {
                            "DEMO_ACCEPTANCE_BLOCKED: fresh Deriv quote is required"
                        }
                        val identity = com.example.data.broker.ModeAccountIdentity(
                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                            com.example.data.broker.AccountMode.DEMO, account.credentialGeneration,
                        )
                        val verification = com.example.data.broker.ModeReadOnlyVerification(
                            identity, now,
                            authenticatedSession = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY,
                            freshAccountData = true,
                            freshQuote = true,
                            freshHeartbeat = false,
                            accountIdentityMatched = account.loginId == identity.accountId && account.mode.equals("demo", true),
                        )
                        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                            "${identity.fingerprint()}|$retrievedAt|${quote.timestampMs}|${metrics.balance}".toByteArray(),
                        ).joinToString("") { "%02x".format(it) }
                        val candidate = com.example.data.broker.ModeDemoAcceptance(identity, now, digest)
                        val decision = viewModel.app.modeArmingPolicy.demoDecision(identity, verification, candidate, identity.credentialGeneration, now)
                        require(decision.allowed) { "DEMO_ACCEPTANCE_BLOCKED: ${decision.reason}" }
                        require(secrets.saveDerivDemoAcceptance(
                            account.loginId, account.currency, account.authenticatedSessionId, account.credentialGeneration,
                        ) && secrets.savePathDemoAcceptance(identity, digest)) {
                            "DEMO_ACCEPTANCE_BLOCKED: encrypted Deriv acceptance could not be saved"
                        }
                        "DEMO_ENABLED: owner acceptance recorded for the verified Deriv DEMO account"
                    }
                    LoginConnector.CTRADER -> {
                        require(loginForm.mode == LoginMode.DEMO) { "DEMO_ACCEPTANCE_BLOCKED: verify the cTrader DEMO account first" }
                        val observation = CTraderLoginVerifier(
                            secrets, viewModel.app.cTraderOAuthClient, viewModel.app.cTraderGateway,
                        ).verify(spec, loginForm)
                        val account = requireNotNull(observation.account) { "DEMO_ACCEPTANCE_BLOCKED: fresh cTrader account details are unavailable" }
                        val accountId = requireNotNull(loginForm.accountId) { "DEMO_ACCEPTANCE_BLOCKED: select the exact cTrader account first" }
                        val generation = secrets.getCTraderCredentialGeneration()
                        val identity = com.example.data.broker.ModeAccountIdentity(
                            com.example.data.broker.ModePath.CTRADER_ACCOUNT, account.server, accountId, account.server,
                            com.example.data.broker.AccountMode.DEMO, generation,
                        )
                        val now = System.currentTimeMillis()
                        val verification = com.example.data.broker.ModeReadOnlyVerification(
                            identity, now,
                            authenticatedSession = viewModel.app.cTraderOAuthClient.accessTokenIsFresh(now),
                            freshAccountData = account.isFreshAt(now),
                            freshQuote = true,
                            freshHeartbeat = false,
                            accountIdentityMatched = account.mode == "DEMO" && loginForm.accountId == accountId,
                        )
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                            .digest("${identity.fingerprint()}|${account.retrievedAtMs}".toByteArray())
                            .joinToString("") { "%02x".format(it) }
                        val candidate = com.example.data.broker.ModeDemoAcceptance(identity, now, digest)
                        val decision = viewModel.app.modeArmingPolicy.demoDecision(identity, verification, candidate, generation, now)
                        require(decision.allowed) { "DEMO_ACCEPTANCE_BLOCKED: ${decision.reason}" }
                        require(secrets.savePathDemoAcceptance(identity, digest)) {
                            "DEMO_ACCEPTANCE_BLOCKED: encrypted cTrader acceptance could not be saved"
                        }
                        "DEMO_ENABLED: owner acceptance recorded for the verified cTrader DEMO account"
                    }
                }
            },
            onArmLive = { spec, loginForm, typedConfirmation, minimumLot ->
                when (spec.connector) {
                    LoginConnector.MT5_TERMINAL -> {
                        require(loginForm.mode == LoginMode.LIVE) {
                            "Select the REAL account first."
                        }
                        val brand = spec.id.removeSuffix("_MT5")
                        val profileKey = "${brand}_LIVE"
                        val expectedLogin = loginForm.login.trim()
                        val expectedServer = loginForm.server.trim()
                        require(expectedLogin.isNotBlank() && expectedServer.isNotBlank()) {
                            "REAL_MT5_LOGIN_REQUIRED: enter the exact REAL account number and broker server."
                        }
                        val liveClient = mt5Client(profileKey, "LIVE", brand)
                        val before = liveClient.state()
                        require(
                            before.actualAccountMode == "LIVE" &&
                                before.actualLogin == expectedLogin &&
                                before.actualServer == expectedServer &&
                                before.managedState == "READY" &&
                                before.workerStatus == "READY" &&
                                before.connected && before.terminalConnected &&
                                before.heartbeatFresh && before.accountVerified &&
                                before.brokerIdentityVerified && before.tradeAllowed &&
                                before.accessType == "MASTER"
                        ) {
                            "Log in to the REAL account with trading access."
                        }
                        val challenge = liveClient.liveChallenge()
                        require(
                            challenge.pairingId == before.raw.optString("pairing_id") &&
                                challenge.typedConfirmation == "CONFIRM REAL TRADE" &&
                                typedConfirmation.trim() == challenge.typedConfirmation
                        ) {
                            "REAL_TRADE_CONFIRMATION_REQUIRED: type CONFIRM REAL TRADE for the displayed REAL MT5 account."
                        }
                        var bridgeAuthorized = false
                        try {
                            liveClient.authorizeLiveSession(challenge.challengeId, typedConfirmation.trim())
                            bridgeAuthorized = true
                            val verified = liveClient.state()
                            require(
                                verified.liveAuthorized &&
                                    verified.actualAccountMode == "LIVE" &&
                                    verified.actualLogin == expectedLogin &&
                                    verified.actualServer == expectedServer &&
                                    verified.workerStatus == "READY" &&
                                    verified.connected && verified.terminalConnected &&
                                    verified.heartbeatFresh && verified.accountVerified &&
                                    verified.brokerIdentityVerified && verified.tradeAllowed &&
                                    verified.accessType == "MASTER"
                            ) {
                                "MT5 did not confirm the LIVE session."
                            }
                            selectedMt5Broker = brand
                            mt5Mode = "LIVE"
                            mt5Snapshot = verified
                            "REAL TRADE CONFIRMED for $brand $expectedLogin @ $expectedServer. No order was sent; press START when ready."
                        } catch (failure: Exception) {
                            if (bridgeAuthorized) runCatching { liveClient.clearLiveAuthorization() }
                            throw failure
                        }
                    }
                    LoginConnector.DERIV_OPTIONS -> {
                        require(loginForm.mode == LoginMode.LIVE) { "LIVE_PROFILE_REQUIRED" }
                        val gateway = viewModel.app.derivBrokerGateway
                        val account = requireNotNull(gateway.accountInfo.value) { "LIVE_ARMING_BLOCKED: authenticated Deriv account is unavailable" }
                        require(account.mode.equals("real", true) && account.accountType.equals("real", true) &&
                            (loginForm.login.isBlank() || account.loginId == loginForm.login)
                        ) { "LIVE_ARMING_BLOCKED: exact authenticated Deriv REAL account is required" }
                        val unresolved = viewModel.app.db.derivExecutionDao().unresolved(account.loginId, "REAL").size
                        val ready = gateway.isAccountReadyForTrading(account, unresolved)
                        val quote = gateway.getQuote("R_100").getOrNull()
                        val now = System.currentTimeMillis()
                        val quoteFresh = quote?.timestampMs?.let { it > 0L && it <= now && now - it <= 15_000L } == true
                        val demoGeneration = secrets.getDerivCredentialGeneration("demo")
                        val demoIdentity = com.example.data.broker.ModeAccountIdentity(
                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                            com.example.data.broker.AccountMode.DEMO, demoGeneration,
                        )
                        val liveIdentity = com.example.data.broker.ModeAccountIdentity(
                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                            com.example.data.broker.AccountMode.LIVE, account.credentialGeneration,
                        )
                        val verification = com.example.data.broker.ModeReadOnlyVerification(
                            liveIdentity, now,
                            authenticatedSession = gateway.connectionState.value == com.example.data.deriv.DerivConnectionState.READY,
                            freshAccountData = ready,
                            freshQuote = quoteFresh,
                            freshHeartbeat = false,
                            accountIdentityMatched = account.loginId.isNotBlank() &&
                                account.mode.equals("real", true) && account.accountType.equals("real", true) &&
                                secrets.getDerivCredentialGeneration("real") == account.credentialGeneration,
                        )
                        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(now))
                        val dailyBaseline = secrets.getDerivDailyRiskStartingEquity(account.loginId, "REAL", day)
                        val minimumStake = minimumLot.toDoubleOrNull()
                        val persistentHost = mt5Snapshot?.hostProfile ?: com.example.data.broker.HostProfile.EPHEMERAL
                        val lease = viewModel.app.modeArmingPolicy.armLive(com.example.data.broker.LiveArmRequest(
                            identity = liveIdentity,
                            demoAcceptance = secrets.getPathDemoAcceptance(demoIdentity),
                            currentDemoCredentialGeneration = demoGeneration,
                            liveVerification = verification,
                            typedConfirmation = typedConfirmation,
                            ownerReauthenticated = AppSecurityGuard.authorizeSensitiveAction(),
                            firstMinimumSizeVerified = minimumStake != null && minimumStake.isFinite() && minimumStake > 0.0,
                            dailyRiskClear = ready && dailyBaseline != null &&
                                !secrets.isDerivDailyRiskLocked(account.loginId, "REAL", day),
                            riskCapsClear = com.example.domain.risk.TradingSafetyLimits.MAX_TRADE_RISK_PERCENT <= 1.0 &&
                                com.example.domain.risk.TradingSafetyLimits.MIN_REWARD_TO_RISK >= 2.0,
                            hostProfile = persistentHost,
                        )).getOrElse { throw it }
                        if (!secrets.enableDerivRealExecution(
                                true, account.loginId, account.accountType, account.currency,
                                account.authenticatedSessionId, account.credentialGeneration,
                            )
                        ) {
                            viewModel.app.modeArmingPolicy.disarm(liveIdentity, "DERIV_SESSION_LEASE_FAILED")
                            throw IllegalStateException("Could not turn on REAL for Deriv.")
                        }
                        "REAL on until ${lease.expiresAtMs}. No order was sent."
                    }
                    LoginConnector.CTRADER -> "CTRADER_TRADING_NOT_IMPLEMENTED: cTrader actions are read-only"
                }
            },
            onClose = {},
        )
        return
    }

        if (connected || broker.usesManagedMt5Terminal) {
            ConnectedBotDashboard(
                viewModel = viewModel,
                broker = broker,
                mt5Snapshot = mt5Snapshot,
                derivAccount = derivAccount,
                accountMetrics = accountMetrics,
                botSymbol = botSymbol,
                botTimeframe = botTimeframe,
                botStrategyId = botStrategyId,
                botRiskPercent = botRiskPercent,
                botLot = botLot,
                running = running,
                commandPending = commandPending,
                verifyMessage = verifyMessage,
                statusMessage = message,
                onStart = {
                    scope.launch {
                        busy = true; commandPending = true; message = "Starting Auto Trade..."
                        try {
                            if (broker.usesManagedMt5Terminal) {
                                val client = requireNotNull(bridge)
                                require(mt5Mode != "LIVE" || mt5Snapshot?.liveAuthorized == true) {
                                    "Turn on LIVE for this account first."
                                }
                                // Step 2-4 of Start: a fresh login and real balance data
                                // must pass before one byte is sent to the EA.
                                val preflight = mt5Snapshot
                                require(
                                    preflight != null && preflight.connected && preflight.terminalConnected &&
                                        preflight.snapshotsValid
                                ) { "Cannot start: MT5 is not connected. Login first." }
                                val balanceNow = preflight.balance ?: 0.0
                                val freeMarginNow = preflight.freeMargin ?: 0.0
                                val riskPercentNow = viewModel.botRiskPercent.value
                                val riskAmountNow = balanceNow * riskPercentNow / 100.0
                                require(balanceNow > 0.0) {
                                    "Cannot start: Balance $balanceNow ${preflight.currency}. A positive balance is required."
                                }
                                require(freeMarginNow > 0.0 && riskAmountNow <= freeMarginNow) {
                                    "Cannot start: Balance $balanceNow ${preflight.currency}, Free Margin $freeMarginNow ${preflight.currency}, Risk $riskAmountNow ${preflight.currency} - not enough free margin."
                                }
                                require(viewModel.botLot.value > 0.0) {
                                    "Cannot start: lot size must be greater than 0."
                                }
                                message = "Balance $balanceNow ${preflight.currency} · Free Margin $freeMarginNow ${preflight.currency} · connecting to MT5 and starting Auto Trade..."
                                val symbols = botStartSymbols(
                                    viewModel.botSelectedTicker.value,
                                    mt5Snapshot?.brokerQuotes.orEmpty().map { it.symbol },
                                )
                                val config = JSONObject()
                                    .put("strategy", viewModel.botSelectedStrategyId.value)
                                    .put("symbols", symbols)
                                    .put("timeframes", botStartTimeframes(viewModel.botSelectedTimeframe.value))
                                    .put("risk_percent", viewModel.botRiskPercent.value)
                                    .put("initial_volume", viewModel.botLot.value)
                                    .put("max_volume", viewModel.botLot.value)
                                    .put("scaling_enabled", false)
                                    .put("max_daily_loss_percent", 5.0)
                                    .put("max_concurrent_positions", 2)
                                val result = client.command(UUID.randomUUID().toString(), "START", config)
                                if (!result.queued) {
                                    message = UiErrorMessages.safeDetail(
                                        result.detail,
                                        "Auto Trade start was not accepted by MT5."
                                    )
                                } else {
                                    var confirmed = false
                                    var latest: MT5RemoteBridgeClient.Snapshot? = null
                                    for (attempt in 0 until 12) {
                                        delay(1_000L)
                                        val fresh = client.state()
                                        latest = fresh
                                        mt5Snapshot = fresh
                                        if (fresh.connected && fresh.workerStatus == "READY" &&
                                            fresh.terminalOnline && fresh.terminalConnected &&
                                            fresh.heartbeatFresh && fresh.state == "RUNNING") {
                                            confirmed = true
                                            break
                                        }
                                    }
                                    message = if (confirmed) {
                                        if (symbols.optString(0) == "AUTO") {
                                            "Auto Trade is running · scanning up to 32 symbols in Market Watch."
                                        } else {
                                            "Auto Trade is running · ${symbols.optString(0)} on ${viewModel.botSelectedTimeframe.value}."
                                        }
                                    } else {
                                        "Start sent. Waiting for MT5 to confirm."
                                    }
                                }
                            } else {
                                val botConfig = viewModel.findBestBotOpportunity()
                                val account = requireNotNull(derivAccount) { "Deriv account is not authenticated." }
                                require(derivMode.equals("demo", true) && account.mode.equals("demo", true) && account.accountType.equals("demo", true)) {
                                    "NOT RUNNING — this service accepts DEMO accounts only. REAL is blocked here."
                                }
                                require(derivDemoAccepted) { "NOT RUNNING — verify the DEMO account and accept it before START." }
                                val unresolved = viewModel.app.db.derivExecutionDao().unresolved(account.loginId, "DEMO").size
                                require(viewModel.app.derivBrokerGateway.isAccountReadyForTrading(account, unresolved)) { "NOT RUNNING — Deriv DEMO needs a fresh balance and account match." }
                                if (!DerivDemoBotService.hasNotificationPermission(context)) {
                                    val reason = "NOT RUNNING — allow notifications for the status service."
                                    DerivDemoBotService.recordStartBlocked(context, reason)
                                    message = reason
                                    if (android.os.Build.VERSION.SDK_INT >= 33) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    return@launch
                                }
                                DerivDemoBotService.start(context, botConfig.symbol, botConfig.strategyId, botConfig.timeframe, botConfig.riskPercent)
                                message = "DEMO start requested for " + botConfig.symbol + " " + botConfig.timeframe + "."
                            }
                        } catch (e: Exception) {
                            val detail = listOf(derivToken, cTraderClientSecret).filter { it.isNotBlank() }
                                .fold("Start is blocked until account, connection and safety checks pass.") { safe, secret -> safe.replace(secret, "[redacted]") }
                                .take(240)
                            if (broker == BrokerType.DERIV) DerivDemoBotService.recordStartBlocked(context, detail)
                            message = detail
                        } finally { busy = false; commandPending = false }
                    }
                },
                onStop = {
                    scope.launch {
                        busy = true; commandPending = true
                        try {
                            if (broker.usesManagedMt5Terminal) {
                                val client = requireNotNull(bridge)
                                message = stopManagedMt5AndConfirm(client, "STOP") { mt5Snapshot = it }
                                if (message == "STOPPED - All trades closed") {
                                    val finalState = mt5Snapshot
                                    verifyMessage = "Verified MT5 balance: ${finalState?.balance} ${finalState?.currency}; open trades: 0."
                                }
                            } else {
                                DerivDemoBotService.stop(context)
                                viewModel.setBotStatus(false)
                                message = "STOP REQUESTED — Deriv is stopping new entries and closing trades. Waiting for broker confirmation."
                            }
                        } catch (e: Exception) {
                            message = "STOP not confirmed. Keep MT5 connected and check open trades."
                        } finally { busy = false; commandPending = false }
                    }
                },
                onVerify = {
                    scope.launch {
                        commandPending = true
                        try {
                            if (broker.usesManagedMt5Terminal) {
                                val fresh = requireNotNull(bridge).state()
                                mt5Snapshot = fresh
                                val botPositions = fresh.positions.orEmpty().filter { it.optBoolean("managed_by_ea", false) }
                                val lastClosed = fresh.closedDeals.orEmpty().firstOrNull()
                                val lastOpen = botPositions.firstOrNull()
                                val lastTicket = lastOpen?.optString("ticket")?.takeIf { it.isNotBlank() }
                                    ?: lastClosed?.optString("ticket")?.takeIf { it.isNotBlank() } ?: "—"
                                val lastProfit = lastOpen?.optDouble("floating_profit", Double.NaN)
                                    ?.takeIf { it.isFinite() } ?: lastClosed?.optDouble("profit", Double.NaN)
                                    ?.takeIf { it.isFinite() }
                                verifyMessage = if (fresh.connected && fresh.snapshotsValid && fresh.balance != null) {
                                    "MT5 VERIFIED · Balance ${fresh.balance} ${fresh.currency} · Open trades ${botPositions.size} · Last ticket $lastTicket · Last trade profit ${lastProfit?.toString() ?: "—"}"
                                } else {
                                    "Disconnected. Waiting for MT5."
                                }
                            } else {
                                verifyMessage = "Verify is available for the selected MT5 terminal account."
                            }
                        } catch (e: Exception) {
                            verifyMessage = "Disconnected. DestinedFX will retry."
                        } finally { commandPending = false }
                    }
                }
            )
        }
        // REAL MT5 authorization is handled only by the Bot START -> CONFIRM REAL TRADE flow.
        message?.let { Text(it, color = if (it.contains("failed", true) || it.contains("blocked", true)) LossRed else WarningAmber, fontSize = 11.sp, lineHeight = 16.sp) }
        OutlinedButton(
            onClick = { showTradeHelp = true },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).height(34.dp)
                .testTag("trade_help_button"),
            border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.7f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ElectricCyan),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text("HELP · HOW TO TRADE + RECONNECT", fontSize = 9.sp, fontWeight = FontWeight.Black)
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
                        "1. LOGIN — type your MT5 account number, MT5 trading (master) password and the exact server name in the boxes below. Tap Login. Your password never leaves this phone except to your broker terminal.",
                        "2. CONNECT — the app wakes MT5 for you. If it asks for GitHub sign-in, tap AUTHORIZE GITHUB.",
                        "3. CHOOSE SYMBOL + LOT — pick the pair, lot size and risk on the account page. Balance, Equity and Margin appear only after the broker verifies the account.",
                        "4. BUY or SELL — open Charts, run ANALYZE, then tap BUY or SELL to open the order ticket. The ticket sends one market order for the chosen lot.",
                        "5. TP / SL — the ticket starts with the Analyzer levels; edit them before you send.",
                        "6. CLOSE — tap the position's close button. The app checks the broker reply and shows the result.",
                        "Never send your password in chat or email. Login happens only inside this app."
                    ).forEach { step ->
                        Text(step, fontSize = 11.sp, color = TextPrimary, lineHeight = 16.sp)
                    }
                    HorizontalDivider(color = CardBorder)
                    val hostClient = bridge
                    if (hostClient != null) {
                        Button(
                            onClick = {
                                scope.launch {
                                    busy = true
                                    message = "Connecting to MT5. This can take up to 3 minutes."
                                    try {
                                        wakeCodespacesHostForMt5(hostClient) { }
                                        message = "Connected. Now tap Login with your MT5 login, master password and server."
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        message = "NOT CONNECTED · " + (failure.message ?: "unknown error")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().testTag("reconnect_bridge_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground)
                        ) { Text("RECONNECT", fontWeight = FontWeight.Black) }
                        Text(
                            "If GitHub sign-in expired, tap AUTHORIZE GITHUB below.",
                            fontSize = 10.sp, color = TextSecondary
                        )
                        com.example.ui.workstations.CodespacesHostControls(
                            secrets = secrets,
                            bridgeClient = hostClient
                        )
                    } else {
                        Text(
                            "MT5 is not configured for this broker. Pick FBS, Exness, HFM or Deriv MT5, then reopen this help.",
                            fontSize = 10.sp, color = WarningAmber
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { if (!busy) showTradeHelp = false }) { Text("CLOSE") }
            }
        )
    }
}

@Composable
private fun LoginField(label: String, value: String, onChange: (String) -> Unit, keyboardType: KeyboardType, password: Boolean = false) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = keyboardType), visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
}

@Composable
private fun ConnectedBotDashboard(
    viewModel: DestinedFXViewModel,
    broker: BrokerType,
    mt5Snapshot: MT5RemoteBridgeClient.Snapshot?,
    derivAccount: com.example.data.deriv.DerivAccountInfo?,
    accountMetrics: com.example.domain.repository.AccountMetrics?,
    botSymbol: String,
    botTimeframe: String,
    botStrategyId: String,
    botRiskPercent: Double,
    botLot: Double,
    running: Boolean,
    commandPending: Boolean,
    verifyMessage: String,
    statusMessage: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onVerify: () -> Unit
) {
    val mt5Ready = broker.usesManagedMt5Terminal && mt5Snapshot?.let {
        it.connected && it.terminalConnected && it.heartbeatFresh && it.snapshotsValid &&
            it.actualLogin.isNotBlank() && it.actualServer.isNotBlank() &&
            it.balance != null && it.equity != null && it.margin != null && it.freeMargin != null
    } == true
    val displayPositions = if (mt5Ready) mt5Snapshot?.positions.orEmpty() else emptyList()
    val botPositions = displayPositions.filter { it.optBoolean("managed_by_ea", false) }
    val botOrders = if (mt5Ready) mt5Snapshot?.activeOrders.orEmpty().filter { it.optBoolean("managed_by_ea", false) } else emptyList()
    val closedDeals = if (mt5Ready) mt5Snapshot?.closedDeals.orEmpty().take(10) else emptyList()
    val accountType = if (broker.usesManagedMt5Terminal) {
        mt5Snapshot?.actualAccountMode?.takeIf { mt5Ready } ?: "Disconnected"
    } else derivAccount?.mode?.uppercase() ?: "NOT CONNECTED"
    val displayBalance = if (broker.usesManagedMt5Terminal) {
        if (mt5Ready) "${mt5Snapshot?.balance} ${mt5Snapshot?.currency}" else "—"
    } else derivAccount?.balance?.toString() ?: "—"
    val displayEquity = if (broker.usesManagedMt5Terminal) {
        if (mt5Ready) "${mt5Snapshot?.equity} ${mt5Snapshot?.currency}" else "—"
    } else accountMetrics?.equity?.toString() ?: "—"
    val displayProfit = if (broker.usesManagedMt5Terminal && mt5Ready) {
        mt5Snapshot?.profitToday?.let { "$it ${mt5Snapshot?.currency.orEmpty()}" } ?: "—"
    } else "—"
    val canStart = if (broker.usesManagedMt5Terminal) mt5Ready else derivAccount != null
    val scope = rememberCoroutineScope()
    var closingTicket by remember { mutableStateOf<String?>(null) }
    var closeMessage by remember { mutableStateOf<String?>(null) }
    val strategyName = com.destinedfx.core.strategy.StrategyRegistry.allStrategies
        .firstOrNull { it.id == botStrategyId }?.name ?: botStrategyId
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ACCOUNT · $accountType", color = if (accountType == "Disconnected") LossRed else ElectricCyan,
                    fontSize = 12.sp, fontWeight = FontWeight.Black)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("BALANCE", color = TextSecondary, fontSize = 9.sp)
                        Text(displayBalance, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("EQUITY", color = TextSecondary, fontSize = 9.sp)
                        Text(displayEquity, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("MARGIN", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (broker.usesManagedMt5Terminal) {
                                if (mt5Ready) "${mt5Snapshot?.margin} ${mt5Snapshot?.currency}" else "—"
                            } else "—",
                            color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text("FREE MARGIN", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (mt5Ready) "${mt5Snapshot?.freeMargin} ${mt5Snapshot?.currency}" else "—",
                            color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("MARGIN LEVEL", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (mt5Ready) mt5Snapshot?.marginLevel?.let { String.format(Locale.US, "%.2f%%", it) } ?: "—" else "—",
                            color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text("LEVERAGE", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (mt5Ready) mt5Snapshot?.leverage?.let { "1:$it" } ?: "—" else "—",
                            color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text("OPEN TRADES", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (mt5Ready) displayPositions.size.toString() else "—",
                            color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                            modifier = Modifier.testTag("bot_open_trades")
                        )
                    }
                }
                if (broker.usesManagedMt5Terminal) {
                    if (mt5Ready) {
                        Text("Account: ${mt5Snapshot?.actualLogin} · Server: ${mt5Snapshot?.actualServer} · Currency: ${mt5Snapshot?.currency}",
                            color = TextSecondary, fontSize = 10.sp)
                        Text("Margin: ${mt5Snapshot?.margin} · Free margin: ${mt5Snapshot?.freeMargin}",
                            color = TextSecondary, fontSize = 10.sp)
                    } else {
                        Text("Disconnected", color = LossRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                } else {
                    Text("Account: ${derivAccount?.loginId ?: "—"} · Currency: ${derivAccount?.currency ?: "—"}",
                        color = TextSecondary, fontSize = 10.sp)
                }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("AUTO TRADE", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
                Text("Symbol: $botSymbol · $botTimeframe", color = TextPrimary, fontSize = 13.sp)
                Text("Strategy: $strategyName", color = TextPrimary, fontSize = 12.sp)
                Text(if (broker.usesManagedMt5Terminal) "Lot: ${botLot} · Risk: ${botRiskPercent}%" else "Deriv cash stake · Risk: ${botRiskPercent}%", color = TextPrimary, fontSize = 12.sp)
                val statusText = if (broker.usesManagedMt5Terminal && !mt5Ready) "Disconnected" else if (running) "Running" else "Stopped"
                Text("● $statusText", color = when (statusText) { "Running" -> ProfitGreen; "Disconnected" -> LossRed; else -> TextSecondary },
                    fontSize = 15.sp, fontWeight = FontWeight.Black)
                Text(displayProfit.let { "Profit today: " + it }, color = TextSecondary, fontSize = 11.sp)
            }
        }
        if (broker.usesManagedMt5Terminal) {
            val brokerSymbols = mt5Snapshot?.brokerQuotes.orEmpty().map { it.symbol }.distinct().sorted()
            val effectiveSymbol = brokerSymbols.firstOrNull { it.equals(botSymbol, true) } ?: "AUTO"
            val lastSignal = mt5Snapshot?.lastSignal
            val lastSl = lastSignal?.optDouble("stop_loss", 0.0)?.takeIf { it.isFinite() && it > 0.0 }
            val lastTp = lastSignal?.optDouble("take_profit", 0.0)?.takeIf { it.isFinite() && it > 0.0 }
            Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TRADE SETUP", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
                    Text("SYMBOL", color = TextSecondary, fontSize = 9.sp)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        (listOf("AUTO") + brokerSymbols).distinct().forEach { symbol ->
                            FilterChip(
                                selected = effectiveSymbol.equals(symbol, true),
                                onClick = { viewModel.selectBotTicker(symbol) },
                                label = { Text(symbol, fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace) },
                                modifier = Modifier.testTag("bot_pair_$symbol"),
                            )
                        }
                    }
                    if (brokerSymbols.isEmpty()) {
                        Text("No live quotes yet. START scans Market Watch.",
                            color = WarningAmber, fontSize = 9.sp, lineHeight = 13.sp)
                    } else if (effectiveSymbol == "AUTO") {
                        Text("Symbol not in Market Watch. START scans all symbols.",
                            color = WarningAmber, fontSize = 9.sp, lineHeight = 13.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("LOT", color = TextSecondary, fontSize = 9.sp, modifier = Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { viewModel.setBotLot((botLot - 0.01).coerceAtLeast(0.01)) },
                            enabled = !commandPending,
                            modifier = Modifier.testTag("bot_lot_minus"),
                        ) { Text("−", fontSize = 16.sp) }
                        Text(
                            String.format(Locale.US, "%.2f", botLot),
                            color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("bot_lot_value")
                        )
                        OutlinedButton(
                            onClick = { viewModel.setBotLot((botLot + 0.01).coerceAtMost(100.0)) },
                            enabled = !commandPending,
                            modifier = Modifier.testTag("bot_lot_plus"),
                        ) { Text("+", fontSize = 16.sp) }
                    }
                    Text("TIMEFRAME", color = TextSecondary, fontSize = 9.sp)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("M1", "M5", "M15", "M30", "H1", "H4", "D1").forEach { tf ->
                            FilterChip(
                                selected = botTimeframe.equals(tf, true),
                                onClick = { viewModel.selectBotTimeframe(tf) },
                                label = { Text(tf, fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace) },
                                modifier = Modifier.testTag("bot_tf_$tf"),
                            )
                        }
                    }
                    Text("STRATEGY", color = TextSecondary, fontSize = 9.sp)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        com.destinedfx.core.strategy.StrategyRegistry.allStrategies
                            .filter { it.botExecutionEligible }
                            .forEach { strategy ->
                                FilterChip(
                                    selected = strategy.id == botStrategyId,
                                    onClick = { viewModel.selectBotStrategy(strategy.id) },
                                    label = { Text(strategy.name, fontSize = 9.sp, fontWeight = FontWeight.Bold) },
                                    modifier = Modifier.testTag("bot_strategy_${strategy.id}"),
                                )
                            }
                    }
                    Text(
                        "SL " + (lastSl?.let { String.format(Locale.US, "%.5f", it) } ?: "auto") +
                            " · TP " + (lastTp?.let { String.format(Locale.US, "%.5f", it) } ?: "auto"),
                        color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.testTag("bot_sl_tp")
                    )
                    Text("SL/TP are set automatically for each trade.",
                        color = TextMuted, fontSize = 8.5.sp, lineHeight = 12.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (running) {
                Button(onClick = onStop, enabled = !commandPending,
                    modifier = Modifier.weight(2.4f).height(60.dp).testTag("auto_bot_stop_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White)) {
                    Icon(Icons.Default.Stop, contentDescription = null)
                    Text("STOP", fontWeight = FontWeight.Black)
                }
            } else {
                Button(onClick = onStart, enabled = canStart && !commandPending,
                    modifier = Modifier.weight(2.4f).height(60.dp).testTag("auto_bot_start_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Text("START", fontWeight = FontWeight.Black)
                }
            }
            OutlinedButton(onClick = onVerify, enabled = !commandPending,
                modifier = Modifier.weight(1f).height(54.dp).testTag("bot_refresh_button")) {
                Text("REFRESH", fontWeight = FontWeight.Black, fontSize = 11.sp)
            }
        }
        statusMessage?.takeIf { it.isNotBlank() }?.let { Text(it, color = if (it.contains("NOT CONNECTED") || it.contains("not confirmed")) LossRed else TextSecondary, fontSize = 11.sp, lineHeight = 15.sp) }
        Text(verifyMessage, color = if (verifyMessage.contains("NOT CONNECTED")) LossRed else TextSecondary,
            fontSize = 10.sp, lineHeight = 14.sp)
        Text("OPEN TRADES (${displayPositions.size})", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp)
        if (displayPositions.isEmpty()) {
            Text("No open trades.", color = TextSecondary, fontSize = 11.sp)
        } else {
            displayPositions.forEach { position ->
                val ticket = position.optString("ticket")
                val managed = position.optBoolean("managed_by_ea", false)
                val openPrice = position.optDouble("open_price", 0.0)
                val currentPrice = position.optDouble("current_price", position.optDouble("price", 0.0))
                val sl = position.optDouble("stop_loss", 0.0)
                val tp = position.optDouble("take_profit", 0.0)
                val swap = position.optDouble("swap", 0.0)
                Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${position.optString("symbol")} · ${position.optString("direction")} · ${if (managed) "BOT" else "MANUAL"}",
                            color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = {
                                if (ticket.isBlank() || closingTicket != null) return@OutlinedButton
                                scope.launch {
                                    closingTicket = ticket
                                    closeMessage = runCatching { viewModel.closeAnalyzerPosition(ticket) }
                                        .getOrElse { "Close failed: ${it.message ?: "unknown error"}" }
                                    closingTicket = null
                                }
                            },
                            enabled = closingTicket == null && ticket.isNotBlank(),
                            modifier = Modifier.testTag("bot_close_$ticket")
                        ) {
                            Text(if (closingTicket == ticket) "CLOSING" else "CLOSE", fontSize = 10.sp, fontWeight = FontWeight.Black)
                        }
                    }
                    Text(
                        "Lot ${position.optDouble("volume", 0.0)} · Open ${if (openPrice > 0.0) String.format(Locale.US, "%.5f", openPrice) else "—"} · " +
                            "Now ${if (currentPrice > 0.0) String.format(Locale.US, "%.5f", currentPrice) else "—"} · " +
                            "SL ${if (sl > 0.0) String.format(Locale.US, "%.5f", sl) else "—"} · " +
                            "TP ${if (tp > 0.0) String.format(Locale.US, "%.5f", tp) else "—"} · " +
                            "Swap ${String.format(Locale.US, "%.2f", swap)} · " +
                            "P/L ${String.format(Locale.US, "%.2f", position.optDouble("floating_profit", 0.0))}",
                        color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
        closeMessage?.let {
            Text(it, color = if (it.startsWith("Close failed")) LossRed else ProfitGreen, fontSize = 11.sp)
        }
        Text("CLOSED TRADES", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp)
        if (closedDeals.isEmpty()) {
            Text("No closed trades.", color = TextSecondary, fontSize = 11.sp)
        } else {
            closedDeals.forEach { deal ->
                Text(
                    "${deal.optString("symbol")} · ${deal.optString("direction")} · Profit ${deal.optDouble("profit", 0.0)} · Ticket ${deal.optString("ticket")}",
                    color = TextPrimary, fontSize = 11.sp
                )
            }
        }
    }
}

private fun maskAccountId(value: String?): String {
    val normalized = value?.trim().orEmpty()
    if (normalized.isBlank()) return "unverified"
    return if (normalized.length <= 4) "••••" else "••••${normalized.takeLast(4)}"
}

private fun Boolean?.orFalse(): Boolean = this == true

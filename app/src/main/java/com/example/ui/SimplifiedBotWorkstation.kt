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
    data object NOT_CONFIGURED : BotUiState { override val label = "NOT CONFIGURED" }
    data object CONNECTING : BotUiState { override val label = "CONNECTING" }
    data object PAIRING_REQUIRED : BotUiState { override val label = "PAIRING REQUIRED" }
    data object CONNECTED : BotUiState { override val label = "CONNECTED" }
    data object TERMINAL_OFFLINE : BotUiState { override val label = "TERMINAL OFFLINE" }
    data object EA_OFFLINE : BotUiState { override val label = "EA OFFLINE" }
    data object READY : BotUiState { override val label = "READY" }
    data object RUNNING : BotUiState { override val label = "RUNNING" }
    data object PAUSED : BotUiState { override val label = "PAUSED" }
    data object STOPPED : BotUiState { override val label = "STOPPED" }
    data object ERROR : BotUiState { override val label = "NEEDS ATTENTION" }
    data object BLOCKED : BotUiState { override val label = "BLOCKED" }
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
    "LIVE ARMED · SERVER LEASE ACTIVE"
} else {
    "LIVE NOT ARMED · SERVER LEASE INACTIVE"
}

private suspend fun stopManagedMt5AndConfirm(
    client: MT5RemoteBridgeClient,
    action: String,
    onSnapshot: (MT5RemoteBridgeClient.Snapshot) -> Unit
): String {
    val submitted = client.command(UUID.randomUUID().toString(), action)
    if (!submitted.queued) return submitted.detail.ifBlank { "BOT STOPPED - MT5 close-out was not confirmed." }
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
            return "BOT STOPPED - All Bot trades closed"
        }
    }
    val finalState = lastSnapshot
        ?: return "BOT STOPPED - close-out not confirmed; no fresh MT5 snapshot was received."
    val remainingPositions = finalState.positions.orEmpty().count { it.optBoolean("managed_by_ea", false) }
    val remainingOrders = finalState.activeOrders.orEmpty().count { it.optBoolean("managed_by_ea", false) }
    return "BOT STOPPED - close-out not confirmed; $remainingPositions Bot position(s) and $remainingOrders Bot pending order(s) remain. Keep MT5 connected; do not assume closure."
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
        "Account switch requires a verified DEMO or LIVE profile."
    }
    // A prior attempt may have stopped the Bot and queued terminal teardown before
    // the app was closed. Resume that exact worker hand-off instead of issuing a
    // command to the already-revoked terminal.
    if (!revocationPending()) {
        if (accountMode == "LIVE") clearLiveAuthorization()
        val stopResult = stopAndConfirm()
        check(stopResult == "BOT STOPPED - All Bot trades closed") {
            "Account switch blocked because the previous MT5 account did not confirm Bot close-out: $stopResult"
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
    var showDerivRealArmDialog by remember { mutableStateOf(false) }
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
    var showModernBrokerFlow by remember { mutableStateOf(true) }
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
    var showPairingRevokeDialog by remember(mt5Profile) { mutableStateOf(false) }
    var derivLiveTypedConfirmation by remember { mutableStateOf("") }
    var derivMinimumStake by remember { mutableStateOf("") }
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
    // Lightning: on open, connect and pair with no tap when a URL is already saved.
    LaunchedEffect(Unit) {
        val saved = secrets.getManagedMT5ServiceUrl()
        if (!MT5RemoteBridgeClient.isLightningBridgeOrigin(saved)) return@LaunchedEffect
        runCatching {
            val client = MT5RemoteBridgeClient(secrets, "FBS_DEMO", accountMode = "DEMO", brokerBrand = "FBS")
            val paired = client.autoConnect()
            serviceUrl = paired.bridgeUrl
            message = "READY · Lightning Bridge connected and paired."
        }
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
                channelId, "LIVE lease renewal reminders", android.app.NotificationManager.IMPORTANCE_HIGH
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
                        .setContentTitle("DestinedFX · LIVE lease renewal required")
                        .setContentText("${lease.identity.broker}: $minutes min remain. Reverify and renew; no silent extension.")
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
    var githubHostMessage by remember { mutableStateOf("Connect the GitHub App to manage this Codespace.") }
    var hostLifecycleBusy by remember { mutableStateOf(false) }
    var showHostStopConfirmation by remember { mutableStateOf(false) }
    var hostApiStatus by remember { mutableStateOf<JSONObject?>(null) }
    var githubHostOperationState by remember { mutableStateOf("UNKNOWN") }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val reason = if (granted) "BOT NOT RUNNING — notifications are enabled. Tap Start again to begin the foreground service."
        else "BOT NOT RUNNING — notification permission was denied. Allow DestinedFX notifications in Android Settings, then tap Start again."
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
                val fresh = mt5Snapshot ?: throw IllegalStateException("A current MT5 account snapshot is required before DEMO acceptance.")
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
                ) && fresh.snapshotsValid) { "Fresh terminal identity, heartbeat or account snapshots do not match the selected DEMO account." }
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
                message = "MT5 profile could not be saved securely."
                return@selection
            }
            selectedMt5Broker = brand; mt5Mode = mode
            broker = BrokerType.FBS; viewModel.selectBroker(BrokerType.FBS)
            message = if (mode == "LIVE") {
                "REAL MT5 selected. Log in to the exact REAL broker account, then press CONFIRM REAL TRADE in Bot controls."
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
        Text("MT5 NOT CONNECTED", color = LossRed, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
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
            "HOST NOT READY: Bridge, durable storage, Management API, or isolated MT5 host verification failed. Broker credentials were not submitted."
        }
        serviceUrl = secrets.getManagedMT5ServiceUrl()
        serviceReadiness = readiness
        githubHostOperationState = "ACTIVE"
        githubHostMessage =
            "Host ready · shared background wake reused. A fresh broker login and MT5 heartbeat are still required."
    }

    if (showModernBrokerFlow && !connected) {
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
                            if (result.queued) "Bot start requested for ${symbols.optString(0)} on ${botConfig.timeframe}." else "The MT5 Bridge did not accept the start request. No execution is confirmed."
                        }
                        "STOP" -> stopManagedMt5AndConfirm(client, "STOP") { mt5Snapshot = it }
                        "CLOSE_POSITION_SELECTED", "CANCEL_PENDING_SELECTED" -> {
                            val target = ticket?.takeIf { it.isNotBlank() }
                                ?: return@MetaTraderBrokerFlow "ACTION_BLOCKED: selected broker ticket is unavailable"
                            val config = JSONObject().put("tickets", JSONArray().put(target))
                            val result = client.command(UUID.randomUUID().toString(), action, config)
                            if (result.queued) "Action queued for broker confirmation." else "The MT5 Bridge did not accept this action. No broker change is confirmed."
                        }
                        else -> {
                            val result = client.command(UUID.randomUUID().toString(), action)
                            if (result.queued) "$action requested; waiting for fresh broker acknowledgement." else "The MT5 Bridge did not accept this action. No broker change is confirmed."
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
                                "BLOCKED: account identity does not match the selected Deriv $expectedMode profile"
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
                                "DEMO Bot start requested for ${botConfig.symbol} ${botConfig.timeframe}; the foreground service will re-verify session, risk data and reconciliation."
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
                            "DEMO stop requested. Existing positions remain broker-tracked."
                        }
                        else -> "READ_ONLY_PROVIDER: the selected Deriv action is not available in this account flow"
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
                        client.command(UUID.randomUUID().toString(), "EMERGENCY_STOP")
                    }.fold(
                        { if (it.queued) "Selected MT5 bridge stop acknowledged" else "Selected MT5 bridge stop not acknowledged: ${it.detail.take(120)}" },
                        { "Selected MT5 bridge stop failed; verify at the owner host" },
                    )
                } else "No MT5 account selected in this flow"
                "Emergency stop requested; $disarmed LIVE lease(s) disarmed. $derivResult. $mt5Result. Existing positions were not liquidated."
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
                        ) { "DEMO_ACCEPTANCE_BLOCKED: fresh identity-matched DEMO heartbeat is required" }
                        val passDocument = requireNotNull(pendingMt5DemoPassDocument) {
                            "DEMO_ACCEPTANCE_BLOCKED: the original validated PASS document is no longer available; import it again."
                        }
                        val serverAcceptance = demoClient.acceptDemo(digest, passDocument)
                        require(serverAcceptance.identity == identity &&
                            serverAcceptance.evidenceDigest.equals(digest, ignoreCase = true)) {
                            "DEMO_ACCEPTANCE_BLOCKED: Bridge acceptance does not match the validated DEMO PASS identity."
                        }
                        require(secrets.savePathDemoAcceptance(identity, digest)) {
                            "DEMO_ACCEPTANCE_BLOCKED: encrypted owner acceptance could not be saved"
                        }
                        demoPassDigests = demoPassDigests + (brand to digest)
                        pendingMt5DemoPassDigest = null
                        pendingMt5DemoPassDocument = null
                        pendingMt5DemoPassIdentity = null
                        "DEMO_ENABLED: Bridge accepted the original PASS document for the verified $brand DEMO account"
                    }
                    LoginConnector.DERIV_OPTIONS -> {
                        require(loginForm.mode == LoginMode.DEMO) { "DEMO_ACCEPTANCE_BLOCKED: verify the Deriv DEMO account first" }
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
                            "LIVE_PROFILE_REQUIRED: select the broker's REAL account first."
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
                            "REAL_MT5_SESSION_REQUIRED: log in to the exact REAL account with MASTER/TRADE access and wait for its fresh terminal heartbeat."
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
                                "REAL_TRADE_CONFIRMATION_NOT_VERIFIED: Bridge did not confirm the current LIVE MT5 session."
                            }
                            selectedMt5Broker = brand
                            mt5Mode = "LIVE"
                            mt5Snapshot = verified
                            "REAL TRADE CONFIRMED for $brand $expectedLogin @ $expectedServer. No order was sent; press START in Bot controls when ready."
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
                            throw IllegalStateException("Deriv's authenticated-session REAL lease could not be armed.")
                        }
                        "LIVE_ARMED: Deriv local lease until ${lease.expiresAtMs}. No order was sent."
                    }
                    LoginConnector.CTRADER -> "CTRADER_TRADING_NOT_IMPLEMENTED: cTrader actions are read-only"
                }
            },
            onOpenAdvanced = { showModernBrokerFlow = false },
            onClose = { showModernBrokerFlow = true },
        )
        return
    }

    if (!connected) {
    Column(modifier = Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("LEGACY BOT TOOLS", color = GoldPrimary, fontSize = 22.sp, fontWeight = FontWeight.Black)
            TextButton(onClick = { showModernBrokerFlow = true }, modifier = Modifier.height(48.dp)) { Text("BACK TO BOT TAB") }
        }
        Text("Connect an account, then let the engine scan eligible markets automatically.", color = TextSecondary, fontSize = 11.sp)
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("MODE ARMING · ALL CONNECTOR PATHS", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                Text("LIVE leases exist only in this app process and are cleared on restart, account change, credential change or emergency stop. A saved credential is never a connection.", color = TextSecondary, fontSize = 9.sp)
                val derivDemoIdentity = derivAccount?.let {
                    com.example.data.broker.ModeAccountIdentity(
                        com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", it.loginId, "",
                        com.example.data.broker.AccountMode.DEMO, secrets.getDerivCredentialGeneration("demo")
                    )
                }
                val derivDemoAcceptedNow = derivDemoIdentity?.let { secrets.getPathDemoAcceptance(it) != null } == true
                val derivLiveIdentity = derivAccount?.let {
                    com.example.data.broker.ModeAccountIdentity(
                        com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", it.loginId, "",
                        com.example.data.broker.AccountMode.LIVE, secrets.getDerivCredentialGeneration("real")
                    )
                }
                val derivLiveState = derivLiveIdentity?.let { viewModel.app.modeArmingPolicy.liveDecision(it).reason } ?: "LIVE_ACCOUNT_NOT_VERIFIED"
                Text("Deriv Options / Multipliers · DEMO: " + (if (derivDemoAcceptedNow) "ACCEPTED FOR CURRENT ACCOUNT" else "BLOCKED · verify and accept exact DEMO account") + " · LIVE: " + derivLiveState, color = if (derivDemoAcceptedNow) ProfitGreen else WarningAmber, fontSize = 9.sp)
                val cTraderIdentity = cTraderVerification?.takeIf { !it.isLive }?.let {
                    com.example.data.broker.ModeAccountIdentity(
                        com.example.data.broker.ModePath.CTRADER_ACCOUNT, it.brokerName, it.accountId.toString(), "",
                        com.example.data.broker.AccountMode.DEMO, secrets.getCTraderCredentialGeneration()
                    )
                }
                val cTraderAccepted = cTraderIdentity?.let { secrets.getPathDemoAcceptance(it) != null } == true
                Text("cTrader · DEMO: " + when {
                    !cTraderSpotwareApproved -> "BLOCKED · Spotware approval required"
                    cTraderAccepted -> "ACCEPTED FOR CURRENT ACCOUNT"
                    else -> "BLOCKED · read-only verify and accept a fresh matching quote"
                } + " · LIVE: TRADING NOT IMPLEMENTED", color = if (cTraderAccepted) ProfitGreen else WarningAmber, fontSize = 9.sp)
                listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { brand ->
                    val path = com.example.data.broker.ModePath.valueOf(brand + "_MT5")
                    val demoIdentity = com.example.data.broker.ModeAccountIdentity(
                        path, brand, secrets.getManagedMT5AccountLogin(brand + "_DEMO"),
                        secrets.getManagedMT5AccountServer(brand + "_DEMO"),
                        com.example.data.broker.AccountMode.DEMO, secrets.getManagedMT5CredentialGeneration(brand + "_DEMO")
                    )
                    val demoAccepted = secrets.getPathDemoAcceptance(demoIdentity) != null
                    val liveIdentity = com.example.data.broker.ModeAccountIdentity(
                        path, brand, secrets.getManagedMT5AccountLogin(brand + "_LIVE"),
                        secrets.getManagedMT5AccountServer(brand + "_LIVE"),
                        com.example.data.broker.AccountMode.LIVE, secrets.getManagedMT5CredentialGeneration(brand + "_LIVE")
                    )
                    val liveSessionConfirmed = mt5Snapshot?.let {
                        it.liveAuthorized && it.actualAccountMode == "LIVE" &&
                            it.actualLogin == liveIdentity.accountId && it.actualServer == liveIdentity.server &&
                            it.accountVerified && it.brokerIdentityVerified && it.heartbeatFresh &&
                            it.terminalConnected && it.tradeAllowed && it.accessType == "MASTER"
                    } == true
                    val liveReason = when {
                        !liveIdentity.isValid() -> "REAL ACCOUNT NOT CONFIGURED"
                        liveSessionConfirmed -> "CONFIRMED · exact REAL session"
                        else -> "LOGIN TO REAL MT5 · CONFIRM REAL TRADE"
                    }
                    Text("$brand MT5 · DEMO: " + (if (demoAccepted) "ACCEPTED · fresh heartbeat required at Start" else "BLOCKED · verify DEMO and import owner PASS") + " · REAL: " + liveReason, color = if (liveSessionConfirmed) ProfitGreen else WarningAmber, fontSize = 9.sp)
                }
                Text("Next owner actions: Deriv Options—verify/accept the exact DEMO account; cTrader—obtain Spotware approval and complete read-only owner testing (trading is not implemented); MT5 DEMO—verify fresh account evidence and accept its broker PASS; MT5 REAL—log in to the exact REAL account with MASTER access, then type CONFIRM REAL TRADE for that account. No separate DEMO PASS, persistent-host profile or backup approval is required for REAL confirmation.", color = TextSecondary, fontSize = 9.sp)
            }
        }
        val setupStep = when {
            !connected && login.isBlank() -> 1
            !connected -> 2
            !running -> 3
            else -> 4
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("CTRADER ACCOUNT · READ ONLY", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                Text(if (cTraderSpotwareApproved) "OWNER CONFIRMED SPOTWARE APPROVAL EMAIL" else "WAITING FOR SPOTWARE APPROVAL", color = if (cTraderSpotwareApproved) ProfitGreen else WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Black)
                Text("Spotware reviews each new Open API application. A new app remains submitted until Spotware emails approval or requests details. Add redirect URIs only after approval; Spotware's default URI is for the playground only. Provide a detailed app description to support review.", color = TextSecondary, fontSize = 9.sp, lineHeight = 13.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = cTraderSpotwareApproved, onCheckedChange = { cTraderSpotwareApproved = it })
                    Text("I received Spotware's approval email for this app", color = TextSecondary, fontSize = 9.sp)
                }
                LoginField("Client ID", cTraderClientId, { cTraderClientId = it }, KeyboardType.Number)
                LoginField("Client Secret", cTraderClientSecret, { cTraderClientSecret = it }, KeyboardType.Password, true)
                LoginField("Exact registered redirect URI", cTraderRedirectUri, { cTraderRedirectUri = it }, KeyboardType.Uri)
                Text("This app's custom redirect is not Spotware's default playground URI. Register this exact URI after approval. HTTPS redirect fallback requires an owner-controlled domain. The custom-scheme path remains UNVERIFIED until an owner-run test succeeds. cTrader does not document a state parameter; exact redirect matching, one-time codes and code age remain enforced.", color = WarningAmber, fontSize = 9.sp, lineHeight = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !cTraderLive, onClick = { cTraderLive = false }, label = { Text("DEMO") })
                    FilterChip(selected = cTraderLive, enabled = false, onClick = {}, label = { Text("LIVE LOCKED") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = {
                        val previousAccountId = cTraderSelectedAccountId?.toString().orEmpty()
                        val previousGeneration = secrets.getCTraderCredentialGeneration()
                        if (!secrets.saveCTraderApplication(cTraderClientId.trim(), cTraderClientSecret, cTraderRedirectUri.trim())) { cTraderFailure = "Secure storage unavailable or application details are incomplete." }
                        else {
                            val nextGeneration = secrets.getCTraderCredentialGeneration()
                            if (previousGeneration.isNotBlank() && previousGeneration != nextGeneration && previousAccountId.isNotBlank()) {
                                secrets.clearPathDemoAcceptance(com.example.data.broker.ModeAccountIdentity(
                                    com.example.data.broker.ModePath.CTRADER_ACCOUNT, cTraderBroker, previousAccountId, "",
                                    com.example.data.broker.AccountMode.DEMO, previousGeneration
                                ))
                                viewModel.app.modeArmingPolicy.onCredentialChanged(
                                    com.example.data.broker.ModePath.CTRADER_ACCOUNT, cTraderBroker, previousAccountId
                                )
                            }
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, viewModel.app.cTraderOAuthClient.authorizationUri(com.example.data.ctrader.CTraderOAuthClient.VIEW_SCOPE))) }
                                .onFailure { cTraderFailure = it.message ?: "Could not open cTrader authorization." }
                        }
                    }, enabled = !busy && cTraderSpotwareApproved && cTraderClientId.isNotBlank() && cTraderClientSecret.isNotBlank(), modifier = Modifier.weight(1f)) { Text("GRANT ACCESS") }
                    OutlinedButton(onClick = {
                        scope.launch { busy = true; cTraderFailure = null; cTraderAccounts = cTraderGateway.listAccounts(cTraderLive).getOrElse { cTraderFailure = it.message ?: "Account list failed."; emptyList() }; busy = false }
                    }, enabled = !busy && cTraderSpotwareApproved && secrets.getCTraderAccessToken().isNotBlank(), modifier = Modifier.weight(1f)) { Text("LOAD ACCOUNTS") }
                }
                cTraderAccounts.filter { it.isLive == cTraderLive }.forEach { option ->
                    FilterChip(selected = cTraderSelectedAccountId == option.accountId, onClick = { cTraderSelectedAccountId?.takeIf { it != option.accountId }?.let { viewModel.app.modeArmingPolicy.onAccountSwitch(com.example.data.broker.ModePath.CTRADER_ACCOUNT, option.brokerName, option.accountId.toString()) }; cTraderSelectedAccountId = option.accountId; cTraderBroker = option.brokerName }, label = { Text("${option.brokerName.ifBlank { "broker unverified" }} · ${maskAccountId(option.traderLogin.toString())} · ${if (option.isLive) "LIVE" else "DEMO"}", fontSize = 9.sp) })
                }
                LoginField("Broker name exactly as cTrader reports", cTraderBroker, { cTraderBroker = it }, KeyboardType.Text)
                LoginField("Exact symbol name reported by cTrader", cTraderSymbolName, { cTraderSymbolName = it }, KeyboardType.Text)
                cTraderSymbolMetadata?.let { metadata ->
                    Text("Verified symbol: ${metadata.name} · ID ${metadata.symbolId} · ${metadata.digits} price digits", color = TextSecondary, fontSize = 9.sp)
                }
                Button(onClick = {
                    scope.launch {
                        busy = true; cTraderFailure = null; cTraderVerification = null
                        val result = cTraderGateway.verify(cTraderBroker.trim(), cTraderLive, cTraderSelectedAccountId)
                        result.onSuccess { verified ->
                            cTraderVerification = verified
                            val metadata = cTraderGateway.listSymbols().getOrElse { cTraderFailure = it.message ?: "Symbol metadata failed."; emptyList() }
                                .firstOrNull { it.name.equals(cTraderSymbolName.trim(), ignoreCase = true) }
                            if (metadata == null) cTraderFailure = "BLOCKED: the exact symbol name was not returned by this cTrader account. No quote subscription was sent."
                            else {
                                cTraderSymbolMetadata = metadata
                                cTraderSymbolId = metadata.symbolId
                                cTraderGateway.subscribeReadOnlySpot(metadata.symbolId).onFailure { cTraderFailure = it.message ?: "Quote subscription failed." }
                                message = "cTrader account and exact symbol verified read-only. No order was sent."
                            }
                        }.onFailure { cTraderFailure = it.message ?: "cTrader verification failed." }
                        busy = false
                    }
                }, enabled = !busy && cTraderSpotwareApproved && cTraderBroker.isNotBlank() && cTraderSelectedAccountId != null && cTraderSymbolName.isNotBlank(), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground)) { Text("VERIFY CTRADER, READ ONLY", fontWeight = FontWeight.Black) }
                cTraderVerification?.let { verified ->
                    val quoteReceived = cTraderQuote?.isFresh(verified.accountId, cTraderSymbolMetadata?.symbolId) == true
                    Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), border = BorderStroke(1.dp, if (quoteReceived) ProfitGreen else LossRed)) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("cTrader verification ${if (quoteReceived) "PASSED" else "BLOCKED"}", color = if (quoteReceived) ProfitGreen else LossRed, fontWeight = FontWeight.Black, fontSize = 11.sp)
                            Text("Broker: ${verified.brokerName} · ${if (verified.isLive) "LIVE" else "DEMO"} · Account: ${maskAccountId(verified.accountId.toString())}", color = TextPrimary, fontSize = 10.sp)
                            Text("Balance received: YES · One quote received: ${if (quoteReceived) "YES" else "NO"}", color = TextSecondary, fontSize = 10.sp)
                            Text("Checked: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", java.util.Locale.US).format(java.util.Date(verified.receivedAtMs))}", color = TextSecondary, fontSize = 9.sp)
                            if (!quoteReceived) Text("Reason: a fresh account-matched quote was not received. CONNECTED remains blocked.", color = LossRed, fontSize = 9.sp)
                            val modeIdentity = com.example.data.broker.ModeAccountIdentity(
                                com.example.data.broker.ModePath.CTRADER_ACCOUNT,
                                verified.brokerName, verified.accountId.toString(), "",
                                com.example.data.broker.AccountMode.DEMO, secrets.getCTraderCredentialGeneration()
                            )
                            val quoteAt = cTraderQuote?.receivedAtMs ?: 0L
                            val checkedAt = System.currentTimeMillis()
                            val readOnly = com.example.data.broker.ModeReadOnlyVerification(
                                modeIdentity, checkedAt,
                                authenticatedSession = quoteReceived,
                                freshAccountData = verified.receivedAtMs > 0L && checkedAt - verified.receivedAtMs in 0..15_000L,
                                freshQuote = quoteReceived && quoteAt > 0L,
                                freshHeartbeat = false,
                                accountIdentityMatched = verified.accountId == cTraderSelectedAccountId && !verified.isLive
                            )
                            val acceptance = secrets.getPathDemoAcceptance(modeIdentity)
                            val dispatcherResult = viewModel.app.universalConnectorDispatcher.validateVerification(
                                com.example.data.broker.ConnectorKind.CTRADER_ACCOUNT,
                                com.example.data.broker.ConnectorVerification(
                                    kind = com.example.data.broker.ConnectorKind.CTRADER_ACCOUNT,
                                    evidence = com.example.data.broker.ConnectorEvidence(
                                        authenticatedSession = readOnly.authenticatedSession,
                                        freshAccountData = readOnly.freshAccountData,
                                        accountIdentityMatched = readOnly.accountIdentityMatched,
                                        freshQuote = readOnly.freshQuote
                                    ),
                                    detail = "cTrader read-only account and identity-matched fresh quote",
                                    identity = modeIdentity,
                                    readOnlyVerification = readOnly,
                                    demoAcceptance = acceptance,
                                    currentDemoCredentialGeneration = secrets.getCTraderCredentialGeneration()
                                )
                            )
                            val dispatcherReason = dispatcherResult.exceptionOrNull()?.message.orEmpty()
                            val modePassed = dispatcherResult.isSuccess
                            Text("DEMO acceptance: " + if (modePassed) "SAVED AND READ-ONLY EVIDENCE PASSED" else dispatcherReason + " · LIVE: trading not implemented", color = if (modePassed) ProfitGreen else WarningAmber, fontSize = 9.sp)
                            if (!verified.isLive && quoteReceived && acceptance == null && dispatcherReason.contains("OWNER_DEMO_ACCEPTANCE_REQUIRED")) {
                                OutlinedButton(onClick = {
                                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                                        .digest((modeIdentity.fingerprint() + verified.receivedAtMs + quoteAt).toByteArray())
                                        .joinToString("") { "%02x".format(it) }
                                    val saved = secrets.savePathDemoAcceptance(modeIdentity, digest)
                                    cTraderFailure = if (saved) null else "Secure cTrader DEMO acceptance could not be saved."
                                    message = if (saved) "cTrader DEMO accepted for this exact account and app credential generation." else "cTrader DEMO acceptance failed closed."
                                }, modifier = Modifier.fillMaxWidth()) { Text("ACCEPT VERIFIED CTRADER DEMO") }
                            }
                        }
                    }
                }
                cTraderFailure?.let { Text("Reason: $it", color = LossRed, fontSize = 9.sp) }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("SETUP · STEP $setupStep OF 4", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                Text("1 Broker and mode  →  2 Account identity  →  3 Verify fresh EA heartbeat  →  4 DEMO acceptance and soak", color = TextSecondary, fontSize = 10.sp)
                Text("REAL MT5 confirmation is account-bound: exact LIVE login, server, MASTER access and fresh terminal heartbeat, followed by CONFIRM REAL TRADE. Orders still pass the broker quote, risk, SL/TP and news checks.", color = WarningAmber, fontSize = 9.sp)
            }
        }
        Button(
                onClick = {
                    scope.launch {
                        commandPending = true
                        try {
                            val disarmed = runCatching { viewModel.app.modeArmingPolicy.emergencyStop() }.getOrDefault(0)
                            val derivResult = runCatching {
                                DerivDemoBotService.stop(context)
                                secrets.invalidateDerivRealAuthorization()
                                viewModel.setBotStatus(false)
                                "Deriv service stop requested"
                            }.getOrElse { "Deriv service stop failed: ${it.message?.take(120) ?: "verify and stop manually"}" }
                            val mt5Result = if (bridge?.hasPairing() == true) {
                                runCatching {
                                    stopManagedMt5AndConfirm(requireNotNull(bridge), "EMERGENCY_STOP") { mt5Snapshot = it }
                                }.getOrElse { "MT5 close-out not confirmed: ${it.message?.take(160) ?: "keep the terminal connected and verify broker state"}" }
                            } else "MT5 bridge not paired; Bot close-out cannot be confirmed"
                            message = "Emergency stop requested; $disarmed LIVE lease(s) disarmed. $derivResult. $mt5Result."
                         } catch (_: Exception) { message = "Emergency stop is not confirmed. Keep the host online and verify broker positions and orders." }
                        finally { commandPending = false }
                    }
                },
                enabled = !commandPending,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White)
        ) { Icon(Icons.Default.Stop, contentDescription = null); Text("EMERGENCY STOP · CLOSE BOT TRADES", fontWeight = FontWeight.Black) }
        val codespacesUsage = githubCodespacesClient.usageEstimate()
        val githubSignedIn = secrets.getCodespacesGitHubRefreshToken().isNotBlank() &&
            secrets.getCodespacesGitHubRefreshExpiresAtMillis() > System.currentTimeMillis()
        val codespaceState = selectedGithubCodespace?.state.orEmpty()
        val hostDisplayState = when (codespaceState.lowercase()) {
            "available" -> if (hostApiStatus?.optBoolean("shutdown_prepared") == true) "STOPPING"
                else if (
                    hostApiStatus?.optString("host_lifecycle_status").orEmpty() in setOf("ACTIVE", "WARNING") &&
                    hostApiStatus?.optJSONObject("slot_isolation")?.optBoolean("ready") == true &&
                    mt5Snapshot?.heartbeatFresh == true && mt5Snapshot?.terminalOnline == true
                ) "ACTIVE" else "DEGRADED"
            "starting", "creating" -> "STARTING"
            "stopping" -> "STOPPING"
            "shutdown" -> "SLEEPING"
            "failed" -> "NEEDS ATTENTION"
            else -> githubHostOperationState
        }
        val freshHostBalance = mt5Snapshot?.takeIf {
            it.heartbeatFresh && it.snapshotsValid && it.brokerQuotes?.any { quote -> quote.ageMs in 0L..15_000L } == true && it.balance?.isFinite() == true
        }?.balance
        val latestHostHeartbeat = mt5Snapshot?.raw?.optString("last_heartbeat_at")?.takeIf { it.isNotBlank() && it != "null" } ?: "No authenticated EA heartbeat"
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("CODESPACES HOST CONTROL", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black)
                    Text(hostDisplayState, color = when (hostDisplayState) { "ACTIVE" -> ProfitGreen; "SLEEPING" -> TextSecondary; "NEEDS ATTENTION" -> LossRed; else -> WarningAmber }, fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
                Text("Host controls are separate from Bot START / STOP. STOP HOST never closes trades.", color = WarningAmber, fontSize = 9.sp)
                Text("GitHub: ${if (githubSignedIn) "AUTHORIZED" else "NOT CONNECTED"} · Codespace: ${selectedGithubCodespace?.name ?: "discover from GitHub"}", color = TextSecondary, fontSize = 10.sp)
                if (serviceUrl.isNotBlank()) {
                    Text("Verified Bridge: $serviceUrl", color = ProfitGreen, fontSize = 9.sp)
                } else {
                    Text("Verified Bridge: NOT DISCOVERED", color = WarningAmber, fontSize = 9.sp)
                }
                Text("EA heartbeat: $latestHostHeartbeat", color = TextSecondary, fontSize = 9.sp)
                if (freshHostBalance != null) Text("Balance: $freshHostBalance ${mt5Snapshot?.currency.orEmpty()} · fresh quote", color = ProfitGreen, fontSize = 10.sp)
                else Text("Balance: STALE · no fresh account-bound quote within 15 seconds", color = WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            scope.launch {
                                hostLifecycleBusy = true
                                try {
                                    check(!githubCodespacesClient.usageEstimate().blockStart) { "START BLOCKED: daily 90-minute target reached or monthly buffer below 10 core-hours." }
                                    check(githubSignedIn) { "Connect the GitHub App before starting the Codespace." }
                                    val target = selectedGithubCodespace?.let { githubCodespacesClient.getCodespace(it.name) } ?: run {
                                        val matches = githubCodespacesClient.listTargetCodespaces()
                                        githubCodespaces = matches
                                        matches.singleOrNull() ?: error("GitHub returned multiple or no matching Codespaces. Select one explicitly.")
                                    }
                                    selectedGithubCodespace = target
                                    if (!target.state.equals("Available", true)) {
                                        // Start the local billing estimate before the API call so boot time is counted.
                                        githubCodespacesClient.recordCodespaceStarted(target)
                                        githubHostOperationState = "STARTING"
                                        try {
                                            githubCodespacesClient.startCodespace(target)
                                        } catch (startError: Exception) {
                                            val current = runCatching { githubCodespacesClient.getCodespace(target.name) }.getOrNull()
                                            if (current?.state.equals("Shutdown", true)) {
                                                githubCodespacesClient.recordCodespaceStopped(current!!)
                                            }
                                            throw startError
                                        }
                                        var current = target
                                        withTimeout(10 * 60 * 1000L) {
                                            while (!current.state.equals("Available", true)) {
                                                delay(5_000L)
                                                current = githubCodespacesClient.getCodespace(target.name)
                                                selectedGithubCodespace = current
                                                githubCodespaces = githubCodespaces.filterNot { it.name == current.name } + current
                                                check(!current.state.equals("Failed", true)) { "GitHub reports that the Codespace failed to start." }
                                            }
                                        }
                                    } else {
                                        // An already-running Codespace can only be tracked from the first time this device observes it.
                                        githubCodespacesClient.recordCodespaceStarted(target)
                                    }
                                    val active = githubCodespacesClient.getCodespace(target.name)
                                    selectedGithubCodespace = active
                                    check(active.state.equals("Available", true)) {
                                        "GitHub did not confirm that the DestinedFX Codespace is Available."
                                    }
                                    githubHostOperationState = "STARTING"
                                    // Do not call the host ACTIVE merely because GitHub says Available.
                                    // Discover and health-check the port-8000 Bridge on its forwarded
                                    // HTTPS hostname before the locked Bridge client can use it.
                                    val discoveredBridgeOrigin = codespacesLifecycleClient.discoverAndSaveBridge()
                                    serviceUrl = discoveredBridgeOrigin
                                    val discoveredManagementOrigin = codespacesLifecycleClient.discoverAndSaveManagementApi()
                                    githubHostOperationState = "ACTIVE"
                                    githubHostMessage = "Codespace is Available. Bridge and Management API both passed forwarded HTTPS, host-identity, PostgreSQL and EdDSA checks. Bridge: $discoveredBridgeOrigin · Management API: $discoveredManagementOrigin. A fresh MT5 terminal heartbeat and broker DEMO acceptance are still separate checks."
                                } catch (error: Exception) {
                                    githubHostOperationState = "DEGRADED"
                                    githubHostMessage = "Codespace is not ready yet. DestinedFX will retry discovery and health checks automatically."
                                } finally { hostLifecycleBusy = false }
                            }
                        },
                        enabled = !hostLifecycleBusy && githubSignedIn && !codespacesUsage.blockStart,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground)
                    ) { Text(if (hostLifecycleBusy) "WORKING…" else "START HOST", fontWeight = FontWeight.Black, fontSize = 11.sp) }
                    Button(
                        onClick = { showHostStopConfirmation = true },
                        enabled = !hostLifecycleBusy && githubSignedIn && selectedGithubCodespace != null,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White)
                    ) { Text("STOP HOST", fontWeight = FontWeight.Black, fontSize = 11.sp) }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                hostLifecycleBusy = true
                                try {
                                    val matches = githubCodespacesClient.listTargetCodespaces()
                                    matches.filter { it.state.equals("Shutdown", true) }.forEach(githubCodespacesClient::recordCodespaceStopped)
                                    githubCodespaces = matches
                                    selectedGithubCodespace = if (matches.size == 1) matches.first() else null
                                    githubHostMessage = "Discovered ${matches.size} Codespace(s) matching the configured repository and branch."
                                } catch (error: Exception) {
                                    githubHostMessage = "Codespace discovery is temporarily unavailable. DestinedFX will check again automatically."
                                } finally { hostLifecycleBusy = false }
                            }
                        },
                        enabled = !hostLifecycleBusy && githubSignedIn,
                        modifier = Modifier.weight(1f)
                    ) { Text("REFRESH LIST", fontSize = 9.sp) }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                hostLifecycleBusy = true
                                try {
                                    val hostBridge = bridge
                                    check(hostBridge?.hasPairing() == true) {
                                        "Remote revocation requires a paired owner Bridge account and configured Bridge-side GitHub App secret."
                                    }
                                    val token = githubCodespacesClient.validAccessToken()
                                    val result = hostBridge!!.revokeCodespacesGitHubAuthorization(token)
                                    check(result.optBoolean("revoked")) { "Bridge did not confirm that GitHub revoked this user token." }
                                    githubCodespacesClient.disconnectLocally()
                                    githubHostMessage = "GitHub confirmed token revocation. Device copies of the authorization were cleared."
                                } catch (error: Exception) {
                                    githubHostMessage = "Remote revocation was not confirmed. Opening GitHub settings so the grant can be checked safely."
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/connections/applications")))
                                } finally { hostLifecycleBusy = false }
                            }
                        },
                        enabled = !hostLifecycleBusy && githubSignedIn,
                        modifier = Modifier.weight(1f)
                    ) { Text("REVOKE GITHUB APP", fontSize = 9.sp) }
                }
                if (githubCodespaces.size > 1) {
                    Text("Select Codespace:", color = TextSecondary, fontSize = 9.sp)
                    githubCodespaces.forEach { item ->
                        FilterChip(selected = selectedGithubCodespace?.name == item.name, onClick = { selectedGithubCodespace = item }, label = { Text("${item.name} · ${item.state}", fontSize = 9.sp) })
                    }
                }
                OutlinedTextField(value = githubCodespacesClientId, onValueChange = { githubCodespacesClientId = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("GitHub App public Client ID") })
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                hostLifecycleBusy = true
                                try {
                                    check(secrets.saveCodespacesGitHubClientId(githubCodespacesClientId)) { "A valid public GitHub App Client ID must be saved securely." }
                                    val device = githubCodespacesClient.beginDeviceAuthorization()
                                    githubDeviceAuthorization = device
                                    githubCodespacesClient.openVerificationPage(context, device)
                                    githubHostMessage = "Enter the one-time code below on GitHub."
                                    if (githubCodespacesClient.completeDeviceAuthorization(device)) {
                                        githubDeviceAuthorization = null
                                        val matches = githubCodespacesClient.listTargetCodespaces()
                                        matches.filter { it.state.equals("Shutdown", true) }.forEach(githubCodespacesClient::recordCodespaceStopped)
                                        githubCodespaces = matches
                                        selectedGithubCodespace = matches.singleOrNull()
                                        githubHostMessage = "GitHub App authorized. Found ${matches.size} matching Codespace(s)."
                                    }
                                } catch (error: Exception) {
                                    githubHostMessage = "GitHub authorization could not be verified. Check the device approval and connect again."
                                } finally { hostLifecycleBusy = false }
                            }
                        },
                        enabled = !hostLifecycleBusy && !githubSignedIn,
                        modifier = Modifier.weight(1f)
                    ) { Text(if (hostLifecycleBusy) "CONNECTING…" else "CONNECT GITHUB APP", fontSize = 9.sp) }
                    OutlinedButton(
                        onClick = {
                            githubCodespacesClient.disconnectLocally()
                            githubCodespaces = emptyList()
                            selectedGithubCodespace = null
                            githubHostMessage = "Device tokens cleared. To revoke remotely, remove the DestinedFX GitHub App authorization in GitHub Settings."
                        },
                        enabled = !hostLifecycleBusy && githubSignedIn,
                        modifier = Modifier.weight(1f)
                    ) { Text("CLEAR DEVICE TOKEN", fontSize = 9.sp) }
                }
                githubDeviceAuthorization?.let { device ->
                    Text("SECURITY: enter this code only on the GitHub domain shown below. Never share it with anyone or enter it on another website.", color = WarningAmber, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    Text("Device code: ${device.userCode} · enter at https://github.com/login/device", color = WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                Text(githubHostMessage, color = TextSecondary, fontSize = 9.sp)
                Text("Usage estimate · today ${codespacesUsage.usedTodayMinutes}/90 min · month ${"%.2f".format(codespacesUsage.usedMonthCoreHours)}/120 core-hours · remaining ${"%.2f".format(codespacesUsage.remainingMonthCoreHours)} core-hours", color = if (codespacesUsage.blockStart) LossRed else TextSecondary, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                if (codespacesUsage.remainingMonthCoreHours < 10.0) Text("LOW BUDGET: new host starts are blocked below 10 estimated monthly core-hours.", color = LossRed, fontSize = 9.sp)
            }
        }
        if (showHostStopConfirmation) {
            AlertDialog(
                onDismissRequest = { if (!hostLifecycleBusy) showHostStopConfirmation = false },
                title = { Text("STOP HOST SAFELY?") },
                text = { Text("DestinedFX first checks fresh EA heartbeat, account state, positions, pending orders, unresolved commands and verified database backup. If any check is unsafe or unknown, the Codespace remains running. No trade is automatically closed.") },
                confirmButton = {
                    TextButton(
                        enabled = !hostLifecycleBusy,
                        onClick = {
                            showHostStopConfirmation = false
                            scope.launch {
                                hostLifecycleBusy = true
                                val hostBridge = bridge
                                var stopRequestAccepted = false
                                try {
                                    check(githubSignedIn) { "GitHub App authorization is required." }
                                    val target = selectedGithubCodespace ?: error("Discover and select the owner's Codespace first.")
                                    check(hostBridge?.hasPairing() == true) { "A paired owner Bridge account is required for safe shutdown checks." }
                                    githubHostOperationState = "STOPPING"
                                    val preflight = hostBridge!!.prepareHostStop()
                                    check(isSafeHostStopPreflight(preflight)) {
                                        "Bridge did not confirm database backup and local stop.sh preflight: " +
                                            preflight.optString("message").take(140)
                                    }
                                    githubCodespacesClient.stopCodespace(target)
                                    stopRequestAccepted = true
                                    var current = target
                                    val stopped = withTimeoutOrNull(90_000L) {
                                        while (!current.state.equals("Shutdown", true)) {
                                            delay(5_000L)
                                            current = githubCodespacesClient.getCodespace(target.name)
                                            selectedGithubCodespace = current
                                            githubCodespaces = githubCodespaces.filterNot { it.name == current.name } + current
                                        }
                                        true
                                    } ?: false
                                    if (stopped) {
                                        githubCodespacesClient.recordCodespaceStopped(current)
                                        selectedGithubCodespace = current
                                        githubHostOperationState = "SLEEPING"
                                        githubHostMessage = "GitHub reports Shutdown. No trades were liquidated."
                                    } else {
                                        githubHostOperationState = "STOPPING"
                                        githubHostMessage = "Stop is processing. The safety gate remains armed; refresh before another action."
                                    }
                                } catch (error: Exception) {
                                    val latest = selectedGithubCodespace?.let {
                                        runCatching { githubCodespacesClient.getCodespace(it.name) }.getOrNull()
                                    }
                                    val currentState = latest?.state.orEmpty()
                                    if (currentState.equals("Shutdown", true) || currentState.equals("Stopping", true)) {
                                        selectedGithubCodespace = latest
                                        githubHostOperationState = if (currentState.equals("Shutdown", true)) "SLEEPING" else "STOPPING"
                                        githubHostMessage = "GitHub reports $currentState. Safe-shutdown remains prepared; verify state before retrying."
                                    } else if (currentState.equals("Available", true)) {
                                        runCatching { hostBridge?.cancelHostStop() }
                                        githubHostOperationState = "ACTIVE"
                                        githubHostMessage = "Stop did not complete. The Bridge shutdown gate was cancelled; verify Codespaces status before trying again."
                                    } else {
                                        githubHostOperationState = "DEGRADED"
                                        githubHostMessage = "Stop outcome uncertain. Safety gate remains armed; verify GitHub state before retrying."
                                    }
                                    if (!stopRequestAccepted && currentState.equals("Available", true)) {
                                        githubHostMessage = "GitHub did not stop the Codespace. Bridge safety gate was released."
                                    }
                                } finally { hostLifecycleBusy = false }
                            }
                        }
                    ) { Text("CHECK SAFETY AND STOP HOST", color = LossRed, fontWeight = FontWeight.Bold) }
                },
                dismissButton = { TextButton(onClick = { showHostStopConfirmation = false }, enabled = !hostLifecycleBusy) { Text("CANCEL") } }
            )
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, CardBorder)) {
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("BOT STATE", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Black)
                Text(botUiState.label, color = if (botUiState in setOf(BotUiState.READY, BotUiState.RUNNING, BotUiState.CONNECTED)) ProfitGreen else WarningAmber, fontSize = 12.sp, fontWeight = FontWeight.Black)
            }
        }

        if (!com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED) OutlinedButton(onClick = { showAdvancedConnection = !showAdvancedConnection }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showAdvancedConnection) "HIDE ADVANCED CONNECTION SETTINGS" else "ADVANCED CONNECTION SETTINGS")
        }
        if (!com.example.BuildConfig.DESTINEDFX_ENDPOINTS_LOCKED && showAdvancedConnection) Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("MANAGED HTTPS BRIDGE", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                OutlinedTextField(value = serviceUrl, onValueChange = { serviceUrl = it }, label = { Text("Owner-managed HTTPS origin") }, placeholder = { Text("https://your-host.example") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Text("Optional Cloudflare Access service token. Use this only if Cloudflare is the single selected network path and bridge-side JWT validation is enabled. Leave both fields blank for private Tailscale Serve.", color = WarningAmber, fontSize = 9.sp)
                OutlinedTextField(value = cloudflareClientId, onValueChange = { cloudflareClientId = it }, label = { Text("CF Access client ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = cloudflareClientSecret, onValueChange = { cloudflareClientSecret = it }, label = { Text("CF Access client secret") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = {
                        val saved = if (cloudflareClientId.isBlank() && cloudflareClientSecret.isBlank()) secrets.clearCloudflareAccessServiceToken()
                        else secrets.saveCloudflareAccessServiceToken(cloudflareClientId, cloudflareClientSecret)
                        message = if (saved) "Cloudflare Access service token saved in encrypted device storage. It is sent only with bridge requests." else "Cloudflare Access token was not saved. Check that both fields are present and secure storage is available."
                    }, modifier = Modifier.weight(1f)) { Text("SAVE ACCESS TOKEN") }
                    OutlinedButton(onClick = {
                        val cleared = secrets.clearCloudflareAccessServiceToken()
                        if (cleared) { cloudflareClientId = ""; cloudflareClientSecret = "" }
                        message = if (cleared) "Cloudflare Access service token cleared." else "Secure storage unavailable; token was not cleared."
                    }, modifier = Modifier.weight(1f)) { Text("CLEAR TOKEN") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = {
                        val normalized = MT5RemoteBridgeClient.validServiceOrigin(serviceUrl).orEmpty()
                        if (normalized.isBlank() || !secrets.saveManagedMT5ServiceUrl(normalized)) {
                            message = if (!secrets.isSecureStorageAvailable) "Secure storage unavailable; bridge URL was not saved." else "Enter a valid public HTTPS origin (loopback HTTP is allowed only for local development)."
                        } else { serviceUrl = normalized; serviceReadiness = null; message = "Bridge origin saved securely on this device." }
                    }, modifier = Modifier.weight(1f)) { Text("SAVE URL") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            busy = true
                            try {
                                val client = bridge
                                    ?: MT5RemoteBridgeClient(secrets, "FBS_DEMO", accountMode = "DEMO", brokerBrand = "FBS")
                                val probe = refreshManagedHostReadiness(client)
                                message = if (probe.hostRuntimeReady && probe.database == "ok" && probe.managedExecution == "configured") "Host and durable order storage readiness checked; REAL MT5 eligibility is verified from the exact broker session." else "Host or order-storage readiness is incomplete; the terminal cannot be prepared yet."
                            } finally { busy = false }
                        }
                    }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("CHECK CONNECTION") }
                }
                Button(
                    onClick = {
                        scope.launch {
                            busy = true
                            try {
                                val client = bridge
                                    ?: MT5RemoteBridgeClient(secrets, "FBS_DEMO", accountMode = "DEMO", brokerBrand = "FBS")
                                val paired = client.autoConnect()
                                serviceUrl = paired.bridgeUrl
                                serviceReadiness = refreshManagedHostReadiness(client)
                                message = "READY · Lightning Bridge /health passed. Pairing token saved" +
                                    paired.expiresAt.takeIf { it.isNotBlank() }?.let { "; expires $it" }.orEmpty() + "."
                            } catch (error: Exception) {
                                message = error.message ?: "Bridge auto-connect failed."
                            } finally { busy = false }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen)
                ) { Text("CONNECT", color = DarkSurface, fontWeight = FontWeight.Bold) }
                Text(
                    "One tap. The app finds the Bridge and reads the pairing token from /v1/pairing/auto over HTTPS. No URL paste, no token copy.",
                    color = TextSecondary, fontSize = 9.sp
                )
                Text("Service status: ${if (serviceReadiness?.httpReachable == true) "reachable" else "not verified"} · host status: ${serviceReadiness?.serviceStatus ?: "not checked"}", color = WarningAmber, fontSize = 10.sp)
                Text("Durable storage: ${serviceReadiness?.database ?: "not checked"} · Execution config: ${serviceReadiness?.managedExecution ?: "not checked"}", color = TextSecondary, fontSize = 10.sp)
                serviceReadiness?.errorCode?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        "Host readiness is blocked by a configuration or environment check. Review Codespaces setup and retry.",
                        color = LossRed,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (broker.usesManagedMt5Terminal && mt5Snapshot?.connected != true) Text("HOST OFFLINE", color = LossRed, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text("Worker job: ${mt5Snapshot?.workerStatus ?: "not checked"} · Managed readiness: ${mt5Snapshot?.managedState ?: "not checked"} · Terminal: ${mt5Snapshot?.state ?: "not checked"} · Fresh heartbeat: ${mt5Snapshot?.heartbeatFresh ?: false}", color = TextSecondary, fontSize = 10.sp)
                val lifecycle = mt5Snapshot?.raw
                val hostLife = liveHostLifecycle
                val profileName = hostLife?.hostProfile?.name?.uppercase()
                    ?: lifecycle?.optString("host_profile").orEmpty().uppercase()
                val hostStartFromHealth = if (hostLife?.expiryAtEpochSeconds != null &&
                    hostLife.maxLifetimeSeconds != null) {
                    hostLife.expiryAtEpochSeconds - hostLife.maxLifetimeSeconds
                } else {
                    lifecycle?.optLong("host_started_at_epoch_seconds", 0L)?.takeIf { it > 0L }
                }
                val serverStartedAt = hostStartFromHealth ?: appOpenedAtEpochSeconds
                val serverExpiryAt = hostLife?.expiryAtEpochSeconds
                    ?: lifecycle?.optLong("host_expiry_at_epoch_seconds", 0L)?.takeIf { it > 0L }
                    ?: (serverStartedAt + 12L * 60L * 60L)
                val lifecycleAgeSeconds = if (liveHostLifecycleFetchedAtMs > 0L) {
                    ((hostCountdownNowMs - liveHostLifecycleFetchedAtMs).coerceAtLeast(0L) / 1_000L)
                } else if (mt5SnapshotReceivedAtMs > 0L) {
                    ((hostCountdownNowMs - mt5SnapshotReceivedAtMs).coerceAtLeast(0L) / 1_000L)
                } else 0L
                val reportedLifetime = hostLife?.remainingSeconds
                    ?: lifecycle?.optLong("host_remaining_seconds", -1L)?.takeIf { it >= 0L }
                    ?: (serverExpiryAt - hostCountdownNowMs / 1_000L)
                val lifetimeRemaining = (reportedLifetime - lifecycleAgeSeconds).coerceAtLeast(0L)
                if (profileName == "PERSISTENT") {
                    Text("Engine lifetime: PERSISTENT · no 12-hour Codespaces deadline", color = ProfitGreen, fontSize = 10.sp)
                } else {
                    val fallbackLabel = if (hostStartFromHealth == null) " · app-open fallback" else ""
                    Text(
                        "START: ${formatDestinedFxWat(serverStartedAt)} -> DIE: ${formatDestinedFxWat(serverExpiryAt)}$fallbackLabel",
                        color = TextSecondary,
                        fontSize = 9.sp
                    )
                    Text(
                        "Engine dies in: ${formatDestinedFxDuration(lifetimeRemaining)} · WAT",
                        color = WarningAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                val codespacesIdleTimeout = hostLife?.let { 20L * 60L }
                    ?: lifecycle?.optLong("idle_timeout_seconds", 20L * 60L) ?: 20L * 60L
                val engineIdleStatus = lifecycle?.optString("engine_idle_status").orEmpty().uppercase()
                val engineIdleTimeout = lifecycle?.optLong("engine_idle_timeout_seconds", 20L * 60L) ?: 20L * 60L
                val reportedEngineIdleRemaining = lifecycle?.optLong("engine_idle_remaining_seconds", -1L) ?: -1L
                val engineIdleRemaining = if (reportedEngineIdleRemaining >= 0L) {
                    (reportedEngineIdleRemaining - lifecycleAgeSeconds).coerceAtLeast(0L)
                } else -1L
                if (engineIdleStatus == "RUNNING" && engineIdleRemaining >= 0L) {
                    val engineSleepAt = hostCountdownNowMs / 1_000L + engineIdleRemaining
                    Text(
                        "Engine sleeps if idle: ${formatDestinedFxDuration(engineIdleRemaining)} · by ${formatDestinedFxWat(engineSleepAt)}",
                        color = WarningAmber,
                        fontSize = 10.sp
                    )
                } else if (engineIdleStatus == "SLEEP_BLOCKED") {
                    Text("Engine idle sleep: BLOCKED by active or unverified trading state", color = WarningAmber, fontSize = 10.sp)
                } else if (engineIdleTimeout > 0L) {
                    Text("Engine sleeps if idle: ${engineIdleTimeout / 60L}m policy · status $engineIdleStatus · app ping every 5m", color = TextSecondary, fontSize = 10.sp)
                } else {
                    Text("Engine idle countdown: waiting for supervisor timing", color = TextSecondary, fontSize = 10.sp)
                }
                if (codespacesIdleTimeout > 0L) {
                    Text("Codespaces idle timeout: ${codespacesIdleTimeout / 60L}m configured", color = TextSecondary, fontSize = 9.sp)
                }
                Text("Foreground app pings host activity every 5m; after app closes it may sleep after 20m idle. Active/unverified trades block unsafe sleep.", color = WarningAmber, fontSize = 10.sp)
                Text("A successful HTTP probe is not proof of broker authentication or trading readiness. Do not enter credentials until /health/ready confirms durable storage and configured execution.", color = WarningAmber, fontSize = 9.sp)
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, CardBorder)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("BROKER CONNECTION", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(BrokerType.FBS, BrokerType.EXNESS, BrokerType.DERIV, BrokerType.HFM).forEach { type ->
                        FilterChip(selected = broker == type, onClick = { selectBrokerType(type) }, label = { Text(when (type) { BrokerType.DERIV -> "Deriv"; BrokerType.FBS -> "FBS"; BrokerType.EXNESS -> "Exness"; BrokerType.HFM -> "HFM"; else -> type.name }, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ElectricCyan, selectedLabelColor = DarkBackground, containerColor = DarkSurfaceVariant, labelColor = TextSecondary))
                    }
                }
                if (broker.usesManagedMt5Terminal) {
                    Text("MT5 ACCOUNTS", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Host: ${serviceReadiness?.hostProfile ?: "NOT CHECKED"} · Backup: ${serviceReadiness?.backupStatus ?: "NOT CHECKED"}",
                            color = if (serviceReadiness?.hostRuntimeReady == true) ProfitGreen else WarningAmber,
                            fontSize = 9.sp,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            enabled = !hostReadinessBusy && bridge?.managedConfigured() == true,
                            onClick = {
                                scope.launch {
                                    hostReadinessBusy = true
                                    try {
                                        val probe = refreshManagedHostReadiness(requireNotNull(bridge))
                                        message = if (probe.hostRuntimeReady) {
                                            "Host runtime readiness checked. REAL MT5 confirmation is based on the active broker session, not the host profile or backup status."
                                        } else {
                                            "Host runtime is not ready for the broker terminal to start."
                                        }
                                    } catch (error: Exception) {
                                        message = "Host health is not verified yet. DestinedFX will retry the readiness check automatically."
                                    } finally {
                                        hostReadinessBusy = false
                                    }
                                }
                            }
                        ) { Text(if (hostReadinessBusy) "CHECKING…" else "CHECK HOST", fontSize = 9.sp) }
                    }
                    if (mt5Mode == "DEMO") Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { demoPassLauncher.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }, enabled = secrets.getManagedMT5AccountLogin("${selectedMt5Broker}_DEMO").isNotBlank() && secrets.getManagedMT5AccountServer("${selectedMt5Broker}_DEMO").isNotBlank()) {
                            Text("IMPORT DEMO PASS FILE")
                        }
                        Text(if (selectedMt5Broker in demoPassDigests) "DEMO PASS ACCEPTED · ${demoPassDigests[selectedMt5Broker]?.take(12)}" else "DEMO PASS REQUIRED", color = if (selectedMt5Broker in demoPassDigests) ProfitGreen else WarningAmber, fontSize = 9.sp)
                    }
                    if (pendingMt5DemoPassDigest != null && mt5Mode == "DEMO") {
                        Text("Read-only PASS evidence validated for the current saved DEMO identity/generation. Confirming records that this owner accepts this exact account; it does not authorize LIVE.", color = WarningAmber, fontSize = 9.sp)
                        OutlinedButton(onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    runCatching {
                                        val expectedLogin = secrets.getManagedMT5AccountLogin("${selectedMt5Broker}_DEMO")
                                        val expectedServer = secrets.getManagedMT5AccountServer("${selectedMt5Broker}_DEMO")
                                        val fresh = mt5Snapshot ?: error("Current DEMO terminal snapshot is unavailable; log in again and verify.")
                                        require(isVerifiedMt5Connection(fresh.connected, fresh.workerStatus == "READY", fresh.terminalOnline, fresh.heartbeatFresh, fresh.accountVerified, fresh.brokerIdentityVerified, fresh.actualAccountMode, "DEMO", fresh.actualLogin, expectedLogin, fresh.actualServer, expectedServer) && fresh.snapshotsValid) { "Current read-only DEMO identity/heartbeat/snapshot check no longer passes; verify again." }
                                        val generation = secrets.getManagedMT5CredentialGeneration("${selectedMt5Broker}_DEMO")
                                        require(generation.isNotBlank()) { "Current credential generation unavailable; log in to DEMO again." }
                                        val identity = com.example.data.broker.ModeAccountIdentity(com.example.data.broker.ModePath.valueOf("${selectedMt5Broker}_MT5"), selectedMt5Broker, expectedLogin, expectedServer, com.example.data.broker.AccountMode.DEMO, generation)
                                        require(identity == pendingMt5DemoPassIdentity) { "Account identity or credential generation changed after PASS validation; import and verify again." }
                                        val passDigest = requireNotNull(pendingMt5DemoPassDigest)
                                        val demoClient = mt5Client("${selectedMt5Broker}_DEMO", "DEMO", selectedMt5Broker)
                                        val passDocument = requireNotNull(pendingMt5DemoPassDocument) {
                                            "The original validated DEMO PASS document is no longer available; import it again."
                                        }
                                        val serverAcceptance = demoClient.acceptDemo(passDigest, passDocument)
                                        require(serverAcceptance.identity == identity &&
                                            serverAcceptance.evidenceDigest.equals(passDigest, ignoreCase = true)) {
                                            "Bridge DEMO acceptance did not match the exact imported PASS identity."
                                        }
                                        require(secrets.savePathDemoAcceptance(identity, passDigest)) {
                                            "Encrypted owner acceptance could not be saved for this exact identity and generation."
                                        }
                                        demoPassDigests = demoPassDigests + (selectedMt5Broker to passDigest)
                                        pendingMt5DemoPassDigest = null
                                        pendingMt5DemoPassDocument = null
                                        pendingMt5DemoPassIdentity = null
                                        message = "Owner DEMO acceptance saved for the exact DEMO identity. REAL MT5 uses its own authenticated REAL login and explicit CONFIRM REAL TRADE."
                                    }.onFailure { message = "Owner DEMO acceptance blocked: ${it.message ?: "verification unavailable"}. The separate REAL MT5 authorization flow is unchanged." }
                                } finally {
                                    busy = false
                                }
                            }
                        }, enabled = !busy && mt5Snapshot != null) { Text("OWNER ACCEPT VERIFIED DEMO PASS") }
                    }
                    com.example.data.broker.BrokerLoginSpecs.all
                        .filter { it.connector == com.example.data.broker.LoginConnector.MT5_TERMINAL }
                        .forEach { brokerSpec ->
                        val brand = brokerSpec.id.removeSuffix("_MT5")
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(brokerSpec.displayName, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            listOf("DEMO", "LIVE").forEach { mode ->
                                val slot = "${brand}_${mode}"
                                val selected = selectedMt5Broker == brand && mt5Mode == mode
                                val saved = secrets.getManagedMT5AccountLogin(slot).isNotBlank()
                                val status = if (selected && mt5Snapshot != null) when {
                                    mt5Snapshot?.actualLogin?.isNotBlank() == true && mt5Snapshot?.actualLogin != secrets.getManagedMT5AccountLogin(slot) -> "Mismatch"
                                    mt5Snapshot?.actualServer?.isNotBlank() == true && mt5Snapshot?.actualServer != secrets.getManagedMT5AccountServer(slot) -> "Mismatch"
                                    mt5Snapshot?.managedState in setOf("PROVISIONING", "QUEUED", "STARTING") -> "Provisioning"
                                    mt5Snapshot?.managedState == "AUTHENTICATING" -> "Authenticating"
                                    mt5Snapshot?.terminalOnline != true -> "Login again"
                                    mt5Snapshot?.heartbeatFresh != true -> "Stale"
                                    mt5Snapshot?.heartbeatFresh == true && mt5Snapshot?.brokerIdentityVerified != true -> "Identity mismatch"
                                    mt5Snapshot?.state == "OFFLINE" -> "Login again"
                                    connected -> "Connected"
                                    else -> "Authenticating"
                                } else if (secrets.getMT5BridgeAccountAppToken(slot).isNotBlank()) "Paired" else if (saved) "Registered" else "Not configured"
                                FilterChip(selected = selected, enabled = !busy, onClick = { selectMt5Slot(brand, mode) }, label = { Text("$mode · $status", fontSize = 9.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = if (mode == "LIVE") WarningAmber else ElectricCyan, selectedLabelColor = DarkBackground, containerColor = DarkSurfaceVariant, labelColor = TextSecondary))
                            }
                        }
                    }
                    Text("Broker selection is not identity proof. Use the exact server assigned to this MT5 account; verify terminal-reported company separately.", color = WarningAmber, fontSize = 9.sp)
                    LoginField("Login", login, { login = it.filter(Char::isDigit) }, KeyboardType.Number)
                    LoginField("Password", password, { password = it }, KeyboardType.Password, true)
                    Text("Selected MT5 server: ${server.ifBlank { "not selected" }}", color = TextPrimary, fontSize = 10.sp)
                    if (broker.usesManagedMt5Terminal) {
                        OutlinedButton(onClick = { showModernBrokerFlow = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("OPEN MT5 SERVER SEARCH")
                        }
                    }
                    if (mt5Mode == "LIVE") {
                        Text("OFFICIAL MT5 SERVER REFERENCES", color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                        listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { brand ->
                            Text("$brand: ${BrokerEndpointVerifier.officialServerReference(brand, mt5Mode)}", color = TextSecondary, fontSize = 8.sp, lineHeight = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    endpointVerificationBusy = true
                                    try {
                                        endpointVerification = BrokerEndpointVerifier.verify(selectedMt5Broker, mt5Mode, server)
                                    } finally {
                                        endpointVerificationBusy = false
                                    }
                                }
                            },
                            enabled = !busy && !endpointVerificationBusy && server.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (endpointVerificationBusy) "VERIFYING BROKER ENDPOINT..." else "VERIFY BROKER ENDPOINT") }
                        endpointVerification?.let { verification ->
                            val endpointOk = verification.status == BrokerEndpointStatus.DNS_TCP_VERIFIED
                            Text(
                                if (endpointOk) "GREEN · OFFICIAL DNS + TCP VERIFIED" else "RED · ${verification.status.name.replace('_', ' ')}",
                                color = if (endpointOk) ProfitGreen else LossRed,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black
                            )
                            Text(
                                "Host: ${verification.host.ifBlank { "not published" }} · Port: ${verification.port?.toString() ?: "—"}",
                                color = TextSecondary,
                                fontSize = 9.sp
                            )
                            Text(
                                "Resolved IP: ${verification.resolvedIps.joinToString().ifBlank { "not resolved / not publicly published" }}",
                                color = TextSecondary,
                                fontSize = 9.sp
                            )
                            Text(verification.detail, color = if (endpointOk) WarningAmber else LossRed, fontSize = 9.sp, lineHeight = 13.sp)
                            Text("TLS certificate identity and transparent-proxy absence are NOT attested by this pre-login MT5 probe.", color = WarningAmber, fontSize = 9.sp)
                        }
                    }
                    Text("Type: Trade account", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    if (bridge?.hasPairing() == true) OutlinedButton(onClick = { showPairingRevokeDialog = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("REVOKE THIS ACCOUNT PAIRING") }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = savePassword, onCheckedChange = { savePassword = it })
                        Text("Save password in encrypted device storage", color = TextSecondary, fontSize = 10.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = consent, onCheckedChange = { consent = it })
                        Text("I consent to send these credentials to the configured HTTPS bridge", color = TextSecondary, fontSize = 10.sp)
                    }
                    if (mt5Mode == "LIVE") {
                        val snapshot = mt5Snapshot
                        val liveIdentityReady = snapshot?.let {
                            it.actualAccountMode == "LIVE" && it.actualLogin == secrets.getManagedMT5AccountLogin(mt5Profile) &&
                                it.actualServer == secrets.getManagedMT5AccountServer(mt5Profile) && it.accountVerified &&
                                it.workerStatus == "READY" && it.brokerIdentityVerified && it.heartbeatFresh &&
                                it.terminalConnected && it.tradeAllowed && it.managedState == "READY" && it.accessType == "MASTER"
                        } == true
                        val liveAuthorized = snapshot?.liveAuthorized == true
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .border(1.dp, if (liveIdentityReady) ProfitGreen else WarningAmber, RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text("REAL MT5 SESSION", color = if (liveIdentityReady) ProfitGreen else WarningAmber,
                                fontSize = 11.sp, fontWeight = FontWeight.Black)
                            Text(
                                if (liveIdentityReady) "PASS · exact registered LIVE account, broker identity and terminal heartbeat match"
                                else "Waiting for the exact registered REAL account, MASTER access and fresh terminal heartbeat",
                                color = if (liveIdentityReady) ProfitGreen else WarningAmber, fontSize = 10.sp
                            )
                            Text(
                                "Host profile: ${serviceReadiness?.hostProfile ?: "not checked"} · no PERSISTENT-host or backup requirement",
                                color = TextSecondary, fontSize = 9.sp
                            )
                        }
                        Text("Selected LIVE account: ${secrets.getManagedMT5AccountLogin(mt5Profile).ifBlank { "not registered" }} @ ${secrets.getManagedMT5AccountServer(mt5Profile).ifBlank { "server not configured" }}",
                            color = TextPrimary, fontSize = 10.sp)
                        Text("Terminal identity: ${snapshot?.actualLogin ?: "unverified"} @ ${snapshot?.actualServer ?: "unverified"} · mode ${snapshot?.actualAccountMode ?: "unverified"}",
                            color = TextSecondary, fontSize = 10.sp)
                        Text("${if (liveAuthorized) "REAL TRADE CONFIRMED" else "REAL TRADE NOT YET CONFIRMED"} · heartbeat: ${snapshot?.heartbeatFresh == true} · broker identity: ${snapshot?.brokerIdentityVerified == true}",
                            color = if (liveAuthorized) ProfitGreen else TextSecondary, fontSize = 10.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = {
                                scope.launch { try { mt5Snapshot = bridge?.state() } catch (_: Exception) { message = "LIVE account state is being refreshed. DestinedFX will retry automatically." } }
                            }, enabled = bridge?.managedConfigured() == true && bridge.hasPairing(), modifier = Modifier.weight(1f)) { Text("REFRESH LIVE STATE") }
                            if (liveAuthorized) OutlinedButton(onClick = {
                                scope.launch { busy = true; try { bridge?.clearLiveAuthorization(); mt5Snapshot = bridge?.state(); message = "REAL trade confirmation revoked." } catch (_: Exception) { message = "LIVE revocation is not confirmed. The current account remains locked until status is verified." } finally { busy = false } }
                            }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("REVOKE LIVE") }
                        }
                        if (!liveIdentityReady) Text("LIVE is not ready: log in to the exact registered REAL MT5 account and wait for its authenticated heartbeat.", color = WarningAmber, fontSize = 9.sp)
                        if (liveIdentityReady && !liveAuthorized) Text("Press CONFIRM REAL TRADE for this displayed account first, then press START in Bot controls. Confirmation is account-bound and sends no order.", color = WarningAmber, fontSize = 9.sp)
                    }
                    if (selectedMt5Broker == "EXNESS") Text("Connection method: Exness MT5 via its genuine desktop terminal. The separate Exness Trader API route is not implemented in this release; standard MT5 accounts are not eligible for that API. No API keys are requested here.", color = WarningAmber, fontSize = 9.sp)
                } else {
                    Text("DERIV OPTIONS / MULTIPLIERS · separate from Deriv MT5", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("demo", "real").forEach { mode ->
                            FilterChip(selected = derivMode == mode, onClick = {
                                if (derivMode != mode) {
                                    if (DerivDemoBotService.state.value in setOf("STARTING", "CONNECTING", "RECONCILING", "RUNNING")) {
                                        DerivDemoBotService.stop(context)
                                    }
                                    viewModel.app.derivBrokerGateway.disconnect()
                                }
                                if (secrets.saveDerivAccountMode(mode)) {
                                    derivMode = mode
                                    derivToken = secrets.getDerivApiToken(mode)
                                    derivDemoVerification = null
                                    selectedDerivAccountId = ""
                                    message = "Deriv $mode selected. Existing authorization invalidated; connect and verify this mode explicitly."
                                } else message = "Could not securely select Deriv account mode."
                            }, label = { Text(mode.uppercase()) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = if (mode == "real") WarningAmber else ElectricCyan, selectedLabelColor = DarkBackground, containerColor = DarkSurfaceVariant, labelColor = TextSecondary))
                        }
                    }
                    LoginField("Deriv ${derivMode.uppercase()} API token", derivToken, { derivToken = it }, KeyboardType.Password, true)
                    LoginField("Registered numeric App ID", derivAppId, { derivAppId = it.filter(Char::isDigit) }, KeyboardType.Number)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = derivSaveToken, onCheckedChange = { derivSaveToken = it })
                        Text("Save password in encrypted device storage", color = TextSecondary, fontSize = 10.sp)
                    }
                    Text("Status: ${if (derivState == com.example.data.deriv.DerivConnectionState.READY) "CONNECTED" else derivLifecycleLabel}", color = if (derivAccountReady) ProfitGreen else WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://doc-deriv.readme.io/docs/account-setup"))) }.onFailure { message = "Could not open Deriv account setup help." } }, modifier = Modifier.weight(1f)) { Text("App ID and PAT help", fontSize = 9.sp) }
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://developers.deriv.com/docs/options/"))) }.onFailure { message = "Could not open Deriv API documentation." } }, modifier = Modifier.weight(1f)) { Text("Options API docs", fontSize = 9.sp) }
                    }
                    Text("Options account listing and OTP require the PAT trade scope. This verifier does not trade, but a trade-scoped PAT is not inherently read-only; keep it private and enter it only here. Options and Deriv MT5 credentials/readiness are separate. PATs are encrypted and stored separately by account mode. REAL selection alone does not authorize trading; no REAL session restarts automatically after process death.", color = WarningAmber, fontSize = 10.sp)
                    Button(
                        onClick = {
                            scope.launch {
                                busy = true
                                derivDemoVerification = null
                                message = null
                                try {
                                    require(derivMode == "demo") { "Verify Deriv DEMO is available only while DEMO mode is selected. LIVE remains blocked." }
                                    require(derivToken.isNotBlank() && derivAppId.isNotBlank()) { "Enter a Deriv DEMO PAT and registered numeric App ID." }
                                    if (derivSaveToken) require(secrets.isSecureStorageAvailable) { "Secure Android storage is unavailable; password was not saved." }
                                    val previousGeneration = secrets.getDerivCredentialGeneration("demo")
                                    val previousAccountId = derivAccount?.loginId ?: selectedDerivAccountId
                                    require(secrets.saveDerivApiTokenIfAllowed(derivToken, "demo", derivSaveToken)) { "Deriv DEMO PAT could not be processed in encrypted storage." }
                                    require(secrets.saveDerivAppId(derivAppId)) { "Registered Deriv App ID could not be saved." }
                                    val nextGeneration = secrets.getDerivCredentialGeneration("demo")
                                    if (previousGeneration.isNotBlank() && previousGeneration != nextGeneration && previousAccountId.isNotBlank()) {
                                        secrets.clearPathDemoAcceptance(com.example.data.broker.ModeAccountIdentity(
                                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", previousAccountId, "",
                                            com.example.data.broker.AccountMode.DEMO, previousGeneration
                                        ))
                                        viewModel.app.modeArmingPolicy.onCredentialChanged(com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", previousAccountId)
                                    }
                                    val account = viewModel.app.derivBrokerGateway.connectAndAuthorize(derivToken, selectedDerivAccountId.takeIf { it.isNotBlank() }).getOrThrow()
                                    if (previousAccountId.isNotBlank() && previousAccountId != account.loginId) {
                                        viewModel.app.modeArmingPolicy.onAccountSwitch(com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId)
                                    }
                                    val expectedAccountId = selectedDerivAccountId
                                    val metrics = viewModel.app.derivBrokerGateway.accountMetrics.value
                                    val checkedBeforeTickMs = System.currentTimeMillis()
                                    val balanceUpdatedAtMs = viewModel.app.derivBrokerGateway.accountMetricsUpdatedAtMs.value
                                    val balanceAge = checkedBeforeTickMs - balanceUpdatedAtMs
                                    val balanceValue = metrics?.balance ?: Double.NaN
                                    val balanceReceived = expectedAccountId.isNotBlank() && account.loginId == expectedAccountId && account.loginId.isNotBlank() && account.accountType.equals("demo", true) && account.currency.isNotBlank() && metrics?.currency.equals(account.currency, ignoreCase = true) && balanceValue.isFinite() && balanceValue >= 0.0 && balanceAge in 0..8_000L
                                    val portfolio = viewModel.app.derivBrokerGateway.portfolioSnapshot.value
                                    val portfolioRetrievedAtMs = portfolio?.retrievedAtMs ?: 0L
                                    val portfolioAge = checkedBeforeTickMs - portfolioRetrievedAtMs
                                    val portfolioReceived = portfolio?.successful == true && portfolio.accountId == account.loginId && portfolio.accountId == expectedAccountId && portfolio.accountMode.equals("DEMO", true) && portfolio.currency.equals(account.currency, true) && portfolioAge in 0..8_000L
                                    // This opens a new unauthenticated public socket; never reads market cache or changes chart source.
                                    val tickEvidence = verifyFreshDerivPublicTick("R_100")
                                    val checkedAt = System.currentTimeMillis()
                                    val provisional = DerivDemoVerificationResult(
                                        selectedAccountId = expectedAccountId, accountId = account.loginId,
                                        accountType = account.accountType, currency = account.currency, balanceValue = balanceValue,
                                        balanceReceived = balanceReceived, balanceAccountId = if (balanceReceived) account.loginId else "",
                                        balanceCurrency = metrics?.currency.orEmpty(), balanceUpdatedAtMs = balanceUpdatedAtMs,
                                        portfolioReceived = portfolioReceived, portfolioAccountId = portfolio?.accountId.orEmpty(),
                                        portfolioMode = portfolio?.accountMode.orEmpty(), portfolioCurrency = portfolio?.currency.orEmpty(),
                                        portfolioRetrievedAtMs = portfolioRetrievedAtMs, tickEvidence = tickEvidence,
                                        checkedAtMs = checkedAt,
                                    )
                                    val failure = if (provisional.state == com.example.data.deriv.DerivDemoVerificationState.PASS) null else "Fresh DEMO evidence was incomplete or did not match the selected account."
                                    derivDemoVerification = provisional.copy(failureMessage = failure)
                                    message = failure ?: "Deriv DEMO verification passed. Read-only evidence only; no order was sent. Review and explicitly accept this exact account to enable DEMO."
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    val mapped = DerivConnectionFailureMapper.from(e)
                                    derivDemoVerification = DerivDemoVerificationResult(selectedAccountId = selectedDerivAccountId, accountId = "", accountType = "DEMO", currency = "", balanceValue = Double.NaN, balanceReceived = false, balanceAccountId = "", balanceCurrency = "", balanceUpdatedAtMs = 0L, portfolioReceived = false, portfolioAccountId = "", portfolioMode = "", portfolioCurrency = "", portfolioRetrievedAtMs = 0L, tickEvidence = null, checkedAtMs = System.currentTimeMillis(), failureMessage = mapped.message)
                                    message = "${mapped.message} ${mapped.recovery}"
                                } finally { busy = false }
                            }
                        },
                        enabled = !busy && derivMode == "demo" && derivToken.isNotBlank() && derivAppId.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = DarkBackground)
                    ) { Text("LOGIN · VERIFY DEMO READ ONLY", fontWeight = FontWeight.Black) }
                    derivDemoVerification?.let { verification ->
                        Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, if (verification.state.name == "PASS") ProfitGreen else WarningAmber)) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(derivDemoVerificationLabel(verification), color = if (verification.state.name == "PASS") ProfitGreen else WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Black)
                                Text("Account: ${verification.accountPrefix} · ${verification.accountType} · Currency: ${verification.currency.ifBlank { "unverified" }}", color = TextPrimary, fontSize = 10.sp)
                                Text("Balance received: ${if (verification.balanceReceived) "YES" else "NO"} · Portfolio received: ${if (verification.portfolioReceived) "YES" else "NO"} · Public tick received: ${if (verification.tickReceived) "YES" else "NO"}", color = TextSecondary, fontSize = 10.sp)
                                Text("Selected/account ID match: ${verification.selectedAccountId.isNotBlank() && verification.selectedAccountId == verification.accountId} · Balance ID match: ${verification.balanceAccountId == verification.accountId} · Portfolio ID match: ${verification.portfolioAccountId == verification.accountId}", color = TextSecondary, fontSize = 9.sp)
                                verification.tickEvidence?.let { tick -> Text("Tick ${tick.symbol} · quote ${tick.quote} · provider ${tick.providerTimestampMs} · received ${tick.receivedAtMs} · started ${tick.verificationStartedAtMs}", color = TextSecondary, fontSize = 9.sp) }
                                Text("Checked: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", java.util.Locale.US).format(java.util.Date(verification.checkedAtMs))}", color = TextSecondary, fontSize = 9.sp)
                                verification.failureMessage?.let { Text("Reason: $it", color = LossRed, fontSize = 9.sp) }
                                if (verification.state == com.example.data.deriv.DerivDemoVerificationState.PASS) {
                                    val verifiedAccount = derivAccount
                                    val identityMatches = verifiedAccount != null &&
                                        verifiedAccount.mode.equals("demo", true) && verifiedAccount.accountType.equals("demo", true) &&
                                        verifiedAccount.loginId == verification.accountId && verifiedAccount.loginId == verification.selectedAccountId &&
                                        verifiedAccount.currency == verification.currency
                                    val accepted = verifiedAccount?.let { secrets.hasCurrentDerivDemoAcceptance(
                                        it.loginId, it.currency, it.authenticatedSessionId, it.credentialGeneration
                                    ) } == true
                                    Text(if (accepted) "Owner acceptance: SAVED for this verified account and credential generation." else "Owner acceptance is separate from verification. No bot start is allowed until you accept this exact DEMO account.", color = if (accepted) ProfitGreen else WarningAmber, fontSize = 9.sp)
                                    Button(onClick = {
                                        val current = derivAccount
                                        val saved = current != null && current.mode.equals("demo", true) &&
                                            current.loginId == verification.accountId && current.loginId == verification.selectedAccountId &&
                                            current.currency == verification.currency &&
                                            secrets.saveDerivDemoAcceptance(current.loginId, current.currency, current.authenticatedSessionId, current.credentialGeneration) &&
                                            secrets.savePathDemoAcceptance(
                                                com.example.data.broker.ModeAccountIdentity(
                                                    com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", current.loginId, "",
                                                    com.example.data.broker.AccountMode.DEMO, current.credentialGeneration
                                                ),
                                                java.security.MessageDigest.getInstance("SHA-256").digest(
                                                    (current.loginId + "|" + current.currency + "|" + verification.checkedAtMs + "|" + current.credentialGeneration).toByteArray()
                                                ).joinToString("") { "%02x".format(it) }
                                            )
                                        message = if (saved) "DEMO acceptance recorded for " + current?.loginId + ". No order was sent." else "DEMO acceptance blocked because the verified account identity or secure storage changed. Verify again."
                                    }, enabled = !busy && identityMatches && !accepted, modifier = Modifier.fillMaxWidth().testTag("deriv_accept_demo")) {
                                        Text(if (accepted) "DEMO ACCEPTED" else "ACCEPT VERIFIED DEMO ACCOUNT")
                                    }
                                }
                            }
                        }
                    }
                    val matchingDerivAccounts = derivAccounts.filter { it.accountType.equals(derivMode, true) }
                    if (matchingDerivAccounts.isNotEmpty()) {
                        Text("Select exact active ${derivMode.uppercase()} account", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        matchingDerivAccounts.forEach { option ->
                            FilterChip(selected = selectedDerivAccountId == option.accountId, onClick = {
                                if (selectedDerivAccountId != option.accountId || derivAccount?.loginId != option.accountId) {
                                    secrets.invalidateDerivRealAuthorization()
                                    viewModel.app.derivBrokerGateway.disconnect()
                                    selectedDerivAccountId = option.accountId
                                    derivDemoVerification = null
                                    message = "Account selection changed; previous Deriv session and REAL authorization cleared. Connect to verify the selected ID."
                                }
                            }, label = { Text("${option.accountId} · ${option.accountType.uppercase()} · ${option.currency} · ${option.balance}", fontSize = 9.sp) })
                        }
                    }
                    Text("Deriv lifecycle: $derivLifecycleLabel · connection ${derivState.name}", color = if (derivLifecycleLabel == "READY") ProfitGreen else WarningAmber, fontSize = 10.sp)
                    Text("DEMO owner acceptance: ${if (derivDemoAccepted) "SAVED for this authenticated account and credential generation" else "NOT ACCEPTED; service start remains blocked"}", color = if (derivDemoAccepted) ProfitGreen else WarningAmber, fontSize = 9.sp)
                    Text("DEMO bot service: ${if (derivBotServiceState == "RUNNING") "RUNNING" else "BOT NOT RUNNING"} · $derivBotServiceState", color = if (derivBotServiceState == "RUNNING") ProfitGreen else WarningAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(derivBotServiceReason, color = if (derivBotServiceState == "RUNNING") TextSecondary else WarningAmber, fontSize = 9.sp)
                    Text("Notifications: ${if (DerivDemoBotService.hasNotificationPermission(context)) "ALLOWED" else "DENIED, bot start blocked"} · Battery optimization: ${if (batteryOptimizationExempt) "not restricting this app" else "active; service may be delayed"}", color = if (DerivDemoBotService.hasNotificationPermission(context) && batteryOptimizationExempt) ProfitGreen else WarningAmber, fontSize = 9.sp)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && !batteryOptimizationExempt) {
                        OutlinedButton(onClick = {
                            val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(request) }.onFailure {
                                runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                                    .onFailure { message = "Android battery-optimization settings could not be opened; no setting was changed." }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("REQUEST BATTERY-OPTIMIZATION EXEMPTION") }
                    }
                    derivAccount?.let { account ->
                        Text("Selected: ${account.loginId} · ${account.accountType.uppercase()} · ${account.currency} · balance ${account.balance}", color = TextPrimary, fontSize = 10.sp)
                        val readyPortfolio = derivPortfolio?.let { snap -> snap.successful && snap.accountId == account.loginId && snap.accountMode.equals(account.mode, true) && snap.currency.equals(account.currency, true) && System.currentTimeMillis() - snap.retrievedAtMs in 0..8_000L } == true
                        Text("Fresh balance: ${derivBalanceUpdatedAt > 0L && System.currentTimeMillis() - derivBalanceUpdatedAt in 0..8_000L} · fresh account-matched portfolio: $readyPortfolio", color = if (readyPortfolio) ProfitGreen else WarningAmber, fontSize = 10.sp)
                        if (derivMode == "real") {
                            val lease = secrets.getDerivRealAuthorizationLease()
                            val authorized = secrets.isDerivRealExecutionAuthorized(account.loginId, "real", account.currency, account.authenticatedSessionId, account.credentialGeneration)
                            if (authorized && lease != null) Text("REAL authorization: ACTIVE until ${java.text.SimpleDateFormat("HH:mm:ss z", java.util.Locale.US).format(java.util.Date(lease.armedAtMs + com.example.data.deriv.DerivRealAuthorizationLease.DEFAULT_VALIDITY_MS))}", color = WarningAmber, fontSize = 10.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                if (!authorized) Button(onClick = { showDerivRealArmDialog = true }, enabled = derivAccountReady && account.mode.equals("real", true) && account.accountType.equals("real", true) && readyPortfolio && derivBalanceUpdatedAt > 0L && System.currentTimeMillis() - derivBalanceUpdatedAt in 0..8_000L, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = WarningAmber, contentColor = DarkBackground)) { Text("ARM REAL · EXPLICIT") }
                                else OutlinedButton(onClick = { secrets.invalidateDerivRealAuthorization(); message = "Deriv REAL authorization revoked; REAL mode remains selected but is not armed." }, modifier = Modifier.weight(1f)) { Text("REVOKE REAL") }
                            }
                        }
                    }
                }
                Button(
                    onClick = {
                        scope.launch {
                            busy = true; message = null
                            try {
                                if (broker.usesManagedMt5Terminal) {
                                    require(selectedMt5Broker in setOf("FBS", "EXNESS", "HFM", "DERIV")) { "Select an MT5 broker before connecting." }
                                    val snapshot = requireNotNull(bridge) { "Select an MT5 broker." }.registerManagedAccount(login = login, password = password, server = server, accessType = accessType, consent = consent, savePasswordLocally = savePassword)
                                    mt5Snapshot = snapshot
                                    message = when {
                                        snapshot.connected && snapshot.terminalOnline && snapshot.heartbeatFresh && snapshot.accountVerified && snapshot.brokerIdentityVerified -> "Broker identity verified; account is connected."
                                        snapshot.terminalOnline && snapshot.heartbeatFresh -> "BROKER IDENTITY UNCONFIRMED; execution remains blocked."
                                        else -> "Credentials accepted; waiting for a fresh terminal heartbeat."
                                    }
                                } else {
                                    require(derivToken.isNotBlank() && derivAppId.isNotBlank()) { "Enter a Deriv API token and application ID." }
                                    val previousDerivGeneration = secrets.getDerivCredentialGeneration(derivMode)
                                    val previousDerivAccount = derivAccount?.loginId ?: selectedDerivAccountId
                                    require(secrets.saveDerivApiTokenIfAllowed(derivToken, derivMode, derivSaveToken)) { "Deriv $derivMode PAT could not be processed in encrypted storage." }
                                    require(secrets.saveDerivAppId(derivAppId)) { "Registered Deriv App ID could not be saved." }
                                    val nextDerivGeneration = secrets.getDerivCredentialGeneration(derivMode)
                                    if (previousDerivGeneration.isNotBlank() && previousDerivGeneration != nextDerivGeneration && previousDerivAccount.isNotBlank()) {
                                        if (derivMode == "demo") secrets.clearPathDemoAcceptance(com.example.data.broker.ModeAccountIdentity(
                                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", previousDerivAccount, "",
                                            com.example.data.broker.AccountMode.DEMO, previousDerivGeneration
                                        ))
                                        viewModel.app.modeArmingPolicy.onCredentialChanged(
                                            com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", previousDerivAccount
                                        )
                                    }
                                    val previousAccountId = derivAccount?.loginId.orEmpty()
                                    val result = viewModel.app.derivBrokerGateway.connectAndAuthorize(derivToken, selectedDerivAccountId.takeIf { it.isNotBlank() })
                                    result.onSuccess {
                                        if (previousAccountId.isNotBlank() && previousAccountId != it.loginId) {
                                            viewModel.app.modeArmingPolicy.onAccountSwitch(com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", it.loginId)
                                        }
                                        message = "Connected to Deriv account " + it.loginId + "."
                                    }.onFailure { throw it }
                                }
                            } catch (_: Exception) { message = "Broker connection could not be verified. Check the login details and internet connection." } finally { busy = false }
                        }
                    },
                    enabled = !busy && !broker.usesManagedMt5Terminal,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground)
                ) {
                    if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = DarkBackground)
                    else { Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp)); Spacer(Modifier.size(6.dp)); Text("CONNECT", fontWeight = FontWeight.Black) }
                }
            }
        }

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
                        busy = true; commandPending = true; message = "Starting the MT5 EA bot with the selected setup…"
                        try {
                            if (broker.usesManagedMt5Terminal) {
                                val client = requireNotNull(bridge)
                                require(mt5Mode != "LIVE" || mt5Snapshot?.liveAuthorized == true) {
                                    "LIVE START blocked: explicitly authorize this exact LIVE profile first."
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
                                message = "Balance $balanceNow ${preflight.currency} · Free Margin $freeMarginNow ${preflight.currency} · waking MT5 and starting the EA…"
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
                                        "EA START was not accepted by the MT5 Bridge. No execution is confirmed."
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
                                            "EA RUNNING · scanning up to 32 instruments selected in MT5 Market Watch. The EA chooses entries only after higher-timeframe confirmation."
                                        } else {
                                            "EA RUNNING · ${symbols.optString(0)} on ${viewModel.botSelectedTimeframe.value}. The EA chooses entries only after higher-timeframe confirmation."
                                        }
                                    } else {
                                        "START queued, but a fresh EA RUNNING heartbeat was not confirmed. No trade execution is being claimed. " + latest?.connectionWarning.orEmpty()
                                    }
                                }
                            } else {
                                val botConfig = viewModel.findBestBotOpportunity()
                                val account = requireNotNull(derivAccount) { "Deriv account is not authenticated." }
                                require(derivMode.equals("demo", true) && account.mode.equals("demo", true) && account.accountType.equals("demo", true)) {
                                    "BOT NOT RUNNING — this foreground service accepts DEMO accounts only. REAL remains blocked here."
                                }
                                require(derivDemoAccepted) { "BOT NOT RUNNING — complete fresh DEMO verification and explicitly accept this exact account before Start." }
                                val unresolved = viewModel.app.db.derivExecutionDao().unresolved(account.loginId, "DEMO").size
                                require(viewModel.app.derivBrokerGateway.isAccountReadyForTrading(account, unresolved)) { "BOT NOT RUNNING — Deriv DEMO needs fresh authenticated balance, account-matched portfolio, and clear reconciliation." }
                                if (!DerivDemoBotService.hasNotificationPermission(context)) {
                                    val reason = "BOT NOT RUNNING — notification permission is required for the persistent foreground-service status."
                                    DerivDemoBotService.recordStartBlocked(context, reason)
                                    message = reason
                                    if (android.os.Build.VERSION.SDK_INT >= 33) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    return@launch
                                }
                                DerivDemoBotService.start(context, botConfig.symbol, botConfig.strategyId, botConfig.timeframe, botConfig.riskPercent)
                                message = "DEMO Bot start requested for " + botConfig.symbol + " " + botConfig.timeframe +
                                    ". The service re-verifies account, risk and reconciliation before entries."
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
                                if (message == "BOT STOPPED - All Bot trades closed") {
                                    val finalState = mt5Snapshot
                                    verifyMessage = "Verified MT5 balance: ${finalState?.balance} ${finalState?.currency}; Bot open trades: 0."
                                }
                            } else {
                                DerivDemoBotService.stop(context)
                                viewModel.setBotStatus(false)
                                message = "BOT STOP REQUESTED — Deriv is stopping new entries and checking closure of Bot-owned contracts. Broker confirmation is required."
                            }
                        } catch (e: Exception) {
                            message = "BOT STOPPED was not verified. Keep the terminal connected and check broker positions and pending orders."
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
                                    "MT5 VERIFIED · Balance ${fresh.balance} ${fresh.currency} · Open Bot trades ${botPositions.size} · Last ticket $lastTicket · Last trade profit ${lastProfit?.toString() ?: "—"}"
                                } else {
                                    "MT5 NOT CONNECTED · Waiting for a fresh authenticated broker snapshot."
                                }
                            } else {
                                verifyMessage = "Verify is available for the selected MT5 terminal account."
                            }
                        } catch (e: Exception) {
                            verifyMessage = "MT5 NOT CONNECTED · No fresh authenticated broker snapshot is available. DestinedFX will retry."
                        } finally { commandPending = false }
                    }
                }
            )
        }
        if (showDerivRealArmDialog) AlertDialog(
            onDismissRequest = { showDerivRealArmDialog = false },
            title = { Text("Arm Deriv REAL for this account?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Requires a DEMO PASS for the same Deriv account ID, a fresh authenticated REAL session and quote, a clear daily-risk baseline, explicit re-authentication and the broker minimum stake. Lease: 60 minutes. No order is sent by arming.")
                    OutlinedTextField(value = derivLiveTypedConfirmation, onValueChange = { derivLiveTypedConfirmation = it }, label = { Text("Type ARM LIVE DERIV " + (derivAccount?.loginId ?: "")) }, singleLine = true)
                    OutlinedTextField(value = derivMinimumStake, onValueChange = { derivMinimumStake = it }, label = { Text("Broker minimum stake from contract details") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showDerivRealArmDialog = false
                    scope.launch {
                        val account = derivAccount
                        try {
                            require(account != null && account.mode.equals("real", true) && account.accountType.equals("real", true)) { "Authenticated Deriv REAL account required." }
                            require(selectedDerivAccountId.isBlank() || selectedDerivAccountId == account.loginId) { "Selected account does not match the authenticated account." }
                            val unresolved = viewModel.app.db.derivExecutionDao().unresolved(account.loginId, "REAL").size
                            val ready = viewModel.app.derivBrokerGateway.isAccountReadyForTrading(account, unresolved)
                            val quote = viewModel.app.derivBrokerGateway.getQuote("R_100").getOrNull()
                            val now = System.currentTimeMillis()
                            val quoteFresh = quote?.timestampMs?.let { it > 0L && it <= now && now - it <= 15_000L } == true
                            val demoGeneration = secrets.getDerivCredentialGeneration("demo")
                            val demoIdentity = com.example.data.broker.ModeAccountIdentity(
                                com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                                com.example.data.broker.AccountMode.DEMO, demoGeneration
                            )
                            val liveIdentity = com.example.data.broker.ModeAccountIdentity(
                                com.example.data.broker.ModePath.DERIV_OPTIONS, "DERIV", account.loginId, "",
                                com.example.data.broker.AccountMode.LIVE, account.credentialGeneration
                            )
                            val demoPass = secrets.getPathDemoAcceptance(demoIdentity)
                            val verification = com.example.data.broker.ModeReadOnlyVerification(
                                liveIdentity, now,
                                authenticatedSession = derivState == com.example.data.deriv.DerivConnectionState.READY,
                                freshAccountData = ready,
                                freshQuote = quoteFresh,
                                freshHeartbeat = false,
                                accountIdentityMatched = account.loginId.isNotBlank() && account.mode.equals("real", true) &&
                                    account.accountType.equals("real", true) && secrets.getDerivCredentialGeneration("real") == account.credentialGeneration
                            )
                            val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(now))
                            val dailyBaseline = secrets.getDerivDailyRiskStartingEquity(account.loginId, "REAL", day)
                            val minimumStake = derivMinimumStake.toDoubleOrNull()
                            val lease = viewModel.app.modeArmingPolicy.armLive(com.example.data.broker.LiveArmRequest(
                                identity = liveIdentity,
                                demoAcceptance = demoPass,
                                currentDemoCredentialGeneration = demoGeneration,
                                liveVerification = verification,
                                typedConfirmation = derivLiveTypedConfirmation,
                                ownerReauthenticated = AppSecurityGuard.authorizeSensitiveAction(),
                                firstMinimumSizeVerified = minimumStake != null && minimumStake.isFinite() && minimumStake > 0.0,
                                dailyRiskClear = ready && dailyBaseline != null && !secrets.isDerivDailyRiskLocked(account.loginId, "REAL", day),
                                riskCapsClear = com.example.domain.risk.TradingSafetyLimits.MAX_TRADE_RISK_PERCENT <= 1.0 &&
                                    com.example.domain.risk.TradingSafetyLimits.MIN_REWARD_TO_RISK >= 2.0
                            )).getOrElse { throw it }
                            if (!secrets.enableDerivRealExecution(true, account.loginId, account.accountType, account.currency, account.authenticatedSessionId, account.credentialGeneration)) {
                                viewModel.app.modeArmingPolicy.disarm(liveIdentity, "DERIV_SESSION_LEASE_FAILED")
                                throw IllegalStateException("Deriv's authenticated-session REAL lease could not be armed.")
                            }
                            derivLiveTypedConfirmation = ""
                            derivMinimumStake = ""
                            message = "Deriv REAL lease armed until " + java.text.SimpleDateFormat("HH:mm:ss z", java.util.Locale.US).format(java.util.Date(lease.expiresAtMs)) + ". No order was sent."
                        } catch (_: Exception) { message = "Deriv REAL authorization could not be verified. No order was sent; check the authenticated account session." }
                    }
                }) { Text("ARM REAL SESSION") }
            },
            dismissButton = { TextButton(onClick = { showDerivRealArmDialog = false }) { Text("CANCEL") } }
        )
        if (showPairingRevokeDialog) AlertDialog(
            onDismissRequest = { showPairingRevokeDialog = false },
            title = { Text("Revoke this managed account?") },
            text = { Text("Logout first stops scanning and closes DestinedFX-owned positions and pending orders. The app waits for a fresh MT5 snapshot proving zero Bot exposure. If closure cannot be verified, logout is blocked and the pairing stays active. Manual trades and other EAs are not touched.") },
            confirmButton = { TextButton(onClick = {
                showPairingRevokeDialog = false
                scope.launch {
                    busy = true
                    try {
                        val client = requireNotNull(bridge)
                        stopAndRevokeManagedMt5ForSwitch(
                            accountMode = mt5Mode,
                            revocationPending = { client.isRevocationPending() },
                            clearLiveAuthorization = { client.clearLiveAuthorization() },
                            stopAndConfirm = { stopManagedMt5AndConfirm(client, "STOP") { mt5Snapshot = it } },
                            revoke = { client.revoke() },
                        )
                        mt5Snapshot = null
                        login = ""
                        password = ""
                        server = ""
                        message = "$selectedMt5Broker $mt5Mode logged out. STOP verified zero Bot positions and pending orders; the MT5 process was stopped and its isolated account data removed. Select DEMO or REAL and sign in again."
                    } catch (e: Exception) {
                        message = "Pairing revocation is not confirmed. The previous account remains selected until status is verified."
                    } finally { busy = false }
                }
            }) { Text("STOP, VERIFY & LOG OUT") } },
            dismissButton = { TextButton(onClick = { showPairingRevokeDialog = false }) { Text("CANCEL") } }
        )
        // REAL MT5 authorization is handled only by the Bot START -> CONFIRM REAL TRADE flow.
        message?.let { Text(it, color = if (it.contains("failed", true) || it.contains("blocked", true)) LossRed else WarningAmber, fontSize = 11.sp, lineHeight = 16.sp) }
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
    val botPositions = if (mt5Ready) mt5Snapshot?.positions.orEmpty().filter { it.optBoolean("managed_by_ea", false) } else emptyList()
    val botOrders = if (mt5Ready) mt5Snapshot?.activeOrders.orEmpty().filter { it.optBoolean("managed_by_ea", false) } else emptyList()
    val closedDeals = if (mt5Ready) mt5Snapshot?.closedDeals.orEmpty().take(10) else emptyList()
    val accountType = if (broker.usesManagedMt5Terminal) {
        mt5Snapshot?.actualAccountMode?.takeIf { mt5Ready } ?: "MT5 NOT CONNECTED"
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
                Text("ACCOUNT · $accountType", color = if (accountType == "MT5 NOT CONNECTED") LossRed else ElectricCyan,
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
                        Text("OPEN TRADES", color = TextSecondary, fontSize = 9.sp)
                        Text(
                            if (mt5Ready) botPositions.size.toString() else "—",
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
                        Text("MT5 NOT CONNECTED", color = LossRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                } else {
                    Text("Account: ${derivAccount?.loginId ?: "—"} · Currency: ${derivAccount?.currency ?: "—"}",
                        color = TextSecondary, fontSize = 10.sp)
                }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("BOT", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
                Text("Symbol: $botSymbol · $botTimeframe", color = TextPrimary, fontSize = 13.sp)
                Text("Strategy: $strategyName", color = TextPrimary, fontSize = 12.sp)
                Text(if (broker.usesManagedMt5Terminal) "Lot: ${botLot} · Risk: ${botRiskPercent}%" else "Deriv cash stake · Risk: ${botRiskPercent}%", color = TextPrimary, fontSize = 12.sp)
                val statusText = if (broker.usesManagedMt5Terminal && !mt5Ready) "MT5 NOT CONNECTED" else if (running) "RUNNING" else "STOPPED"
                Text("Status: $statusText", color = if (statusText == "RUNNING") ProfitGreen else TextSecondary,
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
                    Text("BOT SETUP", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
                    Text("PAIR · exact MT5 Market Watch symbol", color = TextSecondary, fontSize = 9.sp)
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
                        Text("No fresh MT5 quotes yet, so START safely falls back to a Market Watch scan.",
                            color = WarningAmber, fontSize = 9.sp, lineHeight = 13.sp)
                    } else if (effectiveSymbol == "AUTO") {
                        Text("Selected pair is not in this account's Market Watch. START scans all Market Watch symbols.",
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
                        "SL " + (lastSl?.let { String.format(Locale.US, "%.5f", it) } ?: "set by EA on entry") +
                            " · TP " + (lastTp?.let { String.format(Locale.US, "%.5f", it) } ?: "set by EA on entry"),
                        color = TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.testTag("bot_sl_tp")
                    )
                    Text("SL/TP are calculated and sent by the EA for each entry from this account's live price, spread and risk.",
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
                    Text("STOP BOT", fontWeight = FontWeight.Black)
                }
            } else {
                Button(onClick = onStart, enabled = canStart && !commandPending,
                    modifier = Modifier.weight(2.4f).height(60.dp).testTag("auto_bot_start_button"),
                    colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = DarkBackground)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Text("START BOT", fontWeight = FontWeight.Black)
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
        Text("OPEN TRADES (${botPositions.size})", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp)
        if (botPositions.isEmpty()) {
            Text("No open Bot trades.", color = TextSecondary, fontSize = 11.sp)
        } else {
            botPositions.forEach { position ->
                val ticket = position.optString("ticket")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${position.optString("symbol")} · ${position.optString("direction")} · Lot ${position.optDouble("volume", 0.0)} · Profit ${position.optDouble("floating_profit", 0.0)}",
                        color = TextPrimary, fontSize = 11.sp, modifier = Modifier.weight(1f)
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
            }
        }
        closeMessage?.let {
            Text(it, color = if (it.startsWith("Close failed")) LossRed else ProfitGreen, fontSize = 11.sp)
        }
        Text("CLOSED TRADES", color = TextPrimary, fontWeight = FontWeight.Black, fontSize = 12.sp)
        if (closedDeals.isEmpty()) {
            Text("No closed Bot trades reported by MT5.", color = TextSecondary, fontSize = 11.sp)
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

/** Real measurements only: login timing, speed timings, bot decisions, background test, P/L vs balance match. */
@Composable
private fun MeasurementJournalCard() {
    val journal by com.example.autobot.AutoBotRuntime.journal.collectAsState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var copied by remember { mutableStateOf<String?>(null) }
    val clock = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US) }
    Card(colors = CardDefaults.cardColors(containerColor = DarkSurface), shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("measurement_journal")) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("JOURNAL · MEASUREMENTS", color = ElectricCyan, fontWeight = FontWeight.Black, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val text = com.example.autobot.AutoBotRuntime.journalText(com.example.autobot.AutoBotRuntime.JournalKind.LOGIN)
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(text.ifBlank { "No login attempts recorded yet." }))
                        copied = "Login log copied"
                    },
                    modifier = Modifier.weight(1f).testTag("copy_login_log_button"),
                ) { Text("Copy Login Log", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    onClick = {
                        val text = com.example.autobot.AutoBotRuntime.journalText()
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(text.ifBlank { "Journal is empty." }))
                        copied = "Full journal copied"
                    },
                    modifier = Modifier.weight(1f).testTag("copy_journal_button"),
                ) { Text("Copy All", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
            }
            copied?.let { Text(it, color = ProfitGreen, fontSize = 10.sp) }
            if (journal.isEmpty()) {
                Text("No measurements yet. Login, open the Analyzer chart, or switch tabs to record timings.",
                    color = TextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
            } else {
                journal.take(40).forEach { line ->
                    val color = when {
                        line.overBudget || line.text.contains("FAILED") || line.text.contains("Match? NO") -> LossRed
                        line.text.contains("SUCCESS") || line.text.contains("Match? YES") || line.text.contains("PASSED") -> ProfitGreen
                        line.kind == com.example.autobot.AutoBotRuntime.JournalKind.BOT ||
                            line.kind == com.example.autobot.AutoBotRuntime.JournalKind.BACKGROUND -> ElectricCyan
                        else -> TextPrimary
                    }
                    Text("${clock.format(java.util.Date(line.timeMillis))} [${line.kind.name}] ${line.text}",
                        color = color, fontSize = 10.sp, lineHeight = 14.sp)
                }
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

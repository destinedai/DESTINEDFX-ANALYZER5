package com.example.ui

import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.trade.LightningPairingLink
import com.example.data.trade.LightningPairingLinkParser
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.security.AppSecurityGuard
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private data class PairingFailure(
    val url: String,
    val httpStatus: Int?,
    val detail: String,
)

private data class PairingProbe(val failure: PairingFailure?)

@Composable
fun LightningPairingGate(viewModel: DestinedFXViewModel, content: @Composable () -> Unit) {
    if (viewModel.isPreview) {
        content()
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secrets = viewModel.app.secretsManager
    val linkEvent by viewModel.app.bridgePairingLink.collectAsStateWithLifecycle()
    val selectedBrand by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
    val selectedMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
    var ready by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<PairingFailure?>(null) }
    var status by remember { mutableStateOf("Paste the Lightning READY link once.") }

    suspend fun applyLink(link: LightningPairingLink): PairingFailure? {
        val brand = link.broker.ifBlank { selectedBrand }.uppercase()
        val mode = link.mode.ifBlank { selectedMode }.uppercase()
        if (brand !in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") ||
            mode !in setOf("DEMO", "LIVE")) {
            return PairingFailure(link.origin, null, "The link does not contain a supported broker/mode.")
        }
        val profile = "${brand}_${mode}"
        if (!secrets.saveManagedMT5ServiceUrl(link.origin)) {
            return PairingFailure(link.origin, null, "The Lightning URL could not be saved in encrypted storage.")
        }
        if (!viewModel.adoptVerifiedMt5AccountProfile(brand, mode)) {
            return PairingFailure(link.origin, null, "The Lightning broker/mode could not be selected.")
        }
        if (link.login.isNotBlank() && link.server.isNotBlank()) {
            secrets.saveManagedMT5Profile(profile, link.login, link.server, "MASTER", "", false)
        }
        val client = MT5RemoteBridgeClient(
            secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
            accountMode = mode, brokerBrand = brand,
            modeArmingPolicy = viewModel.app.modeArmingPolicy,
        )
        return try {
            if (link.token.isNotBlank()) {
                client.acceptSavedLightningPairing(link.origin, link.token)
            } else {
                client.autoPairLightning(link.origin)
            }
            client.hostLifecycle()
            val mt5Status = runCatching { client.mt5Status() }.getOrNull()
            if (mt5Status != null) {
                if (!mt5Status.optBoolean("connected")) {
                    return PairingFailure(link.origin, 200, "MT5 /mt5/status connected=false.")
                }
                if (!mt5Status.optBoolean("trade_allowed")) {
                    return PairingFailure(link.origin, 200, "MT5 /mt5/status trade_allowed=false.")
                }
                val statusLogin = mt5Status.optString("login")
                val statusServer = mt5Status.optString("server")
                if (link.login.isNotBlank() && statusLogin != link.login) {
                    return PairingFailure(link.origin, 200, "Login mismatch: /mt5/status reports $statusLogin.")
                }
                if (link.server.isNotBlank() && !statusServer.equals(link.server, true)) {
                    return PairingFailure(link.origin, 200, "Server mismatch: /mt5/status reports $statusServer.")
                }
            }
            var snapshot = client.state()
            if (link.login.isBlank() || link.server.isBlank()) {
                if (snapshot.actualLogin.isBlank() || snapshot.actualServer.isBlank()) {
                    return PairingFailure(link.origin, 200,
                        "The Bridge did not report a paired MT5 login/server.")
                }
                secrets.saveManagedMT5Profile(profile, snapshot.actualLogin, snapshot.actualServer, "MASTER", "", false)
                snapshot = client.state()
            }
            when {
                !snapshot.connected -> PairingFailure(link.origin, 200, snapshot.connectionWarning)
                !snapshot.tradeAllowed -> PairingFailure(
                    link.origin, 200,
                    "TRADE_ALLOWED=false. The terminal is paired but the EA/account gate is not open."
                )
                link.login.isNotBlank() && snapshot.actualLogin != link.login ->
                    PairingFailure(link.origin, 200, "Login mismatch: bridge reports ${snapshot.actualLogin}.")
                link.server.isNotBlank() && !snapshot.actualServer.equals(link.server, true) ->
                    PairingFailure(link.origin, 200, "Server mismatch: bridge reports ${snapshot.actualServer}.")
                else -> {
                    viewModel.startManagedMt5BridgeMonitor(client, profile, mode)
                    viewModel.selectScreen(DestinedFXScreen.Bot)
                    status = "CONNECTED · $brand $mode · ${snapshot.actualLogin} @ ${snapshot.actualServer} · TRADE_ALLOWED=YES"
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val http = (error as? MT5RemoteBridgeClient.BridgeHttpException)?.status
            PairingFailure(link.origin, http, error.message?.take(240) ?: error::class.java.simpleName)
        }
    }

    suspend fun probe(link: LightningPairingLink): PairingFailure? {
        val result = withTimeoutOrNull(10_000L) { PairingProbe(applyLink(link)) }
        return if (result == null) {
            PairingFailure(link.origin, null, "Connection check timed out after 10 seconds.")
        } else {
            result.failure
        }
    }

    LaunchedEffect(Unit) {
        if (linkEvent != null) {
            checking = false
            return@LaunchedEffect
        }
        val savedProfile = "${secrets.getSelectedMT5BrokerBrand()}_${secrets.getSelectedMT5Mode()}"
        val savedUrl = secrets.getManagedMT5ServiceUrl()
        if (secrets.getMT5BridgeAccountAppToken(savedProfile).isBlank() ||
            !MT5RemoteBridgeClient.isLightningBridgeOrigin(savedUrl)) {
            checking = false
            input = savedUrl
            return@LaunchedEffect
        }
        input = savedUrl
        status = "Checking saved Lightning pairing..."
        val saved = LightningPairingLink(savedUrl, secrets.getMT5BridgeAccountAppToken(savedProfile),
            secrets.getSelectedMT5BrokerBrand(), secrets.getSelectedMT5Mode(),
            secrets.getManagedMT5AccountLogin(savedProfile),
            secrets.getManagedMT5AccountServer(savedProfile), savedUrl)
        failure = probe(saved)
        ready = failure == null
        checking = false
    }

    LaunchedEffect(linkEvent) {
        val event = linkEvent ?: return@LaunchedEffect
        input = event.raw
        busy = true
        checking = false
        status = "Verifying Lightning Bridge..."
        failure = probe(event)
        ready = failure == null
        busy = false
    }

    if (ready) {
        content()
        return
    }

    val activeFailure = failure
    Column(
        Modifier.fillMaxSize().background(DarkBackground)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("DESTINEDFX", color = ElectricCyan, fontSize = 22.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace)
        Text("Connect your Lightning Studio", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(
            "Paste the READY pairing link printed by fixes/apply.sh or drive.sh. " +
                "No broker password and no GitHub sign-in are needed when MT5 is already authorized.",
            color = TextSecondary, fontSize = 13.sp,
        )
        OutlinedTextField(
            value = input,
            onValueChange = { input = it; failure = null },
            label = { Text("Lightning READY link") },
            placeholder = { Text("destinedfx://pair?url=https://...&token=...") },
            singleLine = false,
            minLines = 3,
            modifier = Modifier.fillMaxWidth().testTag("lightning_pairing_link"),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                val clip = context.getSystemService(ClipboardManager::class.java)
                val text = clip?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                if (text.isNotBlank()) {
                    input = text
                    failure = null
                }
            }) { Text("PASTE", color = ElectricCyan) }
            Button(
                onClick = {
                    val link = LightningPairingLinkParser.parse(input)
                    if (link == null) {
                        failure = PairingFailure(
                            input.take(160).ifBlank { "<empty>" }, null,
                            "That is not a valid Lightning HTTPS READY link. Only Lightning links are accepted; Render and GitHub links are not."
                        )
                    } else {
                        busy = true
                        checking = false
                        status = "Verifying Lightning Bridge..."
                        scope.launch {
                            failure = probe(link)
                            ready = failure == null
                            busy = false
                        }
                    }
                },
                enabled = input.isNotBlank() && !busy,
                modifier = Modifier.testTag("lightning_pairing_connect"),
                colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan),
            ) { Text(if (busy) "CHECKING..." else "CONNECT", color = DarkBackground, fontWeight = FontWeight.Bold) }
        }
        if (checking || busy) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = ElectricCyan, strokeWidth = 2.dp)
                Text(status, color = TextSecondary, fontSize = 12.sp)
            }
        } else {
            Text(status, color = TextSecondary, fontSize = 12.sp)
        }
        if (activeFailure != null) {
            Column(
                Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(8.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("BRIDGE CHECK FAILED", color = LossRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Text("URL=${activeFailure.url}", color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Text("HTTP=${activeFailure.httpStatus ?: "NO RESPONSE"}", color = WarningAmber, fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace)
                Text("Error=${activeFailure.detail}", color = TextPrimary, fontSize = 12.sp)
                Text("Max check time: 10 seconds. No Render wake loop and no GitHub sign-in were used.",
                    color = TextMuted, fontSize = 10.sp)
            }
        } else {
            Column(
                Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(8.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("ONE-TIME SETUP", color = ProfitGreen, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                Text("1. Run fixes/apply.sh on the Lightning Studio.", color = TextSecondary, fontSize = 12.sp)
                Text("2. Copy the App pairing link from the READY block.", color = TextSecondary, fontSize = 12.sp)
                Text("3. Paste it above and tap CONNECT.", color = TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun LightningBotConnectionState(
    viewModel: DestinedFXViewModel,
    bridge: MT5RemoteBridgeClient?,
    profile: String,
    brand: String,
    mode: String,
    snapshot: MT5RemoteBridgeClient.Snapshot?,
    message: String?,
    onRecheck: () -> Unit,
) {
    val secrets = viewModel.app.secretsManager
    val url = secrets.getManagedMT5ServiceUrl().ifBlank { bridge?.baseUrl().orEmpty() }
    Column(
        Modifier.fillMaxSize().background(DarkBackground).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("BOT · $brand $mode", color = ElectricCyan, fontSize = 13.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace)
        Text("Lightning Bridge not ready", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("Profile=$profile", color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Text("URL=${url.ifBlank { "<not saved>" }}", color = TextSecondary, fontSize = 11.sp,
            fontFamily = FontFamily.Monospace)
        Text("Error=${message ?: snapshot?.connectionWarning ?: "No fresh MT5 state from the paired Bridge."}",
            color = LossRed, fontSize = 12.sp)
        Text("No Render wake loop and no GitHub sign-in are used. A check is capped at 10 seconds.",
            color = TextMuted, fontSize = 10.sp)
        Button(
            onClick = onRecheck,
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan),
            modifier = Modifier.testTag("lightning_bot_recheck"),
        ) { Text("CHECK AGAIN", color = DarkBackground, fontWeight = FontWeight.Bold) }
        Text(
            "If the studio restarted, copy the new App pairing link from the READY block and paste it on the next app launch.",
            color = TextSecondary, fontSize = 12.sp,
        )
    }
}

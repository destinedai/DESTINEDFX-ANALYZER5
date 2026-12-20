package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.trade.LightningDiscoveryClient
import com.example.data.trade.LightningPairingLink
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.security.AppSecurityGuard
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.MT5Blue
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Connects in the background. It never replaces the three-tab UI and never shows a
 * connecting/error screen. A saved Lightning link is tried first; discovery is only
 * a fallback and is capped at 3 seconds.
 */
@Composable
fun SilentBridgeBootstrap(viewModel: DestinedFXViewModel, content: @Composable () -> Unit) {
    if (!viewModel.isPreview) {
        val secrets = viewModel.app.secretsManager
        val selectedBrand by viewModel.selectedMt5BrokerBrand.collectAsStateWithLifecycle()
        val selectedMode by viewModel.selectedMt5Mode.collectAsStateWithLifecycle()
        val linkEvent by viewModel.app.bridgePairingLink.collectAsStateWithLifecycle()
        val discovery = remember(secrets, selectedBrand, selectedMode) {
            LightningDiscoveryClient(secrets, broker = selectedBrand, mode = selectedMode)
        }

        suspend fun applyLink(link: LightningPairingLink): String? {
            val brand = link.broker.ifBlank { selectedBrand }.uppercase()
            val mode = link.mode.ifBlank { selectedMode }.uppercase()
            if (brand !in setOf("FBS", "EXNESS", "HFM", "DERIV", "XS") ||
                mode !in setOf("DEMO", "LIVE")) return "unsupported profile"
            val profile = "${brand}_${mode}"
            if (!secrets.saveManagedMT5ServiceUrl(link.origin)) return "url save failed"
            if (!viewModel.adoptVerifiedMt5AccountProfile(brand, mode)) return "profile select failed"
            if (link.login.isNotBlank() && link.server.isNotBlank()) {
                secrets.saveManagedMT5Profile(profile, link.login, link.server, "MASTER", "", false)
            }
            val client = MT5RemoteBridgeClient(
                secrets, profile, { AppSecurityGuard.authorizeSensitiveAction() },
                accountMode = mode, brokerBrand = brand,
                modeArmingPolicy = viewModel.app.modeArmingPolicy,
            )
            return try {
                if (link.token.isNotBlank()) client.acceptSavedLightningPairing(link.origin, link.token)
                else client.autoPairLightning(link.origin)
                client.hostLifecycle()
                val status = runCatching { client.mt5Status() }.getOrNull()
                if (status != null) {
                    if (!status.optBoolean("connected")) return "mt5 not connected"
                    val statusMode = status.optString("account_mode").uppercase()
                    if (statusMode.isNotBlank() && statusMode != mode) return "mode mismatch"
                    val statusBroker = status.optString("broker_brand").uppercase()
                    if (statusBroker.isNotBlank() && statusBroker != brand) return "broker mismatch"
                }
                var snapshot = client.state()
                if (link.login.isBlank() || link.server.isBlank()) {
                    if (snapshot.actualLogin.isBlank() || snapshot.actualServer.isBlank()) return "no login/server"
                    secrets.saveManagedMT5Profile(profile, snapshot.actualLogin, snapshot.actualServer, "MASTER", "", false)
                    snapshot = client.state()
                }
                if (!snapshot.connected) return snapshot.connectionWarning
                runCatching { client.rotateLightningPairingToken() }
                viewModel.startManagedMt5BridgeMonitor(client, profile, mode)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error.message?.take(160) ?: error::class.java.simpleName
            }
        }

        suspend fun savedLinkOrNull(): LightningPairingLink? {
            val profile = "${secrets.getSelectedMT5BrokerBrand()}_${secrets.getSelectedMT5Mode()}"
            val savedUrl = secrets.getManagedMT5ServiceUrl()
            val savedToken = secrets.getMT5BridgeAccountAppToken(profile)
            if (savedToken.isBlank() || !MT5RemoteBridgeClient.isLightningBridgeOrigin(savedUrl)) return null
            return LightningPairingLink(savedUrl, savedToken,
                secrets.getSelectedMT5BrokerBrand(), secrets.getSelectedMT5Mode(),
                secrets.getManagedMT5AccountLogin(profile),
                secrets.getManagedMT5AccountServer(profile), savedUrl)
        }

        suspend fun discoverOnce(): String? {
            val result = withTimeoutOrNull(3_000L) { discovery.discover() }
                ?: return "discovery timeout"
            val bridge = result.bridge ?: return result.message
            val link = LightningPairingLink(
                bridge.url, bridge.token, bridge.broker, bridge.mode,
                bridge.login, bridge.server, "discovery:${bridge.bridgeId}",
            )
            return withTimeoutOrNull(3_000L) { applyLink(link) } ?: "link timeout"
        }

        LaunchedEffect(Unit) {
            val saved = savedLinkOrNull()
            if (saved != null && withTimeoutOrNull(3_000L) { applyLink(saved) } == null) return@LaunchedEffect
            while (true) {
                if (withTimeoutOrNull(3_500L) { discoverOnce() } == null) return@LaunchedEffect
                delay(1_500L)
            }
        }
        LaunchedEffect(linkEvent) {
            val event = linkEvent ?: return@LaunchedEffect
            withTimeoutOrNull(3_500L) { applyLink(event) }
        }
    }
    content()
}

@Composable
fun Mt5ManualLoginScreen(
    initialLogin: String,
    initialServer: String,
    initialMode: String,
    busy: Boolean,
    message: String?,
    onSignIn: (login: String, password: String, server: String, savePassword: Boolean) -> Unit,
) {
    var login by remember { mutableStateOf(initialLogin) }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var mode by remember(initialMode) { mutableStateOf(initialMode.uppercase().let { if (it == "LIVE") "LIVE" else "DEMO" }) }
    var server by remember(initialServer, mode) {
        mutableStateOf(
            initialServer.ifBlank { if (mode == "LIVE") "Deriv-Live" else "Deriv-Demo" }
        )
    }
    var savePassword by remember { mutableStateOf(false) }
    val canSubmit = login.trim().matches(Regex("[0-9]{1,20}")) && password.isNotBlank() && server.isNotBlank() && !busy

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(18.dp).testTag("bot_login"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("MT5 LOGIN", color = ElectricCyan, fontSize = 22.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace)
        Text("Sign in with your Deriv MT5 account. Your password goes only to your Lightning terminal.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        Column(
            Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(10.dp))
                .border(1.dp, DarkSurfaceVariant, RoundedCornerShape(10.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth()) {
                Text("Broker", color = TextMuted, fontSize = 12.sp, modifier = Modifier.width(90.dp))
                Text("DERIV", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace)
            }
            OutlinedTextField(
                value = login,
                onValueChange = { login = it.filter(Char::isDigit).take(20) },
                label = { Text("Login") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("bot_login_field"),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                        Icon(
                            if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (passwordVisible) "Hide password" else "Show password",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("bot_password_field"),
            )
            Text("Server", color = TextMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("DEMO" to "Deriv-Demo", "LIVE" to "Deriv-Live").forEach { (value, label) ->
                    Text(
                        label,
                        color = if (mode == value) TextPrimary else TextSecondary,
                        fontWeight = if (mode == value) FontWeight.Black else FontWeight.Medium,
                        modifier = Modifier.weight(1f).height(44.dp)
                            .background(if (mode == value) MT5Blue else DarkSurfaceVariant, RoundedCornerShape(8.dp))
                            .clickable {
                                mode = value
                                server = label
                            }
                            .padding(horizontal = 10.dp, vertical = 12.dp)
                            .testTag("bot_server_${value.lowercase()}"),
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = savePassword, onCheckedChange = { savePassword = it })
                Text("Save password on this phone", color = TextSecondary, fontSize = 11.sp)
            }
        }
        message?.let { Text(it, color = if (it.contains("Wrong", true)) LossRed else WarningAmber, fontSize = 12.sp) }
        Button(
            onClick = { onSignIn(login.trim(), password, server, savePassword) },
            enabled = canSubmit,
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground),
            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("bot_sign_in"),
        ) {
            if (busy) CircularProgressIndicator(Modifier.width(18.dp), color = DarkBackground, strokeWidth = 2.dp)
            else Text("SIGN IN", fontWeight = FontWeight.Black, fontSize = 15.sp)
        }
        Spacer(Modifier.height(2.dp))
        Text("If the password or server is wrong, the exact MT5 error appears here. No connecting screen.",
            color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp)
    }
}

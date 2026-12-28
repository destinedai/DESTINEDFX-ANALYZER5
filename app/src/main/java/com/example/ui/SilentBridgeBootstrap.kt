package com.example.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.trade.LightningDiscoveryClient
import com.example.data.trade.LightningPairingLink
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.security.AppSecurityGuard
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
            // Adopt the profile only after the terminal verifies connected
            // below: a failed restore/discovery must not move the selected
            // account away from the session actually signed in.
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
                if (!viewModel.adoptVerifiedMt5AccountProfile(brand, mode)) {
                    return "profile select failed"
                }
                runCatching { client.rotateLightningPairingToken() }
                viewModel.startManagedMt5BridgeMonitor(client, profile, mode)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error.message?.take(160) ?: error::class.java.simpleName
            }
        }

        fun savedLinks(): List<LightningPairingLink> {
            val savedUrl = secrets.getManagedMT5ServiceUrl()
            if (!MT5RemoteBridgeClient.isLightningBridgeOrigin(savedUrl)) return emptyList()
            // Restart restore must find the paired session even when the
            // persisted selected brand/mode drifted from it, and must try
            // every paired slot: a stale token on the selected slot must
            // not strand a still-valid session on another slot.
            val pairedProfiles = MT5_SESSION_BRANDS.flatMap { brand ->
                listOf("DEMO", "LIVE").map { mode -> "${brand}_$mode" }
            }.filter { profile ->
                secrets.getMT5BridgeAccountAppToken(profile).isNotBlank()
            }.toSet()
            return mt5SessionRestoreCandidates(
                secrets.getSelectedMT5BrokerBrand(),
                secrets.getSelectedMT5Mode(),
                pairedProfiles,
            ).map { (brand, mode) ->
                val profile = "${brand}_$mode"
                LightningPairingLink(savedUrl,
                    secrets.getMT5BridgeAccountAppToken(profile),
                    brand, mode,
                    secrets.getManagedMT5AccountLogin(profile),
                    secrets.getManagedMT5AccountServer(profile), savedUrl)
            }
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
            // applyLink/discoverOnce return null on SUCCESS, and
            // withTimeoutOrNull also returns null on timeout: comparing
            // against null treated a slow terminal as restored and stopped
            // restore forever. Compare the success boolean instead.
            for (saved in savedLinks()) {
                if (withTimeoutOrNull(3_000L) { applyLink(saved) == null } == true) {
                    return@LaunchedEffect
                }
            }
            while (true) {
                if (withTimeoutOrNull(3_500L) { discoverOnce() == null } == true) {
                    return@LaunchedEffect
                }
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

package com.example.ui.bot

import com.example.data.broker.BrokerLoginSpec
import com.example.data.broker.LoginMode
import com.example.data.management.ManagementException
import com.example.data.management.ManagementFailure
import com.example.data.trade.MT5ManagedAccountGateway
import com.example.data.trade.MT5ManagedAccountLogin
import com.example.data.trade.MT5RemoteBridgeClient
import org.json.JSONObject

/** Raised only after the full wake budget is spent. Never carries broker credentials. */
class HostWakeFailure(
    val hostUrl: String,
    val lastError: String,
    val fixTried: List<String>,
    val attempts: Int,
    val elapsedMs: Long,
) : IllegalStateException("Host wake failed after ${elapsedMs / 1000}s") {
    fun userMessage(): String =
        "Host URL = $hostUrl · Error = $lastError · Fix tried = ${fixTried.joinToString(" / ")} · " +
            "Waited = ${elapsedMs / 1000}s over $attempts checks. No broker password was sent."
}

/**
 * A sleeping Render host needs time, not fast retries. Wake, then probe every 5 s for up to
 * 3 minutes (36 checks), re-sending the wake signal every 4th check. A cold Render start plus a
 * Codespace boot can take longer than one minute, so the budget must cover it.
 */
object HostWakePolicy {
    const val BUDGET_MS = 180_000L
    const val INTERVAL_MS = 5_000L
    const val MAX_ATTEMPTS = 36

    suspend fun <T> awaitHost(
        hostUrl: () -> String,
        wake: suspend () -> Unit,
        probe: suspend () -> T,
        describeError: (Throwable) -> String = { it.message ?: it::class.java.simpleName },
        onProgress: (elapsedSeconds: Long, attempt: Int) -> Unit = { _, _ -> },
        nowMs: () -> Long = System::currentTimeMillis,
        sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    ): T {
        val started = nowMs()
        val fixTried = linkedSetOf<String>()
        var lastError = "no response"
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            if (attempt == 1 || attempt % 4 == 1) {
                fixTried += if (attempt == 1) "wake" else "re-wake"
                try { wake() } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (e: Exception) {
                    lastError = describeError(e)
                }
            }
            onProgress((nowMs() - started) / 1000, attempt)
            try {
                return probe()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                lastError = describeError(e)
            }
            if (attempt >= MAX_ATTEMPTS || nowMs() - started + INTERVAL_MS > BUDGET_MS) break
            fixTried += "retry"
            sleep(INTERVAL_MS)
        }
        throw HostWakeFailure(hostUrl().ifBlank { "not discovered" }, lastError, fixTried.toList(), attempt, nowMs() - started)
    }
}

/**
 * Adapter over the actual managed bridge. The owner bootstrap code is passed only to the first
 * pairing request; it is never stored with the broker password or retained for observation.
 */
class MT5BridgeConnectBackend(
    private val client: MT5ManagedAccountGateway,
    private val managementHealthCheck: suspend () -> Unit = {},
    private val wakeHost: (suspend ((ConnectStage) -> Unit) -> Unit),
) : ConnectBackend {
    private var requestedForm: LoginForm? = null
    private var stageListener: (ConnectStage) -> Unit = {}

    override suspend fun preflight(spec: BrokerLoginSpec, form: LoginForm, onStage: (ConnectStage) -> Unit): String? {
        stageListener = onStage
        onStage(ConnectStage.WAKING_ENGINE)

        // Application.onCreate starts the same warm-up before the user finishes typing.
        // Wait for its verified result here; do not forward broker credentials before readiness.
        try {
            wakeHost.invoke { stage -> stageListener(stage) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: HostWakeFailure) {
            return "HOST_WAKE_FAILED|" + failure.userMessage()
        } catch (failure: Exception) {
            val hostOrigin = runCatching<String?> { (client as? MT5RemoteBridgeClient)?.baseUrl() }
                .getOrNull().orEmpty()
                .ifBlank { "not discovered" }
            val reason = generateSequence<Throwable>(failure) { it.cause }.take(3)
                .mapNotNull { it.message?.takeIf(String::isNotBlank) }
                .joinToString(" · ")
                .replace(Regex("[\\r\\n|]+"), " ")
                .take(240)
                .ifBlank { failure::class.java.simpleName }
            return "HOST_WAKE_FAILED" + "|Host URL = $hostOrigin · Error = $reason"
        }

        try {
            managementHealthCheck()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return "MANAGEMENT_SERVICE_UNAVAILABLE"
        }
        return null
    }

    override suspend fun submit(spec: BrokerLoginSpec, form: LoginForm) {
        // Keep only non-secret identity fields for later heartbeat comparison.
        requestedForm = form.copy(password = "", ownerBootstrapCode = "")
        try {
            // A phone may stop waiting while a one-slot Codespace is still provisioning. Reuse
            // the exact queued/active request instead of posting the password a second time.
            stageListener(ConnectStage.PAIRING)
            if (client.hasPairing()) {
                val current = client.state()
                val managed = current.raw.optJSONObject("managed_execution")
                val activeWorkerStates = setOf(
                    "QUEUED", "AWAITING_ATTESTATION", "LEASED", "PROVISIONING", "AUTHENTICATING", "READY"
                )
                if (current.workerStatus.uppercase() in activeWorkerStates) {
                    val sameAccount = managed?.optString("broker_brand").equals(spec.id.removeSuffix("_MT5"), true) &&
                        managed?.optString("account_mode").equals(form.mode.name, true) &&
                        managed?.optString("access_type").equals(form.type.wireValue, true) &&
                        managed?.optString("requested_login") == form.login.trim() &&
                        managed?.optString("requested_server") == form.server.trim()
                    if (sameAccount) {
                        (client as? MT5RemoteBridgeClient)?.touchHostActivity()
                        return
                    }
                    // Different account: fall through to registerManagedAccount,
                    // whose shared switch policy signs out a flat/stopped
                    // active account or fails closed with its identity and
                    // the on-screen sign-out action. Pre-throwing here
                    // trapped every broker/mode behind the stale session.
                }
            }
            client.registerManagedAccount(
                MT5ManagedAccountLogin(
                    brokerBrand = spec.id.removeSuffix("_MT5"),
                    accountMode = form.mode.name,
                    login = form.login.trim(),
                    password = form.password,
                    server = form.server.trim(),
                    accessType = form.type.wireValue,
                    savePasswordLocally = form.savePassword,
                    ownerBootstrapCode = form.ownerBootstrapCode.trim(),
                )
            )
            (client as? MT5RemoteBridgeClient)?.touchHostActivity()
        } catch (e: MT5RemoteBridgeClient.BridgeHttpException) {
            if (e.safeDescription in ConnectFailures.knownCodes) throw ConnectSubmissionFailure(e.safeDescription)
            throw e
        } catch (e: ManagementException) {
            val code = when (e.failure) {
                ManagementFailure.UNCONFIGURED,
                ManagementFailure.AUTH_EXPIRED,
                ManagementFailure.INVALID_CREDENTIALS -> "MANAGEMENT_SIGN_IN_REQUIRED"
                else -> "MANAGEMENT_SERVICE_UNAVAILABLE"
            }
            throw ConnectSubmissionFailure(code)
        } catch (e: IllegalArgumentException) {
            mapConfigurationFailure(e.message)?.let { throw ConnectSubmissionFailure(it) }
            throw e
        } catch (e: IllegalStateException) {
            mapConfigurationFailure(e.message)?.let { throw ConnectSubmissionFailure(it) }
            throw e
        }
    }

    private fun mapConfigurationFailure(message: String?): String? = when {
        message.orEmpty().contains("MANAGEMENT_SIGN_IN_REQUIRED") -> "MANAGEMENT_SIGN_IN_REQUIRED"
        message.orEmpty().contains("OWNER_BOOTSTRAP_REQUIRED") -> "OWNER_BOOTSTRAP_REQUIRED"
        else -> null
    }

    override suspend fun observe(): ConnectObservation {
        val s = client.state()
        val managed: JSONObject? = s.raw.optJSONObject("managed_execution")
        val code = managed?.takeIf { !it.isNull("error_code") }?.optString("error_code").orEmpty().takeIf { it.isNotBlank() }
        val form = requestedForm
        val modeMismatchEvidence = form?.let {
            hasVerifiedModeMismatchEvidence(
                requestedMode = it.mode.name,
                actualMode = s.actualAccountMode,
                requestedLogin = it.login.trim(),
                actualLogin = s.actualLogin,
                requestedServer = it.server.trim(),
                actualServer = s.actualServer,
                workerReady = s.workerStatus == "READY",
                terminalOnline = s.terminalOnline,
                terminalConnected = s.terminalConnected,
                heartbeatFresh = s.heartbeatFresh,
                brokerIdentityVerified = s.brokerIdentityVerified,
            )
        } == true
        val balanceUnavailable = s.managedState == "READY" &&
            (s.balance == null || s.balance <= 0.0 || s.equity == null || s.margin == null || s.freeMargin == null)
        val stage = when {
            s.managedState == "READY" && s.connected && s.accountVerified && s.brokerIdentityVerified && s.heartbeatFresh -> ConnectStage.VERIFIED
            modeMismatchEvidence -> ConnectStage.VERIFIED
            s.workerStatus in setOf("QUEUED", "AWAITING_ATTESTATION", "LEASED") -> ConnectStage.HOST_QUEUED
            s.workerStatus in setOf("PROVISIONING", "AUTHENTICATING", "READY") -> ConnectStage.TERMINAL_LOGGING_IN
            s.terminalOnline -> ConnectStage.HEARTBEAT
            else -> null
        }
        val verified = stage == ConnectStage.VERIFIED
        val heartbeatAgeMs = s.raw.optLong("heartbeat_age_seconds", 0L).coerceAtLeast(0L) * 1_000L
        val retrievedAtMs = System.currentTimeMillis() - heartbeatAgeMs
        val account = if (verified) VerifiedAccountDetails(
            login = s.actualLogin,
            server = s.actualServer,
            mode = s.actualAccountMode,
            currency = s.currency.takeIf { it.isNotBlank() },
            balance = s.balance,
            equity = s.equity,
            freeMargin = s.freeMargin,
            marginLevel = s.marginLevel,
            leverage = s.leverage,
            retrievedAtMs = retrievedAtMs,
            positions = s.positions.takeIf { s.snapshotsValid },
            pendingOrders = s.activeOrders.takeIf { s.snapshotsValid },
            deals = s.closedDeals.takeIf { s.snapshotsValid },
            hostProfile = s.hostProfile,
            engineState = s.state,
        ) else null
        return ConnectObservation(
            stage = stage,
            failureCode = code.takeUnless { modeMismatchEvidence }
                ?: if (balanceUnavailable) "ACCOUNT_BALANCE_UNAVAILABLE" else null,
            accountMode = s.actualAccountMode.takeIf { verified },
            failureMessage = managed?.optString("error_message")?.takeIf { !it.isNullOrBlank() && code != null },
            account = account,
        )
    }
}

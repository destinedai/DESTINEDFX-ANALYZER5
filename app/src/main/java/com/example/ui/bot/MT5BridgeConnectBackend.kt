package com.example.ui.bot

import com.example.data.broker.BrokerLoginSpec
import com.example.data.management.ManagementException
import com.example.data.management.ManagementFailure
import com.example.data.trade.MT5ManagedAccountGateway
import com.example.data.trade.MT5ManagedAccountLogin
import com.example.data.trade.MT5RemoteBridgeClient
import org.json.JSONObject

/**
 * Adapter over the actual managed bridge. The owner bootstrap code is passed only to the first
 * pairing request; it is never stored with the broker password or retained for observation.
 */
class MT5BridgeConnectBackend(private val client: MT5ManagedAccountGateway) : ConnectBackend {
    private var requestedForm: LoginForm? = null

    // DEMO/LIVE and MASTER/INVESTOR are login inputs, not host-profile policy.
    // Execution authorization is evaluated separately after a real terminal heartbeat.
    override suspend fun preflight(spec: BrokerLoginSpec, form: LoginForm): String? = null

    override suspend fun submit(spec: BrokerLoginSpec, form: LoginForm) {
        // Keep only non-secret identity fields for later heartbeat comparison.
        requestedForm = form.copy(password = "", ownerBootstrapCode = "")
        try {
            client.registerManagedAccount(
                MT5ManagedAccountLogin(
                    brokerBrand = form.brokerBrand.ifBlank { spec.id.removeSuffix("_MT5") },
                    accountMode = form.mode.name,
                    login = form.login.trim(),
                    password = form.password,
                    server = form.server.trim(),
                    accessType = form.type.wireValue,
                    savePasswordLocally = form.savePassword,
                    ownerBootstrapCode = form.ownerBootstrapCode.trim(),
                )
            )
        } catch (e: MT5RemoteBridgeClient.BridgeHttpException) {
            throw asSubmissionFailure(e)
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

    private fun asSubmissionFailure(e: MT5RemoteBridgeClient.BridgeHttpException): ConnectSubmissionFailure {
        val code = e.safeDescription.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) }
            ?: "BRIDGE_HTTP_${e.status}"
        return ConnectSubmissionFailure(code, e.serverMessage)
    }

    private fun mapConfigurationFailure(message: String?): String? = when {
        message.orEmpty().contains("MANAGEMENT_SIGN_IN_REQUIRED") -> "MANAGEMENT_SIGN_IN_REQUIRED"
        message.orEmpty().contains("OWNER_BOOTSTRAP_REQUIRED") -> "OWNER_BOOTSTRAP_REQUIRED"
        else -> null
    }

    override suspend fun observe(): ConnectObservation {
        val s = try {
            client.state()
        } catch (e: MT5RemoteBridgeClient.BridgeHttpException) {
            throw asSubmissionFailure(e)
        }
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
        val stage = when {
            s.managedState == "READY" && s.accountVerified && s.brokerIdentityVerified && s.heartbeatFresh -> ConnectStage.VERIFIED
            modeMismatchEvidence -> ConnectStage.VERIFIED
            s.terminalOnline -> ConnectStage.HEARTBEAT
            s.workerStatus in setOf("PROVISIONING", "AUTHENTICATING", "READY") -> ConnectStage.TERMINAL_LOGGING_IN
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
            failureCode = code.takeUnless { modeMismatchEvidence },
            accountMode = s.actualAccountMode.takeIf { verified },
            account = account,
            failureMessage = managed?.optString("error_message")
                ?.takeIf { code != null && !it.isNullOrBlank() },
        )
    }
}

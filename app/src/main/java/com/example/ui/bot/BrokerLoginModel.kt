package com.example.ui.bot

import com.example.data.broker.BrokerLoginSpec
import com.example.data.broker.BrokerLoginSpecs
import com.example.data.broker.SavedBrokerAccountProfile
import com.example.data.broker.LoginConnector
import com.example.data.broker.LoginField
import com.example.data.broker.LoginMode
import com.example.data.broker.HostProfile
import com.example.data.broker.ServerSuggestion
import com.example.data.broker.ServerSuggestionSource
import com.example.data.mt5.MT5AccountSlot
import com.example.data.trade.BridgeGatewayException
import com.example.data.trade.BridgeGatewayFailure
import kotlinx.coroutines.delay
import org.json.JSONObject

/** One row of the Brokers list, built only from BrokerLoginSpecs. */
data class BrokerRow(
    val specId: String,
    /** Company name in white. Exact MT5 company names appear only where the owner's screenshots verified them. */
    val title: String,
    /** Brand line in blue. */
    val subtitle: String,
    val companyVerified: Boolean,
    val searchTerms: List<String>,
)

data class SavedLoginAccount(
    val spec: BrokerLoginSpec,
    val profileKey: String,
    val login: String,
    val server: String,
    val mode: LoginMode,
)

object SavedLoginAccounts {
    fun build(
        mt5Profiles: List<MT5AccountSlot>,
        providerProfiles: List<SavedBrokerAccountProfile>,
    ): List<SavedLoginAccount> {
        val mt5 = mt5Profiles.mapNotNull { profile ->
            val spec = BrokerLoginSpecs.byId("${profile.broker}_MT5")
                ?: ManualBrokerProfile(profile.broker, profile.server).toSpec()
            val mode = runCatching { LoginMode.valueOf(profile.accountMode) }.getOrNull() ?: return@mapNotNull null
            if (profile.login.isBlank()) return@mapNotNull null
            SavedLoginAccount(spec, profile.accountId, profile.login, profile.server, mode)
        }
        val providers = providerProfiles.mapNotNull { profile ->
            val spec = BrokerLoginSpecs.byId(profile.specId) ?: return@mapNotNull null
            val login = profile.login.ifBlank { profile.accountId }
            if (spec.connector == LoginConnector.MT5_TERMINAL || login.isBlank()) return@mapNotNull null
            SavedLoginAccount(spec, profile.accountId, login, profile.server, profile.mode)
        }
        return (mt5 + providers).distinctBy { "${it.spec.id}:${it.profileKey}:${it.mode.name}" }
            .sortedWith(compareBy<SavedLoginAccount> { it.spec.displayName }.thenBy { it.mode.name }.thenBy { it.login })
    }
}

object BrokerCatalog {
    const val EMPTY_STATE = "Use search to find a company"
    const val CAUTION = "Log in only with an account issued by your own broker. Never share your password."
    const val CANT_FIND = "CAN'T FIND YOUR BROKER?"
    const val UNVERIFIED_STATUS = "unverified broker"

    /** Verified from the owner's MetaTrader 5 screenshots. Never extended by guessing. */
    private val verifiedCompanyNames = mapOf("DERIV_MT5" to "Deriv.com Limited", "FBS_MT5" to "FBS Markets Inc.")

    fun rows(specs: List<BrokerLoginSpec> = BrokerLoginSpecs.all): List<BrokerRow> = specs.map { spec ->
        val verified = verifiedCompanyNames[spec.id]
        BrokerRow(
            specId = spec.id,
            title = verified ?: spec.displayName,
            subtitle = if (verified != null) spec.displayName else spec.companyAliases.first(),
            companyVerified = verified != null,
            searchTerms = (listOf(spec.displayName) + spec.companyAliases + listOfNotNull(verified)).distinct(),
        )
    }

    /** Filters by brand and alias as the owner types. A blank query returns every row. */
    fun search(rows: List<BrokerRow>, query: String): List<BrokerRow> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return rows
        return rows.filter { row -> row.searchTerms.any { it.lowercase().contains(q) } }
    }
}

/** A broker the owner typed in manually. It is never treated as verified. */
data class ManualBrokerProfile(val brokerName: String, val server: String, val status: String = BrokerCatalog.UNVERIFIED_STATUS) {
    val brandId: String get() = brokerName.trim().uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_').take(40)
    fun toSpec(): BrokerLoginSpec {
        val template = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        return template.copy(
            id = "CUSTOM_${brandId}_MT5",
            displayName = "$brokerName MT5",
            serverSuggestions = listOf(ServerSuggestion(server, ServerSuggestionSource.USER_SUPPLIED_REFERENCE)),
            companyAliases = listOf(brokerName),
            capabilityRow = "User-entered MT5 broker label; terminal login, exact server and account mode are verified by MT5."
        )
    }
    companion object {
        fun create(name: String, serverName: String): ManualBrokerProfile? {
            val trimmed = name.trim().take(128)
            val exactServer = serverName.trim().take(128)
            val brand = trimmed.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')
            return if (trimmed.isEmpty() || exactServer.isEmpty() || brand.isEmpty() ||
                exactServer.any { it.code < 32 || it.code == 127 }) null
            else ManualBrokerProfile(trimmed, exactServer)
        }
    }
}

enum class AccessType(val label: String, val wireValue: String) {
    TRADE("Trade account", "MASTER"),
    INVESTOR("Investor (read-only)", "INVESTOR"),
}

data class LoginForm(
    val type: AccessType = AccessType.TRADE,
    val mode: LoginMode = LoginMode.LIVE,
    val accountId: String? = null,
    val login: String = "",
    val password: String = "",
    val server: String = "",
    val appId: String = "",
    val token: String = "",
    val savePassword: Boolean = false,
    /** One-use public bridge bootstrap; never persisted with broker credentials. */
    val ownerBootstrapCode: String = "",
    val brokerBrand: String = "",
) {
    // Never print secrets, even in logs or test failures.
    override fun toString(): String = "LoginForm(type=$type, login=${login.length} chars, server=$server, secrets=<redacted>)"
}

data class SavePasswordPolicy(val defaultOn: Boolean, val enabled: Boolean, val reason: String?)
enum class ServerModeHint { DEMO_LIKELY, UNKNOWN }

object LoginRules {
    private val digits = Regex("[0-9]{1,20}")

    fun loginEnabled(spec: BrokerLoginSpec, form: LoginForm): Boolean = when (spec.connector) {
        LoginConnector.MT5_TERMINAL -> digits.matches(form.login.trim()) && form.password.isNotBlank() && form.server.isNotBlank()
        LoginConnector.DERIV_OPTIONS -> form.appId.isNotBlank() && form.token.isNotBlank()
        LoginConnector.CTRADER -> true // Grant access opens the provider's own consent page; no secret is typed here.
    }

    fun canSubmitLogin(spec: BrokerLoginSpec, form: LoginForm, mt5ModeHintChosen: Boolean): Boolean =
        loginEnabled(spec, form) && (spec.connector != LoginConnector.MT5_TERMINAL || mt5ModeHintChosen)

    fun availableTypes(
        spec: BrokerLoginSpec,
        mode: LoginMode = LoginMode.DEMO,
        hostProfile: HostProfile = HostProfile.PERSISTENT,
    ): List<AccessType> =
        if (spec.investorAccess) AccessType.values().toList() else listOf(AccessType.TRADE)

    fun modeForServer(server: String): LoginMode =
        if (server.contains("demo", ignoreCase = true) || server.contains("trial", ignoreCase = true)) LoginMode.DEMO
        else LoginMode.LIVE

    fun withMode(form: LoginForm, mode: LoginMode): LoginForm = form.copy(mode = mode)

    /** Save password is ON by default only with a secure lock screen or biometrics; otherwise OFF, disabled, and says why. */
    fun savePasswordPolicy(secureLockAvailable: Boolean): SavePasswordPolicy =
        if (secureLockAvailable) SavePasswordPolicy(defaultOn = true, enabled = true, reason = null)
        else SavePasswordPolicy(defaultOn = false, enabled = false, reason = "Set a screen lock or biometrics to save passwords.")

    /** A hint only. DEMO or LIVE is confirmed from the terminal's own account mode after login. */
    fun serverModeHint(server: String): ServerModeHint =
        if (server.lowercase().contains("demo")) ServerModeHint.DEMO_LIKELY else ServerModeHint.UNKNOWN
}

sealed interface ServerOption {
    data class Suggested(val value: String, val origin: String) : ServerOption
    data object TypeServerName : ServerOption
}

object ServerOptions {
    /** Owner history, host-reported servers and official-page entries. Blank entries are skipped; nothing is guessed. */
    fun build(spec: BrokerLoginSpec, ownerHistory: List<String>, hostReported: List<String>): List<ServerOption> {
        val suggestions = LinkedHashMap<String, String>()
        ownerHistory.filter { it.isNotBlank() }.forEach { suggestions.putIfAbsent(it.trim(), "Your history") }
        hostReported.filter { it.isNotBlank() }.forEach { suggestions.putIfAbsent(it.trim(), "Reported by host") }
        spec.serverSuggestions.filter { it.value.isNotBlank() }.forEach { suggestion ->
            val origin = when (suggestion.source) {
                ServerSuggestionSource.OWNER_HISTORY -> "Your history"
                ServerSuggestionSource.HOST_REPORTED -> "Reported by host"
                ServerSuggestionSource.OFFICIAL_PAGE -> "Official provider reference"
                ServerSuggestionSource.USER_SUPPLIED_REFERENCE -> "Reference name · verify with broker"
            }
            suggestions.putIfAbsent(suggestion.value.trim(), origin)
        }
        return suggestions.map { ServerOption.Suggested(it.key, it.value) } + ServerOption.TypeServerName
    }
}

object ConnectFailures {
    private val sentences = mapOf(
        "WRONG_CREDENTIALS" to "The broker rejected the login or password.",
        "WRONG_PASSWORD" to "The broker rejected the password.",
        "INVALID_ACCOUNT" to "The broker did not recognize this account number.",
        "TIMEOUT" to "The MT5 login attempt timed out.",
        "MT5_LOGIN_ERROR" to "MT5 login failed: the host returned this terminal message.",
        "ACCOUNT_MODE_UNVERIFIED" to "The terminal could not verify whether this account is DEMO or LIVE.",
        "ACCOUNT_OR_SERVER_MISMATCH" to "The terminal logged in to a different account or server than the one entered.",
        "NO_CONNECTION" to "The test host could not reach the broker. Check the server name and try again.",
        "SERVER_NOT_FOUND" to "That server name was not found. Enter it exactly as your broker issued it.",
        "TERMINAL_OFFLINE" to "The MetaTrader terminal on the test host is offline.",
        "EA_OFFLINE" to "The EA on the test host is not sending heartbeats.",
        "ALGO_TRADING_DISABLED" to "Algo trading is disabled in the terminal.",
        "WEBREQUEST_NOT_ALLOWED" to "The terminal is blocking the bridge address (WebRequest not allowed).",
        "ACCOUNT_DISABLED" to "The broker reports this account as disabled.",
        "OWNER_BOOTSTRAP_REQUIRED" to "Enter the one-time owner bootstrap code for this first public bridge pairing. It expires after 10 minutes.",
        "MANAGEMENT_SIGN_IN_REQUIRED" to "Sign in to your DestinedFX management account before connecting this managed MT5 broker. Secure account pairing requires that identity.",
        "MANAGEMENT_SERVICE_UNAVAILABLE" to "The DestinedFX management service is not reachable. Broker credentials were not submitted.",
        "WAITING_FOR_SPOTWARE_APPROVAL" to "WAITING FOR SPOTWARE APPROVAL",
        "PROVIDER_AUTH_FAILED" to "Provider authorization failed. Check the grant and try again.",
        "ACCOUNT_IDENTITY_MISMATCH" to "Provider account identity did not match the selected authorized account.",
        "PROVIDER_DATA_STALE" to "Provider session or account data is not fresh.",
        "SECURE_STORAGE_UNAVAILABLE" to "Secure device storage is unavailable; provider login is blocked.",
        "CONNECT_TIMEOUT" to "The terminal did not answer in time. Retry.",
        "FORM_INCOMPLETE" to "Fill in every field first.",
    ) + BridgeGatewayFailure.values().associate { it.name to it.userMessage }

    val knownCodes: Set<String> get() = sentences.keys
    fun sentence(code: String): String = sentences[code] ?: "The MT5 host returned $code without a known explanation."
}

enum class ConnectStage(val label: String) {
    SENT("Sent"), TERMINAL_LOGGING_IN("Terminal logging in"), HEARTBEAT("Heartbeat"), VERIFIED("Verified")
}

data class LoginAccountChoice(val id: String, val label: String, val mode: LoginMode)

data class ConnectObservation(
    val stage: ConnectStage?,
    val failureCode: String? = null,
    val accountMode: String? = null,
    val accountChoices: List<LoginAccountChoice>? = null,
    val account: VerifiedAccountDetails? = null,
    val failureMessage: String? = null,
)

data class VerifiedAccountDetails(
    val login: String,
    val server: String,
    val mode: String,
    val currency: String?,
    val balance: Double?,
    val equity: Double?,
    val freeMargin: Double?,
    val marginLevel: Double?,
    val leverage: Int?,
    val retrievedAtMs: Long,
    val positions: List<JSONObject>? = null,
    val pendingOrders: List<JSONObject>? = null,
    val deals: List<JSONObject>? = null,
    val hostProfile: HostProfile? = null,
    val engineState: String? = null,
) {
    fun isFreshAt(nowMs: Long, maxAgeMs: Long = 15_000L): Boolean =
        retrievedAtMs > 0L && retrievedAtMs <= nowMs && nowMs - retrievedAtMs <= maxAgeMs
}

internal fun displayableVerifiedAccountMetric(
    value: Double?,
    details: VerifiedAccountDetails,
    nowMs: Long,
    maxAgeMs: Long = 15_000L
): Double? = value?.takeIf {
    details.isFreshAt(nowMs, maxAgeMs) && it.isFinite() && it >= 0.0
}

internal fun matchesVerifiedAccountIdentity(
    current: VerifiedAccountDetails?,
    refreshed: VerifiedAccountDetails,
): Boolean = current != null &&
    refreshed.login == current.login &&
    refreshed.server == current.server &&
    refreshed.mode == current.mode

/** Everything the host exposes to the use case. The real adapter talks to the verified bridge; tests use a labelled fake. */
interface ConnectBackend {
    suspend fun submit(spec: BrokerLoginSpec, form: LoginForm)
    suspend fun observe(): ConnectObservation
    /** A rejection happens before any credentials are submitted. */
    suspend fun preflight(spec: BrokerLoginSpec, form: LoginForm): String? = null
}

sealed interface ConnectOutcome {
    /** [accountMode] is what the terminal reported, never what the form implied. */
    data class Verified(
        val accountMode: String,
        val modeMismatch: Boolean,
        val account: VerifiedAccountDetails? = null,
    ) : ConnectOutcome
    data class Failed(val code: String, val sentence: String) : ConnectOutcome
    data class SelectAccount(val accounts: List<LoginAccountChoice>) : ConnectOutcome
}

class ConnectSubmissionFailure(val code: String, val serverMessage: String? = null) : Exception(code)

fun interface ProviderLoginVerifier {
    suspend fun verify(spec: BrokerLoginSpec, form: LoginForm): ConnectObservation
}

/** Adapts injected provider transports to the shared phone-login contract. */
class ProviderConnectBackend(private val verifier: ProviderLoginVerifier) : ConnectBackend {
    private var observation: ConnectObservation? = null

    override suspend fun submit(spec: BrokerLoginSpec, form: LoginForm) {
        observation = verifier.verify(spec, form)
    }

    override suspend fun observe(): ConnectObservation = observation ?: ConnectObservation(null)
}

class ConnectUseCase(
    private val backend: ConnectBackend,
    private val pollIntervalMs: Long = 2_000,
    private val timeoutMs: Long = 120_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun connect(spec: BrokerLoginSpec, form: LoginForm, onStage: (ConnectStage) -> Unit = {}): ConnectOutcome {
        if (!LoginRules.loginEnabled(spec, form)) return failed("FORM_INCOMPLETE")
        try {
            backend.preflight(spec, form)?.let { return failed(it) }
            backend.submit(spec, form)
            onStage(ConnectStage.SENT)
            var reached = ConnectStage.SENT
            val deadline = clock() + timeoutMs
            while (true) {
                val seen = backend.observe()
                seen.failureCode?.let { return failed(it, seen.failureMessage) }
                seen.accountChoices?.takeIf { it.isNotEmpty() }?.let { return ConnectOutcome.SelectAccount(it) }
                seen.stage?.takeIf { it.ordinal > reached.ordinal }?.let { reached = it; onStage(it) }
                if (reached == ConnectStage.VERIFIED) {
                    val actual = seen.accountMode?.uppercase().orEmpty()
                    if (actual != "DEMO" && actual != "LIVE") return failed("ACCOUNT_MODE_UNVERIFIED")
                    return ConnectOutcome.Verified(
                        actual,
                        modeMismatch = actual != form.mode.name,
                        account = seen.account,
                    )
                }
                if (clock() >= deadline) return failed("CONNECT_TIMEOUT")
                pause(pollIntervalMs)
            }
        } catch (e: BridgeGatewayException) {
            return failed(e.failure.name)
        } catch (e: ConnectSubmissionFailure) {
            return failed(e.code, e.serverMessage)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed("MT5_LOGIN_ERROR", "The host failed before returning a terminal journal message.")
        }
    }

    private fun failed(code: String, serverMessage: String? = null): ConnectOutcome.Failed {
        val safeMessage = serverMessage
            ?.replace(Regex("[\\r\\n\\t]+"), " ")
            ?.replace(
                Regex("(?i)\\b(password|token|secret|authorization)\\b\\s*[:=]\\s*[^\\s,;]+"),
                "$1=[REDACTED]",
            )
            ?.filter { it == ' ' || (it.code >= 32 && it.code != 127) }
            ?.trim()
            ?.take(180)
            ?.takeIf { it.isNotBlank() }
        return ConnectOutcome.Failed(code, safeMessage ?: ConnectFailures.sentence(code))
    }
}

/** Shared evidence gate used by both the primary Bot workspace and the broker-login adapter. */
internal fun hasVerifiedModeMismatchEvidence(
    requestedMode: String,
    actualMode: String,
    requestedLogin: String,
    actualLogin: String,
    requestedServer: String,
    actualServer: String,
    workerReady: Boolean,
    terminalOnline: Boolean,
    terminalConnected: Boolean,
    heartbeatFresh: Boolean,
    brokerIdentityVerified: Boolean,
): Boolean =
    requestedMode.uppercase() in setOf("DEMO", "LIVE") &&
        actualMode.uppercase() in setOf("DEMO", "LIVE") &&
        requestedMode.uppercase() != actualMode.uppercase() &&
        requestedLogin.isNotBlank() && requestedLogin == actualLogin &&
        requestedServer.isNotBlank() && requestedServer == actualServer &&
        workerReady && terminalOnline && terminalConnected && heartbeatFresh && brokerIdentityVerified

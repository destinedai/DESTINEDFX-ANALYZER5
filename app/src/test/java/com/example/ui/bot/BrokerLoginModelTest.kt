package com.example.ui.bot

import com.example.data.broker.BrokerLoginSpec
import com.example.data.broker.BrokerLoginSpecs
import com.example.data.broker.HostProfile
import com.example.data.broker.LoginMode
import com.example.data.broker.SavedBrokerAccountProfile
import com.example.data.mt5.MT5AccountSlot
import com.example.data.trade.BridgeGatewayException
import com.example.data.trade.BridgeGatewayFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The fake backend below is a labelled FIXTURE. A passing test here is not proof that any broker logs in. */
class BrokerLoginModelTest {
    private val mt5 = BrokerLoginSpecs.byId("FBS_MT5")!!
    private val derivOptions = BrokerLoginSpecs.byId("DERIV_OPTIONS")!!
    private val ctrader = BrokerLoginSpecs.byId("CTRADER")!!
    private val goodForm = LoginForm(type = AccessType.TRADE, mode = LoginMode.DEMO, login = "123456", password = "fixture-secret", server = "Fixture-Demo")

    @Test
    fun offlineCatalogContainsExactBrokerServersAndPrioritizesTheSelectedMode() {
        val expected = setOf(
            "Deriv-Demo", "Deriv-Demo-02", "Deriv-Server", "Deriv-Server-02", "Deriv-Real", "Deriv-Real-02",
            "Exness-MT5Trial", "Exness-MT5Demo", "Exness-MT5Real", "Exness-MT5Real2", "Exness-MT5Real3",
            "FTMO-Server", "FTMO-Server-02", "FTMO-Demo", "FTMO-Live",
            "ICMarkets-Demo", "ICMarkets-Demo02", "ICMarkets-Live", "ICMarkets-Live02", "ICMarkets-Demo03", "ICMarkets-Live03",
            "Pepperstone-Demo", "Pepperstone-Demo02", "Pepperstone-Live", "Pepperstone-Live02",
            "XMGlobal-Demo", "XMGlobal-Real", "XM-Demo", "XM-Real", "XMGlobal-Demo02", "XMGlobal-Real02",
            "Tickmill-Demo", "Tickmill-Live", "Tickmill-Demo02", "Tickmill-Live02",
            "OctaFX-Demo", "OctaFX-Real", "OctaFX-Demo02", "OctaFX-Real02",
            "RoboForex-Demo", "RoboForex-Real", "RoboForex-Demo02", "RoboForex-Real02",
            "HFM-Demo", "HFM-Real", "HFM-Demo02", "HFM-Real02",
            "OANDA-Demo", "OANDA-Live", "OANDA-Demo02", "OANDA-Live02",
            "FOREX.com-Demo", "FOREX.com-Live",
            "FBS-Demo", "FBS-Real",
        )
        assertEquals(expected, OfflineMt5ServerCatalog.all().toSet())
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.DEMO, "D").isEmpty())
        assertEquals("Deriv-Demo", OfflineMt5ServerCatalog.search(LoginMode.DEMO, "Der").first())
        assertEquals("Deriv-Real", OfflineMt5ServerCatalog.search(LoginMode.LIVE, "Der").first())
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.DEMO, "Der").all { it.startsWith("Deriv") })
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.DEMO, "Exn").all { it.startsWith("Exness") })
        assertTrue(OfflineMt5ServerCatalog.search(LoginMode.DEMO, "IC").all { it.startsWith("ICMarkets") })
        assertEquals("ICMarkets-Live", OfflineMt5ServerCatalog.search(LoginMode.LIVE, "IC").first())
    }

    private class FakeBackend(
        private val script: List<ConnectObservation>,
        private val failSubmit: Exception? = null,
        private val preflightFailure: String? = null,
    ) : ConnectBackend {
        var submitted = 0
        private var index = 0
        override suspend fun submit(spec: BrokerLoginSpec, form: LoginForm) { failSubmit?.let { throw it }; submitted++ }
        override suspend fun observe(): ConnectObservation = script[minOf(index++, script.lastIndex)]
        override suspend fun preflight(
            spec: BrokerLoginSpec,
            form: LoginForm,
            onStage: (ConnectStage) -> Unit,
        ): String? = preflightFailure
    }

    private fun useCase(backend: ConnectBackend, timeoutMs: Long = 120_000, clockStep: Long = 0): ConnectUseCase {
        var now = 0L
        return ConnectUseCase(backend, pollIntervalMs = 1, timeoutMs = timeoutMs, clock = { now.also { now += clockStep } }, pause = {})
    }

    // ---- Brokers list and search ----
    @Test fun rowsComeFromTheSpecsAndNeverInventCompanyNames() {
        val rows = BrokerCatalog.rows()
        assertEquals(BrokerLoginSpecs.all.map { it.id }, rows.map { it.specId })
        assertEquals("Deriv.com Limited", rows.first { it.specId == "DERIV_MT5" }.title)
        assertEquals("FBS Markets Inc.", rows.first { it.specId == "FBS_MT5" }.title)
        rows.filter { it.specId in setOf("EXNESS_MT5", "HFM_MT5") }.forEach { assertFalse(it.companyVerified) }
        assertEquals("Exness MT5", rows.first { it.specId == "EXNESS_MT5" }.title)
    }

    @Test fun savedAccountsCombineBothMt5ModesWithProviderProfiles() {
        fun mt5Slot(key: String, mode: String, login: String) = MT5AccountSlot(
            accountId = key,
            broker = "FBS",
            platform = "MT5",
            accountMode = mode,
            login = login,
            server = "Fixture-$mode",
            accessType = "MASTER",
            connected = false,
            passwordSaved = false,
        )
        val saved = SavedLoginAccounts.build(
            mt5Profiles = listOf(mt5Slot("FBS_DEMO", "DEMO", "111111"), mt5Slot("FBS_LIVE", "LIVE", "222222")),
            providerProfiles = listOf(
                SavedBrokerAccountProfile("DERIV_OPTIONS", "V100001", "", LoginMode.DEMO),
                SavedBrokerAccountProfile("DERIV_CTRADER", "7001", "Deriv", LoginMode.LIVE, "8001"),
                SavedBrokerAccountProfile("CTRADER", "9001", "Fixture broker", LoginMode.DEMO, "9011"),
            ),
        )
        assertEquals(
            setOf("FBS_MT5", "DERIV_OPTIONS", "DERIV_CTRADER", "CTRADER"),
            saved.map { it.spec.id }.toSet(),
        )
        assertTrue(saved.any { it.profileKey == "FBS_LIVE" && it.mode == LoginMode.LIVE })
        assertTrue(saved.any { it.profileKey == "7001" && it.login == "8001" && it.server == "Deriv" })
        assertTrue(saved.any { it.profileKey == "V100001" && it.login == "V100001" && it.mode == LoginMode.DEMO })
    }

    @Test fun searchFiltersByBrandAndAliasAsTheOwnerTypes() {
        val rows = BrokerCatalog.rows()
        assertEquals(rows, BrokerCatalog.search(rows, "  "))
        assertTrue(BrokerCatalog.search(rows, "fbs").map { it.specId }.contains("FBS_MT5"))
        assertTrue(BrokerCatalog.search(rows, "hf markets").map { it.specId }.contains("HFM_MT5"))
        assertTrue(BrokerCatalog.search(rows, "deriv.com").map { it.specId }.contains("DERIV_MT5"))
        assertTrue(BrokerCatalog.search(rows, "zzzz-no-such-broker").isEmpty())
    }

    @Test fun cantFindYourBrokerCreatesAnUnverifiedManualProfile() {
        val profile = ManualBrokerProfile.create("  Some Broker Ltd  ")!!
        assertEquals("unverified broker", profile.status)
        assertEquals("Some Broker Ltd", profile.server)
        assertNull(ManualBrokerProfile.create("   "))
    }

    // ---- Login form rules ----
    @Test fun mt5LoginNeedsNumericLoginPasswordAndServer() {
        assertTrue(LoginRules.loginEnabled(mt5, goodForm))
        assertFalse(LoginRules.loginEnabled(mt5, goodForm.copy(login = "12ab")))
        assertFalse(LoginRules.loginEnabled(mt5, goodForm.copy(login = "")))
        assertFalse(LoginRules.loginEnabled(mt5, goodForm.copy(password = " ")))
        assertFalse(LoginRules.loginEnabled(mt5, goodForm.copy(server = "")))
    }

    @Test fun mt5LoginNeverBlockedByModeHintPastedSpacesOrSpecialCharacters() {
        val form = goodForm.copy(server = "Deriv-Demo-02")
        assertTrue(LoginRules.canSubmitLogin(mt5, form, mt5ModeHintChosen = false))
        assertTrue(LoginRules.canSubmitLogin(mt5, form))
        val pasted = form.copy(login = " 0012 3456 ", password = "  p@ss w0rd!#  ")
        assertTrue(LoginRules.loginEnabled(mt5, pasted))
        assertEquals("00123456", LoginRules.normalizeLogin(pasted.login))
        assertEquals("p@ss w0rd!#", LoginRules.normalizePassword(pasted.password))
    }

    @Test fun derivOptionsNeedsAppIdAndTokenAndCtraderUsesGrantAccess() {
        assertFalse(LoginRules.loginEnabled(derivOptions, LoginForm(appId = "1089")))
        assertTrue(LoginRules.loginEnabled(derivOptions, LoginForm(appId = "1089", token = "fixture-token")))
        assertTrue(LoginRules.loginEnabled(ctrader, LoginForm()))
    }

    @Test fun mt5AndProviderLoginExposeTradeOnlyAccess() {
        assertEquals(listOf(AccessType.TRADE), LoginRules.availableTypes(mt5))
        assertEquals(listOf(AccessType.TRADE), LoginRules.availableTypes(derivOptions))
        assertEquals("MASTER", AccessType.TRADE.wireValue)
        assertEquals(AccessType.TRADE, LoginForm().type)
    }

    @Test fun savePasswordIsOnlyDefaultOnWithASecureLockScreen() {
        assertEquals(SavePasswordPolicy(true, true, null), LoginRules.savePasswordPolicy(true))
        val off = LoginRules.savePasswordPolicy(false)
        assertFalse(off.defaultOn); assertFalse(off.enabled); assertTrue(off.reason!!.isNotBlank())
    }

    @Test fun serverModeIsOnlyAHintNeverAConfirmation() {
        assertEquals(ServerModeHint.DEMO_LIKELY, LoginRules.serverModeHint("Deriv-Demo"))
        assertEquals(ServerModeHint.UNKNOWN, LoginRules.serverModeHint("Deriv-Server"))
    }

    @Test fun legacyModeHintHelperCanBeChangedByOwner() {
        assertEquals(LoginMode.DEMO, LoginRules.modeForServer("Broker-Demo"))
        assertEquals(LoginMode.DEMO, LoginRules.modeForServer("Broker-Trial"))
        assertEquals(LoginMode.LIVE, LoginRules.modeForServer("Broker-Real"))
        assertEquals(LoginMode.LIVE, LoginRules.modeForServer(""))
        val live = LoginRules.withMode(goodForm, LoginMode.LIVE)
        assertEquals(AccessType.TRADE, live.type)
        assertEquals(AccessType.TRADE, LoginRules.withMode(live, LoginMode.LIVE).type)
        assertEquals(LoginMode.DEMO, LoginRules.withMode(live, LoginMode.DEMO).mode)
        assertEquals(AccessType.TRADE, LoginRules.withMode(live, LoginMode.DEMO).type)
    }

    @Test fun mt5LoginTypeRemainsTradeOnlyAcrossModesAndHostProfiles() {
        LoginMode.values().forEach { mode ->
            assertEquals(listOf(AccessType.TRADE), LoginRules.availableTypes(mt5, mode, HostProfile.EPHEMERAL))
            assertEquals(listOf(AccessType.TRADE), LoginRules.availableTypes(mt5, mode, HostProfile.PERSISTENT))
        }
        assertEquals(listOf(AccessType.TRADE), LoginRules.availableTypes(derivOptions, LoginMode.LIVE, HostProfile.PERSISTENT))
    }

    @Test fun ephemeralLiveMasterCredentialsCanBeSubmittedForAccountVerification() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.VERIFIED, accountMode = "LIVE")))
        val outcome = useCase(backend).connect(mt5, goodForm.copy(mode = LoginMode.LIVE, type = AccessType.TRADE))
        assertTrue(outcome is ConnectOutcome.Verified)
        assertEquals(1, backend.submitted)
    }

    @Test fun serverDropdownNeverGuessesAndEndsWithTypeServerName() {
        val options = ServerOptions.build(mt5, ownerHistory = listOf("Mine-Demo", ""), hostReported = listOf("Host-Demo", "Mine-Demo"))
        assertEquals(listOf("Mine-Demo", "Host-Demo"), options.filterIsInstance<ServerOption.Suggested>().map { it.value })
        assertEquals(ServerOption.TypeServerName, options.last())
        assertEquals(listOf<ServerOption>(ServerOption.TypeServerName), ServerOptions.build(mt5, emptyList(), emptyList()))
    }

    @Test fun formToStringNeverShowsSecrets() {
        val text = goodForm.copy(token = "fixture-token").toString()
        assertFalse(text.contains("fixture-secret")); assertFalse(text.contains("fixture-token")); assertFalse(text.contains("123456"))
    }

    // ---- Error mapping ----
    @Test fun everyContractFailureCodeHasAPlainSentence() {
        val codes = ConnectFailures.knownCodes
        assertTrue("at least one shared login failure code must be registered", codes.isNotEmpty())
        codes.forEach { code ->
            assertTrue(code, ConnectFailures.sentence(code).let { it.isNotBlank() && !it.contains("\\n") })
        }
        assertEquals(ConnectFailures.sentence("LOGIN_FAILED_UNCLASSIFIED"), ConnectFailures.sentence("SOMETHING_NEW"))
        assertTrue(ConnectFailures.sentence("WRONG_CREDENTIALS").startsWith("Broker says: Invalid password - Use the MT5 TRADING"))
        assertTrue(ConnectFailures.sentence("SERVER_NOT_FOUND").startsWith("Broker says: Server not found"))
        assertEquals("No internet. Check connection and DestinedFX will retry automatically.", ConnectFailures.sentence("NO_CONNECTION"))
    }

    @Test fun unexpectedTransportErrorsNeverExposeRawCodesOrRuntimeText() {
        val message = ConnectFailures.exceptionSentence(IllegalStateException("HTTP 500 NullPointerException"))
        assertTrue(message.contains("Codespace is reconnecting automatically"))
        listOf("500", "404", "TIMEOUT", "NULL", "EXCEPTION").forEach {
            assertFalse("Raw diagnostic $it must not reach the login UI.", message.contains(it, ignoreCase = true))
        }
        assertEquals(
            ConnectFailures.sentence("NO_CONNECTION"),
            ConnectFailures.exceptionSentence(java.net.UnknownHostException("offline")),
        )
    }

    // ---- Connect flow ----
    @Test fun successReportsStagesInOrderAndTheTerminalsOwnMode() = runBlocking {
        val stages = mutableListOf<ConnectStage>()
        val backend = FakeBackend(listOf(
            ConnectObservation(null), ConnectObservation(ConnectStage.HOST_QUEUED),
            ConnectObservation(ConnectStage.TERMINAL_LOGGING_IN), ConnectObservation(ConnectStage.HEARTBEAT),
            ConnectObservation(ConnectStage.VERIFIED, accountMode = "DEMO"),
        ))
        val outcome = useCase(backend).connect(mt5, goodForm) { stages += it }
        assertEquals(listOf(ConnectStage.SENT, ConnectStage.HOST_QUEUED, ConnectStage.TERMINAL_LOGGING_IN, ConnectStage.HEARTBEAT, ConnectStage.VERIFIED), stages)
        assertEquals(ConnectOutcome.Verified("DEMO", modeMismatch = false), outcome)
    }

    @Test fun queuedMt5LoginTimesOutWithCapacityMessageInsteadOfGenericLoginFailure() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.HOST_QUEUED)))
        val outcome = useCase(backend, timeoutMs = 3, clockStep = 1).connect(mt5, goodForm)
        assertEquals("HOST_CAPACITY_TIMEOUT", (outcome as ConnectOutcome.Failed).code)
        assertTrue(outcome.sentence.contains("The trading host is busy"))
        assertEquals(1, backend.submitted)
    }

    @Test fun managedMt5DefaultWaitCoversHostProvisioningAndTerminalAuthentication() {
        assertEquals(480_000L, ConnectUseCase.DEFAULT_TIMEOUT_MS)
    }

    @Test fun aDemoLookingServerThatTheTerminalReportsAsLiveIsFlaggedNotTrusted() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.VERIFIED, accountMode = "LIVE")))
        assertEquals(ConnectOutcome.Verified("LIVE", modeMismatch = true), useCase(backend).connect(mt5, goodForm))
    }

    @Test fun verifiedAccountScreenUsesDetailsFromTheVerifiedBackend() = runBlocking {
        val details = VerifiedAccountDetails(
            login = "123456",
            server = "Fixture-Demo",
            mode = "DEMO",
            currency = "USD",
            balance = 1_000.0,
            equity = 990.0,
            freeMargin = 900.0,
            marginLevel = 990.0,
            leverage = 100,
            retrievedAtMs = 10_000L,
        )
        val backend = FakeBackend(listOf(
            ConnectObservation(ConnectStage.VERIFIED, accountMode = "DEMO", account = details),
        ))
        val outcome = useCase(backend).connect(mt5, goodForm) as ConnectOutcome.Verified
        assertEquals("123456", outcome.account?.login)
        assertEquals("Fixture-Demo", outcome.account?.server)
        assertEquals(990.0, outcome.account?.equity)
    }

    @Test fun accountScreenFreshnessTurnsStaleAfterFifteenSecondsAndRejectsFutureEvidence() {
        val details = VerifiedAccountDetails(
            login = "123456",
            server = "Fixture-Demo",
            mode = "DEMO",
            currency = "USD",
            balance = 1_000.0,
            equity = 1_000.0,
            freeMargin = 1_000.0,
            marginLevel = 0.0,
            leverage = 100,
            retrievedAtMs = 10_000L,
        )
        assertTrue(details.isFreshAt(25_000L))
        assertFalse(details.isFreshAt(25_001L))
        assertFalse(details.isFreshAt(9_999L))
        assertFalse(details.copy(retrievedAtMs = 0L).isFreshAt(10_000L))
    }

    @Test fun refreshedAccountDataMustMatchLoginServerAndMode() {
        val verified = VerifiedAccountDetails(
            login = "123456",
            server = "Fixture-Demo",
            mode = "DEMO",
            currency = "USD",
            balance = 1_000.0,
            equity = 1_000.0,
            freeMargin = 900.0,
            marginLevel = 1_000.0,
            leverage = 100,
            retrievedAtMs = 10_000L,
        )
        assertTrue(matchesVerifiedAccountIdentity(verified, verified.copy(balance = 1_100.0)))
        assertFalse(matchesVerifiedAccountIdentity(verified, verified.copy(login = "654321")))
        assertFalse(matchesVerifiedAccountIdentity(verified, verified.copy(server = "Other-Server")))
        assertFalse(matchesVerifiedAccountIdentity(verified, verified.copy(mode = "LIVE")))
        assertFalse(matchesVerifiedAccountIdentity(null, verified))
    }

    @Test fun terminalModeMismatchIsComparedToSelectedModeAndReconnectUsesThatMode() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.VERIFIED, accountMode = "DEMO")))
        val liveForm = goodForm.copy(mode = LoginMode.LIVE, type = AccessType.TRADE, server = "Broker-Real")
        val outcome = useCase(backend).connect(mt5, liveForm)
        assertEquals(ConnectOutcome.Verified("DEMO", modeMismatch = true), outcome)
        assertEquals(LoginMode.DEMO, LoginRules.withMode(liveForm, LoginMode.DEMO).mode)
        assertEquals(AccessType.TRADE, LoginRules.withMode(liveForm, LoginMode.DEMO).type)
    }

    @Test fun mt5ModeMismatchRequiresFreshExactIdentityAndBrokerEvidence() {
        fun evidence(
            actualMode: String = "LIVE",
            actualLogin: String = "123456",
            actualServer: String = "Fixture-Demo",
            workerReady: Boolean = true,
            terminalOnline: Boolean = true,
            terminalConnected: Boolean = true,
            heartbeatFresh: Boolean = true,
            brokerIdentityVerified: Boolean = true,
        ) = hasVerifiedModeMismatchEvidence(
            requestedMode = "DEMO",
            actualMode = actualMode,
            requestedLogin = "123456",
            actualLogin = actualLogin,
            requestedServer = "Fixture-Demo",
            actualServer = actualServer,
            workerReady = workerReady,
            terminalOnline = terminalOnline,
            terminalConnected = terminalConnected,
            heartbeatFresh = heartbeatFresh,
            brokerIdentityVerified = brokerIdentityVerified,
        )
        assertTrue(evidence())
        assertFalse(evidence(actualMode = "DEMO"))
        assertFalse(evidence(actualMode = "UNKNOWN"))
        assertFalse(evidence(actualLogin = "654321"))
        assertFalse(evidence(actualServer = "Other-Server"))
        assertFalse(evidence(workerReady = false))
        assertFalse(evidence(terminalOnline = false))
        assertFalse(evidence(terminalConnected = false))
        assertFalse(evidence(heartbeatFresh = false))
        assertFalse(evidence(brokerIdentityVerified = false))
    }

    @Test fun injectedProviderFixtureUsesTheSharedConnectAndAccountPickerContract() = runBlocking {
        // FIXTURE transport: this validates app orchestration only, not a provider login.
        val seenSpecs = mutableListOf<String>()
        val backend = ProviderConnectBackend(ProviderLoginVerifier { spec, form ->
            seenSpecs += "${spec.id}:${form.mode.name}"
            if (spec.id == "CTRADER" && form.accountId == null) {
                ConnectObservation(
                    stage = null,
                    accountChoices = listOf(LoginAccountChoice("fixture-42", "Fixture broker · ••••0042", LoginMode.LIVE)),
                )
            } else {
                ConnectObservation(ConnectStage.VERIFIED, accountMode = form.mode.name)
            }
        })
        val selectionStages = mutableListOf<ConnectStage>()
        val choices = ConnectUseCase(backend).connect(ctrader, LoginForm(mode = LoginMode.LIVE)) {
            selectionStages += it
        }
        assertEquals(
            ConnectOutcome.SelectAccount(
                listOf(LoginAccountChoice("fixture-42", "Fixture broker · ••••0042", LoginMode.LIVE)),
            ),
            choices,
        )
        assertEquals(listOf(ConnectStage.SENT), selectionStages)
        val verifiedStages = mutableListOf<ConnectStage>()
        val verified = ConnectUseCase(backend).connect(
            ctrader,
            LoginForm(mode = LoginMode.LIVE, accountId = "fixture-42"),
        ) { verifiedStages += it }
        assertEquals(ConnectOutcome.Verified("LIVE", modeMismatch = false), verified)
        assertEquals(listOf(ConnectStage.SENT, ConnectStage.VERIFIED), verifiedStages)

        val deriv = ProviderConnectBackend(ProviderLoginVerifier { spec, form ->
            seenSpecs += "${spec.id}:${form.mode.name}"
            ConnectObservation(ConnectStage.VERIFIED, accountMode = "DEMO")
        })
        val derivOutcome = ConnectUseCase(deriv).connect(
            derivOptions,
            LoginForm(mode = LoginMode.LIVE, appId = "fixture-app", token = "fixture-token"),
        )
        assertEquals(ConnectOutcome.Verified("DEMO", modeMismatch = true), derivOutcome)
        val waiting = ConnectUseCase(
            ProviderConnectBackend(ProviderLoginVerifier { _, _ ->
                throw ConnectSubmissionFailure("WAITING_FOR_SPOTWARE_APPROVAL")
            }),
        ).connect(ctrader, LoginForm())
        assertEquals(
            ConnectOutcome.Failed("WAITING_FOR_SPOTWARE_APPROVAL", "WAITING FOR SPOTWARE APPROVAL"),
            waiting,
        )
        assertTrue(seenSpecs.containsAll(listOf("CTRADER:LIVE", "DERIV_OPTIONS:LIVE")))
    }

    @Test fun everyRequestedBrokerPathAndModeUsesTheSharedFixtureConnectContract() = runBlocking {
        // FIXTURE only: exercises the common app contract, not external provider authentication.
        val paths = listOf(
            "DERIV_OPTIONS", "DERIV_CTRADER", "CTRADER",
            "FBS_MT5", "EXNESS_MT5", "HFM_MT5", "DERIV_MT5",
        ).map { BrokerLoginSpecs.byId(it)!! }

        for (spec in paths) {
            for (mode in LoginMode.values()) {
                val form = when (spec.connector) {
                    com.example.data.broker.LoginConnector.MT5_TERMINAL -> LoginForm(
                        type = AccessType.TRADE,
                        mode = mode,
                        login = "123456",
                        password = "fixture-secret",
                        server = "Fixture-${mode.name}",
                    )
                    com.example.data.broker.LoginConnector.DERIV_OPTIONS -> LoginForm(
                        mode = mode,
                        appId = "fixture-app",
                        token = "fixture-token",
                    )
                    com.example.data.broker.LoginConnector.CTRADER -> LoginForm(mode = mode)
                }
                val backend = ProviderConnectBackend(ProviderLoginVerifier { _, submitted ->
                    if (spec.connector == com.example.data.broker.LoginConnector.CTRADER && submitted.accountId == null) {
                        ConnectObservation(
                            stage = null,
                            accountChoices = listOf(LoginAccountChoice("fixture-account", "Fixture broker · ••••1234", mode)),
                        )
                    } else {
                        ConnectObservation(ConnectStage.VERIFIED, accountMode = submitted.mode.name)
                    }
                })
                val outcome = ConnectUseCase(backend).connect(spec, form)
                val verified = if (spec.connector == com.example.data.broker.LoginConnector.CTRADER) {
                    assertEquals(ConnectOutcome.SelectAccount(
                        listOf(LoginAccountChoice("fixture-account", "Fixture broker · ••••1234", mode)),
                    ), outcome)
                    ConnectUseCase(backend).connect(spec, form.copy(accountId = "fixture-account"))
                } else outcome
                assertEquals("${spec.id}:${mode.name}", ConnectOutcome.Verified(mode.name, false), verified)
            }
        }
    }

    @Test fun verifiedWithoutATerminalModeIsNeverAccepted() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.VERIFIED, accountMode = null)))
        val outcome = useCase(backend).connect(mt5, goodForm)
        assertTrue(outcome is ConnectOutcome.Failed)
    }

    @Test fun stagesNeverGoBackwards() = runBlocking {
        val stages = mutableListOf<ConnectStage>()
        val backend = FakeBackend(listOf(
            ConnectObservation(ConnectStage.HEARTBEAT), ConnectObservation(ConnectStage.TERMINAL_LOGGING_IN),
            ConnectObservation(ConnectStage.VERIFIED, accountMode = "DEMO"),
        ))
        useCase(backend).connect(mt5, goodForm) { stages += it }
        assertEquals(listOf(ConnectStage.SENT, ConnectStage.HEARTBEAT, ConnectStage.VERIFIED), stages)
    }

    @Test fun exactMt5JournalErrorCodeAndBrokerWordingReachLoginOutcome() = runBlocking {
        val passwordFailure = FakeBackend(listOf(
            ConnectObservation(
                stage = null,
                failureCode = "WRONG_CREDENTIALS",
                failureMessage = "Invalid password",
            ),
        ))
        val passwordOutcome = useCase(passwordFailure).connect(mt5, goodForm) as ConnectOutcome.Failed
        assertEquals("WRONG_CREDENTIALS", passwordOutcome.code)
        assertEquals(
            ConnectFailures.sentence("WRONG_CREDENTIALS") + " (Broker reply: Invalid password)",
            passwordOutcome.sentence,
        )

        val serverFailure = FakeBackend(listOf(
            ConnectObservation(
                stage = null,
                failureCode = "SERVER_NOT_FOUND",
                failureMessage = "Server not found",
            ),
        ))
        val serverOutcome = useCase(serverFailure).connect(mt5, goodForm) as ConnectOutcome.Failed
        assertEquals(
            ConnectFailures.sentence("SERVER_NOT_FOUND") + " (Broker reply: Server not found)",
            serverOutcome.sentence,
        )
    }

    @Test fun hostFailureCodeBecomesOnePlainSentence() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(ConnectStage.TERMINAL_LOGGING_IN), ConnectObservation(null, failureCode = "WRONG_CREDENTIALS")))
        val outcome = useCase(backend).connect(mt5, goodForm) as ConnectOutcome.Failed
        assertEquals("WRONG_CREDENTIALS", outcome.code)
        assertEquals(ConnectFailures.sentence("WRONG_CREDENTIALS"), outcome.sentence)
    }

    @Test fun incompleteFormIsRejectedBeforeAnythingIsSent() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(null)))
        val outcome = useCase(backend).connect(mt5, goodForm.copy(password = ""))
        assertEquals("FORM_INCOMPLETE", (outcome as ConnectOutcome.Failed).code)
        assertEquals(0, backend.submitted)
    }

    @Test fun silenceEndsInATimeoutNotInAFakeSuccess() = runBlocking {
        val backend = FakeBackend(listOf(ConnectObservation(null)))
        val outcome = useCase(backend, timeoutMs = 10, clockStep = 5).connect(mt5, goodForm)
        assertEquals("CONNECT_TIMEOUT", (outcome as ConnectOutcome.Failed).code)
    }

    @Test fun gatewayFailuresKeepTheirOwnCodes() = runBlocking {
        val backend = FakeBackend(emptyList(), failSubmit = BridgeGatewayException(BridgeGatewayFailure.BRIDGE_NEEDS_BROWSER_APPROVAL))
        val outcome = useCase(backend).connect(mt5, goodForm) as ConnectOutcome.Failed
        assertEquals("BRIDGE_NEEDS_BROWSER_APPROVAL", outcome.code)
    }

    @Test fun unexpectedExceptionsAreUnclassifiedAndDoNotLeakTheirMessage() = runBlocking {
        val backend = FakeBackend(emptyList(), failSubmit = IllegalStateException("secret fixture-secret leaked"))
        val outcome = useCase(backend).connect(mt5, goodForm) as ConnectOutcome.Failed
        assertEquals("LOGIN_FAILED_UNCLASSIFIED", outcome.code)
        assertFalse(outcome.toString().contains("fixture-secret"))
    }

    @Test fun cancellationPropagatesSoTheCancelButtonStopsTheFlow() {
        val backend = FakeBackend(emptyList(), failSubmit = CancellationException("cancel pressed"))
        try { runBlocking { useCase(backend).connect(mt5, goodForm) }; fail("cancellation must propagate") }
        catch (_: CancellationException) { }
    }
}

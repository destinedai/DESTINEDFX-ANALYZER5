package com.example

import com.example.data.broker.BrokerLoginSpecs
import com.example.data.broker.HostProfile
import com.example.data.broker.LoginMode
import com.example.data.trade.MT5ManagedAccountGateway
import com.example.data.trade.MT5ManagedAccountLogin
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.bot.AccessType
import com.example.ui.bot.LoginForm
import com.example.ui.bot.MT5BridgeConnectBackend
import com.example.ui.bot.ConnectSubmissionFailure
import com.example.ui.bot.ConnectStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MT5BridgeConnectBackendTest {
    private class FakeGateway(
        var configuredHostProfile: HostProfile = HostProfile.EPHEMERAL,
    ) : MT5ManagedAccountGateway {
        var submitted: MT5ManagedAccountLogin? = null
        var hostProfileCalls = 0
        var stateCalls = 0
        var pairingAvailable = false
        var currentSnapshot: MT5RemoteBridgeClient.Snapshot = snapshot()

        override fun hasPairing(): Boolean = pairingAvailable

        override suspend fun registerManagedAccount(login: MT5ManagedAccountLogin): MT5RemoteBridgeClient.Snapshot {
            submitted = login
            return snapshot()
        }

        override suspend fun hostProfile(): HostProfile {
            hostProfileCalls++
            return configuredHostProfile
        }

        override suspend fun state(): MT5RemoteBridgeClient.Snapshot {
            stateCalls++
            return currentSnapshot
        }
    }

    @Test
    fun brokerCredentialsAreNotSubmittedUntilCodespaceWakeCompletes() = runBlocking {
        val gateway = FakeGateway()
        val wakeStarted = CompletableDeferred<Unit>()
        val allowWakeToFinish = CompletableDeferred<Unit>()
        val wakeFinished = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val backend = MT5BridgeConnectBackend(
            gateway,
            managementHealthCheck = { events += "MANAGEMENT_HEALTH" },
            wakeHost = {
                wakeStarted.complete(Unit)
                allowWakeToFinish.await()
                wakeFinished.complete(Unit)
            },
        )
        val spec = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        val form = LoginForm(
            type = AccessType.TRADE, mode = LoginMode.DEMO, login = "123456",
            password = "fixture-broker-password", server = "Fixture-Demo",
        )

        val preflight = async { backend.preflight(spec, form) }
        wakeStarted.await()
        assertNull("Broker credentials must remain unsent during Codespaces wake.", gateway.submitted)
        assertTrue(!preflight.isCompleted)

        allowWakeToFinish.complete(Unit)
        assertNull(preflight.await())
        assertTrue(wakeFinished.isCompleted)
        assertEquals(listOf("MANAGEMENT_HEALTH"), events)

        backend.submit(spec, form)
        assertEquals("123456", gateway.submitted?.login)
    }

    @Test
    fun firstPairingForAllFourMt5BrandsForwardsOneTimeBootstrapWithoutLoggingIt() = runBlocking {
        listOf("FBS", "EXNESS", "HFM", "DERIV").forEach { brand ->
            val gateway = FakeGateway()
            val backend = MT5BridgeConnectBackend(gateway, wakeHost = { reportStage ->
            reportStage(ConnectStage.ENGINE_READY)
        })
            val spec = requireNotNull(BrokerLoginSpecs.byId("${brand}_MT5"))
            val form = LoginForm(
                type = AccessType.TRADE,
                mode = LoginMode.DEMO,
                login = "123456",
                password = "fixture-broker-password",
                ownerBootstrapCode = "fixture-one-time-bootstrap",
                server = "Fixture-Demo",
            )

            assertNull(backend.preflight(spec, form))
            backend.submit(spec, form)

            assertEquals(brand, gateway.submitted?.brokerBrand)
            assertEquals("DEMO", gateway.submitted?.accountMode)
            assertEquals("fixture-one-time-bootstrap", gateway.submitted?.ownerBootstrapCode)
            assertEquals("123456", gateway.submitted?.login)
            assertEquals("Fixture-Demo", gateway.submitted?.server)
            assertTrue(form.toString().contains("secrets=<redacted>"))
            assertTrue(!form.toString().contains("fixture-one-time-bootstrap"))
            assertTrue(gateway.submitted.toString().contains("<redacted>"))
            assertTrue(!gateway.submitted.toString().contains("fixture-broker-password"))
        }
    }

    @Test
    fun retryResumesSameQueuedBrokerAccountWithoutResubmittingCredentials() = runBlocking {
        val gateway = FakeGateway()
        gateway.pairingAvailable = true
        gateway.currentSnapshot = snapshot().copy(
            workerStatus = "QUEUED",
            raw = JSONObject().put("managed_execution", JSONObject()
                .put("broker_brand", "FBS")
                .put("account_mode", "DEMO")
                .put("access_type", "MASTER")
                .put("requested_login", "123456")
                .put("requested_server", "Fixture-Demo")),
        )
        val backend = MT5BridgeConnectBackend(gateway, wakeHost = { reportStage ->
            reportStage(ConnectStage.ENGINE_READY)
        })
        val spec = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        val form = LoginForm(
            type = AccessType.TRADE, mode = LoginMode.DEMO, login = "123456",
            password = "fixture-broker-password", server = "Fixture-Demo",
        )

        backend.submit(spec, form)

        assertNull(gateway.submitted)
        assertEquals(1, gateway.stateCalls)
    }

    @Test
    fun retryCannotReplaceAnotherActiveAccountInTheSameBrokerPairing() = runBlocking {
        val gateway = FakeGateway()
        gateway.pairingAvailable = true
        gateway.currentSnapshot = snapshot().copy(
            workerStatus = "AUTHENTICATING",
            raw = JSONObject().put("managed_execution", JSONObject()
                .put("broker_brand", "FBS")
                .put("account_mode", "DEMO")
                .put("access_type", "MASTER")
                .put("requested_login", "654321")
                .put("requested_server", "Fixture-Demo")),
        )
        val backend = MT5BridgeConnectBackend(gateway, wakeHost = { reportStage ->
            reportStage(ConnectStage.ENGINE_READY)
        })
        val spec = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        val form = LoginForm(
            type = AccessType.TRADE, mode = LoginMode.DEMO, login = "123456",
            password = "fixture-broker-password", server = "Fixture-Demo",
        )

        try {
            backend.submit(spec, form)
            throw AssertionError("A different active broker account must not be overwritten.")
        } catch (failure: ConnectSubmissionFailure) {
            assertEquals("PAIRING_TERMINAL_ALREADY_ACTIVE", failure.code)
        }
        assertNull(gateway.submitted)
    }

    @Test
    fun liveTradeCredentialsCanBeSubmittedOnEphemeralHostForReadOnlyVerification() = runBlocking {
        val gateway = FakeGateway(HostProfile.EPHEMERAL)
        val backend = MT5BridgeConnectBackend(gateway, wakeHost = { reportStage ->
            reportStage(ConnectStage.ENGINE_READY)
        })
        val spec = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        val form = LoginForm(
            type = AccessType.TRADE,
            mode = LoginMode.LIVE,
            login = "123456",
            password = "fixture-broker-password",
            server = "Fixture-Live",
        )

        assertNull(backend.preflight(spec, form))
        backend.submit(spec, form)
        assertEquals(0, gateway.hostProfileCalls)
        assertEquals(0, gateway.stateCalls)
        assertEquals("LIVE", gateway.submitted?.accountMode)
        assertEquals("MASTER", gateway.submitted?.accessType)
        assertEquals("123456", gateway.submitted?.login)
    }


    @Test
    fun hostWakeFailureReturnsSafePreflightResultWithoutSubmittingBrokerCredentials() = runBlocking {
        val gateway = FakeGateway()
        val backend = MT5BridgeConnectBackend(
            client = gateway,
            managementHealthCheck = {},
            wakeHost = { throw IllegalStateException("fixture wake failed") },
        )
        val spec = requireNotNull(BrokerLoginSpecs.byId("FBS_MT5"))
        val form = LoginForm(
            type = AccessType.TRADE,
            mode = LoginMode.DEMO,
            login = "123456",
            password = "fixture-broker-password",
            server = "Fixture-Demo",
        )

        val rejection = backend.preflight(spec, form).orEmpty()
        assertEquals("HOST_WAKE_FAILED", rejection.substringBefore('|'))
        org.junit.Assert.assertTrue(rejection.contains("fixture wake failed"))
        org.junit.Assert.assertFalse(rejection.contains("fixture-broker-password"))
        assertNull("A failed wake must never forward broker credentials.", gateway.submitted)
    }

    companion object {
        private fun snapshot() = MT5RemoteBridgeClient.Snapshot(
            managedState = "QUEUED",
            accessType = "MASTER",
            profileMode = "DEMO",
            connected = false,
            terminalOnline = false,
            heartbeatFresh = false,
            state = "OFFLINE",
            account = "",
            actualLogin = "",
            actualServer = "",
            actualAccountMode = "",
            liveAuthorized = false,
            tradeAllowed = false,
            terminalConnected = false,
            accountVerified = false,
            brokerIdentityVerified = false,
            currency = "",
            balance = null,
            equity = null,
            margin = null,
            freeMargin = null,
            marginLevel = null,
            leverage = null,
            positions = null,
            activeOrders = null,
            closedDeals = null,
            snapshotsValid = false,
            lastSignal = null,
            newsVerdict = null,
            raw = JSONObject(),
        )
    }

    private class VirtualClock {
        var now = 0L
        val sleeps = mutableListOf<Long>()
    }

    private fun wakeForm() = LoginForm(
        type = AccessType.TRADE,
        mode = LoginMode.DEMO,
        login = "40112233",
        password = "wake-test-broker-password",
        server = "Deriv-Demo",
    )

    @Test
    fun sleepingHostWakesAfterThreeFailedChecksAndLoginProceeds() = runBlocking {
        val gateway = FakeGateway()
        val clock = VirtualClock()
        var wakeCalls = 0
        var probes = 0
        val progress = mutableListOf<String>()
        val backend = MT5BridgeConnectBackend(gateway, wakeHost = { _ ->
            com.example.ui.bot.HostWakePolicy.awaitHost(
                hostUrl = { MT5RemoteBridgeClient.RENDER_SUPPORT_DEFAULT_ORIGIN },
                wake = { wakeCalls++ },
                probe = {
                    probes++
                    if (probes <= 3) throw java.net.SocketTimeoutException("host asleep")
                },
                describeError = MT5RemoteBridgeClient::describeHostError,
                onProgress = { s, attempt -> progress += "WAKING · ${s}s #$attempt" },
                nowMs = { clock.now },
                sleep = { clock.sleeps += it; clock.now += it },
            )
        })
        val spec = requireNotNull(BrokerLoginSpecs.byId("DERIV_MT5"))
        val form = wakeForm()

        assertNull(backend.preflight(spec, form))
        backend.submit(spec, form)

        assertEquals(4, probes)
        assertEquals(1, wakeCalls)
        assertEquals(listOf(5_000L, 5_000L, 5_000L), clock.sleeps)
        assertEquals("WAKING · 15s #4", progress.last())
        assertEquals("40112233", gateway.submitted?.login)
        assertEquals("wake-test-broker-password", gateway.submitted?.password)
        assertTrue(progress.none { it.contains("wake-test-broker-password") })
    }

    @Test
    fun hostDownForFullWakeBudgetReportsUrlErrorAndFixTriedWithoutPassword() = runBlocking {
        val gateway = FakeGateway()
        val clock = VirtualClock()
        var wakeCalls = 0
        val backend = MT5BridgeConnectBackend(gateway, wakeHost = { _ ->
            com.example.ui.bot.HostWakePolicy.awaitHost(
                hostUrl = { MT5RemoteBridgeClient.RENDER_SUPPORT_DEFAULT_ORIGIN },
                wake = { wakeCalls++ },
                probe = { throw java.net.SocketTimeoutException("no answer") },
                describeError = MT5RemoteBridgeClient::describeHostError,
                nowMs = { clock.now },
                sleep = { clock.now += it },
            )
        })
        val spec = requireNotNull(BrokerLoginSpecs.byId("DERIV_MT5"))

        val result = requireNotNull(backend.preflight(spec, wakeForm()))

        assertTrue(result, result.startsWith("HOST_WAKE_FAILED|"))
        assertTrue(result, result.contains("Host URL = https://destinedfx-managed-bridge.onrender.com"))
        assertTrue(result, result.contains("Error = timeout"))
        assertTrue(result, result.contains("Fix tried = wake / retry / re-wake"))
        val budgetSeconds = com.example.ui.bot.HostWakePolicy.BUDGET_MS / 1000L
        val attemptCount = com.example.ui.bot.HostWakePolicy.MAX_ATTEMPTS
        val intervalSeconds = com.example.ui.bot.HostWakePolicy.INTERVAL_MS / 1000L
        assertTrue(result, result.contains("Waited = ${budgetSeconds - intervalSeconds}s over $attemptCount checks"))
        assertTrue(result, !result.contains("wake-test-broker-password"))
        assertEquals(9, wakeCalls)
        assertNull(gateway.submitted)
        assertTrue(clock.now <= com.example.ui.bot.HostWakePolicy.BUDGET_MS)
    }
}

package com.example

import com.example.data.broker.AccountMode
import com.example.data.broker.ConnectorEvidence
import com.example.data.broker.ConnectorKind
import com.example.data.broker.ConnectorVerification
import com.example.data.broker.ModeAccountIdentity
import com.example.data.broker.ModeArmingPolicy
import com.example.data.broker.ModeDemoAcceptance
import com.example.data.broker.ModePath
import com.example.data.broker.ModeReadOnlyVerification
import com.example.data.broker.UniversalConnectorCapabilities
import com.example.data.broker.UniversalConnectorDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalConnectorDispatcherTest {
    private fun path(kind: ConnectorKind) = when (kind) {
        ConnectorKind.DERIV_OPTIONS -> ModePath.DERIV_OPTIONS
        ConnectorKind.CTRADER_ACCOUNT -> ModePath.CTRADER_ACCOUNT
        ConnectorKind.FBS_MT5 -> ModePath.FBS_MT5
        ConnectorKind.EXNESS_MT5 -> ModePath.EXNESS_MT5
        ConnectorKind.HFM_MT5 -> ModePath.HFM_MT5
        ConnectorKind.DERIV_MT5 -> ModePath.DERIV_MT5
    }

    private fun fixture(kind: ConnectorKind): ConnectorVerification {
        val broker = when (kind) {
            ConnectorKind.FBS_MT5 -> "FBS"
            ConnectorKind.EXNESS_MT5 -> "EXNESS"
            ConnectorKind.HFM_MT5 -> "HFM"
            ConnectorKind.DERIV_MT5, ConnectorKind.DERIV_OPTIONS -> "DERIV"
            ConnectorKind.CTRADER_ACCOUNT -> "FixtureBroker"
        }
        val identity = ModeAccountIdentity(
            path(kind), broker, "fixture-account-" + kind.name,
            if (kind.name.endsWith("MT5")) "Fixture-Demo-Server" else "",
            AccountMode.DEMO, "fixture-generation-" + kind.name
        )
        val now = System.currentTimeMillis()
        return ConnectorVerification(
            kind = kind,
            evidence = ConnectorEvidence(
                authenticatedSession = true, freshAccountData = true, accountIdentityMatched = true,
                freshQuote = true, terminalIdentityMatched = true, exactLogin = true,
                exactServer = true, exactCompany = true, exactAccountMode = true
            ),
            detail = "Fixture transport evidence only",
            identity = identity,
            readOnlyVerification = ModeReadOnlyVerification(identity, now, true, true, true, true, true),
            demoAcceptance = ModeDemoAcceptance(identity, now, "a".repeat(64)),
            currentDemoCredentialGeneration = identity.credentialGeneration
        )
    }

    @Test
    fun everyProviderUsesItsOwnConnectorAndTheSharedModePolicy() = runBlocking {
        val calls = mutableListOf<ConnectorKind>()
        val dispatcher = UniversalConnectorDispatcher(ConnectorKind.values().associateWith { kind ->
            suspend { calls += kind; fixture(kind) }
        }, ModeArmingPolicy())

        ConnectorKind.values().forEach { kind ->
            assertTrue(dispatcher.connectAndVerify(kind).isSuccess)
        }
        assertEquals(ConnectorKind.values().toSet(), calls.toSet())
        assertEquals(ConnectorKind.values().size, calls.size)
    }

    @Test
    fun missingQuoteOrTerminalEvidenceCannotBecomeConnected() {
        val dispatcher = UniversalConnectorDispatcher(emptyMap(), ModeArmingPolicy())
        val ctrader = fixture(ConnectorKind.CTRADER_ACCOUNT).copy(
            evidence = ConnectorEvidence(true, true, true, freshQuote = false)
        )
        val mt5 = fixture(ConnectorKind.FBS_MT5).copy(
            evidence = ConnectorEvidence(true, true, false, freshQuote = true)
        )
        assertFalse(dispatcher.validateVerification(ConnectorKind.CTRADER_ACCOUNT, ctrader).isSuccess)
        assertFalse(dispatcher.validateVerification(ConnectorKind.FBS_MT5, mt5).isSuccess)
    }

    @Test
    fun exactPathIdentityAndDemoAcceptanceMustMatch() {
        val policy = ModeArmingPolicy()
        val dispatcher = UniversalConnectorDispatcher(emptyMap(), policy)
        val good = fixture(ConnectorKind.DERIV_OPTIONS)
        assertTrue(dispatcher.validateVerification(ConnectorKind.DERIV_OPTIONS, good).isSuccess)
        assertFalse(dispatcher.validateVerification(
            ConnectorKind.FBS_MT5, good.copy(kind = ConnectorKind.FBS_MT5)
        ).isSuccess)
        assertFalse(dispatcher.validateVerification(
            ConnectorKind.DERIV_OPTIONS,
            good.copy(demoAcceptance = null)
        ).isSuccess)
    }

    @Test
    fun connectedRequiresFreshReadOnlyEvidenceForTheExactIdentity() {
        val dispatcher = UniversalConnectorDispatcher(emptyMap(), ModeArmingPolicy())
        val good = fixture(ConnectorKind.FBS_MT5)
        assertTrue(dispatcher.validateVerification(ConnectorKind.FBS_MT5, good).isSuccess)
        assertFalse(dispatcher.validateVerification(
            ConnectorKind.FBS_MT5,
            good.copy(readOnlyVerification = good.readOnlyVerification!!.copy(
                identity = good.identity!!.copy(accountId = "another-account")
            ))
        ).isSuccess)
        assertFalse(dispatcher.validateVerification(
            ConnectorKind.FBS_MT5,
            good.copy(readOnlyVerification = good.readOnlyVerification!!.copy(checkedAtMs = 1L))
        ).isSuccess)
    }

    @Test
    fun realMt5ConnectionOnEphemeralHostIsReadOnlyAndNeverGrantsLiveTrading() {
        val policy = ModeArmingPolicy()
        val dispatcher = UniversalConnectorDispatcher(emptyMap(), policy)
        val demo = fixture(ConnectorKind.FBS_MT5)
        val liveIdentity = demo.identity!!.copy(mode = AccountMode.LIVE, credentialGeneration = "live-generation")
        val verification = ModeReadOnlyVerification(
            liveIdentity, System.currentTimeMillis(), true, true, true, true, true
        )
        val live = demo.copy(
            identity = liveIdentity,
            hostProfile = com.example.data.broker.HostProfile.EPHEMERAL,
            readOnlyVerification = verification,
            demoAcceptance = null,
            currentDemoCredentialGeneration = ""
        )

        // Account verification is read-only; it does not create or imply a LIVE authorization lease.
        assertTrue(dispatcher.validateVerification(ConnectorKind.FBS_MT5, live).isSuccess)
        assertEquals(0, policy.activeLeaseCount())

        val armAttempt = policy.armLive(com.example.data.broker.LiveArmRequest(
            identity = liveIdentity,
            demoAcceptance = null,
            currentDemoCredentialGeneration = "",
            liveVerification = verification,
            typedConfirmation = "CONFIRM REAL TRADE",
            ownerReauthenticated = false,
            firstMinimumSizeVerified = false,
            dailyRiskClear = true,
            riskCapsClear = true,
            hostProfile = com.example.data.broker.HostProfile.EPHEMERAL
        ))
        assertFalse(armAttempt.isSuccess)
        assertEquals("LIVE_REQUIRES_PERSISTENT_HOST", armAttempt.exceptionOrNull()?.message)
        assertFalse(policy.liveDecision(
            liveIdentity,
            hostProfile = com.example.data.broker.HostProfile.EPHEMERAL
        ).allowed)
        assertEquals(0, policy.activeLeaseCount())
    }

    @Test
    fun liveAuthorizationIsSeparateFromConnectionAndRequiresPersistentHostRiskAndConfirmation() {
        val policy = ModeArmingPolicy()
        val demo = fixture(ConnectorKind.FBS_MT5)
        val liveIdentity = demo.identity!!.copy(mode = AccountMode.LIVE, credentialGeneration = "live-generation")
        val verification = ModeReadOnlyVerification(
            liveIdentity, System.currentTimeMillis(), true, true, true, true, true
        )

        fun request(
            hostProfile: com.example.data.broker.HostProfile = com.example.data.broker.HostProfile.PERSISTENT,
            confirmation: String = "CONFIRM REAL TRADE",
            dailyRiskClear: Boolean = true,
            riskCapsClear: Boolean = true
        ) = com.example.data.broker.LiveArmRequest(
            identity = liveIdentity,
            demoAcceptance = null,
            currentDemoCredentialGeneration = "",
            liveVerification = verification,
            typedConfirmation = confirmation,
            ownerReauthenticated = false,
            firstMinimumSizeVerified = false,
            dailyRiskClear = dailyRiskClear,
            riskCapsClear = riskCapsClear,
            hostProfile = hostProfile
        )

        val dailyRiskBlocked = policy.armLive(request(dailyRiskClear = false))
        assertFalse(dailyRiskBlocked.isSuccess)
        assertEquals("DAILY_LOSS_LOCK_OR_RISK_DATA_BLOCKED", dailyRiskBlocked.exceptionOrNull()?.message)

        val riskCapsUnverified = policy.armLive(request(riskCapsClear = false))
        assertFalse(riskCapsUnverified.isSuccess)
        assertEquals("RISK_CAPS_NOT_VERIFIED", riskCapsUnverified.exceptionOrNull()?.message)

        val wrongConfirmation = policy.armLive(request(confirmation = "YES"))
        assertFalse(wrongConfirmation.isSuccess)
        assertEquals("REAL_TRADE_CONFIRMATION_REQUIRED", wrongConfirmation.exceptionOrNull()?.message)

        val ephemeralAttempt = policy.armLive(request(
            hostProfile = com.example.data.broker.HostProfile.EPHEMERAL
        ))
        assertFalse(ephemeralAttempt.isSuccess)
        assertEquals("LIVE_REQUIRES_PERSISTENT_HOST", ephemeralAttempt.exceptionOrNull()?.message)
        assertEquals(0, policy.activeLeaseCount())

        val lease = policy.armLive(request()).getOrThrow()
        assertEquals(900L * 1000L, lease.expiresAtMs - lease.armedAtMs)
        assertTrue(policy.liveDecision(
            liveIdentity,
            hostProfile = com.example.data.broker.HostProfile.PERSISTENT
        ).allowed)

        // Losing the persistent-host condition revokes the process-local lease.
        assertFalse(policy.liveDecision(
            liveIdentity,
            hostProfile = com.example.data.broker.HostProfile.EPHEMERAL
        ).allowed)
        assertEquals(0, policy.activeLeaseCount())
    }

    @Test
    fun capabilityRowsAreExplicitAndManualOnlyForMt5Fallbacks() {
        val rows = UniversalConnectorCapabilities.rows
        assertEquals(6, rows.size)
        assertFalse(rows.first { it.kind == ConnectorKind.CTRADER_ACCOUNT }.manualSignalsAvailable)
        assertTrue(rows.filter { it.kind.name.endsWith("MT5") }.all { it.manualSignalsAvailable && it.automatedOnOwnerHost })
    }
}

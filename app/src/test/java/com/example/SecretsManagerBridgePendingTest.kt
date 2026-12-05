package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.security.SecretsManager
import com.destinedfx.core.security.CrashLogManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SecretsManagerBridgePendingTest {
    /**
     * Test-only SharedPreferences adapter whose reads delegate to a fixture and whose writes
     * deliberately fail at commit. Production storage remains EncryptedSharedPreferences.
     */
    private class CommitFailingSharedPreferences(
        private val delegate: android.content.SharedPreferences,
    ) : android.content.SharedPreferences by delegate {
        override fun edit(): android.content.SharedPreferences.Editor =
            object : android.content.SharedPreferences.Editor {
                override fun putString(key: String, value: String?) = this
                override fun putStringSet(key: String, values: Set<String>?) = this
                override fun putInt(key: String, value: Int) = this
                override fun putLong(key: String, value: Long) = this
                override fun putFloat(key: String, value: Float) = this
                override fun putBoolean(key: String, value: Boolean) = this
                override fun remove(key: String) = this
                override fun clear() = this
                override fun commit(): Boolean = false
                override fun apply() {}
            }
    }
    @Test fun botConfigurationPersistsSeparatelyFromAnalyzerStrategy() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        manager.saveSelectedStrategy("ict-silver-bullet")
        manager.saveBotSymbol("R_100")
        manager.saveBotStrategy("smc-confluence-1.0.0")
        manager.saveBotTimeframe("H1")
        assertTrue(manager.saveBotRiskPercent(0.5))
        assertFalse(manager.saveBotRiskPercent(1.01))

        val restored = SecretsManager(ApplicationProvider.getApplicationContext())
        assertEquals("ict-silver-bullet", manager.getSelectedStrategy())
        assertEquals("R_100", restored.getBotSymbol())
        assertEquals("smc-confluence-1.0.0", restored.getBotStrategy())
        assertEquals("H1", restored.getBotTimeframe())
        assertEquals(0.5, restored.getBotRiskPercent(), 0.0)
    }

    @Test fun pendingCommandMethodsPersistPairAndClearTogetherWhenSecureStorageIsAvailable() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return

        val id = "2e5bd51d-34a5-46e6-bffb-0fa5b3a4df18"
        assertTrue(manager.saveMT5BridgePendingCommand(id, "START"))
        assertEquals(id, manager.getMT5BridgePendingCommandId())
        assertEquals("START", manager.getMT5BridgePendingCommandAction())
        manager.clearMT5BridgePendingCommand()
        assertEquals("", manager.getMT5BridgePendingCommandId())
        assertEquals("", manager.getMT5BridgePendingCommandAction())
    }

    @Test fun configuredMT5AccountProfilesAreEnumeratedWithoutExposingTokens() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        assertTrue(manager.saveMT5BridgeAccountAppToken("FBS_DEMO", java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID().toString()))
        assertTrue(manager.saveMT5BridgeAccountAppToken("EXNESS_LIVE", java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID().toString()))
        val profiles = manager.getConfiguredMT5AccountProfileKeys()
        assertTrue(profiles.contains("FBS_DEMO"))
        assertTrue(profiles.contains("EXNESS_LIVE"))
        assertTrue(!profiles.contains("HFM_DEMO"))
    }

    @Test fun completePairingCredentialsPersistEncryptedAndClearTogether() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        val code = java.util.UUID.randomUUID().toString().replace("-", "")
        val token = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")
        val expiry = System.currentTimeMillis() + 600_000L
        assertTrue(manager.saveMT5BridgePairingCredentials("FBS_DEMO", code, token, expiry))

        val restored = SecretsManager(ApplicationProvider.getApplicationContext())
        assertEquals(code, restored.getMT5BridgeAccountPairingCode("FBS_DEMO"))
        assertEquals(token, restored.getMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals(expiry, restored.getMT5BridgeAccountPairingExpiresAtMillis("FBS_DEMO"))

        assertFalse(restored.saveMT5BridgePairingCredentials("FBS_DEMO", "bad code", token, expiry))
        assertFalse(restored.saveMT5BridgePairingCredentials("FBS_DEMO", code, "short", expiry))
        assertFalse(restored.saveMT5BridgePairingCredentials("FBS_DEMO", code, token, 0L))

        assertTrue(restored.clearMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals("", restored.getMT5BridgeAccountPairingCode("FBS_DEMO"))
        assertEquals("", restored.getMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals(0L, restored.getMT5BridgeAccountPairingExpiresAtMillis("FBS_DEMO"))
        assertFalse(restored.isMT5BridgeAutoPaired("FBS_DEMO"))
    }

    @Test fun automaticBridgeIdentityIsStoredEncryptedAndMarkedForSilentRecovery() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        val code = java.util.UUID.randomUUID().toString().replace("-", "")
        val token = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")
        val expiry = System.currentTimeMillis() + 600_000L
        assertTrue(manager.saveMT5BridgeAutoPairingCredentials("FBS_DEMO", code, token, expiry))
        val restored = SecretsManager(ApplicationProvider.getApplicationContext())
        assertTrue(restored.isMT5BridgeAutoPaired("FBS_DEMO"))
        assertEquals(code, restored.getMT5BridgeAccountPairingCode("FBS_DEMO"))
        assertEquals(token, restored.getMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals(expiry, restored.getMT5BridgeAccountPairingExpiresAtMillis("FBS_DEMO"))
        assertTrue(restored.clearMT5BridgeAccountAppToken("FBS_DEMO"))
        assertFalse(restored.isMT5BridgeAutoPaired("FBS_DEMO"))
    }

    @Test fun derivApiTokensAreIsolatedByDemoAndRealMode() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return

        assertTrue(manager.saveDerivAccountMode("demo"))
        assertTrue(manager.saveDerivApiToken("demo-only-token"))
        assertTrue(manager.saveDerivAccountMode("real"))
        assertTrue(manager.saveDerivApiToken("real-only-token"))

        assertEquals("demo-only-token", manager.getDerivApiToken("demo"))
        assertEquals("real-only-token", manager.getDerivApiToken("real"))
        assertTrue(manager.clearDerivCredentials())
        assertEquals("", manager.getDerivApiToken("demo"))
        assertEquals("", manager.getDerivApiToken("real"))
    }

    @Test fun derivDailyRiskBaselineLockAndWarningsAreAccountModeAndDayScoped() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        val day = "2026-11-04"
        assertTrue(manager.initializeDerivDailyRiskDay("demo-account-1", "demo", day, 1_000.0))
        assertEquals(1_000.0, manager.getDerivDailyRiskStartingEquity("demo-account-1", "demo", day)!!, 0.0)
        // Re-initialization during the same day cannot move the baseline downward.
        assertTrue(manager.initializeDerivDailyRiskDay("demo-account-1", "demo", day, 500.0))
        assertEquals(1_000.0, manager.getDerivDailyRiskStartingEquity("demo-account-1", "demo", day)!!, 0.0)
        assertTrue(manager.markDerivDailyRiskWarningSent("demo-account-1", "demo", day, 80))
        assertFalse(manager.markDerivDailyRiskWarningSent("demo-account-1", "demo", day, 80))
        assertTrue(manager.markDerivDailyRiskWarningSent("demo-account-1", "demo", day, 90))
        assertTrue(manager.lockDerivDailyRisk("demo-account-1", "demo", day))
        assertTrue(manager.isDerivDailyRiskLocked("demo-account-1", "demo", day))
        assertFalse(manager.isDerivDailyRiskLocked("demo-account-1", "real", day))
        assertFalse(manager.isDerivDailyRiskLocked("different-account", "demo", day))
        assertTrue(manager.initializeDerivDailyRiskDay("demo-account-1", "demo", "2026-11-05", 900.0))
        assertFalse(manager.isDerivDailyRiskLocked("demo-account-1", "demo", "2026-11-05"))
        assertEquals(900.0, manager.getDerivDailyRiskStartingEquity("demo-account-1", "demo", "2026-11-05")!!, 0.0)
    }

    @Test fun manuallyChangedManagedBridgeUrlPersistsAcrossManagerRestart() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return

        val changedUrl = "https://new-demo-tunnel.trycloudflare.com"
        assertTrue(manager.saveManagedMT5ServiceUrl(changedUrl))
        val restored = SecretsManager(ApplicationProvider.getApplicationContext())
        assertEquals(changedUrl, restored.getManagedMT5ServiceUrl())
    }

    @Test fun demoAndLiveBridgeStateAreEncryptedAndProfileIsolated() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return

        assertTrue(manager.saveMT5BridgeAppToken("demo-token", "DEMO"))
        assertTrue(manager.saveMT5BridgeAppToken("live-token", "LIVE"))
        assertEquals("demo-token", manager.getMT5BridgeAppToken("DEMO"))
        assertEquals("live-token", manager.getMT5BridgeAppToken("LIVE"))

        assertTrue(manager.saveMT5BridgePendingCommand("demo-request", "STOP", "DEMO"))
        assertTrue(manager.saveMT5BridgePendingCommand("live-request", "START", "LIVE"))
        assertEquals("demo-request", manager.getMT5BridgePendingCommandId("DEMO"))
        assertEquals("live-request", manager.getMT5BridgePendingCommandId("LIVE"))

        assertTrue(manager.saveManagedMT5Profile("DEMO", "111", "Demo-Server", "MASTER", "demo-password", true))
        assertTrue(manager.saveManagedMT5Profile("LIVE", "999", "Live-Server", "MASTER", "live-password", true))
        assertEquals("111", manager.getManagedMT5Login("DEMO"))
        assertEquals("999", manager.getManagedMT5Login("LIVE"))
        assertEquals("Demo-Server", manager.getManagedMT5Server("DEMO"))
        assertEquals("Live-Server", manager.getManagedMT5Server("LIVE"))
        assertEquals("demo-password", manager.getManagedMT5Password("DEMO"))
        assertEquals("live-password", manager.getManagedMT5Password("LIVE"))

        manager.clearMT5BridgePendingCommand("LIVE")
        assertEquals("demo-request", manager.getMT5BridgePendingCommandId("DEMO"))
        assertEquals("", manager.getMT5BridgePendingCommandId("LIVE"))
        manager.clearMT5BridgeAppToken("LIVE")
        assertEquals("demo-token", manager.getMT5BridgeAppToken("DEMO"))
        assertFalse(manager.getMT5BridgeAppToken("LIVE").isNotBlank())
    }

    @Test fun brokerQualifiedMt5ProfilesKeepTokensCredentialsAndPendingCommandsIndependent() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return

        assertTrue(manager.saveManagedMT5AccountProfile("FBS_DEMO", "111", "FBS-Demo", "MASTER", "fbs-pw", true))
        assertTrue(manager.saveManagedMT5AccountProfile("EXNESS_DEMO", "222", "Exness-Demo", "MASTER", "exness-pw", true))
        assertTrue(manager.saveManagedMT5AccountProfile("HFM_LIVE", "333", "HFM-Live", "MASTER", "hfm-pw", true))

        assertEquals("111", manager.getManagedMT5AccountLogin("FBS_DEMO"))
        assertEquals("222", manager.getManagedMT5AccountLogin("EXNESS_DEMO"))
        assertEquals("333", manager.getManagedMT5AccountLogin("HFM_LIVE"))
        assertEquals("exness-pw", manager.getManagedMT5AccountPassword("EXNESS_DEMO"))
        assertTrue(manager.saveManagedMT5AccountServer("FBS_DEMO", "FBS-Demo-17"))
        assertTrue(manager.saveManagedMT5AccountServer("FBS_LIVE", "FBS-Real-Account-17"))
        assertTrue(manager.saveManagedMT5AccountServer("DERIV_DEMO", "Deriv-Private-Demo-17"))
        assertTrue(manager.saveManagedMT5AccountServer("DERIV_LIVE", "Deriv-Private-Real-17"))
        assertEquals("FBS-Demo-17", manager.getManagedMT5AccountServer("FBS_DEMO"))
        assertEquals("FBS-Real-Account-17", manager.getManagedMT5AccountServer("FBS_LIVE"))
        assertEquals("Deriv-Private-Demo-17", manager.getManagedMT5AccountServer("DERIV_DEMO"))
        assertEquals("Deriv-Private-Real-17", manager.getManagedMT5AccountServer("DERIV_LIVE"))
        assertTrue(manager.saveManagedMT5AccountServer("FBS_DEMO", "FBS Demo"))
        assertEquals("FBS Demo", manager.getManagedMT5AccountServer("FBS_DEMO"))
        assertTrue(manager.saveManagedMT5AccountServer("DERIV_DEMO", "Deriv-Demo:443"))
        assertFalse(manager.saveManagedMT5AccountServer("DERIV_LIVE", ""))
        assertTrue(manager.saveMT5BridgeAccountAppToken("FBS_DEMO", "fbs-token"))
        assertTrue(manager.saveMT5BridgeAccountAppToken("EXNESS_DEMO", "exness-token"))
        assertTrue(manager.saveMT5BridgeAccountPendingCommand("fbs-id", "STOP", "FBS_DEMO"))
        assertTrue(manager.saveMT5BridgeAccountPendingCommand("exness-id", "START", "EXNESS_DEMO"))
        assertEquals("fbs-token", manager.getMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals("exness-token", manager.getMT5BridgeAccountAppToken("EXNESS_DEMO"))
        assertEquals("fbs-id", manager.getMT5BridgeAccountPendingCommandId("FBS_DEMO"))
        assertEquals("exness-id", manager.getMT5BridgeAccountPendingCommandId("EXNESS_DEMO"))

        manager.clearMT5BridgeAccountAppToken("EXNESS_DEMO")
        manager.clearMT5BridgeAccountPendingCommand("EXNESS_DEMO")
        assertEquals("", manager.getMT5BridgeAccountAppToken("EXNESS_DEMO"))
        assertEquals("", manager.getMT5BridgeAccountPendingCommandId("EXNESS_DEMO"))
        assertEquals("fbs-token", manager.getMT5BridgeAccountAppToken("FBS_DEMO"))
        assertEquals("fbs-id", manager.getMT5BridgeAccountPendingCommandId("FBS_DEMO"))

        assertTrue(manager.saveSelectedMT5BrokerBrand("EXNESS"))
        assertEquals("EXNESS", manager.getSelectedMT5BrokerBrand())
        assertTrue(manager.saveSelectedMT5BrokerBrand("DERIV"))
        assertEquals("DERIV", manager.getSelectedMT5BrokerBrand())
        assertFalse(manager.saveSelectedMT5BrokerBrand("UNKNOWN"))
    }

    @Test fun managedMt5ServerPersistenceIsBrokerAndModeScopedAndFailsClosed() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val preferences = context.getSharedPreferences("managed_mt5_server_scope_fixture", 0)
        preferences.edit().clear().commit()
        // This injected fixture is test-only and exercises the existing persistence seam.
        val manager = SecretsManager(context) { preferences }
        assertTrue(manager.isSecureStorageAvailable)

        assertTrue(manager.saveManagedMT5AccountServer("FBS_DEMO", "FBS-Demo-17"))
        assertTrue(manager.saveManagedMT5AccountServer("FBS_LIVE", "FBS-Real-17"))
        assertTrue(manager.saveManagedMT5AccountServer("EXNESS_DEMO", "Exness-Demo-29"))
        assertEquals("FBS-Demo-17", manager.getManagedMT5AccountServer("FBS_DEMO"))
        assertEquals("FBS-Real-17", manager.getManagedMT5AccountServer("FBS_LIVE"))
        assertEquals("Exness-Demo-29", manager.getManagedMT5AccountServer("EXNESS_DEMO"))
        assertEquals("", manager.getManagedMT5AccountServer("EXNESS_LIVE"))
        assertEquals("", manager.getManagedMT5AccountServer("HFM_DEMO"))

        assertTrue(manager.saveManagedMT5AccountServer("FBS_DEMO", "\nFBS-Demo-17 "))
        assertEquals("FBS-Demo-17", manager.getManagedMT5AccountServer("FBS_DEMO"))
        listOf("", " ", "\n \t").forEach { invalid ->
            assertFalse("Invalid server should be rejected: '$invalid'", manager.saveManagedMT5AccountServer("FBS_DEMO", invalid))
        }
        assertEquals("FBS-Demo-17", manager.getManagedMT5AccountServer("FBS_DEMO"))

        val unavailable = SecretsManager(context) {
            throw IllegalStateException("simulated Android Keystore failure")
        }
        assertFalse(unavailable.isSecureStorageAvailable)
        assertFalse(unavailable.saveManagedMT5AccountServer("FBS_DEMO", "FBS-Demo-18"))
        assertEquals("", unavailable.getManagedMT5AccountServer("FBS_DEMO"))

        val failedCommit = SecretsManager(context) { CommitFailingSharedPreferences(preferences) }
        assertTrue(failedCommit.isSecureStorageAvailable)
        assertFalse(failedCommit.saveManagedMT5AccountServer("HFM_DEMO", "HFM-Demo-4"))
        assertEquals("", failedCommit.getManagedMT5AccountServer("HFM_DEMO"))
    }

    @Test fun managedMt5ProfileRefusesUnavailableStorageAndDefaultsPasswordSavingOff() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val unavailable = SecretsManager(context) { throw IllegalStateException("simulated Android Keystore failure") }
        assertFalse(unavailable.isSecureStorageAvailable)
        assertFalse(unavailable.saveManagedMT5Profile("DEMO", "123", "Demo-Server", "MASTER", "pw"))
        assertFalse(unavailable.saveManagedMT5Profile("DEMO", "123", "Demo-Server", "MASTER", "pw", true))
        assertEquals("", unavailable.getManagedMT5Login("DEMO"))
        assertEquals("", unavailable.getManagedMT5Password("DEMO"))

        val manager = SecretsManager(context)
        if (!manager.isSecureStorageAvailable) return
        assertTrue(manager.saveManagedMT5Profile("DEMO", "456", "Demo-Server", "MASTER", "do-not-save"))
        assertFalse(manager.isManagedMT5PasswordSaveEnabled("DEMO"))
        assertEquals("", manager.getManagedMT5Password("DEMO"))
    }

    @Test fun derivCredentialsAreStoredOnlyInEncryptedPreferencesAndModeIsExplicit() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) {
            assertFalse(manager.saveDerivApiToken("test-pat"))
            assertEquals("", manager.getDerivApiToken())
            assertFalse(manager.clearDerivCredentials())
            return
        }

        assertTrue(manager.saveDerivApiToken("test-pat"))
        assertTrue(manager.saveDerivAppId("123456"))
        assertTrue(manager.saveDerivAccountMode("demo"))
        assertTrue(manager.saveDerivAccountMode("real"))
        assertEquals("real", manager.getDerivAccountMode())
        assertEquals("test-pat", manager.getDerivApiToken())
        assertEquals("123456", manager.getDerivAppId())
        assertTrue(manager.clearDerivCredentials())
        assertEquals("", manager.getDerivApiToken())
        assertEquals("", manager.getDerivAppId())
    }

    @Test fun backgroundBotAndReportStateMigratesFromLegacyPreferencesIntoEncryptedStorage() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("deriv_bot_config", 0).edit()
            .putString("symbol", "R_100")
            .putString("strategy", "smc-confluence-1.0.0")
            .putString("timeframe", "M15")
            .putBoolean("enabled", true)
            .putString("service_status_state", "STOPPED")
            .putString("service_status_reason", "BOT NOT RUNNING — legacy fixture")
            .commit()
        context.getSharedPreferences("destinedfx_trade_sync", 0).edit()
            .putInt("fbs_demo_cursor", 9)
            .putString("fbs_demo_watermark", "1731600000.5")
            .commit()
        context.getSharedPreferences("destinedfx_trade_reports", 0).edit()
            .putString("OPEN_TRADE_DEMO_fixture.pdf", "legacy-fingerprint")
            .commit()
        context.getSharedPreferences("mt5_daily_risk_alerts", 0).edit()
            .putBoolean("FBS_DEMO_2026-11-19_80", true)
            .commit()

        val manager = SecretsManager(context)
        if (!manager.isSecureStorageAvailable) return

        assertEquals("R_100", manager.getDerivBotRecoverySymbol())
        assertEquals("smc-confluence-1.0.0", manager.getDerivBotRecoveryStrategy())
        assertEquals("M15", manager.getDerivBotRecoveryTimeframe())
        assertTrue(manager.isDerivBotRecoveryEnabled())
        assertEquals("STOPPED", manager.getDerivBotServiceState())
        assertEquals("BOT NOT RUNNING — legacy fixture", manager.getDerivBotServiceReason())
        assertEquals(9, manager.getTradeSyncCursor("FBS_DEMO"))
        assertEquals(1731600000.5, manager.getTradeSyncWatermark("FBS_DEMO"), 0.0)
        assertEquals("legacy-fingerprint", manager.getTradeReportFingerprint("OPEN_TRADE_DEMO_fixture.pdf"))
        assertTrue(manager.wasMt5DailyRiskAlertSent("FBS_DEMO", "2026-11-19", 80))

        assertTrue(context.getSharedPreferences("deriv_bot_config", 0).all.isEmpty())
        assertTrue(context.getSharedPreferences("destinedfx_trade_sync", 0).all.isEmpty())
        assertTrue(context.getSharedPreferences("destinedfx_trade_reports", 0).all.isEmpty())
        assertTrue(context.getSharedPreferences("mt5_daily_risk_alerts", 0).all.isEmpty())
    }

    @Test fun encryptedDerivBotStateAndTradeCheckpointsValidateInputs() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) {
            assertFalse(manager.saveDerivBotRecoveryConfiguration("R_100", "smc-confluence-1.0.0", "M15"))
            assertFalse(manager.setDerivBotRecoveryEnabled(true))
            assertFalse(manager.saveTradeSyncProgress("FBS_DEMO", 3, 100.0))
            assertFalse(manager.markMt5DailyRiskAlertSent("FBS_DEMO", "2026-11-19", 80))
            return
        }
        assertTrue(manager.saveDerivBotRecoveryConfiguration("R_100", "smc-confluence-1.0.0", "M15"))
        assertTrue(manager.setDerivBotRecoveryEnabled(true))
        assertFalse(manager.saveDerivBotRecoveryConfiguration("R_100", "bad\nstrategy", "M15"))
        assertTrue(manager.saveTradeSyncProgress("FBS_DEMO", 3, 100.5))
        assertEquals(3, manager.getTradeSyncCursor("FBS_DEMO"))
        assertEquals(100.5, manager.getTradeSyncWatermark("FBS_DEMO"), 0.0)
        assertFalse(manager.saveTradeSyncProgress("FBS_DEMO", -1, 100.5))
        assertFalse(manager.saveTradeSyncProgress("FBS_DEMO", 3, Double.NaN))
        assertTrue(manager.markMt5DailyRiskAlertSent("FBS_DEMO", "2026-11-19", 80))
        assertTrue(manager.wasMt5DailyRiskAlertSent("FBS_DEMO", "2026-11-19", 80))
        assertFalse(manager.wasMt5DailyRiskAlertSent("FBS_DEMO", "2026-11-20", 80))
    }

    @Test fun legacyCrashDiagnosticsMigrateToEncryptedStorageAndPlaintextFileIsDeleted() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val legacy = File(context.filesDir, CrashLogManager.CRASH_FILE_NAME)
        legacy.writeText("CRASH: fixture.Exception\\nThread: main | TimeMs: 123\\nStack frames:\\n  at fixture.Frame")
        val manager = SecretsManager(context)

        assertFalse(legacy.exists())
        if (manager.isSecureStorageAvailable) {
            assertTrue(manager.getLastCrashLog()?.contains("CRASH: fixture.Exception") == true)
            assertTrue(manager.clearLastCrashLog())
            assertEquals(null, manager.getLastCrashLog())
        } else {
            assertEquals(null, manager.getLastCrashLog())
        }
    }

    @Test fun crashLogManagerCannotWriteNewPlaintextDiagnosticFiles() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val legacy = File(context.filesDir, CrashLogManager.CRASH_FILE_NAME)
        legacy.delete()
        assertFalse(CrashLogManager(context.filesDir).writeCrash("CRASH: fixture.Exception"))
        assertFalse(legacy.exists())
    }

    @Test fun liveLeaseRenewalReminderMarkersMigrateIntoEncryptedStorage() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fingerprint = "a".repeat(64)
        val expiresAt = 1_800_000_000_000L
        val legacy = context.getSharedPreferences("mode_renewal_reminders", 0)
        val legacyKey = "notified_${fingerprint}:${expiresAt}"
        legacy.edit().putBoolean(legacyKey, true).commit()

        val manager = SecretsManager(context)
        if (manager.isSecureStorageAvailable) {
            assertTrue(manager.wasLiveLeaseRenewalReminderSent(fingerprint, expiresAt))
            assertTrue("Legacy notification markers clear only after encrypted migration", legacy.all.isEmpty())
            assertFalse(manager.markLiveLeaseRenewalReminderSent("not-a-sha256-fingerprint", expiresAt))
            assertFalse(manager.wasLiveLeaseRenewalReminderSent(fingerprint, expiresAt + 1L))
            assertTrue(manager.markLiveLeaseRenewalReminderSent("b".repeat(64), expiresAt))
            assertTrue(manager.wasLiveLeaseRenewalReminderSent("b".repeat(64), expiresAt))
        } else {
            assertTrue("Preserve the old reminder marker until encryption is available", legacy.getBoolean(legacyKey, false))
            assertFalse(manager.markLiveLeaseRenewalReminderSent(fingerprint, expiresAt))
        }
    }

    @Test fun manualMt5BalancePersistenceIsDisabledAndCannotBeReadAsBrokerEvidence() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        assertFalse(manager.saveMT5AccountBalance(12_345.67))
        assertEquals(0.0, manager.getMT5AccountBalance(), 0.0)
    }

    @Test fun manuallyEnteredMt5ServerPersistsIndependentlyForEachBrokerAndMode() {
        val manager = SecretsManager(ApplicationProvider.getApplicationContext())
        if (!manager.isSecureStorageAvailable) return
        val enteredServers = listOf(
            Triple("FBS_DEMO", "111111", "FBS-Demo"),
            Triple("EXNESS_DEMO", "222222", "Exness-Account-Demo-Server"),
            Triple("HFM_LIVE", "333333", "HFMarketsGlobal-Live1"),
            Triple("DERIV_DEMO", "444444", "Deriv-Demo"),
        )
        enteredServers.forEach { (profileKey, login, server) ->
            assertTrue(
                manager.saveManagedMT5AccountProfile(
                    profileKey, login, server, "MASTER", "", savePassword = false
                )
            )
        }

        val restored = SecretsManager(ApplicationProvider.getApplicationContext())
        enteredServers.forEach { (profileKey, login, server) ->
            assertEquals(login, restored.getManagedMT5AccountLogin(profileKey))
            assertEquals(server, restored.getManagedMT5AccountServer(profileKey))
            assertEquals(
                server,
                restored.getManagedMT5AccountRegistry().first { it.accountId == profileKey }.server,
            )
        }
    }

}

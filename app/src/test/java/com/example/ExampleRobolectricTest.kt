package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ui.DestinedFXViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.example.security.AppSecurityGuard

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("DestinedFX", appName)
  }

  @Test
  fun `launch MainActivity directly`() {
    androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        assertNotNull(activity)
      }
    }
  }

  @Test
  fun `verify application and repository initialization`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    assertNotNull(context.db)
    assertNotNull(context.secretsManager)
    assertNotNull(context.marketDataRepository)
    assertNotNull(context.mt5GatewayRepository)
  }

  @Test
  fun `verify biometric availability check does not throw exception`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val vm = DestinedFXViewModel(context)
    vm.checkBiometricAvailability(context)
    assertNotNull(vm.biometricStatus.value)
  }

  @Test
  fun `verify MT5GatewayRepository loadSymbolSpec gracefully handles unconfigured state`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val result = context.mt5GatewayRepository.loadSymbolSpec("EURUSD")
    assertTrue(result.isSuccess)
  }

  @Test
  fun `MT5 missing MetaAPI configuration never creates a connected account`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    context.secretsManager.clearMT5Credentials()
    context.secretsManager.saveMT5SessionStatus("DISCONNECTED")
    val provision = context.mt5GatewayRepository.provisionAccount("123456", "not-a-real-password", "Example-MT5-Demo")
    assertTrue(provision.isFailure)
    assertTrue(provision.exceptionOrNull()?.message.orEmpty().contains("CONFIGURATION_REQUIRED"))
    assertFalse(context.mt5GatewayRepository.isConnected())
    assertTrue(context.secretsManager.getMT5AccountNumber().isBlank())
    val metrics = context.mt5GatewayRepository.getAccountMetrics()
    assertTrue(metrics.isFailure)
    assertFalse(context.mt5GatewayRepository.isConnected())
  }

  @Test
  fun `MT5 password storage follows explicit save preference`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    if (!context.secretsManager.isSecureStorageAvailable) return
    context.secretsManager.saveMT5PasswordIfAllowed("temporary-password", false)
    assertFalse(context.secretsManager.isMT5PasswordSaveEnabled())
    assertTrue(context.secretsManager.getMT5Password().isBlank())
    context.secretsManager.saveMT5PasswordIfAllowed("opted-in-password", true)
    assertTrue(context.secretsManager.isMT5PasswordSaveEnabled())
    assertEquals("opted-in-password", context.secretsManager.getMT5Password())
    context.secretsManager.saveMT5PasswordIfAllowed("", false)
    assertTrue(context.secretsManager.getMT5Password().isBlank())
  }

  @Test
  fun `appearance preference accepts supported modes and rejects arbitrary values`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val secrets = context.secretsManager
    if (!secrets.isSecureStorageAvailable) {
      // Unavailable Keystore storage must keep the system default and refuse persistence.
      assertFalse(secrets.saveThemeMode("Light"))
      assertEquals("System", secrets.getThemeMode())
      assertFalse(secrets.saveThemeMode("neon"))
      return
    }
    assertTrue(secrets.saveThemeMode("Light"))
    assertEquals("Light", secrets.getThemeMode())
    assertFalse(secrets.saveThemeMode("neon"))
    assertEquals("Light", secrets.getThemeMode())
    assertTrue(secrets.saveThemeMode("System"))
  }

  @Test
  fun `verify Telegram settings state persistence and unlinking`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    if (!context.secretsManager.isSecureStorageAvailable) return
    val vm = DestinedFXViewModel(context)
    assertEquals("Not configured", vm.telegramStatus.value)
    
    vm.setTelegramNotificationsEnabled(true)
    // Should not allow enabling notifications when not connected
    assertFalse(vm.telegramNotificationsEnabled.value)

    context.secretsManager.saveTelegramToken("mock_token")
    context.secretsManager.saveTelegramChatId("mock_chat")
    context.secretsManager.saveTelegramConnectionStatus("Connected")
    vm.refreshTelegramStatus()
    assertEquals("Connected", vm.telegramStatus.value)

    vm.unlinkTelegram()
    assertEquals("Not configured", vm.telegramStatus.value)
    assertFalse(vm.telegramNotificationsEnabled.value)
  }

  @Test
  fun `verify fresh install opens terminal directly without lock gate`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val vm = DestinedFXViewModel(context)

    // 1. Terminal is NOT locked by biometrics
    assertFalse(vm.isAppLocked.value)

    // 2. A fresh install opens Analyzer.
    assertEquals(com.example.ui.DestinedFXScreen.Analyzer, vm.selectedScreen.value)
    vm.selectScreen(com.example.ui.DestinedFXScreen.Analyzer)
    assertEquals(com.example.ui.DestinedFXScreen.Analyzer, vm.selectedScreen.value)
    vm.selectScreen(com.example.ui.DestinedFXScreen.ImageAnalyzer)
    assertEquals(com.example.ui.DestinedFXScreen.ImageAnalyzer, vm.selectedScreen.value)
    vm.selectScreen(com.example.ui.DestinedFXScreen.Strategies)
    assertEquals(com.example.ui.DestinedFXScreen.Strategies, vm.selectedScreen.value)

    // 3. Broker trading remains blocked without credentials
    assertFalse(vm.brokerConnected.value)
  }

  @Test
  fun `verified MT5 login updates Bot and Analyzer profile together`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    context.secretsManager.saveSelectedMT5BrokerBrand("FBS")
    context.secretsManager.saveSelectedMT5Mode("DEMO")
    val vm = DestinedFXViewModel(context)

    assertTrue(vm.adoptVerifiedMt5AccountProfile("EXNESS", "LIVE"))
    assertEquals("EXNESS", vm.selectedMt5BrokerBrand.value)
    assertEquals("LIVE", vm.selectedMt5Mode.value)
    assertEquals("EXNESS", vm.selectedAnalyzerMt5BrokerBrand.value)
    assertEquals("LIVE", vm.selectedAnalyzerMt5Mode.value)
    assertFalse(vm.adoptVerifiedMt5AccountProfile("UNKNOWN", "LIVE"))
  }

  @Test
  fun `verify MT5 credentials retrieval and broker gateway defaults`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val vm = DestinedFXViewModel(context)

    assertNotNull(vm.activeBrokerGateway.value)
    assertEquals(com.example.data.broker.BrokerType.MT5, vm.activeBrokerType.value)
    assertFalse(vm.brokerConnected.value)
    assertEquals(com.example.ui.DestinedFXScreen.Analyzer, vm.selectedScreen.value)
  }

  @Test
  fun `verify guest bot activation does not require Supabase but does require broker credentials`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val botEngine = context.autonomousBotEngine

    // Fresh guest mode is permitted. With no Deriv/MT5 credentials, activation must instead
    // fail at the broker connection boundary (not because a Supabase session is missing).
    context.secretsManager.saveDerivApiToken("")
    AppSecurityGuard.unlock()
    val result = botEngine.startBot("EURUSD", "smc-confluence-1.0.0", "H1", 1.0)
    assertTrue(result.isFailure)
    val reason = result.exceptionOrNull()?.message.orEmpty()
    assertTrue("Expected missing broker credentials to block activation, got: " + reason,
      reason.contains("BROKER_DISCONNECTED"))
    assertFalse(reason.contains("AUTH_REQUIRED"))
    assertFalse(reason.contains("EMAIL_VERIFICATION_REQUIRED"))
  }

  @Test
  fun `verify chart and MTF selections are native reactive view model state`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    val vm = DestinedFXViewModel(context)
    assertEquals("EUR/USD", vm.selectedTicker.value)
    assertEquals("M15", vm.selectedTimeframe.value)
    assertTrue("H4" in vm.selectedMtfTimeframes.value)
    vm.selectTicker("GBP/USD")
    vm.selectTimeframe("H1")
    vm.toggleMtfTimeframe("M5")
    assertEquals("GBP/USD", vm.selectedTicker.value)
    assertEquals("H1", vm.selectedTimeframe.value)
    assertFalse("M5" in vm.selectedMtfTimeframes.value)
  }

  @Test
  fun `Analyzer and Bot selections remain independent without activating the Bot`() {
    val context = ApplicationProvider.getApplicationContext<MyApplication>()
    context.secretsManager.saveSelectedStrategy("smc-confluence-1.0.0")
    context.secretsManager.saveBotSymbol("R_100")
    context.secretsManager.saveBotStrategy("ict-silver-bullet")
    context.secretsManager.saveBotTimeframe("M15")
    if (context.secretsManager.isSecureStorageAvailable) {
      assertTrue(context.secretsManager.saveBotRiskPercent(0.25))
      assertEquals(0.25, context.secretsManager.getBotRiskPercent(), 0.0)
    } else {
      // Robolectric may not provide an Android Keystore. The app must fail closed
      // rather than write the risk setting into plaintext preferences.
      assertFalse(context.secretsManager.saveBotRiskPercent(0.25))
      assertEquals(0.25, context.secretsManager.getBotRiskPercent(), 0.0)
    }
    val vm = DestinedFXViewModel(context)

    assertEquals("EUR/USD", vm.selectedTicker.value)
    assertEquals("M15", vm.selectedTimeframe.value)
    assertEquals("smc-confluence-1.0.0", vm.selectedStrategyId.value)
    assertFalse(vm.botActive.value)
    assertFalse(vm.botStatusSummary.value.isRunning)

    vm.selectBotTicker("R_75")
    vm.selectBotStrategy("trend-following")
    vm.selectBotTimeframe("H4")
    assertEquals("EUR/USD", vm.selectedTicker.value)
    assertEquals("M15", vm.selectedTimeframe.value)
    assertEquals("smc-confluence-1.0.0", vm.selectedStrategyId.value)
    assertNull(vm.currentTradeSignal.value)
    assertFalse(vm.botStatusSummary.value.isRunning)

    vm.selectTicker("GBP/USD")
    vm.selectStrategy("ict-silver-bullet")
    vm.selectTimeframe("H1")
    assertEquals("R_75", vm.botSelectedTicker.value)
    assertEquals("trend-following", vm.botSelectedStrategyId.value)
    assertEquals("H4", vm.botSelectedTimeframe.value)
    assertEquals(0.25, vm.botRiskPercent.value, 0.0)
    assertFalse(vm.botActive.value)
    assertFalse(vm.botStatusSummary.value.isRunning)
  }
}

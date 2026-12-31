
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
WORKSTATION = (ROOT / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text(encoding="utf-8")
BACKEND = (ROOT / "app/src/main/java/com/example/ui/bot/MT5BridgeConnectBackend.kt").read_text(encoding="utf-8")
APPLICATION = (ROOT / "app/src/main/java/com/example/MyApplication.kt").read_text(encoding="utf-8")


def test_mt5_login_waits_for_verified_host_warmup_before_submitting_credentials():
    preflight = BACKEND.split("override suspend fun preflight", 1)[1].split(
        "override suspend fun submit", 1
    )[0]
    assert "private val wakeHost: (suspend ((ConnectStage) -> Unit) -> Unit)" in BACKEND
    assert "mt5HostWakeScope.launch" not in BACKEND
    assert "wakeHost.invoke { stage -> stageListener(stage) }" in preflight
    assert "wakeHost?.invoke" not in preflight
    assert "awaitManagedMt5Host" not in preflight
    assert "managementHealthCheck()" in preflight
    assert preflight.index("wakeHost.invoke") < preflight.index("managementHealthCheck()")
    assert 'return "HOST_WAKE_FAILED"' in preflight
    assert preflight.index("managementHealthCheck()") < preflight.index("return null")
    submit = BACKEND.split("override suspend fun submit", 1)[1].split(
        "private fun mapConfigurationFailure", 1
    )[0]
    assert "client.registerManagedAccount(" in submit
    # Shipped direct sign-in (phone-proven v1.0.87): credentials go only
    # through registerManagedAccount, whose client gates (discovery/health,
    # service configuration, terminal isolation) run before submission.
    login = WORKSTATION.split("onSignIn = { typedLogin, typedPassword, typedServer, save ->", 1)[1].split("onRefreshAccount =", 1)[0] if "onRefreshAccount =" in WORKSTATION.split("onSignIn = { typedLogin, typedPassword, typedServer, save ->",1)[1] else WORKSTATION.split("onSignIn = { typedLogin, typedPassword, typedServer, save ->", 1)[1][:4000]
    assert "client.registerManagedAccount(" in login
    assert "ensureReachableLightningBridge(forceBridgeRediscovery)" in BRIDGE_CLIENT
    assert "SERVICE_CONFIGURATION_NOT_READY" in BRIDGE_CLIENT
    assert "PER_USER_TERMINAL_ISOLATION_REQUIRED" in BRIDGE_CLIENT
    assert BRIDGE_CLIENT.index("ensureReachableLightningBridge(forceBridgeRediscovery)") < BRIDGE_CLIENT.index("pendingVerifiedProfile = pendingProfile")
    wake = WORKSTATION.split("suspend fun wakeCodespacesHostForMt5(", 1)[1].split(
        'if (showModernBrokerFlow && !connected)', 1
    )[0]
    assert "viewModel.app.awaitManagedMt5Host()" in wake
    for required in (
        "performManagedMt5HostWarmup(secrets)",
        "github.listTargetCodespaces()",
        "github.startCodespace(current)",
        "lifecycle.discoverAndSaveBridge()",
        "lifecycle.discoverAndSaveManagementApi()",
        "bridge.checkServiceReadiness()",
        'value.perUserTerminalIsolation.equals("VERIFIED", ignoreCase = true)',
        "prewarmManagedMt5Host()",
    ):
        assert required in APPLICATION, required
    assert "for (attempt in 0 until 20)" not in APPLICATION
    assert "com.example.ui.bot.HostWakePolicy.awaitHost(" in APPLICATION
    assert "wakeClient.wakeRenderSupport()" in APPLICATION
    assert 'mt5HostWarmupStatus.value = "WAKING · ${seconds}s"' in APPLICATION
    assert "const val BUDGET_MS = 180_000L" in BACKEND
    assert "const val INTERVAL_MS = 5_000L" in BACKEND
    assert "const val MAX_ATTEMPTS = 36" in BACKEND




def test_startup_pairing_restores_demo_and_live_pairings():
    # Live is enabled: startup pairing/session restore applies to LIVE
    # profiles too. Typed CONFIRM REAL TRADE still gates live START.
    startup = APPLICATION.split("private fun validateSavedBridgePairingsOnStartup", 1)[1].split(
        "suspend fun pingManagedMt5HostActivity", 1
    )[0]
    assert "startup pairing is disabled by policy" not in startup
    assert 'if (mode !in setOf("DEMO", "LIVE")) continue' in startup
    assert startup.index('setOf("DEMO", "LIVE")') < startup.index("client.autoPair(deviceId)")


def test_mt5_dashboard_start_sends_auto_market_watch_scan_not_a_phone_selected_symbol():
    block = BOT_WORKSTATION.split("val config = JSONObject()", 1)[1].split(
        "sendBridgeCommand", 1
    )[0]
    assert '.put("symbols", JSONArray().put("AUTO"))' in block
    assert 'put("symbols", JSONArray().put(botConfig.symbol))' not in block
    assert 'TradingSafetyLimits.MAX_CONCURRENT_POSITIONS' in block
    assert 'TradingSafetyLimits.MAX_DAILY_LOSS_PERCENT' in block
    assert 'sendBridgeCommand(bridgeClient, action, config' in BOT_WORKSTATION
    dashboard = (ROOT / "app/src/main/java/com/example/ui/bot/BotTradingDashboard.kt").read_text(encoding="utf-8")
    assert "onClosePosition" in dashboard and "onPlaceOrder" in dashboard
    assert "onLogout" in dashboard and "onSwitchAccount" in dashboard


VIEWMODEL = (ROOT / "app/src/main/java/com/example/ui/DestinedFXViewModel.kt").read_text(encoding="utf-8")
HOME_PATH = ROOT / "app/src/main/java/com/example/ui/HomeDashboardTab.kt"
HOME = HOME_PATH.read_text(encoding="utf-8") if HOME_PATH.exists() else None
SCREENS = (ROOT / "app/src/main/java/com/example/ui/DestinedFXScreen.kt").read_text(encoding="utf-8")
APP_SHELL = (ROOT / "app/src/main/java/com/example/ui/DestinedFXApp.kt").read_text(encoding="utf-8")
BRIDGE_CLIENT = (ROOT / "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
WORKER = (ROOT / "managed-worker/worker.py").read_text(encoding="utf-8")
EA = (ROOT / "mt5-ea/DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
BRIDGE_API = (ROOT / "bridge/app.py").read_text(encoding="utf-8")
ANALYZER_CLIENT = (ROOT / "app/src/main/java/com/example/data/market/BiquoteService.kt").read_text(encoding="utf-8")
MARKET_REPOSITORY = (ROOT / "app/src/main/java/com/example/data/market/MarketDataRepositoryImpl.kt").read_text(encoding="utf-8")
BIQUOTE_BRIDGE = (ROOT / "bridge/biquote_client.py").read_text(encoding="utf-8")
BOT_WORKSTATION = (ROOT / "app/src/main/java/com/example/ui/workstations/BotWorkstation.kt").read_text(encoding="utf-8")
ANALYZER_UI = (ROOT / "app/src/main/java/com/example/ui/SimplifiedAnalyzerTab.kt").read_text(encoding="utf-8")
ANALYZER_EA = (ROOT / "mt5-ea/AnalyzerMarketFeedEA.mq5").read_text(encoding="utf-8")
LOGIN_MODEL = (ROOT / "app/src/main/java/com/example/ui/bot/BrokerLoginModel.kt").read_text(encoding="utf-8")
BROKER_FLOW = (ROOT / "app/src/main/java/com/example/ui/bot/MetaTraderBrokerFlow.kt").read_text(encoding="utf-8")
SERVER_CATALOG = (ROOT / "bridge/mt5_server_catalog.py").read_text(encoding="utf-8")
APP_CATALOG = (ROOT / "app/src/main/java/com/example/data/broker/Mt5ServerCatalog.kt").read_text(encoding="utf-8")
ACCOUNT_FLOW = (ROOT / "app/src/main/java/com/example/ui/bot/Mt5AccountFlow.kt").read_text(encoding="utf-8")
LINUX_SLOT_WORKER = (ROOT / "scripts/linux-host/linux-slot-worker.py").read_text(encoding="utf-8")


def test_mt5_login_is_trade_only_and_server_must_come_from_real_terminal_catalog():
    assert "INVESTOR" not in LOGIN_MODEL
    assert "Investor" not in BROKER_FLOW
    assert "AccessType.TRADE" in LOGIN_MODEL
    assert "mt5_type_trade_only" in BROKER_FLOW
    assert "serverSelectionVerified" in BROKER_FLOW
    assert "server_results" in BROKER_FLOW or "serverResults" in BROKER_FLOW
    assert "OfflineMt5ServerCatalog.forBroker" in BROKER_FLOW
    assert "Type exact server name" not in BROKER_FLOW
    assert "Type the exact server from your broker account" in ACCOUNT_FLOW
    assert "Server not listed? Open the list and choose" in ACCOUNT_FLOW
    assert "/v1/mt5/server-catalog" in BRIDGE_CLIENT
    assert "Config" in SERVER_CATALOG and "servers.dat" in SERVER_CATALOG
    assert 'name.lower() != "servers.dat"' in LINUX_SLOT_WORKER


def test_mt5_login_credentials_and_mode_are_passed_through_to_the_same_terminal():
    login = WORKSTATION.split("onSignIn = { typedLogin, typedPassword, typedServer, save ->", 1)[1][:4000]
    assert "val mode = mt5Mode" in login
    assert 'val profile = "${brand}_$mode"' in login
    assert "mt5Client(profile, mode, brand)" in login
    assert "login = typedLogin" in login and "server = typedServer" in login
    assert "accountMode = form.mode.name" in BACKEND
    assert "login = form.login.trim()" in BACKEND
    assert "password = form.password" in BACKEND
    assert "server = form.server.trim()" in BACKEND
    assert "require(login.brokerBrand == brokerBrand && login.accountMode == accountMode)" in BRIDGE_CLIENT
    assert "Login={account['login']}" in WORKER
    assert "Server={account['server']}" in WORKER
    assert "Password={login_password(account)}" in WORKER
    assert "InpExpectedLogin={account['login']}" in WORKER
    assert "InpExpectedServer={account['server']}" in WORKER
    assert "InpExpectedAccountMode={expected_mode}" in WORKER
    assert "[Common]" in WORKER and "[Inputs]" in WORKER
    assert "InpBridgeURL={bridge_url}" in WORKER
    assert "ExpertParameters=DestinedFXTraderEA.set" in WORKER
    assert "AccountIdentityMatches()" in EA and "BrokerAccountMode()" in EA


def test_mt5_profile_switch_is_blocked_without_logout_and_home_has_no_bypass():
    # Browsing/selecting another broker/mode is always allowed (refusing
    # selection while callers ignored the result diverged the persisted
    # profile and trapped sign-in behind a stale active account). The
    # switch itself is enforced at sign-in by the shared switch policy:
    # flat/stopped active account is signed out first, anything else
    # fails closed with the on-screen SIGN OUT ACTIVE ACCOUNT action.
    profile_selection = VIEWMODEL.split("fun selectMt5AccountProfile", 1)[1].split(
        "fun selectMt5Mode", 1
    )[0]
    mode_selection = VIEWMODEL.split("fun selectMt5Mode", 1)[1].split(
        "fun selectScreen", 1
    )[0]
    assert "getMT5BridgeAccountAppToken(currentProfile).isNotBlank()" not in profile_selection
    assert "getMT5BridgeAccountAppToken(currentProfile).isNotBlank()" not in mode_selection
    assert "activeAccountSwitchDecision(" in BRIDGE_CLIENT
    assert "AUTO_SWITCH_SAFE" in BRIDGE_CLIENT
    assert "SIGN OUT ACTIVE ACCOUNT" in BRIDGE_CLIENT
    assert "SIGN OUT ACTIVE ACCOUNT" in WORKSTATION
    if HOME is not None:
        assert "selectedMt5ProfilePaired" in HOME
        assert "enabled = !selectedMt5ProfilePaired" in HOME
    assert WORKSTATION.count("stopAndRevokeManagedMt5ForSwitch(") >= 2
    assert "revocationPending = { requireNotNull(previousBridge).isRevocationPending() }" in WORKSTATION
    assert "revoke = { requireNotNull(previousBridge).revoke() }" in WORKSTATION
    assert WORKSTATION.index("stopAndRevokeManagedMt5ForSwitch(") < WORKSTATION.index(
        "revoke = { requireNotNull(previousBridge).revoke() }"
    )
    switch_helper = WORKSTATION.split("internal suspend fun stopAndRevokeManagedMt5ForSwitch(", 1)[1].split("@Composable", 1)[0]
    assert "if (!revocationPending())" in switch_helper
    assert switch_helper.index("stopAndConfirm()") < switch_helper.index("revoke()")
    revoke_client = BRIDGE_CLIENT.split("suspend fun revoke()", 1)[1].split("private fun gateFailure", 1)[0]
    assert '"/v1/app/pairing/revocation-status"' in revoke_client
    assert '"/v1/app/pairing"' in revoke_client and '"REVOKED"' in revoke_client
    assert "delay(1_000L)" in revoke_client
    # Revoking clears every profile copy of the shared pairing token, and
    # only after the REVOKED/terminal-stopped confirmation.
    assert "clearAllProfilePairingCopies()" in revoke_client
    assert revoke_client.index('"REVOKED"') < revoke_client.index("clearAllProfilePairingCopies()")
    assert "clearMT5BridgeAccountAppToken(slot)" in BRIDGE_CLIENT
    assert "def pairing_revocation_status" in BRIDGE_API
    assert "terminal_stopped':status=='REVOKED'" in BRIDGE_API
    assert "allow_revoked=True" in BRIDGE_API
    assert "row['revocation_pending']" in BRIDGE_API and "revocation_pending=1" in BRIDGE_API


def test_mt5_stop_closes_bot_owned_positions_orders_and_retries_for_both_modes():
    assert 'action=="STOP"||action=="EMERGENCY_STOP"' in EA
    assert "StopAndCloseBotTrades(outcome,msg)" in EA
    assert "AttemptBotStopCloseout(outcome,message)" in EA
    assert "RetryPendingStopCloseout();" in EA
    assert "PersistStopCloseoutIntent(true)" in EA and "GlobalVariablesFlush()" in EA
    assert "CountBotExposure(remainingPositions,remainingOrders)" in EA
    assert "AccountIdentityMatches()" in EA and "BrokerAccountMode()" in EA
    assert "botPositions.isEmpty() && botOrders.isEmpty()" in WORKSTATION



def test_analyzer_uses_only_anonymous_biquote_quotes_candles_and_native_chart():
    assert 'DEFAULT_BASE_URL = "https://biquote.io"' in ANALYZER_CLIENT
    assert "suspend fun getLatest(symbols: List<String>)" in ANALYZER_CLIENT
    assert 'builder.addQueryParameter("symbols", it)' in ANALYZER_CLIENT
    assert "suspend fun getCandles(" in ANALYZER_CLIENT
    assert "/hubs/tick" in ANALYZER_CLIENT
    assert '"Subscribe"' in ANALYZER_CLIENT and '"ReceiveTick"' in ANALYZER_CLIENT
    assert "MT5AnalyzerMarketFeedClient" not in ANALYZER_UI
    assert "MT5RemoteBridgeClient" not in ANALYZER_UI
    assert "selectedMt5Profile" not in ANALYZER_UI
    assert "MT5AnalyzerMath" in ANALYZER_UI
    assert "AnalyzerLevel" in ANALYZER_UI
    assert "analyzerPublicQuote" in ANALYZER_UI
    assert "AnalyzerCandlestickChart" in ANALYZER_UI
    assert "MT5_TERMINAL" not in ANALYZER_UI
    assert "TradingView" not in ANALYZER_UI
    assert "MT5AnalyzerMarketFeedClient" not in MARKET_REPOSITORY
    assert "MT5RemoteBridgeClient" not in MARKET_REPOSITORY
    assert "Deriv public WebSocket" not in MARKET_REPOSITORY
    assert 'MutableStateFlow("BIQUOTE")' in MARKET_REPOSITORY
    assert "biquoteService.getLatest" in MARKET_REPOSITORY
    assert "biquoteService.getCandles" in MARKET_REPOSITORY
    candle_method = MARKET_REPOSITORY.split("override suspend fun getCandles", 1)[1].split(
        "override suspend fun getLatestTick", 1
    )[0]
    assert "verifiedMt5Snapshot" not in candle_method
    assert "oandaProvider" not in candle_method
    assert "derivMarketDataGateway" not in candle_method


def test_biquote_bridge_is_anonymous_batch_cached_and_has_ohlc_route():
    assert 'BASE_URL = "https://biquote.io"' in BIQUOTE_BRIDGE
    assert 'router = APIRouter(prefix="/api/biquote"' in BIQUOTE_BRIDGE
    assert 'response = await client.get(path, params=params, headers={"Accept": "application/json"})' in BIQUOTE_BRIDGE
    assert '[("symbols", value) for value in clean]' in BIQUOTE_BRIDGE
    assert '"/api/latest"' in BIQUOTE_BRIDGE
    assert 'f"/api/{clean_symbol}/ohlc"' in BIQUOTE_BRIDGE
    assert '@router.get("/latest")' in BIQUOTE_BRIDGE
    assert '@router.get("/ohlc")' in BIQUOTE_BRIDGE
    assert "API_KEY" not in BIQUOTE_BRIDGE and "Authorization" not in BIQUOTE_BRIDGE
    assert "app.include_router(biquote_router)" in BRIDGE_API


def test_bot_prices_are_biquote_but_account_and_order_commands_remain_mt5_execution():
    assert "marketTickers by viewModel.tickers.collectAsStateWithLifecycle()" in BOT_WORKSTATION
    assert 'Text("LIVE MARKET PRICES"' in BOT_WORKSTATION
    assert "currentBrokerSnapshot?.brokerQuotes" not in BOT_WORKSTATION
    assert "phoneOrderQuote = marketTickers.values" in BOT_WORKSTATION
    assert "val selectedStopQuote = selectedStopPosition?.let" in BOT_WORKSTATION
    assert "client.command(" in BOT_WORKSTATION
    assert 'ManagedMt5AccountMetrics(currentBrokerSnapshot, "account")' in BOT_WORKSTATION


def test_offline_server_catalog_covers_all_requested_mt5_brokers_and_save_thresholds():
    # Broker selector is locked to exactly four brokers; anything else goes through Manual / Custom Server.
    # Catalog moved to Mt5ServerCatalog.kt; UI selector locked to 4 brokers
    # (Mt5BotBrokerIds in Mt5AccountFlow.kt) even though catalog data also
    # carries XS rows that the picker never offers.
    assert 'val Mt5BotBrokerIds = listOf("DERIV", "FBS", "EXNESS", "HFM")' in ACCOUNT_FLOW
    # Simple login only: Demo list + Live list, no extra picker surface.
    for removed in ("SAVED ACCOUNTS", "8 SLOTS", "ADD ANOTHER ACCOUNT",
                    "mt5_broker_search", "mt5_saved_", "mt5_add_account",
                    "mt5_save_password", "Save password on this phone",
                    "mt5BrokerSupportNote", "mt5_support_note",
                    "MT4/MT5 account sign-in", "mt5_platform_mt4"):
        assert removed not in ACCOUNT_FLOW, removed
    assert 'testTag("mt5_${mode.lowercase()}_list")' in ACCOUNT_FLOW
    for broker in ("DERIV", "EXNESS", "FBS", "HFM"):
        assert f'"{broker}" to listOf(' in APP_CATALOG
    for removed in ("FTMO", "ICMARKETS", "PEPPERSTONE", "XM", "TICKMILL", "OCTAFX", "ROBOFOREX", "OANDA", "FOREXCOM"):
        assert f'"{removed}" to listOf(' not in APP_CATALOG
    for value in (
        "Deriv-Demo", "Deriv-Server", "Deriv-Server-03",
        "DerivSVG-Server", "DerivSVG-Server-02", "DerivSVG-Server-03",
        "Exness-MT5Trial", "Exness-MT5Trial10", "Exness-MT5Real10",
        "Exness-MT5Trial2", "Exness-MT5Trial17", "Exness-MT5Real",
        "Exness-MT5Real51",
        "FBS-Demo", "FBS-Real",
        "HFMarketsGlobal-Demo", "HFMarketsGlobal-Live1",
    ):
        assert value in APP_CATALOG
    assert "form.server.trim().length >= 4" in BROKER_FLOW
    assert "needle.length < 2" in LOGIN_MODEL
    # Login must never be blocked by account-number or password length; only a blank server disables SAVE SERVER.
    assert "form.login.length >= 5" not in BROKER_FLOW
    assert "form.password.length >= 4" not in BROKER_FLOW
    assert "enabled = form.server.isNotBlank() && !busy," in BROKER_FLOW
    assert "secrets.saveManagedMT5AccountServer(saveProfileKey, candidate)" in BROKER_FLOW
    assert "val saveProfileKey = activeMt5ProfileKey" in BROKER_FLOW


# Locked spec: 3 tabs only (Analyzer | Bot | Trade Review) — MEMORY.md /
# memory/topics/destinedfx.md design rule and README "Three tabs only".
def test_home_removed_bottom_nav_has_three_locked_tabs():
    assert not HOME_PATH.exists()
    assert "object Home" not in SCREENS
    assert "get() = listOf(Analyzer, Bot, TradeReview)" in SCREENS
    assert "object Watchlist" not in SCREENS and "object Trades " not in SCREENS
    assert "MutableStateFlow<DestinedFXScreen>(DestinedFXScreen.Analyzer)" in VIEWMODEL
    assert "HomeDashboardTab" not in APP_SHELL
    assert "DestinedFXScreen.Home" not in APP_SHELL


def test_login_persists_profile_only_after_bridge_verifies_and_fbs_signs_in():
    register = BRIDGE_CLIENT.split("suspend fun registerManagedAccount(", 1)[1].split(
        "suspend fun pair(", 1
    )[0]
    # FBS demo/live sign in through the same path: no brand submit-block
    # anywhere in the form, workstation gate or bridge client.
    assert 'require(brokerBrand != "FBS")' not in register
    assert "mt5BrokerSubmitBlocked" not in ACCOUNT_FLOW
    assert "mt5BrokerSubmitBlocked" not in WORKSTATION
    assert "NOT SUPPORTED YET" not in ACCOUNT_FLOW
    assert "FBS sign-in is not available" not in ACCOUNT_FLOW + WORKSTATION
    # Wrong password must not overwrite the saved slot: the only save is
    # inside persistPendingProfile, invoked after the login POST (or the
    # verified already-active 409), never before it.
    assert register.index('request("POST", "/v1/app/login"') < register.index(
        "pendingVerifiedProfile = pendingProfile"
    )
    assert BRIDGE_CLIENT.count("saveManagedMT5AccountProfile(") == 1
    assert "persistPendingProfile(pending)" in BRIDGE_CLIENT
    assert "managedMT5CredentialGeneration(login.trim(), exactServer, password)" in register
    # FBS form is fully enabled (login, masked password, server dropdown /
    # custom exact server, save, SIGN IN), locked only while busy.
    assert ACCOUNT_FLOW.count("enabled = !busy") >= 5
    assert "PasswordVisualTransformation()" in ACCOUNT_FLOW
    # No tested/not-tested labels in the login UI; exact-server guidance only.
    assert "Demo tested" not in ACCOUNT_FLOW
    assert "Not tested yet" not in ACCOUNT_FLOW
    assert "mt5PlatformBlockMessage" in ACCOUNT_FLOW
    assert "PLATFORM_MT4_UNSUPPORTED" in BRIDGE_CLIENT
    assert "Reconnecting…" not in WORKSTATION.split("internal fun friendlyMt5LoginError", 1)[1].split("private fun LoginField", 1)[0].replace('generic "Reconnecting…"', "")
    # Exact masked connect error: managed job error (SERVER_NOT_FOUND /
    # servers.dat) surfaces first in state() and maps to the exact human
    # message, with login IDs masked; definitive errors are not retried.
    assert "mt5ManagedJobError(" in BRIDGE_CLIENT
    assert "maskedMt5ErrorDetail" in BRIDGE_CLIENT
    assert "SERVER_NOT_FOUND" in WORKSTATION
    assert "Server not found:" in WORKSTATION
    assert "You are not signed in" in WORKSTATION
    # No fake success: profile adoption requires verified connected state
    # (identity-connected includes zero-balance Live; execution gates stay).
    assert "(snapshot.connected || snapshot.identityConnected) &&" in WORKSTATION
    assert "snapshot.terminalOnline &&" in WORKSTATION

def test_session_restore_tries_all_paired_slots_and_timeout_is_not_success():
    bootstrap = (
        ROOT / "app/src/main/java/com/example/ui/SilentBridgeBootstrap.kt"
    ).read_text(encoding="utf-8")
    assert "mt5SessionRestoreCandidates(" in bootstrap
    assert "for (saved in savedLinks())" in bootstrap
    # null is both success and timeout for withTimeoutOrNull: the success
    # boolean must be compared, or a slow terminal stops restore forever.
    assert "{ applyLink(saved) == null } == true" in bootstrap
    assert "{ discoverOnce() == null } == true" in bootstrap
    assert "{ applyLink(saved) } == null" not in bootstrap
    assert "{ discoverOnce() } == null" not in bootstrap


def test_demo_live_toggle_seeds_saved_slot_under_keyed_login_screen():
    assert "androidx.compose.runtime.key(selectedMt5Broker, mt5Mode, accountDeepLinkEpoch)" in WORKSTATION
    toggle = WORKSTATION.split("onModeChange = { mode ->", 1)[1].split(
        "onBack = {", 1
    )[0]
    assert "login = secrets.getManagedMT5AccountLogin(profile)" in toggle
    assert "server = secrets.getManagedMT5AccountServer(profile)" in toggle


def test_telegram_account_deep_link_prefills_login_without_credentials():
    manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert 'android:host="account"' in manifest
    assert 'android:launchMode="singleTop"' in manifest
    main = (ROOT / "app/src/main/java/com/example/MainActivity.kt").read_text(encoding="utf-8")
    # Cold start and warm onNewIntent both accept the link.
    assert main.count("acceptAccountDeepLink") == 2
    assert "pendingAccountSelection" in APPLICATION
    assert "AccountDeepLinkParser.parse" in APPLICATION
    # Pending selection is memory-only: accepting a link never persists the
    # selected profile (Trade Review follows only after verified sign-in).
    accept = APPLICATION.split("fun acceptAccountDeepLink", 1)[1].split(
        "fun clearPendingAccountSelection", 1
    )[0]
    assert "saveSelectedMT5" not in accept
    assert "saveManagedMT5Profile" not in accept
    parser = (
        ROOT / "app/src/main/java/com/example/data/broker/AccountDeepLink.kt"
    ).read_text(encoding="utf-8")
    assert 'setOf("FBS", "EXNESS", "HFM", "DERIV")' in parser
    assert 'setOf("broker", "mode", "server")' in parser
    # Bot consumes once: saved-slot login, link server, blank password,
    # picker skipped; a connected/latched session is never switched.
    consume = WORKSTATION.split("LaunchedEffect(pendingAccountSelection", 1)[1].split(
        "val running = when (broker)", 1
    )[0]
    assert "viewModel.clearPendingAccountSelection()" in consume
    assert "login = secrets.getManagedMT5AccountLogin(selection.profile)" in consume
    assert "server = selection.server" in consume
    assert 'password = ""' in consume
    assert "showAccountPicker = false" in consume
    assert "if (connected || sessionLatched)" in consume
    assert "registerManagedAccount" not in consume


def test_catalogue_seed_is_automatic_and_no_upload_ui_or_password_resend():
    # Everything inside the app: bundled catalogue seed installs in the
    # bridge before sign-in; no external file/upload step in the app.
    assert "ensure_catalogue_seed" in BRIDGE_API
    assert "_ensure_catalogue_seed(" in BRIDGE_API
    assert 'testTag("upload_servers_dat")' not in ACCOUNT_FLOW
    assert "onUploadServersDat" not in ACCOUNT_FLOW + WORKSTATION
    assert "uploadServersDat" not in BRIDGE_CLIENT
    assert "tap SIGN IN again" in WORKSTATION
    assert "You are not signed in" in WORKSTATION

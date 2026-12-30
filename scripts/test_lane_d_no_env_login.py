"""Lane D: no-env automatic in-app login parity wiring.

Owner requirement: everything inside the DestinedFX app -- broker select,
Demo/Live, login ID + masked password + exact server -> Connect automatic;
server config bundled/seeded automatically; auto-login/session restore;
no env/manual file/terminal step for the user.
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


WORK = read("app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt")
DASH = read("app/src/main/java/com/example/ui/bot/BotTradingDashboard.kt")
FLOW = read("app/src/main/java/com/example/ui/bot/Mt5AccountFlow.kt")
CATALOG = read("app/src/main/java/com/example/data/broker/Mt5ServerCatalog.kt")
CLIENT = read("app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt")
APP = read("bridge/app.py")
SEED = read("bridge/catalogue_seed.py")
EA = read("mt5-ea/DestinedFXTraderEA.mq5")


def test_scan_only_start_reachable_in_app():
    # Button -> workstation -> config scan_only=true (was always false).
    assert 'testTag("bot_start_scan_only")' in DASH
    # Shares START/STOP row (dashboard squeeze fix); label + code state
    # scan-only never places an order.
    assert '"SCAN ONLY"' in DASH
    assert "never places an order" in DASH
    assert "onStartScanOnly" in DASH and "onStartScanOnly" in WORK
    assert 'runBotCommand("START", scanOnly = true)' in WORK
    assert '.put("scan_only", scanOnly)' in WORK
    assert '.put("scan_only", false)' not in WORK
    # Scan proves the whole universe, not one selected symbol.
    assert 'if (scanOnly) JSONArray().put("AUTO")' in WORK
    # No typed LIVE confirmation / demo arming for scan-only, either layer.
    assert "scanOnly: Boolean = false" in DASH
    assert "!scanOnly && (selectedMode.equals" in DASH
    assert 'if (accountMode == "DEMO" && !scanOnly)' in CLIENT
    # Lane I: second state() dropped; same gate runs on the fresh snapshot.
    assert "gateFailure(fresh, requireLiveAuthorization = !scanOnly, scanOnly = scanOnly)" in CLIENT
    # Zero-balance Live: identity-connected scan path, execution unchanged.
    assert "identityConnected" in CLIENT and "identityConnected" in DASH
    assert "scanPath && snapshot.identityConnected" in WORK
    # RESUME of a scan-only bot carries terminal-reported scan_only.
    assert 'JSONObject().put("scan_only", true)' in WORK
    assert "snapshot.scanOnly" in WORK


def test_scan_only_bridge_and_ea_gates():
    # Bridge: proof/live/balance/trade-permission exempt scan-only only;
    # RESUME exemption is claim/heartbeat-verified, not app-asserted.
    assert "_scan_only=(x.config.get('scan_only') is True and" in APP
    assert "(x.action=='START' or _claim.get('scan_only') is True))" in APP
    assert "(x.action=='START' or _beat_scan_only)" in APP
    assert "'scan_only':claim.get('scan_only') is True" in APP
    # EA: claim reports scan_only; Place still refuses every order.
    assert '\\"scan_only\\":%s' in EA
    # Claim carries scan_only before daily_pnl/scanner (field order grew).
    assert 'g_scanOnly?"true":"false",dailyPnlJson' in EA
    assert "AplusScannerJson());" in EA
    assert "SCAN_ONLY: zero-balance LIVE mode; no order submitted" in EA


def test_server_search_in_login_dropdown():
    assert "fun searchLabels(" in CATALOG
    assert 'testTag("mt5_server_search")' in FLOW
    # Simple login searches the mode-scoped catalogue rows in place.
    assert "val visibleServers = remember(brand, mode, serverQuery)" in FLOW
    assert "servers.filter { it.lowercase()" in FLOW
    assert "visibleServers.forEach" in FLOW
    # Typed exact server remains available alongside search.
    assert 'testTag("mt5_server_custom_option")' in FLOW
    assert 'testTag("mt5_server_custom_field")' in FLOW


def test_fbs_mt4_block_message_is_mode_aware():
    assert "fun mt5PlatformBlockMessage(brand: String, server: String, mode: String" in FLOW
    assert "FBS Demo MT5 account (server FBS-Demo)" in FLOW
    assert "FBS Live MT5 account (server FBS-Real)" in FLOW
    assert "mt5PlatformBlockMessage(brand, server, mode)" in FLOW
    assert "mt5PlatformBlockMessage(brand, server, mode)" in WORK
    # Bridge + client messages are mode-aware too, password never sent.
    assert "_mt5_kind='demo' if (x.account_mode or '').upper()=='DEMO' else 'live'" in APP
    assert "Password was not stored or sent" in APP
    assert "Password was not sent" in CLIENT


def test_no_env_catalogue_seed_before_sign_in():
    # Bundled seed installs at startup and before every login attempt,
    # with default Wine-root discovery (no operator env required).
    assert "_ensure_catalogue_seed,'startup'" in APP
    assert "_ensure_catalogue_seed('login')" in APP
    assert APP.index("_ensure_catalogue_seed('login')") < APP.index(
        "_claim_pre,_prof_pre=_file_claim_match(brand,x.account_mode")
    assert "def default_terminal_root()" in SEED
    assert 'Path("drive_c") / "Program"' in SEED
    assert "terminal64.exe" in SEED
    # MT4 gate runs before seeding/storage: password neither stored nor sent.
    assert APP.index("is_mt4_only_server(brand,x.server)") < APP.index(
        "_ensure_catalogue_seed('login')")
    # The app has no catalogue upload / env / manual-file login step.
    assert "servers-dat" not in WORK and "servers-dat" not in FLOW
    assert "System.getenv" not in CLIENT


def test_saved_slot_persist_after_verify_and_restore():
    # Slot written only on connected identity-matched snapshot (zero
    # balance included); queued/accepted alone never persists.
    assert "pendingVerifiedProfile = pendingProfile" in CLIENT
    assert "persistPendingProfile(pending)" in CLIENT
    assert "balance >= 0.0" in CLIENT
    # Restore: saved login/server reseed the login screen per slot.
    assert "getManagedMT5AccountLogin(profile)" in WORK
    assert "getManagedMT5AccountServer(profile)" in WORK
    assert "getManagedMT5AccountRegistry" in read(
        "app/src/main/java/com/example/security/SecretsManager.kt")


def test_password_blank_on_mode_switch_and_mt4_not_sent():
    # Password state is keyed by brand+mode and starts blank; platform
    # switch and MT4 server selection clear it; sign-in stays disabled.
    assert 'var password by remember(brand, mode) { mutableStateOf("") }' in FLOW
    assert "key(selectedMt5Broker, mt5Mode, accountDeepLinkEpoch)" in WORK
    assert "if (Mt5ServerCatalog.isMt4OnlyServer(brand, option)) password = \"\"" in FLOW
    # Blocked = MT4-only OR catalogue mode mismatch (stronger than before).
    assert "val blocked = platformBlocked || modeMismatch" in FLOW
    assert "enabled = !busy && !blocked" in FLOW
    assert "val canSubmit = !blocked" in FLOW
    # Client platform gate runs before any network/password use.
    assert CLIENT.index("isMt4OnlyServer(brokerBrand, exactServer)") < CLIENT.index(
        "val configuredOrigin = baseUrl()")

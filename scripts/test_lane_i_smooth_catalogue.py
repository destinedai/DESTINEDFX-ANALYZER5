"""Lane I: smooth/fast fixes + catalogue hint fixes (wiring).

1. App OkHttp 5 s call timeout vs bridge 15 s /v1/app/commands route
   (EA ack wait ~10 s): per-request 20 s budget for that route only.
2. START double state() before POST: second dropped, fresh reused,
   both gates kept.
3. Login probeHealth skip when saved Funnel origin + pairing present;
   rediscovery on failure via the existing one-retry path.
4. Sign-in stage text after ~3 s ("WAKING CONNECTION...").
5. Catalogue hints: no invented broker-name Demo/Live fallback,
   SavedAccountsPanel/BrokerLoginSpec hints filter mode/platform
   (no FBS-Real-5 MT4 as LIVE hint), HFMarketsGlobal-Live21 added
   from the official HFM connect page.
STOP semantics are intentionally unchanged in this lane.
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


CLIENT = read("app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt")
WORK = read("app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt")
FLOW = read("app/src/main/java/com/example/ui/bot/Mt5AccountFlow.kt")
CATALOG = read("app/src/main/java/com/example/data/broker/Mt5ServerCatalog.kt")
SPEC = read("app/src/main/java/com/example/data/broker/BrokerLoginSpec.kt")
MODEL = read("app/src/main/java/com/example/ui/bot/BrokerLoginModel.kt")
PANEL = read("app/src/main/java/com/example/ui/workstations/SavedAccountsPanel.kt")
VERIFIER = read("app/src/main/java/com/example/data/broker/BrokerEndpointVerifier.kt")
BRIDGE = read("bridge/app.py")


def test_commands_route_timeout_outlasts_bridge():
    # Bridge side unchanged: 15 s route timeout for commands only.
    assert "_timeout=15.0 if (request.method.upper()=='POST'" in BRIDGE
    assert "request.url.path=='/v1/app/commands') else 5.0" in BRIDGE
    # App side: 20 s commands/login, 15 s state, 5 s elsewhere
    # (v1.0.93: 5 s login/state cut FBS Live as "connection closed").
    assert "internal fun callTimeoutSecondsFor(method: String, path: String): Long" in CLIENT
    assert 'route == "/v1/app/commands" -> 20L' in CLIENT
    assert 'route == "/v1/app/login" -> 20L' in CLIENT
    assert 'route == "/v1/app/state" -> 15L' in CLIENT
    assert "val callTimeout = callTimeoutSecondsFor(method, path)" in CLIENT
    assert ".callTimeout(callTimeout, TimeUnit.SECONDS).build()" in CLIENT
    # Base client stays fast for every other route.
    assert ".writeTimeout(5, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS)" in CLIENT


def test_start_single_state_before_post_gates_kept():
    start_block = CLIENT.split('else if (action in setOf("START", "RESUME", "PAUSE"))')[1]
    start_block = start_block.split('if (action == "START") {')[0]
    # Exactly one state() round trip in the START/RESUME/PAUSE gate path.
    assert start_block.count("try { state() }") == 1, start_block.count("try { state() }")
    # Both gates still run, on the same fresh snapshot.
    assert "gateFailure(\n                fresh," in start_block
    assert "gateFailure(fresh, requireLiveAuthorization = !scanOnly, scanOnly = scanOnly)" in start_block
    assert "gateFailure(latest" not in CLIENT
    # LIVE confirmation + demo arming gates unchanged.
    assert "LIVE_CONFIRMATION_REQUIRED: press CONFIRM REAL TRADE" in start_block
    assert 'if (accountMode == "DEMO" && !scanOnly)' in start_block
    assert "!fresh.liveAuthorized && !scanOnly" in start_block


def test_login_probe_skip_saved_funnel_pairing_rediscovery_on_retry():
    assert "internal fun isSavedFunnelOrigin(raw: String): Boolean" in CLIENT
    assert 'host.endsWith(".ts.net")' in CLIENT
    assert "if (!forceRediscovery && current != null && isSavedFunnelOrigin(current) && hasAnyProfilePairing())" in CLIENT
    assert "fun hasAnyProfilePairing(): Boolean" in CLIENT
    # Probe + discovery path still exists for every other case.
    assert "probeHealth(current)" in CLIENT
    assert "refreshMainBridgeDiscovery()" in CLIENT
    # Existing one-retry path forces rediscovery.
    assert "forceBridgeRediscovery: Boolean = false" in CLIENT
    assert "ensureReachableLightningBridge(forceBridgeRediscovery)" in CLIENT
    assert "forceBridgeRediscovery = true" in WORK
    # Stale-origin transport failures reach that retry.
    assert "failure is java.net.UnknownHostException" in WORK
    assert "failure is java.net.ConnectException" in WORK
    # Definitive answers still never auto-retried; transport close is
    # retryable only behind the state() job guard (v1.0.93).
    assert '"BRIDGE_UNREACHABLE", "MAIN_BRIDGE_OFFLINE", "BRIDGE_TRANSPORT_CLOSED"' in WORK
    assert "mt5LoginRetryNeedsJobGuard" in WORK
    assert "activeJobMatchesIdentity" in WORK


def test_sign_in_stage_text_after_3s():
    assert "var slowSignIn by remember { mutableStateOf(false) }" in FLOW
    assert "LaunchedEffect(busy)" in FLOW
    assert "delay(3_000L)" in FLOW
    assert '"WAKING CONNECTION..."' in FLOW
    assert '"SIGNING IN..."' in FLOW
    assert 'testTag("mt5_sign_in_stage")' in FLOW


def test_no_invented_fallback_server_label():
    assert 'listOf("$name-Live")' not in FLOW
    assert 'listOf("$name-Demo")' not in FLOW
    assert "Mt5ServerCatalog.labelsForMode(brand, loginMode, platform)" in FLOW
    # Empty catalogue opens typed exact-server mode.
    assert "mt5ServerIsCustom(brand, mode, initialServer) || servers.isEmpty()" in FLOW


def test_hint_lists_filter_mode_and_platform():
    # SavedAccountsPanel: mode-aware MT5 hints, no substring guessing.
    assert "OfflineMt5ServerCatalog.forBroker(b, loginMode)" in PANEL
    assert 'contains("demo", true)' not in PANEL
    # BrokerLoginSpec: MT4-only excluded at source, mode carried.
    assert ".filter { TradingPlatform.MT5 in it.platforms }" in SPEC
    assert "mode = entry.mode" in SPEC
    assert "val mode: LoginMode? = null" in SPEC
    # ServerOptions.build filters mode + platform when mode is given.
    assert "mode: LoginMode? = null" in MODEL
    assert "TradingPlatform.MT5 in suggestion.platforms" in MODEL
    assert "suggestion.mode == mode" in MODEL
    # Offline search source is mode-filtered MT5 labels, not allLabels.
    assert "Mt5ServerCatalog.labelsForMode(it, mode)" in MODEL


def test_hfm_live21_official_catalogue():
    assert 'live("HFMarketsGlobal-Live21", HFM_CONNECT)' in CATALOG
    assert '"HFMarketsGlobal-Live21", "LIVE", "beeksfx-sgp-ga-1.dcglobalfarm.com", 22101' in VERIFIER
    assert "Live7-Live21" in VERIFIER
    assert "https://www.hfm.com/int/en/platforms/mt5-how-to-connect" in CATALOG


def test_robot_icon_generated_res_builtby_and_fail_loud():
    # CI #3080 root: AGP 9 makes res.srcDir a deprecation ERROR and the
    # generated `java` accessor shadows java.util.Base64, so the build
    # script itself failed to compile before any test/APK task. Generated
    # robot-icon resources must use directories.add plus explicit
    # dependsOn ordering (directories has no builtBy), not only preBuild,
    # and decode must fail loud if assets are missing instead of silently
    # producing zero resources (AAPT/Kotlin unresolved icon).
    gradle = read("app/build.gradle.kts")
    assert "import java.util.Base64" in gradle
    assert "java.util.Base64" not in gradle.replace("import java.util.Base64", "")
    assert not [ln for ln in gradle.splitlines() if ".srcDir(" in ln and not ln.strip().startswith("//")]
    assert 'res.directories.add(' in gradle
    assert "dependsOn(decodeRobotIcon)" in gradle
    assert "(merge|process|package|generate).*Resources|compile.*Kotlin" in gradle
    assert gradle.index("val decodeRobotIcon") < gradle.index("\nandroid {")
    assert "Robot icon assets missing or unexpected" in gradle
    assert "decoded empty" in gradle
    assets = sorted(p.name for p in (ROOT / "app/icon-assets").glob("*.b64"))
    assert len(assets) == 11
    for name in assets:
        assert f'"{name}"' in gradle

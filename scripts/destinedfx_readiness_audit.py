#!/usr/bin/env python3
"""Read-only DestinedFX source and optional live-Bridge readiness audit.

This tool never logs in to a broker, submits a trade, changes host configuration,
or writes credentials. For a live Bridge probe, pass its HTTPS origin with
--bridge-url. For an authenticated app-state read, set
DESTINEDFX_AUDIT_APP_TOKEN in the local environment and pass
--authenticated-state. The token is never printed or persisted.
"""
from __future__ import annotations

import argparse
import json
import math
import os
from pathlib import Path
import re
import sys
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]


def read_text(root: Path, relative: str) -> str:
    try:
        return (root / relative).read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        return ""


def add_check(checks: list[dict[str, Any]], name: str, ok: bool, detail: str) -> None:
    checks.append({
        "name": name,
        "status": "PASS" if ok else "FAIL",
        "ok": bool(ok),
        "detail": detail,
    })


def audit_repository(root: Path = ROOT) -> dict[str, Any]:
    """Check source contracts; this is not a runtime or broker-connection test."""
    checks: list[dict[str, Any]] = []
    market = read_text(root, "app/src/main/java/com/example/data/market/MarketDataRepositoryImpl.kt")
    vm = read_text(root, "app/src/main/java/com/example/ui/DestinedFXViewModel.kt")
    signal = read_text(root, "app/src/main/java/com/example/domain/usecase/impl/SignalGenerationUseCaseImpl.kt")
    analyzer_ui = read_text(root, "app/src/main/java/com/example/ui/SimplifiedAnalyzerTab.kt")
    biquote_android = read_text(root, "app/src/main/java/com/example/data/market/BiquoteService.kt")
    biquote_bridge = read_text(root, "bridge/biquote_client.py")
    analyzer_view_model = read_text(root, "app/src/main/java/com/example/ui/AnalyzerViewModel.kt")
    analyzer_mapping_test = read_text(root, "app/src/test/java/com/example/MT5AnalyzerMathTest.kt")
    analyzer_feed_client = read_text(root, "app/src/main/java/com/example/data/trade/MT5AnalyzerMarketFeedClient.kt")
    analyzer_feed_ea = read_text(root, "mt5-ea/AnalyzerMarketFeedEA.mq5")
    bot_ui = read_text(root, "app/src/main/java/com/example/ui/workstations/BotWorkstation.kt")
    bridge_client = read_text(root, "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt")
    arming = read_text(root, "app/src/main/java/com/example/data/broker/ModeArmingPolicy.kt")
    live_flow = read_text(root, "app/src/main/java/com/example/ui/bot/MetaTraderBrokerFlow.kt")
    live_worker = read_text(root, "managed-worker/worker.py")
    codespaces = read_text(root, "app/src/main/java/com/example/data/codespaces/CodespacesLifecycleClient.kt")
    codespaces_ui = read_text(root, "app/src/main/java/com/example/ui/workstations/CodespacesHostControls.kt")
    bridge = read_text(root, "bridge/app.py")
    broker_directory = read_text(root, "app/src/main/java/com/example/data/broker/BrokerDirectory.kt")
    broker_specs = read_text(root, "app/src/main/java/com/example/data/broker/BrokerLoginSpec.kt")
    linux_slots = read_text(root, "scripts/linux-host/linux-slot-worker.py")
    codespaces_start = read_text(root, "deploy/codespaces/start.sh")
    codespaces_management = read_text(root, "deploy/codespaces/start-management-api.sh")
    codespaces_builder = read_text(root, "scripts/linux-host/build-self-hosted-apk.sh")
    management_api = read_text(root, "backend/app/main.py")
    management_vm = read_text(root, "app/src/main/java/com/example/ui/DestinedFXViewModel.kt")
    management_settings = read_text(root, "app/src/main/java/com/example/ui/SettingsTab.kt")
    android_gradle = read_text(root, "app/build.gradle.kts")
    windows_installer = read_text(root, "managed-worker/windows/install-owner-stack.ps1")
    windows_owner_setup = read_text(root, "managed-worker/windows/OWNER-SETUP.md")
    azure_bootstrap = read_text(root, "deploy/azure-students/cloud-init.yaml")
    broker_matrix = read_text(root, "docs/broker-capability-matrix.md")
    ea = read_text(root, "mt5-ea/DestinedFXTraderEA.mq5")
    readme = read_text(root, "README.md")

    required = {
        "MarketDataRepositoryImpl.kt": market,
        "DestinedFXViewModel.kt": vm,
        "SignalGenerationUseCaseImpl.kt": signal,
        "SimplifiedAnalyzerTab.kt": analyzer_ui,
        "BotWorkstation.kt": bot_ui,
        "MT5RemoteBridgeClient.kt": bridge_client,
        "ModeArmingPolicy.kt": arming,
        "DestinedFXTraderEA.mq5": ea,
        "MT5AnalyzerMarketFeedClient.kt": analyzer_feed_client,
        "AnalyzerMarketFeedEA.mq5": analyzer_feed_ea,
        "README.md": readme,
    }
    missing = [name for name, body in required.items() if not body]
    add_check(
        checks,
        "required project files",
        not missing,
        "All audited source and documentation files are present." if not missing
        else "Missing or unreadable: " + ", ".join(missing),
    )

    timeout_ok = (
        "intervalMs = 1_000L" in market
        and "biquoteService.getLatest" in market
        and "resilientPollingLoop(" in market
    )
    add_check(
        checks,
        "Biquote live polling cadence",
        timeout_ok,
        "The quote repository polls the batched public quote endpoint every second and retries transient failures.",
    )

    refresh_ok = (
        vm.count("withTimeoutOrNull(8_000L)") >= 2
        and 'override val selectedApiSource = MutableStateFlow("BIQUOTE")' in market
        and "BiquoteService" in analyzer_ui
        and "withTimeout(65_000)" in signal
    )
    add_check(
        checks,
        "Analyzer outer refresh and MTF budgets",
        refresh_ok,
        "Analyzer refresh and multi-timeframe candle loads retain bounded timeouts while using the public market-data client.",
    )

    analyzer_math = read_text(root, "app/src/main/java/com/example/ui/MT5AnalyzerMath.kt")
    diagnostics_ok = (
        'DEFAULT_BASE_URL = "https://biquote.io"' in biquote_android
        and "getLatest(symbols: List<String>)" in biquote_android
        and 'builder.addQueryParameter("symbols", it)' in biquote_android
        and "/hubs/tick" in biquote_android
        and '"ReceiveTick"' in biquote_android
        and "getCandles(" in analyzer_ui
        and "connectTickHub(" in analyzer_ui
        and "AnalyzerBrokerCandlestickChart" in analyzer_ui
        and "MT5AnalyzerMarketFeedClient" not in analyzer_ui
        and "MT5RemoteBridgeClient" not in analyzer_ui
        and "publicGateway.latestQuotes" not in analyzer_ui
        and "selectedMt5Profile" not in analyzer_ui
        and "BIQUOTE" in market
        and "MT5RemoteBridgeClient" not in market
        and "fetchActiveSymbols" not in market
        and "Deriv public WebSocket" not in market
        and "biquoteService.getLatest" in market
        and "biquoteService.getCandles" in market
        and 'BASE_URL = "https://biquote.io"' in biquote_bridge
        and "app.include_router(biquote_router)" in bridge
    )
    add_check(
        checks,
        "Analyzer Biquote-only market-data separation",
        diagnostics_ok,
        "The Analyzer and live quote repository use Biquote REST/SignalR market data independently of MT5 login; MT5 account and order operations remain in the execution path."
    )

    mt5_live_policy_ok = (
        'val isMt5 = identity.path in setOf(ModePath.FBS_MT5, ModePath.EXNESS_MT5, ModePath.HFM_MT5, ModePath.DERIV_MT5)' in arming
        and 'verification.identity != identity' in arming
        and '!isFresh(verification.checkedAtMs, now, freshnessLimit(identity.path))' in arming
        and '!verification.authenticatedSession' in arming
        and '!verification.freshAccountData' in arming
        and '!(verification.freshQuote || verification.freshHeartbeat)' in arming
        and '!verification.accountIdentityMatched' in arming
        and 'request.typedConfirmation != "CONFIRM REAL TRADE"' in arming
        and 'audit(identity, "LIVE_ARMED", true, "EXPLICIT_REAL_TRADE_CONFIRMATION", now)' in arming
        and 'return ModeDecision(true, "LIVE_ARMED", "Explicit REAL trade confirmation is active for this exact MT5 account.")' in arming
        and 'allow_trade = "1" if access_type == "MASTER" else "0"' in live_worker
        and "AllowLiveTrading={allow_trade}" in live_worker
    )
    add_check(
        checks,
        "MT5 LIVE identity-bound confirmation policy",
        mt5_live_policy_ok,
        "MT5 LIVE requires the exact account identity, a fresh authenticated session and account data, a fresh quote or heartbeat, exact CONFIRM REAL TRADE, and MASTER-only worker trading. It does not require a persistent host.",
    )

    bridge_defaults_fail_closed = (
        "os.getenv('BRIDGE_HOST_PROFILE','EPHEMERAL')" in bridge
        and "os.getenv('EXECUTION_STORAGE_DURABLE','false')" in bridge
        and "if not durable_execution_enabled():" in bridge
    )
    add_check(
        checks,
        "fail-closed Bridge host and storage defaults",
        bridge_defaults_fail_closed,
        "An unspecified Bridge is EPHEMERAL and execution is disabled until storage durability is explicitly configured.",
    )


    pairing_ok = (
        "managementIdentityAssertionProvider" in bridge_client
        and '"/v1/owner/bootstrap-code"' in bridge_client
        and "ownerBootstrapCode" in bridge_client
        and "Optional owner bootstrap code (manual recovery)" in bot_ui
    )
    add_check(
        checks,
        "signed-management pairing bootstrap",
        pairing_ok,
        "Public Bridge pairing can request a one-use bootstrap using the signed management identity; "
        "the text field is only a manual recovery fallback.",
    )

    actions_ok = (
        '"/v1/app/commands"' in bridge_client
        and "TRADE_ACTIONS = setOf" in bridge_client
        and "CANCEL_PENDING_SELECTED" in bridge_client
        and "CANCEL_EA_PENDING" in bridge_client
        and "CLOSE_POSITION_SELECTED" in bridge_client
        and "CLOSE_ALL" in bridge_client
        and "trade.Buy(" in ea and "trade.Sell(" in ea
        and "AccountIdentityMatches()" in ea
        and "HEARTBEAT_STALE_SECONDS" in ea
        and "RiskDayOK()" in ea
        and "PersistOrderState()" in ea
    )
    add_check(
        checks,
        "MT5 EA order and management path",
        actions_ok,
        "The app queues START/STOP/Pause/Resume and position-management commands; "
        "the EA owns new Buy/Sell submissions and checks identity, heartbeat, risk and its journal.",
    )

    main_registrar = read_text(root, "scripts/host/register_main_bridge.py")
    render_blueprint = read_text(root, "render.yaml")
    main_ea = ea
    bridge_discovery_ok = (
        "@app.post('/bridge/register')" in bridge
        and "async def register_main_bridge" in bridge
        and "@app.get('/bridge/discovery')" in bridge
        and "async def bridge_discovery" in bridge
        and "httpx.Timeout(5.0,connect=3.0)" in bridge
        and "MAIN_REGISTRATION_FILE" in bridge
        and "scripts/host/register_main_bridge.py" in codespaces_start
        and "start_main_registration" in codespaces_start
        and "--interval 20" in codespaces_start
        and "MAIN_BRIDGE_REGISTERED" in main_registrar
        and "default=20" in main_registrar
        and "timeout=5" in main_registrar
        and "suspend fun refreshMainBridgeDiscovery()" in bridge_client
        and "$support/bridge/discovery" in bridge_client
        and "delay(5_000L)" in bot_ui
        and "startRepositoryCodespace()" in bot_ui
        and "WAKE MAIN BRIDGE" in bot_ui
        and "managed_bridge_url" not in bot_ui
        and "SAVE BRIDGE URL" not in bot_ui
        and "START HOST" not in codespaces_ui
        and "DISCOVER BRIDGE URL" not in codespaces_ui
        and "MainExecutionLeaseReady()" in main_ea
        and "g_lastMainDiscoveryCheck>=20" in main_ea
        and "CONTROL_URL + \"/bridge/discovery\"" in linux_slots
        and "MAIN_DISCOVERY_REFRESH_SECONDS = 20.0" in linux_slots
        and "LIVE_EXECUTION_ENABLED" in render_blueprint
        and "BRIDGE_ROLE" in render_blueprint
        and "value: SUPPORT" in render_blueprint
        and "CREDENTIALS_FERNET_KEY" not in render_blueprint
        and "WORKER_BOOTSTRAP_TOKEN" not in render_blueprint
        and "AUTO_PAIR_ON_BOOT" not in render_blueprint
        and "expected_forwarded_host" in bridge
    )
    add_check(
        checks,
        "automatic Codespaces Main discovery and Render Support registration",
        bridge_discovery_ok,
        "Codespaces registers its verified port-8000 URL to Render every 20 seconds; the app, EA and Linux worker re-discover through the bounded Render endpoint, and no Bridge URL entry control is exposed.",
    )
    add_check(
        checks,
        "automatic Codespaces Management API discovery and owner bootstrap",
        (
            "discoverAndSaveManagementApi" in codespaces
            and "codespacesManagementApiOriginCandidates" in codespaces
            and "isCodespacesForwardedManagementApiOrigin(candidate)" in codespaces
            and "api/v1/auth/bridge-verification-key" in codespaces
            and "fetchCodespacesOwnerSetupToken" in codespaces
            and "DESTINEDFX_CODESPACES_HOST_DISCOVERY" in management_vm
            and "DISCOVER MANAGEMENT API" in management_settings
            and "8010" in codespaces_management
            and "pg_ctlcluster" in codespaces_management
            and "start-management-api.sh" in codespaces_start
            and "OWNER_SETUP_TOKEN_FILE" in codespaces_management
            and "api.github.com/user" in management_api
            and 'response.headers["Cache-Control"] = "no-store, private"' in management_api
            and "DESTINEDFX_CODESPACES_HOST_DISCOVERY" in android_gradle
            and "https://$CODESPACE_NAME-8010.$CODESPACE_DOMAIN" in codespaces_builder
        ),
        "START HOST starts the real PostgreSQL-backed Management API on loopback port 8010; the phone discovers the forwarded URL, verifies readiness/EdDSA, and retrieves the one-time owner token only after GitHub confirms the Codespace owner.",
    )

    linux_health_ok = (
        "host = linux_host_report()" in bridge
        and "linux_slot_isolation(host)" in bridge
        and "'VERIFIED' if isolation_verified" in bridge
        and "PER_USER_TERMINAL_ISOLATION_REQUIRED" in bridge
    )
    add_check(
        checks,
        "Linux Bridge configuration reflects root slot attestation",
        linux_health_ok,
        "Linux configuration health must use actual root host-agent isolation evidence, not a hard-coded BLOCKED response.",
    )

    required_mt5 = {"FBS", "EXNESS", "HFM", "DERIV"}
    mt5_routes_ok = all(
        token in broker_directory and token in broker_specs and token in arming
        for token in required_mt5
    ) and all(
        (f"{brand} MT5" in broker_matrix or f"{brand} MT5" in broker_matrix)
        for brand in ("FBS", "Exness", "HFM", "Deriv")
    )
    demo_gate_ok = (
        "OWNER_DEMO_ACCEPTANCE_REQUIRED" in arming
        and "every ManagedMt5Broker" not in broker_specs
        and all(token in broker_matrix and "NOT VERIFIED" in broker_matrix for token in (
            "FBS MT5", "Exness MT5", "HFM MT5", "Deriv MT5"
        ))
    )
    add_check(
        checks,
        "four broker-specific MT5 DEMO paths",
        mt5_routes_ok and demo_gate_ok,
        "FBS, Exness, HFM and Deriv MT5 have distinct route identities; none is marked DEMO-accepted without account-bound evidence.",
    )

    slot_memory_ok = (
        "3 * 1024 ** 3" in linux_slots
        and "INSUFFICIENT_MEMORY_FOR_MT5_SLOT" in linux_slots
        and "memory_slots = max(0, (total - 2 * 1024**3) // (3 * 1024**3))" in codespaces_start
        and "if available < 3 * 1024**3:" in codespaces_start
        and "DESTINEDFX_SLOT_MAX_TERMINALS < 1" in codespaces_start
        and "DESTINEDFX_WORKER_TOKEN_FILE" in codespaces_start
    )
    add_check(
        checks,
        "isolated MT5 host memory floor",
        slot_memory_ok,
        "A terminal slot requires at least 3 GiB currently available memory; smaller hosts receive zero capacity and refuse provisioning.",
    )

    windows_background_host_ok = (
        "New-ScheduledTaskTrigger -AtStartup" in windows_installer
        and "New-ScheduledTaskTrigger -AtLogOn -User $owner" in windows_installer
        and "-User $owner -Password $taskPassword" in windows_installer
        and "LogonType Interactive" not in windows_installer
        and "Task Scheduler" in windows_owner_setup and "Windows DPAPI" in windows_owner_setup
    )
    add_check(
        checks,
        "Windows owner host background startup",
        windows_background_host_ok,
        "The Windows Bridge/worker, backup and health jobs run as the DPAPI owner identity using Task Scheduler password logon at boot and sign-in; real logoff MT5 heartbeat acceptance remains external.",
    )

    azure_host_not_overstated = (
        "BLOCKED_OWNER_RUNTIME_SETUP" in azure_bootstrap
        and "does not install or enable an isolated-slot" not in azure_bootstrap
        and "systemd runtime" in azure_bootstrap
    )
    add_check(
        checks,
        "persistent Azure host is not falsely marked ready",
        azure_host_not_overstated,
        "The Azure bootstrap must remain blocked until its isolated-slot systemd runtime, encrypted credentials and MT5 template are installed.",
    )

    phone_market_order_contract = (
        '"PLACE_MARKET_ORDER"' in bridge_client
        and 'OPENING_ACTIONS' in bridge_client
        and 'marketOrderConfig' in bridge_client
        and 'def issue_market_order_command' in bridge
        and 'if x.action in OPENING_ACTIONS: return issue_market_order_command(x,p)' in bridge
        and 'bool ExecutePhoneMarketOrder(' in ea
        and 'action=="PLACE_MARKET_ORDER"' in ea
        and '"MANUAL-"+requestId' in ea
        and "signal_key" in ea
        and 'mt5_phone_market_order_card' not in bot_ui
        and 'BUY BY MARKET' not in bot_ui
        and 'SELL BY MARKET' not in bot_ui
        and 'TIGHTEN_POSITION_SL' in bridge
        and 'issue_position_stop_command' in bridge
        and 'positionStopTightenConfig' in bridge_client
        and 'mt5_position_stop_tighten_card' in bot_ui
        and 'ExecutePhonePositionStopTighten' in ea
        and 'g_sigCommandId=commandId' in ea
        and 'RetryPhonePositionStopAck()' in ea
    )
    add_check(
        checks,
        "phone MT5 orders and position protection route through the Windows EA",
        phone_market_order_contract,
        "The phone only queues an account-bound, quote/news/risk-validated Bridge command. "
        "The Windows MT5 EA computes volume and submits through its broker-side risk engine; it is never a direct Android broker order.",
    )

    documentation_ok = all(term.lower() in readme.lower() for term in (
        "Analyzer", "Bot", "MT5", "persistent", "Codespaces", "DATA_UNAVAILABLE"
    ))
    add_check(
        checks,
        "operational README coverage",
        documentation_ok,
        "README should describe Analyzer, Bot, MT5, persistent-host limits, Codespaces and data-unavailable behavior.",
    )

    failed = [item["name"] for item in checks if not item["ok"]]
    return {
        "audit": "DestinedFX source readiness",
        "mode": "static_read_only",
        "repository_root": str(root),
        "status": "PASS" if not failed else "FAIL",
        "checks": checks,
        "failed_checks": failed,
        "runtime_boundary": (
            "Static source checks do not prove that Android, a public Bridge, a Codespace, "
            "Wine/MT5, an EA, or a broker account is running."
        ),
    }


def validate_bridge_origin(value: str) -> str:
    raw = value.strip().rstrip("/")
    parsed = urlsplit(raw)
    if (
        parsed.scheme.lower() != "https"
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
        or parsed.path not in ("", "/")
    ):
        raise ValueError("Bridge URL must be a bare HTTPS origin (no credentials, path, query or fragment).")
    host = parsed.hostname.lower()
    if host in {"localhost", "127.0.0.1", "0.0.0.0", "::1", "example.com"}:
        raise ValueError("A public HTTPS Bridge origin is required.")
    return raw


def get_json(url: str, timeout: float, token: str | None = None,
             opener=urlopen) -> tuple[int, dict[str, Any]]:
    headers = {
        "Accept": "application/json",
        "X-Tunnel-Skip-AntiPhishing-Page": "true",
        "User-Agent": "DestinedFX-Readiness-Audit/1.0",
    }
    if token:
        headers["Authorization"] = "Bearer " + token
    request = Request(url, headers=headers, method="GET")
    try:
        response = opener(request, timeout=timeout)
        with response:
            status = getattr(response, "status", response.getcode())
            raw = response.read(128 * 1024)
    except HTTPError as error:
        status = error.code
        raw = error.read(128 * 1024)
    try:
        body = json.loads(raw.decode("utf-8")) if raw else {}
    except (UnicodeError, json.JSONDecodeError):
        body = {}
    return int(status), body if isinstance(body, dict) else {}


def _finite_number(value: Any) -> bool:
    if not isinstance(value, (int, float)) or isinstance(value, bool):
        return False
    try:
        return math.isfinite(float(value))
    except (OverflowError, TypeError, ValueError):
        # Treat oversized or malformed JSON numeric values as invalid input.
        return False


def assess_authenticated_account_state(status: int, body: dict[str, Any]) -> dict[str, Any]:
    """Assess a read-only account snapshot without exposing account identifiers.

    This check proves only that the Bridge currently reports a fresh, identity-
    verified snapshot. It does not authorize or attempt any broker operation.
    """
    managed = body.get("managed_execution")
    account = body.get("account")
    managed = managed if isinstance(managed, dict) else {}
    account = account if isinstance(account, dict) else {}

    age = body.get("heartbeat_age_seconds")
    stale_after = body.get("heartbeat_stale_seconds")
    heartbeat_fresh = (
        _finite_number(age)
        and _finite_number(stale_after)
        and float(age) >= 0
        and float(stale_after) > 0
        and float(age) <= float(stale_after)
    )

    account_mode = str(account.get("account_mode", "UNKNOWN")).strip().upper()
    identity_fields = ("login", "server", "company", "currency")
    identity_present = all(
        isinstance(account.get(field), str) and bool(account[field].strip())
        for field in identity_fields
    )
    # Keep this contract aligned with Android's account snapshot validation:
    # balance/equity plus finite margin and free-margin values must be present.
    financial_snapshot_present = all(
        _finite_number(account.get(field))
        for field in ("balance", "equity", "margin", "free_margin")
    )
    financial_snapshot_positive = (
        financial_snapshot_present
        and float(account["balance"]) > 0
        and float(account["equity"]) > 0
    )
    account_snapshot_complete = identity_present and financial_snapshot_present

    terminal_online = body.get("terminal_online") is True
    terminal_connected = body.get("terminal_connected") is True
    account_identity_verified = body.get("account_identity_verified") is True
    broker_identity_verified = body.get("broker_identity_verified") is True
    pairing_verified = str(body.get("pairing_status", "")).upper() == "PAIRED"
    # The Bridge state contract calls this field "status", not "state".
    managed_status = str(managed.get("status", body.get("managed_state", "UNKNOWN"))).strip().upper()
    worker_status = str(managed.get("worker_status", body.get("worker_status", "UNKNOWN"))).strip().upper()
    managed_state_ready = managed_status == "READY"
    worker_ready = worker_status == "READY"

    # Independently compare the stored Bridge profile with the authenticated
    # terminal snapshot. The source identifiers stay in memory and are never
    # copied into the returned report.
    managed_mode = str(managed.get("account_mode", "UNKNOWN")).strip().upper()
    managed_login = managed.get("requested_login")
    managed_server = managed.get("requested_server")
    account_login = account.get("login")
    account_server = account.get("server")
    managed_login_matches = (
        isinstance(managed_login, str) and bool(managed_login.strip())
        and isinstance(account_login, str) and bool(account_login.strip())
        and managed_login == account_login
    )
    managed_server_matches = (
        isinstance(managed_server, str) and bool(managed_server.strip())
        and isinstance(account_server, str) and bool(account_server.strip())
        and managed_server == account_server
    )
    managed_mode_matches = managed_mode in {"DEMO", "LIVE"} and managed_mode == account_mode
    managed_identity_matches = (
        managed_login_matches and managed_server_matches and managed_mode_matches
    )

    blockers: list[str] = []
    if status != 200:
        blockers.append("APP_STATE_HTTP_NOT_OK")
    if not pairing_verified:
        blockers.append("PAIRING_NOT_VERIFIED")
    if not managed_state_ready:
        blockers.append("MANAGED_ACCOUNT_NOT_READY")
    if not worker_ready:
        blockers.append("MT5_WORKER_NOT_READY")
    if not terminal_online or not terminal_connected:
        blockers.append("TERMINAL_NOT_CONNECTED")
    if not heartbeat_fresh:
        blockers.append("HEARTBEAT_STALE_OR_UNKNOWN")
    if not account_identity_verified:
        blockers.append("ACCOUNT_IDENTITY_NOT_VERIFIED")
    if not broker_identity_verified:
        blockers.append("BROKER_IDENTITY_NOT_VERIFIED")
    if not managed_identity_matches:
        blockers.append("MANAGED_ACCOUNT_IDENTITY_MISMATCH")
    if account_mode not in {"DEMO", "LIVE"}:
        blockers.append("ACCOUNT_MODE_UNKNOWN")
    if not account_snapshot_complete:
        blockers.append("ACCOUNT_SNAPSHOT_INCOMPLETE")
    if financial_snapshot_present and not financial_snapshot_positive:
        blockers.append("ACCOUNT_BALANCE_OR_EQUITY_NON_POSITIVE")

    return {
        "http_status": status,
        "managed_state": managed_status,
        "worker_status": worker_status,
        "managed_state_ready": managed_state_ready,
        "worker_ready": worker_ready,
        "pairing_verified": pairing_verified,
        "terminal_online": terminal_online,
        "terminal_connected": terminal_connected,
        "heartbeat_age_seconds": age if _finite_number(age) else None,
        "heartbeat_stale_seconds": stale_after if _finite_number(stale_after) else None,
        "heartbeat_fresh": heartbeat_fresh,
        "account_mode": account_mode,
        "account_identity_verified": account_identity_verified,
        "broker_identity_verified": broker_identity_verified,
        "managed_login_matches": managed_login_matches,
        "managed_server_matches": managed_server_matches,
        "managed_mode_matches": managed_mode_matches,
        "managed_identity_matches": managed_identity_matches,
        "account_snapshot_complete": account_snapshot_complete,
        "financial_snapshot_positive": financial_snapshot_positive,
        "account_ready": not blockers,
        "blockers": blockers,
    }


def probe_bridge(origin: str, timeout: float = 8.0,
                 app_token: str | None = None, opener=urlopen) -> dict[str, Any]:
    """Read Bridge health/readiness; optionally read sanitized app state."""
    base = validate_bridge_origin(origin)
    results: dict[str, Any] = {"origin": base}
    for label, route in (
        ("health", "/health"),
        ("configuration", "/health/config"),
        ("readiness", "/health/ready"),
    ):
        try:
            status, body = get_json(base + route, timeout, opener=opener)
            item: dict[str, Any] = {"http_status": status}
            for key in (
                "status", "host_profile", "host_lifecycle_status", "public_exposure",
                "database", "managed_execution", "per_user_terminal_isolation",
                "multi_user_terminal_isolation", "linux_host_mode",
                "management_identity_configured", "automatic_pairing_ready",
                "worker_bootstrap_configured", "news_provider_configured",
            ):
                if key in body and isinstance(body[key], (str, int, float, bool)):
                    item[key] = body[key]
            detail = body.get("detail")
            if isinstance(detail, dict):
                code = detail.get("code")
                if isinstance(code, str):
                    item["error_code"] = code[:80]
            results[label] = item
        except (OSError, URLError, TimeoutError, ValueError) as error:
            results[label] = {"error": type(error).__name__}

    ready = results.get("readiness", {})
    health = results.get("health", {})
    results["ready"] = (
        isinstance(ready, dict) and ready.get("http_status") == 200
        and ready.get("status") in {"ready", "ok"}
        and isinstance(health, dict) and health.get("http_status") == 200
    )

    if app_token:
        try:
            status, body = get_json(base + "/v1/app/state", timeout, token=app_token, opener=opener)
            results["authenticated_state"] = assess_authenticated_account_state(status, body)
        except (OSError, URLError, TimeoutError, ValueError) as error:
            results["authenticated_state"] = {
                "account_ready": False,
                "blockers": ["APP_STATE_REQUEST_FAILED"],
                "error": type(error).__name__,
            }
    else:
        results["authenticated_state"] = "not_requested"

    results["runtime_boundary"] = (
        "Read-only account readiness means the Bridge reports a current, identity-verified "
        "account snapshot. It does not authorize or attempt orders, or prove broker execution acceptance."
    )
    return results


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT, help="repository root (default: detected)")
    parser.add_argument("--bridge-url", help="optional live Bridge HTTPS origin; read-only probes only")
    parser.add_argument(
        "--authenticated-state",
        action="store_true",
        help="also GET /v1/app/state using DESTINEDFX_AUDIT_APP_TOKEN from the environment",
    )
    parser.add_argument("--timeout", type=float, default=8.0)
    args = parser.parse_args(argv)
    if args.authenticated_state and not args.bridge_url:
        parser.error("--authenticated-state requires --bridge-url")

    report: dict[str, Any] = audit_repository(args.root.resolve())
    if args.bridge_url:
        token = os.environ.get("DESTINEDFX_AUDIT_APP_TOKEN", "").strip() if args.authenticated_state else ""
        if args.authenticated_state and not token:
            report["live_bridge"] = {"error": "DESTINEDFX_AUDIT_APP_TOKEN is not set in the environment"}
        else:
            try:
                live = probe_bridge(args.bridge_url, timeout=max(1.0, args.timeout), app_token=token or None)
                report["live_bridge"] = live
            except ValueError as error:
                report["live_bridge"] = {"error": str(error)}
    else:
        report["live_bridge"] = "not_checked; pass --bridge-url to probe a live HTTPS Bridge"

    print(json.dumps(report, indent=2, sort_keys=True))
    if report["status"] != "PASS":
        return 2
    if args.bridge_url and not report.get("live_bridge", {}).get("ready", False):
        return 3
    if args.bridge_url and args.authenticated_state:
        state = report.get("live_bridge", {}).get("authenticated_state", {})
        if not isinstance(state, dict) or not state.get("account_ready", False):
            return 4
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

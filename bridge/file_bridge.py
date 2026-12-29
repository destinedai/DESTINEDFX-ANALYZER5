"""Local EA-to-Bridge file transport.

WebRequest is blocked by MT5 under Wine with error 4014. The EA writes a fresh
claim file every poll; this module validates it against the profile that
drive.sh wrote before MT5 started and returns the same state shape as
/v1/host/state.
"""
from __future__ import annotations

import json
import os
import time
from pathlib import Path

FRESH_SECONDS = 15


def read_json(path: str | Path) -> dict | None:
    try:
        value = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError):
        return None
    return value if isinstance(value, dict) else None


def load_profiles(path: str | Path) -> list[dict]:
    value = read_json(path)
    if not value:
        return []
    profiles = value.get("profiles") if isinstance(value.get("profiles"), list) else [value]
    clean: list[dict] = []
    for profile in profiles:
        if not isinstance(profile, dict):
            continue
        broker = str(profile.get("broker", "")).strip().upper()
        mode = str(profile.get("mode", "")).strip().upper()
        login = str(profile.get("login", "")).strip()
        server = str(profile.get("server", "")).strip()
        claim_path = str(profile.get("claim_path", "")).strip()
        command_path = str(profile.get("command_path", "")).strip()
        if broker and mode in ("DEMO", "LIVE") and login and server and claim_path:
            clean.append({
                "profile": broker + "_" + mode,
                "broker": broker,
                "mode": mode,
                "login": login,
                "server": server,
                "claim_path": claim_path,
                "command_path": command_path,
            })
    return clean


def _text(value) -> str:
    return "" if value is None else str(value).strip()


def claim_state(profile: dict, now: float | None = None) -> dict:
    now = time.time() if now is None else float(now)
    claim_path = str(profile.get("claim_path", ""))
    base = {
        "profile": profile.get("profile", ""),
        "broker": profile.get("broker", ""),
        "mode": profile.get("mode", ""),
        "login": "",
        "server": "",
        "account_mode": "",
        "balance": None,
        "equity": None,
        "company": "",
        "currency": "",
        "connected": False,
        "ea_state": "OFFLINE",
        "trading_enabled": False,
        "trade_allowed": False,
        "terminal_trade_allowed": False,
        "mql_trade_allowed": False,
        "account_trade_allowed": False,
        "account_trade_expert": False,
        "mode_match": False,
        "actual_mode": "",
        "claim_ts": None,
        "claim_ts_gmt": None,
        "tick_count": 0,
        "heartbeat_age_seconds": None,
        "open_positions": 0,
        "positions": [],
        "closed_deals": [],
        "margin": None,
        "free_margin": None,
        "margin_level": None,
        "leverage": None,
        "profit": None,
        "sizing": {},
        "scanner": {},
        "symbols": [],
        "orders": [],
        "history_scope": "",
        "managed_positions": 0,
        "live_lease_valid": False,
        "max_concurrent_positions": 0,
        "risk_percent": None,
        "broker_quotes": [],
        "broker_candles": [],
        "scan_symbols": 0,
        "scan_only": False,
        "daily_pnl": None,
        "news_status": "",
        "news_event_ms": None,
        "news_by_symbol": {},
        "last_error": "",
        "wait_reason": "",
        "sig_state": "",
        "scan_cursor": 0,
        "symbols_total": 0,
        "strategy": "",
        "via": "file",
    }
    claim = read_json(claim_path)
    if claim is None:
        base["last_error"] = f"claim failed via=file reason=claim file missing or invalid path={claim_path}"
        return base

    expected = (
        f"login={profile.get('login', '')} server={profile.get('server', '')} "
        f"mode={profile.get('mode', '')} broker={profile.get('broker', '')}"
    )
    actual = (
        f"login={_text(claim.get('login'))} server={_text(claim.get('server'))} "
        f"mode={_text(claim.get('mode')).upper()} broker={_text(claim.get('broker')).upper()}"
    )
    try:
        ts = float(claim.get("ts"))
    except (TypeError, ValueError):
        ts = -1.0
    age = now - ts
    base["heartbeat_age_seconds"] = max(0, int(age)) if age >= 0 else None

    if ts <= 0 or age > FRESH_SECONDS:
        base["last_error"] = f"claim failed via=file reason=claim file stale age={base['heartbeat_age_seconds']}s path={claim_path}"
        return base
    if age < -5:
        base["last_error"] = f"claim failed via=file reason=claim file timestamp is in the future expected={expected} actual={actual}"
        return base
    if (
        _text(claim.get("login")) != str(profile.get("login", ""))
        or _text(claim.get("server")) != str(profile.get("server", ""))
        or _text(claim.get("mode")).upper() != str(profile.get("mode", ""))
        or _text(claim.get("broker")).upper() != str(profile.get("broker", ""))
    ):
        base["last_error"] = f"claim failed via=file expected={expected} actual={actual}"
        return base

    connected = claim.get("connected")
    if connected is None:
        connected = True
    connected = bool(connected)
    try:
        tick_count = int(claim.get("tick_count", 0) or 0)
    except (TypeError, ValueError):
        tick_count = 0
    positions = claim.get("positions") if isinstance(claim.get("positions"), list) else []
    deals = claim.get("closed_deals") if isinstance(claim.get("closed_deals"), list) else []
    ea_state = _text(claim.get("ea_state")).upper()
    if ea_state not in ("READY", "RUNNING", "PAUSED", "STOPPED", "ERROR"):
        ea_state = "ONLINE" if connected else "DEGRADED"
    base.update({
        "login": _text(claim.get("login")),
        "server": _text(claim.get("server")),
        "account_mode": _text(claim.get("mode")).upper(),
        "balance": claim.get("balance"),
        "equity": claim.get("equity"),
        "company": _text(claim.get("company")),
        "currency": _text(claim.get("currency")),
        "connected": connected,
        "ea_state": ea_state if connected else "DEGRADED",
        "trading_enabled": connected and bool(claim.get("trading_enabled", False)),
        # Permission (terminal/MQL/account/expert), NOT bot RUNNING state.
        # Old EA set trade_allowed=false while STOPPED, which made the app
        # START gate block itself. Derive from the four permission flags.
        "trade_allowed": connected and bool(claim.get("terminal_trade_allowed", False))
        and bool(claim.get("mql_trade_allowed", False))
        and bool(claim.get("account_trade_allowed", False))
        and bool(claim.get("account_trade_expert", False)),
        "terminal_trade_allowed": bool(claim.get("terminal_trade_allowed", False)),
        "mql_trade_allowed": bool(claim.get("mql_trade_allowed", False)),
        "account_trade_allowed": bool(claim.get("account_trade_allowed", False)),
        "account_trade_expert": bool(claim.get("account_trade_expert", False)),
        "mode_match": bool(claim.get("mode_match", False)),
        "actual_mode": _text(claim.get("actual_mode")),
        "claim_ts": claim.get("claim_ts"),
        "claim_ts_gmt": claim.get("claim_ts_gmt"),
        "tick_count": tick_count,
        "open_positions": len(positions),
        "positions": positions[:50],
        "closed_deals": deals[:100],
        "margin": claim.get("margin"),
        "free_margin": claim.get("free_margin"),
        "margin_level": claim.get("margin_level"),
        "leverage": claim.get("leverage"),
        "profit": claim.get("profit"),
        "sizing": claim.get("sizing") if isinstance(claim.get("sizing"), dict) else {},
        "scanner": claim.get("scanner") if isinstance(claim.get("scanner"), dict) else {},
        "broker_quotes": claim.get("broker_quotes")[:64] if isinstance(claim.get("broker_quotes"), list) else [],
        "broker_candles": claim.get("broker_candles")[:8000] if isinstance(claim.get("broker_candles"), list) else [],
        "last_error": _text(claim.get("last_error"))[:240],
        "wait_reason": _text(claim.get("last_reason"))[:240],
        "sig_state": _text(claim.get("sig_state"))[:40],
        "scan_cursor": int(claim.get("scan_cursor", 0) or 0) if str(claim.get("scan_cursor", 0)).lstrip("-").isdigit() else 0,
        "symbols_total": int(claim.get("symbols_total", 0) or 0) if str(claim.get("symbols_total", 0)).lstrip("-").isdigit() else 0,
        "strategy": _text(claim.get("strategy"))[:60],
        "symbols": [str(x)[:64] for x in claim.get("symbols")[:32]] if isinstance(claim.get("symbols"), list) else [],
        "orders": claim.get("orders")[:50] if isinstance(claim.get("orders"), list) else [],
        "history_scope": _text(claim.get("history_scope"))[:64],
        "managed_positions": sum(1 for q in positions if isinstance(q, dict) and q.get("managed_by_ea") is True),
        "live_lease_valid": claim.get("live_lease_valid") is True,
        # EA claim is authoritative; missing field (old EA) stays scan-only.
        "scan_only": claim.get("scan_only") is not False,
        # Forex gate evidence (EA-published; None/"" blocks entries).
        "daily_pnl": claim.get("daily_pnl") if isinstance(claim.get("daily_pnl"), (int, float)) and not isinstance(claim.get("daily_pnl"), bool) else None,
        "news_status": _text(claim.get("news_status")).upper()[:40],
        "news_event_ms": claim.get("news_event_ms") if isinstance(claim.get("news_event_ms"), (int, float)) and not isinstance(claim.get("news_event_ms"), bool) else None,
        "news_by_symbol": {str(k)[:64]: str(v).upper()[:40] for k, v in claim["news_by_symbol"].items()} if isinstance(claim.get("news_by_symbol"), dict) else {},
        "max_concurrent_positions": claim.get("max_concurrent_positions") if isinstance(claim.get("max_concurrent_positions"), int) else 0,
        "risk_percent": claim.get("risk_percent") if isinstance(claim.get("risk_percent"), (int, float)) else None,
    })
    return base


def state_for_profile(profile_path: str | Path, profile_key: str, now: float | None = None) -> dict | None:
    for profile in load_profiles(profile_path):
        if profile["profile"] == profile_key:
            return claim_state(profile, now=now)
    return None


def write_command(path: str | Path, command: dict) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    tmp.write_text(json.dumps(command, separators=(",", ":")), encoding="utf-8")
    os.replace(tmp, target)

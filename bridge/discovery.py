"""Render discovery directory for automatic Lightning Bridge selection.

Render stores only metadata and an encrypted host pairing token. The APK
creates a one-time discovery session, then claims the token for the newest
online DERIV DEMO Bridge. No token is ever printed or put in a READY link.
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import secrets as pysecrets
import threading
import time
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Header, HTTPException
from fastapi.responses import JSONResponse

router = APIRouter()
log = logging.getLogger("destinedfx.render-support")

REGISTRY_TTL_SECONDS = 75
SELECTION_TTL_SECONDS = 60
REGISTRY_FILE = Path(os.getenv("DISCOVERY_REGISTRY_FILE", "/tmp/destinedfx-discovery-registry.json"))
_REGISTRY_LOCK = threading.RLock()
_SESSIONS: dict[str, dict[str, Any]] = {}
_SESSION_LOCK = threading.RLock()
_SESSION_TTL_SECONDS = 120
_MAX_BRIDGES = 16
_MAX_SESSIONS = 256


def _bridge():
    import app as bridge  # lazy: avoids circular import at module load
    return bridge


def get_discovery() -> dict:
    """Return the currently authenticated Codespaces Main registration snapshot."""
    return _bridge().main_registration_snapshot()


def _safe_text(value: Any, limit: int) -> str:
    text = str(value or "").strip()
    if len(text) > limit or any(ord(ch) < 32 or ord(ch) == 127 for ch in text):
        return ""
    return text


def _safe_login(value: Any) -> str:
    text = _safe_text(value, 32)
    return text if text.isdigit() else ""


def _load_registry() -> dict[str, dict]:
    try:
        if REGISTRY_FILE.is_symlink() or not REGISTRY_FILE.is_file():
            return {}
        if REGISTRY_FILE.stat().st_size > 128_000:
            return {}
        raw = json.loads(REGISTRY_FILE.read_text(encoding="utf-8"))
        bridges = raw.get("bridges") if isinstance(raw, dict) else None
        if not isinstance(bridges, dict):
            return {}
        return {str(k): v for k, v in bridges.items() if isinstance(v, dict)}
    except (OSError, ValueError, TypeError):
        return {}


def _save_registry(bridges: dict[str, dict]) -> None:
    REGISTRY_FILE.parent.mkdir(parents=True, exist_ok=True)
    if REGISTRY_FILE.parent.is_symlink():
        raise OSError("registry directory may not be a symlink")
    temporary = REGISTRY_FILE.with_name(REGISTRY_FILE.name + ".tmp")
    fd = os.open(temporary, os.O_CREAT | os.O_WRONLY | os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0), 0o600)
    try:
        if os.name != "nt":
            os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            fd = -1
            json.dump({"bridges": bridges}, stream, separators=(",", ":"), sort_keys=True)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
    finally:
        if fd >= 0:
            os.close(fd)
    os.replace(temporary, REGISTRY_FILE)


def _prune(bridges: dict[str, dict], now: float | None = None) -> dict[str, dict]:
    current = time.time() if now is None else float(now)
    kept = {}
    for bridge_id, row in bridges.items():
        try:
            age = current - float(row.get("last_seen_epoch", 0) or 0)
        except (TypeError, ValueError):
            continue
        if age <= REGISTRY_TTL_SECONDS:
            kept[bridge_id] = row
    return dict(sorted(kept.items(), key=lambda item: float(item[1].get("last_seen_epoch", 0) or 0), reverse=True)[:_MAX_BRIDGES])


def _mask_login(value: Any) -> str:
    text = str(value or "").strip()
    return ("***" + text[-3:]) if len(text) > 3 else ("***" if text else "")


def _public_row(bridge_id: str, row: dict, mask_login: bool = True) -> dict:
    current = time.time()
    last_seen = float(row.get("last_seen_epoch", 0) or 0)
    return {
        "bridge_id": bridge_id,
        "url": str(row.get("url") or ""),
        "broker": str(row.get("broker") or ""),
        "mode": str(row.get("mode") or ""),
        "login": _mask_login(row.get("login")) if mask_login else str(row.get("login") or ""),
        "server": str(row.get("server") or ""),
        "connected": bool(row.get("connected")),
        "trade_allowed": bool(row.get("trade_allowed")),
        "heartbeat": str(row.get("heartbeat") or ""),
        "heartbeat_age_seconds": max(0, int(current - last_seen)) if last_seen > 0 else None,
        "status": "ONLINE" if last_seen > 0 and current - last_seen <= REGISTRY_TTL_SECONDS else "OFFLINE",
    }


def _select(bridges: list[dict], broker: str = "DERIV", mode: str = "DEMO") -> dict | None:
    candidates = [
        row for row in bridges
        if row.get("status") == "ONLINE"
        and row.get("broker") == broker
        and row.get("mode") == mode
        and row.get("connected") is True
        # trade_allowed is false before START; selection is connected-only,
        # trade_allowed is reported and enforced at START, not discovery.
        and isinstance(row.get("heartbeat_age_seconds"), int)
        and row["heartbeat_age_seconds"] <= SELECTION_TTL_SECONDS
        and str(row.get("url") or "").startswith("https://")
    ]
    return max(candidates, key=lambda row: float(row.get("heartbeat_age_seconds") or 0) * -1, default=None)


def _fernet():
    bridge = _bridge()
    helper = getattr(bridge, "discovery_fernet", None)
    if helper is None:
        return None
    return helper()


def _registry_public(broker: str = "DERIV", mode: str = "DEMO") -> dict:
    broker = _safe_text(broker, 16).upper() or "DERIV"
    mode = _safe_text(mode, 8).upper() or "DEMO"
    with _REGISTRY_LOCK:
        bridges = _prune(_load_registry())
        rows = [_public_row(key, row) for key, row in bridges.items()]
    selected = _select(rows, broker, mode)
    return {
        "status": "ONLINE" if selected else "OFFLINE",
        "selected": selected,
        "bridges": rows,
        "selection": {"broker": broker, "mode": mode, "max_heartbeat_age_seconds": SELECTION_TTL_SECONDS},
    }


@router.post("/bridge/event")
def bridge_event(payload: dict, authorization: str | None = Header(default=None)):
    if _bridge().BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(403, detail={"code": "SUPPORT_ONLY"})
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(401, detail={"code": "MAIN_ASSERTION_REQUIRED"})
    claims = _bridge()._verify_main_registration_assertion(authorization[7:].strip())
    event = payload.get("event")
    count, elapsed = payload.get("closed_count"), payload.get("time_ms")
    if event != "PRE_SLEEP_CLOSE_ALL" or isinstance(count, bool) or not isinstance(count, int) or count < 0 or isinstance(elapsed, bool) or not isinstance(elapsed, int) or elapsed < 0:
        raise HTTPException(422, detail={"code": "INVALID_PRE_SLEEP_EVENT"})
    if payload.get("success") is True and payload.get("open_positions") != 0:
        raise HTTPException(422, detail={"code": "CLOSEOUT_NOT_VERIFIED"})
    message = "PRE_SLEEP_CLOSE_ALL codespace=%s closed_count=%d time_ms=%d success=%s"
    args = (claims["codespace_name"], count, elapsed, bool(payload.get("success")))
    if payload.get("success") is True: log.warning(message, *args)
    else: log.critical(message, *args)
    return {"ok": True}


@router.post("/bridge/register_lightning")
def register_lightning(payload: dict, authorization: str | None = Header(default=None)):
    if _bridge().BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(403, detail={"code": "SUPPORT_ONLY"})
    secret = ""
    if authorization and authorization.startswith("Bearer "):
        secret = authorization[7:].strip()
    if not secret:
        secret = str(payload.get("secret") or payload.get("registration_secret") or "").strip()
    expected = (_bridge().LIGHTNING_REGISTRATION_SECRET or "").strip()
    if not expected or not secret or secret != expected:
        raise HTTPException(401, detail={"code": "LIGHTNING_AUTH_INVALID"})
    url_raw = str(payload.get("url") or payload.get("host_url") or payload.get("bridge_url") or "").strip()
    res = _bridge().validate_lightning_bridge_url(url_raw)
    if not res:
        raise HTTPException(422, detail={"code": "LIGHTNING_URL_INVALID"})
    url_final, name_final = (res[0], res[1]) if isinstance(res, (tuple, list)) else (res, "lightning")
    broker = _safe_text(payload.get("broker"), 16).upper()
    mode = _safe_text(payload.get("mode"), 8).upper()
    login = _safe_login(payload.get("login"))
    server = _safe_text(payload.get("server"), 128)
    if broker not in {"FBS", "EXNESS", "ICMARKETS", "HFM", "DERIV", "XS"} or mode not in {"DEMO", "LIVE"}:
        raise HTTPException(422, detail={"code": "DISCOVERY_PROFILE_INVALID"})
    token = str(payload.get("pairing_token") or payload.get("token") or "").strip()
    token_enc = ""
    if token:
        fernet = _fernet()
        if fernet is None:
            raise HTTPException(503, detail={"code": "DISCOVERY_ENCRYPTION_UNAVAILABLE"})
        token_enc = fernet.encrypt(token.encode("ascii")).decode("ascii")
    now = time.time()
    bridge_id = hashlib.sha256(url_final.encode("utf-8")).hexdigest()[:24]
    with _REGISTRY_LOCK:
        bridges = _prune(_load_registry(), now)
        bridges[bridge_id] = {
            "url": url_final,
            "name": _safe_text(name_final, 80) or "lightning",
            "broker": broker,
            "mode": mode,
            "login": login,
            "server": server,
            "connected": payload.get("connected") is True,
            "trade_allowed": payload.get("trade_allowed") is True,
            "heartbeat": _safe_text(payload.get("heartbeat"), 64) or _bridge().iso(),
            "last_seen_epoch": now,
            "token_enc": token_enc,
        }
        bridges = _prune(bridges, now)
        _save_registry(bridges)
    # Keep the legacy single-Main discovery response working for older apps.
    with _bridge()._MAIN_REGISTRATION_LOCK:
        _bridge()._MAIN_REGISTRATION_STATE.clear()
        _bridge()._MAIN_REGISTRATION_STATE.update({
            "codespace_url": url_final,
            "codespace_name": str(name_final or "lightning"),
            "last_seen_epoch": now,
            "last_heartbeat": _bridge().iso(),
            "auto_wake_status": str(payload.get("auto_wake_status") or "ACTIVE")[:48],
        })
        try:
            _bridge()._save_main_registration_state(_bridge()._MAIN_REGISTRATION_STATE)
        except Exception:
            pass
    public = _public_row(bridge_id, bridges[bridge_id])
    return {"ok": True, "registered": True, "status": "ONLINE", "bridge_id": bridge_id,
            "bridge": public, "lease_seconds": REGISTRY_TTL_SECONDS}


@router.get("/bridge/discovery/registry")
def discovery_registry(broker: str = "DERIV", mode: str = "DEMO"):
    if _bridge().BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(409, detail={"code": "DISCOVERY_REGISTRY_SUPPORT_ONLY"})
    return JSONResponse(_registry_public(broker, mode),
                        headers={"Cache-Control": "no-store", "Pragma": "no-cache"})


@router.post("/bridge/discovery/session")
def discovery_session(payload: dict):
    if _bridge().BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(409, detail={"code": "DISCOVERY_REGISTRY_SUPPORT_ONLY"})
    device_id = _safe_text(payload.get("device_id"), 128)
    if len(device_id) < 8:
        raise HTTPException(422, detail={"code": "DISCOVERY_DEVICE_ID_REQUIRED"})
    now = time.time()
    session_id = pysecrets.token_urlsafe(24)
    nonce = pysecrets.token_urlsafe(24)
    with _SESSION_LOCK:
        for key, value in list(_SESSIONS.items()):
            if float(value.get("expires_epoch", 0) or 0) <= now:
                _SESSIONS.pop(key, None)
        if len(_SESSIONS) >= _MAX_SESSIONS:
            _SESSIONS.pop(next(iter(_SESSIONS)))
        _SESSIONS[session_id] = {
            "nonce": nonce, "device_id": device_id, "expires_epoch": now + _SESSION_TTL_SECONDS,
        }
    return JSONResponse({
        "session_id": session_id, "nonce": nonce,
        "expires_epoch": now + _SESSION_TTL_SECONDS,
        "expires_in_seconds": _SESSION_TTL_SECONDS,
    }, headers={"Cache-Control": "no-store", "Pragma": "no-cache"})


@router.post("/bridge/discovery/claim")
def discovery_claim(payload: dict):
    if _bridge().BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(409, detail={"code": "DISCOVERY_REGISTRY_SUPPORT_ONLY"})
    session_id = _safe_text(payload.get("session_id"), 128)
    nonce = _safe_text(payload.get("nonce"), 128)
    bridge_id = _safe_text(payload.get("bridge_id"), 64)
    now = time.time()
    with _SESSION_LOCK:
        session = _SESSIONS.pop(session_id, None)
    if (not session or not nonce or not bridge_id
            or not pysecrets.compare_digest(str(session.get("nonce") or ""), nonce)
            or float(session.get("expires_epoch", 0) or 0) <= now):
        raise HTTPException(401, detail={"code": "DISCOVERY_SESSION_INVALID"})
    with _REGISTRY_LOCK:
        bridges = _prune(_load_registry(), now)
        row = bridges.get(bridge_id)
    if not row:
        raise HTTPException(404, detail={"code": "DISCOVERY_BRIDGE_NOT_FOUND"})
    public = _public_row(bridge_id, row, mask_login=False)
    if public["status"] != "ONLINE" or not public["connected"]:  # trade_allowed enforced at START
        raise HTTPException(409, detail={"code": "DISCOVERY_BRIDGE_NOT_READY"})
    token_enc = str(row.get("token_enc") or "")
    if not token_enc:
        raise HTTPException(409, detail={"code": "DISCOVERY_TOKEN_UNAVAILABLE"})
    fernet = _fernet()
    if fernet is None:
        raise HTTPException(503, detail={"code": "DISCOVERY_ENCRYPTION_UNAVAILABLE"})
    try:
        token = fernet.decrypt(token_enc.encode("ascii")).decode("ascii")
    except Exception:
        raise HTTPException(409, detail={"code": "DISCOVERY_TOKEN_UNREADABLE"}) from None
    return JSONResponse({
        **public,
        "token": token,
        "expires_epoch": now + REGISTRY_TTL_SECONDS,
    }, headers={"Cache-Control": "no-store", "Pragma": "no-cache"})

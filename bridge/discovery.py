"""Small discovery helpers and the Render Support pre-sleep event sink."""
from __future__ import annotations
import logging
from fastapi import APIRouter, Header, HTTPException
router = APIRouter()
log = logging.getLogger("destinedfx.render-support")

def _bridge():
    import app as bridge  # lazy: avoids circular import at module load
    return bridge
def get_discovery() -> dict:
    """Return the currently authenticated Codespaces Main registration snapshot."""
    return _bridge().main_registration_snapshot()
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
    # Accept secret via Bearer header OR body fields
    secret = ""
    if authorization and authorization.startswith("Bearer "):
        secret = authorization[7:].strip()
    if not secret:
        secret = str(payload.get("secret") or payload.get("registration_secret") or "").strip()
    expected = (_bridge().LIGHTNING_REGISTRATION_SECRET or "").strip()
    if not expected or not secret or secret != expected:
        raise HTTPException(401, detail={"code": "LIGHTNING_AUTH_INVALID"})
    import time as _time, os as _os
    url_raw = str(payload.get("url") or payload.get("host_url") or payload.get("bridge_url") or "").strip()
    res = _bridge().validate_lightning_bridge_url(url_raw)
    if not res:
        raise HTTPException(422, detail={"code": "LIGHTNING_URL_INVALID"})
    # validate returns (url, name) tuple or string
    if isinstance(res, (tuple, list)):
        url_final, name_final = res[0], res[1]
    else:
        url_final, name_final = res, "lightning"
    now = _time.time()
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
    return {"ok": True, "registered": True, "status": "ONLINE", "main_bridge_url": url_final, "codespace_name": str(name_final or "lightning"), "lease_seconds": _bridge().MAIN_REGISTRATION_TTL_SECONDS}

"""Small discovery helpers and the Render Support pre-sleep event sink."""
from __future__ import annotations
import logging
from fastapi import APIRouter, Header, HTTPException
import app as bridge
router = APIRouter()
log = logging.getLogger("destinedfx.render-support")
def get_discovery() -> dict:
    """Return the currently authenticated Codespaces Main registration snapshot."""
    return bridge.main_registration_snapshot()
@router.post("/bridge/event")
def bridge_event(payload: dict, authorization: str | None = Header(default=None)):
    if bridge.BRIDGE_ROLE != "SUPPORT":
        raise HTTPException(403, detail={"code": "SUPPORT_ONLY"})
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(401, detail={"code": "MAIN_ASSERTION_REQUIRED"})
    claims = bridge._verify_main_registration_assertion(authorization[7:].strip())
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

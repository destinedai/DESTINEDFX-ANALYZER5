from __future__ import annotations
import json, logging, os, sys, time, uuid, urllib.request
from datetime import datetime; from pathlib import Path
LOG = logging.getLogger("destinedfx.presleep")
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts" / "host"))
def _epoch(value):
    try: return datetime.fromisoformat(str(value).replace("Z", "+00:00")).timestamp()
    except (TypeError, ValueError): return 0.0
def _freeze_live(app):
    configured = str(app.MAIN_BRIDGE_LEASE_FILE or "").strip()
    if not configured or not Path(configured).is_file():
        return
    path = Path(configured)
    try:
        lease = json.loads(path.read_text(encoding="utf-8"))
        lease["expires_at"] = 0; lease["status"] = "PRE_SLEEP"
        temp = path.with_suffix(".presleep.tmp")
        temp.write_text(json.dumps(lease, separators=(",", ":")), encoding="utf-8"); os.chmod(temp, 0o600); os.replace(temp, path)
    except (OSError, ValueError, TypeError):
        LOG.critical("PRE_SLEEP LIVE lease could not be revoked immediately")
        raise
def _queue_stop(app, pairing_id):
    rid = str(uuid.uuid4())
    with app.tx(True) as c:
        c.execute("INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation) VALUES(?,?,?,?,?,?,?)", (pairing_id, rid, "STOP", "{}", time.time()+30, "{}", app.HOST_GENERATION))
    return rid
def _queue_destructive(app, pairing, action, config): request=app.Command(request_id=str(uuid.uuid4()), action=action, config=config); app.issue_destructive_command(request, pairing); return request.request_id
def _post_event(app, payload):
    try:
        from register_main_bridge import sign_registration
        token = sign_registration(os.environ["CODESPACE_NAME"])
        data = json.dumps(payload, separators=(",", ":")).encode()
        req = urllib.request.Request(app.RENDER_SUPPORT_URL + "/bridge/event", data=data,
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=3) as response: response.read(2048)
    except Exception as exc: LOG.error("PRE_SLEEP_CLOSE_ALL event upload failed: %s", type(exc).__name__)
def _close_all_impl(app, timeout_seconds=5.0):
    """Queue an account-wide close-out; require a newer zero-position/zero-order heartbeat."""
    started = time.monotonic()
    if app.BRIDGE_ROLE != "MAIN": return {"success": False, "error": "MAIN_BRIDGE_REQUIRED"}
    _freeze_live(app)
    with app.tx() as c:
        rows = c.execute("SELECT p.* FROM pairings p JOIN managed_accounts m ON m.pairing_id=p.id WHERE p.consumed=1 AND m.revoked=0 AND m.access_type='MASTER' AND m.account_mode IN ('DEMO','LIVE')").fetchall()
    plans, initial = [], 0
    try:
        for row in rows:
            pairing = dict(row); managed, beat = app.destructive_context(pairing)
            requests = [_queue_stop(app, pairing["id"])]
            for order in beat.get("active_orders", []):
                ticket = app.snapshot_ticket(order.get("ticket"))
                if not ticket: raise RuntimeError("PENDING_ORDER_ID_UNVERIFIED")
                requests.append(_queue_destructive(app, pairing, "CANCEL_PENDING_SELECTED", {"tickets": [ticket]}))
            positions = beat.get("open_positions", []); initial += len(positions)
            if positions:
                tickets = [app.snapshot_ticket(p.get("position_id")) for p in positions]
                if any(not t for t in tickets) or len(set(tickets)) != len(tickets): raise RuntimeError("POSITION_ID_UNVERIFIED")
                account = beat["account"]; raw = app.token(); expiry = time.time()+60
                with app.tx(True) as c:
                    c.execute("INSERT INTO close_all_confirmations(token_hash,pairing_id,account_mode,login,server,expires_at,used) VALUES(?,?,?,?,?,?,0)",
                        (app.digest(raw), pairing["id"], managed["account_mode"], account["login"], account["server"], expiry))
                cfg = {"tickets": tickets, "account_login": account["login"], "account_server": account["server"], "account_mode": managed["account_mode"], "confirmation": raw}
                requests.append(_queue_destructive(app, pairing, "CLOSE_ALL", cfg))
            plans.append((pairing["id"], requests, _epoch(beat.get("timestamp"))))
    except Exception as exc:
        LOG.critical("PRE_SLEEP_CLOSE_ALL queue failed: %s", type(exc).__name__)
        return {"success": False, "error": "CLOSEOUT_QUEUE_FAILED", "closed_count": 0}
    deadline = started + max(1.0, min(5.0, float(timeout_seconds)))
    while time.monotonic() < deadline:
        complete = True
        with app.tx() as c:
            for pairing_id, requests, before in plans:
                row = c.execute("SELECT heartbeat FROM pairings WHERE id=?", (pairing_id,)).fetchone()
                beat = json.loads(row["heartbeat"] or "{}") if row else {}
                complete &= _epoch(beat.get("timestamp")) > before and not beat.get("open_positions") and not beat.get("active_orders")
                for rid in requests:
                    ack = c.execute("SELECT ack FROM commands WHERE pairing_id=? AND request_id=?", (pairing_id, rid)).fetchone()
                    result = json.loads(ack["ack"] or "{}") if ack else {}
                    complete &= result.get("outcome") == "APPLIED"
        if complete: break
        time.sleep(0.05)
    elapsed = int((time.monotonic()-started)*1000)
    result = {"event": "PRE_SLEEP_CLOSE_ALL", "success": complete, "closed_count": initial if complete else 0,
              "open_positions": 0 if complete else None, "time_ms": elapsed,
              "error": None if complete else "CLOSEOUT_INCOMPLETE"}
    if not complete: LOG.critical("PRE_SLEEP_CLOSE_ALL CRITICAL: broker close-out unconfirmed after %dms; Bridge must remain online", elapsed)
    else: LOG.warning("PRE_SLEEP_CLOSE_ALL closed_count=%d time_ms=%d", initial, elapsed)
    _post_event(app, result)
    return result
def close_all(timeout_seconds=5.0, db_path=None):
    import app; saved = app.DB_PATH
    try:
        if db_path is not None: app.DB_PATH = str(db_path)
        result = _close_all_impl(app, timeout_seconds)
        if result.get("success"): return result
        LOG.critical("PRE_SLEEP_CLOSE_ALL retrying close-out once")
        return _close_all_impl(app, timeout_seconds)
    finally: app.DB_PATH = saved

from __future__ import annotations
import json, logging, os, sys, time, uuid, urllib.request; from datetime import datetime; from pathlib import Path
LOG = logging.getLogger("destinedfx.presleep")
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT)); sys.path.insert(0, str(ROOT / "scripts" / "host"))
def _epoch(value):
    try: return datetime.fromisoformat(str(value).replace("Z", "+00:00")).timestamp()
    except (TypeError, ValueError): return 0.0
def _freeze_live(app):
    configured = str(app.MAIN_BRIDGE_LEASE_FILE or "").strip()
    if not configured or not Path(configured).is_file(): return
    path = Path(configured)
    try:
        lease = json.loads(path.read_text(encoding="utf-8")); lease["expires_at"] = 0; lease["status"] = "PRE_SLEEP"
        temp = path.with_suffix(".presleep.tmp")
        temp.write_text(json.dumps(lease, separators=(",", ":")), encoding="utf-8"); os.chmod(temp, 0o600); os.replace(temp, path)
    except (OSError, ValueError, TypeError):
        LOG.critical("PRE_SLEEP LIVE lease could not be revoked immediately"); raise
def _queue_stop(app, pairing_id):
    rid = str(uuid.uuid4())
    with app.tx(True) as c:
        c.execute("INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation) VALUES(?,?,?,?,?,?,?)", (pairing_id, rid, "STOP", "{}", time.time()+30, "{}", app.HOST_GENERATION))
    return rid
def _queue_destructive(app, pairing, action, config):
    request = app.Command(request_id=str(uuid.uuid4()), action=action, config=config); app.issue_destructive_command(request, pairing); return request.request_id
def _post_event(app, payload):
    try:
        from register_main_bridge import sign_registration
        token = sign_registration(os.environ["CODESPACE_NAME"]); data = json.dumps(payload, separators=(",", ":")).encode()
        req = urllib.request.Request(app.RENDER_SUPPORT_URL + "/bridge/event", data=data, headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=3) as response: response.read(2048)
    except Exception as exc: LOG.error("PRE_SLEEP_CLOSE_ALL event upload failed: %s", type(exc).__name__)
def _close_all_impl(app, timeout_seconds=5.0):
    started = time.monotonic()
    if app.BRIDGE_ROLE != "MAIN": return {"success": False, "error": "MAIN_BRIDGE_REQUIRED"}
    try: _freeze_live(app)
    except Exception:
        result = {"event":"PRE_SLEEP_CLOSE_ALL","success":False,"closed_count":0,"time_ms":int((time.monotonic()-started)*1000),"error":"CLOSEOUT_INCOMPLETE"}
        LOG.critical("PRE_SLEEP_CLOSE_ALL blocked: LIVE lease revocation failed"); _post_event(app, result); return result
    with app.tx() as c:
        rows = c.execute("SELECT p.* FROM pairings p JOIN managed_accounts m ON m.pairing_id=p.id WHERE p.consumed=1 AND m.revoked=0").fetchall()
    plans, initial, errors = [], 0, []
    for row in rows:
        pairing = dict(row); pid = pairing["id"]; requests = []; plan = {"id":pid,"requests":requests,"before":0,"planned":False}
        plans.append(plan)
        try:
            managed, beat = app.destructive_context(pairing); plan["before"] = _epoch(beat.get("timestamp"))
            if not plan["before"]: raise RuntimeError("FRESH_HEARTBEAT_MISSING")
            requests.append(_queue_stop(app, pid))
            for order in beat.get("active_orders", []):
                ticket = app.snapshot_ticket(order.get("ticket"))
                if not ticket: raise RuntimeError("PENDING_ORDER_ID_UNVERIFIED")
                requests.append(_queue_destructive(app, pairing, "CANCEL_PENDING_SELECTED", {"tickets":[ticket]}))
            positions = beat.get("open_positions", []); initial += len(positions)
            if positions:
                tickets = [app.snapshot_ticket(p.get("position_id")) for p in positions]
                if any(not t for t in tickets) or len(set(tickets)) != len(tickets): raise RuntimeError("POSITION_ID_UNVERIFIED")
                account = beat["account"]; raw = app.token()
                with app.tx(True) as c:
                    c.execute("INSERT INTO close_all_confirmations(token_hash,pairing_id,account_mode,login,server,expires_at,used) VALUES(?,?,?,?,?,?,0)", (app.digest(raw), pid, managed["account_mode"], account["login"], account["server"], time.time()+60))
                cfg = {"tickets":tickets,"account_login":account["login"],"account_server":account["server"],"account_mode":managed["account_mode"],"confirmation":raw}
                requests.append(_queue_destructive(app, pairing, "CLOSE_ALL", cfg))
            plan["planned"] = True
        except Exception as exc:
            errors.append(pid); LOG.critical("PRE_SLEEP_CLOSE_ALL could not queue pairing %s: %s", pid, type(exc).__name__)
    deadline = started + max(1.0, min(5.0, float(timeout_seconds)))
    while time.monotonic() < deadline:
        complete = not errors
        failed_tickets = []
        with app.tx() as c:
            for plan in plans:
                row = c.execute("SELECT heartbeat FROM pairings WHERE id=?", (plan["id"],)).fetchone()
                beat = json.loads(row["heartbeat"] or "{}") if row else {}
                complete &= plan["planned"] and _epoch(beat.get("timestamp")) > plan["before"] and str(beat.get("state","")).upper() == "STOPPED" and not beat.get("open_positions") and not beat.get("active_orders")
                for rid in plan["requests"]:
                    ack = c.execute("SELECT ack FROM commands WHERE pairing_id=? AND request_id=?", (plan["id"],rid)).fetchone(); result = json.loads(ack["ack"] or "{}") if ack else {}; complete &= result.get("outcome") == "APPLIED"
                    if result.get("outcome") != "APPLIED": failed_tickets.extend([f"{plan['id']}:{rid}:{result.get('message','ACK_MISSING')}"] if not result.get("results") else [f"{plan['id']}:{x.get('ticket')}:{x.get('message','')}" for x in result.get("results",[]) if x.get("status") != "APPLIED"])
        if complete: break
        time.sleep(0.05)
    elapsed = int((time.monotonic()-started)*1000)
    result = {"event":"PRE_SLEEP_CLOSE_ALL","success":complete,"closed_count":initial if complete else 0,"open_positions":0 if complete else None,"failed_pairings":errors,"failed_tickets":failed_tickets,"time_ms":elapsed,"error":None if complete else "CLOSEOUT_INCOMPLETE"}
    if not complete: LOG.critical("PRE_SLEEP_CLOSE_ALL CRITICAL: %d pairing(s) unresolved after %dms; tickets=%s; Bridge must remain online", len(errors) or len(plans), elapsed, ",".join(failed_tickets[:20]))
    else: LOG.warning("PRE_SLEEP_CLOSE_ALL closed_count=%d time_ms=%d", initial, elapsed)
    _post_event(app, result); return result
def close_all(timeout_seconds=5.0, db_path=None):
    import app
    saved = app.DB_PATH
    try:
        if db_path is not None: app.DB_PATH = str(db_path)
        result = {"success":False,"error":"CLOSEOUT_INCOMPLETE","closed_count":0}
        for attempt in range(2):
            try: result = _close_all_impl(app, timeout_seconds)
            except Exception as exc:
                LOG.critical("PRE_SLEEP_CLOSE_ALL attempt %d raised %s; host remains online", attempt+1, type(exc).__name__)
                result = {"success":False,"error":"CLOSEOUT_INCOMPLETE","closed_count":0}
            if result.get("success"): return result
            if attempt == 0: LOG.critical("PRE_SLEEP_CLOSE_ALL retrying close-out once")
        return result
    finally: app.DB_PATH = saved

"""Real notification delivery for the DestinedFX Bridge.

No simulated channels. Every event comes from a committed database change.
Every delivery attempt is written to the database with its provider status.

Channels (enable only what you configure):
  * webhook  - NOTIFY_WEBHOOK_URL (+ optional NOTIFY_WEBHOOK_TOKEN)
  * whatsapp - WHATSAPP_TOKEN, WHATSAPP_PHONE_NUMBER_ID, WHATSAPP_TO
  * email    - SMTP_HOST, SMTP_PORT, SMTP_FROM, SMTP_TO (+ SMTP_USER/SMTP_PASSWORD)

Secrets are read from the environment or a ``*_FILE`` path only by app.py's
``secret_value``; this module receives values and never logs them.
"""
from __future__ import annotations

import json
import logging
import os
import re
import smtplib
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from email.message import EmailMessage
from pathlib import Path

LOG = logging.getLogger("destinedfx.bridge.notifications")
MAX_ATTEMPTS = 4
RETRY_DELAY_SECONDS = 30.0

SENSITIVE_KEYS = frozenset({
    "password", "app_token", "terminal_token", "pairing_code", "credential",
    "signature", "token", "worker_token", "bootstrap_token", "fernet_key",
    "step_up_assertion", "private_key", "seed", "nonce",
})


def _clean(value):
    if isinstance(value, dict):
        return {str(k): _clean(v) for k, v in value.items() if str(k).lower() not in SENSITIVE_KEYS}
    if isinstance(value, (list, tuple)):
        return [_clean(v) for v in value[:50]]
    if isinstance(value, (str, int, float, bool)) or value is None:
        return value
    return str(value)[:200]


def _redact(text):
    text = str(text or "")
    for pattern in (r"[A-Za-z0-9_-]{32,}", r"\b\d{6,}\b"):
        text = re.sub(pattern, "<redacted>", text)
    return text[:400]


def channels():
    """Return the enabled channels with their non-secret configuration."""
    enabled = {}
    url = os.getenv("NOTIFY_WEBHOOK_URL", "").strip()
    # Production must use HTTPS. Plain HTTP is accepted only for a local receiver.
    loopback = url.startswith("http://127.0.0.1") or url.startswith("http://localhost")
    if url.startswith("https://") or loopback:
        enabled["webhook"] = {"url": url}
    token = os.getenv("WHATSAPP_TOKEN", "").strip()
    phone_id = os.getenv("WHATSAPP_PHONE_NUMBER_ID", "").strip()
    to = os.getenv("WHATSAPP_TO", "").strip()
    if token and phone_id and to:
        enabled["whatsapp"] = {"phone_number_id": phone_id, "to": to}
    if (os.getenv("SMTP_HOST", "").strip() and os.getenv("SMTP_FROM", "").strip()
            and os.getenv("SMTP_TO", "").strip()):
        enabled["email"] = {"host": os.getenv("SMTP_HOST", "").strip(),
                            "to": os.getenv("SMTP_TO", "").strip()}
    return enabled


def status():
    enabled = channels()
    return {
        "configured": bool(enabled),
        "channels": sorted(enabled),
        "missing": [name for name in ("webhook", "whatsapp", "email") if name not in enabled],
        "retry_delay_seconds": int(RETRY_DELAY_SECONDS),
        "max_attempts": MAX_ATTEMPTS,
    }


def ensure_schema(connection):
    connection.execute("""CREATE TABLE IF NOT EXISTS notification_events(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        pairing_id TEXT NOT NULL,
        event TEXT NOT NULL,
        dedupe_key TEXT NOT NULL UNIQUE,
        payload TEXT NOT NULL,
        created REAL NOT NULL)""")
    connection.execute("""CREATE TABLE IF NOT EXISTS notification_deliveries(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        event_id INTEGER NOT NULL REFERENCES notification_events(id) ON DELETE CASCADE,
        channel TEXT NOT NULL,
        status TEXT NOT NULL,
        attempts INTEGER NOT NULL DEFAULT 0,
        provider_status TEXT NOT NULL DEFAULT '',
        detail TEXT NOT NULL DEFAULT '',
        created REAL NOT NULL,
        updated REAL NOT NULL,
        UNIQUE(event_id,channel))""")
    connection.execute("CREATE INDEX IF NOT EXISTS idx_notification_events_created ON notification_events(created)")
    connection.execute("CREATE INDEX IF NOT EXISTS idx_notification_deliveries_status ON notification_deliveries(status)")


def message_for(event, payload, pairing_id):
    payload = payload or {}
    head = f"DestinedFX {event}".strip()
    lines = [head, f"pairing {str(pairing_id)[:8]}"]
    for key in ("login", "server", "account_mode", "symbol", "direction", "volume",
                "price", "entry", "stop_loss", "take_profit", "reward_to_risk", "profit",
                "close_reason", "position_id", "ticket", "job_id", "error_code",
                "error_message", "heartbeat_age_seconds", "status", "channels"):
        value = payload.get(key)
        if value not in (None, ""):
            lines.append(f"{key}: {value}")
    lines.append(time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()))
    return "\n".join(lines)


def enqueue(connection, pairing_id, event, payload, dedupe_key=None):
    """Record one real event inside the caller's transaction. Safe to repeat."""
    ensure_schema(connection)
    body = _clean(payload or {})
    key = dedupe_key or f"{event}:{pairing_id}:{int(time.time()*1000)}"
    cursor = connection.execute(
        "INSERT OR IGNORE INTO notification_events(pairing_id,event,dedupe_key,payload,created) VALUES(?,?,?,?,?)",
        (pairing_id, event, key, json.dumps(body, separators=(",", ":"), sort_keys=True), time.time()))
    return int(cursor.rowcount or 0)


def _send_webhook(cfg, text, event, payload):
    request = urllib.request.Request(
        cfg["url"], data=json.dumps({"text": text, "event": event, "payload": payload},
                                    separators=(",", ":")).encode(),
        headers={"Content-Type": "application/json", "Accept": "application/json"}, method="POST")
    token = os.getenv("NOTIFY_WEBHOOK_TOKEN", "").strip()
    if token:
        request.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(request, timeout=10) as response:
        return int(response.status), _redact(response.read(2048).decode("utf-8", "replace"))


def _send_whatsapp(cfg, text, event, payload):
    url = f"https://graph.facebook.com/v21.0/{cfg['phone_number_id']}/messages"
    body = {"messaging_product": "whatsapp", "to": cfg["to"], "type": "text",
            "text": {"preview_url": False, "body": text[:3900]}}
    request = urllib.request.Request(url, data=json.dumps(body).encode(),
                                     headers={"Content-Type": "application/json"},
                                     method="POST")
    request.add_header("Authorization", "Bearer " + os.getenv("WHATSAPP_TOKEN", "").strip())
    with urllib.request.urlopen(request, timeout=10) as response:
        return int(response.status), _redact(response.read(2048).decode("utf-8", "replace"))


def _send_email(cfg, text, event, payload):
    message = EmailMessage()
    message["Subject"] = f"[DestinedFX] {event}"
    message["From"] = os.getenv("SMTP_FROM", "").strip()
    message["To"] = cfg["to"]
    message.set_content(text)
    host = cfg["host"]
    port = int(os.getenv("SMTP_PORT", "587"))
    use_ssl = os.getenv("SMTP_SSL", "false").strip().lower() == "true"
    client = smtplib.SMTP_SSL(host, port, timeout=15) if use_ssl else smtplib.SMTP(host, port, timeout=15)
    try:
        if not use_ssl and os.getenv("SMTP_STARTTLS", "true").strip().lower() != "false":
            client.starttls()
        user = os.getenv("SMTP_USER", "").strip()
        password = os.getenv("SMTP_PASSWORD", "")
        if user:
            client.login(user, password)
        client.send_message(message)
    finally:
        try:
            client.quit()
        except Exception:
            pass
    return 200, "accepted"


SENDERS = {"webhook": _send_webhook, "whatsapp": _send_whatsapp, "email": _send_email}


def deliver_pending(db_path, limit=25):
    """Attempt every due delivery. Returns (attempted, delivered, failed)."""
    enabled = channels()
    attempted = delivered = failed = 0
    connection = sqlite3.connect(db_path, timeout=10, isolation_level=None)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA busy_timeout=10000")
    try:
        ensure_schema(connection)
        current = time.time()
        events = connection.execute(
            "SELECT * FROM notification_events ORDER BY id DESC LIMIT 200").fetchall()
        for event in events:
            payload = json.loads(event["payload"])
            text = message_for(event["event"], payload, event["pairing_id"])
            for name, cfg in enabled.items():
                row = connection.execute(
                    "SELECT * FROM notification_deliveries WHERE event_id=? AND channel=?",
                    (event["id"], name)).fetchone()
                if row:
                    if row["status"] == "DELIVERED":
                        continue
                    if row["status"] == "FAILED" and row["attempts"] >= MAX_ATTEMPTS:
                        continue
                    if current - float(row["updated"]) < RETRY_DELAY_SECONDS:
                        continue
                    attempts = int(row["attempts"]) + 1
                    delivery_id = row["id"]
                else:
                    attempts = 1
                    cursor = connection.execute(
                        "INSERT INTO notification_deliveries(event_id,channel,status,attempts,created,updated) "
                        "VALUES(?,?,?,?,?,?)",
                        (event["id"], name, "PENDING", 0, current, current))
                    delivery_id = cursor.lastrowid
                if attempted >= limit:
                    return attempted, delivered, failed
                attempted += 1
                try:
                    provider_status, detail = SENDERS[name](cfg, text, event["event"], payload)
                    state = "DELIVERED"
                    delivered += 1
                except urllib.error.HTTPError as error:
                    provider_status = int(error.code)
                    detail = _redact(error.read(2048).decode("utf-8", "replace"))
                    state = "FAILED"
                    failed += 1
                except Exception as error:
                    provider_status = 0
                    detail = type(error).__name__
                    state = "FAILED"
                    failed += 1
                connection.execute(
                    "UPDATE notification_deliveries SET status=?,attempts=?,provider_status=?,detail=?,updated=? WHERE id=?",
                    (state, attempts, str(provider_status), detail, time.time(), delivery_id))
                LOG.info("notification %s channel=%s status=%s provider_status=%s attempts=%s",
                         event["event"], name, state, provider_status, attempts)
    finally:
        connection.close()
    return attempted, delivered, failed


def history(db_path, pairing_id=None, limit=50):
    connection = sqlite3.connect(db_path, timeout=10)
    connection.row_factory = sqlite3.Row
    try:
        ensure_schema(connection)
        query = ("SELECT e.id,e.event,e.pairing_id,e.payload,e.created,"
                 "d.channel,d.status,d.attempts,d.provider_status,d.detail,d.updated "
                 "FROM notification_events e LEFT JOIN notification_deliveries d ON d.event_id=e.id")
        params: tuple = ()
        if pairing_id:
            query += " WHERE e.pairing_id=?"
            params = (pairing_id,)
        query += " ORDER BY e.id DESC, d.channel LIMIT ?"
        rows = connection.execute(query, (*params, limit * 3)).fetchall()
    finally:
        connection.close()
    grouped = {}
    for row in rows:
        item = grouped.setdefault(row["id"], {
            "event": row["event"], "pairing_id": row["pairing_id"],
            "payload": json.loads(row["payload"]), "created": row["created"], "deliveries": []})
        if row["channel"]:
            item["deliveries"].append({"channel": row["channel"], "status": row["status"],
                                       "attempts": row["attempts"],
                                       "provider_status": row["provider_status"],
                                       "detail": row["detail"]})
    return list(grouped.values())[:limit]


_worker_thread = None
_stop = threading.Event()


def _loop(db_path, interval):
    while not _stop.wait(interval):
        try:
            deliver_pending(db_path)
        except Exception:
            LOG.error("notification delivery loop failed; retrying")


def start(db_path, interval=3.0):
    global _worker_thread
    if _worker_thread and _worker_thread.is_alive():
        return
    try:
        Path(db_path).parent.mkdir(parents=True, exist_ok=True)
    except OSError:
        LOG.error("notification storage directory is not writable")
        return
    _stop.clear()
    _worker_thread = threading.Thread(target=_loop, args=(db_path, interval),
                                      name="destinedfx-notifier", daemon=True)
    _worker_thread.start()
    LOG.info("notification delivery started channels=%s", ",".join(sorted(channels())) or "none")


def stop():
    global _worker_thread
    _stop.set()
    if _worker_thread:
        _worker_thread.join(timeout=5)
    _worker_thread = None

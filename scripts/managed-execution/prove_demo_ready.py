#!/usr/bin/env python3
"""DestinedFX Bridge: prove one DEMO account from enrolment to /health/ready.

Reads every credential from a local file. Never prints a secret.
Run steps in order, or run everything with ``all``.

  python3 pair_terminal.py preflight
  python3 pair_terminal.py enroll      # managed account -> PROVISION job
  python3 pair_terminal.py worker      # named worker credential
  python3 pair_terminal.py claim       # claim job with signed attestation
  python3 pair_terminal.py finalize    # finalize attestation
  python3 pair_terminal.py ready       # PATCH READY
  python3 pair_terminal.py terminal    # terminal claim -> terminal token
  python3 pair_terminal.py heartbeat   # heartbeat loop + readiness check
  python3 pair_terminal.py all         # everything, then exit when ready

Environment (all optional except as noted):
  BRIDGE_BASE_URL            default http://127.0.0.1:8000
  BRIDGE_DB_PATH             default /workspaces/DESTINEDFX-ANALYZER5/.data/bridge.sqlite3
  SECRETS_DIR                default .data/secrets
  PAIRING_ID                 pairing id, or a unique prefix
  WORKER_ID                  default manual-worker-1
  HOST_GENERATION            default persistent-default (must match the bridge)
  ACCOUNT_LOGIN/SERVER/COMPANY/CURRENCY, ACCOUNT_MODE, BROKER_BRAND
  HEARTBEAT_SECONDS          default 5

Honesty note: in this Bridge mode (BRIDGE_HOST_MODE unset) the attestation slot
fields are stored but NOT verified, and a heartbeat is trusted on possession of
the terminal token. Passing this script proves the routes and the state machine,
not that a real MT5 terminal is logged in.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import sqlite3
import stat
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

BASE = os.environ.get("BRIDGE_BASE_URL", "http://127.0.0.1:8000").rstrip("/")
DB_PATH = os.environ.get("BRIDGE_DB_PATH", "/workspaces/DESTINEDFX-ANALYZER5/.data/bridge.sqlite3")
SECRETS = Path(os.environ.get("SECRETS_DIR", ".data/secrets"))
PAIRING_ID = os.environ.get("PAIRING_ID", "")
WORKER_ID = os.environ.get("WORKER_ID", "manual-worker-1")
HOST_GENERATION = os.environ.get("HOST_GENERATION", "persistent-default")
HEARTBEAT_SECONDS = max(2, int(os.environ.get("HEARTBEAT_SECONDS", "5")))

ACCOUNT = {
    "login": os.environ.get("ACCOUNT_LOGIN", "202933884"),
    "server": os.environ.get("ACCOUNT_SERVER", "Deriv-Demo"),
    "company": os.environ.get("ACCOUNT_COMPANY", "Deriv.com"),
    "currency": os.environ.get("ACCOUNT_CURRENCY", "USD"),
    "account_mode": os.environ.get("ACCOUNT_MODE", "DEMO"),
}
BROKER_BRAND = os.environ.get("BROKER_BRAND", "DERIV").upper()
ACCESS_TYPE = os.environ.get("ACCESS_TYPE", "MASTER").upper()

APP_TOKEN_FILE = SECRETS / "app-token"
WORKER_TOKEN_FILE = SECRETS / "worker-token"
TERMINAL_TOKEN_FILE = SECRETS / "terminal-token"
PASSWORD_FILE = SECRETS / "deriv-demo-password"
BOOTSTRAP_FILE = Path(os.environ.get("WORKER_BOOTSTRAP_TOKEN_FILE", str(SECRETS / "bootstrap.token")))
STEPUP_KEY_FILE = Path(os.environ.get("MANAGEMENT_STEP_UP_PRIVATE_KEY_FILE", str(SECRETS / "stepup-private.pem")))
STATE_FILE = SECRETS / "pair-terminal-state.json"


class Stop(Exception):
    """A step failed in a way the operator must see."""


def fail(code: str, message: str = "", http: int | None = None) -> "Stop":
    suffix = f" [{http}]" if http else ""
    return Stop(f"{code}{suffix}: {message}".rstrip(": "))


# ---------------------------------------------------------------- helpers

def utc_iso(epoch: float | None = None) -> str:
    moment = datetime.fromtimestamp(epoch if epoch is not None else time.time(), timezone.utc)
    return moment.isoformat().replace("+00:00", "Z")


def read_secret(path: Path, what: str) -> str:
    try:
        value = path.read_text(encoding="utf-8").strip()
    except OSError:
        raise fail("SECRET_FILE_MISSING", f"{what} file is not readable at {path}") from None
    if not value:
        raise fail("SECRET_FILE_EMPTY", f"{what} file is empty at {path}")
    return value


def write_secret(path: Path, value: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            fd = -1
            stream.write(value)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
    finally:
        if fd >= 0:
            os.close(fd)
    os.replace(tmp, path)


def load_state() -> dict:
    try:
        return json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save_state(**values) -> None:
    state = load_state()
    state.update(values)
    write_secret(STATE_FILE, json.dumps(state, indent=2, sort_keys=True))


def call(method: str, path: str, body=None, headers: dict | None = None, timeout: float = 20.0):
    data = None if body is None else json.dumps(body, separators=(",", ":")).encode()
    request = urllib.request.Request(BASE + path, data=data, method=method,
                                     headers={"Accept": "application/json", **(headers or {})})
    if data is not None:
        request.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read(1_000_000)
            return response.status, json.loads(raw.decode() or "null")
    except urllib.error.HTTPError as error:
        raw = error.read(200_000)
        try:
            payload = json.loads(raw.decode() or "null")
        except ValueError:
            payload = raw.decode("utf-8", "replace")[:300]
        return error.code, payload
    except urllib.error.URLError as error:
        raise fail("BRIDGE_UNREACHABLE", f"{BASE} did not answer: {error.reason}") from None
    except TimeoutError:
        raise fail("BRIDGE_TIMEOUT", f"{BASE} did not answer in {timeout:.0f}s") from None


def error_of(payload) -> tuple[str, str]:
    if isinstance(payload, dict):
        detail = payload.get("detail", payload)
        if isinstance(detail, dict):
            return str(detail.get("code") or "HTTP_ERROR"), str(detail.get("message") or "")
        if isinstance(detail, str):
            return "HTTP_ERROR", detail
    return "HTTP_ERROR", str(payload)[:200]


def expect(status: int, payload, allowed: tuple[int, ...], step: str):
    if status not in allowed:
        code, message = error_of(payload)
        raise fail(f"{step}_{code}", message, status)
    return payload


def canonical(evidence: dict) -> str:
    payload = {k: evidence[k] for k in sorted(evidence) if k != "signature"}
    return json.dumps(payload, sort_keys=True, separators=(",", ":"))


def sign(secret: str, evidence: dict) -> str:
    return hmac.new(secret.encode(), canonical(evidence).encode(), hashlib.sha256).hexdigest()


def db_rows(sql: str, params: tuple = ()) -> list[dict]:
    path = Path(DB_PATH)
    if not path.exists():
        raise fail("BRIDGE_DB_MISSING", f"no bridge database at {DB_PATH}")
    connection = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=5)
    connection.row_factory = sqlite3.Row
    try:
        return [dict(row) for row in connection.execute(sql, params).fetchall()]
    finally:
        connection.close()


# ---------------------------------------------------------------- 0 preflight

def preflight():
    status, payload = call("GET", "/health")
    expect(status, payload, (200,), "PREFLIGHT")
    if payload.get("bridge_role") != "MAIN":
        raise fail("BRIDGE_NOT_MAIN", f"bridge_role is {payload.get('bridge_role')!r}; execution needs MAIN")
    status, config = call("GET", "/health/config")
    expect(status, config, (200,), "PREFLIGHT_CONFIG")
    blockers = config.get("automatic_pairing_blockers") or []
    if blockers:
        raise fail("BRIDGE_CONFIGURATION_INCOMPLETE", ", ".join(blockers))
    if not config.get("automatic_pairing_ready"):
        raise fail("BRIDGE_CONFIGURATION_INCOMPLETE", "automatic pairing is not ready")
    print(f"preflight ok: role={payload.get('bridge_role')} durable={config.get('host_profile')}")
    return config


def split_db_paths():
    for path in (Path(DB_PATH), Path(DB_PATH).with_name(Path(DB_PATH).name + "-wal"),
                 Path(DB_PATH).with_name(Path(DB_PATH).name + "-shm")):
        if path.exists() and (path.stat().st_mode & 0o004):
            print(f"warn: {path.name} is world-readable; run: chmod 600 {path}")


# ---------------------------------------------------------------- 1 pairing

def resolve_pairing() -> dict:
    """Find the auto-paired DEMO profile and refresh its one-time pairing code."""
    if not STEPUP_KEY_FILE.exists():
        raise fail("STEPUP_KEY_MISSING", f"management private key not found at {STEPUP_KEY_FILE}")
    device_id = os.environ.get("DEVICE_ID", "").strip()
    rows = db_rows("SELECT id,owner_subject,owner_tenant,consumed,revocation_pending FROM pairings ORDER BY created DESC")
    if not rows:
        subject = os.environ.get("MANAGEMENT_SUBJECT", "").strip()
        if not subject or not device_id:
            raise fail("NO_PAIRING", "no pairing; pair the app first, or set MANAGEMENT_SUBJECT and DEVICE_ID")
        pairing = {"id": None, "owner_subject": subject, "owner_tenant": subject,
                   "consumed": 0, "revocation_pending": 0}
    elif PAIRING_ID:
        matches = [row for row in rows if row["id"].startswith(PAIRING_ID)]
        if len(matches) != 1:
            raise fail("PAIRING_NOT_FOUND", f"{len(matches)} pairings match PAIRING_ID")
        pairing = matches[0]
    else:
        paired = [row for row in rows if not row["revocation_pending"]]
        if len(paired) != 1:
            raise fail("PAIRING_AMBIGUOUS", "set PAIRING_ID (a unique prefix) to choose the pairing")
        pairing = paired[0]
    if not pairing["owner_subject"] or not pairing["owner_tenant"]:
        raise fail("PAIRING_OWNER_UNBOUND", "pairing has no management owner; re-pair from the app")
    if pairing["owner_subject"] != pairing["owner_tenant"]:
        raise fail("PAIRING_OWNER_INVALID", "owner_subject and owner_tenant differ")
    if not device_id:
        auto = db_rows("SELECT device_id,profile_key FROM auto_pairings WHERE pairing_id=?", (pairing["id"],))
        if len(auto) != 1:
            raise fail("AUTO_PAIRING_NOT_FOUND", "pairing is not a permanent auto-pairing; set DEVICE_ID")
        device_id = auto[0]["device_id"]
        profile = auto[0]["profile_key"]
    else:
        profile = f"{BROKER_BRAND}_{ACCOUNT['account_mode']}"
    jwt_value = mint_identity(pairing["owner_subject"])
    status, payload = call("POST", "/v1/app/auto-pair",
                           {"broker_brand": BROKER_BRAND, "account_mode": ACCOUNT["account_mode"],
                            "device_id": device_id},
                           {"X-Management-Identity": jwt_value})
    payload = expect(status, payload, (200,), "AUTO_PAIR")
    if pairing["id"] is not None and payload.get("pairing_id") != pairing["id"]:
        raise fail("PAIRING_ID_MISMATCH", "the bridge returned a different pairing id")
    if pairing["id"] is None:
        refreshed = db_rows("SELECT id,owner_subject,owner_tenant FROM pairings WHERE id=?",
                            (payload["pairing_id"],))
        if not refreshed:
            raise fail("PAIRING_NOT_STORED", "the bridge did not store the new pairing")
        pairing = {**refreshed[0], "consumed": 0, "revocation_pending": 0}
    write_secret(APP_TOKEN_FILE, payload["app_token"])
    save_state(pairing_id=payload["pairing_id"], device_id=device_id, profile=profile,
               access_token_saved=True)
    print(f"pairing ok: id={payload['pairing_id'][:8]} reused={payload.get('reused')}")
    return {"pairing": pairing, "identity": jwt_value, "device_id": device_id,
            "app_token": payload["app_token"], "pairing_code": payload["pairing_code"]}


def mint_identity(subject: str) -> str:
    try:
        import jwt as pyjwt
        from cryptography.hazmat.primitives import serialization
    except ImportError:
        raise fail("JWT_LIBRARY_MISSING", "install PyJWT[crypto] and cryptography") from None
    key = serialization.load_pem_private_key(STEPUP_KEY_FILE.read_bytes(), password=None)
    now_epoch = int(time.time())
    claims = {
        "iss": os.environ.get("MANAGEMENT_STEP_UP_ISSUER", "destinedfx-management"),
        "aud": os.environ.get("MANAGEMENT_STEP_UP_AUDIENCE", "destinedfx-bridge"),
        "sub": subject,
        "tenant_id": subject,
        "sid": os.environ.get("MANAGEMENT_SESSION_ID", "local-operator-session"),
        "jti": uuid.uuid4().hex,
        "iat": now_epoch,
        "exp": now_epoch + 600,
        "purpose": "bridge_pairing",
    }
    token = pyjwt.encode(claims, key, algorithm="EdDSA")
    return token.decode() if isinstance(token, bytes) else token



# ---------------------------------------------------------------- 2 enrol

def enroll(ctx: dict):
    password = read_secret(PASSWORD_FILE, "DERIV DEMO password")
    body = {
        "login": ACCOUNT["login"], "server": ACCOUNT["server"], "password": password,
        "access_type": ACCESS_TYPE, "account_mode": ACCOUNT["account_mode"], "consent": True,
        "broker_brand": BROKER_BRAND,
        "cost_model": os.environ.get("COST_MODEL", "OBSERVED_ROUND_TURN"),
        "commission_per_lot": float(os.environ.get("COMMISSION_PER_LOT", "0")),
        "cost_evidence": os.environ.get("COST_EVIDENCE", ""),
        "credential_generation": os.environ.get("CREDENTIAL_GENERATION", f"{BROKER_BRAND}-{ACCOUNT['account_mode'].lower()}-1"),
    }
    status, payload = call("POST", "/v1/app/managed-account", body,
                           {"Authorization": "Bearer " + ctx["app_token"],
                            "X-Management-Identity": ctx["identity"]})
    if status == 409 and error_of(payload)[0] == "PAIRING_TERMINAL_ALREADY_ACTIVE":
        job = current_job(ctx["pairing"]["id"])
        if job and job["status"] in ("AWAITING_ATTESTATION", "QUEUED", "READY"):
            print(f"enrol skipped: job {job['id'][:8]} already {job['status']}")
            return job["id"]
        raise fail("PAIRING_TERMINAL_ALREADY_ACTIVE",
                   f"job {job['id'][:8] if job else '?'} is {job['status'] if job else '?'}; revoke and clean up first")
    payload = expect(status, payload, (202,), "ENROL")
    job_id = payload.get("job_id")
    if not job_id:
        raise fail("ENROL_NO_JOB", "the bridge did not return a job id")
    save_state(job_id=job_id)
    print(f"enrol ok: job={job_id[:8]} status={payload.get('status')}")
    return job_id


def current_job(pairing_id: str) -> dict | None:
    rows = db_rows("SELECT * FROM worker_jobs WHERE pairing_id=? AND kind='PROVISION' ORDER BY created DESC LIMIT 1",
                   (pairing_id,))
    return rows[0] if rows else None


# ---------------------------------------------------------------- 3 worker

def worker(ctx: dict) -> str:
    bootstrap = read_secret(BOOTSTRAP_FILE, "worker bootstrap token")
    if WORKER_TOKEN_FILE.exists():
        existing = read_secret(WORKER_TOKEN_FILE, "worker token")
        status, payload = call("GET", "/v1/worker/identity", headers={"Authorization": "Bearer " + existing})
        if status == 200 and payload.get("worker_id") == WORKER_ID:
            print(f"worker ok: {WORKER_ID} reused")
            return existing
    status, payload = call("POST", "/v1/operator/workers",
                           {"worker_id": WORKER_ID, "expires_in_seconds": 86400},
                           {"Authorization": "Bearer " + bootstrap})
    if status == 201:
        write_secret(WORKER_TOKEN_FILE, payload["credential"])
        print(f"worker ok: {WORKER_ID} created")
        return payload["credential"]
    if status == 409 and error_of(payload)[0] == "WORKER_EXISTS":
        status, payload = call("POST", f"/v1/operator/workers/{WORKER_ID}/rotate", {},
                               {"Authorization": "Bearer " + bootstrap})
        payload = expect(status, payload, (200, 201), "WORKER_ROTATE")
        write_secret(WORKER_TOKEN_FILE, payload["credential"])
        print(f"worker ok: {WORKER_ID} rotated")
        return payload["credential"]
    expect(status, payload, (201,), "WORKER")
    raise fail("WORKER_UNREACHABLE")


# ---------------------------------------------------------------- 4 attestation + claim

def attestation(pairing_id: str, job_id: str, secret: str, linux_uid: int) -> dict:
    now_epoch = time.time()
    slot_id = os.environ.get("SLOT_ID", f"slot-{pairing_id[:8]}")
    evidence = {
        "pairing_id": pairing_id,
        "worker_id": WORKER_ID,
        "job_id": job_id,
        "slot_id": slot_id,
        "linux_uid": linux_uid,
        "wine_prefix": os.environ.get("WINE_PREFIX", str(Path.home() / ".wine-mt5")),
        "terminal_path": os.environ.get("TERMINAL_PATH", "/opt/mt5/terminal64.exe"),
        "process_identity": os.environ.get("PROCESS_IDENTITY", f"manual-worker:{slot_id}"),
        "ea_identity": os.environ.get("EA_IDENTITY", "DestinedFXTraderEA"),
        "broker_brand": BROKER_BRAND,
        "login": ACCOUNT["login"],
        "server": ACCOUNT["server"],
        "account_mode": ACCOUNT["account_mode"],
        "host_generation": HOST_GENERATION,
        "issued_at": now_epoch,
        "expires_at": now_epoch + 600,
        "nonce": secrets.token_hex(16),
    }
    # Only send fields we intend to sign. The bridge signs exclude_unset fields.
    display = os.environ.get("DISPLAY", "")
    if 2 <= len(display) <= 4:
        evidence["display"] = display
    evidence["signature"] = sign(secret, evidence)
    return evidence


def claim(ctx: dict, job_id: str, worker_token: str) -> dict:
    job = current_job(ctx["pairing"]["id"])
    if job and job["status"] in ("LEASED", "PROVISIONING", "AUTHENTICATING") and job["worker_id"] == WORKER_ID:
        rows = db_rows("SELECT id,finalized FROM worker_attestations WHERE job_id=? AND worker_id=? AND used=1",
                       (job["id"], WORKER_ID))
        if rows:
            print(f"claim skipped: job {job['id'][:8]} already leased with attestation")
            return {"job_id": job["id"], "attestation_id": rows[0]["id"],
                    "skipped": True, "pairing_code": None}
    if job and job["status"] == "READY":
        raise fail("JOB_ALREADY_READY", "the provisioning job is already READY; run heartbeat")
    linux_uid = int(os.environ.get("LINUX_UID", "1000"))
    if linux_uid <= 0:
        raise fail("LINUX_UID_INVALID", "set LINUX_UID to a positive uid")
    for attempt in (1, 2):
        body = {"worker_id": WORKER_ID, "max_terminals": 1, "active_terminals": 0,
                "attestation": attestation(ctx["pairing"]["id"], job_id, worker_token, linux_uid)}
        status, payload = call("POST", "/v1/worker/jobs/claim", body,
                               {"Authorization": "Bearer " + worker_token})
        payload = expect(status, payload, (200,), "CLAIM")
        if payload.get("status") == "ATTESTATION_REQUIRED":
            raise fail("CLAIM_REJECTED_ATTESTATION",
                       "the bridge did not accept the attestation; check login/server/brand/mode and host generation")
        if payload.get("job") is None and not payload.get("job_id"):
            if attempt == 1:
                time.sleep(1.0)
                continue
            raise fail("CLAIM_NO_JOB", "no job is available to claim; enrol again")
        break
    if not payload.get("job_id"):
        raise fail("CLAIM_NO_JOB", "no job is available to claim")
    evidence = payload.get("isolation_evidence") or {}
    attestation_id = evidence.get("id")
    if not attestation_id:
        raise fail("CLAIM_NO_ATTESTATION", "the claim returned no isolation evidence id")
    save_state(job_id=payload["job_id"], attestation_id=attestation_id)
    if payload.get("pairing_code"):
        save_state(pairing_code=payload["pairing_code"])
        write_secret(SECRETS / "pairing-code-current", payload["pairing_code"])
    account = payload.get("account") or {}
    if account.get("login") != ACCOUNT["login"] or account.get("account_mode") != ACCOUNT["account_mode"]:
        raise fail("CLAIM_ACCOUNT_MISMATCH", "the claimed account does not match the enrolled account")
    print(f"claim ok: job={payload['job_id'][:8]} attestation={attestation_id[:8]}")
    return {"job_id": payload["job_id"], "attestation_id": attestation_id,
            "pairing_code": payload.get("pairing_code"), "skipped": False}


def finalize(ctx: dict, worker_token: str, attestation_id: str):
    rows = db_rows("SELECT finalized,terminal_path,process_identity,ea_identity FROM worker_attestations WHERE id=?",
                   (attestation_id,))
    if not rows:
        raise fail("ATTESTATION_NOT_FOUND", "the claimed attestation is not in the database")
    if rows[0]["finalized"]:
        print("finalize skipped: already finalized")
        return
    evidence = {
        "attestation_id": attestation_id,
        "worker_id": WORKER_ID,
        "terminal_path": rows[0]["terminal_path"],
        "process_identity": rows[0]["process_identity"],
        "ea_identity": rows[0]["ea_identity"],
    }
    evidence["signature"] = sign(worker_token, evidence)
    status, payload = call("POST", "/v1/worker/attestations/finalize", evidence,
                           {"Authorization": "Bearer " + worker_token})
    payload = expect(status, payload, (200,), "FINALIZE")
    print(f"finalize ok: {payload.get('status')}")


def patch_ready(ctx: dict, worker_token: str, job_id: str):
    job = current_job(ctx["pairing"]["id"])
    if job and job["status"] == "READY":
        print("ready skipped: job already READY")
        return
    status, payload = call("PATCH", f"/v1/worker/jobs/{job_id}",
                           {"status": "READY", "worker_id": WORKER_ID},
                           {"Authorization": "Bearer " + worker_token})
    payload = expect(status, payload, (200,), "READY")
    print(f"ready ok: {payload}")


# ---------------------------------------------------------------- 5 terminal

def terminal(ctx: dict, pairing_code: str | None):
    account = {"login": ACCOUNT["login"], "server": ACCOUNT["server"], "company": ACCOUNT["company"],
               "currency": ACCOUNT["currency"], "account_mode": ACCOUNT["account_mode"]}
    status, payload = call("POST", "/v1/terminal/claim",
                           {"pairing_code": pairing_code, "terminal_instance_id": f"manual-{uuid.uuid4()}",
                            "account": account})
    if status == 401:
        raise fail("TERMINAL_CLAIM_REJECTED",
                   "code expired, already used, or login/server/company/mode mismatch")
    payload = expect(status, payload, (200,), "TERMINAL_CLAIM")
    write_secret(TERMINAL_TOKEN_FILE, payload["terminal_token"])
    print(f"terminal ok: terminal_id={payload['terminal_id'][:8]}")
    return payload["terminal_token"]


def heartbeat_body(terminal_token: str, state: str = "READY", trade_allowed: bool = True) -> dict:
    return {
        "state": state,
        "timestamp": utc_iso(),
        "terminal_connected": True,
        "trade_allowed": trade_allowed,
        "account": dict(ACCOUNT),
        "configuration": {},
        "open_positions": [], "active_orders": [], "closed_deals": [],
        "broker_quotes": [], "broker_candles": [],
        "news_verdict": {},
    }


def beat(terminal_token: str) -> dict:
    payload = heartbeat_body(terminal_token)
    status, body = call("POST", "/v1/terminal/heartbeat", payload,
                        {"Authorization": "Bearer " + terminal_token})
    return expect(status, body, (200,), "HEARTBEAT")


def readiness() -> tuple[int, dict]:
    return call("GET", "/health/ready")


def heartbeat_loop(run_seconds: float | None, until_ready: bool):
    token_value = read_secret(TERMINAL_TOKEN_FILE, "terminal token")
    deadline = None if run_seconds is None else time.time() + run_seconds
    print(f"heartbeat loop: every {HEARTBEAT_SECONDS}s" + ("" if deadline is None else f" for {run_seconds:.0f}s"))
    while True:
        beat(token_value)
        status, ready = readiness()
        if status == 200 and ready.get("status") == "ready":
            print(f"/health/ready: ready ({ready.get('verified_terminal_pairing', ready.get('per_user_terminal_isolation'))})")
            if until_ready:
                return
        else:
            code = error_of(ready)[0]
            print(f"/health/ready: {status} {code}")
        if deadline is not None and time.time() >= deadline:
            return
        time.sleep(HEARTBEAT_SECONDS)


# ---------------------------------------------------------------- commands

def run_all(args: set[str]):
    preflight()
    split_db_paths()
    ctx = resolve_pairing()
    job = current_job(ctx["pairing"]["id"])
    if job and job["status"] == "READY" and TERMINAL_TOKEN_FILE.exists():
        print(f"job {job['id'][:8]} is already READY; heartbeating")
        heartbeat_loop(None if "--forever" in args else 30.0, until_ready="--forever" not in args)
        return
    job_id = enroll(ctx)
    job = current_job(ctx["pairing"]["id"])
    if job and job["status"] == "READY":
        raise fail("JOB_READY_WITHOUT_TERMINAL",
                   "job is READY but no terminal token exists; run the terminal claim with a fresh pairing code")
    worker_token = worker(ctx)
    claimed = claim(ctx, job_id, worker_token)
    finalize(ctx, worker_token, claimed["attestation_id"])
    patch_ready(ctx, worker_token, claimed["job_id"])
    code = claimed.get("pairing_code") or read_secret(SECRETS / "pairing-code-current", "pairing code")
    terminal(ctx, code)
    heartbeat_loop(None if "--forever" in args else 30.0, until_ready="--forever" not in args)


def main(argv: list[str]) -> int:
    command = argv[1] if len(argv) > 1 else "all"
    args = set(argv[1:])
    try:
        if command == "preflight":
            preflight()
        elif command == "all":
            run_all(args)
        elif command == "heartbeat":
            heartbeat_loop(None if "--forever" in args else 30.0, until_ready="--forever" not in args)
        else:
            ctx = resolve_pairing()
            job_id = load_state().get("job_id")
            if command == "enroll":
                enroll(ctx)
            elif command == "worker":
                worker(ctx)
            elif command == "claim":
                if not job_id:
                    job_id = enroll(ctx)
                claim(ctx, job_id, read_secret(WORKER_TOKEN_FILE, "worker token"))
            elif command == "finalize":
                finalize(ctx, read_secret(WORKER_TOKEN_FILE, "worker token"),
                         load_state()["attestation_id"])
            elif command == "ready":
                patch_ready(ctx, read_secret(WORKER_TOKEN_FILE, "worker token"), job_id)
            elif command == "terminal":
                code = load_state().get("pairing_code") or read_secret(SECRETS / "pairing-code-current", "pairing code")
                terminal(ctx, code)
            else:
                raise fail("UNKNOWN_COMMAND", command)
    except Stop as stop:
        print(f"STOP: {stop}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

"""Windows-only, fail-closed MT5 provisioning worker for managed protocol v1.

The worker never logs claim responses, credentials, bearer tokens, or subprocess
arguments. Importing this module is safe on non-Windows hosts for unit testing.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import hmac
import ipaddress
import math
import json
import logging
import os
import re
import signal
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import tomllib
import urllib.error
import urllib.parse
import urllib.request
import uuid
from enum import Enum
from pathlib import Path
from typing import Any
from mt5_journal import classify_mt5_journal, classify_mt5_journal_failure, latest_journal_file, read_recent_mt5_journal

LOG = logging.getLogger("destinedfx.worker")
SAFE_ID = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
SAFE_CODE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
LOGIN = re.compile(r"^[0-9]{1,20}$")
SAFE_SERVER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
SAFE_SYMBOL = re.compile(r"^[A-Za-z0-9._-]{1,32}$")
VALID_ACCESS = {"MASTER", "INVESTOR"}
SUPPORTED_BROKER_BRANDS = {"FBS", "EXNESS", "HFM", "DERIV"}
BROKER_BRAND_PATTERN = re.compile(r"^[A-Z0-9][A-Z0-9 .&_-]{1,31}$")


def broker_brand_valid(brand):
    value = str(brand or "").strip().upper()
    if not value or value == "UNKNOWN":
        return False
    normalized = "".join(ch for ch in value if ch.isalnum())
    if len(normalized) < 2 or len(normalized) > 32:
        return False
    # This worker installs only the four supported terminals; an unknown or
    # unsupported brand must never reach the login path.
    if value not in SUPPORTED_BROKER_BRANDS:
        return False
    return bool(BROKER_BRAND_PATTERN.fullmatch(value))

def classify_terminal_journal(text: str, since_epoch: float | None = None) -> str:
    """Return a bounded code for a real MT5 authorization-failure line only."""
    return classify_mt5_journal(text, since_epoch)

def login_password(account: dict[str, Any]) -> str:
    """Prefer an explicitly supplied investor password for read-only login attempts."""
    investor = account.get("investor_password")
    if isinstance(investor, str) and investor and "\r" not in investor and "\n" not in investor:
        return investor
    return str(account.get("password", ""))


class ProcessState(str, Enum):
    OWNED_RUNNING = "OWNED_RUNNING"
    DEFINITELY_DEAD = "DEFINITELY_DEAD"
    UNKNOWN = "UNKNOWN"
    IDENTITY_MISMATCH = "IDENTITY_MISMATCH"

def validate_origin(raw: str) -> str | None:
    value = (raw or "").strip().rstrip("/")
    try:
        parsed = urllib.parse.urlparse(value)
        host = (parsed.hostname or "").lower().rstrip(".")
        port = parsed.port
    except (ValueError, UnicodeError):
        return None
    # HTTP is permitted only for this same-host Codespaces worker when the
    # explicit loopback guard is set. Remote workers continue to require HTTPS.
    loopback_enabled = os.environ.get("DESTINEDFX_ALLOW_LOOPBACK_CONTROL_PLANE", "").lower() == "true"
    loopback = host in {"127.0.0.1", "::1"} and parsed.scheme == "http"
    if loopback_enabled and loopback:
        if (parsed.username or parsed.password or parsed.query or parsed.fragment
                or parsed.path not in ("", "/") or port is None or not (1 <= port <= 65535)):
            return None
        return f"http://{host}:{port}"
    placeholder = (host in {"example.com", "example.net", "testserver", "bridge.example", "localhost"}
                   or host.endswith(".example") or host.startswith("your-")
                   or host.startswith("placeholder") or host.endswith((".localhost", ".test", ".invalid")) or "example" in host)
    if (not host or parsed.scheme != "https" or parsed.username or parsed.password
            or parsed.query or parsed.fragment or parsed.path not in ("", "/") or placeholder
            or port is not None and not (1 <= port <= 65535)):
        return None
    host_for_url = host.strip("[]")
    try:
        address = ipaddress.ip_address(host_for_url)
        if not address.is_global:
            return None
    except ValueError:
        if ":" in host_for_url or re.fullmatch(r"[0-9.]+", host_for_url):
            return None
    serialized_host = f"[{host_for_url}]" if ":" in host_for_url else host_for_url
    return f"https://{serialized_host}" + (f":{port}" if port else "")


class ProvisionError(Exception):
    def __init__(self, code: str):
        self.code = code
        super().__init__(code)


def safe_child(root: Path, name: str) -> Path:
    if not SAFE_ID.fullmatch(name):
        raise ProvisionError("INVALID_IDENTIFIER")
    root = root.resolve()
    child = (root / name).resolve()
    if child.parent != root:
        raise ProvisionError("INVALID_PATH")
    return child


def terminal_records(root: Path) -> list[tuple[Path, dict[str, Any]]]:
    """Read only worker-owned terminal markers; malformed markers are ignored."""
    records = []
    if not root.exists():
        return records
    for marker in root.glob("*/terminal/.destinedfx-worker.json"):
        try:
            data = json.loads(marker.read_text(encoding="utf-8"))
            if isinstance(data, dict) and SAFE_ID.fullmatch(str(data.get("job_id", ""))) and SAFE_ID.fullmatch(str(data.get("pairing_id", ""))):
                records.append((marker, data))
        except (OSError, ValueError, TypeError, json.JSONDecodeError):
            continue
    return records


def process_is_owned(pid: int, executable: Path) -> ProcessState:
    """Inspect a recorded process without treating inconclusive evidence as death."""
    if pid <= 0:
        return ProcessState.DEFINITELY_DEAD
    if os.name != "nt":
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return ProcessState.DEFINITELY_DEAD
        except OSError:
            return ProcessState.UNKNOWN
        proc_exe = Path(f"/proc/{pid}/exe")
        try:
            if not proc_exe.exists():
                return ProcessState.UNKNOWN
            return (ProcessState.OWNED_RUNNING if proc_exe.resolve() == executable.resolve()
                    else ProcessState.IDENTITY_MISMATCH)
        except (OSError, RuntimeError):
            return ProcessState.UNKNOWN
    escaped = str(executable.resolve()).replace("'", "''")
    script = (f"$p=Get-CimInstance Win32_Process -Filter 'ProcessId = {pid}'; "
              f"if(-not $p -or -not $p.ExecutablePath) {{exit 1}}; "
              f"if(([IO.Path]::GetFullPath($p.ExecutablePath) -ine '{escaped}')) {{exit 2}}; exit 0")
    try:
        result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return ProcessState.UNKNOWN
    return {0: ProcessState.OWNED_RUNNING, 1: ProcessState.DEFINITELY_DEAD,
            2: ProcessState.IDENTITY_MISMATCH}.get(result.returncode, ProcessState.UNKNOWN)


def write_marker_atomic(path: Path, record: dict[str, Any]) -> None:
    """Durably replace a lifecycle marker without exposing a partial JSON file."""
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as stream:
            stream.write(json.dumps(record, separators=(",", ":")))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        try:
            directory_fd = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(directory_fd)
            finally:
                os.close(directory_fd)
        except OSError:
            pass
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


def update_marker(path: Path, record: dict[str, Any]) -> None:
    write_marker_atomic(path, record)


def recorded_terminal_executable(marker: Path, record: dict[str, Any]) -> Path:
    """Return the absolute executable recorded for this worker-owned terminal."""
    raw = record.get("executable")
    if not isinstance(raw, str) or not raw.strip():
        raise ProvisionError("TERMINAL_MARKER_EXECUTABLE_MISSING")
    candidate = Path(raw)
    if not candidate.is_absolute():
        raise ProvisionError("TERMINAL_MARKER_EXECUTABLE_INVALID")
    terminal_home = marker.parent.resolve()
    executable = candidate.resolve()
    if executable.parent != terminal_home:
        raise ProvisionError("TERMINAL_MARKER_EXECUTABLE_INVALID")
    return executable


def terminate_owned_process(pid: int, executable: Path) -> ProcessState:
    """Terminate only an identity-verified process and re-check that it exited."""
    state = process_is_owned(pid, executable)
    if state != ProcessState.OWNED_RUNNING:
        return state
    if os.name != "nt":
        try:
            os.kill(pid, signal.SIGTERM)
            for _ in range(20):
                if process_is_owned(pid, executable) == ProcessState.DEFINITELY_DEAD:
                    return ProcessState.DEFINITELY_DEAD
                time.sleep(0.05)
            return ProcessState.UNKNOWN
        except OSError:
            return ProcessState.UNKNOWN
    escaped = str(executable.resolve()).replace("'", "''")
    script = (f"$p=Get-CimInstance Win32_Process -Filter 'ProcessId = {pid}'; "
              f"if(-not $p -or -not $p.ExecutablePath) {{exit 1}}; "
              f"if(([IO.Path]::GetFullPath($p.ExecutablePath) -ine '{escaped}')) {{exit 2}}; "
              f"Stop-Process -Id {pid} -Force -ErrorAction Stop; Start-Sleep -Milliseconds 200; "
              f"$q=Get-CimInstance Win32_Process -Filter 'ProcessId = {pid}'; if($q) {{exit 3}}; exit 0")
    try:
        result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return ProcessState.UNKNOWN
    return ProcessState.DEFINITELY_DEAD if result.returncode == 0 else (ProcessState.IDENTITY_MISMATCH if result.returncode == 2 else ProcessState.UNKNOWN)


def restart_ini_contents(record: dict[str, Any]) -> str:
    """Build a restart INI from non-secret, worker-recorded identity only."""
    login = record.get("expected_login", "")
    server = record.get("expected_server", "")
    mode = record.get("account_mode", "")
    access = record.get("access_type", "")
    brand = record.get("broker_brand", "")
    bridge_url = record.get("bridge_url", "")
    if not (LOGIN.fullmatch(str(login)) and SAFE_SERVER.fullmatch(str(server)) and mode in {"DEMO", "LIVE", "UNVERIFIED", ""}
            and access in VALID_ACCESS and broker_brand_valid(brand) and validate_origin(str(bridge_url))):
        raise ProvisionError("RESTART_CONFIGURATION_UNVERIFIED")
    expected_mode = mode if mode in {"DEMO", "LIVE"} else ""
    allow_trade = "1" if access == "MASTER" else "0"
    # MT5 reads this file as Windows text: every line ends in CRLF.
    return ("[Common]\r\n"
            f"Login={login}\r\nServer={server}\r\nKeepPrivate=1\r\nNewsEnable=0\r\nProxyEnable=0\r\n"
            f"\r\n[Experts]\r\nAllowLiveTrading={allow_trade}\r\nAllowDllImport=0\r\nEnabled=1\r\nAccount=1\r\nProfile=1\r\n"
            "\r\n[StartUp]\r\nExpert=DestinedFXTraderEA\r\nSymbol=EURUSD\r\nPeriod=M5\r\n"
            "ExpertParameters=DestinedFXTraderEA.set\r\n"
            "\r\n[Expert]\r\nAllowLive=true\r\nAllowImport=false\r\nAllowWebRequest=true\r\n"
            "\r\n[WebRequest]\r\nAllowWebRequest=true\r\nURL=http://127.0.0.1:8000\r\nURL1=http://localhost:8000\r\n")


def supervise_terminals(settings: dict, base: str | None = None, token: str | None = None,
                        worker_id: str | None = None) -> list[dict[str, Any]]:
    """Reconcile owned terminals and retry crashed portable terminals with bounded backoff.

    Restarting a process never restores READY. The bridge must observe a fresh,
    authenticated, account-matched EA heartbeat before the owning job becomes READY.
    """
    root = Path(settings["data_root"]).resolve()
    max_retries = max(0, min(3, int(settings.get("max_restart_retries", 3))))
    results = []
    for marker, record in terminal_records(root):
        terminal_home = marker.parent
        try:
            executable = recorded_terminal_executable(marker, record)
        except ProvisionError as exc:
            record["status"] = "OPERATOR_REVIEW"
            try:
                update_marker(marker, record)
            except OSError:
                pass
            LOG.error("Terminal marker rejected for job %s (%s)", record.get("job_id", "unknown"), exc.code)
            results.append({"job_id": record.get("job_id", "unknown"), "status": "OPERATOR_REVIEW", "error": exc.code})
            continue
        pid = int(record.get("pid", 0) or 0)
        backend_status = None
        if base and token and worker_id:
            try:
                backend_status = request_json(
                    f"{base.rstrip('/')}/v1/worker/jobs/{urllib.parse.quote(record['job_id'], safe='')}/status?worker_id={urllib.parse.quote(worker_id, safe='')}",
                    token, "GET").get("status")
            except ProvisionError:
                backend_status = None
        state = process_is_owned(pid, executable)
        if state == ProcessState.OWNED_RUNNING:
            if record.get("restart_requires_reauthentication"):
                acknowledged = bool(record.get("restart_auth_acknowledged"))
                fresh_ready = backend_status == "READY" and acknowledged
                started = float(record.get("last_restart", time.time()) or time.time())
                if not fresh_ready and time.time() - started >= max(1, int(settings.get("auth_timeout_seconds", 300))):
                    ended = terminate_owned_process(pid, executable)
                    if ended == ProcessState.DEFINITELY_DEAD:
                        remove_terminal_configs(terminal_home.parent)
                        record["status"] = "FAILED"
                        record["restart_requires_reauthentication"] = False
                        update_marker(marker, record)
                        if base and token and worker_id:
                            try:
                                post_state(base, token, record["job_id"], worker_id, "FAILED", "AUTH_TIMEOUT", "Terminal authentication timed out")
                            except ProvisionError:
                                pass
                        results.append({"job_id": record["job_id"], "status": "FAILED"})
                        continue
                    record["status"] = "OPERATOR_REVIEW"
                    update_marker(marker, record)
                    results.append({"job_id": record["job_id"], "status": "OPERATOR_REVIEW", "process_state": ended.value})
                    continue
                if backend_status == "AUTHENTICATING":
                    if not record.get("restart_auth_acknowledged"):
                        record["restart_auth_acknowledged"] = True
                    record["status"] = "AUTHENTICATING"
                    update_marker(marker, record)
                elif backend_status == "READY" and record.get("restart_auth_acknowledged"):
                    remove_terminal_configs(terminal_home.parent)
                    record["restart_requires_reauthentication"] = False
                    record["status"] = "READY"
                    update_marker(marker, record)
                    results.append({"job_id": record["job_id"], "status": "READY"})
                    continue
                else:
                    record["status"] = "AUTHENTICATING"
                    update_marker(marker, record)
                    results.append({"job_id": record["job_id"], "status": "AUTHENTICATING"})
                    continue
            record["status"] = backend_status or "RUNNING"
            update_marker(marker, record)
            results.append({"job_id": record["job_id"], "status": record["status"]})
            continue
        if state in {ProcessState.UNKNOWN, ProcessState.IDENTITY_MISMATCH}:
            record["status"] = "OPERATOR_REVIEW"
            try:
                update_marker(marker, record)
            except OSError:
                pass
            results.append({"job_id": record["job_id"], "status": "OPERATOR_REVIEW", "process_state": state.value})
            continue
        retries = int(record.get("restart_count", 0) or 0)
        backoff = max(0, int(settings.get("restart_backoff_seconds", 30)))
        last_restart = float(record.get("last_restart", 0) or 0)
        wait_seconds = backoff * (2 ** max(0, retries - 1))
        if last_restart and time.time() - last_restart < wait_seconds:
            results.append({"job_id": record["job_id"], "status": "RESTART_BACKOFF", "retry_after": round(wait_seconds - (time.time() - last_restart), 1)})
            continue
        if retries >= max_retries:
            record["status"] = "RESTART_LIMIT"
            update_marker(marker, record)
            if base and token and worker_id:
                try:
                    post_state(base, token, record["job_id"], worker_id, "FAILED", "TERMINAL_RESTART_LIMIT", "Terminal restart limit reached; operator review is required")
                except ProvisionError:
                    pass
            results.append({"job_id": record["job_id"], "status": "RESTART_LIMIT"})
            continue
        restart_ini = terminal_home.parent / f"restart-{uuid.uuid4().hex}.ini"
        try:
            write_private(restart_ini, restart_ini_contents(record))
            proc = subprocess.Popen([str(executable), f"/config:{restart_ini}", "/portable"], cwd=str(terminal_home),
                                    shell=False, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL, close_fds=True)
        except (OSError, ProvisionError):
            restart_ini.unlink(missing_ok=True)
            record["status"] = "RESTART_FAILED"
            update_marker(marker, record)
            results.append({"job_id": record["job_id"], "status": "RESTART_FAILED"})
            continue
        record.update(pid=proc.pid, restart_count=retries + 1, status="AUTHENTICATING", last_restart=time.time(),
                      restart_requires_reauthentication=True, restart_auth_acknowledged=False)
        try:
            update_marker(marker, record)
        except Exception:
            after_failure = process_is_owned(proc.pid, executable)
            if after_failure == ProcessState.OWNED_RUNNING:
                after_failure = terminate_owned_process(proc.pid, executable)
            if after_failure != ProcessState.DEFINITELY_DEAD:
                record["status"] = "OPERATOR_REVIEW"
                try:
                    update_marker(marker, record)
                except OSError:
                    pass
                results.append({"job_id": record["job_id"], "status": "OPERATOR_REVIEW"})
                continue
            raise
        if base and token and worker_id:
            try:
                post_state(base, token, record["job_id"], worker_id, "AUTHENTICATING")
            except ProvisionError:
                pass
        results.append({"job_id": record["job_id"], "status": "RESTARTED", "restart_count": retries + 1})
    return results


def quarantine_terminal(settings: dict, job_id: str) -> str:
    """Move only a dead, worker-owned tree to quarantine; never kill an unverified process."""
    root = Path(settings["data_root"]).resolve()
    for marker, record in terminal_records(root):
        if record.get("job_id") != job_id:
            continue
        terminal_home = marker.parent
        executable = recorded_terminal_executable(marker, record)
        state = process_is_owned(int(record.get("pid", 0) or 0), executable)
        if state == ProcessState.OWNED_RUNNING:
            record["status"] = "OPERATOR_REVIEW"
            update_marker(marker, record)
            return "OPERATOR_REVIEW"
        if state != ProcessState.DEFINITELY_DEAD:
            record["status"] = "OPERATOR_REVIEW"
            update_marker(marker, record)
            return "OPERATOR_REVIEW"
        account_dir = terminal_home.parent
        quarantine = root / ".quarantine"
        quarantine.mkdir(mode=0o700, exist_ok=True)
        destination = quarantine / f"{job_id}-{int(time.time())}"
        account_dir.rename(destination)
        return str(destination)
    return "NOT_FOUND"


def settings_for_broker(settings: dict, broker_brand: str) -> dict:
    """Resolve a declared broker terminal install; never guess a brand from a path."""
    brand = str(broker_brand or "").strip().upper()
    if not broker_brand_valid(brand):
        raise ProvisionError("BROKER_BRAND_REQUIRED")
    mapping = settings.get("broker_terminals")
    if isinstance(mapping, dict) and mapping:
        item = mapping.get(brand)
        if not isinstance(item, dict):
            raise ProvisionError("BROKER_TERMINAL_NOT_CONFIGURED")
        resolved = dict(settings)
        for key in ("mt5_install", "terminal_exe", "metaeditor_exe"):
            value = item.get(key)
            if not isinstance(value, str) or not value.strip():
                raise ProvisionError("BROKER_TERMINAL_CONFIG_INVALID")
            resolved[key] = value
        if isinstance(item.get("compiled_ea"), str):
            resolved["compiled_ea"] = item["compiled_ea"]
        resolved["selected_broker_brand"] = brand
        return resolved
    if str(settings.get("single_broker_brand", "")).strip().upper() != brand:
        raise ProvisionError("BROKER_TERMINAL_NOT_CONFIGURED")
    resolved = dict(settings)
    resolved["selected_broker_brand"] = brand
    return resolved


def active_terminal_count(settings: dict) -> int:
    """Count running or inconclusive worker-owned terminals against capacity."""
    root = Path(settings["data_root"]).resolve()
    count = 0
    for _marker, record in terminal_records(root):
        status = str(record.get("status", "")).upper()
        if status in {"FAILED", "REVOKED", "RESTART_LIMIT"}:
            continue
        try:
            pid = int(record.get("pid", 0) or 0)
        except (TypeError, ValueError):
            pid = 0
        executable = Path(str(record.get("executable", ""))) if record.get("executable") else None
        if pid <= 0:
            if status in {"LAUNCH_PENDING", "OPERATOR_REVIEW", "AUTHENTICATING", "RUNNING"}:
                count += 1
            continue
        if executable is None or process_is_owned(pid, executable) != ProcessState.DEFINITELY_DEAD:
            count += 1
    return count


def validate_job(job: Any) -> dict[str, Any]:
    if not isinstance(job, dict):
        raise ProvisionError("INVALID_JOB")
    for key in ("job_id", "pairing_id"):
        if not isinstance(job.get(key), str) or not SAFE_ID.fullmatch(job[key]):
            raise ProvisionError("INVALID_IDENTIFIER")
    if not isinstance(job.get("pairing_code"), str) or not SAFE_CODE.fullmatch(job["pairing_code"]):
        raise ProvisionError("INVALID_PAIRING_CODE")
    bridge = job.get("bridge_url")
    normalized = validate_origin(bridge if isinstance(bridge, str) else "")
    if normalized is None:
        raise ProvisionError("INVALID_BRIDGE_URL")
    account = job.get("account")
    if not isinstance(account, dict):
        raise ProvisionError("INVALID_ACCOUNT")
    login, server, password, access, mode = (account.get(k) for k in ("login", "server", "password", "access_type", "account_mode"))
    if not isinstance(login, str) or not LOGIN.fullmatch(login):
        raise ProvisionError("INVALID_ACCOUNT")
    if not isinstance(server, str) or not SAFE_SERVER.fullmatch(server):
        raise ProvisionError("INVALID_ACCOUNT")
    if not isinstance(password, str) or not password or "\r" in password or "\n" in password:
        raise ProvisionError("INVALID_ACCOUNT")
    investor_password = account.get("investor_password")
    if investor_password is not None and (not isinstance(investor_password, str) or not investor_password or "\r" in investor_password or "\n" in investor_password):
        raise ProvisionError("INVALID_ACCOUNT")
    if access not in VALID_ACCESS:
        raise ProvisionError("INVALID_ACCESS_TYPE")
    if mode not in {"DEMO", "LIVE", "UNVERIFIED", ""}:
        raise ProvisionError("INVALID_ACCOUNT_MODE")
    brand = str(account.get("broker_brand") or "").strip().upper()
    if not broker_brand_valid(brand):
        raise ProvisionError("INVALID_BROKER_BRAND")
    # Accept a legacy alias only when it explicitly agrees; it never supplies
    # or overrides the canonical broker identity.
    if "broker" in account:
        legacy_brand = str(account.get("broker") or "").strip().upper()
        if not broker_brand_valid(legacy_brand) or legacy_brand != brand:
            raise ProvisionError("CONFLICTING_BROKER_IDENTITY")
    result = dict(job)
    result["account"] = dict(account, broker_brand=brand)
    result["bridge_url"] = normalized
    return result

def journal_failure_details(settings: dict, connect_started_at: float | None = None) -> tuple[str, str]:
    path = settings.get("journal_path")
    if not isinstance(path, str) or not path:
        return "LOGIN_FAILED_UNCLASSIFIED", ""
    try:
        journal = Path(path)
        if journal.is_dir():
            journal = latest_journal_file(journal)
        if journal is None or not journal.is_file():
            return "LOGIN_FAILED_UNCLASSIFIED", ""
        return classify_mt5_journal_failure(read_recent_mt5_journal(journal), connect_started_at)
    except OSError:
        return "LOGIN_FAILED_UNCLASSIFIED", ""


def journal_failure_code(settings: dict, connect_started_at: float | None = None) -> str:
    return journal_failure_details(settings, connect_started_at)[0]


def request_json(url: str, token: str, method: str, payload: dict | None = None, timeout: int = 20) -> dict:
    headers = {"Authorization": f"Bearer {token}", "Accept": "application/json", "X-Tunnel-Skip-AntiPhishing-Page": "true"}
    access_id = os.environ.get("CF_ACCESS_CLIENT_ID", "").strip()
    access_secret = os.environ.get("CF_ACCESS_CLIENT_SECRET", "").strip()
    if access_id and access_secret:
        headers["Cf-Access-Client-Id"] = access_id
        headers["Cf-Access-Client-Secret"] = access_secret
    data = None
    if payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            result = json.loads(response.read())
            return result if isinstance(result, dict) else {}
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, OSError):
        raise ProvisionError("CONTROL_PLANE_UNAVAILABLE") from None


def _attestation_signature(secret: str, evidence: dict[str, Any]) -> str:
    payload = {key: evidence[key] for key in sorted(evidence) if key != "signature"}
    raw = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hmac.new(secret.encode(), raw.encode(), hashlib.sha256).hexdigest()


def build_slot_attestation(job: dict[str, Any], settings: dict[str, Any], worker_id: str,
                           token: str) -> dict[str, Any]:
    """Create reservation evidence before credentials are released to this worker."""
    identity = job.get("account_identity") or {}
    job_id = str(job.get("job_id", ""))
    if not SAFE_ID.fullmatch(job_id) or not LOGIN.fullmatch(str(identity.get("login", ""))):
        raise ProvisionError("INVALID_ATTESTATION_CONTEXT")
    root = Path(settings["data_root"]).resolve()
    terminal_path = (root / job_id / "terminal" / Path(settings["terminal_exe"]).name).resolve()
    evidence = {
        "pairing_id": str(job.get("pairing_id", "")),
        "worker_id": worker_id,
        "slot_id": f"{worker_id}-{job_id}",
        "linux_uid": int(settings.get("slot_uid", os.getuid() if hasattr(os, "getuid") else 1)),
        "wine_prefix": str((root / job_id / "wine").resolve()),
        "terminal_path": str(terminal_path),
        "process_identity": f"planned:{terminal_path}",
        "ea_identity": "DestinedFXTraderEA",
        "broker_brand": str(identity.get("broker_brand", "")).upper(),
        "login": str(identity["login"]),
        "server": str(identity.get("server", "")),
        "account_mode": str(identity.get("account_mode", "")),
        "host_generation": str(settings.get("host_generation") or os.environ.get("HOST_GENERATION", "persistent-default")),
        "issued_at": time.time(),
        "expires_at": time.time() + 300,
        "nonce": uuid.uuid4().hex,
    }
    if not (evidence["pairing_id"] and SAFE_ID.fullmatch(evidence["slot_id"]) and
            SAFE_SERVER.fullmatch(evidence["server"]) and evidence["account_mode"] in {"DEMO", "LIVE"}):
        raise ProvisionError("INVALID_ATTESTATION_CONTEXT")
    evidence["signature"] = _attestation_signature(token, evidence)
    return evidence


def finalize_slot_attestation(base: str, token: str, worker_id: str, attestation_id: str,
                              marker: Path) -> None:
    try:
        record = json.loads(marker.read_text(encoding="utf-8"))
        executable = recorded_terminal_executable(marker, record)
        pid = int(record.get("pid", 0) or 0)
    except (OSError, ValueError, TypeError, ProvisionError):
        raise ProvisionError("TERMINAL_OWNERSHIP_UNVERIFIED") from None
    if process_is_owned(pid, executable) != ProcessState.OWNED_RUNNING:
        raise ProvisionError("TERMINAL_OWNERSHIP_UNVERIFIED")
    evidence = {
        "attestation_id": attestation_id,
        "worker_id": worker_id,
        "terminal_path": str(executable),
        "process_identity": f"pid={pid};exe={executable}",
        "ea_identity": "DestinedFXTraderEA",
    }
    evidence["signature"] = _attestation_signature(token, evidence)
    request_json(f"{base.rstrip('/')}/v1/worker/attestations/finalize", token, "POST", evidence)


def post_state(base: str, token: str, job_id: str, worker_id: str, state: str, code: str = "", message: str = "") -> None:
    if state not in {"PROVISIONING", "AUTHENTICATING", "READY", "FAILED"}:
        raise ProvisionError("INVALID_STATE")
    payload = {"status": state, "worker_id": worker_id}
    if code:
        payload.update(error_code=code[:64], error_message=message[:160])
    request_json(f"{base.rstrip('/')}/v1/worker/jobs/{urllib.parse.quote(job_id, safe='')}", token, "PATCH", payload)


def wait_for_terminal(base: str, token: str, job_id: str, worker_id: str, timeout: int = 300) -> str:
    url = f"{base.rstrip('/')}/v1/worker/jobs/{urllib.parse.quote(job_id, safe='')}/status?worker_id={urllib.parse.quote(worker_id, safe='')}"
    deadline = time.monotonic() + max(1, timeout)
    while time.monotonic() < deadline:
        status = request_json(url, token, "GET").get("status", "")
        if status in {"READY", "FAILED", "REVOKED"}:
            return status
        time.sleep(5)
    return "TIMEOUT"


def remove_terminal_configs(account_dir: Path) -> None:
    """Remove credential-bearing startup INIs only after authenticated READY."""
    for ini in account_dir.glob("startup-*.ini"):
        ini.unlink(missing_ok=True)
    for ini in account_dir.glob("restart-*.ini"):
        ini.unlink(missing_ok=True)


def stop_terminal_for_timeout(settings: dict, job_id: str) -> str:
    """On auth timeout, remove account data only after verified termination."""
    root = Path(settings["data_root"]).resolve()
    for marker, record in terminal_records(root):
        if record.get("job_id") != job_id:
            continue
        executable = recorded_terminal_executable(marker, record)
        pid = int(record.get("pid", 0) or 0)
        state = process_is_owned(pid, executable)
        if state == ProcessState.OWNED_RUNNING:
            state = terminate_owned_process(pid, executable)
        if state != ProcessState.DEFINITELY_DEAD:
            record["status"] = "OPERATOR_REVIEW"
            try:
                update_marker(marker, record)
            except OSError:
                pass
            return "OPERATOR_REVIEW"
        account_dir = marker.parent.parent
        shutil.rmtree(account_dir)
        return "TERMINATED"
    return "NOT_FOUND"


def revoke_pairing(settings: dict, pairing_id: str) -> None:
    """Stop only the terminal process recorded by this worker, then erase its local account tree."""
    if not SAFE_ID.fullmatch(pairing_id):
        raise ProvisionError("INVALID_IDENTIFIER")
    root = Path(settings["data_root"]).resolve()
    found = False
    for marker in root.glob("*/terminal/.destinedfx-worker.json"):
        try:
            data = json.loads(marker.read_text(encoding="utf-8"))
            account_dir = marker.parent.parent.resolve()
            if account_dir.parent != root or data.get("pairing_id") != pairing_id:
                continue
            found = True
            pid = int(data.get("pid", 0))
            exe = recorded_terminal_executable(marker, data)
            state = process_is_owned(pid, exe)
            if state == ProcessState.OWNED_RUNNING:
                state = terminate_owned_process(pid, exe)
            if state == ProcessState.IDENTITY_MISMATCH:
                raise ProvisionError("REVOKE_PROCESS_IDENTITY_MISMATCH")
            if state == ProcessState.UNKNOWN:
                raise ProvisionError("REVOKE_PROCESS_OWNERSHIP_UNKNOWN")
            if state != ProcessState.DEFINITELY_DEAD:
                raise ProvisionError("REVOKE_PROCESS_NOT_TERMINATED")
            shutil.rmtree(account_dir)
            if account_dir.exists():
                raise ProvisionError("REVOKE_CLEANUP_FAILED")
        except ProvisionError:
            raise
        except (OSError, ValueError, TypeError, json.JSONDecodeError):
            raise ProvisionError("REVOKE_CLEANUP_FAILED") from None
    if not found:
        # Empty worker state is safe; a non-empty but unidentifiable tree is not.
        if root.exists() and any(root.iterdir()):
            raise ProvisionError("REVOKE_MARKER_NOT_FOUND")


def write_private(path: Path, text: str) -> None:
    # On Windows, protect the whole worker/data root with a dedicated service
    # account ACL (see README); chmod is additionally useful on POSIX tests.
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        if os.name == "nt":
            sid = current_process_user_sid()
            result = subprocess.run(["icacls.exe", str(path), "/inheritance:r", "/grant:r",
                                     "*S-1-5-18:F", "*S-1-5-32-544:F", f"*{sid}:F"],
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                    timeout=15, check=False)
            if result.returncode != 0:
                raise OSError("Could not secure private configuration ACL")
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
    except Exception:
        path.unlink(missing_ok=True)
        raise


def current_process_user_sid() -> str:
    """Resolve and validate the current Windows identity SID for a file ACL."""
    try:
        result = subprocess.run(["whoami.exe", "/user", "/fo", "csv", "/nh"],
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                timeout=10, check=False, text=True, encoding="utf-8")
    except (OSError, subprocess.TimeoutExpired):
        raise OSError("Could not determine current process identity") from None
    if result.returncode != 0:
        raise OSError("Could not determine current process identity")
    try:
        rows = list(csv.reader(result.stdout.splitlines()))
        sid = rows[0][1].strip() if len(rows) == 1 and len(rows[0]) == 2 else ""
    except (csv.Error, IndexError):
        sid = ""
    if not re.fullmatch(r"S-1-(?:[0-9]+-){1,14}[0-9]+", sid, re.IGNORECASE):
        raise OSError("Current process identity SID is invalid")
    return sid


def make_set_file(bridge_url: str, pairing_code: str, account: dict) -> str:
    # MT5 .set values follow EA input order; all entries use standard text form.
    cost_model = account.get("cost_model", "OBSERVED_ROUND_TURN")
    commission = account.get("commission_per_lot", 0.0)
    evidence = account.get("cost_evidence", "")
    allowed_models = {"OBSERVED_ROUND_TURN", "CONFIGURED_ROUND_TURN", "CONFIGURED_PER_SIDE", "ZERO_COMMISSION_SPREAD_ONLY"}
    if cost_model not in allowed_models:
        raise ProvisionError("INVALID_COST_MODEL")
    try:
        commission = float(commission)
    except (TypeError, ValueError):
        raise ProvisionError("INVALID_COST_VALUE")
    if not math.isfinite(commission) or commission < 0:
        raise ProvisionError("INVALID_COST_VALUE")
    if not isinstance(evidence, str) or len(evidence) > 512 or any(ord(ch) < 32 or ord(ch) == 127 for ch in evidence):
        raise ProvisionError("INVALID_COST_EVIDENCE")
    evidence = evidence.strip()
    if cost_model == "OBSERVED_ROUND_TURN":
        if commission != 0 or evidence:
            raise ProvisionError("INVALID_OBSERVED_COST_CONFIGURATION")
    elif cost_model == "ZERO_COMMISSION_SPREAD_ONLY":
        if commission != 0 or len(evidence) < 8:
            raise ProvisionError("INVALID_ZERO_COMMISSION_EVIDENCE")
    elif commission <= 0 or len(evidence) < 8:
        raise ProvisionError("INVALID_CONFIGURED_COST_EVIDENCE")
    mode = account.get("account_mode", "")
    if mode not in ("DEMO", "LIVE", "UNVERIFIED", ""):
        raise ProvisionError("INVALID_ACCOUNT_MODE")
    expected_mode = mode if mode in ("DEMO", "LIVE") else ""
    # A .set file is an INI with [Common] and [Inputs]. A raw list of Inp...
    # lines is silently rejected by MT5, which then never starts the EA.
    return ("; DestinedFX managed startup preset\n"
            "[Common]\n"
            "Expert=DestinedFXTraderEA\n"
            "Symbol=EURUSD\n"
            "Period=M5\n"
            "\n[Inputs]\n"
            f"InpPairingCode={pairing_code}\n"
            f"InpBroker={account.get('broker_brand', '')}\n"
            f"InpBridgeURL={bridge_url}\n"
            f"InpExpectedLogin={account['login']}\nInpExpectedServer={account['server']}\n"
            f"InpExpectedAccountMode={expected_mode}\n"
            "InpSymbols=EURUSD\nInpTimeframes=M5\nInpRiskPercent=0.25\n"
            "InpMaxDailyLossPercent=2.0\nInpMaxConcurrentPositions=2\n"
            "InpPollSeconds=1\nInpScanSeconds=10\nInpHeartbeatSeconds=5\n"
            "InpMagic=5271026\nInpDeviationPoints=20\n"
            f"InpCostModel={cost_model}\nInpCommissionPerLot={commission:.8f}\n"
            f"InpCostEvidence={str(evidence).replace(chr(10), ' ').replace(chr(13), ' ')}\n")


def ini_text(job: dict, access_type: str, symbol: str) -> str:
    account = job["account"]
    allow_trade = "1" if access_type == "MASTER" else "0"
    # MT5 reads this file as Windows text: every line ends in CRLF.
    return ("[Common]\r\n"
            f"Login={account['login']}\r\nServer={account['server']}\r\nPassword={login_password(account)}\r\n"
            "KeepPrivate=1\r\nNewsEnable=0\r\nProxyEnable=0\r\n"
            "\r\n[Experts]\r\n"
            f"AllowLiveTrading={allow_trade}\r\nAllowDllImport=0\r\nEnabled=1\r\nAccount=1\r\nProfile=1\r\n"
            "\r\n[StartUp]\r\nExpert=DestinedFXTraderEA\r\n"
            f"Symbol={symbol}\r\nPeriod=M5\r\nExpertParameters=DestinedFXTraderEA.set\r\n"
            "\r\n[Expert]\r\nAllowLive=true\r\nAllowImport=false\r\nAllowWebRequest=true\r\n"
            "\r\n[WebRequest]\r\nAllowWebRequest=true\r\nURL=http://127.0.0.1:8000\r\nURL1=http://localhost:8000\r\n")


def compile_ea(metaeditor: Path, source: Path, output: Path, cwd: Path) -> None:
    if not metaeditor.is_file():
        raise ProvisionError("EA_COMPILER_MISSING")
    include_root = source.parent.parent
    # MetaEditor receives paths only; capture output to a pipe and discard it,
    # since compiler diagnostics may echo source lines or local paths.
    try:
        p = subprocess.run([str(metaeditor), f"/compile:{source}", f"/include:{include_root}",
                            f"/log:{cwd / 'compile.log'}"],
                           cwd=str(cwd), shell=False, timeout=180, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, check=False)
    except (OSError, subprocess.TimeoutExpired):
        raise ProvisionError("EA_COMPILE_FAILED") from None
    if p.returncode != 0 or not output.is_file() or output.stat().st_size == 0:
        raise ProvisionError("EA_COMPILE_FAILED")
    (cwd / "compile.log").unlink(missing_ok=True)


def _copy_terminal_standard_includes(install: Path, terminal_home: Path) -> None:
    """Stage the installed terminal's own MQL5 Standard Library into its clone."""
    target = terminal_home / "MQL5" / "Include"
    required = target / "Trade" / "Trade.mqh"
    if required.is_file():
        return

    candidates = [install / "MQL5" / "Include"]
    appdata = os.environ.get("APPDATA")
    data_root = Path(appdata) / "MetaQuotes" / "Terminal" if appdata else None
    if data_root and data_root.is_dir():
        expected_install = os.path.normcase(os.path.normpath(str(install.resolve())))
        for origin in data_root.glob("*/origin.txt"):
            try:
                raw = origin.read_bytes()
            except OSError:
                continue
            for encoding in ("utf-16", "utf-8-sig", "utf-8"):
                try:
                    origin_install = raw.decode(encoding).strip().strip("\x00")
                except (UnicodeError, LookupError):
                    continue
                if not origin_install:
                    continue
                actual_install = os.path.normcase(os.path.normpath(str(Path(origin_install).resolve())))
                if actual_install == expected_install:
                    candidates.append(origin.parent / "MQL5" / "Include")
                    break

    source = next((path for path in candidates if (path / "Trade" / "Trade.mqh").is_file()), None)
    if source is None:
        raise ProvisionError("MQL5_INCLUDE_LIBRARY_MISSING")
    target.mkdir(parents=True, exist_ok=True)
    try:
        shutil.copytree(source, target, dirs_exist_ok=True)
    except OSError:
        raise ProvisionError("MQL5_INCLUDE_LIBRARY_COPY_FAILED") from None
    if not required.is_file():
        raise ProvisionError("MQL5_INCLUDE_LIBRARY_MISSING")


def _provision(job: dict, settings: dict, *, launch: bool = True) -> Path:
    validate_job(job)
    root = Path(settings["data_root"]).resolve()
    install = Path(settings["mt5_install"]).resolve()
    terminal = Path(settings["terminal_exe"]).resolve()
    if not terminal.is_file():
        raise ProvisionError("TERMINAL_MISSING")
    for _, record in terminal_records(root):
        if record.get("pairing_id") == job["pairing_id"] and record.get("status") not in {"RESTART_LIMIT", "FAILED", "REVOKED"}:
            raise ProvisionError("DUPLICATE_TERMINAL")
    account_dir = safe_child(root, job["job_id"])
    account_dir.mkdir(parents=True, exist_ok=False)
    # MT5 /portable keeps its data beside the executable; clone the installation
    # so neither terminal files nor account data are shared across accounts.
    terminal_home = account_dir / "terminal"
    try:
        shutil.copytree(install, terminal_home)
    except OSError:
        raise ProvisionError("TERMINAL_STAGE_FAILED") from None
    _copy_terminal_standard_includes(install, terminal_home)
    account_terminal = terminal_home / terminal.name
    if not account_terminal.is_file():
        raise ProvisionError("TERMINAL_MISSING")
    experts = terminal_home / "MQL5" / "Experts"
    experts.mkdir(parents=True, exist_ok=True)
    source = Path(settings["ea_source"]).resolve()
    if not source.is_file():
        raise ProvisionError("EA_SOURCE_MISSING")
    staged_source = experts / "DestinedFXTraderEA.mq5"
    shutil.copy2(source, staged_source)
    compiled = experts / "DestinedFXTraderEA.ex5"
    metaeditor = terminal_home / Path(settings["metaeditor_exe"]).name
    # Existing trusted build is accepted; otherwise compilation is mandatory.
    supplied = settings.get("compiled_ea")
    if supplied and Path(supplied).is_file():
        shutil.copy2(Path(supplied), compiled)
    else:
        compile_ea(metaeditor, staged_source, compiled, account_dir)
    presets = terminal_home / "MQL5" / "Presets"
    presets.mkdir(parents=True, exist_ok=True)
    write_private(presets / "DestinedFXTraderEA.set", make_set_file(job["bridge_url"], job["pairing_code"], job["account"]))
    # The protected INI must remain available for delayed MT5 initialization.
    ini = account_dir / f"startup-{uuid.uuid4().hex}.ini"
    write_private(ini, ini_text(job, job["account"]["access_type"], settings.get("symbol", "EURUSD")))
    if not launch:
        ini.unlink(missing_ok=True)
        return account_dir
    args = [str(account_terminal), f"/config:{ini}", "/portable"]
    marker = terminal_home / ".destinedfx-worker.json"
    record = {"job_id": job["job_id"], "pairing_id": job["pairing_id"], "account_dir": str(account_dir),
              "executable": str(account_terminal.resolve()), "pid": 0, "restart_count": 0,
              "status": "LAUNCH_PENDING", "created": time.time(), "expected_login": job["account"]["login"],
              "expected_server": job["account"]["server"], "account_mode": job["account"]["account_mode"],
              "access_type": job["account"]["access_type"], "bridge_url": job["bridge_url"],
              "expected_company": job["account"].get("company", ""), "broker_brand": job["account"]["broker_brand"],
              "expected_currency": job["account"].get("currency", ""),
              "webrequest_allowlist_required": True, "startup_requires_start_command": True,
              "restart_requires_reauthentication": False}
    try:
        write_marker_atomic(marker, record)
        proc = subprocess.Popen(args, cwd=str(terminal_home), shell=False, stdin=subprocess.DEVNULL,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, close_fds=True)
        record.update(pid=proc.pid, status="AUTHENTICATING")
        update_marker(marker, record)
    except (OSError, ProvisionError):
        if "proc" in locals():
            state = process_is_owned(proc.pid, account_terminal)
            if state == ProcessState.OWNED_RUNNING:
                state = terminate_owned_process(proc.pid, account_terminal)
            if state != ProcessState.DEFINITELY_DEAD:
                record["status"] = "OPERATOR_REVIEW"
                try:
                    update_marker(marker, record)
                except OSError:
                    pass
                raise ProvisionError("TERMINAL_OWNERSHIP_UNVERIFIED") from None
        raise ProvisionError("TERMINAL_LAUNCH_FAILED") from None
    return account_dir


def provision(job: dict, settings: dict, *, launch: bool = True) -> Path:
    """Provision with evidence-based cleanup; never delete a possibly live tree."""
    job = validate_job(job)
    brand = job["account"]["broker_brand"]
    selected_brand = settings.get("selected_broker_brand")
    if selected_brand is not None and selected_brand != brand:
        raise ProvisionError("BROKER_TERMINAL_NOT_CONFIGURED")
    if selected_brand is None:
        settings = settings_for_broker(settings, brand)
    root = Path(settings["data_root"]).resolve()
    account_dir = safe_child(root, job["job_id"])
    try:
        return _provision(job, settings, launch=launch)
    except Exception:
        marker = account_dir / "terminal" / ".destinedfx-worker.json"
        if marker.exists():
            try:
                record = json.loads(marker.read_text(encoding="utf-8"))
                executable = recorded_terminal_executable(marker, record)
                state = process_is_owned(int(record.get("pid", 0) or 0), executable)
                if state == ProcessState.OWNED_RUNNING:
                    state = terminate_owned_process(int(record["pid"]), executable)
                if state == ProcessState.DEFINITELY_DEAD:
                    shutil.rmtree(account_dir, ignore_errors=False)
                else:
                    record["status"] = "OPERATOR_REVIEW"
                    update_marker(marker, record)
            except (OSError, ValueError, TypeError, KeyError, ProvisionError):
                # If marker identity cannot be validated, preserve the tree for
                # operator review rather than risking deletion of an unknown process.
                pass
        elif account_dir.exists():
            # The marker is created before Popen. Absence therefore proves that
            # no terminal process could have been launched for this tree.
            shutil.rmtree(account_dir, ignore_errors=False)
        raise


def discover_main_bridge_url(support_url: str) -> str:
    """Resolve and verify the current Codespaces Main URL through Render Support."""
    support = validate_origin(support_url)
    if support is None:
        raise ProvisionError("SUPPORT_DISCOVERY_URL_INVALID")
    try:
        req = urllib.request.Request(
            support + "/bridge/discovery",
            headers={"Accept": "application/json", "X-Tunnel-Skip-AntiPhishing-Page": "true"},
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=5) as response:
            payload = json.loads(response.read(32768).decode("utf-8"))
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        raise ProvisionError("MAIN_BRIDGE_DISCOVERY_UNAVAILABLE") from None
    if not isinstance(payload, dict) or payload.get("status") != "ONLINE":
        raise ProvisionError("MAIN_BRIDGE_OFFLINE_AUTO_WAKE_IN_PROGRESS")
    name = payload.get("codespace_name")
    candidate = payload.get("main_bridge_url")
    if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,127}", name):
        raise ProvisionError("MAIN_BRIDGE_DISCOVERY_INVALID")
    main = validate_origin(candidate) if isinstance(candidate, str) else None
    if main is None:
        raise ProvisionError("MAIN_BRIDGE_DISCOVERY_INVALID")
    host = urllib.parse.urlparse(main).hostname or ""
    if not re.fullmatch(
        re.escape(name.lower()) + r"-8000\.(app\.github\.dev|preview\.app\.github\.dev|githubpreview\.dev)",
        host.lower(),
    ):
        raise ProvisionError("MAIN_BRIDGE_DISCOVERY_INVALID")
    try:
        req = urllib.request.Request(main + "/health", headers={"Accept": "application/json", "X-Tunnel-Skip-AntiPhishing-Page": "true"})
        with urllib.request.urlopen(req, timeout=5) as response:
            health = json.loads(response.read(32768).decode("utf-8"))
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        raise ProvisionError("MAIN_BRIDGE_HEALTH_UNAVAILABLE") from None
    if (
        not isinstance(health, dict)
        or health.get("status") != "ok"
        or health.get("bridge_role") != "MAIN"
        or health.get("live_execution_configured") is not True
        or health.get("expected_forwarded_host") != host
    ):
        raise ProvisionError("MAIN_BRIDGE_IDENTITY_MISMATCH")
    return main


def run_once(
    settings: dict,
    operator_token: str,
    worker_id: str,
    main_url: str | None = None,
) -> None:
    base = (main_url or settings["control_plane_url"]).rstrip("/")
    occupied = active_terminal_count(settings)
    capacity = int(settings.get("max_terminals", 1))
    job = request_json(f"{base}/v1/worker/jobs/claim", operator_token, "POST", {
        "worker_id": worker_id,
        "active_terminals": occupied,
        "max_terminals": capacity,
    })
    if job.get("job") is None and not job.get("job_id"):
        return
    job_id = job.get("job_id") if isinstance(job, dict) else None
    if not isinstance(job_id, str) or not SAFE_ID.fullmatch(job_id):
        raise ProvisionError("INVALID_JOB")
    if job.get("status") == "ATTESTATION_REQUIRED":
        attestation = build_slot_attestation(job, settings, worker_id, operator_token)
        job = request_json(f"{base}/v1/worker/jobs/claim", operator_token, "POST", {
            "worker_id": worker_id,
            "active_terminals": occupied,
            "max_terminals": capacity,
            "attestation": attestation,
        })
        if job.get("job") is None or not job.get("account"):
            raise ProvisionError("ATTESTATION_CLAIM_FAILED")
        job_id = job.get("job_id", job_id)
    if job.get("kind") == "REVOKE":
        try:
            revoke_pairing(settings, job.get("pairing_id", ""))
            post_state(base, operator_token, job_id, worker_id, "REVOKED")
            LOG.info("Revocation completed for pairing %s", job.get("pairing_id", "unknown"))
        except ProvisionError as exc:
            try:
                post_state(base, operator_token, job_id, worker_id, "FAILED", exc.code, "Revocation failed safely; operator review is required")
            except ProvisionError:
                pass
            LOG.error("Revocation failed for job %s (%s)", job_id, exc.code)
        return
    try:
        job = validate_job(job)
        broker_settings = settings_for_broker(settings, job["account"]["broker_brand"])
        attempt_started_at = time.time()
        post_state(base, operator_token, job_id, worker_id, "PROVISIONING")
        provision(job, broker_settings)
        attestation = job.get("isolation_evidence") or {}
        attestation_id = attestation.get("id")
        if isinstance(attestation_id, str) and attestation_id:
            marker = safe_child(Path(settings["data_root"]), job_id) / "terminal" / ".destinedfx-worker.json"
            finalize_slot_attestation(base, operator_token, worker_id, attestation_id, marker)
        # A process launch/authentication attempt is not evidence of a fresh EA
        # heartbeat, so READY is only for a server-observed authenticated state.
        post_state(base, operator_token, job_id, worker_id, "AUTHENTICATING")
        terminal_status = wait_for_terminal(base, operator_token, job_id, worker_id,
                                            int(settings.get("auth_timeout_seconds", 300)))
        if terminal_status == "READY":
            # Bridge READY is emitted only for a fresh authenticated heartbeat
            # whose account identity matches the pairing/job identity.
            remove_terminal_configs(safe_child(Path(settings["data_root"]), job_id))
            LOG.info("Terminal authenticated and fresh for job %s", job_id)
        elif terminal_status == "FAILED":
            code, broker_reason = journal_failure_details(settings, attempt_started_at)
            try:
                post_state(base, operator_token, job_id, worker_id, "FAILED", code,
                           broker_reason or "Terminal authentication failed")
            except ProvisionError:
                pass
            quarantine_terminal(settings, job_id)
            LOG.error("Terminal authentication failed for job %s", job_id)
        elif terminal_status == "TIMEOUT":
            code, broker_reason = journal_failure_details(settings, attempt_started_at)
            post_state(base, operator_token, job_id, worker_id, "FAILED", code,
                       broker_reason or "Terminal did not authenticate in time")
            stop_terminal_for_timeout(settings, job_id)
            LOG.error("Terminal authentication timed out for job %s", job_id)
    except ProvisionError as exc:
        try:
            post_state(base, operator_token, job_id, worker_id, "FAILED", exc.code, "Provisioning failed safely")
        except ProvisionError:
            pass
        LOG.error("Provisioning failed for job %s (%s)", job_id, exc.code)
    except Exception:
        try:
            post_state(base, operator_token, job_id, worker_id, "FAILED", "WORKER_INTERNAL_ERROR", "Provisioning failed safely")
        except ProvisionError:
            pass
        LOG.error("Provisioning failed for job %s (WORKER_INTERNAL_ERROR)", job_id)


def load_settings(path: Path) -> dict:
    try:
        with path.open("rb") as f:
            cfg = tomllib.load(f)
        required = ("control_plane_url", "data_root", "ea_source")
        if any(not isinstance(cfg.get(k), str) or not cfg[k] for k in required):
            raise ValueError
        capacity = cfg.get("max_terminals", 1)
        if not isinstance(capacity, int) or isinstance(capacity, bool) or not 1 <= capacity <= 16:
            raise ValueError
        mapping = cfg.get("broker_terminals")
        if mapping is not None:
            if not isinstance(mapping, dict) or not mapping:
                raise ValueError
            for brand, item in mapping.items():
                if not broker_brand_valid(brand) or not isinstance(item, dict):
                    raise ValueError
                if any(not isinstance(item.get(k), str) or not item[k] for k in ("mt5_install", "terminal_exe", "metaeditor_exe")):
                    raise ValueError
        else:
            cfg["single_broker_brand"] = str(cfg.get("single_broker_brand", "")).strip().upper()
            if not broker_brand_valid(cfg["single_broker_brand"]):
                raise ValueError
            if any(not isinstance(cfg.get(k), str) or not cfg[k] for k in ("mt5_install", "terminal_exe", "metaeditor_exe")):
                raise ValueError
        normalized = validate_origin(cfg["control_plane_url"])
        if normalized is None:
            raise ValueError
        cfg["control_plane_url"] = normalized
        return cfg
    except (OSError, ValueError, tomllib.TOMLDecodeError, KeyError):
        raise ProvisionError("INVALID_WORKER_CONFIG") from None


def load_worker_id(environment: dict[str, str] | None = None) -> str:
    values = environment if environment is not None else os.environ
    worker_id = values.get("DESTINEDFX_WORKER_ID", "")
    if not worker_id:
        raise ProvisionError("WORKER_ID_MISSING_STABLE_ID_REQUIRED")
    if not SAFE_ID.fullmatch(worker_id):
        raise ProvisionError("INVALID_WORKER_ID")
    return worker_id


def start_loopback_main_proxy(support_url: str) -> subprocess.Popen:
    """Start the local EA endpoint; EA has no external URL input."""
    try:
        with socket.create_connection(("127.0.0.1", 8000), timeout=0.5):
            raise ProvisionError("LOCAL_MAIN_PROXY_PORT_IN_USE")
    except OSError:
        pass
    proxy_path = Path(__file__).with_name("main_bridge_proxy.py")
    if not proxy_path.is_file():
        raise ProvisionError("MAIN_BRIDGE_PROXY_MISSING")
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        process = subprocess.Popen(
            [sys.executable, str(proxy_path), "--support-url", support_url],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=creation_flags,
            close_fds=True,
        )
    except OSError:
        raise ProvisionError("MAIN_BRIDGE_PROXY_START_FAILED") from None
    for _ in range(40):
        if process.poll() is not None:
            raise ProvisionError("MAIN_BRIDGE_PROXY_EXITED")
        try:
            with socket.create_connection(("127.0.0.1", 8000), timeout=0.5):
                return process
        except OSError:
            time.sleep(0.25)
    process.terminate()
    raise ProvisionError("MAIN_BRIDGE_PROXY_TIMEOUT")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", type=Path, default=Path("worker.toml"))
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    if os.name != "nt":
        LOG.error("Windows worker required")
        return 2
    proxy_process = None
    try:
        config = load_settings(args.config)
        token = os.environ.get("DESTINEDFX_WORKER_TOKEN", "")
        if not token:
            raise ProvisionError("WORKER_TOKEN_MISSING")
        worker_id = load_worker_id()
        support_url = config.get("support_discovery_url", config["control_plane_url"])
        proxy_process = start_loopback_main_proxy(support_url)
        LOG.info("Local EA adapter ready at http://127.0.0.1:8000; Main URL is discovered automatically")
        while True:
            try:
                # Re-discover before every poll; a restarted Codespace may have a new forwarded URL.
                main_url = discover_main_bridge_url(support_url)
                active_config = dict(config)
                active_config["control_plane_url"] = main_url
                supervise_terminals(active_config, main_url, token, worker_id)
                run_once(active_config, token, worker_id, main_url=main_url)
            except ProvisionError as exc:
                LOG.error("Worker cycle failed (%s)", exc.code)
            if args.once:
                return 0
            time.sleep(max(2, int(config.get("poll_seconds", 5))))
    except ProvisionError as exc:
        LOG.error("Worker startup failed (%s)", exc.code)
        return 2
    finally:
        if proxy_process is not None and proxy_process.poll() is None:
            proxy_process.terminate()
            try:
                proxy_process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proxy_process.kill()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    raise SystemExit(main())

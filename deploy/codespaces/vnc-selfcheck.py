#!/usr/bin/env python3
"""Verify configured VNC authentication with a real local RFB handshake and loopback binding."""
from __future__ import annotations

import os
import socket
import importlib.util
import time
from pathlib import Path

STATE = Path(os.environ.get(
    "DESTINEDFX_CODESPACES_STATE_DIR",
    Path.home() / ".local/share/destinedfx-codespaces",
))
RUNTIME = STATE / "runtime"
PASSWORD = RUNTIME / "vnc.pass"
UID = os.getuid()
IDENTITY_MODULE_PATH = Path(__file__).with_name("process_identity.py")
IDENTITY_SPEC = importlib.util.spec_from_file_location("destinedfx_process_identity", IDENTITY_MODULE_PATH)
IDENTITY_MODULE = importlib.util.module_from_spec(IDENTITY_SPEC)
if IDENTITY_SPEC is None or IDENTITY_SPEC.loader is None:
    raise RuntimeError("process identity helper cannot be loaded")
IDENTITY_SPEC.loader.exec_module(IDENTITY_MODULE)
DISPLAY_MODULE_PATH = Path(__file__).with_name("display_processes.py")
DISPLAY_SPEC = importlib.util.spec_from_file_location("destinedfx_display_processes", DISPLAY_MODULE_PATH)
DISPLAY_MODULE = importlib.util.module_from_spec(DISPLAY_SPEC)
if DISPLAY_SPEC is None or DISPLAY_SPEC.loader is None:
    raise RuntimeError("display process helper cannot be loaded")
DISPLAY_SPEC.loader.exec_module(DISPLAY_MODULE)
RFB_MODULE_PATH = Path(__file__).with_name("vnc_rfb.py")
RFB_SPEC = importlib.util.spec_from_file_location("destinedfx_vnc_rfb", RFB_MODULE_PATH)
RFB_MODULE = importlib.util.module_from_spec(RFB_SPEC)
if RFB_SPEC is None or RFB_SPEC.loader is None:
    raise RuntimeError("RFB authentication helper cannot be loaded")
RFB_SPEC.loader.exec_module(RFB_MODULE)
failures: list[str] = []


def read_configured_password() -> str | None:
    try:
        return RFB_MODULE.read_password_file(PASSWORD, UID)
    except (OSError, ValueError):
        return None

def process(pid_file: str, expected: str, *, require_record: bool = True) -> tuple[int, list[str]] | None:
    path = RUNTIME / pid_file
    try:
        pid = int(path.read_text(encoding="ascii").strip())
        status = Path(f"/proc/{pid}/status").read_text(encoding="ascii")
        owner = int(next(line for line in status.splitlines() if line.startswith("Uid:")).split()[2])
        args = [
            item.decode("utf-8", "replace")
            for item in Path(f"/proc/{pid}/cmdline").read_bytes().split(bytes([0]))
            if item
        ]
        if owner != UID or expected not in " ".join(args):
            return None
        if require_record and not IDENTITY_MODULE.verify_record(
            RUNTIME / f"process-{pid}.identity.json"
        ):
            return None
        return pid, args
    except (OSError, ValueError, StopIteration):
        return None


def loopback_listeners(port: int) -> set[str]:
    found: set[str] = set()
    for table, family in (("/proc/net/tcp", socket.AF_INET), ("/proc/net/tcp6", socket.AF_INET6)):
        try:
            rows = Path(table).read_text(encoding="ascii").splitlines()[1:]
        except OSError:
            continue
        for row in rows:
            fields = row.split()
            if len(fields) < 10 or fields[3] != "0A":
                continue
            address, port_hex = fields[1].split(":")
            if int(port_hex, 16) != port:
                continue
            raw = bytes.fromhex(address)
            if family == socket.AF_INET:
                host = socket.inet_ntop(family, raw[::-1])
            else:
                host = socket.inet_ntop(family, b"".join(raw[i:i + 4][::-1] for i in range(0, 16, 4)))
            found.add(host)
    return found


vnc_password = read_configured_password()
if vnc_password is None:
    failures.append("password_file_permissions_or_owner")
else:
    try:
        RFB_MODULE.vnc_password_key(vnc_password)
    except (ValueError, UnicodeError):
        failures.append("password_file_format_or_length")

xvfb = process("xvfb.pid", "Xvfb :99", require_record=False)
if not xvfb:
    failures.append("xvfb_process_identity")
else:
    lock = Path("/tmp/.X99-lock")
    display_socket = Path("/tmp/.X11-unix/X99")
    try:
        if int(lock.read_text(encoding="ascii").strip()) != xvfb[0]:
            failures.append("xvfb_lock_identity")
        if (
            not display_socket.is_socket()
            or display_socket.stat().st_uid != UID
            or lock.stat().st_uid != UID
        ):
            failures.append("xvfb_socket_ownership")
    except (OSError, ValueError):
        failures.append("xvfb_display_artifacts")

x11vnc = process("x11vnc.pid", "x11vnc")
if not x11vnc:
    failures.append("x11vnc_process_identity")
else:
    args = x11vnc[1]
    required = ("-localhost", "-display", ":99", "-rfbport", "5900", "-passwdfile", str(PASSWORD))
    if not all(value in args for value in required):
        failures.append("x11vnc_authentication_or_bind")
    elif vnc_password is not None:
        try:
            RFB_MODULE.authenticate_localhost(5900, vnc_password, timeout=3.0)
        except (RFB_MODULE.RfbAuthenticationError, OSError, ValueError):
            failures.append("rfb_vnc_authentication_handshake")

novnc = process("novnc.pid", "websockify")
if not novnc:
    failures.append("novnc_process_identity")
else:
    # The installed websockify CLI takes its bind endpoint positionally:
    # 127.0.0.1:6080. It does not support a separate --listen option.
    # Reuse the same exact argv matcher used by orphan recovery so readiness
    # and cleanup enforce one identical loopback-only command contract.
    novnc_exe = os.path.realpath(f"/proc/{novnc[0]}/exe")
    if not DISPLAY_MODULE.matches_managed_websockify(novnc_exe, novnc[1], UID, UID):
        failures.append("novnc_loopback_bind")

for port in (5900, 6080):
    addresses = loopback_listeners(port)
    if not addresses or not addresses.issubset({"127.0.0.1", "::1"}):
        failures.append(f"port_{port}_not_loopback_only")
        continue
    ready = False
    for _ in range(20):
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=1):
                ready = True
                break
        except OSError:
            time.sleep(0.1)
    if not ready:
        failures.append(f"port_{port}_unreachable")

if failures:
    print("FAIL: VNC self-check failed: " + ",".join(failures))
    raise SystemExit(1)
print("PASS: real RFB VNC password authentication handshake succeeded; VNC and noVNC listeners are loopback-only")

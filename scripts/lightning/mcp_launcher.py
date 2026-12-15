#!/usr/bin/env python3
"""Start FBS MT5 only, keep the MCP port single-owner, and never kill FBS.

The MCP socket belongs to the terminal, not this repo. This launcher removes
the competing Deriv /Program terminal, then probes the MCP port with
SO_REUSEADDR and retries. If the port is already listening it logs
"MCP already running, reusing" instead of starting a second bind.
"""
from __future__ import annotations

import argparse
import errno
import os
import signal
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ENSURE = ROOT / "scripts/lightning/ensure_single_mt5.sh"
START_MT5 = ROOT / "scripts/lightning/start_mt5.sh"


def run_ensure(port: int) -> dict[str, str]:
    env = os.environ.copy()
    env["MCP_PORT"] = str(port)
    result = subprocess.run(
        ["bash", str(ENSURE)],
        cwd=ROOT,
        env=env,
        text=True,
        capture_output=True,
        check=False,
    )
    if result.stderr:
        print(result.stderr, file=sys.stderr, end="")
    values: dict[str, str] = {}
    for line in result.stdout.splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def probe_bind(port: int, retries: int = 3) -> str:
    for attempt in range(retries):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("127.0.0.1", port))
            return "free"
        except OSError as exc:
            if exc.errno in (errno.EADDRINUSE, 10048):
                if attempt == retries - 1:
                    print(f"MCP already running, reusing 127.0.0.1:{port}")
                    return "reuse"
                time.sleep(0.5 * (2**attempt))
            else:
                print(f"MCP bind probe error on 127.0.0.1:{port}: {exc}", file=sys.stderr)
                return "error"
        finally:
            sock.close()
    return "reuse"


def pid_alive(pid: int) -> bool:
    try:
        state = Path(f"/proc/{pid}/stat").read_text().split()[2]
        if state == "Z":
            return False
    except (OSError, IndexError):
        pass
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def stop_pid(pid: int, label: str) -> bool:
    if pid <= 1:
        return False
    try:
        os.kill(pid, signal.SIGTERM)
    except ProcessLookupError:
        return True
    except OSError as exc:
        print(f"Could not stop {label} PID {pid}: {exc}", file=sys.stderr)
        return False
    for _ in range(10):
        if not pid_alive(pid):
            print(f"Stopped {label} PID {pid}")
            return True
        time.sleep(1)
    print(f"{label} PID {pid} did not exit after SIGTERM; not killing any other terminal", file=sys.stderr)
    return False


def start_fbs(port: int, dry_run: bool) -> int:
    env = os.environ.copy()
    env["MT5_BROKER"] = "FBS"
    env["MCP_PORT"] = str(port)
    if dry_run:
        print(f"DRY RUN: MT5_BROKER=FBS MCP_PORT={port} {START_MT5}")
        return 0
    print(f"Starting FBS MT5 with MCP_PORT={port}")
    return subprocess.run(["bash", str(START_MT5)], cwd=ROOT, env=env, check=False).returncode


def wait_for_listener(port: int, seconds: int = 10) -> dict[str, str]:
    state = run_ensure(port)
    for _ in range(seconds):
        if state.get("PORT_OWNER") in {"fbs", "unknown"} and state.get("PORT_PID"):
            return state
        time.sleep(1)
        state = run_ensure(port)
    return state


def choose_port(preferred: int, fallback: int, fbs_running: bool) -> tuple[int, str]:
    state = probe_bind(preferred)
    if state == "free":
        return preferred, state
    if state == "reuse" and fbs_running:
        return preferred, state
    fallback_state = probe_bind(fallback)
    if fallback_state == "free":
        print(f"MCP port {preferred} is busy; fallback port {fallback} is free")
        return fallback, fallback_state
    print(f"MCP ports {preferred} and {fallback} are busy; reusing {preferred}")
    return preferred, "reuse"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--start-fbs-only", action="store_true", help="keep FBS, stop only Deriv /Program")
    parser.add_argument("--ensure-only", action="store_true", help="run the process/port arbiter only")
    parser.add_argument("--port", type=int, default=int(os.environ.get("MCP_PORT", "22346")))
    parser.add_argument("--fallback-port", type=int, default=22347)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--restart-fbs", action="store_true", help="explicitly restart FBS after its bind error")
    args = parser.parse_args()
    if not args.start_fbs_only and not args.ensure_only:
        parser.error("choose --start-fbs-only or --ensure-only")

    state = run_ensure(args.port)
    if args.ensure_only:
        print(f"FBS_PID={state.get('FBS_PID', '')} DERIV_PID={state.get('DERIV_PID', '')}")
        print(f"PORT={state.get('PORT', args.port)} PORT_OWNER={state.get('PORT_OWNER', 'unknown')}")
        return 0

    fbs_pid = int(state.get("FBS_PID") or 0)
    deriv_pid = int(state.get("DERIV_PID") or 0)
    port_owner = state.get("PORT_OWNER", "unknown")
    bind_error = state.get("FBS_BIND_ERROR") == "yes"

    if not fbs_pid and deriv_pid:
        stop_pid(deriv_pid, "Deriv /Program")
        state = run_ensure(args.port)
        port_owner = state.get("PORT_OWNER", "unknown")
        fbs_pid = int(state.get("FBS_PID") or 0)
        bind_error = state.get("FBS_BIND_ERROR") == "yes"

    chosen, probe_state = choose_port(args.port, args.fallback_port, bool(fbs_pid))
    print(f"Chosen MCP port: {chosen} ({probe_state})")

    if bind_error:
        if args.restart_fbs and fbs_pid:
            if stop_pid(fbs_pid, "FBS"):
                fbs_pid = 0
                start_fbs(chosen, args.dry_run)
        else:
            print(f"FBS PID {fbs_pid} has an MCP bind error; not killing it.")
            print("Close/reopen FBS in MT5, or rerun with --restart-fbs when a trading pause is acceptable.")
    elif not fbs_pid:
        start_fbs(chosen, args.dry_run)
    elif port_owner == "fbs" or probe_state == "reuse":
        print(f"MCP already running, reusing 127.0.0.1:{chosen}")
    else:
        print(f"FBS PID {fbs_pid} is running; MCP owner={port_owner}")

    final = wait_for_listener(chosen) if (fbs_pid or not args.dry_run) else run_ensure(chosen)
    print(f"FINAL FBS_PID={final.get('FBS_PID', '')} PORT={chosen} "
          f"PORT_OWNER={final.get('PORT_OWNER', 'unknown')} "
          f"FBS_BIND_ERROR={final.get('FBS_BIND_ERROR', 'unknown')}")
    if final.get("FBS_BIND_ERROR") == "yes" and final.get("PORT_OWNER") != "fbs":
        print("Journal still shows MCP bind error; FBS was not killed.")
        return 2
    if final.get("PORT_OWNER") in {"fbs", "unknown"}:
        print(f"MCP LISTENER: 127.0.0.1:{chosen} owned by {final.get('PORT_PID', 'unknown')}")
        return 0
    print(f"No MCP listener on {chosen} yet; FBS PID={final.get('FBS_PID', '')}")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())

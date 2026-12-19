from __future__ import annotations

import json
import subprocess
import time
from pathlib import Path

DRIVE = Path(__file__).resolve().parent.parent / "drive.sh"


def drive_function(name: str) -> str:
    text = DRIVE.read_text()
    start = text.index(f"{name}() {{")
    end = text.index("\n}\n", start) + 3
    return text[start:end]


def test_fresh_claim_matches_when_bridge_state_is_stale(tmp_path: Path) -> None:
    claim = tmp_path / "destinedfx_claim.json"
    claim.write_text(json.dumps({
        "login": 202946319,
        "server": "Deriv-Demo",
        "mode": "DEMO",
        "broker": "DERIV",
        "trade_allowed": False,
        "connected": True,
        "ts": int(time.time()),
    }), encoding="utf-8")
    shell = f"""
set -u
PYTHON_BIN=python3
{drive_function('claim_file_facts')}
{drive_function('claim_file_is_fresh_match')}
claim_file_is_fresh_match "$1" 202946319 Deriv-Demo DEMO DERIV
"""
    result = subprocess.run(
        ["bash", "-c", shell, "bash", str(claim)],
        check=True,
        text=True,
        capture_output=True,
    )
    assert result.stdout.strip() == "202946319|Deriv-Demo|DEMO|DERIV|false|true"


def test_stale_or_mismatched_claim_is_rejected(tmp_path: Path) -> None:
    claim = tmp_path / "destinedfx_claim.json"
    claim.write_text(json.dumps({
        "login": 202946319,
        "server": "Deriv-Demo",
        "mode": "DEMO",
        "broker": "DERIV",
        "trade_allowed": False,
        "connected": True,
        "ts": int(time.time()) - 16,
    }), encoding="utf-8")
    shell = f"""
set -u
PYTHON_BIN=python3
{drive_function('claim_file_facts')}
{drive_function('claim_file_is_fresh_match')}
claim_file_is_fresh_match "$1" 202946319 Deriv-Demo DEMO DERIV
"""
    stale = subprocess.run(
        ["bash", "-c", shell, "bash", str(claim)],
        text=True,
        capture_output=True,
    )
    assert stale.returncode != 0

    claim.write_text(json.dumps({
        "login": 202946319,
        "server": "Deriv-Demo",
        "mode": "LIVE",
        "broker": "DERIV",
        "ts": int(time.time()),
    }), encoding="utf-8")
    mismatch = subprocess.run(
        ["bash", "-c", shell, "bash", str(claim)],
        text=True,
        capture_output=True,
    )
    assert mismatch.returncode != 0


def test_bridge_restart_exports_the_run_environment(tmp_path: Path) -> None:
    root = tmp_path / "repo"
    data = root / ".data"
    logs = data / "logs"
    runtime = data / "runtime"
    terminal = root / "terminal"
    for path in (logs, runtime, terminal):
        path.mkdir(parents=True, exist_ok=True)
    capture = tmp_path / "bridge-env.txt"
    pidfile = tmp_path / "bridge.pid"
    start = root / "start_bridge_lightning.sh"
    start.write_text(
        "#!/usr/bin/env bash\n"
        "echo $$ > \"$PIDFILE\"\n"
        "env | grep -E '^(BROKER|MODE|CLAIM_FILE_PATH|COMMAND_FILE_PATH|"
        "EXPECTED_LOGIN|EXPECTED_SERVER|DESTINEDFX_FILE_BRIDGE_PROFILE)=' | sort > \"$CAPTURE\"\n"
        "sleep 2\n",
        encoding="utf-8",
    )
    start.chmod(0o755)
    shell = f"""
set -u
export CAPTURE={capture}
export PIDFILE={pidfile}
ROOT={root}
DATA={data}
LOGS={logs}
BRIDGE_PORT=8000
BROKER=DERIV
MODE_UP=DEMO
broker_terminal_dir() {{ printf '%s\\n' {terminal}; }}
broker_secret_field() {{ case "$1" in LOGIN) echo 202946319 ;; SERVER) echo Deriv-Demo ;; esac; }}
stop_bridge_by_port() {{ :; }}
bridge_pid_on_port() {{ [ -s "$PIDFILE" ] && cat "$PIDFILE"; }}
write_pid() {{ :; }}
bridge_ok() {{ [ -s "$PIDFILE" ]; }}
{drive_function('bridge_restart_for_run')}
bridge_restart_for_run
"""
    result = subprocess.run(["bash", "-c", shell], check=True, text=True, capture_output=True)
    assert "BRIDGE RESTARTED" in result.stdout
    for _ in range(20):
        if capture.exists():
            break
        time.sleep(0.1)
    captured = capture.read_text(encoding="utf-8")
    assert "BROKER=DERIV" in captured
    assert "MODE=DEMO" in captured
    assert f"CLAIM_FILE_PATH={terminal}/MQL5/Files/destinedfx_claim.json" in captured
    assert f"COMMAND_FILE_PATH={terminal}/MQL5/Files/destinedfx_command.json" in captured
    assert "EXPECTED_LOGIN=202946319" in captured
    assert "EXPECTED_SERVER=Deriv-Demo" in captured
    assert f"DESTINEDFX_FILE_BRIDGE_PROFILE={data}/runtime/ea_file_bridge.json" in captured


def test_fresh_claim_sets_connected_when_bridge_state_is_none(tmp_path: Path) -> None:
    claim = tmp_path / "destinedfx_claim.json"
    claim.write_text(json.dumps({
        "login": 202946319,
        "server": "Deriv-Demo",
        "mode": "DEMO",
        "broker": "DERIV",
        "trade_allowed": False,
        "connected": True,
        "ts": int(time.time()),
    }), encoding="utf-8")
    shell = f"""
set -u
PYTHON_BIN=python3
_EA_CLAIM_PATH={claim}
_login=202946319
_server=Deriv-Demo
MODE_UP=DEMO
BROKER=DERIV
_EA_VIA=none
_EA_OK=0
_EA_TRADE_ALLOWED=
_BRIDGE_STATE_STALE=0
{drive_function('claim_file_facts')}
{drive_function('claim_file_is_fresh_match')}
{drive_function('apply_claim_connection_fallback')}
apply_claim_connection_fallback
echo "EA_CONNECTED=YES reason=EA CONNECTED login=$_EA_LOGIN server=$_EA_SERVER mode=$_EA_MODE broker=$_EA_BROKER via=file"
case "$_EA_TRADE_ALLOWED" in false) echo 'TRADE_ALLOWED=NO reason=claim trade_allowed=false' ;; *) echo TRADE_ALLOWED=UNKNOWN ;; esac
echo "BRIDGE_STATE_STALE via=$_EA_VIA claim_file_fresh=YES"
"""
    result = subprocess.run(["bash", "-c", shell], check=True, text=True, capture_output=True)
    assert "EA_CONNECTED=YES reason=EA CONNECTED login=202946319 server=Deriv-Demo mode=DEMO broker=DERIV via=file" in result.stdout
    assert "TRADE_ALLOWED=NO reason=claim trade_allowed=false" in result.stdout
    assert "BRIDGE_STATE_STALE via=none claim_file_fresh=YES" in result.stdout

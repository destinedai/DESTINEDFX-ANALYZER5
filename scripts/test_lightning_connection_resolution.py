from __future__ import annotations

import json
import subprocess
import sys
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
LIGHTNING = ROOT / "scripts" / "lightning"
PARSER = LIGHTNING / "mt5_connection_proof.py"

BROKERS = {
    "DERIV": {"DEMO": "Deriv-Demo", "LIVE": "Deriv-Server"},
    "FBS": {"DEMO": "FBS-Demo", "LIVE": "FBS-Real"},
    "EXNESS": {"DEMO": "Exness-MT5Trial5", "LIVE": "Exness-MT5Real3"},
    "ICMARKETS": {"DEMO": "ICMarkets-Demo", "LIVE": "ICMarkets-Live"},
    "HFM": {"DEMO": "HFMarketsGlobal-Demo", "LIVE": "HFMarketsGlobal-Live1"},
    "XS": {"DEMO": "XSFintech-DEMO", "LIVE": "XSFintech-REAL-1"},
}


def run_parser(text: str, login: str, server: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(PARSER), "--login", login, "--server", server],
        input=text,
        text=True,
        capture_output=True,
    )


@pytest.mark.parametrize(
    "line,expected",
    [
        ("11:33:27.493 Network '202946319': authorized on Deriv-Demo through Access Point 1", True),
        ("11:33:27.493 Network '202946319': connected to Deriv-Demo", True),
        ("11:33:27.493 Network '202946319': no connection to Deriv-Demo", False),
        ("11:33:27.493 Network '202946319': login on Deriv-Demo failed", False),
        ("11:33:27.493 Network '202946319': timeout connecting to Deriv-Demo", False),
        ("11:33:27.493 Network '202946319': disconnected from Deriv-Demo", False),
        ("11:33:27.493 Network '202946319': server not found", False),
    ],
)
def test_connection_parser_requires_a_real_broker_answer(line: str, expected: bool) -> None:
    result = run_parser(line + "\n", "202946319", "Deriv-Demo")
    assert ("connected=true" in result.stdout) is expected
    assert result.returncode == (0 if expected else 1)


def test_window_title_alone_is_not_connection_proof() -> None:
    result = run_parser("202946319 - Deriv-Demo - Netting - 100000.00 USD\n", "202946319", "Deriv-Demo")
    assert "connected=false" in result.stdout
    assert result.returncode == 1


def test_authorized_then_disconnected_is_false() -> None:
    text = (
        "11:33:27.493 Network '202946319': authorized on Deriv-Demo through Access Point 1\n"
        "11:40:00.000 Network '202946319': disconnected from Deriv-Demo\n"
    )
    result = run_parser(text, "202946319", "Deriv-Demo")
    assert "connected=false" in result.stdout
    assert "disconnected from Deriv-Demo" in result.stdout


def _servers_dat(labels: list[str]) -> bytes:
    return b"".join(label.encode("utf-16le") + b"\x00\x00" for label in labels)


def _resolve(terminal: Path, broker: str, mode: str, server: str) -> str:
    script = f'''
set -u
ROOT="{ROOT}"
WINEPREFIX="{terminal.parents[1]}"
. "{LIGHTNING}/mt5_brokers.sh"
mt5_server_resolve_line "{terminal}" "{broker}" "{mode}" "{server}"
'''
    result = subprocess.run(["bash", "-c", script], text=True, capture_output=True)
    assert result.returncode == 0, result.stderr
    return result.stdout.strip()


@pytest.mark.parametrize("broker", BROKERS)
@pytest.mark.parametrize("mode", ("DEMO", "LIVE"))
def test_server_resolution_for_every_broker_and_mode(tmp_path: Path, broker: str, mode: str) -> None:
    server = BROKERS[broker][mode]
    terminal = tmp_path / broker / "terminal"
    (terminal / "Config").mkdir(parents=True)
    (terminal / "terminal64.exe").write_bytes(b"MZ")
    (terminal / "Config" / "servers.dat").write_bytes(_servers_dat([server]))
    line = _resolve(terminal, broker, mode, server)
    assert f"broker={broker} mode={mode} server={server} found=YES" in line
    assert f"access_point=servers.dat:{server}" in line


def test_bundled_official_deriv_catalog_resolves_deriv_demo(tmp_path: Path) -> None:
    terminal = tmp_path / "DERIV" / "terminal"
    (terminal / "Config").mkdir(parents=True)
    (terminal / "terminal64.exe").write_bytes(b"MZ")
    (terminal / "Config" / "servers.dat").write_bytes(
        (LIGHTNING / "deriv-servers" / "servers.dat").read_bytes()
    )
    line = _resolve(terminal, "DERIV", "DEMO", "Deriv-Demo")
    assert "found=YES" in line
    assert "access_point=official:Deriv-Demo:443" in line


def test_generic_catalog_does_not_claim_deriv_demo(tmp_path: Path) -> None:
    terminal = tmp_path / "DERIV" / "terminal"
    (terminal / "Config").mkdir(parents=True)
    (terminal / "terminal64.exe").write_bytes(b"MZ")
    (terminal / "Config" / "servers.dat").write_bytes(b"R" * 47000)
    line = _resolve(terminal, "DERIV", "DEMO", "Deriv-Demo")
    assert "found=NO" in line
    assert "access_point=none" in line


def test_ea_mode_match_is_not_a_block_while_disconnected() -> None:
    source = (ROOT / "mt5-ea" / "DestinedFXTraderEA.mq5").read_text()
    assert "if(!TerminalInfoInteger(TERMINAL_CONNECTED))return true;" in source


def test_drive_waits_120s_polls_and_retries_once() -> None:
    source = (ROOT / "drive.sh").read_text()
    assert 'EA_CONNECT_WAIT_SECONDS:-120' in source
    assert 'EA_CONNECT_POLL_SECONDS:-10' in source
    assert "CLAIM_POLL:" in source
    assert "CLAIM_RETRY:" in source
    assert "retrying MT5 launch once with fresh config" in source


def test_mt5_login_requires_connection_log_or_claim() -> None:
    source = (LIGHTNING / "mt5_login.sh").read_text()
    assert "MT5_CONNECTION:" in source
    assert "MT5_CONNECTION_TS=" in source
    assert "MT5_LOGIN=YES" in source
    assert "ea_claim_connected_after_launch" in source
    assert "login_window_proof" not in source


def test_drive_separates_stale_claim_from_fresh_account_gate() -> None:
    source = (ROOT / "drive.sh").read_text()
    assert "CLAIM_STALE:" in source
    assert "claim age ${_EA_AGE}s > 10s" in source
    assert "claim mtime" in source
    assert "tick_count and claim_ts did not change" in source
    assert "CLAIM_FRESH: connected=true" in source
    assert "reason=fresh-account-gate" in source
    assert "EA_TRADING_ENABLE: SKIP reason=fresh-claim-account-gate" in source
    assert "fresh EA claim proves the account gate" in source
    assert "CLAIM_REATTACH:" in source
    assert "EA_LOG_TAIL:" in source
    assert "EA_REMOVAL_REASON:" in source
    assert "CLAIM_PATH_DRIVE:" in source
    assert "CLAIM_PATH_EA:" in source
    assert "EA_ALIVE" in source


def test_claim_fallback_rejects_disconnected_claim(tmp_path: Path) -> None:
    claim = tmp_path / "destinedfx_claim.json"
    claim.write_text(
        json.dumps(
            {
                "login": 202946319,
                "server": "Deriv-Demo",
                "mode": "DEMO",
                "broker": "DERIV",
                "trade_allowed": False,
                "connected": False,
                "ts": int(time.time()),
            }
        ),
        encoding="utf-8",
    )
    drive = (ROOT / "drive.sh").read_text()
    start = drive.index("claim_file_facts() {")
    end = drive.index("\n}\n", start) + 3
    facts = drive[start:end]
    start = drive.index("claim_file_is_fresh_match() {")
    end = drive.index("\n}\n", start) + 3
    match = drive[start:end]
    script = f'''
set -u
PYTHON_BIN={sys.executable}
{facts}
{match}
claim_file_is_fresh_match "$1" 202946319 Deriv-Demo DEMO DERIV
'''
    result = subprocess.run(["bash", "-c", script, "bash", str(claim)], text=True, capture_output=True)
    assert result.returncode != 0


def _login_function(source: str, name: str) -> str:
    start = source.index(f"{name}() {{")
    end = source.index("\n}\n", start) + 3
    return source[start:end]


def test_mt5_log_baseline_ignores_old_authorized_lines(tmp_path: Path) -> None:
    source = (LIGHTNING / "mt5_login.sh").read_text()
    log = tmp_path / "terminal.log"
    baseline = tmp_path / "baseline"
    log.write_text("12:34:57 Network '202946319': authorized on Deriv-Demo\n", encoding="utf-8")
    script = f"""
set -u
LOG_BASELINE_FILE={baseline}
LOG_BASELINE=""
LOG_BASELINE_RECORDED=0
LOG_BASELINE_EPOCH=0
login_log_files() {{ printf '%s\\n' {log}; }}
{_login_function(source, 'record_log_baseline')}
{_login_function(source, 'login_log_text')}
record_log_baseline >/dev/null
printf '12:40:00 Network \'202946319\': authorization failed\n' >> {log}
login_log_text
"""
    result = subprocess.run(["bash", "-c", script], text=True, capture_output=True)
    assert result.returncode == 0, result.stderr
    assert "12:34:57" not in result.stdout
    assert "authorization failed" in result.stdout


def test_mt5_log_baseline_ignores_truncated_old_session(tmp_path: Path) -> None:
    source = (LIGHTNING / "mt5_login.sh").read_text()
    log = tmp_path / "terminal.log"
    baseline = tmp_path / "baseline"
    log.write_text("12:34:57 Network '202946319': authorized on Deriv-Demo\n" * 4, encoding="utf-8")
    script = f"""
set -u
LOG_BASELINE_FILE={baseline}
LOG_BASELINE=""
LOG_BASELINE_RECORDED=0
LOG_BASELINE_EPOCH=0
login_log_files() {{ printf '%s\\n' {log}; }}
{_login_function(source, 'record_log_baseline')}
{_login_function(source, 'login_log_text')}
record_log_baseline >/dev/null
printf '12:50:00 Network \'202946319\': no connection\n' > {log}
login_log_text
"""
    result = subprocess.run(["bash", "-c", script], text=True, capture_output=True)
    assert result.returncode == 0, result.stderr
    assert "authorized on Deriv-Demo" not in result.stdout
    assert "no connection" in result.stdout


def test_mt5_login_requires_baseline_fresh_tail_and_ea_authority() -> None:
    source = (LIGHTNING / "mt5_login.sh").read_text()
    assert "LOG_BASELINE file=%s offset=%s mtime=%s" in source
    assert "LOG_BASELINE_RECORDED=1" in source
    assert 'tail -c "+$((off + 1))"' in source
    assert "source=fresh" in source
    assert "grep -aE 'EA_ALIVE'" in source
    assert "ea-reported-disconnected" in source
    assert "ea_claim_state_after_launch" in source
    assert "FRESH_NETWORK_TAIL:" in source
    assert "CONFIG_CHECK: file=" in source
    assert 'LOGIN_WAIT="${MT5_LOGIN_WAIT_SECONDS:-90}"' in source

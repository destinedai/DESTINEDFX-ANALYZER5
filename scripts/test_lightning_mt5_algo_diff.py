from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "lightning" / "mt5_algo_diff.py"


def run(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        check=True,
        text=True,
        capture_output=True,
    )


def test_snapshot_keeps_only_algo_keys(tmp_path: Path) -> None:
    config = tmp_path / "config" / "terminal.ini"
    config.parent.mkdir()
    config.write_text(
        "[Experts]\r\nEnabled=1\r\nPassword=must-not-leak\r\n"
        "AllowLiveTrading=1\r\n",
        encoding="utf-8",
    )
    snapshot = tmp_path / "before.json"
    run("snapshot", str(tmp_path), "--output", str(snapshot))
    data = json.loads(snapshot.read_text(encoding="utf-8"))
    assert {item["key"] for item in data} == {"Enabled", "AllowLiveTrading"}
    assert "must-not-leak" not in snapshot.read_text(encoding="utf-8")


def test_disabled_diff_is_reported_and_repaired(tmp_path: Path) -> None:
    config = tmp_path / "config" / "terminal.ini"
    config.parent.mkdir()
    config.write_text("[Experts]\r\nEnabled=1\r\nAllowLiveTrading=1\r\n", encoding="utf-8")
    before = tmp_path / "before.json"
    run("snapshot", str(tmp_path), "--output", str(before))
    config.write_text("[Experts]\r\nEnabled=0\r\nAllowLiveTrading=0\r\n", encoding="utf-8")
    after = tmp_path / "after.json"
    run("snapshot", str(tmp_path), "--output", str(after))

    result = run("diff", str(before), str(after), "--apply")
    assert "ALGO_CONFIG_DIFF: file=" in result.stdout
    assert "key=Enabled before=1 after=0" in result.stdout
    assert "ALGO_CONFIG_KEY: file=" in result.stdout
    repaired = config.read_text(encoding="utf-8")
    assert "Enabled=1" in repaired
    assert "AllowLiveTrading=1" in repaired


def test_no_diff_prints_none(tmp_path: Path) -> None:
    config = tmp_path / "config" / "terminal.ini"
    config.parent.mkdir()
    config.write_text("[Experts]\r\nEnabled=1\r\n", encoding="utf-8")
    before = tmp_path / "before.json"
    after = tmp_path / "after.json"
    run("snapshot", str(tmp_path), "--output", str(before))
    run("snapshot", str(tmp_path), "--output", str(after))
    result = run("diff", str(before), str(after))
    assert "ALGO_CONFIG_DIFF: file=<none>" in result.stdout


def _drive_function(name: str) -> str:
    text = (Path(__file__).resolve().parent.parent / "drive.sh").read_text()
    start = text.index(f"{name}() {{")
    end = text.index("\n}\n", start) + 3
    return text[start:end]


def test_log_window_ignores_previous_launch_disabled_line(tmp_path: Path) -> None:
    log = tmp_path / "logs" / "20261219.log"
    log.parent.mkdir()
    log.write_text("PK 0 13:42:16.465 Experts automated trading is disabled\n")
    baseline = tmp_path / ".data" / "runtime" / "mt5_log_baseline"
    baseline.parent.mkdir(parents=True)
    baseline.write_text(f"{log.stat().st_size}\t{log}\n")
    log.write_text(
        log.read_text()
        + "PK 0 14:07:41.984 DestinedFXTraderEA OnInit mode=DEMO\n"
        + "PK 0 14:07:42.043 DestinedFXTraderEA FILE BRIDGE claim\n"
    )
    shell = f"""
set -u
DATA={tmp_path / '.data'}
broker_terminal_dir() {{ echo {tmp_path}; }}
broker_log_files() {{ echo {log}; }}
{_drive_function('run_log_text')}
{_drive_function('algo_disabled_line')}
{_drive_function('ea_log_last')}
echo ALGO=$(algo_disabled_line || true)
echo EA=$(ea_log_last)
"""
    result = subprocess.run(["bash", "-c", shell], check=True, text=True, capture_output=True)
    assert "13:42" not in result.stdout
    assert "14:07:41.984" in result.stdout


def test_registry_diff_is_reported_and_repaired(tmp_path: Path) -> None:
    reg = tmp_path / "user.reg"
    reg.write_text(
        "WINE REGISTRY Version 2\n\n"
        "[Software\\\\MetaQuotes\\\\Terminal\\\\ABC] 123\n"
        '"AllowAlgoTrading"=dword:00000001\n'
        '"Password"="must-not-leak"\n',
        encoding="utf-8",
    )
    before = tmp_path / "before-reg.json"
    run("snapshot", str(reg), "--output", str(before))
    reg.write_text(
        "WINE REGISTRY Version 2\n\n"
        "[Software\\\\MetaQuotes\\\\Terminal\\\\ABC] 123\n"
        '"AllowAlgoTrading"=dword:00000000\n'
        '"Password"="must-not-leak"\n',
        encoding="utf-8",
    )
    after = tmp_path / "after-reg.json"
    run("snapshot", str(reg), "--output", str(after))
    assert "must-not-leak" not in before.read_text(encoding="utf-8")
    result = run("diff", str(before), str(after), "--apply")
    assert "ALGO_CONFIG_DIFF: file=" in result.stdout
    assert "key=AllowAlgoTrading before=dword:00000001 after=dword:00000000" in result.stdout
    repaired = reg.read_text(encoding="utf-8")
    assert '"AllowAlgoTrading"=dword:00000001' in repaired
    assert '"Password"="must-not-leak"' in repaired


def test_drive_keeps_connected_and_trade_allowed_separate() -> None:
    text = (Path(__file__).resolve().parent.parent / "drive.sh").read_text()
    assert "TRADE_ALLOWED=YES" in text
    assert "TRADE_ALLOWED=NO" in text
    assert "READY (EA connected, algo trading OFF - enable to trade)" in text
    algo_block = text[text.index('_ALGO_DISABLED_LINE="$(algo_disabled_line'):]
    algo_block = algo_block[: algo_block.index("printf 'CLAIM_FILE:")]
    assert "_EA_OK=0" not in algo_block


def test_mt5_login_step5b_ignores_old_disabled_line(tmp_path: Path) -> None:
    text = (Path(__file__).resolve().parent / "lightning" / "mt5_login.sh").read_text()
    start = text.index("algo_disabled_after_launch() {")
    end = text.index("\n}\n", start) + 3
    function = text[start:end]
    launch = tmp_path / "mt5_launch_hms"
    launch.write_text("14:00:00\n")
    shell = f"""
set -u
LAUNCH_HMS_FILE={launch}
login_log_text() {{
  printf '%s\\n' 'PK 0 13:42:16.465 Experts automated trading is disabled'
  printf '%s\\n' 'PK 0 14:07:41.984 Experts automated trading is disabled'
}}
{function}
algo_disabled_after_launch
"""
    result = subprocess.run(["bash", "-c", shell], check=True, text=True, capture_output=True)
    assert "13:42" not in result.stdout
    assert "14:07:41.984" in result.stdout

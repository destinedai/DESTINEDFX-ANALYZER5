import os
import shutil
import subprocess
from pathlib import Path

LH = Path(__file__).parent / "linux-host"


def build(tmp_path, wine_version="wine-11.21 (Staging)", rundll=True, install_rc=0, finalize_rc=0, make_ex5=True):
    root = tmp_path / "repo"
    lh = root / "scripts" / "linux-host"
    lh.mkdir(parents=True)
    (root / "deploy" / "codespaces").mkdir(parents=True)
    (root / "deploy/codespaces/installer-pins.env").write_text(
        "MT5_LINUX_SCRIPT_SHA256=" + "a" * 64 + "\nMT5_SETUP_SHA256=" + "b" * 64 + "\n"
    )
    for name in ("reinstall-mt5.sh", "wine-bin.sh"):
        shutil.copy(LH / name, lh / name)
    home = tmp_path / "home"
    prefix = home / ".mt5"
    mt5 = prefix / "drive_c/Program Files/MetaTrader 5"
    state = tmp_path / "state"
    state.mkdir()
    if rundll:
        d = prefix / "drive_c/windows/syswow64"
        d.mkdir(parents=True)
        (d / "rundll32.exe").write_bytes(b"MZ")
    calls = tmp_path / "calls.log"
    (lh / "install-mt5.sh").write_text(
        f'#!/bin/sh\necho "install $*" >> "{calls}"\n'
        f'mkdir -p "{mt5}"; echo MZ > "{mt5}/terminal64.exe"; echo MZ > "{mt5}/metaeditor64.exe"\nexit {install_rc}\n'
    )
    ex5 = f'echo EX > "{mt5}/MQL5/Experts/AnalyzerMarketFeedEA.ex5"; ' if make_ex5 else ""
    (lh / "finalize-mt5-install.sh").write_text(
        f'#!/bin/sh\necho "finalize $* prefix=$DESTINEDFX_MT5_GUI_WINEPREFIX" >> "{calls}"\n'
        f'mkdir -p "{mt5}/MQL5/Experts"; echo src > "{mt5}/MQL5/Experts/AnalyzerMarketFeedEA.mq5"; {ex5}'
        f'echo ok > "{state}/installer-verified"\nexit {finalize_rc}\n'
    )
    for n in ("install-mt5.sh", "finalize-mt5-install.sh"):
        (lh / n).chmod(0o755)
    wine = tmp_path / "bin" / "wine"
    wine.parent.mkdir()
    wine.write_text(f'#!/bin/sh\necho "{wine_version}"\n')
    wine.chmod(0o755)
    env = {"HOME": str(home), "PATH": "/usr/bin:/bin", "WINE_BIN": str(wine), "DESTINEDFX_CODESPACES_STATE_DIR": str(state)}
    return lh / "reinstall-mt5.sh", env, calls


def run(tmp_path, **kw):
    script, env, calls = build(tmp_path, **kw)
    out = subprocess.run(["bash", str(script)], env=env, capture_output=True, text=True)
    return out, (calls.read_text().splitlines() if calls.exists() else [])


def test_happy_path_runs_install_then_finalize_with_pins_and_prefix(tmp_path):
    out, calls = run(tmp_path)
    assert out.returncode == 0, out.stderr + out.stdout
    assert calls[0].startswith("install --headless --wineprefix ")
    assert "--expected-sha256 " + "a" * 64 in calls[0] and "--expected-setup-sha256 " + "b" * 64 in calls[0]
    assert calls[1].startswith("finalize headless prefix=") and calls[1].endswith("/.mt5")
    assert "STEP 4/4" in out.stdout and "NOT PROVEN: terminal launch, broker login" in out.stdout


def test_wine_9_is_refused_before_anything_runs(tmp_path):
    out, calls = run(tmp_path, wine_version="wine-9.0 (Ubuntu 9.0~repack-4build3)")
    assert out.returncode == 3 and calls == []


def test_missing_wow64_points_to_repair_and_runs_nothing(tmp_path):
    out, calls = run(tmp_path, rundll=False)
    assert out.returncode == 3 and "repair-mt5-prefix.sh" in out.stderr and calls == []


def test_install_failure_stops_before_finalize(tmp_path):
    out, calls = run(tmp_path, install_rc=7)
    assert out.returncode == 4 and len(calls) == 1 and "PASS: MetaTrader installed" not in out.stdout


def test_finalize_failure_is_not_a_pass(tmp_path):
    out, calls = run(tmp_path, finalize_rc=1)
    assert out.returncode == 5 and "PASS: MetaTrader installed" not in out.stdout


def test_missing_compiled_ea_after_finalize_is_not_a_pass(tmp_path):
    out, _ = run(tmp_path, make_ex5=False)
    assert out.returncode == 6 and "AnalyzerMarketFeedEA.ex5" in out.stderr
    assert "PASS: MetaTrader installed" not in out.stdout


def test_running_terminal_blocks_and_is_not_killed(tmp_path):
    import time
    script, env, calls = build(tmp_path)
    fake_terminal = tmp_path / "terminal64.exe"  # process NAME is what Wine/pgrep see
    shutil.copy("/bin/sleep", fake_terminal)
    proc = subprocess.Popen([str(fake_terminal), "60"])
    time.sleep(0.3)
    try:
        out = subprocess.run(["bash", str(script)], env=env, capture_output=True, text=True)
        assert out.returncode == 3 and "running" in out.stderr
        assert proc.poll() is None  # protected, not killed
        assert not calls.exists()
    finally:
        proc.kill()
        proc.wait()


def test_a_command_line_that_only_mentions_terminal64_is_not_a_false_block(tmp_path):
    import time
    script, env, calls = build(tmp_path)
    proc = subprocess.Popen(["bash", "-c", "sleep 60 # terminal64.exe metaeditor"])
    time.sleep(0.3)
    try:
        out = subprocess.run(["bash", str(script)], env=env, capture_output=True, text=True)
        assert out.returncode == 0, out.stderr
    finally:
        proc.kill()
        proc.wait()

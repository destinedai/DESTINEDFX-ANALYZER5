import os
import subprocess
from pathlib import Path

SCRIPT = Path(__file__).parent / "linux-host" / "installer-status.sh"
HEAD = "PASS: setup.exe Authenticode signer is MetaQuotes Ltd\nINFO: detected Wine version: wine-11.21\nOWNER STEP: complete the wizard\n"


def run(tmp_path, log, marker=False, mt5=False, extra_env=None):
    state = tmp_path / "state"
    (state / "runtime").mkdir(parents=True)
    if log is not None:
        (state / "runtime/installer-gui.log").write_text(log)
    if marker:
        (state / "installer-verified").write_text("ok")
    home = tmp_path / "home"
    if mt5:
        d = home / ".mt5/drive_c/Program Files/MetaTrader 5"
        d.mkdir(parents=True)
        (d / "terminal64.exe").write_text("MZ")
    home.mkdir(exist_ok=True)
    env = {"PATH": os.environ["PATH"], "HOME": str(home), "DESTINEDFX_CODESPACES_STATE_DIR": str(state), **(extra_env or {})}
    out = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True, timeout=60)
    return out.returncode, out.stdout


def verdict(stdout):
    return [l for l in stdout.splitlines() if l.startswith("VERDICT:")]


def test_no_log(tmp_path):
    rc, out = run(tmp_path, None)
    assert rc == 2 and "no installer log" in verdict(out)[0]


def test_runner_gone_without_outcome_is_reported_as_not_finished(tmp_path):
    rc, out = run(tmp_path, HEAD)
    (v,) = verdict(out)
    assert "GONE" in v and "NO outcome line" in v and "did not finish" in v
    assert "== Wine log facts" in out and "(does not exist)" in out and "marker installer-verified: absent" in out


def test_wizard_failure_status_is_reported(tmp_path):
    rc, out = run(tmp_path, HEAD + "FAIL: MetaTrader GUI installer exited with status 1; no completion marker was written.\n")
    (v,) = verdict(out)
    assert "EXITED WITH FAILURE" in v and "status 1" in v


def test_finalizer_pass_but_still_not_terminal_ready(tmp_path):
    rc, out = run(tmp_path, HEAD + "PASS: installer acceptance marker created after terminal, MetaEditor and EA compile verification.\n", marker=True, mt5=True)
    (v,) = verdict(out)
    assert "finalizer reported PASS" in v and "NOT verified" in v and "terminal64.exe" in out


def test_only_the_last_run_counts(tmp_path):
    old = HEAD + "PASS: installer acceptance marker created after terminal, MetaEditor and EA compile verification.\n"
    rc, out = run(tmp_path, old + HEAD)  # a new run started after an old success, with no outcome yet
    (v,) = verdict(out)
    assert "finalizer reported PASS" not in v and "GONE" in v


def test_old_failure_does_not_hide_a_new_run(tmp_path):
    old = HEAD + "FAIL: MetaTrader GUI installer exited with status 1; no completion marker was written.\n"
    rc, out = run(tmp_path, old + HEAD)
    assert "EXITED WITH FAILURE" not in verdict(out)[0]


def test_running_installer_is_reported_running(tmp_path):
    import shutil
    import time
    fake = tmp_path / "mt5setup.exe"
    shutil.copy("/bin/sleep", fake)
    proc = subprocess.Popen([str(fake), "30"])
    time.sleep(0.3)
    try:
        rc, out = run(tmp_path, HEAD)
        assert "STILL RUNNING" in verdict(out)[0]
    finally:
        proc.kill()
        proc.wait()


def test_a_command_line_that_only_mentions_the_names_is_not_a_running_installer(tmp_path):
    import time
    proc = subprocess.Popen(["bash", "-c", "sleep 30; true # mt5setup.exe install-mt5.sh wineserver services.exe"])
    time.sleep(0.3)
    try:
        rc, out = run(tmp_path, HEAD)
        assert "GONE" in verdict(out)[0] and "STILL RUNNING" not in out
    finally:
        proc.kill()
        proc.wait()


def test_install_mt5_script_process_counts_as_running(tmp_path):
    import time
    fake = tmp_path / "install-mt5.sh"
    fake.write_text("#!/bin/bash\nsleep 30\n")
    fake.chmod(0o755)
    proc = subprocess.Popen(["bash", str(fake), "--gui"])
    time.sleep(0.3)
    try:
        rc, out = run(tmp_path, HEAD)
        assert "STILL RUNNING" in verdict(out)[0]
    finally:
        proc.kill()
        proc.wait()


def test_signal_line_gives_a_signal_verdict(tmp_path):
    rc, out = run(tmp_path, HEAD + "INFO: setup started: pid 1 at 2026-12-09T09:00:00Z (WINEDEBUG=x).\nSIGNAL: installer runner received SIGHUP at 2026-12-09T09:01:00Z; setup pid 1 was left running (not signalled).\n")
    (v,) = verdict(out)
    assert "STOPPED BY A SIGNAL" in v and "SIGHUP" in v
    assert "INFO: setup started" in out and "== host facts" in out

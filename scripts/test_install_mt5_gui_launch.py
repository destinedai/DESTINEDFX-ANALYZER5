import os
import signal
import subprocess
import textwrap
import time
from pathlib import Path

SRC = (Path(__file__).parent / "linux-host" / "install-mt5.sh").read_text()


def block():
    """The real GUI launch block of install-mt5.sh, from the pid variable through the failure check."""
    start = SRC.index('  setup_wine_pid=""')
    end = SRC.index("  record_successful_installer_completion gui")
    return SRC[start:end]


def harness(tmp_path, wine_body):
    fake = tmp_path / "wine"
    fake.write_text("#!/bin/bash\n" + wine_body + "\n")
    fake.chmod(0o755)
    script = tmp_path / "harness.sh"
    script.write_text(
        textwrap.dedent(
            f"""\
            #!/bin/bash
            set -euo pipefail
            export PATH="{tmp_path}:$PATH"
            clean_wine_env=(env)
            setup=/fake/setup.exe
            {{
            {block()}
            }}
            echo REACHED_COMPLETION_RECORDING
            """
        )
    )
    return script


def start(script):
    return subprocess.Popen(["bash", str(script)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def read_until(proc, needle, seconds=10):
    seen = ""
    end = time.time() + seconds
    while time.time() < end:
        line = proc.stdout.readline()
        if not line:
            break
        seen += line
        if needle in line:
            return seen
    raise AssertionError(f"never saw {needle!r}; got: {seen!r}")


def test_block_is_the_real_code():
    assert "wait \"$setup_wine_pid\"" in block() and "trap 'on_stop_signal HUP 1' HUP" in block()


def test_clean_exit_logs_start_and_end_and_continues(tmp_path):
    out = subprocess.run(["bash", str(harness(tmp_path, "exit 0"))], capture_output=True, text=True, timeout=30)
    assert out.returncode == 0, out.stderr
    assert "INFO: setup started: pid" in out.stdout and "INFO: setup ended: pid" in out.stdout and "status 0" in out.stdout
    assert "REACHED_COMPLETION_RECORDING" in out.stdout


def test_failing_wizard_exits_with_its_status_and_never_records_completion(tmp_path):
    out = subprocess.run(["bash", str(harness(tmp_path, "exit 3"))], capture_output=True, text=True, timeout=30)
    assert out.returncode == 3
    assert "FAIL: MetaTrader GUI installer exited with status 3" in out.stderr
    assert "REACHED_COMPLETION_RECORDING" not in out.stdout


def run_signalled(tmp_path, sig):
    """Start the block with a long-running stub wine, send `sig` to the runner, return (rc, output, wine_pid)."""
    marker = tmp_path / "wine.pid"
    proc = start(harness(tmp_path, f'echo $$ > "{marker}"; exec sleep 30'))
    wine_pid = None
    try:
        read_until(proc, "INFO: setup started")
        for _ in range(50):
            if marker.exists() and marker.read_text().strip():
                break
            time.sleep(0.1)
        wine_pid = int(marker.read_text())
        proc.send_signal(sig)
        proc.wait(timeout=10)
        alive = True
        try:
            os.kill(wine_pid, 0)
        except ProcessLookupError:
            alive = False
        return proc.returncode, alive, wine_pid, proc
    except BaseException:
        proc.kill()
        if wine_pid:
            try:
                os.kill(wine_pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        raise


def finish(proc, wine_pid):
    try:
        os.kill(wine_pid, signal.SIGKILL)  # test cleanup of the stub we started, by pid
    except ProcessLookupError:
        pass
    return proc.stdout.read()


def test_sigterm_while_wine_runs_is_logged_and_wine_is_left_alone(tmp_path):
    rc, alive, wine_pid, proc = run_signalled(tmp_path, signal.SIGTERM)
    rest = finish(proc, wine_pid)
    assert rc == 143 and alive, "runner must exit 143 and must not kill the setup process"
    assert "SIGNAL: installer runner received SIGTERM" in rest and "was left running (not signalled)" in rest
    assert "REACHED_COMPLETION_RECORDING" not in rest


def test_sighup_is_logged_with_status_129(tmp_path):
    rc, alive, wine_pid, proc = run_signalled(tmp_path, signal.SIGHUP)
    rest = finish(proc, wine_pid)
    assert rc == 129 and "SIGNAL: installer runner received SIGHUP" in rest

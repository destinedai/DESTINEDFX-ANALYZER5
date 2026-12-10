"""Regression: Codespaces tunnel-port 404 must be retried; real errors must not be."""
import os
import subprocess
import textwrap
from pathlib import Path

START = Path(__file__).with_name("start.sh").read_text(encoding="utf-8")
BLOCK = START[START.index("wait_for_local_listeners() {"):START.index("http_code() {")]
TRANSIENT = "error getting tunnel port: unsuccessful request, response: 404 Not Found"


def run(tmp_path, fail_times, message, attempts):
    gh = tmp_path / "gh"
    counter = tmp_path / "calls"
    counter.write_text("0")
    gh.write_text(textwrap.dedent(f"""\
        #!/usr/bin/env bash
        n=$(( $(cat {counter}) + 1 )); echo $n > {counter}
        if [ "$n" -le {fail_times} ]; then echo '{message}' >&2; exit 1; fi
        exit 0
    """))
    gh.chmod(0o755)
    script = textwrap.dedent(f"""\
        set -u
        RUNTIME={tmp_path}; CODESPACE_NAME=test-cs; PORT_VISIBILITY_RETRY_SECONDS=0
        pass() {{ echo "PASS: $*"; }}; fail() {{ echo "FAIL: $*"; }}
        {BLOCK}
        set_port_visibility public {attempts}
    """)
    result = subprocess.run(["bash", "-c", script], env={**os.environ, "PATH": f"{tmp_path}:{os.environ['PATH']}"},
                            capture_output=True, text=True)
    return result, int(counter.read_text())


def test_transient_tunnel_404_is_retried_until_ports_register(tmp_path):
    result, calls = run(tmp_path, 2, TRANSIENT, 5)
    assert result.returncode == 0 and "PASS" in result.stdout and calls == 3


def test_persistent_404_fails_after_bounded_attempts(tmp_path):
    result, calls = run(tmp_path, 99, TRANSIENT, 4)
    assert result.returncode != 0 and "FAIL" in result.stdout and calls == 4


def test_non_transient_cli_error_is_not_retried(tmp_path):
    result, calls = run(tmp_path, 99, "HTTP 403: Resource not accessible by integration", 5)
    assert result.returncode != 0 and calls == 1


def test_public_exposure_waits_for_listeners_before_changing_visibility():
    assert "wait_for_local_listeners || ! set_port_visibility public 12" in START

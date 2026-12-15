import os
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ENSURE = ROOT / "scripts/lightning/ensure_single_mt5.sh"
sys.path.insert(0, str(ROOT / "scripts/lightning"))
import mcp_launcher  # noqa: E402


def fake_terminal(path: str) -> subprocess.Popen:
    return subprocess.Popen(["bash", "-c", f'exec -a "{path}" sleep 30'])


def test_probe_bind_reports_reuse_then_free() -> None:
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.listen(1)
    try:
        assert mcp_launcher.probe_bind(port) == "reuse"
    finally:
        sock.close()
    assert mcp_launcher.probe_bind(port) == "free"


def test_ensure_keeps_fbs_and_stops_only_deriv() -> None:
    deriv = fake_terminal(r"C:\Program\terminal64.exe")
    fbs = fake_terminal(r"C:\Program-FBS\terminal64.exe")
    try:
        time.sleep(0.2)
        ps_output = f"{deriv.pid} C:\\Program\\terminal64.exe\n{fbs.pid} C:\\Program-FBS\\terminal64.exe\n"
        result = subprocess.run(
            ["bash", str(ENSURE)],
            cwd=ROOT,
            env={**os.environ, "MCP_PS_OUTPUT": ps_output, "MCP_PORT": "22346"},
            text=True,
            capture_output=True,
            check=False,
        )
        assert f"FBS_PID={fbs.pid}" in result.stdout
        assert f"DERIV_PID={deriv.pid}" in result.stdout
        assert "DERIV_STOP=stopped" in result.stdout
        time.sleep(0.2)
        assert deriv.poll() is not None
        assert fbs.poll() is None
    finally:
        for proc in (deriv, fbs):
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=5)


def test_ensure_does_not_kill_fbs_alone() -> None:
    fbs = fake_terminal(r"C:\Program-FBS\terminal64.exe")
    try:
        time.sleep(0.2)
        result = subprocess.run(
            ["bash", str(ENSURE)],
            cwd=ROOT,
            env={**os.environ, "MCP_PS_OUTPUT": f"{fbs.pid} C:\\Program-FBS\\terminal64.exe\n"},
            text=True,
            capture_output=True,
            check=False,
        )
        assert "DERIV_STOP=not-needed" in result.stdout
        assert fbs.poll() is None
    finally:
        if fbs.poll() is None:
            fbs.kill()
        fbs.wait(timeout=5)

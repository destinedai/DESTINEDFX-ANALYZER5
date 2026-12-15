"""One proven fix for the DERIV loop: the installer runs once, nothing is
deleted, every number is printed, a broken prefix heals by itself, and a
direct package is used after the vendor .exe fails.

These tests run the real shell script against a fake Wine prefix and a fake
wine binary. No Wine, no MT5 and no network are needed, except for one test
that serves a small package from 127.0.0.1.
"""
import http.server
import os
import socket
import socketserver
import subprocess
import threading
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LIGHTNING = REPO / "scripts" / "lightning"

FAKE_WINE = r'''#!/usr/bin/env bash
if [ "${1:-}" = "--version" ]; then echo "wine-11.21 (Staging)"; exit 0; fi
exe=""; winpath=""
for a in "$@"; do
  case "$a" in
    *.exe) exe="$a" ;;
    /path:*) winpath="${a#/path:}" ;;
  esac
done
case "$(basename "${exe:-}")" in
  *setup.exe)
    # Record the name of every installer that really ran: each one may run
    # at most ONCE, ever. A second run of the same file is the old loop.
    [ -n "${FAKE_WINE_RUNS:-}" ] && printf '%s\n' "$(basename "${exe:-}")" >> "$FAKE_WINE_RUNS"
    if [ "${FAKE_WINE_MODE:-noservers}" = "sleep" ]; then sleep 30; exit 0; fi
    rel="${winpath#C:\\}"; rel="${rel//\\//}"
    dir="$WINEPREFIX/drive_c/$rel"
    mkdir -p "$dir/config" "$dir/logs"
    printf 'MZ fake terminal' > "$dir/terminal64.exe"
    if [ "${FAKE_WINE_MODE:-noservers}" != "noservers" ]; then
      printf '%s' "Deriv-Demo" | iconv -f utf-8 -t utf-16le > "$dir/config/servers.dat"
      printf '\0\0' >> "$dir/config/servers.dat"
    fi
    exit 0 ;;
esac
exit 0
'''

FAKE_WINEBOOT = r'''#!/usr/bin/env bash
# Rebuild what wine_prefix_ready asks for, like a real wineboot -u.
for part in drive_c/windows/syswow64 drive_c/windows/system32; do
  mkdir -p "$WINEPREFIX/$part"
  printf 'MZ' > "$WINEPREFIX/$part/kernel32.dll"
done
printf 'MZ' > "$WINEPREFIX/drive_c/windows/system32/rundll32.exe"
printf 'WINE REGISTRY' > "$WINEPREFIX/system.reg"
printf 'staging' > "$WINEPREFIX/.wine-staging"
exit 0
'''

FAKE_DPYINFO = "#!/usr/bin/env bash\nexit 0\n"


def _write(path: Path, text: str, mode: int = 0o644) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


def _servers_dat(labels) -> bytes:
    return b"".join(label.encode("utf-16le") + b"\x00\x00" for label in labels)


def make_repo(tmp_path: Path, *, mode: str = "noservers", broken_prefix: bool = False,
              package_url: str = "http://127.0.0.1:9/no-package.zip", installer: bool = True):
    repo = tmp_path / "repo"
    for name in ("wine_prefix.sh", "wine_net.sh", "mt5_terminal.sh", "mt5_brokers.sh",
                 "setup_broker_mt5.sh"):
        dest = repo / "scripts" / "lightning" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((LIGHTNING / name).read_text())
    (repo / "scripts/lightning/setup_broker_mt5.sh").chmod(0o755)
    (repo / ".data/downloads").mkdir(parents=True)
    (repo / ".data/logs").mkdir(parents=True)

    home = tmp_path / "home"
    prefix = home / ".wine"
    for part in ("drive_c/windows/syswow64", "drive_c/windows/system32"):
        (prefix / part).mkdir(parents=True, exist_ok=True)
        (prefix / part / "kernel32.dll").write_bytes(b"MZ")
    (prefix / "drive_c/windows/system32/rundll32.exe").write_bytes(b"MZ")
    (prefix / "system.reg").write_text("WINE REGISTRY")
    if broken_prefix:
        # The proven Studio state: no syswow64, so wineboot fails c0000135.
        (prefix / "drive_c/windows/syswow64/kernel32.dll").unlink()
        (prefix / "drive_c/windows/syswow64").rmdir()

    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    _write(bin_dir / "wine", FAKE_WINE, 0o755)
    _write(bin_dir / "wineboot", FAKE_WINEBOOT, 0o755)
    _write(bin_dir / "wineserver", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    _write(bin_dir / "xdpyinfo", FAKE_DPYINFO, 0o755)
    # The branded installer is already on disk, so no network is used.
    if installer:
        (repo / ".data/downloads/deriv5setup.exe").write_bytes(b"MZ" + b"\0" * 1_200_000)
    return repo, home, bin_dir, prefix, package_url, mode


def run_setup(repo: Path, home: Path, bin_dir: Path, package_url: str, mode: str,
              runs_file: Path, **extra):
    env = {
        "HOME": str(home),
        "PATH": f"{bin_dir}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":1",
        "MT5_INSTALL_TIMEOUT": "8",
        "MT5_INSTALL_STALL": "4",
        "MT5_DOWNLOAD_TIMEOUT": "20",
        "MT5_DERIV_PACKAGE_URL": package_url,
        # Method 1 must never touch the real CDN in a test.
        "MT5_FULL_INSTALLER_URL": "http://127.0.0.1:9/no-full.exe",
        "MT5_PROBE_TIMEOUT": "2",
        "MT5_OFFLINE": "1",
        "MT5_HOST_PROXY": "0",
        "FAKE_WINE_RUNS": str(runs_file),
        "FAKE_WINE_MODE": mode,
    }
    env.update({k: str(v) for k, v in extra.items()})
    out = subprocess.run(
        ["bash", str(repo / "scripts/lightning/setup_broker_mt5.sh"), "DERIV"],
        env=env, cwd=repo, capture_output=True, text=True, timeout=180,
    )
    return out


def read_log(repo: Path) -> str:
    return (repo / ".data/logs/deriv-mt5-install.log").read_text()


def test_vendor_installer_runs_exactly_once(tmp_path):
    """A terminal with the broker server list is a real install: no retry."""
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="servers")
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    assert out.returncode == 0, out.stdout + out.stderr
    started = runs.read_text().split()
    assert started.count("deriv5setup.exe") == 1, "the vendor .exe was started more than once"
    assert started.count("mt5setup.exe") <= 1, "the full bootstrapper ran more than once"
    assert "PASS: DERIV MT5 installed" in out.stdout
    second = run_setup(repo, home, bin_dir, pkg, mode, runs)
    assert second.returncode == 0, second.stdout + second.stderr
    assert "already installed" in second.stdout
    assert runs.read_text().split().count("deriv5setup.exe") == 1, (
        "the second run started the same installer again: that is the old loop")


def test_stale_fail_marker_does_not_block_a_terminal_without_servers(tmp_path):
    """The Dec 14 marker must not stop the Dec 15 fix."""
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers")
    marker = repo / ".data/downloads/.tried-deriv5setup.exe"
    marker.write_text("2026-12-14T15:59:54Z\n")
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    text = out.stdout + out.stderr
    assert out.returncode == 0, text
    assert "Cleared the stale installer-failed marker" in text
    assert "deriv5setup.exe" in runs.read_text().split()


def test_successful_install_keeps_the_folder_and_the_installer(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers")
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    assert out.returncode == 0, out.stdout + out.stderr
    folder = home / ".wine/drive_c/Program Files/Deriv MT5"
    assert (folder / "terminal64.exe").exists(), "the installed folder is missing"
    assert (repo / ".data/downloads/deriv5setup.exe").exists(), "the installer was deleted"


def test_failure_prints_the_real_numbers(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers", installer=False)
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    text = out.stdout + out.stderr
    assert out.returncode == 1
    assert "deriv5setup.exe" in text
    assert "MB" in text, "no size in MB was printed"
    assert "wine exit code:" in text.lower()
    assert "installer HTTP:" in out.stderr
    assert "installer first bytes:" in out.stderr
    assert "disk:" in out.stderr
    assert "CDN reachable:" in out.stderr
    assert "servers.dat" in text


def test_log_has_one_clear_final_line(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers", installer=False)
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    assert out.returncode == 1
    last = [line for line in read_log(repo).splitlines() if line.strip()][-1]
    assert last.startswith("FAILED BECAUSE "), last
    assert ".data/logs/deriv-mt5-install.log" in last


def test_broken_prefix_is_backed_up_and_rebuilt_in_the_same_run(tmp_path):
    repo, home, bin_dir, prefix, pkg, mode = make_repo(tmp_path, broken_prefix=True)
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    text = out.stdout + out.stderr
    assert "Prefix is not usable" in text
    assert "whoami=" in text
    assert "Backed up the broken prefix" in text
    assert any(home.glob(".wine.broken-*")), "the broken prefix was not kept"
    assert (prefix / "drive_c/windows/syswow64/kernel32.dll").exists(), "the prefix was not rebuilt"


def _free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def test_package_fallback_unzips_and_passes(tmp_path):
    # A real .zip package with the Deriv terminal and its server list.
    package_dir = tmp_path / "pkg"
    inner = package_dir / "Deriv MT5"
    (inner / "config").mkdir(parents=True)
    # Not compressible, so the .zip really is larger than 1 MB.
    (inner / "terminal64.exe").write_bytes(b"MZ" + os.urandom(1_200_000))
    (inner / "config/servers.dat").write_bytes(_servers_dat(["Deriv-Demo", "Deriv-Server"]))
    archive = package_dir / "deriv-mt5.zip"
    with zipfile.ZipFile(archive, "w") as zf:
        for path in inner.rglob("*"):
            zf.write(path, path.relative_to(package_dir))

    port = _free_port()
    handler = lambda *a, **k: http.server.SimpleHTTPRequestHandler(  # noqa: E731
        *a, directory=str(package_dir), **k)
    httpd = socketserver.TCPServer(("127.0.0.1", port), handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        repo, home, bin_dir, _prefix, _pkg, mode = make_repo(
            tmp_path, mode="noservers", installer=False,
            package_url=f"http://127.0.0.1:{port}/deriv-mt5.zip")
        runs = tmp_path / "runs.txt"
        out = run_setup(repo, home, bin_dir,
                        f"http://127.0.0.1:{port}/deriv-mt5.zip", mode, runs,
                        MT5_OFFLINE="0",
                        MT5_INSTALLER_URL="http://127.0.0.1:9/no-branded.exe")
        text = out.stdout + out.stderr
        assert out.returncode == 0, text
        assert "Fallback: direct terminal package" in out.stdout
        assert "Unpacked the package" in out.stdout
        assert "PASS: DERIV MT5 installed" in out.stdout
        assert "Deriv-Demo" in out.stdout
        # The direct package is used, so no installer .exe is started at all.
        assert not runs.exists() or "deriv5setup.exe" not in runs.read_text()
        assert read_log(repo).splitlines()[-1].startswith("MT5 INSTALLED - DERIV")
    finally:
        httpd.shutdown()
        httpd.server_close()

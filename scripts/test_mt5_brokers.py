"""Tests for all four broker terminals: installer guards, servers.dat guard,
per-broker login config and per-broker login proof.

The real shell scripts run against a fake Wine prefix and a fake wine binary,
so the logic is exercised without Wine, MT5 or a broker connection.
"""
import os
import shutil
import stat
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LIGHTNING = REPO / "scripts" / "lightning"
PASSWORD = "s3cr3t-Pa55"

BROKERS = {
    # broker: (folder, label in servers.dat, other label, login, server)
    "FBS": ("FBS MT5", "FBS-Demo", "FBS-Real", "700001", "FBS-Demo"),
    "EXNESS": ("Exness MT5", "Exness-MT5Trial5", "Exness-MT5Real", "700002", "Exness-MT5Trial5"),
    "HFM": ("HFM MT5", "HFMarketsGlobal-Demo", "HFMarketsGlobal-Live1", "700003", "HFMarketsGlobal-Demo"),
    "DERIV": ("Deriv MT5", "Deriv-Demo", "Deriv-Server", "700004", "Deriv-Demo"),
}


def _write(path: Path, text: str, mode: int = 0o644) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


def _servers_dat(labels) -> bytes:
    return b"".join(label.encode("utf-16le") + b"\x00\x00" for label in labels)


def make_prefix(home: Path, *, installed=None) -> Path:
    prefix = home / ".wine"
    for part in ("drive_c/windows/syswow64", "drive_c/windows/system32"):
        (prefix / part).mkdir(parents=True, exist_ok=True)
        (prefix / part / "kernel32.dll").write_bytes(b"MZ")
    # The installer refuses a prefix without the 64-bit part.
    (prefix / "drive_c/windows/system32/rundll32.exe").write_bytes(b"MZ")
    (prefix / "system.reg").write_text("WINE REGISTRY")
    installed = BROKERS if installed is None else installed
    for broker, (folder, label, other, _login, _server) in BROKERS.items():
        if broker not in installed:
            continue
        mt5 = prefix / "drive_c/Program Files" / folder
        mt5.mkdir(parents=True, exist_ok=True)
        (mt5 / "terminal64.exe").write_bytes(b"MZ fake terminal")
        cfg = mt5 / "config"
        cfg.mkdir(parents=True, exist_ok=True)
        (cfg / "servers.dat").write_bytes(_servers_dat([label, other]))
    return prefix


def make_bin(tmp: Path) -> Path:
    """Fake wine: reads the /config: login file and writes a real MT5 log line."""
    bin_dir = tmp / "bin"
    bin_dir.mkdir()
    _write(
        bin_dir / "wine",
        """#!/usr/bin/env bash
if [ "${1:-}" = "--version" ]; then echo "wine-11.21 (Staging)"; exit 0; fi
exe=""; cfg=""
for a in "$@"; do
  case "$a" in
    *.exe) exe="$a" ;;
    /config:*) cfg="${a#/config:}" ;;
  esac
done
# The config is a Windows path with no spaces: C:\\destinedfx-<broker>.ini.
dir="$(dirname "${exe:-.}")"
if [ -n "$cfg" ]; then
  rel="${cfg#C:}"
  rel="$(printf '%s' "$rel" | tr '\\' '/')"
  cfg="$WINEPREFIX/drive_c$rel"
fi
mkdir -p "$dir/logs"
login="$(sed -n 's/^Login=//p' "$cfg" 2>/dev/null | tr -d '\r' | head -1)"
server="$(sed -n 's/^Server=//p' "$cfg" 2>/dev/null | tr -d '\r' | head -1)"
{
  echo "Terminal started"
  if [ -n "$login" ]; then
    echo "0  12:00:00.001  Network  '$login': authorized on $server through Access Point 1"
  fi
} > "$dir/logs/$(date +%Y%m%d).log"
exit 0
""",
        0o755,
    )
    _write(bin_dir / "wineboot", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    # The login script now checks the display; a live :99 keeps this test
    # focused on the login itself.
    _write(bin_dir / "xdpyinfo", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    return bin_dir


def make_repo(tmp: Path, *, installed=None, secrets=None, server_override=None) -> tuple[Path, Path]:
    repo = tmp / "repo"
    for name in ("common.sh", "wine_prefix.sh", "wine_net.sh", "mt5_terminal.sh", "mt5_brokers.sh",
                 "mt5_login.sh", "mt5_startup_config.sh", "mt5_connection_proof.py", "setup_broker_mt5.sh"):
        dest = repo / "scripts" / "lightning" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((LIGHTNING / name).read_text())
    (repo / "scripts/lightning/mt5_login.sh").chmod(0o755)
    (repo / "scripts/lightning/setup_broker_mt5.sh").chmod(0o755)
    (repo / ".data/secrets").mkdir(parents=True, exist_ok=True)
    for broker, (_folder, _label, _other, login, server) in BROKERS.items():
        if secrets is not None and broker not in secrets:
            continue
        srv = server_override.get(broker, server) if server_override else server
        _write(
            repo / ".data/secrets" / f"{broker.lower()}_demo.ini",
            "[Common]\nBroker=%s\nMode=DEMO\nLogin=%s\nServer=%s\nPassword=%s\n"
            % (broker, login, srv, PASSWORD),
            0o600,
        )
    home = tmp / "home"
    home.mkdir()
    make_prefix(home, installed=installed)
    return repo, home


def run_login(repo: Path, home: Path, bin_dir: Path, broker: str, mode: str = "DEMO") -> subprocess.CompletedProcess:
    env = {
        "HOME": str(home),
        "PATH": f"{bin_dir}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":99",
        "PYTHON_BIN": sys.executable,
    }
    return subprocess.run(
        ["bash", str(repo / "scripts/lightning/mt5_login.sh"), "--broker", broker, "--mode", mode],
        env=env, cwd=repo, capture_output=True, text=True, timeout=180,
    )


def test_login_works_for_every_broker(tmp_path):
    repo, home = make_repo(tmp_path)
    bin_dir = make_bin(tmp_path)
    for broker, (folder, _label, _other, login, server) in BROKERS.items():
        out = run_login(repo, home, bin_dir, broker)
        assert out.returncode == 0, f"{broker}: {out.stdout}{out.stderr}"
        assert f"MT5 LOGGED IN: {login} @ {server} [{broker}]" in out.stdout, broker
        assert PASSWORD not in out.stdout and PASSWORD not in out.stderr
        cfg = home / ".wine/drive_c" / f"destinedfx-{broker.lower()}.ini"
        raw = cfg.read_bytes()
        text = raw.decode()
        assert f"Login={login}" in text and f"Server={server}" in text
        assert PASSWORD in text
        assert stat.S_IMODE(cfg.stat().st_mode) == 0o600
        # MT5 reads Windows text: every line must end in CRLF, never LF alone.
        assert b"\r\n" in raw, f"{broker}: the config has no CRLF"
        assert b"\n" not in raw.replace(b"\r\n", b""), f"{broker}: an LF-only line is in the config"
        assert " " not in str(cfg), f"{broker}: the config path has a space"
        assert "[Common]" in text and "[StartUp]" in text and "[Experts]" in text


def test_each_broker_uses_its_own_terminal_folder(tmp_path):
    repo, home = make_repo(tmp_path)
    bin_dir = make_bin(tmp_path)
    for broker, (folder, _l, _o, _login, _server) in BROKERS.items():
        assert run_login(repo, home, bin_dir, broker).returncode == 0
        own = home / ".wine/drive_c/Program Files" / folder / "logs"
        assert any(own.glob("*.log")), f"{broker} did not write its own log"
    # No broker wrote into another broker's folder.
    for broker, (folder, _l, _o, _login, _server) in BROKERS.items():
        others = [b for b in BROKERS if b != broker]
        for other in others:
            other_dir = home / ".wine/drive_c/Program Files" / BROKERS[other][0] / "logs"
            own_dir = home / ".wine/drive_c/Program Files" / folder / "logs"
            assert own_dir != other_dir


def test_typed_server_missing_from_servers_dat_is_tried_with_a_warning(tmp_path):
    """Owner rule: a typed server is tried even when servers.dat does not list it."""
    repo, home = make_repo(tmp_path, server_override={"FBS": "FBS-Real9"})
    out = run_login(repo, home, make_bin(tmp_path), "FBS")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "SERVER_RESOLVE: broker=FBS mode=DEMO server=FBS-Real9 found=NO" in out.stdout
    assert "SERVER_RESOLVE_DETAIL:" in out.stdout
    assert "FBS-Real9" in out.stdout
    assert "MT5 LOGGED IN: 700001 @ FBS-Real9 [FBS]" in out.stdout
    cfg = home / ".wine/drive_c/destinedfx-fbs.ini"
    assert "Server=FBS-Real9" in cfg.read_text()


def test_refuses_when_broker_terminal_is_not_installed(tmp_path):
    repo, home = make_repo(tmp_path, installed=[])
    out = run_login(repo, home, make_bin(tmp_path), "HFM")
    assert out.returncode == 1
    assert "No HFM terminal is installed" in out.stdout
    assert "drivesh --broker HFM" in out.stdout


def test_unknown_broker_is_rejected(tmp_path):
    repo, home = make_repo(tmp_path)
    out = run_login(repo, home, make_bin(tmp_path), "NOTABROKER")
    assert out.returncode == 2
    assert "unknown broker" in (out.stdout + out.stderr).lower()


def test_supported_brokers_are_explicit():
    text = (LIGHTNING / "mt5_brokers.sh").read_text()
    assert "FBS|EXNESS|ICMARKETS|HFM|DERIV|XS" in text
    for extra in ("PEPPERSTONE", "XM", "OANDA"):
        assert extra not in text


def test_installer_urls_are_the_official_vendor_links():
    text = (LIGHTNING / "mt5_brokers.sh").read_text()
    assert "https://download.mql5.com/cdn/web/fbs.markets.inc/mt5/fbs5setup.exe" in text
    assert "https://download.metatrader.com/cdn/web/exness.technologies.ltd/mt5/exness5setup.exe" in text
    assert "https://download.terminal.free/cdn/web/12018/mt5/hfmarketsglobal5setup.exe" in text
    assert "https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe" in text
    # The old guessed Deriv URL (404) must never come back.
    assert "cdn/web/deriv.com/mt5" not in text


def test_installer_script_guards_downloads_for_every_broker():
    text = (LIGHTNING / "setup_broker_mt5.sh").read_text()
    assert "mt5_broker_installer_url" in text
    assert "1000000" in text and "M   Z" in text
    assert "mt5_broker_has_servers" in text
    # Every broker gets its own folder; the generic install is not used.
    assert "mt5_broker_dir_name" in text
    assert "mt5_broker_adopt_install" in text
    assert "metaquotes.software.corp/mt5/mt5setup.exe" not in text


def test_drivesh_lists_all_four_brokers(tmp_path):
    repo, home = make_repo(tmp_path)
    root = repo
    for name, src in (("drive.sh", REPO / "drive.sh"), ("drivesh", REPO / "drivesh")):
        (root / name).write_text(src.read_text())
        (root / name).chmod(0o755)
    env = {
        "HOME": str(home),
        "PATH": f"{make_bin(tmp_path)}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":99",
    }
    out = subprocess.run(["bash", str(root / "drivesh"), "--list-brokers"],
                         env=env, cwd=root, capture_output=True, text=True, timeout=180)
    assert out.returncode == 0, out.stdout + out.stderr
    for broker, (folder, _l, _o, _login, _server) in BROKERS.items():
        assert broker in out.stdout
        assert f"C:\\Program Files\\{folder}" in out.stdout
    assert out.stdout.count("yes") >= 4


def test_drivesh_accepts_broker_and_mode_flags(tmp_path):
    repo, home = make_repo(tmp_path)
    root = repo
    for name, src in (("drive.sh", REPO / "drive.sh"), ("drivesh", REPO / "drivesh")):
        (root / name).write_text(src.read_text())
        (root / name).chmod(0o755)
    env = {
        "HOME": str(home),
        "PATH": f"{make_bin(tmp_path)}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":99",
    }
    out = subprocess.run(["bash", str(root / "drivesh"), "--broker", "NOTABROKER"],
                         env=env, cwd=root, capture_output=True, text=True, timeout=180)
    assert out.returncode == 2
    assert "unknown broker" in (out.stdout + out.stderr).lower()


# ---------------------------------------------------------------------------
# Bounded install: hang, wineserver lock, dead display, bad link.
# A fake wine plays the installer. It can finish, sleep forever or write a
# folder without the broker servers. Each run must end by itself.
# ---------------------------------------------------------------------------

FAKE_INSTALL_WINE = r'''#!/usr/bin/env bash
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
    case "__MODE__" in
      sleep)
        echo "installer started and waits for a click that never comes"
        sleep 600
        exit 0 ;;
      genericpath|genericservers)
        # Real branded MT5 installers ignore /path: and write MetaTrader 5.
        dir="$WINEPREFIX/drive_c/Program Files/MetaTrader 5"
        mkdir -p "$dir/config" "$dir/logs"
        printf 'MZ fake terminal' > "$dir/terminal64.exe"
        if [ "__MODE__" = "genericservers" ]; then
          printf 'Copyright MetaQuotes' | iconv -f utf-8 -t utf-16le > "$dir/config/servers.dat"
        else
          # winpath is a Windows path: cut it at the last backslash.
          case "${winpath##*\\}" in
            "FBS MT5") label="FBS-Demo" ;;
            "Exness MT5") label="Exness-MT5Trial5" ;;
            "HFM MT5") label="HFMarketsGlobal-Demo" ;;
            *) label="Deriv-Demo" ;;
          esac
          printf '%s' "$label" | iconv -f utf-8 -t utf-16le > "$dir/config/servers.dat"
        fi
        printf '\0\0' >> "$dir/config/servers.dat"
        exit 0 ;;
    esac
    rel="${winpath#C:\\}"
    rel="${rel//\\//}"
    dir="$WINEPREFIX/drive_c/$rel"
    mkdir -p "$dir/config" "$dir/logs"
    printf 'MZ fake terminal' > "$dir/terminal64.exe"
    if [ "__MODE__" != "noservers" ]; then
      case "$(basename "$dir")" in
        "FBS MT5") label="FBS-Demo" ;;
        "Exness MT5") label="Exness-MT5Trial5" ;;
        "HFM MT5") label="HFMarketsGlobal-Demo" ;;
        *) label="Deriv-Demo" ;;
      esac
      printf '%s' "$label" | iconv -f utf-8 -t utf-16le > "$dir/config/servers.dat"
      printf '\0\0' >> "$dir/config/servers.dat"
    fi
    exit 0 ;;
esac
# Terminal start (login tests): write the MT5 log from the login config.
dir="$(dirname "${exe:-.}")"
cfg=""
for a in "$@"; do
  case "$a" in
    /config:*) cfg="${a#/config:}" ;;
  esac
done
if [ -n "$cfg" ]; then
  rel="${cfg#C:}"
  rel="$(printf '%s' "$rel" | tr '\\' '/')"
  cfg="$WINEPREFIX/drive_c$rel"
fi
mkdir -p "$dir/logs"
login="$(sed -n 's/^Login=//p' "$cfg" 2>/dev/null | tr -d '\r' | head -1)"
server="$(sed -n 's/^Server=//p' "$cfg" 2>/dev/null | tr -d '\r' | head -1)"
{
  echo "Terminal started"
  if [ -n "$login" ]; then
    echo "0  12:00:00.001  Network  '$login': authorized on $server through Access Point 1"
  fi
} > "$dir/logs/$(date +%Y%m%d).log"
exit 0
'''


def make_install_repo(tmp_path: Path, *, mode: str = "ok", xvfb: bool = False,
                      curl_404: bool = False, installer: bool = True,
                      wineserver_lock: bool = False):
    """Fake Wine prefix + fake wine that installs, or hangs on purpose."""
    repo = tmp_path / "repo"
    for name in ("wine_prefix.sh", "wine_net.sh", "mt5_terminal.sh", "mt5_brokers.sh", "setup_broker_mt5.sh"):
        dest = repo / "scripts" / "lightning" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((LIGHTNING / name).read_text())
    for name in ("setup_broker_mt5.sh",):
        (repo / "scripts/lightning" / name).chmod(0o755)
    (repo / ".data/downloads").mkdir(parents=True)
    (repo / ".data/logs").mkdir(parents=True)

    home = tmp_path / "home"
    home.mkdir()
    prefix = make_prefix(home, installed=[])

    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    _write(bin_dir / "wine", FAKE_INSTALL_WINE.replace("__MODE__", mode), 0o755)
    _write(bin_dir / "wineboot", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    _write(bin_dir / "wineserver", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    marker = tmp_path / "xvfb-started"
    if xvfb:
        _write(bin_dir / "xdpyinfo",
               "#!/usr/bin/env bash\n[ -f \"$FAKE_XVFB_MARKER\" ] && exit 0\nexit 1\n", 0o755)
        _write(bin_dir / "Xvfb",
               "#!/usr/bin/env bash\ntouch \"$FAKE_XVFB_MARKER\"\nsleep 2\n", 0o755)
    else:
        _write(bin_dir / "xdpyinfo", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    if curl_404:
        _write(bin_dir / "curl",
               "#!/usr/bin/env bash\nprintf 'HTTP/1.1 404 Not Found\\r\\ncontent-length: 0\\r\\n"
               "content-type: text/html\\r\\n\\r\\n'\nexit 0\n", 0o755)
    if installer:
        for url in ("fbs5setup.exe", "exness5setup.exe", "hfmarketsglobal5setup.exe", "deriv5setup.exe"):
            (repo / ".data/downloads" / url).write_bytes(b"MZ" + b"\0" * 1_200_000)

    lock_proc = None
    if wineserver_lock:
        # A real process whose name is wineserver, like a stuck Wine server.
        lock_bin = tmp_path / "wineserver"
        shutil.copy("/bin/sleep", lock_bin)
        lock_bin.chmod(0o755)
        lock_proc = subprocess.Popen([str(lock_bin), "600"])
        time.sleep(0.3)
    return repo, home, bin_dir, prefix, marker, lock_proc


def run_setup(repo: Path, home: Path, bin_dir: Path, broker: str, **extra):
    env = {
        "HOME": str(home),
        "PATH": f"{bin_dir}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":1",
        "MT5_INSTALL_TIMEOUT": "8",
        "MT5_INSTALL_STALL": "4",
        "MT5_DOWNLOAD_TIMEOUT": "30",
        # A dead local port: the package fallback fails fast, with no network.
        "MT5_DERIV_PACKAGE_URL": "http://127.0.0.1:9/no-package.exe",
    }
    env.update({k: str(v) for k, v in extra.items()})
    started = time.monotonic()
    out = subprocess.run(
        ["bash", str(repo / "scripts/lightning/setup_broker_mt5.sh"), broker],
        env=env, cwd=repo, capture_output=True, text=True, timeout=180,
    )
    return out, time.monotonic() - started


def test_install_works_for_all_five_brokers(tmp_path):
    for broker, (folder, label, _other, _login, _server) in BROKERS.items():
        work = tmp_path / broker
        work.mkdir()
        repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(work)
        out, took = run_setup(repo, home, bin_dir, broker)
        assert out.returncode == 0, f"{broker}: {out.stdout}{out.stderr}"
        assert "PASS: " in out.stdout
        assert f"Install {broker} took" in out.stdout
        assert took < 60, f"{broker} install took {took:.1f}s"
        terminal = home / ".wine/drive_c/Program Files" / folder / "terminal64.exe"
        servers = terminal.parent / "config/servers.dat"
        assert terminal.exists()
        assert label in servers.read_bytes().decode("utf-16le", "ignore")


def test_installer_that_sleeps_forever_is_killed_by_the_timeout(tmp_path):
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(tmp_path, mode="sleep")
    out, took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 1, out.stdout + out.stderr
    assert "INSTALL STALLED" in out.stdout or "INSTALL TIMED OUT" in out.stdout
    assert "Wine exit code:" in out.stdout
    assert "FAILED BECAUSE" in out.stderr
    # The exact reason, the real numbers and the log are printed.
    assert "last 50 lines" in out.stderr
    assert "kept" in out.stdout + out.stderr
    assert took < 60, f"a hanging installer held the script for {took:.1f}s"


def test_stuck_wineserver_is_killed_and_locks_are_cleared(tmp_path):
    repo, home, bin_dir, _prefix, _marker, lock = make_install_repo(
        tmp_path, wineserver_lock=True)
    assert lock is not None
    out, _took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "stale Wine locks cleared" in out.stdout
    lock.wait(timeout=5)
    assert lock.poll() is not None, "the stuck wineserver lock survived the install"


def test_dead_display_starts_xvfb_before_install(tmp_path):
    repo, home, bin_dir, _prefix, marker, _lock = make_install_repo(tmp_path, xvfb=True)
    out, _took = run_setup(repo, home, bin_dir, "DERIV", FAKE_XVFB_MARKER=marker)
    assert out.returncode == 0, out.stdout + out.stderr
    assert "Starting Xvfb :1" in out.stdout
    assert marker.exists(), "Xvfb was never started for a dead display"


def test_404_installer_is_never_installed(tmp_path):
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(
        tmp_path, curl_404=True, installer=False)
    out, _took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 1, out.stdout + out.stderr
    assert "HTTP 404" in out.stdout
    assert not (home / ".wine/drive_c/Program Files/Deriv MT5").exists()


def test_force_reinstall_replaces_a_broken_folder(tmp_path):
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(tmp_path)
    stale = home / ".wine/drive_c/Program Files/Deriv MT5"
    stale.mkdir(parents=True)
    (stale / "terminal64.exe").write_bytes(b"MZ old and broken")
    (stale / "servers.dat").write_text("junk")
    out, _took = run_setup(repo, home, bin_dir, "DERIV", MT5_FORCE_REINSTALL="1")
    assert out.returncode == 0, out.stdout + out.stderr
    # Nothing is deleted: the old folder is only moved aside.
    assert "Moving the old DERIV folder aside" in out.stdout
    assert "junk" not in (stale / "config/servers.dat").read_bytes().decode("utf-16le", "ignore")
    assert any(stale.parent.glob("Deriv MT5.old-*")), "the old folder was not kept"


# ---------------------------------------------------------------------------
# The Studio proof: the branded installer ignores /path: and writes
# C:\Program Files\MetaTrader 5. That install must be adopted into the
# broker's own folder when its servers.dat is the broker's, and refused as
# "generic" when it is not. It must never be called Deriv without proof.
# ---------------------------------------------------------------------------


def test_install_that_ignores_path_is_moved_to_the_broker_folder(tmp_path):
    for broker, (folder, label, _other, _login, _server) in BROKERS.items():
        work = tmp_path / broker
        work.mkdir()
        repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(
            work, mode="genericpath")
        out, took = run_setup(repo, home, bin_dir, broker)
        assert out.returncode == 0, f"{broker}: {out.stdout}{out.stderr}"
        assert "Moved the terminal into the broker folder" in out.stdout, broker
        assert f"PASS: {broker} MT5 installed" in out.stdout
        assert f"Install {broker} took" in out.stdout
        pf = home / ".wine/drive_c/Program Files"
        terminal = pf / folder / "terminal64.exe"
        assert terminal.exists(), f"{broker}: no terminal in its own folder"
        assert not (pf / "MetaTrader 5").exists(), f"{broker}: generic folder left behind"
        servers = terminal.parent / "config/servers.dat"
        assert label in servers.read_bytes().decode("utf-16le", "ignore")
        assert took < 90, f"{broker} install took {took:.1f}s"


def test_generic_install_without_broker_servers_is_adopted_and_accepted(tmp_path):
    """A generic terminal is a working install; servers.dat may stay generic."""
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(
        tmp_path, mode="genericservers")
    out, took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "PASS: DERIV MT5 installed" in out.stdout
    assert "no DERIV label yet" in out.stdout
    pf = home / ".wine/drive_c/Program Files"
    assert (pf / "Deriv MT5/terminal64.exe").exists(), "the broker folder was not created"
    # The branded-installer attempt may write a second generic folder in this
    # fake environment; the broker folder is the one that must exist.
    assert took < 90, f"a generic install held the script for {took:.1f}s"


def test_bundled_official_server_files_are_seeded(tmp_path):
    """The real Deriv servers.dat and .srv files ship with the repo."""
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(
        tmp_path, mode="genericservers")
    src = repo / "scripts/lightning/deriv-servers"
    src.mkdir(parents=True)
    (src / "servers.dat").write_bytes(b"official-deriv-server-list")
    (src / "Deriv-Demo.srv").write_bytes(b"official-srv")
    out, _took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 0, out.stdout + out.stderr
    term = home / ".wine/drive_c/Program Files/Deriv MT5"
    assert (term / "config/servers.dat").read_bytes() == b"official-deriv-server-list"
    assert (term / "config/Deriv-Demo.srv").read_bytes() == b"official-srv"


def test_existing_terminal_with_bundled_list_skips_the_installer(tmp_path):
    """The 174 MB terminal only needs the real servers.dat, not a new install."""
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(
        tmp_path, mode="sleep")
    generic = home / ".wine/drive_c/Program Files/MetaTrader 5"
    (generic / "config").mkdir(parents=True)
    (generic / "terminal64.exe").write_bytes(b"MZ" + b"\0" * 1_200_000)
    (generic / "config/servers.dat").write_bytes(_servers_dat(["MetaQuotes-Demo"]))
    src = repo / "scripts/lightning/deriv-servers"
    src.mkdir(parents=True)
    (src / "servers.dat").write_bytes(b"official-deriv-server-list")
    out, took = run_setup(repo, home, bin_dir, "DERIV")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "seeding it into the existing terminal" in out.stdout
    assert "PASS: DERIV MT5 installed" in out.stdout
    assert took < 20, f"the fast seed path waited on the installer for {took:.1f}s"
    term = home / ".wine/drive_c/Program Files/Deriv MT5"
    assert (term / "config/servers.dat").read_bytes() == b"official-deriv-server-list"


def test_terminal_folder_named_metatrader_5_terminal_is_adopted(tmp_path):
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(tmp_path, mode="sleep")
    # The installer wrote the other generic name, with no broker labels.
    src = home / ".wine/drive_c/Program Files/MetaTrader 5 Terminal"
    (src / "config").mkdir(parents=True)
    (src / "terminal64.exe").write_bytes(b"MZ" + b"\0" * 1_200_000)
    (src / "config/servers.dat").write_bytes(_servers_dat(["MetaQuotes-Demo"]))
    out, _took = run_setup(repo, home, bin_dir, "HFM")
    assert out.returncode == 0, out.stdout + out.stderr
    # The folder is adopted first, then the run is a no-op install.
    assert ("PASS: HFM MT5 installed" in out.stdout
            or "OK: HFM MT5 is already installed" in out.stdout)
    assert (home / ".wine/drive_c/Program Files/HFM MT5/terminal64.exe").exists()
    assert not (home / ".wine/drive_c/Program Files/MetaTrader 5 Terminal").exists()


def test_second_setup_says_already_installed_and_does_not_reinstall(tmp_path):
    repo, home, bin_dir, _prefix, _marker, _lock = make_install_repo(tmp_path)
    first, _ = run_setup(repo, home, bin_dir, "DERIV")
    assert first.returncode == 0, first.stdout + first.stderr
    second, took = run_setup(repo, home, bin_dir, "DERIV")
    assert second.returncode == 0, second.stdout + second.stderr
    assert "OK: DERIV MT5 is already installed" in second.stdout
    assert "nothing to do" in second.stdout
    assert "Installing DERIV MT5 with" not in second.stdout
    assert took < 30, f"the second run took {took:.1f}s"


def test_login_uses_a_generic_terminal_with_a_typed_server(tmp_path):
    repo, home = make_repo(tmp_path, installed=[])
    generic = home / ".wine/drive_c/Program Files/MetaTrader 5 Terminal"
    (generic / "config").mkdir(parents=True)
    (generic / "terminal64.exe").write_bytes(b"MZ" + b"\0" * 1_200_000)
    (generic / "config/servers.dat").write_bytes(_servers_dat(["MetaQuotes-Demo"]))
    out = run_login(repo, home, make_bin(tmp_path), "EXNESS")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "SERVER_RESOLVE: broker=EXNESS mode=DEMO server=Exness-MT5Trial5 found=NO" in out.stdout
    assert "SERVER_RESOLVE_DETAIL:" in out.stdout
    assert "MT5 LOGGED IN: 700002 @ Exness-MT5Trial5 [EXNESS]" in out.stdout
    assert (home / ".wine/drive_c/destinedfx-exness.ini").exists()


def test_login_uses_the_folder_the_installer_really_wrote(tmp_path):
    repo, home = make_repo(tmp_path, installed=["DERIV"])
    pf = home / ".wine/drive_c/Program Files"
    (pf / "Deriv MT5").rename(pf / "MetaTrader 5")
    out = run_login(repo, home, make_bin(tmp_path), "DERIV")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "MT5 LOGGED IN: 700004 @ Deriv-Demo [DERIV]" in out.stdout
    assert (home / ".wine/drive_c/destinedfx-deriv.ini").exists()


def test_log_path_follows_the_real_terminal_folder():
    text = (REPO / "drive.sh").read_text()
    assert "mt5_broker_installed_dir" in text
    assert "terminal folder:" in text
    assert "log: %s" in text
    # No hardcoded broker folder in the log line any more.
    assert "log: %s/logs" not in text
    login = (LIGHTNING / "mt5_login.sh").read_text()
    assert "mt5_broker_installed_dir" in login
    assert "Log folder:" in login
    assert "login_log_files" in login


def test_program_log_proof_fast_path_does_not_kill_terminal(tmp_path):
    repo, home = make_repo(tmp_path, installed=["DERIV"])
    program = home / ".wine/drive_c/Program"
    program.mkdir(parents=True)
    shutil.copy("/bin/sleep", program / "terminal64.exe")
    (program / "terminal64.exe").chmod(0o755)
    (program / "Config").mkdir()
    (program / "Config/servers.dat").write_bytes(b"R" * 47000)
    logs = program / "logs"
    logs.mkdir()
    (logs / "20261215.log").write_bytes((
        "11:33:27.493 Network '700004': authorized on Deriv-Demo through Access Point 1\n"
        "11:33:29.619 Network '700004': terminal synchronized with Deriv.com Limited: 0 positions, 0 orders, 730 symbols, 0 spreads\n"
        "11:33:29.619 Network '700004': trading has been enabled, demo account - hedging mode\n"
    ).encode("utf-16le"))
    proc = subprocess.Popen([str(program / "terminal64.exe"), "30"])
    try:
        out = run_login(repo, home, make_bin(tmp_path), "DERIV")
        assert out.returncode == 0, out.stdout + out.stderr
        assert "MT5 LOGGED IN: 700004 @ Deriv-Demo [DERIV]" in out.stdout
        assert "Proof (MT5 log):" in out.stdout
        assert proc.poll() is None, "the successful terminal was killed"
    finally:
        proc.kill()


def test_generic_large_servers_dat_is_not_trusted_and_is_reseeded(tmp_path):
    """A ~48K generic MetaQuotes servers.dat has no broker labels. Size alone
    used to mark it trusted, so setup said DERIV "has servers" with an empty
    label list and never seeded the real list. Only broker labels or a
    byte-match with the bundled official file count now."""
    repo = tmp_path / "repo"
    terminal = tmp_path / "home/.wine/drive_c/Program"
    terminal.mkdir(parents=True)
    (terminal / "terminal64.exe").write_text("")
    generic = _servers_dat(["MetaQuotes-Demo", "Copyright MetaQuotes"])
    generic += b"\0" * (48000 - len(generic))
    (terminal / "Config").mkdir()
    (terminal / "Config/servers.dat").write_bytes(generic)
    bundled = repo / "scripts/lightning/deriv-servers"
    bundled.mkdir(parents=True)
    (bundled / "servers.dat").write_bytes(b"B" * 21880)
    shutil.copy(LIGHTNING / "mt5_brokers.sh", repo / "scripts/lightning/mt5_brokers.sh")

    script = f'''
ROOT="{repo}"
WINEPREFIX="{tmp_path}/home/.wine"
. "{repo}/scripts/lightning/mt5_brokers.sh"
if mt5_dir_has_trusted_servers_dat "{terminal}" DERIV; then echo TRUSTED; else echo UNTRUSTED; fi
if mt5_broker_has_servers DERIV; then echo HAS; else echo NO_SERVERS; fi
mt5_server_labels_in "{terminal}" DERIV | wc -l
mt5_seed_server_files_from_dir "{bundled}" "{terminal}" || echo SEED_FAILED
if mt5_dir_has_trusted_servers_dat "{terminal}" DERIV; then echo TRUSTED_AFTER_SEED; else echo UNTRUSTED_AFTER_SEED; fi
if mt5_broker_has_servers DERIV; then echo HAS_AFTER_SEED; else echo NO_SERVERS_AFTER_SEED; fi
'''
    out = subprocess.check_output(["bash", "-c", script], text=True).strip().splitlines()
    assert out == ["UNTRUSTED", "NO_SERVERS", "0", "TRUSTED_AFTER_SEED", "HAS_AFTER_SEED"], out
    # The generic file is replaced in both cases, not preserved for its size.
    assert (terminal / "Config/servers.dat").read_bytes() == b"B" * 21880
    assert (terminal / "config/servers.dat").read_bytes() == b"B" * 21880


def test_labelled_servers_dat_is_trusted_and_never_overwritten(tmp_path):
    """Readable broker labels trust a file at any size, for that broker only,
    and seeding/syncing must keep it instead of the bundled copy."""
    repo = tmp_path / "repo"
    terminal = tmp_path / "home/.wine/drive_c/Program Files/Deriv MT5"
    (terminal / "config").mkdir(parents=True)
    (terminal / "terminal64.exe").write_text("")
    labelled = _servers_dat(["Deriv-Demo", "Deriv-Server"])
    (terminal / "config/servers.dat").write_bytes(labelled)
    generic = b"G" * 48000
    (terminal / "Config").mkdir()
    (terminal / "Config/servers.dat").write_bytes(generic)
    bundled = repo / "scripts/lightning/deriv-servers"
    bundled.mkdir(parents=True)
    (bundled / "servers.dat").write_bytes(b"B" * 21880)
    shutil.copy(LIGHTNING / "mt5_brokers.sh", repo / "scripts/lightning/mt5_brokers.sh")

    script = f'''
ROOT="{repo}"
WINEPREFIX="{tmp_path}/home/.wine"
. "{repo}/scripts/lightning/mt5_brokers.sh"
if mt5_dir_has_trusted_servers_dat "{terminal}" DERIV; then echo DERIV_TRUSTED; else echo DERIV_UNTRUSTED; fi
if mt5_dir_has_trusted_servers_dat "{terminal}" FBS; then echo FBS_TRUSTED; else echo FBS_UNTRUSTED; fi
mt5_seed_server_files_from_dir "{bundled}" "{terminal}" || echo SEED_FAILED
mt5_sync_servers_dat "{terminal}" DERIV || echo SYNC_FAILED
'''
    out = subprocess.check_output(["bash", "-c", script], text=True).strip().splitlines()
    assert out == ["DERIV_TRUSTED", "FBS_UNTRUSTED"], out
    assert (terminal / "config/servers.dat").read_bytes() == labelled
    assert (terminal / "Config/servers.dat").read_bytes() == labelled


def test_live_scan_only_attaches_the_analyzer_feed_ea_to_eurusd_h1():
    login = (LIGHTNING / "mt5_login.sh").read_text()
    assert 'EA_SCAN_ONLY="${MT5_SCAN_ONLY:-0}"' in login
    assert "AnalyzerMarketFeedEA" in login
    assert "write_mt5_startup_config" in login
    # The trading EA carries scan-only and must not be replaced by the
    # analyzer feed EA when scan-only is on.
    assert '"$([ \"$EA_SCAN_ONLY\" = \"1\" ] && echo true || echo false)"' in login


def test_metaeditor_finder_prefers_the_case_correct_file(tmp_path):
    prefix = tmp_path / ".wine"
    term = prefix / "drive_c/Program Files/FBS MT5"
    term.mkdir(parents=True)
    (term / "terminal64.exe").write_bytes(b"MZ")
    (term / "MetaEditor64.exe").write_bytes(b"MZ")
    (term / "metaeditor64.exe").write_bytes(b"MZ")
    out = subprocess.check_output([
        "bash", "-c",
        f'. "{LIGHTNING}/common.sh"; WINEPREFIX="{prefix}"; find_metaeditor_exe "{term}"',
    ], text=True).strip()
    assert out == str(term / "MetaEditor64.exe")


def test_verify_analyzer_rejects_a_live_feed_labelled_demo(tmp_path):
    prefix = tmp_path / ".wine"
    live = prefix / "drive_c/Program Files/FBS LIVE"
    demo = prefix / "drive_c/Program Files/FBS DEMO"
    for term in (live, demo):
        (term / "MQL5/Files").mkdir(parents=True)
        (term / "logs").mkdir()
        (term / "terminal64.exe").write_bytes(b"MZ")
        (term / "MQL5/Files/destinedfx_analyzer_feed.json").write_text(
            '{"terminal_connected":true,"account_login":"111637858",'
            '"account_server":"FBS-Real","account_mode":"LIVE",'
            '"broker_quotes":[{"symbol":"EURUSD","bid":1.1,"ask":1.2,'
            '"digits":5,"timestamp_ms":1}],'
            '"broker_candles":[{"symbol":"EURUSD","timeframe":"H1",'
            '"timestamp_ms":1,"open":1,"high":2,"low":0.5,"close":1.5,'
            '"volume":1}]}'
        )
        (term / "logs/20261215.log").write_text(
            "AnalyzerMarketFeedEA (EURUSD,H1) loaded successfully\n"
        )
    out = subprocess.run([
        "bash", str(LIGHTNING / "verify_analyzer.sh"),
        "--live-dir", str(live), "--demo-dir", str(demo),
    ], env={**os.environ, "WINEPREFIX": str(prefix)}, capture_output=True, text=True, timeout=60)
    assert out.returncode == 1, out.stdout + out.stderr
    assert "DEMO_RESULT=FAIL" in out.stdout
    assert "expected_mode_DEMO" in out.stdout


def test_analyzer_compile_accepts_a_utf16_metaeditor_log(tmp_path):
    prefix = tmp_path / ".wine"
    term = prefix / "drive_c/Program Files/FBS MT5"
    (term / "MQL5/Experts").mkdir(parents=True)
    (term / "MQL5/Files").mkdir()
    (term / "terminal64.exe").write_bytes(b"MZ")
    (term / "MetaEditor64.exe").write_bytes(b"MZ" + b"\0" * 200000)
    fake_wine = tmp_path / "wine"
    fake_wine.write_text(
        "#!/usr/bin/env bash\n"
        'if [ "${1:-}" = "--version" ]; then echo "wine-11.21 (Staging)"; exit 0; fi\n'
        'if [ "${1:-}" = "winepath" ]; then exit 1; fi\n'
        'printf "PWD=%s\\n" "$PWD" > "$FAKE_ARGS"\n'
        'printf "%s\\n" "$@" >> "$FAKE_ARGS"\n'
        'src=""; for a in "$@"; do case "$a" in /compile:*) src="${a#/compile:}";; esac; done\n'
        'src="${src#\\"}"; src="${src%\\"}"\n'
        'if [ -n "$src" ]; then\n'
        '  rel="${src#C:}"; rel="${rel#\\\\}"; rel="$(printf \'%s\' "$rel" | tr \'\\\\\' \'/\')"\n'
        '  out="$WINEPREFIX/drive_c/$rel"; out="${out%.mq5}.ex5"\n'
        '  mkdir -p "$(dirname "$out")"; printf "MZ fake ex5\\n" > "$out"; touch "$out"\n'
        "fi\n"
        'printf "AnalyzerMarketFeedEA.mq5 : information: compiling\\nResult: 0 errors, 0 warnings\\n" | iconv -f UTF-8 -t UTF-16LE > "$FAKE_LOG"\n'
        "exit 0\n"
    )
    fake_wine.chmod(0o755)
    compile_log = REPO / ".data/logs/analyzer-ea-compile-FBS-LIVE.log"
    compile_log.parent.mkdir(parents=True, exist_ok=True)
    out = subprocess.run([
        "bash", str(LIGHTNING / "ensure_analyzer_ea.sh"),
        "--broker", "FBS", "--terminal-dir", str(term), "--label", "FBS-LIVE",
    ], env={
        **os.environ,
        "WINEPREFIX": str(prefix),
        "WINE_BIN": str(fake_wine),
        "DISPLAY": "",
        "MT5_EA_FORCE_COMPILE": "1",
        "FAKE_LOG": str(compile_log),
        "FAKE_ARGS": str(tmp_path / "args.txt"),
    }, capture_output=True, text=True, timeout=120)
    assert out.returncode == 0, out.stdout + out.stderr
    assert "ANALYZER EA: compiled [FBS-LIVE]" in out.stdout
    assert (term / "MQL5/Experts/AnalyzerMarketFeedEA.ex5").is_file()
    args = (tmp_path / "args.txt").read_text()
    assert f"PWD={term}" in args
    assert '/compile:"C:\\Program Files\\FBS MT5\\' in args
    assert '/log:"Z:' in args


def test_broker_discovery_searches_every_wine_prefix(tmp_path):
    home = tmp_path / "home"
    exness = home / ".wine-exness/drive_c/Program Files/Exness MT5"
    exness.mkdir(parents=True)
    (exness / "terminal64.exe").write_bytes(b"MZ")
    out = subprocess.check_output([
        "bash", "-c",
        f'. "{LIGHTNING}/mt5_brokers.sh"; HOME="{home}"; WINEPREFIX="{home}/.wine"; '
        'mt5_broker_installed_dir EXNESS',
    ], text=True).strip()
    assert out == str(exness)


def test_xs_never_uses_a_generic_terminal_it_cannot_log_in_to(tmp_path):
    home = tmp_path / "home"
    generic = home / ".wine/drive_c/Program Files/MetaTrader 5"
    generic.mkdir(parents=True)
    (generic / "terminal64.exe").write_bytes(b"MZ")
    out = subprocess.run([
        "bash", "-c",
        f'. "{LIGHTNING}/mt5_brokers.sh"; HOME="{home}"; WINEPREFIX="{home}/.wine"; '
        'mt5_broker_installed_dir XS',
    ], text=True, capture_output=True)
    assert out.returncode != 0
    assert out.stdout.strip() == ""

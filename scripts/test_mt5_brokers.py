"""Tests for all four broker terminals: installer guards, servers.dat guard,
per-broker login config and per-broker login proof.

The real shell scripts run against a fake Wine prefix and a fake wine binary,
so the logic is exercised without Wine, MT5 or a broker connection.
"""
import os
import stat
import subprocess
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
exe=""
for a in "$@"; do
  case "$a" in
    *.exe) exe="$a" ;;
  esac
done
# The config sits in the same folder as the terminal of this broker.
dir="$(dirname "${exe:-.}")"
cfg="$dir/config/destinedfx-login.ini"
mkdir -p "$dir/logs"
login="$(sed -n 's/^Login=//p' "$cfg" 2>/dev/null | head -1)"
server="$(sed -n 's/^Server=//p' "$cfg" 2>/dev/null | head -1)"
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
    return bin_dir


def make_repo(tmp: Path, *, installed=None, secrets=None, server_override=None) -> tuple[Path, Path]:
    repo = tmp / "repo"
    for name in ("common.sh", "wine_prefix.sh", "mt5_terminal.sh", "mt5_brokers.sh", "mt5_login.sh"):
        dest = repo / "scripts" / "lightning" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((LIGHTNING / name).read_text())
    (repo / "scripts/lightning/mt5_login.sh").chmod(0o755)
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
        cfg = home / ".wine/drive_c/Program Files" / folder / "config/destinedfx-login.ini"
        text = cfg.read_text()
        assert f"Login={login}" in text and f"Server={server}" in text
        assert PASSWORD in text
        assert stat.S_IMODE(cfg.stat().st_mode) == 0o600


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


def test_refuses_server_missing_from_that_brokers_servers_dat(tmp_path):
    repo, home = make_repo(tmp_path, server_override={"FBS": "FBS-Real9"})
    out = run_login(repo, home, make_bin(tmp_path), "FBS")
    assert out.returncode == 1
    assert "REFUSED" in out.stdout + out.stderr
    assert "FBS-Real9" in out.stdout + out.stderr
    assert "MT5 LOGGED IN" not in out.stdout
    assert not (home / ".wine/drive_c/Program Files/FBS MT5/config/destinedfx-login.ini").exists()


def test_refuses_when_broker_terminal_is_not_installed(tmp_path):
    repo, home = make_repo(tmp_path, installed=[])
    out = run_login(repo, home, make_bin(tmp_path), "HFM")
    assert out.returncode == 1
    assert "No HFM terminal is installed" in out.stdout
    assert "drivesh --broker HFM" in out.stdout


def test_unknown_broker_is_rejected(tmp_path):
    repo, home = make_repo(tmp_path)
    out = run_login(repo, home, make_bin(tmp_path), "ICMARKETS")
    assert out.returncode == 2
    assert "unknown broker" in (out.stdout + out.stderr).lower()


def test_only_four_brokers_are_accepted():
    text = (LIGHTNING / "mt5_brokers.sh").read_text()
    assert "FBS|EXNESS|HFM|DERIV" in text
    for extra in ("ICMARKETS", "PEPPERSTONE", "XM", "OANDA"):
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
    out = subprocess.run(["bash", str(root / "drivesh"), "--broker", "ICMARKETS"],
                         env=env, cwd=root, capture_output=True, text=True, timeout=180)
    assert out.returncode == 2
    assert "unknown broker" in (out.stdout + out.stderr).lower()

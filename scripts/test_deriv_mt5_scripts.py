"""Tests for the Deriv MT5 installer and the login proof.

These run the real shell scripts against a fake Wine prefix and a fake
wine binary, so the login logic (secrets file -> config -> log proof) is
exercised without a real MT5 install.
"""
import os
import stat
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
LIGHTNING = REPO / "scripts" / "lightning"
PASSWORD = "s3cr3t-Pa55"


def _write(path: Path, text: str, mode: int = 0o644) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


def make_prefix(home: Path, *, servers: bool = True, deriv: bool = True) -> Path:
    prefix = home / ".wine"
    for part in ("drive_c/windows/syswow64", "drive_c/windows/system32"):
        (prefix / part).mkdir(parents=True, exist_ok=True)
        (prefix / part / "kernel32.dll").write_bytes(b"MZ")
    (prefix / "system.reg").write_text("WINE REGISTRY")
    if deriv:
        mt5 = prefix / "drive_c/Program Files/Deriv MT5"
        mt5.mkdir(parents=True, exist_ok=True)
        (mt5 / "terminal64.exe").write_bytes(b"MZ fake terminal")
        cfg = mt5 / "config"
        cfg.mkdir(parents=True, exist_ok=True)
        data = b"Copyright MetaQuotes\x00D\x00e\x00r\x00i\x00v\x00-\x00D\x00e\x00m\x00o\x00\x00"
        (cfg / "servers.dat").write_bytes(data) if servers else cfg.joinpath("servers.dat").write_bytes(
            b"Copyright MetaQuotes"
        )
    return prefix


def make_bin(tmp: Path) -> Path:
    """Fake wine that writes a real-looking authorization line to the MT5 log."""
    bin_dir = tmp / "bin"
    bin_dir.mkdir()
    _write(
        bin_dir / "wine",
        """#!/usr/bin/env bash
if [ "${1:-}" = "--version" ]; then echo "wine-11.21 (Staging)"; exit 0; fi
for a in "$@"; do
  case "$a" in
    *.exe) exe="$a" ;;
  esac
done
dir="$(dirname "${exe:-.}")"
mkdir -p "$dir/logs"
{
  echo "Terminal started"
  echo "0  12:00:00.001  Network  '202933884': authorized on Deriv-Demo through Access Point 1"
} > "$dir/logs/$(date +%Y%m%d).log"
exit 0
""",
        0o755,
    )
    _write(bin_dir / "wineboot", "#!/usr/bin/env bash\nexit 0\n", 0o755)
    return bin_dir


def make_repo(tmp: Path, *, servers: bool = True, write_ini: bool = True) -> tuple[Path, Path]:
    repo = tmp / "repo"
    for name in ("wine_prefix.sh", "mt5_terminal.sh", "mt5_login.sh"):
        dest = repo / "scripts" / "lightning" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((LIGHTNING / name).read_text())
    (repo / "scripts/lightning/mt5_login.sh").chmod(0o755)
    (repo / ".data/secrets").mkdir(parents=True, exist_ok=True)
    if write_ini:
        _write(
            repo / ".data/secrets/mt5_login.ini",
            "# Derby demo account\n[Common]\nLogin=202933884\nServer=Deriv-Demo\nPassword=%s\n" % PASSWORD,
            0o600,
        )
    home = tmp / "home"
    home.mkdir()
    make_prefix(home, servers=servers)
    return repo, home


def run_login(repo: Path, home: Path, bin_dir: Path) -> subprocess.CompletedProcess:
    env = {
        "HOME": str(home),
        "PATH": f"{bin_dir}:/usr/bin:/bin",
        "WINEPREFIX": str(home / ".wine"),
        "DISPLAY": ":99",
    }
    return subprocess.run(
        ["bash", str(repo / "scripts/lightning/mt5_login.sh")],
        env=env,
        cwd=repo,
        capture_output=True,
        text=True,
        timeout=180,
    )


def test_login_uses_secrets_file_and_proves_it_from_the_log(tmp_path):
    repo, home = make_repo(tmp_path)
    out = run_login(repo, home, make_bin(tmp_path))
    assert out.returncode == 0, out.stdout + out.stderr
    assert "MT5 LOGGED IN: 202933884 @ Deriv-Demo" in out.stdout
    assert PASSWORD not in out.stdout and PASSWORD not in out.stderr
    cfg = home / ".wine/drive_c/Program Files/Deriv MT5/config/destinedfx-login.ini"
    text = cfg.read_text()
    assert "Login=202933884" in text and "Server=Deriv-Demo" in text
    assert PASSWORD in text  # MT5 must read it from its own config file
    assert stat.S_IMODE(cfg.stat().st_mode) == 0o600


def test_login_refuses_a_terminal_without_deriv_server(tmp_path):
    repo, home = make_repo(tmp_path, servers=False)
    out = run_login(repo, home, make_bin(tmp_path))
    assert out.returncode == 1
    assert "no Deriv server" in out.stdout + out.stderr
    assert "MT5 LOGGED IN" not in out.stdout


def test_login_reports_missing_secrets_without_printing_anything(tmp_path):
    repo, home = make_repo(tmp_path, write_ini=False)
    out = run_login(repo, home, make_bin(tmp_path))
    assert out.returncode == 0
    assert "MT5 login not set" in out.stdout


def test_deriv_installer_url_and_guards(tmp_path):
    text = (LIGHTNING / "setup_deriv_mt5.sh").read_text()
    assert "https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe" in text
    # The old guessed URL (404) must never come back.
    assert "cdn/web/deriv.com/mt5" not in text
    # Guards: size, MZ header, servers.dat with Deriv.
    assert "1000000" in text and "M   Z" in text and "mt5_servers_has_deriv" in text
    # No MetaQuotes generic installer left in the Wine setup path.
    wine_setup = (LIGHTNING / "setup_wine_mt5.sh").read_text()
    assert "metaquotes.software.corp/mt5/mt5setup.exe" not in wine_setup
    assert "setup_deriv_mt5.sh" in wine_setup


def test_one_command_wrapper_exists():
    wrapper = REPO / "drivesh"
    assert wrapper.is_file()
    assert os.access(wrapper, os.X_OK)
    assert "drive.sh" in wrapper.read_text()


def test_drive_logs_in_from_the_secrets_file_and_prints_proof():
    text = (REPO / "drive.sh").read_text()
    assert "$SECRETS/mt5_login.ini" in text
    assert "MT5 LOGGED IN" in text

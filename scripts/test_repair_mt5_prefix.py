import os
import subprocess
from pathlib import Path

SCRIPT = Path(__file__).parent / "linux-host" / "repair-mt5-prefix.sh"


def setup(tmp_path, version="wine-11.21 (Staging)"):
    bindir = tmp_path / "bin"
    bindir.mkdir()
    wine = bindir / "wine"
    wine.write_text(
        "#!/bin/sh\n"
        f'if [ "$1" = "--version" ]; then echo "{version}"; exit 0; fi\n'
        'if [ "$1" = "wineboot" ]; then\n'
        '  [ -n "$FAKE_WINE_FAIL" ] && exit 1\n'
        '  [ -n "$WINEARCH" ] && { echo "could not load kernel32.dll c0000135" >&2; exit 1; }\n'
        '  [ -e "$WINEPREFIX" ] && { echo "prefix pre-created: could not load kernel32.dll c0000135" >&2; exit 1; }\n'
        '  [ "$WINEDEBUG" = "-all" ] || exit 1\n'
        '  [ -n "$FAKE_NO_RUNDLL" ] && { mkdir -p "$WINEPREFIX/drive_c"; exit 0; }\n'
        '  mkdir -p "$WINEPREFIX/drive_c/windows/syswow64"; echo MZ > "$WINEPREFIX/drive_c/windows/syswow64/rundll32.exe"\n'
        "fi\n"
    )
    xvfb = bindir / "xvfb-run"
    xvfb.write_text('#!/bin/sh\nwhile [ "${1#-}" != "$1" ]; do shift; done\nexec "$@"\n')
    for f in (wine, xvfb):
        f.chmod(0o755)
    home = tmp_path / "home"
    old = home / ".mt5" / "drive_c" / "Program Files"
    old.mkdir(parents=True)
    (old / "marker.txt").write_text("old install")
    return home, bindir, wine


def run(tmp_path, args, extra=None, **kw):
    home, bindir, wine = setup(tmp_path, **kw)
    env = {"HOME": str(home), "PATH": f"{bindir}:/usr/bin:/bin", "WINE_BIN": str(wine), **(extra or {})}
    out = subprocess.run(["bash", str(SCRIPT), *args], env=env, capture_output=True, text=True)
    return out, home


def backups(home):
    return sorted(p for p in home.iterdir() if "wine9-backup" in p.name)


def test_dry_run_changes_nothing(tmp_path):
    out, home = run(tmp_path, [])
    assert out.returncode == 0 and "DRY RUN" in out.stdout
    assert (home / ".mt5/drive_c/Program Files/marker.txt").exists()
    assert not backups(home)


def test_apply_backs_up_old_and_creates_prefix_with_rundll32(tmp_path):
    out, home = run(tmp_path, ["--apply"])
    assert out.returncode == 0, out.stderr
    assert (home / ".mt5/drive_c/windows/syswow64/rundll32.exe").stat().st_size > 0
    (backup,) = backups(home)
    assert (backup / "drive_c/Program Files/marker.txt").read_text() == "old install"


def test_failure_restores_old_prefix(tmp_path):
    for extra in ({"FAKE_WINE_FAIL": "1"}, {"FAKE_NO_RUNDLL": "1"}):
        sub = tmp_path / ("a" if "FAKE_WINE_FAIL" in extra else "b")
        sub.mkdir()
        out, home = run(sub, ["--apply"], extra)
        assert out.returncode == 5
        assert (home / ".mt5/drive_c/Program Files/marker.txt").read_text() == "old install"
        assert not backups(home)


def test_wine_9_is_refused_and_nothing_moves(tmp_path):
    out, home = run(tmp_path, ["--apply"], version="wine-9.0 (Ubuntu 9.0~repack-4build3)")
    assert out.returncode == 3 and "Ubuntu Wine 9.x" in out.stderr
    assert (home / ".mt5/drive_c/Program Files/marker.txt").exists() and not backups(home)

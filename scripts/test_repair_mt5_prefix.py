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
        '  [ -n "$FAKE_HANG" ] && sleep 30\n'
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
    ws = bindir / "wineserver"
    ws.write_text(
        "#!/bin/sh\n"
        'echo "$WINEPREFIX $*" >> "$HOME/wineserver.calls"\n'
        '[ -n "$FAKE_RESPAWN" ] && mkdir -p "$HOME/.mt5"\n'
        "exit 0\n"
    )
    for f in (wine, xvfb, ws):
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


def spawn_holder(home):
    import time
    proc = subprocess.Popen(["sleep", "60"], env={"PATH": "/usr/bin:/bin", "WINEPREFIX": str(home / ".mt5")})
    time.sleep(0.2)
    return proc


def run_with_holder(tmp_path, args, extra=None):
    home, bindir, wine = setup(tmp_path)
    holder = spawn_holder(home)
    env = {"HOME": str(home), "PATH": f"{bindir}:/usr/bin:/bin", "WINE_BIN": str(wine), **(extra or {})}
    try:
        out = subprocess.run(["bash", str(SCRIPT), *args], env=env, capture_output=True, text=True)
        import time
        for _ in range(20):
            if holder.poll() is not None:
                break
            time.sleep(0.1)
        return out, home, holder.poll()
    finally:
        holder.kill()
        holder.wait()


def test_holder_without_force_blocks_with_one_step_hint_and_changes_nothing(tmp_path):
    out, home, alive = run_with_holder(tmp_path, ["--apply"])
    assert out.returncode == 4 and "--apply --force" in out.stderr
    assert alive is None  # not killed
    assert (home / ".mt5/drive_c/Program Files/marker.txt").exists() and not backups(home)


def test_force_stops_holder_once_backs_up_and_repairs_without_blocked_loop(tmp_path):
    out, home, exit_code = run_with_holder(tmp_path, ["--apply", "--force"])
    assert out.returncode == 0, out.stderr
    assert exit_code is not None  # holder was killed
    assert (home / ".mt5/drive_c/windows/syswow64/rundll32.exe").stat().st_size > 0
    (backup,) = backups(home)
    assert (backup / "drive_c/Program Files/marker.txt").read_text() == "old install"
    calls = (home / "wineserver.calls").read_text()
    assert f"{backup} -k" in calls  # old server stopped via the BACKUP path


def test_respawner_recreating_prefix_rolls_back_with_a_clear_message(tmp_path):
    out, home, _ = run_with_holder(tmp_path, ["--apply", "--force"], {"FAKE_RESPAWN": "1"})
    assert out.returncode == 5 and "something recreated" in out.stderr
    assert (home / ".mt5/drive_c/Program Files/marker.txt").read_text() == "old install"
    assert not backups(home)


def test_hung_wineboot_times_out_fast_stops_prefix_and_restores_old(tmp_path):
    import time
    start = time.time()
    out, home = run(tmp_path, ["--apply"], {"FAKE_HANG": "1", "DESTINEDFX_WINE_STEP_TIMEOUT": "1"})
    assert time.time() - start < 20  # not 30s+, never an hour
    assert out.returncode == 5 and "TIMEOUT" in out.stderr and "timed out" in out.stderr
    assert (home / ".mt5/drive_c/Program Files/marker.txt").read_text() == "old install"
    assert " -k" in (home / "wineserver.calls").read_text()  # prefix's wineserver asked to stop

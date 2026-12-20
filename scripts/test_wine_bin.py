import os
import subprocess
from pathlib import Path

HELPER = Path(__file__).parent / "linux-host" / "wine-bin.sh"


def run(env, tmp_path):
    return subprocess.run(
        ["bash", "-c", f'source "{HELPER}"; resolve_wine_bin; rc=$?; echo; echo "PATH0=${{PATH%%:*}}"; exit $rc'],
        env={"HOME": str(tmp_path), "PATH": "/usr/bin:/bin", **env},
        capture_output=True, text=True,
    )


def fake_wine(directory):
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / "wine"
    path.write_text("#!/bin/sh\necho wine-11.21\n")
    path.chmod(0o755)
    return path


def test_explicit_wine_bin_wins_and_dir_leads_path(tmp_path):
    chosen = fake_wine(tmp_path / "explicit")
    out = run({"WINE_BIN": str(chosen)}, tmp_path)
    assert out.returncode == 0
    assert out.stdout.splitlines()[0] == str(chosen)
    assert f"PATH0={chosen.parent}" in out.stdout


def test_stale_wine_bin_falls_back_to_path_wine(tmp_path):
    on_path = fake_wine(tmp_path / "bin")
    out = run({"WINE_BIN": str(tmp_path / "missing"), "PATH": f"{on_path.parent}:/usr/bin:/bin"}, tmp_path)
    assert out.returncode == 0
    assert out.stdout.splitlines()[0] == str(on_path)


def test_no_wine_anywhere_fails_closed(tmp_path):
    if Path("/opt/wine-staging/bin/wine").exists():
        return  # this machine has the pinned build; fail-closed path not reachable here
    out = run({}, tmp_path)
    assert out.returncode != 0


def run_helper(tmp_path, body):
    ws = tmp_path / "bin" / "wineserver"
    ws.parent.mkdir(exist_ok=True)
    ws.write_text('#!/bin/sh\necho "$WINEPREFIX $*" >> "$HOME/ws.calls"\n')
    ws.chmod(0o755)
    wine = fake_wine(tmp_path / "bin")
    env = {"HOME": str(tmp_path), "PATH": "/usr/bin:/bin", "WINE_BIN": str(wine)}
    return subprocess.run(["bash", "-c", f'source "{HELPER}"; resolve_wine_bin >/dev/null; {body}'], env=env, capture_output=True, text=True)


def test_wine_step_returns_command_status_without_stopping_prefix(tmp_path):
    out = run_helper(tmp_path, f'wine_step 5 ok "{tmp_path}/p" sh -c "exit 3"; echo rc=$?')
    assert "rc=3" in out.stdout and not (tmp_path / "ws.calls").exists()


def test_wine_step_timeout_returns_124_and_stops_that_prefix(tmp_path):
    import time
    start = time.time()
    out = run_helper(tmp_path, f'wine_step 1 slow "{tmp_path}/p" sleep 30; echo rc=$?')
    assert time.time() - start < 15
    assert "rc=124" in out.stdout and "TIMEOUT: 'slow'" in out.stderr
    assert f"{tmp_path}/p -k" in (tmp_path / "ws.calls").read_text()


def test_install_mt5_bounds_every_headless_wine_step():
    text = (HELPER.parent / "install-mt5.sh").read_text()
    for label in ('"wineboot $boot_flag"', '"winecfg -v win10"', '"MetaQuotes setup /auto"'):
        assert f"wine_step " in text and label in text
    assert 'xvfb-run --auto-servernum --server-args=\'-screen 0 1280x800x24 -nolisten tcp\' \\\n  "${clean_wine_env[@]}" wineboot' not in text


def test_install_mt5_does_not_force_wine_inf_on_a_built_prefix():
    text = (HELPER.parent / "install-mt5.sh").read_text()
    assert "boot_flag=-u" in text and "boot_flag=--init" in text
    assert "syswow64/rundll32.exe" in text and 'wineboot "$boot_flag"' in text
    assert "wineboot -u ||" not in text

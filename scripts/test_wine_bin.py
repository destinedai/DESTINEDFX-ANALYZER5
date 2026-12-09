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

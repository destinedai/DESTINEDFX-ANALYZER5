"""Tests for the WineHQ apt repository that setup_wine_mt5.sh writes.

Studio proof: the script always added dl.winehq.org/wine-builds/debian. On
Ubuntu noble every apt call then failed with

    E: The repository 'https://dl.winehq.org/wine-builds/debian noble
       Release' does not have a Release file.

and wine32 never came, so `wine` was 9.0 without 32-bit support. The
repository must follow the OS, and the old wrong file must be removed first.

No root and no network are needed: the script is run in its show-repo mode
against a fake /etc/os-release and a fake sources directory.
"""
import os
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
SCRIPT = REPO / "scripts" / "lightning" / "setup_wine_mt5.sh"


def _write(path: Path, text: str, mode: int = 0o644) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


def winehq_repo_run(tmp_path, os_release: str, *, sudo_ok: bool = True):
    """Run setup_wine_mt5.sh so that it only prints the repo it picked."""
    bindir = tmp_path / "bin"
    bindir.mkdir(parents=True)
    if sudo_ok:
        _write(bindir / "sudo", '#!/bin/sh\nexec "$@"\n', 0o755)
    else:
        _write(bindir / "sudo", "#!/bin/sh\nexit 1\n", 0o755)
    apt = tmp_path / "sources.list.d"
    apt.mkdir(parents=True)
    (apt / "winehq-noble.list").write_text(
        "deb https://dl.winehq.org/wine-builds/debian noble main\n")
    (apt / "winehq-noble.sources").write_text(
        "Types: deb\nURIs: https://dl.winehq.org/wine-builds/debian\nSuites: noble\n")
    osrel = tmp_path / "os-release"
    osrel.write_text(os_release)
    env = dict(
        os.environ,
        PATH=f"{bindir}:{os.environ['PATH']}",
        WINEHQ_SHOW_REPO="1",
        WINEHQ_SOURCES_DIR=str(apt),
        WINEHQ_OS_RELEASE_FILE=str(osrel),
        LIGHTNING_DRY_RUN="0",
    )
    out = subprocess.run(["bash", str(SCRIPT)], cwd=REPO, env=env,
                         capture_output=True, text=True, timeout=120)
    return out, apt


def test_ubuntu_noble_gets_the_ubuntu_repo(tmp_path):
    out, apt = winehq_repo_run(
        tmp_path / "ubuntu",
        "ID=ubuntu\nID_LIKE=debian\nVERSION_CODENAME=noble\nUBUNTU_CODENAME=noble\n")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "WineHQ repo URL: https://dl.winehq.org/wine-builds/ubuntu" in out.stdout
    assert "Codename: noble" in out.stdout
    # The old wrong file must be gone, else apt keeps failing.
    assert not (apt / "winehq-noble.list").exists(), "the wrong .list file stayed"
    assert not (apt / "winehq-noble.sources").exists(), "the wrong .sources file stayed"


def test_debian_gets_the_debian_repo(tmp_path):
    out, _apt = winehq_repo_run(
        tmp_path, "ID=debian\nVERSION_CODENAME=bookworm\n")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "WineHQ repo URL: https://dl.winehq.org/wine-builds/debian" in out.stdout
    assert "Codename: bookworm" in out.stdout


def test_unknown_os_does_not_guess_a_repo(tmp_path):
    out, _apt = winehq_repo_run(tmp_path, "ID=alpine\nVERSION_CODENAME=edge\n")
    assert "WineHQ repo URL: https://dl.winehq.org/wine-builds/\n" in out.stdout


def test_wrong_winehq_file_that_cannot_be_removed_says_so(tmp_path):
    if os.geteuid() == 0:
        import pytest

        pytest.skip("root: the script does not need sudo")
    out, apt = winehq_repo_run(
        tmp_path,
        "ID=ubuntu\nVERSION_CODENAME=noble\n",
        sudo_ok=False)
    assert out.returncode == 1, out.stdout + out.stderr
    assert "could not remove the old WineHQ repo file" in out.stderr
    assert str(apt / "winehq-noble.list") in out.stderr
    assert "apt-get" not in out.stderr, "it fell through to a generic apt failure"


def test_script_verifies_staging_binary_and_wine32():
    text = SCRIPT.read_text()
    assert "https://dl.winehq.org/wine-builds/$family" in text
    assert "--version" in text
    assert "wine32" in text
    assert "/opt/wine-staging/bin" in text

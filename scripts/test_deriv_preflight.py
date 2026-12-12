"""The whole DERIV chain is checked before the install, the same installer is
never started twice, and the Wine network helpers are real files that parse.

No Wine and no network: the fake wine and the fake prefix from
test_deriv_install_guard are reused.
"""
import subprocess
from pathlib import Path

from test_deriv_install_guard import make_repo, read_log, run_setup

REPO = Path(__file__).resolve().parents[1]
LIGHTNING = REPO / "scripts" / "lightning"


def test_audit_prints_every_part_before_installing(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers")
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs)
    text = out.stdout + out.stderr
    assert "AUDIT: every part that can stop the install" in text
    for part in range(1, 13):
        assert f"{part}/12 " in text, f"audit part {part} is missing"
    # The facts that used to be missing from every run.
    assert "32-bit Wine part:" in text
    assert "Wine HTTPS:" in text
    assert "prefix-owner-uid=" in text
    assert "wine exit code:" in text.lower()
    assert "/tmp writable:" in text
    assert "stall limit" in text
    # The audit is in the one log too.
    log = read_log(repo)
    assert "AUDIT" in log
    assert "FAILED BECAUSE" in log


def test_the_same_installer_is_never_started_twice_across_runs(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="noservers")
    runs = tmp_path / "runs.txt"
    first = run_setup(repo, home, bin_dir, pkg, mode, runs)
    assert first.returncode == 1, first.stdout + first.stderr
    second = run_setup(repo, home, bin_dir, pkg, mode, runs)
    text = second.stdout + second.stderr
    assert second.returncode == 1
    assert runs.read_text().split().count("deriv5setup.exe") == 1, (
        "the second run started the same installer again: that is the old loop")
    assert "NOT started again" in text
    assert "--force-reinstall DERIV" in text


def test_a_stalled_install_is_killed_and_logged(tmp_path):
    repo, home, bin_dir, _prefix, pkg, mode = make_repo(tmp_path, mode="sleep")
    runs = tmp_path / "runs.txt"
    out = run_setup(repo, home, bin_dir, pkg, mode, runs, MT5_INSTALL_TIMEOUT="6",
                    MT5_INSTALL_STALL="3")
    text = out.stdout + out.stderr
    assert "INSTALL STALLED" in text or "INSTALL TIMED OUT" in text, text
    assert "Wine exit code: 124" in text
    assert out.returncode == 1


def test_wine_network_helpers_parse_and_report_tls():
    shell = subprocess.run(["bash", "-n", str(LIGHTNING / "wine_net.sh")],
                           capture_output=True, text=True)
    assert shell.returncode == 0, shell.stderr
    pyc = subprocess.run(
        ["python3", "-c",
         "import py_compile,sys; py_compile.compile(sys.argv[1], doraise=True)",
         str(LIGHTNING / "wine_net_proxy.py")],
        capture_output=True, text=True)
    assert pyc.returncode == 0, pyc.stderr
    state = subprocess.run(
        ["bash", "-c",
         f'set -u; . {LIGHTNING / "wine_net.sh"}; wine_gnutls_i386_state'],
        capture_output=True, text=True)
    assert "libgnutls" in state.stdout, state.stdout + state.stderr
    assert "0.0 MB" in state.stdout, "the TLS message must name the 0.0 MB symptom"


def test_dependency_installer_lists_the_32_bit_tls_package(tmp_path):
    out = subprocess.run(
        ["bash", str(LIGHTNING / "install_mt5_deps.sh")],
        env={"PATH": "/usr/bin:/bin", "LIGHTNING_DRY_RUN": "1",
             "ROOT": str(tmp_path)},
        capture_output=True, text=True, timeout=60)
    text = out.stdout + out.stderr
    assert out.returncode == 0, text
    assert "libgnutls30" in text, "the 32-bit GnuTLS package is not installed by any step"
    assert ":i386" in text
    assert "unzip" in text

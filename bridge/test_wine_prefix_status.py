"""Wine prefix health: /health must be files-only and must tell the truth.

Root cause (real Studio, proven): wine_status ran `wineboot -u` on every
/health call. That probe spawned wineboot.exe, rundll32 (wine.inf) and
winedbg loops, blocked health past the gateway timeout (504) and collided
with the running MT5. It also looped while the prefix was broken
(c0000135: wine32 missing, no syswow64/kernel32.dll).

These tests pin the new contract: wine_status only stats files
(syswow64/kernel32.dll, system32/kernel32.dll, system.reg), pgreps for
terminal64.exe, and never runs wineboot. Running wineboot stays only in
drive.sh Step 3 / setup_wine_mt5.sh.
"""
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import app  # noqa: E402


def _make_prefix(root: Path, syswow: bool = True, system32: bool = True, system_reg: bool = True) -> Path:
    prefix = root / ".wine"
    if syswow:
        d = prefix / "drive_c" / "windows" / "syswow64"
        d.mkdir(parents=True, exist_ok=True)
        (d / "kernel32.dll").write_bytes(b"MZ")
    if system32:
        d = prefix / "drive_c" / "windows" / "system32"
        d.mkdir(parents=True, exist_ok=True)
        (d / "kernel32.dll").write_bytes(b"MZ")
    prefix.mkdir(parents=True, exist_ok=True)
    if system_reg:
        (prefix / "system.reg").write_bytes(b"OBJECT\r\n")
    return prefix


def _fake_bin(tmp_path: Path) -> Path:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir(exist_ok=True)
    wine = bin_dir / "wine"
    wine.write_text("#!/bin/sh\necho wine-10.0\n")
    wine.chmod(0o755)
    # A wineboot that records every call. The files-only contract says
    # wine_status must never run it, so boot.log must stay absent.
    boot = bin_dir / "wineboot"
    boot.write_text(f"#!/bin/sh\necho called >> {tmp_path}/boot.log\nexit 0\n")
    boot.chmod(0o755)
    return bin_dir


def _use_env(monkeypatch, tmp_path, prefix_env=True):
    monkeypatch.setenv("HOME", str(tmp_path))
    if prefix_env:
        monkeypatch.setenv("WINEPREFIX", str(tmp_path / ".wine"))
    else:
        monkeypatch.delenv("WINEPREFIX", raising=False)
    monkeypatch.delenv("WINEARCH", raising=False)
    monkeypatch.setenv("DISPLAY", ":1")


def test_broken_prefix_without_syswow64_reports_not_configured(tmp_path, monkeypatch):
    # The exact proven broken state: folder exists, no syswow64/kernel32.dll.
    _make_prefix(tmp_path, syswow=False, system32=True)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_present"] is True
    assert st["prefix_configured"] is False
    assert st["wine32_present"] is False
    assert "syswow64/kernel32.dll" in st["prefix_problem"]
    assert not (tmp_path / "boot.log").exists()


def test_empty_syswow64_kernel32_reports_not_configured(tmp_path, monkeypatch):
    prefix = _make_prefix(tmp_path)
    (prefix / "drive_c" / "windows" / "syswow64" / "kernel32.dll").write_bytes(b"")
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_configured"] is False
    assert st["wine32_present"] is False


def test_good_prefix_files_report_configured_without_wineboot(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_configured"] is True
    assert st["prefix_problem"] == ""
    assert st["display"] == ":1"
    assert not (tmp_path / "boot.log").exists()


def test_missing_system_reg_reports_not_configured(tmp_path, monkeypatch):
    _make_prefix(tmp_path, system_reg=False)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_configured"] is False
    assert "system.reg" in st["prefix_problem"]


def test_missing_prefix_folder_reports_not_present(tmp_path, monkeypatch):
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_present"] is False
    assert st["prefix_configured"] is False


def test_default_prefix_under_home_reports_present(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path, prefix_env=False)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_present"] is True
    assert st["prefix_configured"] is True


def test_health_exposes_wine_prefix_truth(tmp_path, monkeypatch):
    _make_prefix(tmp_path, syswow=False, system32=False)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    body = app.health()
    assert body["wine_status"]["prefix_configured"] is False
    assert "syswow64" in body["wine_status"]["prefix_problem"]
    assert not (tmp_path / "boot.log").exists()


def test_repeated_health_calls_never_run_wineboot(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    for _ in range(5):
        st = app.wine_status()
        assert st["prefix_configured"] is True
    assert not (tmp_path / "boot.log").exists()


def test_wine_status_cache_honours_file_changes(tmp_path, monkeypatch):
    # The 30s cache key must include file stamps: a prefix that becomes
    # good is reported good without waiting for the TTL.
    prefix = _make_prefix(tmp_path, syswow=False, system32=True)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    first = app.wine_status()
    assert first["prefix_configured"] is False
    d = prefix / "drive_c" / "windows" / "syswow64"
    d.mkdir(parents=True, exist_ok=True)
    (d / "kernel32.dll").write_bytes(b"MZ")
    second = app.wine_status()
    assert second["prefix_configured"] is True
    assert not (tmp_path / "boot.log").exists()

def test_staging_marker_reports_wine_staging_true(tmp_path, monkeypatch):
    prefix = _make_prefix(tmp_path)
    (prefix / ".wine-staging").write_bytes(b"wine-staging x\n")
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))
    st = app.wine_status()
    assert st["prefix_configured"] is True
    assert st["wine_staging"] is True
    assert not (tmp_path / "boot.log").exists()


def test_no_marker_plain_wine_reports_not_staging(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_bin(tmp_path)))  # wine-10.0, no staging mark
    st = app.wine_status()
    assert st["prefix_configured"] is True
    assert st["wine_staging"] is False


def test_staging_binary_version_reports_wine_staging_true(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    bindir = _fake_bin(tmp_path)
    (bindir / "wine").write_text('#!/bin/sh\necho "wine-10.0 (Staging)"\n')
    (bindir / "wine").chmod(0o755)
    monkeypatch.setenv("PATH", str(bindir))
    st = app.wine_status()
    assert st["wine_staging"] is True
    assert "Staging" in st["wine_version"]

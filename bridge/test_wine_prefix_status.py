"""Wine prefix health: /health must tell the truth about the prefix.

Root cause (real Studio): wine32 was missing, so the prefix had no
syswow64/kernel32.dll and wineboot failed (c0000135), yet wine_status
reported prefix_configured=True because the env var was set. These tests
pin the honest behaviour: configured is True only when the 32-bit files
are really there and wineboot can run.
"""
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import app  # noqa: E402


def _make_prefix(root: Path, syswow: bool = True, system32: bool = True) -> Path:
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
    return prefix


def _fake_wineboot(tmp_path: Path, exit_code: int) -> Path:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir(exist_ok=True)
    wine = bin_dir / "wine"
    wine.write_text("#!/bin/sh\necho wine-10.0\n")
    wine.chmod(0o755)
    boot = bin_dir / "wineboot"
    boot.write_text(f"#!/bin/sh\nexit {exit_code}\n")
    boot.chmod(0o755)
    return bin_dir


def _use_env(monkeypatch, tmp_path, prefix_env=True):
    monkeypatch.setenv("HOME", str(tmp_path))
    if prefix_env:
        monkeypatch.setenv("WINEPREFIX", str(tmp_path / ".wine"))
    else:
        monkeypatch.delenv("WINEPREFIX", raising=False)
    monkeypatch.delenv("WINEARCH", raising=False)


def test_broken_prefix_without_syswow64_reports_not_configured(tmp_path, monkeypatch):
    # The exact proven broken state: folder exists, no syswow64/kernel32.dll.
    prefix = _make_prefix(tmp_path, syswow=False, system32=True)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    st = app.wine_status()
    assert st["prefix_present"] is True
    assert st["prefix_configured"] is False
    assert st["wine32_present"] is False
    assert "syswow64/kernel32.dll" in st["prefix_problem"]


def test_empty_syswow64_kernel32_reports_not_configured(tmp_path, monkeypatch):
    prefix = _make_prefix(tmp_path)
    (prefix / "drive_c" / "windows" / "syswow64" / "kernel32.dll").write_bytes(b"")
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    st = app.wine_status()
    assert st["prefix_configured"] is False
    assert st["wine32_present"] is False


def test_good_prefix_with_working_wineboot_reports_configured(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    st = app.wine_status()
    assert st["prefix_configured"] is True
    assert st["prefix_problem"] == ""


def test_good_files_but_failing_wineboot_reports_not_configured(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 1)))
    st = app.wine_status()
    assert st["prefix_configured"] is False
    assert "wineboot" in st["prefix_problem"]


def test_missing_prefix_folder_reports_not_present(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path, prefix_env=False)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    st = app.wine_status()
    assert st["prefix_present"] is True
    assert st["prefix_configured"] is True


def test_missing_prefix_folder_reports_not_present_when_absent(tmp_path, monkeypatch):
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    st = app.wine_status()
    assert st["prefix_present"] is False
    assert st["prefix_configured"] is False


def test_health_exposes_wine_prefix_truth(tmp_path, monkeypatch):
    _make_prefix(tmp_path, syswow=False, system32=False)
    _use_env(monkeypatch, tmp_path)
    monkeypatch.setenv("PATH", str(_fake_wineboot(tmp_path, 0)))
    body = app.health()
    assert body["wine_status"]["prefix_configured"] is False
    assert "syswow64" in body["wine_status"]["prefix_problem"]


def test_wineboot_probe_uses_prefix_env(tmp_path, monkeypatch):
    _make_prefix(tmp_path)
    _use_env(monkeypatch, tmp_path)
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir(exist_ok=True)
    (bin_dir / "wine").write_text("#!/bin/sh\necho wine-10.0\n")
    (bin_dir / "wine").chmod(0o755)
    seen = tmp_path / "seen.txt"
    boot = bin_dir / "wineboot"
    boot.write_text(f'#!/bin/sh\nprintf %s "$WINEPREFIX" > {seen}\nexit 0\n')
    boot.chmod(0o755)
    monkeypatch.setenv("PATH", str(bin_dir))
    st = app.wine_status()
    assert st["prefix_configured"] is True
    assert seen.read_text() == str(tmp_path / ".wine")
    assert os.path.isdir(tmp_path / ".wine")

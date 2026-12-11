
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

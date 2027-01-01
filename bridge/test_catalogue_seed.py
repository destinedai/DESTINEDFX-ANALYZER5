"""Bundled merged-catalogue seed: pinned, monotonic, backup-first both dirs.

The app never uploads a catalogue; the bridge seeds this merged genuine
servers.dat itself at startup and before every login attempt.
"""
import base64
import hashlib
import os
import struct
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent))

from catalogue_seed import (  # noqa: E402
    SEED_SHA256,
    SEED_SIZE,
    CatalogueSeedError,
    default_terminal_root,
    ensure_catalogue_seed,
    load_seed,
)
from servers_dat_import import parse_servers_dat_header  # noqa: E402


def _genuine(size, seed=b"x"):
    header = bytearray(256)
    struct.pack_into("<I", header, 0, 506)
    copyright_text = "Copyright 2000-2026, MetaQuotes Ltd."
    header[4:4 + len(copyright_text) * 2] = copyright_text.encode("utf-16le")
    header[132:132 + 7 * 2] = "Servers".encode("utf-16le")
    body = bytearray()
    counter = 0
    while len(header) + len(body) < size:
        body.extend(hashlib.sha256(seed + counter.to_bytes(4, "little")).digest())
        counter += 1
    return bytes(header) + bytes(body[:size - len(header)])


def test_bundled_seed_is_pinned_genuine_merged_catalogue():
    raw = load_seed()
    assert len(raw) == SEED_SIZE == 86968
    assert hashlib.sha256(raw).hexdigest() == SEED_SHA256
    assert SEED_SHA256.startswith("a7699189")
    header = parse_servers_dat_header(raw)
    assert header["genuine"] is True
    assert header["catalogue_type"] == "Servers"


def test_seed_installs_both_dirs_backup_first(tmp_path):
    small = _genuine(21880, seed=b"deriv-seed")
    for dirname in ("Config", "config"):
        folder = tmp_path / dirname
        folder.mkdir()
        (folder / "servers.dat").write_bytes(small)
    result = ensure_catalogue_seed(tmp_path)
    assert result["installed"] is True
    assert result["backups"] == 2
    assert result["size"] == SEED_SIZE
    for dirname in ("Config", "config"):
        installed = (tmp_path / dirname / "servers.dat").read_bytes()
        assert hashlib.sha256(installed).hexdigest() == SEED_SHA256
        backups = list((tmp_path / dirname).glob("servers.dat.bak-*"))
        assert len(backups) == 1
        assert backups[0].read_bytes() == small
    # Idempotent: identical seed already installed is a no-op.
    again = ensure_catalogue_seed(tmp_path)
    assert again["already_installed"] is True
    assert again["installed"] is False


def test_seed_creates_both_dirs_when_missing(tmp_path):
    result = ensure_catalogue_seed(tmp_path)
    assert result["installed"] is True
    for dirname in ("Config", "config"):
        raw = (tmp_path / dirname / "servers.dat").read_bytes()
        assert hashlib.sha256(raw).hexdigest() == SEED_SHA256


def test_seed_never_downgrades_larger_genuine_catalogue(tmp_path):
    # Divergence: config/ grew larger, Config/ is missing. The larger
    # copy is preserved untouched and the missing sibling is healed;
    # one grown copy no longer blocks seeding the other location.
    larger = _genuine(SEED_SIZE + 4096, seed=b"grown")
    folder = tmp_path / "config"
    folder.mkdir()
    (folder / "servers.dat").write_bytes(larger)
    result = ensure_catalogue_seed(tmp_path)
    assert result["installed"] is True
    assert result["reason"] == "INSTALLED"
    assert result["largest_current_size"] == len(larger)
    assert result["healed_locations"] == 1
    assert result["preserved_larger_locations"] == 1
    assert (folder / "servers.dat").read_bytes() == larger
    healed = (tmp_path / "Config" / "servers.dat").read_bytes()
    assert hashlib.sha256(healed).hexdigest() == SEED_SHA256


def test_seed_skips_only_when_every_location_is_larger_or_identical(tmp_path):
    larger = _genuine(SEED_SIZE + 4096, seed=b"grown")
    for dirname in ("Config", "config"):
        folder = tmp_path / dirname
        folder.mkdir()
        (folder / "servers.dat").write_bytes(larger)
    result = ensure_catalogue_seed(tmp_path)
    assert result["installed"] is False
    assert result["reason"] == "LARGER_GENUINE_CATALOGUE_PRESENT"
    assert result["preserved_larger_locations"] == 2
    for dirname in ("Config", "config"):
        assert (tmp_path / dirname / "servers.dat").read_bytes() == larger


def test_seed_heals_stale_sibling_beside_identical_copy(tmp_path):
    from catalogue_seed import load_seed

    (tmp_path / "Config").mkdir()
    (tmp_path / "Config" / "servers.dat").write_bytes(load_seed())
    (tmp_path / "config").mkdir()
    stale = _genuine(21880, seed=b"stale")
    (tmp_path / "config" / "servers.dat").write_bytes(stale)
    result = ensure_catalogue_seed(tmp_path)
    assert result["installed"] is True
    assert result["healed_locations"] == 1
    assert result["backups"] == 1
    installed = (tmp_path / "config" / "servers.dat").read_bytes()
    assert hashlib.sha256(installed).hexdigest() == SEED_SHA256


def test_tampered_seed_refused_by_pin(tmp_path):
    raw = bytearray(load_seed())
    raw[-1] ^= 0xFF
    tampered = tmp_path / "seed.b64"
    tampered.write_text(base64.b64encode(bytes(raw)).decode())
    with pytest.raises(CatalogueSeedError) as failure:
        load_seed(tampered)
    assert failure.value.code == "CATALOGUE_SEED_PIN_MISMATCH"


def test_missing_template_is_noop_not_error(tmp_path, monkeypatch):
    monkeypatch.delenv("DESTINEDFX_MT5_TERMINAL_TEMPLATE", raising=False)
    monkeypatch.setenv("WINEPREFIX", str(tmp_path / "empty-prefix"))
    result = ensure_catalogue_seed()
    assert result["installed"] is False
    assert result["reason"] == "TERMINAL_TEMPLATE_NOT_CONFIGURED"
    assert os.environ.get("DESTINEDFX_MT5_TERMINAL_TEMPLATE") is None


def test_seed_installs_with_no_env_via_wine_layout_discovery(tmp_path, monkeypatch):
    # No-env automatic login: with no template env var at all, the seed
    # finds the standard Wine terminal root itself (terminal64.exe must
    # exist, so a stray folder is never seeded).
    monkeypatch.delenv("DESTINEDFX_MT5_TERMINAL_TEMPLATE", raising=False)
    root = tmp_path / "drive_c" / "Program"
    root.mkdir(parents=True)
    monkeypatch.setenv("WINEPREFIX", str(tmp_path))
    assert default_terminal_root() is None  # no terminal yet: no seed target
    (root / "terminal64.exe").write_bytes(b"MZ")
    assert default_terminal_root() == root
    result = ensure_catalogue_seed()
    assert result["installed"] is True
    for dirname in ("Config", "config"):
        raw = (root / dirname / "servers.dat").read_bytes()
        assert hashlib.sha256(raw).hexdigest() == SEED_SHA256

"""Tests for authenticated servers.dat import validation/install."""
import hashlib

import pytest

from servers_dat_import import (
    ServersDatImportError,
    install_servers_dat,
    validate_servers_dat,
)


def catalogue(*labels: str) -> bytes:
    payload = "\x00".join(labels).encode("utf-16le")
    return payload + b"\x00" * max(0, 2048 - len(payload))


CURRENT = catalogue("Deriv-Demo", "Deriv-Server", "Exness-MT5Trial10")
UPLOAD = catalogue(
    "Deriv-Demo", "Deriv-Server", "Exness-MT5Trial10", "FBS-Real", "FBS-Demo"
)


def validate(raw=UPLOAD, **overrides):
    args = dict(
        filename="servers.dat",
        expected_sha256=hashlib.sha256(raw).hexdigest(),
        broker_brand="FBS",
        account_mode="LIVE",
        exact_server="FBS-Real",
        current_raw=CURRENT,
    )
    args.update(overrides)
    return validate_servers_dat(raw, **args)


def test_accepts_complete_catalogue_containing_exact_live_server():
    result = validate()
    assert result["server"] == "FBS-Real"
    assert result["size"] == len(UPLOAD)


def test_rejects_wrong_filename_hash_and_executable():
    with pytest.raises(ServersDatImportError) as err:
        validate(filename="accounts.dat")
    assert err.value.code == "SERVERS_DAT_FILENAME_INVALID"
    with pytest.raises(ServersDatImportError) as err:
        validate(expected_sha256="0" * 64)
    assert err.value.code == "SERVERS_DAT_HASH_MISMATCH"
    raw = b"MZ" + UPLOAD[2:]
    with pytest.raises(ServersDatImportError) as err:
        validate(raw)
    assert err.value.code == "SERVERS_DAT_NOT_A_CATALOGUE"


def test_rejects_missing_server_mode_mismatch_and_removal_of_existing():
    with pytest.raises(ServersDatImportError) as err:
        validate(exact_server="FBSTradestone-Real")
    assert err.value.code == "SERVERS_DAT_SERVER_MISSING"
    with pytest.raises(ServersDatImportError) as err:
        validate(account_mode="DEMO")
    assert err.value.code == "SERVERS_DAT_MODE_MISMATCH"
    fbs_only = catalogue("FBS-Real", "FBS-Demo", "FBSTradestone-Real")
    with pytest.raises(ServersDatImportError) as err:
        validate(fbs_only)
    assert err.value.code == "SERVERS_DAT_WOULD_REMOVE_EXISTING"


def test_install_backs_up_and_replaces_atomically(tmp_path):
    config = tmp_path / "Config"
    config.mkdir()
    (config / "servers.dat").write_bytes(CURRENT)
    digest = hashlib.sha256(UPLOAD).hexdigest()
    result = install_servers_dat(tmp_path, UPLOAD, digest)
    assert result["installed"] is True
    assert result["restart_required"] is True
    assert (config / "servers.dat").read_bytes() == UPLOAD
    backups = list(config.glob("servers.dat.bak-*"))
    assert len(backups) == 1
    assert backups[0].read_bytes() == CURRENT


def test_install_updates_both_config_case_directories(tmp_path):
    for dirname in ("Config", "config"):
        folder = tmp_path / dirname
        folder.mkdir()
        (folder / "servers.dat").write_bytes(CURRENT)
    digest = hashlib.sha256(UPLOAD).hexdigest()
    result = install_servers_dat(tmp_path, UPLOAD, digest)
    assert len(result["backups"]) == 2
    for dirname in ("Config", "config"):
        assert (tmp_path / dirname / "servers.dat").read_bytes() == UPLOAD

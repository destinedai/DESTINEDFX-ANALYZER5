"""Tests for authenticated servers.dat import validation/install.

Fixtures are genuine-like: the exact header layout measured on real
MT5 catalogues (version dword, UTF-16 MetaQuotes copyright at 4,
zero padding, UTF-16 'Servers' type at 132, reserved zeros) plus a
deterministic high-entropy obfuscated body with NO readable server
labels -- because genuine files have none. The old readable-label
fixture accepted a format MT5 never produces and rejected every
genuine catalogue.
"""
import hashlib
import struct

import pytest

from servers_dat_import import (
    ServersDatImportError,
    install_servers_dat,
    parse_servers_dat_header,
    validate_servers_dat,
)


def genuine_catalogue(size=63224, version=503, catalogue_type="Servers", seed=b"fbs"):
    header = bytearray(428)
    struct.pack_into("<I", header, 0, version)
    copyright_bytes = "Copyright 2000-2026, MetaQuotes Ltd.".encode("utf-16le")
    header[4:4 + len(copyright_bytes)] = copyright_bytes
    type_bytes = catalogue_type.encode("utf-16le")
    header[132:132 + len(type_bytes)] = type_bytes
    body = bytearray()
    counter = 0
    while len(header) + len(body) < size:
        body.extend(hashlib.sha256(seed + counter.to_bytes(4, "little")).digest())
        counter += 1
    return bytes(header) + bytes(body[:size - len(header)])


FBS_GENUINE = genuine_catalogue(63224, version=503, seed=b"fbs-20261228")
CURRENT_CONFIG = genuine_catalogue(48012, version=506, seed=b"current-config")
CURRENT_CONFIG_SMALL = genuine_catalogue(21880, version=503, seed=b"current-Config")
ACCOUNTS = genuine_catalogue(24048, version=518, catalogue_type="Accounts", seed=b"accounts")


def validate(raw=FBS_GENUINE, **overrides):
    args = dict(
        filename="servers.dat",
        expected_sha256=hashlib.sha256(raw).hexdigest(),
        broker_brand="FBS",
        account_mode="DEMO",
        exact_server="FBS-Demo",
        current_raws=[CURRENT_CONFIG_SMALL, CURRENT_CONFIG],
    )
    args.update(overrides)
    return validate_servers_dat(raw, **args)


def test_genuine_obfuscated_catalogue_has_no_readable_server_label():
    assert "FBS-Demo".encode("utf-16le") not in FBS_GENUINE
    assert b"FBS-Demo" not in FBS_GENUINE
    header = parse_servers_dat_header(FBS_GENUINE)
    assert header == {
        "genuine": True,
        "catalogue_type": "Servers",
        "version": 503,
        "copyright_year": 2026,
        "size": 63224,
    }


def test_accepts_genuine_fbs_catalogue_structural_only_not_presence_proof():
    result = validate()
    assert result["server"] == "FBS-Demo"
    assert result["size"] == 63224
    assert result["catalogue_version"] == 503
    # Honest: obfuscated file cannot prove FBS-Demo is inside it.
    assert result["server_presence_verified"] is False
    assert result["verification"] == "STRUCTURAL_ONLY"
    assert result["largest_current_size"] == 48012
    assert result["previous_catalogue_preserved_in_backup"] is True


def test_rejects_accounts_dat_by_type_field_even_renamed():
    with pytest.raises(ServersDatImportError) as err:
        validate(ACCOUNTS)
    assert err.value.code == "SERVERS_DAT_ACCOUNTS_FILE"


def test_rejects_wrong_filename_hash_size_and_executable():
    with pytest.raises(ServersDatImportError) as err:
        validate(filename="accounts.dat")
    assert err.value.code == "SERVERS_DAT_FILENAME_INVALID"
    with pytest.raises(ServersDatImportError) as err:
        validate(expected_sha256="0" * 64)
    assert err.value.code == "SERVERS_DAT_HASH_MISMATCH"
    with pytest.raises(ServersDatImportError) as err:
        validate(FBS_GENUINE[:4096])
    assert err.value.code == "SERVERS_DAT_SIZE_INVALID"
    raw = b"MZ" + FBS_GENUINE[2:]
    with pytest.raises(ServersDatImportError) as err:
        validate(raw)
    assert err.value.code == "SERVERS_DAT_NOT_A_CATALOGUE"


def test_rejects_forged_header_and_empty_body():
    forged = bytearray(FBS_GENUINE)
    forged[132:132 + len("Servers".encode("utf-16le"))] = "ServerX".encode("utf-16le")
    with pytest.raises(ServersDatImportError) as err:
        validate(bytes(forged))
    assert err.value.code == "SERVERS_DAT_NOT_A_CATALOGUE"
    hollow = FBS_GENUINE[:428] + b"\x00" * (63224 - 428)
    with pytest.raises(ServersDatImportError) as err:
        validate(hollow)
    assert err.value.code == "SERVERS_DAT_NOT_A_CATALOGUE"
    no_copyright = bytearray(FBS_GENUINE)
    no_copyright[4:80] = b"\x00" * 76
    with pytest.raises(ServersDatImportError) as err:
        validate(bytes(no_copyright))
    assert err.value.code == "SERVERS_DAT_NOT_A_CATALOGUE"


def test_target_brand_and_mode_sanity_without_claiming_file_contents():
    with pytest.raises(ServersDatImportError) as err:
        validate(exact_server="Deriv-Demo")
    assert err.value.code == "SERVERS_DAT_TARGET_INVALID"
    with pytest.raises(ServersDatImportError) as err:
        validate(account_mode="LIVE")
    assert err.value.code == "SERVERS_DAT_MODE_MISMATCH"
    # HFM exact servers are HFMarkets*, not HFM*.
    result = validate(broker_brand="HFM", exact_server="HFMarketsGlobal-Demo")
    assert result["server"] == "HFMarketsGlobal-Demo"


def test_smaller_catalogue_guard_and_explicit_override():
    merged_current = genuine_catalogue(86968, version=506, seed=b"merged-live")
    small_upload = genuine_catalogue(21880, version=503, seed=b"small-fbs-only")
    with pytest.raises(ServersDatImportError) as err:
        validate(small_upload, current_raws=[merged_current])
    assert err.value.code == "SERVERS_DAT_WOULD_REMOVE_EXISTING"
    assert err.value.status == 409
    result = validate(small_upload, current_raws=[merged_current], allow_smaller=True)
    assert result["size_ratio_vs_current"] < 0.5
    # The genuine 63,224-byte FBS catalogue passes against the merged
    # 86,968-byte terminal catalogue without any override.
    assert validate(current_raws=[merged_current])["size"] == 63224


def test_install_backs_up_both_locations_and_replaces_atomically(tmp_path):
    for dirname, current in (("Config", CURRENT_CONFIG_SMALL), ("config", CURRENT_CONFIG)):
        folder = tmp_path / dirname
        folder.mkdir()
        (folder / "servers.dat").write_bytes(current)
    digest = hashlib.sha256(FBS_GENUINE).hexdigest()
    result = install_servers_dat(tmp_path, FBS_GENUINE, digest)
    assert result["installed"] is True
    assert result["restart_required"] is True
    assert len(result["backups"]) == 2
    for dirname, current in (("Config", CURRENT_CONFIG_SMALL), ("config", CURRENT_CONFIG)):
        assert (tmp_path / dirname / "servers.dat").read_bytes() == FBS_GENUINE
        backups = list((tmp_path / dirname).glob("servers.dat.bak-*"))
        assert len(backups) == 1
        assert backups[0].read_bytes() == current


def test_install_identical_catalogue_is_noop_without_backup_churn(tmp_path):
    config = tmp_path / "Config"
    config.mkdir()
    (config / "servers.dat").write_bytes(FBS_GENUINE)
    digest = hashlib.sha256(FBS_GENUINE).hexdigest()
    result = install_servers_dat(tmp_path, FBS_GENUINE, digest)
    assert result["backups"] == []
    assert list(config.glob("servers.dat.bak-*")) == []
    assert validate(current_raws=[FBS_GENUINE])["already_installed"] is True

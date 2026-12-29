"""Catalogue status/search honesty tests.

Genuine MT5 servers.dat files are obfuscated: no readable server
labels. Search must return [] for them (never garbage tokens dressed
as servers) while status says a genuine catalogue IS installed.
Readable-label search remains only for legacy readable catalogues.
"""
import hashlib
import struct
from pathlib import Path

from mt5_server_catalog import catalogue_status, search_mt5_servers


def genuine_catalogue(size=63224, version=503, seed=b"fbs"):
    header = bytearray(428)
    struct.pack_into("<I", header, 0, version)
    copyright_bytes = "Copyright 2000-2026, MetaQuotes Ltd.".encode("utf-16le")
    header[4:4 + len(copyright_bytes)] = copyright_bytes
    type_bytes = "Servers".encode("utf-16le")
    header[132:132 + len(type_bytes)] = type_bytes
    body = bytearray()
    counter = 0
    while len(header) + len(body) < size:
        body.extend(hashlib.sha256(seed + counter.to_bytes(4, "little")).digest())
        counter += 1
    return bytes(header) + bytes(body[:size - len(header)])


def write_genuine(root: Path, raw: bytes) -> None:
    config = root / "Config"
    config.mkdir(parents=True)
    (config / "servers.dat").write_bytes(raw)


def write_readable(root: Path, labels: list[str]) -> None:
    config = root / "Config"
    config.mkdir(parents=True)
    payload = "\x00".join(labels).encode("utf-16le")
    (config / "servers.dat").write_bytes(payload)


def test_genuine_obfuscated_catalogue_status_available_but_labels_unreadable(tmp_path):
    write_genuine(tmp_path, genuine_catalogue())
    status = catalogue_status(tmp_path)
    assert status["catalog_available"] is True
    assert status["catalog_status"] == "OBFUSCATED_LABELS_UNREADABLE"
    assert status["labels_readable"] is False
    assert status["catalogues"][0]["genuine"] is True
    assert status["catalogues"][0]["version"] == 503
    assert status["catalogues"][0]["size"] == 63224
    # No invented/garbage server names for any broker or mode.
    for broker in ("FBS", "Exness", "Deriv", "HFM"):
        for mode in ("DEMO", "LIVE"):
            assert search_mt5_servers(broker, mode, broker, terminal_root=tmp_path) == []


def test_missing_and_invalid_catalogue_status(tmp_path):
    status = catalogue_status(tmp_path)
    assert status["catalog_available"] is False
    assert status["catalog_status"] == "CATALOGUE_MISSING"
    write_genuine(tmp_path, b"not a catalogue" * 100)
    status = catalogue_status(tmp_path)
    assert status["catalog_available"] is False
    assert status["catalog_status"] == "CATALOGUE_INVALID"


def test_readable_legacy_catalogue_labels_still_searchable_by_mode(tmp_path):
    write_readable(tmp_path, [
        "FBS-Demo", "FBS-Real", "FBS-Server", "FBS-DemoLive",
        "Exness-MT5Trial5", "Exness-MT5Real7", "Deriv-Demo", "Deriv-Real",
    ])
    status = catalogue_status(tmp_path)
    assert status["catalog_status"] == "READABLE_LABELS"
    assert status["labels_readable"] is True
    assert search_mt5_servers("FBS", "DEMO", "FBS", terminal_root=tmp_path) == ["FBS-Demo"]
    assert search_mt5_servers("FBS", "LIVE", "FBS", terminal_root=tmp_path) == ["FBS-Real"]
    assert search_mt5_servers("Exness", "DEMO", "Exness", terminal_root=tmp_path) == ["Exness-MT5Trial5"]
    assert search_mt5_servers("Exness", "LIVE", "Exness", terminal_root=tmp_path) == ["Exness-MT5Real7"]
    assert search_mt5_servers("FBS", "PAPER", "FBS", terminal_root=tmp_path) == []
    assert search_mt5_servers("FBS", "DEMO", "x" * 97, terminal_root=tmp_path) == []
    assert search_mt5_servers("x" * 65, "DEMO", "x" * 65, terminal_root=tmp_path) == []


def test_fbs_numbered_real_servers_are_mt4_only():
    from mt5_server_catalog import is_mt4_only_server

    for n in range(1, 11):
        assert is_mt4_only_server("FBS", f"FBS-Real-{n}")
        assert is_mt4_only_server("FBS", f"FBSTradingSeychelles-Real-{n}")
    assert is_mt4_only_server("FBS", "FBS-Real-5")
    assert is_mt4_only_server("fbs", "fbs-real-5")
    assert is_mt4_only_server("FBS", "FBSOceania-Real-19")
    assert is_mt4_only_server("FBS", "FBSTradestone-Real-1")
    assert is_mt4_only_server("FBS", "FBSInc2-Real-19")
    assert is_mt4_only_server("FBS", "FBSInc2-Demo2")
    # Typed number beyond measured catalogue: same MT4 naming pattern.
    assert is_mt4_only_server("FBS", "FBS-Real-11")
    # MT5 / both-platform labels and other brokers never match.
    for label in ("FBS-Real", "FBS-Demo", "FBSTradingSeychelles-Real",
                  "FBSTradingSeychelles-Demo", "FBSOceania-Real",
                  "FBSTradestone-Real", "FBSTradestone-Demo"):
        assert not is_mt4_only_server("FBS", label), label
    assert not is_mt4_only_server("DERIV", "FBS-Real-5")
    assert not is_mt4_only_server("FBS", "")


def test_server_label_mode_mismatch_both_ways():
    from mt5_server_catalog import mode_mismatch, server_label_mode

    assert server_label_mode("Exness-MT5Trial10") == "DEMO"
    assert server_label_mode("Exness-MT5Real9") == "LIVE"
    assert server_label_mode("Deriv-Demo") == "DEMO"
    assert server_label_mode("Deriv-Server") == "LIVE"
    assert server_label_mode("DerivSVG-Server-03") == "LIVE"
    assert server_label_mode("HFMarketsGlobal-Demo") == "DEMO"
    assert server_label_mode("HFMarketsGlobal-Live21") == "LIVE"
    assert server_label_mode("FBS-Demo") == "DEMO"
    assert server_label_mode("FBS-Real") == "LIVE"
    # No marker: left to terminal proof, never a mismatch.
    assert server_label_mode("SomeBroker-Server1") is None
    assert not mode_mismatch("SomeBroker-Server1", "DEMO")
    # Both directions refused; matching mode passes.
    assert mode_mismatch("Exness-MT5Trial10", "LIVE")
    assert mode_mismatch("Exness-MT5Real9", "DEMO")
    assert mode_mismatch("DerivSVG-Server", "DEMO")
    assert mode_mismatch("FBS-Demo", "LIVE")
    assert not mode_mismatch("Exness-MT5Trial10", "DEMO")
    assert not mode_mismatch("Exness-MT5Real9", "LIVE")
    assert not mode_mismatch("FBS-Real", "")

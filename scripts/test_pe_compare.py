import importlib.util
import struct
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("pe_compare", ROOT / "scripts" / "linux-host" / "pe-compare.py")
pc = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(pc)


def make_pe(path, body=b"\x01" * 4096, cert=b"\x07" * 64, checksum=0x0777E8B1, trailing=b""):
    head = bytearray(1024)
    head[:2] = b"MZ"
    struct.pack_into("<I", head, 0x3C, 0x80)
    head[0x80:0x84] = b"PE\0\0"
    opt = 0x80 + 24
    struct.pack_into("<H", head, opt, 0x20B)
    struct.pack_into("<I", head, opt + 64, checksum)
    struct.pack_into("<II", head, opt + 112 + 32, len(head) + len(body), len(cert))
    path.write_bytes(bytes(head) + body + cert + trailing)


def test_valid_certificate_table_ends_at_end_of_file(tmp_path):
    f = tmp_path / "a.exe"
    make_pe(f)
    info = pc.pe_info(str(f))
    assert info["format"] == "PE32+" and info["header_checksum"] == "0777E8B1"
    assert info["cert_size"] == 64 and info["bytes_after_cert_end"] == 0


def test_extra_bytes_after_certificate_are_reported(tmp_path):
    a, b = tmp_path / "a.exe", tmp_path / "b.exe"
    make_pe(a)
    make_pe(b, trailing=b"\x00" * 112)
    assert pc.pe_info(str(b))["bytes_after_cert_end"] == 112
    assert pc.compare(str(a), str(b)) == (None, 0)


def test_body_difference_gives_first_offset_and_count(tmp_path):
    a, b = tmp_path / "a.exe", tmp_path / "b.exe"
    make_pe(a)
    make_pe(b, body=b"\x01" * 100 + b"\x02" * 3 + b"\x01" * 3993)
    assert pc.compare(str(a), str(b)) == (1024 + 100, 3)


def test_non_pe_file_is_reported_not_crashed(tmp_path):
    f = tmp_path / "x.bin"
    f.write_bytes(b"hello")
    assert pc.pe_info(str(f))["error"]

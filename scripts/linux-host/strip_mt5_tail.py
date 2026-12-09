#!/usr/bin/env python3
"""Make a signature-verifiable COPY of an MT5 binary that carries the one known 112-byte install tail.

Owner-approved narrow pin (2026-12-09). Facts it rests on (owner output, HANDOFF.md): the new terminal64.exe,
MetaEditor64.exe and metatester64.exe under ~/.mt5 are the MetaQuotes reference file plus ONE identical
112-byte tail; the PE certificate-directory size is raised by 112; with the tail cut and the directory size
put back the copy equals the reference and osslsigncode says "Signature verification: ok".

It does exactly this and nothing else:
  * reads the original read-only; writes only a NEW file (never overwrites, never the same inode as the input)
  * refuses unless the last 112 bytes equal the pinned tail (SHA-256 AND exact bytes) and the PE certificate
    directory ends exactly at the end of the file and its blob dwLength is exactly directory size - 112
  * writes input[:-112] with the directory size reduced by 112
  * runs verify-mt5-signature.sh on the copy (osslsigncode "Signature verification: ok" + signer MetaQuotes Ltd);
    if that fails the copy is removed and the exit code is non-zero
It does not run the finalizer, write an install marker, or delete anything.

Usage: strip_mt5_tail.py --input ORIGINAL --output NEW_COPY
Exit: 0 verified copy written; 2 usage; 3 refused (not the pinned tail / unexpected layout); 4 copy failed verification
"""
from __future__ import annotations

import argparse
import hashlib
import os
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

TAIL_LEN = 112
# The 112 bytes the owner found at the end of terminal64.exe, MetaEditor64.exe and metatester64.exe.
TAIL_HEX = (
    "34ea1d75c0cce310e82148460ac576ce6e24ca223d495784c2fb6a68e7a290e85d13f34beffb87b4013a2f2d2be653ab"
    "8d43b30b36425d8a71aad7d58540a7ff35eb1e76c3cfe00dfb34535107c271c9691ffb53b6c2df0ce21b575517d262ba"
    "8e44ac044854214ebaf3fbf91ad5166e"
)
# SHA-256 of those exact 112 bytes (computed from TAIL_HEX; the owner's message gave the bytes, not a hash).
TAIL_SHA256 = "e1411de98f47f6648bde3153940e6ff26a157c6f957ab247cad1598fffeddf2a"
HELPER = Path(__file__).with_name("verify-mt5-signature.sh")

assert len(bytes.fromhex(TAIL_HEX)) == TAIL_LEN
assert hashlib.sha256(bytes.fromhex(TAIL_HEX)).hexdigest() == TAIL_SHA256


class Refused(Exception):
    pass


def cert_directory(data: bytes) -> tuple[int, int, int]:
    """Return (offset of the Size field, certificate table file offset, directory size)."""
    if len(data) < 0x40 or data[:2] != b"MZ":
        raise Refused("not a PE file (no MZ header)")
    (pe,) = struct.unpack_from("<I", data, 0x3C)
    if pe + 24 > len(data) or data[pe:pe + 4] != b"PE\0\0":
        raise Refused("not a PE file (no PE signature)")
    opt = pe + 24
    (magic,) = struct.unpack_from("<H", data, opt)
    dirs = {0x20B: opt + 112, 0x10B: opt + 96}.get(magic)
    if dirs is None:
        raise Refused("unknown PE optional-header magic %#x" % magic)
    (count,) = struct.unpack_from("<I", data, dirs - 4)
    entry = dirs + 4 * 8
    if count < 5 or entry + 8 > len(data):
        raise Refused("PE has no certificate directory entry")
    cert_off, cert_size = struct.unpack_from("<II", data, entry)
    return entry + 4, cert_off, cert_size


def strip(data: bytes) -> bytes:
    if len(data) <= TAIL_LEN:
        raise Refused("file is not longer than %d bytes" % TAIL_LEN)
    tail = data[-TAIL_LEN:]
    if hashlib.sha256(tail).hexdigest() != TAIL_SHA256 or tail != bytes.fromhex(TAIL_HEX):
        raise Refused("the last %d bytes are NOT the pinned tail (sha256 %s)" % (TAIL_LEN, hashlib.sha256(tail).hexdigest()))
    size_field, cert_off, cert_size = cert_directory(data)
    if cert_off == 0 or cert_off + cert_size != len(data):
        raise Refused("certificate directory (offset %d, size %d) does not end at the file end %d" % (cert_off, cert_size, len(data)))
    original = cert_size - TAIL_LEN
    if original < 8:
        raise Refused("certificate directory is smaller than tail + one certificate header")
    (blob_len,) = struct.unpack_from("<I", data, cert_off)
    if blob_len != original:
        raise Refused("certificate blob length %d is not directory size - %d (%d)" % (blob_len, TAIL_LEN, original))
    out = bytearray(data[:-TAIL_LEN])
    struct.pack_into("<I", out, size_field, original)
    return bytes(out)


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="Create a verified copy of an MT5 exe without the pinned 112-byte tail.")
    ap.add_argument("--input", required=True, type=Path)
    ap.add_argument("--output", required=True, type=Path)
    args = ap.parse_args(argv)
    src, dst = args.input, args.output
    if not src.is_file() or src.is_symlink():
        print("FAIL: input must be a regular file (not a symlink): %s" % src)
        return 2
    if dst.exists() or dst.is_symlink():
        print("FAIL: output already exists; this tool never overwrites: %s" % dst)
        return 2
    if not dst.parent.is_dir():
        print("FAIL: output directory does not exist: %s" % dst.parent)
        return 2
    if os.path.realpath(dst) == os.path.realpath(src):
        print("FAIL: output must not be the input")
        return 2
    try:
        data = src.read_bytes()
        out = strip(data)
    except Refused as exc:
        print("REFUSED: %s" % exc)
        return 3
    fd, tmp_name = tempfile.mkstemp(prefix=".strip-", suffix=".exe", dir=dst.parent)
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(out)
            stream.flush()
            os.fsync(stream.fileno())
        if not HELPER.is_file():
            print("FAIL: verify-mt5-signature.sh is missing; cannot verify the copy")
            return 4
        result = subprocess.run(["bash", str(HELPER), str(tmp)], capture_output=True, text=True)
        if result.returncode != 0:
            print("FAIL: the stripped copy did NOT verify; no output written.")
            print((result.stdout + result.stderr).strip()[-600:])
            return 4
        os.link(tmp, dst)  # atomic, fails if dst appeared meanwhile: never overwrites
    except FileExistsError:
        print("FAIL: output appeared while working; not overwritten: %s" % dst)
        return 2
    finally:
        tmp.unlink(missing_ok=True)
    print("PASS: removed the pinned %d-byte tail (tail sha256 %s)" % (TAIL_LEN, TAIL_SHA256))
    print("PASS: %s verified (osslsigncode Signature verification: ok, MetaQuotes Ltd)" % dst)
    print("copy sha256 %s; original untouched: %s" % (hashlib.sha256(out).hexdigest(), src))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

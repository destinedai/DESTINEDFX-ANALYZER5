#!/usr/bin/env python3
"""READ-ONLY: compare two PE files (e.g. two terminal64.exe) without running Wine or the terminal.

Prints, per file: size, header checksum, certificate-table (Authenticode) offset/size and whether it
ends where the file ends. Then: first differing byte, number of differing bytes, and the extra tail.
Usage: pe-compare.py REFERENCE.exe CANDIDATE.exe
"""
import struct
import sys

CHUNK = 1 << 20


def pe_info(path):
    with open(path, "rb") as handle:
        head = handle.read(4096)
        size = handle.seek(0, 2)
    info = {"path": path, "size": size}
    if head[:2] != b"MZ" or len(head) < 0x40:
        info["error"] = "not an MZ/PE file"
        return info
    pe = struct.unpack_from("<I", head, 0x3C)[0]
    if pe + 24 > len(head) or head[pe:pe + 4] != b"PE\0\0":
        info["error"] = "PE header not found in first 4 KiB"
        return info
    opt = pe + 24
    magic = struct.unpack_from("<H", head, opt)[0]
    info["format"] = {0x10B: "PE32", 0x20B: "PE32+"}.get(magic, hex(magic))
    dirs = opt + (112 if magic == 0x20B else 96)
    if dirs + 40 > len(head):
        info["error"] = "data directories outside first 4 KiB"
        return info
    info["header_checksum"] = "%08X" % struct.unpack_from("<I", head, opt + 64)[0]
    cert_off, cert_size = struct.unpack_from("<II", head, dirs + 32)
    info.update(cert_offset=cert_off, cert_size=cert_size)
    info["cert_end"] = cert_off + cert_size
    info["bytes_after_cert_end"] = size - info["cert_end"] if cert_off else None
    return info


def compare(a, b):
    first = None
    differing = 0
    with open(a, "rb") as fa, open(b, "rb") as fb:
        offset = 0
        while True:
            ca, cb = fa.read(CHUNK), fb.read(CHUNK)
            if not ca or not cb:
                break
            n = min(len(ca), len(cb))
            if ca[:n] != cb[:n]:
                for i in range(n):
                    if ca[i] != cb[i]:
                        differing += 1
                        if first is None:
                            first = offset + i
            offset += n
    return first, differing


def main(argv):
    if len(argv) != 3:
        print(__doc__)
        return 2
    infos = [pe_info(p) for p in argv[1:]]
    for label, info in zip(("REFERENCE", "CANDIDATE"), infos):
        print("== %s" % label)
        for key, value in info.items():
            print("  %-22s %s" % (key, value))
    first, differing = compare(argv[1], argv[2])
    common = min(infos[0]["size"], infos[1]["size"])
    print("== COMPARE")
    print("  size difference        %+d bytes (candidate - reference)" % (infos[1]["size"] - infos[0]["size"]))
    print("  first differing byte   %s" % ("none in the common length" if first is None else "%d (0x%X)" % (first, first)))
    print("  differing bytes        %d of the first %d" % (differing, common))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

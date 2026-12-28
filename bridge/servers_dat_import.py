"""Authenticated servers.dat import validation + atomic install.

No password is accepted, read, logged, or stored anywhere in this flow:
the upload carries only the MT5 server catalogue file plus the exact
broker/mode/server the user is trying to sign in to.

Why structural validation (measured on genuine terminal files, 2026-12-28)
--------------------------------------------------------------------------
Genuine MT5 ``servers.dat`` catalogues are obfuscated: server labels are
NOT readable in the file (a UTF-16/ASCII scan finds only the header
strings plus garbage). Any validation that requires a readable
``FBS-Demo``-style label therefore rejects every genuine catalogue.
What genuine files do share, byte for byte in the header, is:

* offset 0:   little-endian format/version dword (503 and 506 observed
  on servers.dat; high two bytes zero),
* offset 4:   UTF-16LE ``Copyright 2000-YYYY, MetaQuotes Ltd.`` + NUL,
* offsets 80..131: zero padding,
* offset 132: UTF-16LE catalogue type ``Servers`` + NUL
  (``accounts.dat`` carries ``Accounts`` here instead -- that field is
  the reliable discriminator, and accounts.dat must never be imported),
* offsets 148..163 and 176..255: zero padding/reserved,
* body from ~428: high-entropy obfuscated records (entropy > 7.9,
  zero fraction < 3% on every genuine file measured: 21,880 /
  47,220 / 48,012 / 63,224 / 86,968 bytes).

So validation is: exact filename, sane size, client SHA-256 match,
the structural header above, and a non-trivial obfuscated body.
It deliberately does NOT claim the requested server is inside the
file -- that cannot be read from an obfuscated catalogue, and only a
terminal sign-in attempt proves it. Results carry
``server_presence_verified=False`` / ``verification='STRUCTURAL_ONLY'``
unless a readable label happens to be present (legacy readable
catalogues), and callers must surface that honestly.

Superset guard, redesigned for obfuscated files
-----------------------------------------------
Readable-label superset comparison is impossible on genuine files.
The safe replacement is size + preservation, not label theatre:

* An upload smaller than half the largest currently installed genuine
  catalogue is rejected (``SERVERS_DAT_WOULD_REMOVE_EXISTING``): a
  fresh single-broker catalogue that small would very likely drop
  servers the terminal already has (the proven Deriv/Exness lists).
  The authenticated owner may override explicitly with
  ``allow_smaller=True`` after being warned; the app does not send
  that override by default.
* Install is backup-first for every existing catalogue location
  (``Config`` and ``config``), fsync + atomic ``os.replace``, mode
  0o640, newest 3 backups kept -- so the previous proven catalogue is
  always recoverable even if the new file turns out not to contain
  the requested server.
* Identical bytes already installed are a no-op, not a rewrite.

Importing a catalogue only makes sign-in possible; it never
authorizes trading. Entries stay fail-closed behind the bridge broker
proof gate until the exact broker/mode is proven. The app itself never
uploads: the bridge seeds the bundled merged catalogue in-app
(catalogue_seed); this import path is operator recovery only.
"""
from __future__ import annotations

import hashlib
import math
import os
import re
import stat
import struct
import time
from collections import Counter
from pathlib import Path

# Genuine catalogues measured 21,880..86,968 bytes. 8 KiB..4 MiB keeps
# >40x headroom for catalogue growth while refusing truncated files,
# wrong .dat files, and storage abuse on a small terminal host.
MAX_SERVERS_DAT_BYTES = 4 * 1024 * 1024
MIN_SERVERS_DAT_BYTES = 8 * 1024
MAX_BACKUPS = 3
# Upload must be at least this fraction of the largest installed
# genuine catalogue, unless the owner explicitly overrides.
MIN_SIZE_RATIO_VS_CURRENT = 0.5
SERVER_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
LABEL_PATTERN = re.compile(r"(?<![A-Za-z0-9])([A-Za-z0-9][A-Za-z0-9._-]{2,95})(?![A-Za-z0-9])")
DEMO_MARKERS = ("DEMO", "TRIAL", "CONTEST", "PRACTICE")
LIVE_MARKERS = ("REAL", "LIVE")
FORBIDDEN_PREFIXES = (b"MZ", b"\x7fELF", b"PK\x03\x04", b"#!", b"<?xml", b"<html")
# Exact-server label prefixes per broker brand (HFM servers are
# HFMarkets*, e.g. HFMarketsGlobal-Demo). Target sanity only; this
# says nothing about the obfuscated file contents.
BRAND_SERVER_PREFIXES = {
    "FBS": ("FBS",),
    "EXNESS": ("EXNESS",),
    "HFM": ("HFM", "HFMARKETS"),
    "DERIV": ("DERIV",),
}
_COPYRIGHT_RE = re.compile(r"Copyright 2000-(\d{4}), MetaQuotes Ltd\.")
_HEADER_TYPE_OFFSET = 132
_BODY_OFFSET = 256


class ServersDatImportError(Exception):
    """Exact, user-safe import failure. ``code`` is shown in the app."""

    def __init__(self, code: str, message: str, status: int = 422):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status


def readable_labels(raw: bytes) -> set[str]:
    """Readable label scan. On genuine obfuscated catalogues this
    returns header words plus garbage, so it must never be used as a
    presence/superset proof for those files -- only as a positive
    signal on legacy readable catalogues."""
    found: dict[str, str] = {}
    for encoding in ("utf-16le", "utf-16be", "utf-8", "latin-1"):
        decoded = raw.decode(encoding, errors="ignore")
        for match in LABEL_PATTERN.finditer(decoded):
            label = match.group(1).strip("._-")
            if label:
                found.setdefault(label.upper(), label)
    return set(found.values())


def _mode_of(label: str) -> str | None:
    normalized = re.sub(r"[^A-Z0-9]", "", label.upper())
    is_demo = any(marker in normalized for marker in DEMO_MARKERS)
    is_live = any(marker in normalized for marker in LIVE_MARKERS)
    if is_demo == is_live:
        return None
    return "DEMO" if is_demo else "LIVE"


def _utf16le_at(raw: bytes, offset: int, max_chars: int) -> str:
    chunk = raw[offset:offset + max_chars * 2]
    text = chunk.decode("utf-16le", errors="ignore")
    return text.split("\x00", 1)[0]


def parse_servers_dat_header(raw: bytes) -> dict:
    """Structural header check shared by import + catalogue status.

    Returns {genuine, catalogue_type, version, copyright_year, size}
    for a genuine servers.dat; raises ServersDatImportError with an
    exact code otherwise (accounts.dat gets its own code)."""
    if len(raw) < _BODY_OFFSET:
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is too small to be an MT5 servers.dat catalogue.",
        )
    if raw.startswith(FORBIDDEN_PREFIXES):
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue.",
        )
    version = struct.unpack("<I", raw[:4])[0]
    if raw[2:4] != b"\x00\x00" or not 100 <= version <= 9999:
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue (bad header).",
        )
    copyright_text = _utf16le_at(raw, 4, 64)
    match = _COPYRIGHT_RE.fullmatch(copyright_text)
    if match is None or not 2020 <= int(match.group(1)) <= 2099:
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue (missing MetaQuotes header).",
        )
    if any(raw[80:_HEADER_TYPE_OFFSET]) or any(raw[148:164]):
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue (bad header layout).",
        )
    catalogue_type = _utf16le_at(raw, _HEADER_TYPE_OFFSET, 16)
    if catalogue_type == "Accounts":
        raise ServersDatImportError(
            "SERVERS_DAT_ACCOUNTS_FILE",
            "That is accounts.dat, not servers.dat. Never send accounts.dat; "
            "copy Config\\servers.dat from desktop MT5 instead.",
        )
    if catalogue_type != "Servers":
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue (wrong catalogue type).",
        )
    if any(raw[176:_BODY_OFFSET]):
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue (bad header layout).",
        )
    return {
        "genuine": True,
        "catalogue_type": catalogue_type,
        "version": version,
        "copyright_year": int(match.group(1)),
        "size": len(raw),
    }


def _body_is_obfuscated_catalogue(raw: bytes) -> bool:
    body = raw[_BODY_OFFSET:]
    if len(body) < MIN_SERVERS_DAT_BYTES - _BODY_OFFSET:
        return False
    counts = Counter(body)
    if len(counts) < 200:
        return False
    if counts.get(0, 0) / len(body) > 0.10:
        return False
    entropy = -sum((n / len(body)) * math.log2(n / len(body)) for n in counts.values())
    return entropy >= 7.5


def validate_servers_dat(
    raw: bytes,
    *,
    filename: str,
    expected_sha256: str,
    broker_brand: str,
    account_mode: str,
    exact_server: str,
    current_raw: bytes | None = None,
    current_raws: list[bytes] | None = None,
    allow_smaller: bool = False,
) -> dict:
    """Validate an upload structurally. Returns an honest result dict;
    raises ServersDatImportError with exact codes.

    ``server_presence_verified`` is True only when a readable label
    for the exact server is present (legacy readable catalogue). On a
    genuine obfuscated catalogue it is False and
    ``verification == 'STRUCTURAL_ONLY'``: sign-in is the proof."""
    name = (filename or "").strip()
    if name.lower() != "servers.dat" or "/" in name or "\\" in name:
        raise ServersDatImportError(
            "SERVERS_DAT_FILENAME_INVALID",
            "Choose the file named exactly servers.dat from the MT5 Config folder.",
        )
    if not MIN_SERVERS_DAT_BYTES <= len(raw) <= MAX_SERVERS_DAT_BYTES:
        raise ServersDatImportError(
            "SERVERS_DAT_SIZE_INVALID",
            "servers.dat must be between 8 KB and 4 MB.",
            status=413,
        )
    digest = hashlib.sha256(raw).hexdigest()
    if not re.fullmatch(r"[0-9a-fA-F]{64}", (expected_sha256 or "").strip()) or (
        digest.lower() != expected_sha256.strip().lower()
    ):
        raise ServersDatImportError(
            "SERVERS_DAT_HASH_MISMATCH",
            "The uploaded file did not arrive intact. Choose servers.dat again.",
        )
    brand = (broker_brand or "").strip().upper()
    mode = (account_mode or "").strip().upper()
    server = (exact_server or "").strip()
    if brand not in BRAND_SERVER_PREFIXES or mode not in {"DEMO", "LIVE"}:
        raise ServersDatImportError(
            "SERVERS_DAT_TARGET_INVALID", "Broker or Demo/Live mode is invalid."
        )
    if not SERVER_PATTERN.fullmatch(server):
        raise ServersDatImportError(
            "SERVERS_DAT_TARGET_INVALID", "The exact server name is invalid."
        )
    if not any(server.upper().startswith(prefix) for prefix in BRAND_SERVER_PREFIXES[brand]):
        raise ServersDatImportError(
            "SERVERS_DAT_TARGET_INVALID",
            f"{server} does not look like a {brand} server name. "
            "Use the exact server from your broker account.",
        )
    server_mode = _mode_of(server)
    if server_mode is not None and server_mode != mode:
        raise ServersDatImportError(
            "SERVERS_DAT_MODE_MISMATCH",
            f"{server} is a {server_mode} server name, not {mode}. "
            "Check the Demo/Live selection and exact server.",
        )
    header = parse_servers_dat_header(raw)
    if not _body_is_obfuscated_catalogue(raw):
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That servers.dat body is empty or truncated. "
            "Copy it again from a desktop MT5 where the server list has loaded.",
        )

    currents = list(current_raws or [])
    if current_raw:
        currents.append(current_raw)
    current_sizes: list[int] = []
    already_installed = False
    for current in currents:
        if not current:
            continue
        if hashlib.sha256(current).hexdigest() == digest:
            already_installed = True
        try:
            parse_servers_dat_header(current)
        except ServersDatImportError:
            continue
        current_sizes.append(len(current))
    largest_current = max(current_sizes, default=0)
    size_ratio = (len(raw) / largest_current) if largest_current else None
    if (
        largest_current
        and not already_installed
        and not allow_smaller
        and len(raw) < largest_current * MIN_SIZE_RATIO_VS_CURRENT
    ):
        raise ServersDatImportError(
            "SERVERS_DAT_WOULD_REMOVE_EXISTING",
            "That servers.dat is much smaller than the server list already "
            "on the terminal and would likely remove servers that already "
            "work. Export a complete catalogue from a desktop MT5 where "
            "all your brokers' servers are listed.",
            status=409,
        )

    readable_match = next(
        (label for label in readable_labels(raw) if label.casefold() == server.casefold()),
        None,
    )
    return {
        "sha256": digest,
        "size": len(raw),
        "server": server,
        "broker_brand": brand,
        "account_mode": mode,
        "catalogue_version": header["version"],
        "catalogue_type": header["catalogue_type"],
        "labels_readable": readable_match is not None,
        "server_presence_verified": readable_match is not None,
        "verification": "READABLE_LABEL" if readable_match else "STRUCTURAL_ONLY",
        "already_installed": already_installed,
        "current_catalogue_sizes": sorted(current_sizes),
        "largest_current_size": largest_current,
        "size_ratio_vs_current": round(size_ratio, 3) if size_ratio is not None else None,
        "previous_catalogue_preserved_in_backup": bool(current_sizes),
    }


def catalogue_paths(terminal_root: str | Path) -> list[Path]:
    """Every catalogue location mt5_server_catalog reads.

    Wine terminals may carry both ``Config`` and ``config`` directories with
    different catalogues; updating only one can leave login still failing
    SERVER_NOT_FOUND, so an import must update every existing location.
    """
    root = Path(terminal_root)
    existing = [
        root / dirname / "servers.dat"
        for dirname in ("Config", "config")
        if (root / dirname / "servers.dat").is_file()
    ]
    return existing or [root / "Config" / "servers.dat"]


def catalogue_path(terminal_root: str | Path) -> Path:
    return catalogue_paths(terminal_root)[0]


def _install_one(target: Path, raw: bytes, sha256: str) -> str:
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.is_file() and hashlib.sha256(target.read_bytes()).hexdigest() == sha256:
        return ""
    backup_name = ""
    if target.is_file():
        info = target.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ServersDatImportError(
                "SERVERS_DAT_TARGET_UNSAFE",
                "The terminal server list on the host is not a regular file.",
                status=409,
            )
        stamp = time.strftime("%Y%m%d%H%M%S", time.gmtime())
        backup = target.with_name(f"servers.dat.bak-{stamp}-{sha256[:8]}")
        backup.write_bytes(target.read_bytes())
        os.chmod(backup, 0o640)
        backup_name = backup.name
    staging = target.with_name(f".servers.dat.upload-{os.getpid()}-{sha256[:8]}")
    try:
        with open(staging, "wb") as stream:
            stream.write(raw)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(staging, 0o640)
        os.replace(staging, target)
        dir_fd = os.open(target.parent, os.O_DIRECTORY)
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)
    finally:
        if staging.exists():
            staging.unlink()
    backups = sorted(
        target.parent.glob("servers.dat.bak-*"),
        key=lambda path: path.stat().st_mtime,
        reverse=True,
    )
    for stale in backups[MAX_BACKUPS:]:
        stale.unlink(missing_ok=True)
    return backup_name


def install_servers_dat(terminal_root: str | Path, raw: bytes, sha256: str) -> dict:
    """Backup-first atomic install to every existing catalogue location.

    Caller must have validated ``raw`` (including the size guard)
    against the currently installed catalogues."""
    backups = [_install_one(target, raw, sha256) for target in catalogue_paths(terminal_root)]
    return {
        "installed": True,
        "backup": next((name for name in backups if name), ""),
        "backups": [name for name in backups if name],
        "restart_required": True,
    }

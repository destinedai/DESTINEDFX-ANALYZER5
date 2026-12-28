"""Authenticated servers.dat import validation + atomic install.

New module for bridge/servers_dat_import.py (isolated-mask-broker).
No password is accepted, read, logged, or stored anywhere in this flow:
the upload carries only the MT5 server catalogue file plus the exact
broker/mode/server the user is trying to sign in to.

Safety contract
---------------
* Filename must be exactly ``servers.dat`` (case-insensitive, no path).
* Size 1 KiB..16 MiB (same cap as mt5_server_catalog.MAX_CATALOG_BYTES).
* Client-supplied SHA-256 must match the bytes received.
* No known magic header exists for servers.dat in this repo, so none is
  invented. Structural validation instead: reject PE/ELF/ZIP/script
  payloads, require readable UTF-16LE server labels, require the exact
  requested server label, and require its mode marker to match DEMO/LIVE.
* Superset guard: every readable label in the currently installed
  catalogue must still be present in the upload, so importing an FBS
  catalogue can never silently wipe the proven Deriv/Exness/HFM labels
  and break working sign-in.
* Install is backup-first + fsync + atomic os.replace in the same
  directory, mode 0o640, backups pruned to the newest 3 (storage cap).
"""
from __future__ import annotations

import hashlib
import os
import re
import stat
import time
from pathlib import Path

MAX_SERVERS_DAT_BYTES = 16 * 1024 * 1024
MIN_SERVERS_DAT_BYTES = 1024
MAX_BACKUPS = 3
SERVER_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
LABEL_PATTERN = re.compile(r"(?<![A-Za-z0-9])([A-Za-z0-9][A-Za-z0-9._-]{2,95})(?![A-Za-z0-9])")
DEMO_MARKERS = ("DEMO", "TRIAL", "CONTEST", "PRACTICE")
LIVE_MARKERS = ("REAL", "LIVE")
FORBIDDEN_PREFIXES = (b"MZ", b"\x7fELF", b"PK\x03\x04", b"#!", b"<?xml", b"<html")


class ServersDatImportError(Exception):
    """Exact, user-safe import failure. ``code`` is shown in the app."""

    def __init__(self, code: str, message: str, status: int = 422):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status


def readable_labels(raw: bytes) -> set[str]:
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


def validate_servers_dat(
    raw: bytes,
    *,
    filename: str,
    expected_sha256: str,
    broker_brand: str,
    account_mode: str,
    exact_server: str,
    current_raw: bytes | None,
) -> dict:
    """Validate an upload. Returns {sha256, size, labels}; raises exact errors."""
    name = (filename or "").strip()
    if name.lower() != "servers.dat" or "/" in name or "\\" in name:
        raise ServersDatImportError(
            "SERVERS_DAT_FILENAME_INVALID",
            "Choose the file named exactly servers.dat from the MT5 Config folder.",
        )
    if not MIN_SERVERS_DAT_BYTES <= len(raw) <= MAX_SERVERS_DAT_BYTES:
        raise ServersDatImportError(
            "SERVERS_DAT_SIZE_INVALID",
            "servers.dat must be between 1 KB and 16 MB.",
            status=413,
        )
    if raw.startswith(FORBIDDEN_PREFIXES):
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "That file is not an MT5 servers.dat catalogue.",
        )
    digest = hashlib.sha256(raw).hexdigest()
    if not re.fullmatch(r"[0-9a-fA-F]{64}", expected_sha256 or "") or (
        digest.lower() != expected_sha256.strip().lower()
    ):
        raise ServersDatImportError(
            "SERVERS_DAT_HASH_MISMATCH",
            "The uploaded file did not arrive intact. Choose servers.dat again.",
        )
    brand = (broker_brand or "").strip().upper()
    mode = (account_mode or "").strip().upper()
    server = (exact_server or "").strip()
    if brand not in {"FBS", "EXNESS", "HFM", "DERIV"} or mode not in {"DEMO", "LIVE"}:
        raise ServersDatImportError(
            "SERVERS_DAT_TARGET_INVALID", "Broker or Demo/Live mode is invalid."
        )
    if not SERVER_PATTERN.fullmatch(server):
        raise ServersDatImportError(
            "SERVERS_DAT_TARGET_INVALID", "The exact server name is invalid."
        )
    labels = readable_labels(raw)
    if len(labels) < 3:
        raise ServersDatImportError(
            "SERVERS_DAT_NOT_A_CATALOGUE",
            "No readable MT5 server list was found in that file.",
        )
    match = next((label for label in labels if label.casefold() == server.casefold()), None)
    if match is None:
        raise ServersDatImportError(
            "SERVERS_DAT_SERVER_MISSING",
            f"That servers.dat does not contain {server}. "
            "Export it from a desktop MT5 where that exact server is listed.",
        )
    if _mode_of(match) != mode:
        raise ServersDatImportError(
            "SERVERS_DAT_MODE_MISMATCH",
            f"{server} in that file is not a {mode} server.",
        )
    if current_raw:
        current_labels = {label.upper() for label in readable_labels(current_raw)}
        uploaded_labels = {label.upper() for label in labels}
        removed = sorted(current_labels - uploaded_labels)
        if removed:
            raise ServersDatImportError(
                "SERVERS_DAT_WOULD_REMOVE_EXISTING",
                "That servers.dat would remove servers already on the terminal "
                f"({', '.join(removed[:5])}). Export a complete catalogue instead.",
                status=409,
            )
    return {"sha256": digest, "size": len(raw), "labels": sorted(labels), "server": match}


def catalogue_paths(terminal_root: str | Path) -> list[Path]:
    """Every catalogue location mt5_server_catalog.search_mt5_servers reads.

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

    Caller must have validated ``raw`` against the union of current labels.
    """
    backups = [_install_one(target, raw, sha256) for target in catalogue_paths(terminal_root)]
    return {
        "installed": True,
        "backup": next((name for name in backups if name), ""),
        "backups": [name for name in backups if name],
        "restart_required": True,
    }

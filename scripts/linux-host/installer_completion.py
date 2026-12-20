#!/usr/bin/env python3
"""Record and verify successful execution of the pinned MetaQuotes installer."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import stat
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

VERSION = 1
# The one known 112-byte install tail and its pin (see strip_mt5_tail.py and HANDOFF.md PR-04y).
TAIL_LEN = 112
TAIL_SHA256 = "e1411de98f47f6648bde3153940e6ff26a157c6f957ab247cad1598fffeddf2a"
ADOPT_MODE = "tail-pinned-adopt"
ADOPT_FILES = ("terminal", "metaeditor", "metatester")


class CompletionError(RuntimeError):
    pass


def _tail_pinned_hashes(path: Path, uid: int) -> tuple[str, str]:
    """Return (sha256 of the file with the pinned tail removed, sha256 of its last 112 bytes)."""
    _check_file(path, uid, private=False)
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        raise CompletionError(f"cannot securely open MT5 binary: {path.name}") from exc
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != uid:
            raise CompletionError(f"MT5 binary changed during verification: {path.name}")
        data = bytearray()
        while True:
            chunk = os.read(fd, 1024 * 1024)
            if not chunk:
                break
            data.extend(chunk)
    finally:
        os.close(fd)
    if len(data) <= TAIL_LEN:
        raise CompletionError(f"MT5 binary is too short to carry the pinned tail: {path.name}")
    tail = bytes(data[-TAIL_LEN:])
    tail_hash = hashlib.sha256(tail).hexdigest()
    if tail_hash != TAIL_SHA256:
        raise CompletionError(
            f"{path.name} does not end with the pinned 112-byte install tail (sha256 {tail_hash})"
        )
    return hashlib.sha256(bytes(data[:-TAIL_LEN])).hexdigest(), tail_hash


def _adoption_manifest(manifest: Path, uid: int) -> dict[str, Any]:
    value = _read_private_json(manifest, uid)
    if value.get("version") != VERSION or value.get("mode") != ADOPT_MODE:
        raise CompletionError("installer adoption record is not a tail-pinned adoption record")
    exit_code = value.get("installer_exit_code")
    if not isinstance(exit_code, int) or isinstance(exit_code, bool) or exit_code < 0:
        raise CompletionError("installer adoption record has no real installer exit code")
    if value.get("tail_pin_sha256") != TAIL_SHA256 or value.get("tail_bytes") != TAIL_LEN:
        raise CompletionError("installer adoption record does not carry the approved tail pin")
    files = value.get("files")
    if not isinstance(files, dict) or sorted(files) != sorted(ADOPT_FILES):
        raise CompletionError("installer adoption record does not list the three MetaQuotes binaries")
    return value


def _adoption_checks(
    value: dict[str, Any],
    provenance: Path,
    files: dict[str, Path],
) -> str:
    uid = os.geteuid()
    provenance_hash = _validate_provenance(provenance, uid)
    if value.get("provenance_path") != str(provenance.resolve()):
        raise CompletionError("MetaQuotes provenance path no longer matches the adoption record")
    if value.get("provenance_sha256") != provenance_hash:
        raise CompletionError("MetaQuotes provenance changed since the adoption record was written")
    if sorted(files) != sorted(ADOPT_FILES):
        raise CompletionError("all three MetaQuotes binaries are required for adoption")
    for name in ADOPT_FILES:
        path = files[name]
        entry = value["files"][name]
        if not isinstance(entry, dict) or entry.get("signature") != "verified":
            raise CompletionError(f"{name} has no verified MetaQuotes signature in the adoption record")
        if entry.get("path") != str(path.resolve()):
            raise CompletionError(f"{name} path no longer matches the adoption record")
        stripped_hash, _ = _tail_pinned_hashes(path, uid)
        if entry.get("stripped_sha256") != stripped_hash:
            raise CompletionError(f"{name} content changed since the adoption record was written")
    return provenance_hash


def record_adoption(
    manifest: Path,
    provenance: Path,
    files: dict[str, Path],
    installer_exit_code: int,
    signature_proofs: dict[str, str],
) -> dict[str, Any]:
    """Record a real installer run that exited nonzero but left the exact pinned-tail MetaQuotes binaries.

    It never claims a successful installer exit and never accepts a file without the pinned tail.
    """
    if isinstance(installer_exit_code, bool) or not isinstance(installer_exit_code, int) or installer_exit_code < 0:
        raise CompletionError("the real installer exit code is required")
    if sorted(signature_proofs) != sorted(ADOPT_FILES) or any(
        signature_proofs[name] != "verified" for name in ADOPT_FILES
    ):
        raise CompletionError("every MetaQuotes binary needs a verified signature before adoption")
    uid = os.geteuid()
    provenance_hash = _validate_provenance(provenance, uid)
    _validate_manifest_parent(manifest.parent, uid)
    entries: dict[str, Any] = {}
    for name in ADOPT_FILES:
        path = files[name]
        stripped_hash, tail_hash = _tail_pinned_hashes(path, uid)
        entries[name] = {
            "path": str(path.resolve()),
            "current_sha256": _fingerprint(path, uid, private=False),
            "stripped_sha256": stripped_hash,
            "tail_sha256": tail_hash,
            "signature": "verified",
        }
    value = {
        "version": VERSION,
        "mode": ADOPT_MODE,
        "installer_exit_code": installer_exit_code,
        "completed_at_utc": datetime.now(timezone.utc).isoformat(),
        "provenance_path": str(provenance.resolve()),
        "provenance_sha256": provenance_hash,
        "tail_pin_sha256": TAIL_SHA256,
        "tail_bytes": TAIL_LEN,
        "files": entries,
    }
    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", prefix=f".{manifest.name}.", suffix=".tmp",
            dir=manifest.parent, delete=False,
        ) as stream:
            temporary = Path(stream.name)
            os.fchmod(stream.fileno(), 0o600)
            json.dump(value, stream, sort_keys=True, separators=(",", ":"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, manifest)
    finally:
        if temporary:
            temporary.unlink(missing_ok=True)
    return value


def verify_adoption(manifest: Path, provenance: Path, files: dict[str, Path]) -> dict[str, Any]:
    uid = os.geteuid()
    value = _adoption_manifest(manifest, uid)
    _adoption_checks(value, provenance, files)
    return value


def _check_file(path: Path, uid: int, *, private: bool) -> os.stat_result:
    try:
        info = path.lstat()
    except OSError as exc:
        raise CompletionError(f"installer artifact is unavailable: {path.name}") from exc
    if not stat.S_ISREG(info.st_mode) or path.is_symlink() or info.st_uid != uid:
        raise CompletionError(f"installer artifact type or owner is unsafe: {path.name}")
    if private and info.st_mode & 0o077:
        raise CompletionError(f"installer metadata permissions are unsafe: {path.name}")
    return info


def _fingerprint(path: Path, uid: int, *, private: bool) -> str:
    _check_file(path, uid, private=private)
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        raise CompletionError(f"cannot securely open installer artifact: {path.name}") from exc
    digest = hashlib.sha256()
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != uid:
            raise CompletionError(f"installer artifact changed during verification: {path.name}")
        if private and info.st_mode & 0o077:
            raise CompletionError(f"installer metadata permissions changed: {path.name}")
        while True:
            chunk = os.read(fd, 1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    finally:
        os.close(fd)
    return digest.hexdigest()


def _read_private_json(path: Path, uid: int) -> dict[str, Any]:
    _check_file(path, uid, private=True)
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        raise CompletionError("installer completion record cannot be opened safely") from exc
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != uid or info.st_mode & 0o077:
            raise CompletionError("installer completion record changed during verification")
        raw = bytearray()
        while True:
            part = os.read(fd, 65536)
            if not part:
                break
            raw.extend(part)
            if len(raw) > 65536:
                raise CompletionError("installer completion record exceeds the size limit")
        value = json.loads(raw.decode("utf-8"))
    except (UnicodeError, ValueError) as exc:
        raise CompletionError("installer completion record is malformed") from exc
    finally:
        os.close(fd)
    if not isinstance(value, dict):
        raise CompletionError("installer completion record must be an object")
    return value


def _validate_provenance(provenance: Path, uid: int) -> str:
    digest = _fingerprint(provenance, uid, private=True)
    try:
        raw = provenance.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError) as exc:
        raise CompletionError("MetaQuotes provenance is unavailable") from exc
    if (
        "authenticode_status=verified" not in raw
        or "authenticode_signer=MetaQuotes Ltd" not in raw
    ):
        raise CompletionError("MetaQuotes Authenticode provenance is not verified")
    return digest


def _validate_manifest_parent(parent: Path, uid: int) -> None:
    try:
        info = parent.lstat()
        resolved = parent.resolve(strict=True)
    except OSError as exc:
        raise CompletionError("installer completion directory is unavailable") from exc
    if (
        not stat.S_ISDIR(info.st_mode)
        or parent.is_symlink()
        or info.st_uid != uid
        or info.st_mode & 0o077
        or resolved != Path(os.path.abspath(parent))
    ):
        raise CompletionError("installer completion directory must be owner-private and non-symlinked")


def record_completion(
    manifest: Path,
    provenance: Path,
    terminal: Path,
    metaeditor: Path,
    mode: str,
    exit_code: int,
) -> dict[str, Any]:
    if mode not in {"gui", "headless"} or exit_code != 0:
        raise CompletionError("installer completion requires successful GUI/headless setup exit")
    uid = os.geteuid()
    provenance_hash = _validate_provenance(provenance, uid)
    terminal_hash = _fingerprint(terminal, uid, private=False)
    editor_hash = _fingerprint(metaeditor, uid, private=False)
    _validate_manifest_parent(manifest.parent, uid)
    value = {
        "version": VERSION,
        "mode": mode,
        "installer_exit_code": 0,
        "completed_at_utc": datetime.now(timezone.utc).isoformat(),
        "provenance_path": str(provenance.resolve()),
        "provenance_sha256": provenance_hash,
        "terminal_path": str(terminal.resolve()),
        "terminal_sha256": terminal_hash,
        "metaeditor_path": str(metaeditor.resolve()),
        "metaeditor_sha256": editor_hash,
    }
    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", prefix=f".{manifest.name}.", suffix=".tmp",
            dir=manifest.parent, delete=False,
        ) as stream:
            temporary = Path(stream.name)
            os.fchmod(stream.fileno(), 0o600)
            json.dump(value, stream, sort_keys=True, separators=(",", ":"))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, manifest)
    finally:
        if temporary:
            temporary.unlink(missing_ok=True)
    return value


def verify_completion(
    manifest: Path,
    provenance: Path,
    terminal: Path,
    metaeditor: Path,
) -> dict[str, Any]:
    uid = os.geteuid()
    value = _read_private_json(manifest, uid)
    if value.get("version") != VERSION or value.get("installer_exit_code") != 0:
        raise CompletionError("installer completion record does not prove a successful supported install")
    if value.get("mode") not in {"gui", "headless"}:
        raise CompletionError("installer completion mode is invalid")
    checks = (
        ("provenance", provenance, "provenance_path", "provenance_sha256", True),
        ("terminal", terminal, "terminal_path", "terminal_sha256", False),
        ("MetaEditor", metaeditor, "metaeditor_path", "metaeditor_sha256", False),
    )
    for label, path, path_key, hash_key, private in checks:
        fingerprint = _fingerprint(path, uid, private=private)
        if value.get(path_key) != str(path.resolve()) or value.get(hash_key) != fingerprint:
            raise CompletionError(f"{label} no longer matches the successful installer record")
    _validate_provenance(provenance, uid)
    return value


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("record", "verify"):
        cmd = commands.add_parser(name)
        cmd.add_argument("--manifest", type=Path, required=True)
        cmd.add_argument("--provenance", type=Path, required=True)
        cmd.add_argument("--terminal", type=Path, required=True)
        cmd.add_argument("--metaeditor", type=Path, required=True)
    record = commands.choices["record"]
    record.add_argument("--mode", choices=("gui", "headless"), required=True)
    record.add_argument("--exit-code", type=int, required=True)
    for name in ("verify-adoption",):
        cmd = commands.add_parser(name)
        cmd.add_argument("--manifest", type=Path, required=True)
        cmd.add_argument("--provenance", type=Path, required=True)
        cmd.add_argument("--terminal", type=Path, required=True)
        cmd.add_argument("--metaeditor", type=Path, required=True)
        cmd.add_argument("--metatester", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "record":
            record_completion(
                args.manifest, args.provenance, args.terminal, args.metaeditor,
                args.mode, args.exit_code,
            )
            print("PASS: successful installer completion recorded against exact artifacts")
        elif args.command == "verify-adoption":
            value = verify_adoption(
                args.manifest, args.provenance,
                {"terminal": args.terminal, "metaeditor": args.metaeditor, "metatester": args.metatester},
            )
            print(
                "PASS: tail-pinned adoption record verified "
                f"(real installer exit {value['installer_exit_code']}, 3 signed MetaQuotes binaries)"
            )
        else:
            value = verify_completion(args.manifest, args.provenance, args.terminal, args.metaeditor)
            print(f"PASS: installer completion record verified ({value['mode']})")
    except (CompletionError, OSError, ValueError, TypeError) as exc:
        print(f"FAIL: installer completion ({exc})")
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

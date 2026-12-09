#!/usr/bin/env python3
"""Identify the exact loopback Management API process that owns port 8010.

The helper never signals processes. It allows startup to adopt an already-running
API only when the listening socket, effective UID, Python executable, Uvicorn
entrypoint, ASGI target, bind host and port all match this Codespaces runtime.
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path
from typing import Iterable


class ListenerOwnershipError(RuntimeError):
    pass


def _listener_inodes(net_files: Iterable[Path], port: int) -> set[str]:
    found: set[str] = set()
    for net_file in net_files:
        try:
            rows = net_file.read_text(encoding="ascii").splitlines()[1:]
        except OSError:
            continue
        for row in rows:
            columns = row.split()
            if len(columns) < 10 or columns[3] != "0A":
                continue
            try:
                local_port = int(columns[1].rsplit(":", 1)[1], 16)
            except (ValueError, IndexError):
                continue
            if local_port == port and columns[9].isdigit():
                found.add(columns[9])
    return found


def _process_uid(status_file: Path) -> int | None:
    try:
        line = next(x for x in status_file.read_text(encoding="ascii").splitlines()
                    if x.startswith("Uid:"))
        return int(line.split()[2])
    except (OSError, ValueError, IndexError, StopIteration):
        return None


def _owns_inode(fd_dir: Path, inodes: set[str]) -> bool:
    try:
        entries = list(fd_dir.iterdir())
    except OSError:
        return False
    for fd in entries:
        try:
            target = os.readlink(fd)
        except OSError:
            continue
        if target.startswith("socket:[") and target.endswith("]"):
            if target[8:-1] in inodes:
                return True
    return False


def _argv(path: Path) -> list[str]:
    try:
        return [x.decode("utf-8", "replace")
                for x in path.read_bytes().split(b"\0") if x]
    except OSError:
        return []


def _matches_management_api(
    process_dir: Path,
    expected_uid: int,
    expected_python: Path,
    expected_uvicorn: Path,
    expected_cwd: Path,
) -> bool:
    pid = process_dir.name
    if not pid.isdigit() or _process_uid(process_dir / "status") != expected_uid:
        return False
    args = _argv(process_dir / "cmdline")
    if len(args) < 3:
        return False
    try:
        executable = os.path.realpath(process_dir / "exe")
        python_arg = os.path.realpath(args[0])
        uvicorn_arg = os.path.realpath(args[1])
        process_cwd = os.path.realpath(process_dir / "cwd")
    except (OSError, ValueError):
        return False
    if (
        executable != os.path.realpath(expected_python)
        or python_arg != os.path.realpath(expected_python)
        or uvicorn_arg != os.path.realpath(expected_uvicorn)
        or process_cwd != os.path.realpath(expected_cwd)
        or args[2] != "app.main:app"
    ):
        return False

    def option_value(option: str) -> str | None:
        try:
            return args[args.index(option) + 1]
        except (ValueError, IndexError):
            return None

    return option_value("--host") == "127.0.0.1" and option_value("--port") == "8010"


def find_management_api_listener(
    proc_root: Path = Path("/proc"),
    *,
    port: int = 8010,
    expected_uid: int,
    expected_python: Path,
    expected_uvicorn: Path,
    expected_cwd: Path,
) -> int | None:
    """Return the only verified listener PID, None if the port is free.

    Raise ListenerOwnershipError when the port is occupied by an unknown process
    or when more than one process appears to own the verified API listener.
    """
    if port != 8010:
        raise ValueError("Only the private Management API port 8010 is supported")
    net_files = (proc_root / "net" / "tcp", proc_root / "net" / "tcp6")
    inodes = _listener_inodes(net_files, port)
    if not inodes:
        return None

    owners: set[int] = set()
    for entry in proc_root.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            if _owns_inode(entry / "fd", inodes):
                owners.add(int(entry.name))
        except OSError:
            continue

    matched = [
        pid for pid in owners
        if _matches_management_api(
            proc_root / str(pid), expected_uid, expected_python, expected_uvicorn,
            expected_cwd,
        )
    ]
    if len(matched) == 1 and len(owners) == 1:
        return matched[0]
    if not owners:
        raise ListenerOwnershipError(
            "port 8010 is occupied, but its listener process could not be verified"
        )
    if len(matched) > 1 or len(owners) > 1:
        raise ListenerOwnershipError(
            "port 8010 has multiple listener owners; refusing ambiguous adoption"
        )
    raise ListenerOwnershipError(
        "port 8010 is occupied by a process that is not this Codespaces Management API"
    )


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    find = sub.add_parser("find")
    find.add_argument("--port", type=int, default=8010)
    find.add_argument("--uid", type=int, required=True)
    find.add_argument("--python", type=Path, required=True)
    find.add_argument("--uvicorn", type=Path, required=True)
    find.add_argument("--cwd", type=Path, required=True)
    find.add_argument("--proc-root", type=Path, default=Path("/proc"))
    args = parser.parse_args()

    try:
        pid = find_management_api_listener(
            args.proc_root,
            port=args.port,
            expected_uid=args.uid,
            expected_python=args.python,
            expected_uvicorn=args.uvicorn,
            expected_cwd=args.cwd,
        )
    except (OSError, ListenerOwnershipError, ValueError) as exc:
        print(f"FAIL: Management API listener verification ({exc})", file=__import__("sys").stderr)
        return 2
    if pid is None:
        return 1
    print(pid)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

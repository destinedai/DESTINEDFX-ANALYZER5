from __future__ import annotations

import importlib.util
from pathlib import Path

MODULE = Path(__file__).with_name("management_api_process.py")
SPEC = importlib.util.spec_from_file_location("management_api_process", MODULE)
management = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(management)


def _fixture(tmp_path: Path, *, pid: int = 501, uid: int = 1000,
             app_target: str = "app.main:app", host: str = "127.0.0.1",
             port: str = "8010", inode: int = 12345):
    proc_root = tmp_path / "proc"
    net = proc_root / "net"
    net.mkdir(parents=True)
    (net / "tcp").write_text(
        "  sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
        f"   0: 0100007F:1F4A 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 {inode}\n",
        encoding="ascii",
    )
    (net / "tcp6").write_text("", encoding="ascii")

    bin_dir = tmp_path / "management-venv" / "bin"
    bin_dir.mkdir(parents=True)
    python = bin_dir / "python"
    uvicorn = bin_dir / "uvicorn"
    backend = tmp_path / "backend"
    backend.mkdir()
    python.write_text("#!/bin/sh\n", encoding="utf-8")
    uvicorn.write_text("#!/bin/sh\n", encoding="utf-8")
    process = proc_root / str(pid)
    (process / "fd").mkdir(parents=True)
    (process / "status").write_text(
        f"Name:\tpython\nUid:\t{uid}\t{uid}\t{uid}\t{uid}\n",
        encoding="ascii",
    )
    argv = [
        str(python), str(uvicorn), app_target,
        "--host", host, "--port", port,
        "--no-proxy-headers", "--timeout-keep-alive", "5",
    ]
    (process / "cmdline").write_bytes(b"\0".join(x.encode() for x in argv) + b"\0")
    (process / "exe").symlink_to(python)
    (process / "cwd").symlink_to(backend)
    (process / "fd" / "7").symlink_to(f"socket:[{inode}]")
    return proc_root, python, uvicorn


def test_existing_management_api_listener_is_adopted_only_with_exact_identity(tmp_path):
    proc_root, python, uvicorn = _fixture(tmp_path)
    assert management.find_management_api_listener(
        proc_root, expected_uid=1000,
        expected_python=python, expected_uvicorn=uvicorn,
        expected_cwd=tmp_path / "backend",
    ) == 501


def test_no_listener_returns_none_without_starting_a_duplicate(tmp_path):
    proc_root, python, uvicorn = _fixture(tmp_path)
    (proc_root / "net" / "tcp").write_text(
        "  sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n",
        encoding="ascii",
    )
    assert management.find_management_api_listener(
        proc_root, expected_uid=1000,
        expected_python=python, expected_uvicorn=uvicorn,
            expected_cwd=tmp_path / "backend",
    ) is None


def test_unrelated_listener_on_8010_is_never_adopted(tmp_path):
    proc_root, python, uvicorn = _fixture(tmp_path, app_target="other.app:application")
    try:
        management.find_management_api_listener(
            proc_root, expected_uid=1000,
            expected_python=python, expected_uvicorn=uvicorn,
            expected_cwd=tmp_path / "backend",
        )
    except management.ListenerOwnershipError as exc:
        assert "not this Codespaces Management API" in str(exc)
    else:
        raise AssertionError("unrelated listener must not be adopted")


def test_management_api_owner_and_bind_address_are_verified(tmp_path):
    proc_root, python, uvicorn = _fixture(tmp_path, uid=1001)
    try:
        management.find_management_api_listener(
            proc_root, expected_uid=1000,
            expected_python=python, expected_uvicorn=uvicorn,
            expected_cwd=tmp_path / "backend",
        )
    except management.ListenerOwnershipError:
        pass
    else:
        raise AssertionError("wrong UID listener must not be adopted")

    proc_root, python, uvicorn = _fixture(
        tmp_path / "other-host", host="0.0.0.0"
    )
    try:
        management.find_management_api_listener(
            proc_root, expected_uid=1000,
            expected_python=python, expected_uvicorn=uvicorn,
            expected_cwd=tmp_path / "other-host" / "backend",
        )
    except management.ListenerOwnershipError:
        pass
    else:
        raise AssertionError("non-loopback API listener must not be adopted")


def test_multiple_owners_of_port_8010_are_rejected(tmp_path):
    proc_root, python, uvicorn = _fixture(tmp_path)
    second = proc_root / "502"
    (second / "fd").mkdir(parents=True)
    (second / "status").write_text(
        "Name:\tpython\nUid:\t1000\t1000\t1000\t1000\n",
        encoding="ascii",
    )
    argv = [
        str(python), str(uvicorn), "app.main:app",
        "--host", "127.0.0.1", "--port", "8010",
    ]
    (second / "cmdline").write_bytes(b"\0".join(x.encode() for x in argv) + b"\0")
    (second / "exe").symlink_to(python)
    (second / "cwd").symlink_to(tmp_path / "backend")
    (second / "fd" / "8").symlink_to("socket:[12345]")
    try:
        management.find_management_api_listener(
            proc_root, expected_uid=1000,
            expected_python=python, expected_uvicorn=uvicorn,
            expected_cwd=tmp_path / "backend",
        )
    except management.ListenerOwnershipError as exc:
        assert "multiple listener owners" in str(exc)
    else:
        raise AssertionError("multiple listener owners must be rejected")

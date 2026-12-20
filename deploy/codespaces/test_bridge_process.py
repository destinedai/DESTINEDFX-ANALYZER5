from __future__ import annotations
import importlib.util
from pathlib import Path

MODULE=Path(__file__).with_name("bridge_process.py")
SPEC=importlib.util.spec_from_file_location("bridge_process",MODULE)
bridge=importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(bridge)

def fixture(tmp_path: Path, *, uid=1000, app="asgi:app", host="127.0.0.1", port="8000", inode=12345):
    root=tmp_path/"proc"; net=root/"net"; net.mkdir(parents=True)
    (net/"tcp").write_text(
      "sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
      f"0: 0100007F:1F40 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 {inode}\n",
      encoding="ascii")
    (net/"tcp6").write_text("",encoding="ascii")
    bindir=tmp_path/"venv/bin"; bindir.mkdir(parents=True)
    python=bindir/"python"; python.write_text("#!/bin/sh\n",encoding="utf-8")
    cwd=tmp_path/"bridge"; cwd.mkdir()
    p=root/"801"; (p/"fd").mkdir(parents=True)
    (p/"status").write_text(f"Name:\tpython\nUid:\t{uid}\t{uid}\t{uid}\t{uid}\n",encoding="ascii")
    args=[str(python),"-m","uvicorn",app,"--host",host,"--port",port,"--no-proxy-headers","--timeout-keep-alive","5"]
    (p/"cmdline").write_bytes(b"\0".join(x.encode() for x in args)+b"\0")
    (p/"exe").symlink_to(python); (p/"cwd").symlink_to(cwd)
    (p/"fd/7").symlink_to(f"socket:[{inode}]")
    return root,python,cwd

def test_adopts_only_exact_bridge_listener(tmp_path):
    root,python,cwd=fixture(tmp_path)
    assert bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd)==801

def test_no_listener_returns_none(tmp_path):
    root,python,cwd=fixture(tmp_path)
    (root/"net/tcp").write_text("sl local_address rem_address st inode\n",encoding="ascii")
    assert bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd) is None

def test_rejects_non_bridge_listener_and_wrong_uid(tmp_path):
    root,python,cwd=fixture(tmp_path,app="other:app")
    try: bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd)
    except bridge.ListenerOwnershipError: pass
    else: raise AssertionError("unrelated port-8000 process must not be adopted")
    root,python,cwd=fixture(tmp_path/"wrong-uid",uid=1001)
    try: bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd)
    except bridge.ListenerOwnershipError: pass
    else: raise AssertionError("wrong UID must not be adopted")

def test_rejects_wrong_bind_and_ambiguous_owners(tmp_path):
    root,python,cwd=fixture(tmp_path,host="0.0.0.0")
    try: bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd)
    except bridge.ListenerOwnershipError: pass
    else: raise AssertionError("non-loopback Bridge must not be adopted")
    root,python,cwd=fixture(tmp_path/"ambiguous")
    p=root/"802"; (p/"fd").mkdir(parents=True)
    (p/"status").write_text("Uid:\t1000\t1000\t1000\t1000\n",encoding="ascii")
    args=[str(python),"-m","uvicorn","asgi:app","--host","127.0.0.1","--port","8000"]
    (p/"cmdline").write_bytes(b"\0".join(x.encode() for x in args)+b"\0")
    (p/"exe").symlink_to(python); (p/"cwd").symlink_to(cwd); (p/"fd/8").symlink_to("socket:[12345]")
    try: bridge.find_bridge_listener(root,expected_uid=1000,expected_python=python,expected_cwd=cwd)
    except bridge.ListenerOwnershipError as e: assert "multiple" in str(e)
    else: raise AssertionError("ambiguous listener owners must be rejected")

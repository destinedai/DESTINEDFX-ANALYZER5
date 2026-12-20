#!/usr/bin/env python3
"""Read-only exact owner check for the loopback Codespaces Bridge listener."""
from __future__ import annotations
import argparse, os, sys
from pathlib import Path

class ListenerOwnershipError(RuntimeError):
    pass

def listener_inodes(root: Path, port: int = 8000) -> set[str]:
    found=set()
    for table in (root/"net/tcp", root/"net/tcp6"):
        try: rows=table.read_text(encoding="ascii").splitlines()[1:]
        except OSError: continue
        for row in rows:
            c=row.split()
            if len(c)<10 or c[3]!="0A": continue
            try: p=int(c[1].rsplit(":",1)[1],16)
            except (ValueError,IndexError): continue
            if p==port and c[9].isdigit(): found.add(c[9])
    return found

def uid_of(p: Path):
    try:
        line=next(x for x in (p/"status").read_text(encoding="ascii").splitlines() if x.startswith("Uid:"))
        return int(line.split()[2])
    except (OSError,ValueError,IndexError,StopIteration): return None

def argv_of(p: Path):
    try: return [x.decode("utf-8","replace") for x in (p/"cmdline").read_bytes().split(b"\0") if x]
    except OSError: return []

def owns(p: Path, inodes: set[str]) -> bool:
    try:
        for fd in (p/"fd").iterdir():
            try: target=os.readlink(fd)
            except OSError: continue
            if target.startswith("socket:[") and target.endswith("]") and target[8:-1] in inodes: return True
    except OSError: pass
    return False

def find_bridge_listener(root: Path=Path("/proc"), *, expected_uid: int,
                         expected_python: Path, expected_cwd: Path):
    inodes=listener_inodes(root)
    if not inodes: return None
    owners={int(p.name) for p in root.iterdir() if p.name.isdigit() and owns(p,inodes)}
    matches=[]
    for pid in owners:
        p=root/str(pid); a=argv_of(p)
        try:
            exact=(uid_of(p)==expected_uid
                and os.path.realpath(p/"exe")==os.path.realpath(expected_python)
                and len(a)>=8 and os.path.realpath(a[0])==os.path.realpath(expected_python)
                and a[1:4]==["-m","uvicorn","asgi:app"]
                and os.path.realpath(p/"cwd")==os.path.realpath(expected_cwd))
            def option(name):
                try: return a[a.index(name)+1]
                except (ValueError,IndexError): return None
            exact=exact and option("--host")=="127.0.0.1" and option("--port")=="8000"
        except (OSError,ValueError): exact=False
        if exact: matches.append(pid)
    if len(owners)==1 and len(matches)==1: return matches[0]
    if len(owners)>1: raise ListenerOwnershipError("port 8000 has multiple listener owners")
    raise ListenerOwnershipError("port 8000 is occupied by a non-matching process")

def main():
    p=argparse.ArgumentParser()
    sub=p.add_subparsers(dest="command",required=True)
    f=sub.add_parser("find")
    f.add_argument("--uid",type=int,required=True)
    f.add_argument("--python",type=Path,required=True)
    f.add_argument("--cwd",type=Path,required=True)
    f.add_argument("--proc-root",type=Path,default=Path("/proc"))
    a=p.parse_args()
    try: pid=find_bridge_listener(a.proc_root,expected_uid=a.uid,expected_python=a.python,expected_cwd=a.cwd)
    except (OSError,ListenerOwnershipError,ValueError) as e:
        print(f"FAIL: Bridge listener verification ({e})",file=sys.stderr); return 2
    if pid is None: return 1
    print(pid); return 0

if __name__=="__main__": raise SystemExit(main())

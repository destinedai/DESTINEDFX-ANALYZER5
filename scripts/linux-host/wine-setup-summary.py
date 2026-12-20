#!/usr/bin/env python3
"""Summarise a Wine log from the MT5 setup run (WINEDEBUG=err+all,+loaddll,+seh,+winhttp,+process).
Prints: syscall-fault returns by caller ip, network (winhttp/wininet/secur32) lines or NONE,
process-creation lines, and the last lines of the log. Facts only; it does not name a cause.
Usage: wine-setup-summary.py LOG"""
import collections, re, sys
FAULT = re.compile(r'handle_syscall_fault.*?returning to user mode ip=([0-9A-Fa-f]+)\s+ret=([0-9A-Fa-f]+)')
NET = re.compile(r':(winhttp|wininet|secur32|schannel|crypt32|dnsapi|ws2_32):', re.I)
PROC = re.compile(r'CreateProcess|start_process|ExitProcess|:process:', re.I)
def summarise(text):
    lines = text.splitlines()
    faults = collections.Counter()
    for l in lines:
        m = FAULT.search(l)
        if m:
            faults[(m.group(1).lstrip("0").lower(), m.group(2))] += 1
    net = [l for l in lines if NET.search(l)]
    proc = [l for l in lines if PROC.search(l)]
    out = [f"lines: {len(lines)}", "", "== syscall faults returned to user code (ip, status): count"]
    out += [f"  {ip} {st}: {n}" for (ip, st), n in faults.most_common(20)] or ["  NONE"]
    out += ["", f"== network lines (winhttp/wininet/secur32/...): {len(net)}"]
    out += ["  " + l[:220] for l in net[:15] + (["  ..."] if len(net) > 30 else []) + net[-15:]] if net else ["  NONE"]
    out += ["", f"== process lines: {len(proc)} (last 10)"] + ["  " + l[:220] for l in proc[-10:]]
    out += ["", "== last 15 lines"] + ["  " + l[:220] for l in lines[-15:]]
    return "\n".join(out)
if __name__ == "__main__":
    if len(sys.argv) != 2:
        print(__doc__); sys.exit(2)
    print(summarise(open(sys.argv[1], errors="replace").read()))

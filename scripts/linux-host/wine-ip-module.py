#!/usr/bin/env python3
"""Which module holds an address? Reads a Wine log made with WINEDEBUG=+loaddll and prints the module
whose load base is the highest one at or below the address. Usage: wine-ip-module.py LOG ADDR [ADDR...]"""
import re, sys
LOAD = re.compile(r'Loaded L?"([^"]+)" at ([0-9A-Fa-f]+): (\w+)')
def modules(text):
    return sorted({int(m.group(2), 16): (m.group(1), m.group(3)) for m in LOAD.finditer(text)}.items())
def find(mods, addr):
    best = None
    for base, info in mods:
        if base <= addr:
            best = (base, info)
    return best
def main(argv):
    if len(argv) < 3:
        print(__doc__); return 2
    mods = modules(open(argv[1], errors="replace").read())
    if not mods:
        print("NO 'Loaded ... at' lines: the log needs WINEDEBUG=+loaddll"); return 3
    for a in argv[2:]:
        addr = int(a, 16); hit = find(mods, addr)
        print(f"{a}: " + (f"{hit[1][0]} ({hit[1][1]}) base={hit[0]:#x} offset={addr-hit[0]:#x}" if hit else "below every loaded module"))
    return 0
if __name__ == "__main__":
    sys.exit(main(sys.argv))

#!/usr/bin/env python3
"""Single source of truth for MT5 host RAM, CPU and disk admission rules.

Two RAM rules apply, and both must pass before the first terminal starts:
  * total RAM: 2 GiB OS reserve + 3 GiB per terminal slot (MemTotal)
  * free RAM now: 3 GiB (MemAvailable)
Swap is never counted. MemTotal is compared exactly, without rounding up, so a
nominal "8 GB" machine reporting 7.8 GiB provides one slot, not two.
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
from pathlib import Path

GIB = 1024 ** 3
OS_RESERVE_BYTES = 2 * GIB
SLOT_BYTES = 3 * GIB
MIN_AVAILABLE_BYTES = 3 * GIB
MIN_FREE_DISK_BYTES = 2 * GIB
MAX_SLOTS = 8


def static_slots(total_bytes: int, cpus: int, configured_max: int = MAX_SLOTS) -> int:
    """Slots this machine can hold, from total RAM, CPU count and configuration."""
    ram_slots = max(0, (total_bytes - OS_RESERVE_BYTES) // SLOT_BYTES)
    return max(0, min(configured_max, cpus, ram_slots))


def refusal_reason(total_bytes: int, available_bytes: int, cpus: int, configured_max: int) -> str:
    """Empty when one more terminal may start, otherwise every failed rule."""
    failed = []
    one_slot = OS_RESERVE_BYTES + SLOT_BYTES
    if total_bytes < one_slot:
        failed.append(
            f"total RAM {total_bytes / GIB:.2f} GiB is below {one_slot / GIB:.0f} GiB "
            f"({OS_RESERVE_BYTES / GIB:.0f} GiB OS reserve + {SLOT_BYTES / GIB:.0f} GiB per terminal)"
        )
    if available_bytes < MIN_AVAILABLE_BYTES:
        failed.append(
            f"available RAM {available_bytes / GIB:.2f} GiB is below {MIN_AVAILABLE_BYTES / GIB:.0f} GiB"
        )
    if cpus < 1 or configured_max < 1:
        failed.append(f"CPU count {cpus} / configured slots {configured_max} allow no terminal")
    return "; ".join(failed)


def meminfo_bytes(field: str) -> int:
    try:
        for line in Path("/proc/meminfo").read_text(encoding="ascii").splitlines():
            if line.startswith(field + ":"):
                return int(line.split()[1]) * 1024
    except (OSError, ValueError, IndexError):
        pass
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("check", choices=("admit", "static", "disk"))
    parser.add_argument("--max", type=int, default=MAX_SLOTS)
    parser.add_argument("--path", default="/")
    args = parser.parse_args(argv)

    if args.check == "disk":
        try:
            free = shutil.disk_usage(args.path).free
        except OSError:
            free = 0
        print(f"free_gib={free / GIB:.2f} required_gib={MIN_FREE_DISK_BYTES / GIB:.0f}")
        return 0 if free >= MIN_FREE_DISK_BYTES else 1

    total = meminfo_bytes("MemTotal")
    cpus = os.cpu_count() or 1
    slots = static_slots(total, cpus, args.max)
    if args.check == "static":
        print(slots)
        return 0

    reason = refusal_reason(total, meminfo_bytes("MemAvailable"), cpus, args.max)
    if reason:
        print(0)
        print(reason, file=sys.stderr)
        return 1
    print(slots)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

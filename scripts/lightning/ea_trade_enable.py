#!/usr/bin/env python3
"""Write the file-bridge ENABLE_TRADING command atomically."""
from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: ea_trade_enable.py COMMAND_PATH", file=sys.stderr)
        return 2
    target = Path(sys.argv[1])
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    payload = {
        "action": "ENABLE_TRADING",
        "trading_enabled": True,
        "source": "drive.sh",
        "issued_at": int(time.time()),
    }
    tmp.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    os.replace(tmp, target)
    print(f"EA_TRADING_ENABLE: queued action=ENABLE_TRADING path={target}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

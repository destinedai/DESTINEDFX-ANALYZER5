#!/usr/bin/env python3
"""Find an installed MT5 MCP EA and make its socket bind a single-instance lock.

The repo does not ship the MCP EA. This scans the Wine MT5 MQL5 trees, backs up
the MCP .mq5, adds MCPBindGuard.mqh, and inserts the guard calls. A binary-only
.ex5 cannot be patched; in that case keep MCP attached to one chart only.
"""
from __future__ import annotations

import argparse
import os
import re
import shutil
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
GUARD_SRC = REPO / "mt5-ea" / "MCPBindGuard.mqh"
GUARD_INCLUDE = "#include <MCPBindGuard.mqh>"
GUARD_CALLS = (
    ("OnInit", r"\bint\s+OnInit\s*\([^)]*\)", "if(!MCPBindGuardAcquire(22346)) return INIT_SUCCEEDED;"),
    ("OnTick", r"\bvoid\s+OnTick\s*\([^)]*\)", "if(!MCPBindGuardIsOwner()) return;"),
    ("OnTimer", r"\bvoid\s+OnTimer\s*\([^)]*\)", "if(!MCPBindGuardIsOwner()) return;"),
    ("OnDeinit", r"\bvoid\s+OnDeinit\s*\([^)]*\)", "MCPBindGuardRelease(22346);"),
)


def decode(raw: bytes) -> str:
    if raw.startswith(b"\xff\xfe") or b"\x00" in raw[:200]:
        return raw.decode("utf-16le", errors="ignore").replace("\x00", "")
    return raw.decode("utf-8", errors="ignore").replace("\x00", "")


def mql5_roots(prefix: Path) -> list[Path]:
    roots = [
        prefix / "drive_c/Program/MQL5",
        prefix / "drive_c/Program-FBS/MQL5",
        prefix / "drive_c/Program Files/MetaTrader 5/MQL5",
    ]
    roots += list(prefix.glob("drive_c/Program Files/*/MQL5"))
    roots += list(prefix.glob("drive_c/Program-FBS*/MQL5"))
    roots += list(prefix.glob("drive_c/users/*/AppData/Roaming/MetaQuotes/Terminal/*/MQL5"))
    seen: set[Path] = set()
    result: list[Path] = []
    for root in roots:
        try:
            resolved = root.resolve()
        except OSError:
            continue
        if root.is_dir() and resolved not in seen:
            seen.add(resolved)
            result.append(root)
    return result


def mcp_sources(roots: list[Path]) -> list[Path]:
    found: list[Path] = []
    for root in roots:
        for path in root.glob("**/*.mq5"):
            try:
                text = path.read_text(encoding="utf-8", errors="ignore")
            except OSError:
                continue
            low = text.lower()
            if "mcp" in path.name.lower() or "22346" in text or ("socketbind" in low and "mcp" in low):
                found.append(path)
    return found


def mcp_charts(roots: list[Path]) -> list[Path]:
    found: list[Path] = []
    for root in roots:
        for path in root.glob("Profiles/Charts/**/*.chr"):
            try:
                raw = path.read_bytes()
            except OSError:
                continue
            if "mcp" in decode(raw).lower():
                found.append(path)
    return found


def add_include(text: str) -> tuple[str, bool]:
    if GUARD_INCLUDE in text:
        return text, False
    lines = text.splitlines(keepends=True)
    index = 0
    for i, line in enumerate(lines):
        stripped = line.strip()
        if stripped.startswith("#property") or stripped.startswith("#include"):
            index = i + 1
    lines.insert(index, GUARD_INCLUDE + "\n")
    return "".join(lines), True


def insert_after_open(text: str, pattern: str, snippet: str) -> tuple[str, bool]:
    match = re.search(pattern, text)
    if not match:
        return text, False
    brace = text.find("{", match.end())
    if brace == -1:
        return text, False
    depth = 0
    end = len(text)
    for i in range(brace, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                end = i + 1
                break
    if snippet in text[brace + 1 : end]:
        return text, False
    return text[: brace + 1] + "\n   " + snippet + text[brace + 1 :], True


def patch_source(path: Path, mql5_root: Path, apply: bool) -> bool:
    original = path.read_text(encoding="utf-8", errors="ignore")
    text = original
    text, has_include = add_include(text)
    inserted: dict[str, bool] = {}
    for label, pattern, snippet in GUARD_CALLS:
        text, inserted[label] = insert_after_open(text, pattern, snippet)
    if "MCPBindGuardAcquire" not in text:
        print(f"SKIP {path}: no OnInit() found; add the guard manually.")
        return False
    print(f"{'PATCH' if apply else 'WOULD PATCH'} {path}")
    print(f"  include: {'added' if has_include else 'already present'}")
    for label, did in inserted.items():
        print(f"  {label}: {'added' if did else 'already present'}")
    if not apply or text == original:
        return True
    backup = path.with_name(path.name + f".bak.{time.strftime('%Y%m%d%H%M%S')}")
    shutil.copy2(path, backup)
    include_dir = mql5_root / "Include"
    include_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(GUARD_SRC, include_dir / "MCPBindGuard.mqh")
    path.write_text(text, encoding="utf-8")
    print(f"  backup: {backup}")
    print(f"  include installed: {include_dir / 'MCPBindGuard.mqh'}")
    return True


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--prefix", default=os.environ.get("WINEPREFIX", str(Path.home() / ".wine")))
    parser.add_argument("--apply", action="store_true", help="back up and patch the MCP .mq5 files")
    args = parser.parse_args()

    prefix = Path(args.prefix).expanduser()
    if not prefix.is_dir():
        print(f"ERROR: WINEPREFIX not found: {prefix}", file=sys.stderr)
        return 2
    roots = mql5_roots(prefix)
    print(f"WINEPREFIX: {prefix}")
    print(f"MQL5 roots: {len(roots)}")
    for root in roots:
        print(f"  {root}")

    sources = mcp_sources(roots)
    charts = mcp_charts(roots)
    print(f"\nMCP source files: {len(sources)}")
    for path in sources:
        text = path.read_text(encoding="utf-8", errors="ignore")
        print(f"  {path}  SocketBind={text.lower().count('socketbind')}  OnInit={'OnInit' in text}")
    print(f"Charts mentioning MCP: {len(charts)}")
    for path in charts:
        print(f"  {path}")

    if not sources:
        print("\nNo MCP .mq5 source found. A binary .ex5 cannot be patched safely.")
        print("Keep MCP on exactly ONE chart: MT5 > right-click each other chart >")
        print("Expert Advisors > Remove. Then restart MT5 and check the Journal.")
        return 2

    patched = 0
    for path in sources:
        root = next((r for r in roots if r in path.parents), None)
        if root is None:
            continue
        patched += int(patch_source(path, root, args.apply))
    if args.apply:
        print("\nNow compile the patched MCP .mq5 in MetaEditor (F7), then restart MT5.")
    else:
        print("\nAudit only. Re-run with --apply to back up and patch.")
    return 0 if patched else 1


if __name__ == "__main__":
    raise SystemExit(main())

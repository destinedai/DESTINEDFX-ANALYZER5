#!/usr/bin/env python3
"""Snapshot and diff the MT5 keys that hold Algo Trading state.

Only Algo/Expert/Trade keys are written to the snapshot, so credentials never
leave the MT5 config files. The caller snapshots the real INI files before the
old terminal exits and after wineserver saves them, then diffs the two JSON
snapshots and optionally repairs a disabled boolean in the real file.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

SECTION_KEYS = {
    "common": {"allowalgotrading", "allowlivetrading", "allowdllimport"},
    "experts": {"allowalgotrading", "allowlivetrading", "allowdllimport", "enabled"},
    "trade": {"allowlivetrading"},
}
DISABLED = {"0", "false", "no", "off", "disabled"}
ENSURE_INI = (
    ("Experts", "Enabled", "1"),
    ("Experts", "AllowLiveTrading", "1"),
    ("Experts", "AllowDllImport", "1"),
    ("Experts", "Account", "0"),
    ("Experts", "Profile", "0"),
    ("Common", "AllowAlgoTrading", "1"),
)


def is_disabled(value: str) -> bool:
    lowered = value.strip().lower()
    return lowered in DISABLED or (lowered.startswith("dword:") and set(lowered[6:]) <= {"0"})


def read_text(path: Path) -> tuple[str, str, bytes]:
    raw = path.read_bytes()
    if raw.startswith(b"\xff\xfe"):
        return raw[2:].decode("utf-16-le", "ignore"), "utf-16-le", b"\xff\xfe"
    if raw.startswith(b"\xfe\xff"):
        return raw[2:].decode("utf-16-be", "ignore"), "utf-16-be", b"\xfe\xff"
    if b"\x00" in raw[:200]:
        return raw.decode("utf-16-le", "ignore"), "utf-16-le", b""
    return raw.decode("utf-8", "ignore"), "utf-8", b""


def parse(text: str) -> dict[tuple[str, str], tuple[str, str, str]]:
    section = ""
    values: dict[tuple[str, str], tuple[str, str, str]] = {}
    for line in text.replace("\r\n", "\n").splitlines():
        stripped = line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            section = stripped[1:-1].strip()
            continue
        if not section or "=" not in stripped or stripped.startswith(";"):
            continue
        key, value = stripped.split("=", 1)
        key = key.strip()
        values[(section.lower(), key.lower())] = (section, key, value.strip())
    return values


def parse_registry(text: str) -> dict[tuple[str, str], tuple[str, str, str]]:
    section = ""
    values: dict[tuple[str, str], tuple[str, str, str]] = {}
    for line in text.replace("\r\n", "\n").splitlines():
        stripped = line.strip()
        if stripped.startswith("[") and "] " in stripped:
            section = stripped[1:stripped.index("]")]
            continue
        if not section or not stripped.startswith('"'):
            continue
        end = stripped.find('"', 1)
        if end < 0 or "=" not in stripped[end:]:
            continue
        key = stripped[1:end]
        value = stripped.split("=", 1)[1].strip()
        values[(section.lower(), key.lower())] = (section, key, value)
    return values


def wanted_registry(section: str, key: str) -> bool:
    lowered = key.lower()
    if lowered in {"allowalgotrading", "allowlivetrading", "allowdllimport"}:
        return True
    if lowered == "enabled":
        return any(word in section.lower() for word in ("metaquotes", "terminal", "expert"))
    return False


def wanted(section: str, key: str) -> bool:
    return key.lower() in SECTION_KEYS.get(section.lower(), set())


def enabled_value(value: str) -> str:
    lowered = value.strip().lower()
    if lowered in {"true", "false"}:
        return "true"
    if lowered in {"yes", "no"}:
        return "yes"
    return "1"


def set_key(path: Path, section: str, key: str, value: str) -> None:
    text, encoding, bom = read_text(path)
    newline = "\r\n" if "\r\n" in text else "\n"
    lines = text.replace("\r\n", "\n").splitlines()
    current = ""
    changed = False
    for index, line in enumerate(lines):
        stripped = line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            current = stripped[1:-1].strip()
            continue
        if current.lower() != section.lower() or "=" not in stripped:
            continue
        existing, _ = stripped.split("=", 1)
        if existing.strip().lower() == key.lower():
            lines[index] = f"{key}={value}"
            changed = True
            break
    if not changed:
        start = None
        for index, line in enumerate(lines):
            if line.strip().lower() == f"[{section.lower()}]":
                start = index
                break
        if start is None:
            lines += ["", f"[{section}]"]
            start = len(lines) - 1
        end = len(lines)
        for index in range(start + 1, len(lines)):
            stripped = lines[index].strip()
            if stripped.startswith("[") and stripped.endswith("]"):
                end = index
                break
        lines.insert(end, f"{key}={value}")
    out = newline.join(lines) + newline
    path.write_bytes(bom + out.encode(encoding))


def set_registry_key(path: Path, section: str, key: str, value: str) -> None:
    text = path.read_text(encoding="utf-8", errors="ignore")
    newline = "\r\n" if "\r\n" in text else "\n"
    lines = text.replace("\r\n", "\n").splitlines()
    current = ""
    changed = False
    for index, line in enumerate(lines):
        stripped = line.strip()
        if stripped.startswith("[") and "] " in stripped:
            current = stripped[1:stripped.index("]")]
            continue
        if current.lower() != section.lower() or not stripped.startswith('"'):
            continue
        end = stripped.find('"', 1)
        if end < 0 or "=" not in stripped[end:]:
            continue
        existing = stripped[1:end]
        if existing.lower() == key.lower():
            old = stripped.split("=", 1)[1].strip()
            if old.startswith("dword:"):
                replacement = "dword:00000001"
            elif old.startswith('"'):
                replacement = '"true"'
            else:
                replacement = "1"
            lines[index] = f'"{key}"={replacement}'
            changed = True
            break
    if changed:
        path.write_text(newline.join(lines) + newline, encoding="utf-8")


def snapshot(roots: list[Path], output: Path) -> None:
    entries: list[dict[str, str]] = []
    seen: set[str] = set()
    for root in roots:
        if root.is_file():
            candidates = [root]
        elif root.is_dir():
            candidates = list(root.rglob("*.ini")) + list(root.rglob("*.reg"))
        else:
            continue
        for path in candidates:
            if not path.is_file() or path.suffix.lower() not in {".ini", ".reg"}:
                continue
            actual = path.resolve()
            key = str(actual)
            if key in seen:
                continue
            seen.add(key)
            if path.suffix.lower() == ".reg":
                text = path.read_text(encoding="utf-8", errors="ignore")
                for (_, _), (section, name, value) in parse_registry(text).items():
                    if wanted_registry(section, name):
                        entries.append({
                            "file": key,
                            "section": section,
                            "key": name,
                            "value": value,
                        })
                continue
            text, _, _ = read_text(path)
            for (_, _), (section, name, value) in parse(text).items():
                if wanted(section, name):
                    entries.append({
                        "file": key,
                        "section": section,
                        "key": name,
                        "value": value,
                    })
    output.write_text(json.dumps(entries, indent=2), encoding="utf-8")


def load_snapshot(path: Path) -> dict[tuple[str, str, str], dict[str, str]]:
    values = json.loads(path.read_text(encoding="utf-8"))
    return {
        (item["file"], item["section"].lower(), item["key"].lower()): item
        for item in values
    }


def diff(before_path: Path, after_path: Path, apply: bool) -> int:
    before = load_snapshot(before_path)
    after = load_snapshot(after_path)
    diffs = 0
    for identity, item in sorted(after.items()):
        previous = before.get(identity)
        old = previous["value"] if previous else "<missing>"
        value = item["value"]
        if old == value:
            continue
        diffs += 1
        print(
            f"ALGO_CONFIG_DIFF: file={item['file']} section={item['section']} "
            f"key={item['key']} before={old} after={value}"
        )
        if apply and is_disabled(value):
            target = Path(item["file"])
            if target.is_file():
                replacement = enabled_value(value)
                if target.suffix.lower() == ".reg":
                    set_registry_key(target, item["section"], item["key"], replacement)
                else:
                    set_key(target, item["section"], item["key"], replacement)
                print(
                    f"ALGO_CONFIG_KEY: file={target} section={item['section']} "
                    f"key={item['key']} value={replacement}"
                )
    if not diffs:
        print(
            "ALGO_CONFIG_DIFF: file=<none> section=<none> key=<none> "
            "before=<none> after=<none>"
        )
    return 0


def _algo_ini(path: Path) -> bool:
    name = path.name.lower()
    return path.suffix.lower() == ".ini" and (
        name in {"common.ini", "terminal.ini", "experts.ini"}
        or name.startswith("destinedfx-")
    )


def ensure(roots: list[Path]) -> int:
    """Write the documented Algo Trading keys to real terminal INIs.

    `[Experts] Enabled=1` is the terminal's Algo Trading toolbar state;
    `AllowLiveTrading=1` is the EA trade permission. `Account=0` and
    `Profile=0` stop a login/profile restore from turning Algo Trading off.
    """
    files: set[Path] = set()
    for root in roots:
        if root.is_file():
            candidates = [root]
        elif root.is_dir():
            candidates = list(root.rglob("*.ini"))
        else:
            continue
        for path in candidates:
            if path.is_file() and _algo_ini(path):
                files.add(path.resolve())
    changed = 0
    for path in sorted(files):
        for section, key, value in ENSURE_INI:
            values = parse(read_text(path)[0])
            current = values.get((section.lower(), key.lower()))
            if current is not None and current[2].strip().lower() == value.lower():
                continue
            set_key(path, section, key, value)
            changed += 1
            print(
                f"ALGO_CONFIG_KEY: file={path} section={section} "
                f"key={key} value={value}"
            )
    print(f"ALGO_CONFIG_ENSURE: files={len(files)} changed={changed}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    snap = sub.add_parser("snapshot")
    snap.add_argument("roots", nargs="+", type=Path)
    snap.add_argument("--output", required=True, type=Path)
    compare = sub.add_parser("diff")
    compare.add_argument("before", type=Path)
    compare.add_argument("after", type=Path)
    compare.add_argument("--apply", action="store_true")
    enforce = sub.add_parser("ensure")
    enforce.add_argument("roots", nargs="+", type=Path)
    args = parser.parse_args()
    if args.command == "snapshot":
        snapshot(args.roots, args.output)
        return 0
    if args.command == "ensure":
        return ensure(args.roots)
    return diff(args.before, args.after, args.apply)


if __name__ == "__main__":
    raise SystemExit(main())

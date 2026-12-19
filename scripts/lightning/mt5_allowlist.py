#!/usr/bin/env python3
"""Write MT5's Expert Advisors / WebRequest allowlist before the terminal starts.

MT5 reads these settings from its per-install config INI files. The exact file
differs by build, so this updates every candidate file in the broker's install:
Config and config, common.ini, experts.ini and any existing terminal.ini.
Files are written back in their original encoding (MT5 uses UTF-16LE) and all
other settings are preserved.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

URLS = ("http://127.0.0.1:8000", "http://localhost:8000")
EXPERTS = {
    "AllowLiveTrading": "1",
    "AllowDllImport": "1",
    "Enabled": "1",
    "Account": "0",
    "Profile": "0",
    "AllowWebRequest": "true",
}
EXPERT = {
    "AllowLive": "true",
    "AllowImport": "true",
    "AllowWebRequest": "true",
}
WEBREQUEST = {"AllowWebRequest": "true"}


def _decode(path: Path) -> tuple[str, str, bytes]:
    raw = path.read_bytes() if path.exists() else b""
    if not raw:
        return "", "utf-16-le", b"\xff\xfe"
    if raw.startswith(b"\xff\xfe"):
        return raw[2:].decode("utf-16-le", "ignore"), "utf-16-le", b"\xff\xfe"
    if raw.startswith(b"\xfe\xff"):
        return raw[2:].decode("utf-16-be", "ignore"), "utf-16-be", b"\xfe\xff"
    if b"\x00" in raw[:200]:
        return raw.decode("utf-16-le", "ignore"), "utf-16-le", b""
    return raw.decode("utf-8", "ignore"), "utf-8", b""


def _encode(path: Path, text: str, encoding: str, bom: bytes) -> None:
    body = "\r\n".join(text.replace("\r\n", "\n").splitlines()) + "\r\n"
    path.write_bytes(bom + body.encode(encoding))


def _section_bounds(lines: list[str], name: str) -> tuple[int, int] | None:
    want = f"[{name.lower()}]"
    for i, line in enumerate(lines):
        if line.strip().lower() == want:
            for j in range(i + 1, len(lines)):
                stripped = lines[j].strip()
                if stripped.startswith("[") and stripped.endswith("]"):
                    return i, j
            return i, len(lines)
    return None


def _set_section(lines: list[str], name: str, values: dict[str, str], urls: bool = False) -> list[str]:
    bounds = _section_bounds(lines, name)
    if bounds is None:
        if lines and lines[-1].strip():
            lines.append("")
        lines.append(f"[{name}]")
        lines.extend(f"{key}={value}" for key, value in values.items())
        if urls:
            lines.append(f"URL={URLS[0]}")
            lines.append(f"URL0={URLS[0]}")
            lines.append(f"URL1={URLS[1]}")
        return lines

    start, end = bounds
    body = lines[start + 1:end]
    extra_urls: list[str] = []
    if urls:
        for line in body:
            if line.strip().lower().startswith("url") and "=" in line:
                value = line.split("=", 1)[1].strip()
                if value and value not in URLS and value not in extra_urls:
                    extra_urls.append(value)
        body = [line for line in body if not line.strip().lower().startswith("url")]

    for key, value in values.items():
        prefix = f"{key.lower()}="
        replaced = False
        for i, line in enumerate(body):
            if line.strip().lower().startswith(prefix):
                body[i] = f"{key}={value}"
                replaced = True
                break
        if not replaced:
            body.append(f"{key}={value}")

    if urls:
        body.append(f"URL={URLS[0]}")
        body.append(f"URL0={URLS[0]}")
        body.append(f"URL1={URLS[1]}")
        for number, url in enumerate(extra_urls, start=2):
            body.append(f"URL{number}={url}")

    return lines[:start + 1] + body + lines[end:]


def _copy_larger(source: Path, target: Path) -> None:
    if not source.is_file():
        return
    if not target.is_file() or source.stat().st_size > target.stat().st_size:
        target.write_bytes(source.read_bytes())


def _candidate_files(broker: str, terminal_dir: Path, prefix: Path) -> list[Path]:
    bases = [terminal_dir]
    # C:\Program is the DERIV working folder on this Studio. Never write it
    # for another broker: it can belong to DERIV.
    if broker == "DERIV":
        bases.append(prefix / "drive_c" / "Program")

    candidates: list[Path] = []
    for base in bases:
        for name in ("Config", "config"):
            (base / name).mkdir(parents=True, exist_ok=True)
        for name in ("Config", "config"):
            folder = base / name
            common = folder / "common.ini"
            experts = folder / "experts.ini"
            terminal = folder / "terminal.ini"
            _copy_larger(common, folder.parent / ("config" if name == "Config" else "Config") / "common.ini")
            _copy_larger(experts, folder.parent / ("config" if name == "Config" else "Config") / "experts.ini")
            for path in (common, experts):
                if path not in candidates:
                    candidates.append(path)
            if terminal.is_file() and terminal not in candidates:
                candidates.append(terminal)
    return candidates


def write_allowlist(broker: str, terminal_dir: Path, prefix: Path) -> list[Path]:
    written: list[Path] = []
    for path in _candidate_files(broker, terminal_dir, prefix):
        text, encoding, bom = _decode(path)
        lines = text.replace("\r\n", "\n").splitlines()
        lines = _set_section(lines, "Experts", EXPERTS)
        lines = _set_section(lines, "Expert", EXPERT)
        lines = _set_section(lines, "WebRequest", WEBREQUEST, urls=True)
        _encode(path, "\n".join(lines), encoding, bom)
        written.append(path)
        print(
            f"WEBREQUEST ALLOWLIST: broker={broker} file={path} "
            f"urls={URLS[0]},{URLS[1]}"
        )
    return written


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--broker", required=True)
    parser.add_argument("--terminal-dir", required=True)
    parser.add_argument("--prefix", required=True)
    parser.add_argument("--mode", default="")
    args = parser.parse_args(argv)
    broker = args.broker.upper()
    if broker not in {"DERIV", "FBS", "EXNESS", "ICMARKETS"}:
        print(f"ERROR: unsupported broker {args.broker}", file=sys.stderr)
        return 2
    write_allowlist(broker, Path(args.terminal_dir), Path(args.prefix))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

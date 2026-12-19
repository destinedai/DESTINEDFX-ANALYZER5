#!/usr/bin/env python3
"""Read post-launch MT5 terminal log text and prove the broker connection.

The window title is deliberately not accepted here. A title can show the
account/server while the terminal is disconnected; the terminal log carries
the broker's own authorization/connection answer.
"""
from __future__ import annotations

import argparse
import re
import sys

INTERESTING = re.compile(
    r"authoriz|connect|disconnect|login|server|failed|timeout|network|ping|access point|invalid",
    re.IGNORECASE,
)
TRUE_PATTERNS = (
    re.compile(r"authorized\s+on\s+{server}\b", re.IGNORECASE),
    re.compile(r"(?<!dis)connected\s+to\s+{server}\b", re.IGNORECASE),
    re.compile(r"login\s+successful", re.IGNORECASE),
)
SYNC_PATTERN = re.compile(r"terminal\s+synchronized\s+with\b", re.IGNORECASE)
FALSE_PATTERN = re.compile(
    r"disconnected\s+from|connection\s+lost|no\s+connection|"
    r"authorization\s+failed|login\s+failed|invalid\s+account|invalid\s+password|"
    r"server\s+not\s+found|invalid\s+server|cannot\s+connect|timed?\s*out|timeout|"
    r"access\s+point.*fail|network.*fail|failed\s+to\s+connect",
    re.IGNORECASE,
)


def _clean(text: str) -> list[str]:
    text = text.replace("\x00", "")
    return [line.strip() for line in text.splitlines() if line.strip()]


def _format(lines: list[str], limit: int = 6) -> str:
    selected = lines[-limit:]
    return " | ".join(line[:320] for line in selected) if selected else "none"


def proof(text: str, login: str, server: str) -> tuple[bool, str, str]:
    server_re = re.escape(server)
    true_patterns = tuple(
        re.compile(pattern.pattern.format(server=server_re), pattern.flags)
        for pattern in TRUE_PATTERNS
    )
    lines = _clean(text)
    relevant = [line for line in lines if INTERESTING.search(line)]
    connected = False
    reason = "no-authorized-or-connected-line"
    evidence: list[str] = []

    for line in relevant:
        if FALSE_PATTERN.search(line):
            connected = False
            reason = "broker-reported-disconnect-or-failure"
            evidence = [line]
            continue
        if any(pattern.search(line) for pattern in true_patterns):
            connected = True
            reason = "authorized-or-connected"
            evidence = [line]
            continue
        if connected and SYNC_PATTERN.search(line) and (not login or login in line):
            reason = "authorized-then-synchronized"
            evidence.append(line)

    if not relevant:
        return False, reason, "none"
    if connected:
        return True, reason, _format(evidence or relevant)
    return False, reason, _format(evidence or relevant)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--login", default="")
    parser.add_argument("--server", required=True)
    args = parser.parse_args()
    connected, reason, log = proof(sys.stdin.read(), args.login, args.server)
    print(
        "MT5_CONNECTION: connected=%s reason=%s log=%s"
        % ("true" if connected else "false", reason, log)
    )
    return 0 if connected else 1


if __name__ == "__main__":
    raise SystemExit(main())

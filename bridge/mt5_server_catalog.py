"""Honest, read-only status/search of the installed MT5 server catalogue.

Measured fact (genuine terminal files, 2026-12-28): MT5
``Config/servers.dat`` is obfuscated -- server labels are NOT readable
in it. A label scan of a genuine file returns only the header strings
(``Copyright ... MetaQuotes Ltd.``, ``Servers``) plus garbage tokens,
so returning scan results as "servers" would be fabrication, and
returning an empty list with ``catalog_available=False`` would falsely
claim no catalogue is installed.

This module therefore separates the two questions:

* ``catalogue_status()`` -- is a genuine catalogue installed, and are
  its labels readable? Status is one of ``OBFUSCATED_LABELS_UNREADABLE``
  (genuine file, labels cannot be listed; enter the exact server from
  the broker account and let terminal sign-in prove it),
  ``READABLE_LABELS`` (legacy readable catalogue), ``CATALOGUE_MISSING``
  or ``CATALOGUE_INVALID``.
* ``search_mt5_servers()`` -- readable labels only, and only from a
  catalogue that is not a genuine obfuscated file. For genuine files
  it returns ``[]`` by design; callers must use the status to explain
  why, never invent broker server names.

Broker names are search terms, not a supported-broker allowlist.
"""
from __future__ import annotations

import hashlib
import os
import re
import stat
from pathlib import Path

from catalogue_seed import default_terminal_root
from servers_dat_import import (
    MAX_SERVERS_DAT_BYTES,
    ServersDatImportError,
    parse_servers_dat_header,
    readable_labels,
)

MAX_CATALOG_BYTES = MAX_SERVERS_DAT_BYTES
MAX_BROKER_QUERY_LENGTH = 64
DEMO_MARKERS = ("DEMO", "TRIAL", "CONTEST", "PRACTICE")
LIVE_MARKERS = ("REAL", "LIVE")


def _normalise_search(value: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", str(value or "").upper())


def _catalogue_files(root: Path) -> list[Path]:
    # The terminal is copied with /portable, so Config/servers.dat lives beside
    # terminal64.exe. The lowercase spelling is accepted for Wine compatibility.
    return [root / "Config" / "servers.dat", root / "config" / "servers.dat"]


def _read_catalogue(path: Path) -> bytes | None:
    try:
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            return None
        if info.st_size <= 0 or info.st_size > MAX_CATALOG_BYTES:
            return None
        return path.read_bytes()
    except OSError:
        return None


def _resolve_root(terminal_root: str | Path | None) -> Path | None:
    if terminal_root is not None:
        return Path(terminal_root)
    return default_terminal_root()


def catalogue_status(terminal_root: str | Path | None = None) -> dict:
    """Honest installed-catalogue status. No filesystem paths, no
    invented server names; sizes/version/sha-prefix only."""
    root = _resolve_root(terminal_root)
    if root is None:
        return {
            "catalog_available": False,
            "catalog_status": "CATALOGUE_NOT_CONFIGURED",
            "labels_readable": False,
            "catalogues": [],
            "message": "Terminal server list is not configured on the host yet.",
        }
    catalogues = []
    any_genuine = False
    any_readable = False
    any_present = False
    for path in _catalogue_files(root):
        raw = _read_catalogue(path)
        if raw is None:
            continue
        any_present = True
        entry = {
            "location": path.parent.name,
            "size": len(raw),
            "sha256_prefix": hashlib.sha256(raw).hexdigest()[:8],
            "genuine": False,
            "version": None,
        }
        try:
            header = parse_servers_dat_header(raw)
            entry["genuine"] = True
            entry["version"] = header["version"]
            any_genuine = True
        except ServersDatImportError:
            # Legacy readable catalogue: labels may be listable, but it
            # is not a genuine obfuscated MT5 file -- say so. Require a
            # mode-marked label so plain garbage text is INVALID, not
            # a readable catalogue.
            if any(_server_mode(label) is not None for label in readable_labels(raw)):
                any_readable = True
        catalogues.append(entry)
    if any_genuine:
        status = "OBFUSCATED_LABELS_UNREADABLE"
        message = (
            "Terminal server list is installed, but MT5 stores it "
            "obfuscated so server names cannot be listed from it. "
            "Enter the exact server from your broker account; "
            "sign-in proves whether it is in the list."
        )
        available, labels_readable = True, False
    elif any_readable:
        status = "READABLE_LABELS"
        message = "Terminal server list labels are readable."
        available, labels_readable = True, True
    elif any_present:
        status = "CATALOGUE_INVALID"
        message = "Terminal server list file is present but is not a valid MT5 catalogue."
        available, labels_readable = False, False
    else:
        status = "CATALOGUE_MISSING"
        message = "No terminal server list is installed yet."
        available, labels_readable = False, False
    return {
        "catalog_available": available,
        "catalog_status": status,
        "labels_readable": labels_readable,
        "catalogues": catalogues,
        "message": message,
    }


def _server_mode(label: str) -> str | None:
    normalized = _normalise_search(label)
    is_demo = any(marker in normalized for marker in DEMO_MARKERS)
    is_live = any(marker in normalized for marker in LIVE_MARKERS)
    if is_demo == is_live:
        return None
    return "DEMO" if is_demo else "LIVE"


def _matches_broker(label: str, broker_query: str) -> bool:
    normalized_label = _normalise_search(label)
    normalized_broker = _normalise_search(broker_query)
    return bool(len(normalized_broker) >= 2 and normalized_broker in normalized_label)


def search_mt5_servers(
    broker: str,
    mode: str,
    query: str = "",
    *,
    terminal_root: str | Path | None = None,
) -> list[str]:
    """Readable server labels for a broker/mode, or [].

    Genuine obfuscated catalogues contribute no labels (see module
    docstring); use catalogue_status() to explain an empty result."""
    broker_query = str(broker or "").strip()
    account_mode = str(mode or "").strip().upper()
    search_query = str(query or "").strip()
    normalized_broker = _normalise_search(broker_query)
    normalized_query = _normalise_search(search_query)
    if not 2 <= len(normalized_broker) <= MAX_BROKER_QUERY_LENGTH:
        return []
    if account_mode not in {"DEMO", "LIVE"}:
        return []
    if len(search_query) > 96:
        return []
    root = _resolve_root(terminal_root)
    if root is None:
        return []
    labels: dict[str, str] = {}
    for path in _catalogue_files(root):
        raw = _read_catalogue(path)
        if raw is None:
            continue
        try:
            parse_servers_dat_header(raw)
            continue  # genuine obfuscated catalogue: labels are garbage, never list them
        except ServersDatImportError:
            pass
        for label in readable_labels(raw):
            if not _matches_broker(label, broker_query):
                continue
            if normalized_query and normalized_query not in _normalise_search(label):
                continue
            if _server_mode(label) != account_mode:
                continue
            labels.setdefault(label.casefold(), label)
    return sorted(labels.values(), key=str.casefold)


# FBS numbered-Real servers are MT4-only (measured directory: FBS-Real-1..10
# and FBSTradingSeychelles-Real-1..10 are MT4; unnumbered FBS-Real/FBS-Demo
# are MT5, FBS-Demo also exists on MT4). The DestinedFX terminal is MT5
# (Wine), so an MT4-only server can never sign in to it: reject exactly,
# before the password is stored or a terminal job is queued. Typed numbers
# beyond the measured range match the same MT4 naming pattern.
_MT4_ONLY_FBS = re.compile(
    r"(?i)(?:FBS|FBSTradingSeychelles|FBSOceania|FBSTradestone|FBSInc2?)-Real-[0-9]{1,2}"
)


def is_mt4_only_server(broker: str, server: str) -> bool:
    """True for a known/pattern MT4-only server label (FBS family)."""
    if str(broker or "").strip().upper() != "FBS":
        return False
    label = str(server or "").strip()
    return bool(_MT4_ONLY_FBS.fullmatch(label)) or label.casefold() == "fbsinc2-demo2"


# Server-label mode markers. A label that plainly names its mode
# (Trial/Demo vs Real/Live, plus Deriv's unmarked live -Server family)
# must match the selected DEMO/LIVE mode; a mismatch is refused before
# the password is stored or sent, in both directions. Labels with no
# mode marker return None and are left to terminal sign-in proof.
_DEMO_LABEL = re.compile(r"(?i)(demo|trial)")
_LIVE_LABEL = re.compile(r"(?i)(real|live)")
_DERIV_LIVE_LABEL = re.compile(r"(?i)Deriv(BVI|SVG)?-Server(-[0-9]{1,2})?")


def server_label_mode(server: str) -> str | None:
    """DEMO/LIVE when the server label itself names its mode, else None."""
    label = str(server or "").strip()
    if not label:
        return None
    demo = bool(_DEMO_LABEL.search(label))
    live = bool(_LIVE_LABEL.search(label)) or bool(_DERIV_LIVE_LABEL.fullmatch(label))
    if demo == live:
        return None
    return "DEMO" if demo else "LIVE"


def mode_mismatch(server: str, account_mode: str) -> bool:
    """True when a mode-marked server label contradicts the selected mode."""
    selected = str(account_mode or "").strip().upper()
    if selected not in {"DEMO", "LIVE"}:
        return False
    label_mode = server_label_mode(server)
    return label_mode is not None and label_mode != selected

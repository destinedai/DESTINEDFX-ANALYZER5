"""In-app MT5 server-catalogue seed: no external upload, ever.

The merged genuine catalogue (captured from the terminal after FBS-Demo
authorization, see ``catalogue_seeds/SOURCE.txt``) ships with the bridge
as base64 text. At bridge startup and at the top of every app sign-in
attempt the bridge installs it into the terminal template root itself,
so the user only ever types login/password/exact server inside the
DestinedFX app -- no file picker, no manual copy, no env/terminal step.

Safety, in order:

* Pinned identity: decoded bytes must match the pinned size + SHA-256
  below, then pass the same structural header/entropy validation as an
  imported catalogue (``servers_dat_import``). A tampered or truncated
  seed is refused, never installed.
* Monotonic per location: a larger genuine catalogue in one location
  is preserved untouched, while the other location is still healed --
  a seed must never downgrade a server list the terminal has since
  grown (that could remove a working broker server), and one grown
  copy must not leave its diverged sibling stale/missing.
* Backup-first, both locations: ``Config/servers.dat`` and
  ``config/servers.dat`` are both updated (Wine terminals carry both
  spellings and they diverge), each existing file backed up first,
  fsync + atomic replace, identical bytes are a no-op.

Installing a catalogue only makes sign-in possible. It never authorizes
trading: entry commands stay fail-closed behind the broker proof gate
(``broker_proof``) until the exact broker/mode is proven.
"""
from __future__ import annotations

import base64
import hashlib
import os
from pathlib import Path

from servers_dat_import import (
    ServersDatImportError,
    _body_is_obfuscated_catalogue,
    _install_one,
    parse_servers_dat_header,
)

SEED_SIZE = 86968
SEED_SHA256 = "a76991894fb08ee8832668b32734a5453511d7d66571a5dd512c13d5a118a40c"
SEED_RELATIVE_PATH = Path("catalogue_seeds") / "merged-servers.dat.b64"
CATALOGUE_DIRNAMES = ("Config", "config")


class CatalogueSeedError(Exception):
    """Seed refused; ``code`` is safe to log/surface, never a password."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def seed_path() -> Path:
    override = os.getenv("DESTINEDFX_CATALOGUE_SEED_B64", "").strip()
    if override:
        return Path(override)
    return Path(__file__).resolve().parent / SEED_RELATIVE_PATH


def load_seed(path: str | Path | None = None) -> bytes:
    """Decode + verify the pinned seed. Raises CatalogueSeedError."""
    source = Path(path) if path is not None else seed_path()
    try:
        text = source.read_text(encoding="ascii")
    except (OSError, UnicodeError) as failure:
        raise CatalogueSeedError(
            "CATALOGUE_SEED_MISSING", "Bundled server-list seed is unavailable."
        ) from failure
    try:
        raw = base64.b64decode("".join(text.split()), validate=True)
    except (ValueError, TypeError) as failure:
        raise CatalogueSeedError(
            "CATALOGUE_SEED_INVALID", "Bundled server-list seed is not valid base64."
        ) from failure
    if len(raw) != SEED_SIZE or hashlib.sha256(raw).hexdigest() != SEED_SHA256:
        raise CatalogueSeedError(
            "CATALOGUE_SEED_PIN_MISMATCH",
            "Bundled server-list seed does not match its pinned size/SHA-256; refusing to install.",
        )
    try:
        parse_servers_dat_header(raw)
    except ServersDatImportError as failure:
        raise CatalogueSeedError("CATALOGUE_SEED_INVALID", failure.message) from failure
    if not _body_is_obfuscated_catalogue(raw):
        raise CatalogueSeedError(
            "CATALOGUE_SEED_INVALID",
            "Bundled server-list seed body failed the genuine-catalogue check.",
        )
    return raw


def _genuine_size(path: Path) -> int:
    """Size of an installed genuine catalogue, else 0 (missing/invalid)."""
    try:
        if path.is_symlink() or not path.is_file():
            return 0
        raw = path.read_bytes()
        parse_servers_dat_header(raw)
        return len(raw) if _body_is_obfuscated_catalogue(raw) else 0
    except (OSError, ServersDatImportError):
        return 0


def default_terminal_root() -> Path | None:
    """Terminal root with no operator env step.

    Explicit DESTINEDFX_MT5_TERMINAL_TEMPLATE wins when set; otherwise
    discover the standard Wine layouts (the owner's terminal is
    ~/.wine/drive_c/Program) and accept a candidate only when a real
    terminal64.exe sits in it, so a stray folder is never seeded.
    """
    configured = os.getenv("DESTINEDFX_MT5_TERMINAL_TEMPLATE", "").strip()
    if configured:
        return Path(configured)
    prefix_value = os.getenv("WINEPREFIX", "").strip()
    prefixes = [Path(prefix_value)] if prefix_value else [Path.home() / ".wine"]
    for prefix in prefixes:
        for relative in (
            Path("drive_c") / "Program",
            Path("drive_c") / "Program Files" / "MetaTrader 5",
        ):
            candidate = prefix / relative
            if (candidate / "terminal64.exe").is_file():
                return candidate
    return None


def ensure_catalogue_seed(
    terminal_root: str | Path | None = None,
    *,
    seed_file: str | Path | None = None,
) -> dict:
    """Install the bundled seed monotonically, backup-first, both dirs.

    Returns a masked result dict; raises CatalogueSeedError only when the
    seed itself is refused (callers log and continue: an already
    installed catalogue may still serve sign-in, and entries stay
    fail-closed behind the proof gate either way).
    """
    root_value = (
        str(terminal_root).strip()
        if terminal_root is not None
        else str(default_terminal_root() or "")
    )
    base = {
        "installed": False,
        "already_installed": False,
        "size": SEED_SIZE,
        "sha256_prefix": SEED_SHA256[:8],
        "backups": 0,
        "reason": "",
    }
    if not root_value:
        return {**base, "reason": "TERMINAL_TEMPLATE_NOT_CONFIGURED"}
    root = Path(root_value)
    raw = load_seed(seed_file)
    targets = [root / dirname / "servers.dat" for dirname in CATALOGUE_DIRNAMES]
    current_sizes = [_genuine_size(target) for target in targets]
    largest = max(current_sizes, default=0)
    # Heal each location independently: a larger genuine catalogue is
    # preserved in its own location only; it no longer blocks seeding
    # the diverged sibling (Config/ vs config/ on Wine terminals).
    backups = []
    healed = 0
    preserved_larger = 0
    already = 0
    for target, current_size in zip(targets, current_sizes):
        if current_size > SEED_SIZE:
            preserved_larger += 1
            continue
        if (
            target.is_file()
            and not target.is_symlink()
            and hashlib.sha256(target.read_bytes()).hexdigest() == SEED_SHA256
        ):
            already += 1
            continue
        backups.append(_install_one(target, raw, SEED_SHA256))
        healed += 1
    if healed:
        return {
            **base,
            "installed": True,
            "backups": len([name for name in backups if name]),
            "reason": "INSTALLED",
            "largest_current_size": largest,
            "healed_locations": healed,
            "preserved_larger_locations": preserved_larger,
        }
    if preserved_larger and already == 0:
        # Every location already holds a larger genuine catalogue.
        return {
            **base,
            "reason": "LARGER_GENUINE_CATALOGUE_PRESENT",
            "largest_current_size": largest,
            "healed_locations": 0,
            "preserved_larger_locations": preserved_larger,
        }
    return {
        **base,
        "already_installed": True,
        "reason": "ALREADY_INSTALLED",
        "largest_current_size": largest,
        "healed_locations": 0,
        "preserved_larger_locations": preserved_larger,
    }

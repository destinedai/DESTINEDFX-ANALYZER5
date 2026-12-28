"""Entry proof gate: unproven broker/mode entries fail closed.

Importing/installing a server catalogue, or even signing in, never by
itself authorizes entries. An execution START (not scan-only) and every
opening order require the exact broker/mode to be proven:

* statically proven on this terminal -- Deriv DEMO, Exness DEMO and
  FBS DEMO were each authorized live on the terminal with balance and
  positions read back; or
* dynamically proven for the exact broker/mode/login/server -- a fresh
  identity-matched connected terminal claim with balance > 0 and the
  locked 17-symbol universe resolved 17/17. The proof is persisted on
  the bridge (login masked, matched by digest) so a later START/order
  for that exact account does not need the claim to still carry the
  scanner block.

Scan-only START is always allowed through this gate (it cannot place
orders). Closing/tightening/cancelling are risk-reducing and are never
gated here. LIVE additionally still requires the typed CONFIRM REAL
TRADE lease, enforced separately; proof never replaces it.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
import time
from pathlib import Path

STATIC_PROVEN = frozenset({
    ("DERIV", "DEMO"),
    ("EXNESS", "DEMO"),
    ("FBS", "DEMO"),
})

# Locked 17-symbol universe (EA APLUS_UNIVERSE). NAS100 is an alias of
# US100, not an 18th symbol.
UNIVERSE = (
    "XAUUSD", "XAGUSD", "EURUSD", "GBPUSD", "USDJPY", "USDCHF",
    "AUDUSD", "USDCAD", "NZDUSD", "EURGBP", "EURJPY", "GBPJPY",
    "BTCUSD", "ETHUSD", "US30", "US100", "SPX500",
)
UNIVERSE_TOTAL = len(UNIVERSE)


def _norm(value) -> str:
    return str(value or "").strip().upper()


def mask_login(login) -> str:
    text = str(login or "").strip()
    return "***" + text[-3:] if len(text) > 3 else "***"


def _identity_digest(broker, mode, login, server) -> str:
    material = "|".join([
        _norm(broker), _norm(mode), str(login or "").strip(),
        str(server or "").strip(),
    ])
    return hashlib.sha256(material.encode()).hexdigest()


def claim_proves(claim, broker, mode, login, server) -> bool:
    """True only for a connected, identity-matched claim with balance
    > 0 and universe_resolved 17/17. Anything missing fails closed."""
    if not isinstance(claim, dict) or not claim.get("connected"):
        return False
    if _norm(claim.get("broker")) != _norm(broker):
        return False
    if _norm(claim.get("account_mode") or claim.get("mode")) != _norm(mode):
        return False
    if str(claim.get("login") or "").strip() != str(login or "").strip():
        return False
    if str(claim.get("server") or "").strip() != str(server or "").strip():
        return False
    balance = claim.get("balance")
    if (
        isinstance(balance, bool)
        or not isinstance(balance, (int, float))
        or not math.isfinite(float(balance))
        or float(balance) <= 0
    ):
        return False
    scanner = claim.get("scanner")
    if not isinstance(scanner, dict):
        return False
    resolved = scanner.get("universe_resolved")
    missing = scanner.get("universe_missing")
    total = scanner.get("universe_total")
    if resolved != UNIVERSE_TOTAL:
        return False
    if missing not in (0, None):
        return False
    if total not in (UNIVERSE_TOTAL, None):
        return False
    return True


def load_records(path: str | Path) -> list[dict]:
    try:
        value = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError):
        return []
    records = value.get("proofs") if isinstance(value, dict) else None
    if not isinstance(records, list):
        return []
    return [record for record in records if isinstance(record, dict)]


def _save_records(path: str | Path, records: list[dict]) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_name(target.name + ".tmp")
    tmp.write_text(
        json.dumps({"proofs": records}, separators=(",", ":")),
        encoding="utf-8",
    )
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    os.replace(tmp, target)


def record_proof(path, broker, mode, login, server, claim) -> dict:
    """Persist a masked proof record for this exact account. Idempotent:
    an existing record for the same identity digest is kept as-is."""
    digest = _identity_digest(broker, mode, login, server)
    records = load_records(path)
    for record in records:
        if record.get("identity_digest") == digest:
            return record
    scanner = claim.get("scanner") if isinstance(claim, dict) else {}
    record = {
        "broker": _norm(broker),
        "mode": _norm(mode),
        "login_masked": mask_login(login),
        "server": str(server or "").strip(),
        "identity_digest": digest,
        "balance_positive": True,
        "universe_resolved": scanner.get("universe_resolved"),
        "universe_total": UNIVERSE_TOTAL,
        "proven_at": int(time.time()),
        "source": "CONNECTED_CLAIM",
    }
    records.append(record)
    _save_records(path, records)
    return record


def observe_claim(path, claim) -> bool:
    """Record proof when a fresh claim proves its own identity.

    Called from the file-bridge tick; the claim there is already
    validated against the terminal profile (broker/mode/login/server),
    so its own fields are the identity to prove. Returns True when a
    proof record exists for it afterwards."""
    if not isinstance(claim, dict) or not claim.get("connected"):
        return False
    broker = claim.get("broker")
    mode = claim.get("account_mode") or claim.get("mode")
    login = claim.get("login")
    server = claim.get("server")
    if not (broker and mode and login and server):
        return False
    if not claim_proves(claim, broker, mode, login, server):
        return False
    try:
        record_proof(path, broker, mode, login, server, claim)
    except OSError:
        return False
    return True


def proof_status(path, broker, mode, login, server, claim=None) -> dict:
    """{proven, source} for the exact broker/mode/login/server.

    A proving claim is recorded as a side effect so the proof survives
    the claim losing its scanner block. Static proof is broker/mode
    level (terminal-proven demo brokers); dynamic proof is bound to the
    exact login/server by digest."""
    if (_norm(broker), _norm(mode)) in STATIC_PROVEN:
        return {"proven": True, "source": "STATIC_TERMINAL_PROVEN"}
    if claim is not None and claim_proves(claim, broker, mode, login, server):
        try:
            record_proof(path, broker, mode, login, server, claim)
        except OSError:
            pass
        return {"proven": True, "source": "CONNECTED_CLAIM"}
    digest = _identity_digest(broker, mode, login, server)
    for record in load_records(path):
        if record.get("identity_digest") == digest:
            return {"proven": True, "source": "PERSISTED_PROOF"}
    return {"proven": False, "source": "NOT_PROVEN"}

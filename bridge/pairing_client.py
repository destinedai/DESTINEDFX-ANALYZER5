"""Server-side permanent auto-pairing vault; never prints or logs credentials."""
from __future__ import annotations
import base64
import hashlib
import hmac
import re
import secrets
import time
import uuid
from datetime import datetime, timezone
from typing import Callable
from cryptography.fernet import Fernet, InvalidToken


class PermanentPairingError(Exception):
    def __init__(self, code: str):
        self.code = code
        super().__init__(code)


def ensure_auto_pairing_vault(connection, fernet: Fernet, now: float | None = None) -> bytes:
    """Create and verify one encrypted server-side seed, stable across Bridge restarts."""
    timestamp = float(now if now is not None else time.time())
    connection.execute(
        """CREATE TABLE IF NOT EXISTS auto_pairing_vault (
            vault_id TEXT PRIMARY KEY CHECK(vault_id='primary'),
            seed_enc TEXT NOT NULL,
            created REAL NOT NULL
        )"""
    )
    row = connection.execute(
        "SELECT seed_enc FROM auto_pairing_vault WHERE vault_id='primary'"
    ).fetchone()
    if row is None:
        seed = secrets.token_bytes(32)
        connection.execute(
            "INSERT INTO auto_pairing_vault(vault_id,seed_enc,created) VALUES('primary',?,?)",
            (fernet.encrypt(seed).decode("ascii"), timestamp),
        )
        return seed
    try:
        seed = fernet.decrypt(str(row["seed_enc"]).encode("ascii"))
    except (InvalidToken, ValueError, TypeError, KeyError) as exc:
        raise PermanentPairingError("AUTO_PAIR_VAULT_UNREADABLE") from exc
    if len(seed) != 32:
        raise PermanentPairingError("AUTO_PAIR_VAULT_INVALID")
    return seed


def ensure_permanent_pairing(
    connection,
    fernet: Fernet,
    *,
    owner_subject: str,
    owner_tenant: str,
    device_id: str,
    profile_key: str,
    now: float | None = None,
    token_factory: Callable[[int], str] = secrets.token_urlsafe,
) -> dict:
    """Create/reuse one permanent pairing per signed owner, device and broker profile."""
    timestamp = float(now if now is not None else time.time())
    subject, tenant = str(owner_subject or "").strip(), str(owner_tenant or "").strip()
    device, profile = str(device_id or "").strip().lower(), str(profile_key or "").strip().upper()
    if not subject or len(subject) > 256 or not tenant or len(tenant) > 256 or subject != tenant:
        raise PermanentPairingError("MANAGEMENT_IDENTITY_INVALID")
    if not re.fullmatch(r"[a-f0-9-]{36}", device):
        raise PermanentPairingError("DEVICE_ID_INVALID")
    if not re.fullmatch(r"(?:FBS|EXNESS|HFM|DERIV)_(?:DEMO|LIVE)", profile):
        raise PermanentPairingError("PROFILE_INVALID")
    connection.execute(
        """CREATE TABLE IF NOT EXISTS auto_pairings (
            owner_subject TEXT NOT NULL, owner_tenant TEXT NOT NULL,
            device_id TEXT NOT NULL, profile_key TEXT NOT NULL,
            pairing_id TEXT NOT NULL UNIQUE REFERENCES pairings(id) ON DELETE CASCADE,
            app_token_enc TEXT NOT NULL, pairing_code_enc TEXT NOT NULL,
            created REAL NOT NULL, updated REAL NOT NULL,
            PRIMARY KEY(owner_subject,owner_tenant,device_id,profile_key)
        )"""
    )
    seed = ensure_auto_pairing_vault(connection, fernet, timestamp)
    identity_key = "\x00".join((subject, tenant, device, profile)).encode("utf-8")
    row = connection.execute(
        """SELECT a.*,p.code_hash,p.app_hash,p.expires,p.consumed,p.revocation_pending,
                  COALESCE(m.revoked,0) AS managed_revoked
           FROM auto_pairings a JOIN pairings p ON p.id=a.pairing_id
           LEFT JOIN managed_accounts m ON m.pairing_id=p.id
           WHERE a.owner_subject=? AND a.owner_tenant=? AND a.device_id=? AND a.profile_key=?""",
        (subject, tenant, device, profile),
    ).fetchone()
    if row is None:
        app_token = base64.urlsafe_b64encode(
            hmac.new(seed, b"destinedfx-auto-app-v1\x00" + identity_key, hashlib.sha256).digest()
        ).decode("ascii").rstrip("=")
        pairing_code = token_factory(12)
        if not re.fullmatch(r"[A-Za-z0-9_-]{16,200}", pairing_code):
            raise PermanentPairingError("PAIRING_GENERATION_FAILED")
        pairing_id, expires = str(uuid.uuid4()), timestamp + 600.0
        connection.execute(
            """INSERT INTO pairings(id,code_hash,app_hash,expires,created,owner_subject,owner_tenant)
               VALUES(?,?,?,?,?,?,?)""",
            (pairing_id, hashlib.sha256(pairing_code.encode()).hexdigest(),
             hashlib.sha256(app_token.encode()).hexdigest(), expires, timestamp, subject, tenant),
        )
        connection.execute(
            """INSERT INTO auto_pairings(
                owner_subject,owner_tenant,device_id,profile_key,pairing_id,
                app_token_enc,pairing_code_enc,created,updated
            ) VALUES(?,?,?,?,?,?,?,?,?)""",
            (subject, tenant, device, profile, pairing_id,
             fernet.encrypt(app_token.encode()).decode("ascii"),
             fernet.encrypt(pairing_code.encode()).decode("ascii"), timestamp, timestamp),
        )
        return {"pairing_id": pairing_id, "app_token": app_token,
                "pairing_code": pairing_code, "expires_epoch": expires, "reused": False}
    if bool(row["revocation_pending"]) or bool(row["managed_revoked"]):
        raise PermanentPairingError("PAIRING_REVOKED")
    try:
        app_token = fernet.decrypt(str(row["app_token_enc"]).encode("ascii")).decode("ascii")
        pairing_code = fernet.decrypt(str(row["pairing_code_enc"]).encode("ascii")).decode("ascii")
    except (InvalidToken, ValueError, UnicodeError, TypeError) as exc:
        raise PermanentPairingError("AUTO_PAIR_CREDENTIALS_UNREADABLE") from exc
    token_hash = hashlib.sha256(app_token.encode()).hexdigest()
    if not hmac.compare_digest(token_hash, str(row["app_hash"])) or not re.fullmatch(r"[A-Za-z0-9_-]{32,200}", app_token):
        raise PermanentPairingError("AUTO_PAIR_CREDENTIALS_MISMATCH")
    expires, consumed = float(row["expires"]), bool(row["consumed"])
    if not consumed and expires <= timestamp:
        pairing_code = token_factory(12)
        if not re.fullmatch(r"[A-Za-z0-9_-]{16,200}", pairing_code):
            raise PermanentPairingError("PAIRING_GENERATION_FAILED")
        expires = timestamp + 600.0
        connection.execute(
            "UPDATE pairings SET code_hash=?,expires=? WHERE id=? AND consumed=0 AND revocation_pending=0",
            (hashlib.sha256(pairing_code.encode()).hexdigest(), expires, row["pairing_id"]),
        )
        connection.execute(
            """UPDATE auto_pairings SET pairing_code_enc=?,updated=?
               WHERE owner_subject=? AND owner_tenant=? AND device_id=? AND profile_key=?""",
            (fernet.encrypt(pairing_code.encode()).decode("ascii"), timestamp, subject, tenant, device, profile),
        )
    elif not consumed and not re.fullmatch(r"[A-Za-z0-9_-]{16,200}", pairing_code):
        raise PermanentPairingError("AUTO_PAIR_CREDENTIALS_INVALID")
    return {"pairing_id": str(row["pairing_id"]), "app_token": app_token,
            "pairing_code": pairing_code, "expires_epoch": expires, "reused": True}

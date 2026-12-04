import hashlib
import sqlite3
import uuid
import pytest
from cryptography.fernet import Fernet
from pairing_client import PermanentPairingError, ensure_auto_pairing_vault, ensure_permanent_pairing


def database():
    connection = sqlite3.connect(":memory:")
    connection.row_factory = sqlite3.Row
    connection.execute("""CREATE TABLE pairings(
        id TEXT PRIMARY KEY, code_hash TEXT NOT NULL, app_hash TEXT NOT NULL,
        expires REAL NOT NULL, consumed INTEGER NOT NULL DEFAULT 0,
        created REAL NOT NULL, owner_subject TEXT, owner_tenant TEXT,
        revocation_pending INTEGER NOT NULL DEFAULT 0)""")
    connection.execute("CREATE TABLE managed_accounts(pairing_id TEXT PRIMARY KEY, revoked INTEGER NOT NULL DEFAULT 0)")
    return connection


def create(connection, fernet, *, device=None, profile="FBS_DEMO", now=100.0, subject="owner"):
    return ensure_permanent_pairing(
        connection, fernet, owner_subject=subject, owner_tenant=subject,
        device_id=device or str(uuid.uuid4()), profile_key=profile, now=now,
    )


def test_vault_seed_is_encrypted_and_stable_across_boots():
    connection, fernet = database(), Fernet(Fernet.generate_key())
    first = ensure_auto_pairing_vault(connection, fernet, now=100.0)
    encrypted = connection.execute("SELECT seed_enc FROM auto_pairing_vault").fetchone()["seed_enc"]
    assert first == ensure_auto_pairing_vault(connection, fernet, now=200.0)
    assert fernet.decrypt(encrypted.encode()) == first
    assert first.hex() not in encrypted


def test_pairing_reuses_identity_and_database_contains_only_ciphertext():
    connection, fernet, device = database(), Fernet(Fernet.generate_key()), str(uuid.uuid4())
    first = create(connection, fernet, device=device)
    second = create(connection, fernet, device=device, now=200.0)
    assert first["pairing_id"] == second["pairing_id"]
    assert first["app_token"] == second["app_token"]
    assert first["pairing_code"] == second["pairing_code"]
    assert first["reused"] is False and second["reused"] is True
    stored = connection.execute("SELECT app_token_enc,pairing_code_enc FROM auto_pairings").fetchone()
    assert first["app_token"] not in stored["app_token_enc"]
    assert first["pairing_code"] not in stored["pairing_code_enc"]
    pairing = connection.execute("SELECT * FROM pairings").fetchone()
    assert hashlib.sha256(first["app_token"].encode()).hexdigest() == pairing["app_hash"]
    assert hashlib.sha256(first["pairing_code"].encode()).hexdigest() == pairing["code_hash"]


def test_expired_unclaimed_terminal_code_rotates_but_app_token_stays_permanent():
    connection, fernet, device = database(), Fernet(Fernet.generate_key()), str(uuid.uuid4())
    first = create(connection, fernet, device=device)
    second = create(connection, fernet, device=device, now=701.0)
    assert first["app_token"] == second["app_token"]
    assert first["pairing_code"] != second["pairing_code"]
    assert second["expires_epoch"] == 1301.0


def test_revoked_pairing_is_never_silently_recreated():
    connection, fernet, device = database(), Fernet(Fernet.generate_key()), str(uuid.uuid4())
    first = create(connection, fernet, device=device)
    connection.execute("UPDATE pairings SET revocation_pending=1 WHERE id=?", (first["pairing_id"],))
    with pytest.raises(PermanentPairingError, match="PAIRING_REVOKED"):
        create(connection, fernet, device=device, now=200.0)


def test_pairing_is_scoped_to_owner_device_and_profile():
    connection, fernet, device = database(), Fernet(Fernet.generate_key()), str(uuid.uuid4())
    first = create(connection, fernet, device=device)
    other_profile = create(connection, fernet, device=device, profile="EXNESS_DEMO")
    other_device = create(connection, fernet, profile="FBS_DEMO")
    assert len({first["pairing_id"], other_profile["pairing_id"], other_device["pairing_id"]}) == 3
    with pytest.raises(PermanentPairingError, match="MANAGEMENT_IDENTITY_INVALID"):
        ensure_permanent_pairing(connection, fernet, owner_subject="owner", owner_tenant="different",
                                  device_id=device, profile_key="FBS_DEMO", now=100.0)

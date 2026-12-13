#!/usr/bin/env python3
"""Print shell assignments for one saved MT5 account (password included).

Used only by mt5_login.sh for an account switch. The Bridge stores the
password encrypted; this helper decrypts it inside this process and prints
shell-escaped assignments on stdout. Nothing is logged. The caller keeps
the values in its own environment only.

The broker and mode are printed too. The phone sends only the account id, so
without them mt5_login.sh fell back to DERIV/DEMO and every FBS, Exness or
HFM switch became "NOT SET".

The vault key is read from CREDENTIALS_FERNET_KEY (or its _FILE), or from
.data/secrets/CREDENTIALS_FERNET_KEY. The Bridge app is imported only as a
last resort, because a bare system python3 may not have its dependencies.
"""
import os
import shlex
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def find_db() -> Path:
    candidates = [
        Path(os.getenv("BRIDGE_DB_PATH", "")) if os.getenv("BRIDGE_DB_PATH") else None,
        Path(os.getenv("DESTINEDFX_DB", "")) if os.getenv("DESTINEDFX_DB") else None,
        ROOT / ".data" / "bridge.sqlite3",
        ROOT / ".data" / "destinedfx.db",
        ROOT / ".data" / "bridge.db",
        ROOT / "bridge" / ".data" / "destinedfx.db",
    ]
    for path in candidates:
        if path and path.is_file():
            return path
    try:
        sys.path.insert(0, str(ROOT / "bridge"))
        import app as bridge_app
        return Path(bridge_app.DB_PATH)
    except Exception:
        return ROOT / ".data" / "bridge.sqlite3"


def _key_bytes() -> bytes:
    key = os.getenv("CREDENTIALS_FERNET_KEY", "").strip()
    if key:
        return key.encode()
    for candidate in (
        os.getenv("CREDENTIALS_FERNET_KEY_FILE", "").strip(),
        str(ROOT / ".data" / "secrets" / "CREDENTIALS_FERNET_KEY"),
    ):
        if not candidate:
            continue
        try:
            value = Path(candidate).read_text(encoding="utf-8").strip()
        except OSError:
            continue
        if value:
            return value.encode()
    raise RuntimeError("no vault key")


def decrypt(value: str) -> str:
    if not value:
        return ""
    try:
        from cryptography.fernet import Fernet
        return Fernet(_key_bytes()).decrypt(value.encode()).decode()
    except Exception:
        pass
    try:
        sys.path.insert(0, str(ROOT / "bridge"))
        import app as bridge_app
        fernet, _ = bridge_app.managed_config()
        return fernet.decrypt((value or "").encode()).decode()
    except Exception:
        return ""


def main() -> int:
    if len(sys.argv) < 2:
        return 2
    account_id = sys.argv[1].strip()
    if not account_id:
        return 2
    db_path = find_db()
    if not db_path.is_file():
        return 1
    conn = sqlite3.connect(str(db_path))
    conn.row_factory = sqlite3.Row
    try:
        row = conn.execute(
            "SELECT login_enc, server_enc, password_enc, broker_brand, account_mode "
            "FROM saved_accounts WHERE id=? AND revoked=0",
            (account_id,),
        ).fetchone()
        if row is None:
            row = conn.execute(
                "SELECT login_enc, server_enc, password_enc, broker_brand, account_mode "
                "FROM managed_accounts WHERE pairing_id=?",
                (account_id,),
            ).fetchone()
    finally:
        conn.close()
    if row is None:
        return 1
    login = decrypt(row["login_enc"])
    server = decrypt(row["server_enc"])
    password = decrypt(row["password_enc"])
    if not login or not server or not password:
        return 1
    print(f"MT5_LOGIN={shlex.quote(login)}")
    print(f"MT5_SERVER={shlex.quote(server)}")
    print(f"MT5_PASSWORD={shlex.quote(password)}")
    try:
        brand = str(row["broker_brand"] or "").strip().upper()
    except (IndexError, KeyError):
        brand = ""
    try:
        mode = str(row["account_mode"] or "").strip().upper()
    except (IndexError, KeyError):
        mode = ""
    if brand:
        print(f"MT5_BROKER={shlex.quote(brand)}")
    if mode in ("DEMO", "LIVE"):
        print(f"MT5_MODE={shlex.quote(mode)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

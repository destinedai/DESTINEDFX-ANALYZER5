#!/usr/bin/env python3
"""Create one manual app pairing when the automatic vault cannot start.

Use this on a local host (Lightning AI Studio, a laptop) when /health reports
"pairing_vault": "FAILED_...". It writes only hashes to the database and prints
the pairing code and app token one time. Keep that output private.

    .venv-bridge/bin/python scripts/lightning/manual_pairing.py
"""
import json
import os
import secrets
import sys
import time
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
os.environ.setdefault("BRIDGE_DB_PATH", os.path.join(ROOT, ".data", "bridge.sqlite3"))
sys.path[:0] = [ROOT, os.path.join(ROOT, "bridge")]

import bridge.app as bridge  # noqa: E402


def main():
    bridge.db().close()  # apply the schema before the insert
    code = secrets.token_urlsafe(12)
    app_token = bridge.token()
    pairing_id = str(uuid.uuid4())
    now = time.time()
    with bridge.tx(True) as connection:
        connection.execute(
            "INSERT INTO pairings(id,code_hash,app_hash,expires,created) VALUES(?,?,?,?,?)",
            (pairing_id, bridge.digest(code), bridge.digest(app_token), now + 600.0, now),
        )
    print(json.dumps({
        "pairing_id": pairing_id,
        "pairing_code": code,
        "app_token": app_token,
        "expires_epoch": now + 600.0,
        "database": bridge.DB_PATH,
        "note": "Send Authorization: Bearer <app_token> to the Bridge. This token is shown once.",
    }, indent=2))


if __name__ == "__main__":
    main()

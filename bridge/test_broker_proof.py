"""Entry proof gate: unproven broker/mode entries fail closed.

Static terminal-proven demos (Deriv/Exness/FBS DEMO) pass; everything
else needs a dynamic proof: connected identity-matched claim, balance
> 0, universe_resolved 17/17, persisted masked on the bridge.
"""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

import broker_proof  # noqa: E402


def _claim(**overrides):
    claim = {
        "connected": True,
        "broker": "HFM",
        "account_mode": "DEMO",
        "login": "12345678",
        "server": "HFMarketsGlobal-Demo",
        "balance": 100000.0,
        "scanner": {"universe_resolved": 17, "universe_missing": 0,
                    "universe_total": 17},
    }
    claim.update(overrides)
    return claim


def test_static_proven_demos_pass_without_claim(tmp_path):
    path = tmp_path / "broker_proof.json"
    for broker in ("DERIV", "EXNESS", "FBS"):
        status = broker_proof.proof_status(
            path, broker, "DEMO", "999", f"{broker}-Demo")
        assert status == {"proven": True, "source": "STATIC_TERMINAL_PROVEN"}


def test_unproven_broker_and_live_fail_closed(tmp_path):
    path = tmp_path / "broker_proof.json"
    assert broker_proof.proof_status(
        path, "HFM", "DEMO", "12345678", "HFMarketsGlobal-Demo"
    )["proven"] is False
    # FBS live sign-in ready is not entry proof.
    assert broker_proof.proof_status(
        path, "FBS", "LIVE", "12345678", "FBS-Real"
    )["proven"] is False
    assert broker_proof.proof_status(
        path, "DERIV", "LIVE", "12345678", "Deriv-Server"
    )["proven"] is False


def test_dynamic_proof_records_masked_and_persists(tmp_path):
    path = tmp_path / "broker_proof.json"
    claim = _claim()
    status = broker_proof.proof_status(
        path, "HFM", "DEMO", "12345678", "HFMarketsGlobal-Demo", claim=claim)
    assert status == {"proven": True, "source": "CONNECTED_CLAIM"}
    stored = path.read_text()
    assert "12345678" not in stored
    record = json.loads(stored)["proofs"][0]
    assert record["login_masked"] == "***678"
    assert record["universe_resolved"] == 17
    # Persisted proof serves later START/order without the claim...
    assert broker_proof.proof_status(
        path, "HFM", "DEMO", "12345678", "HFMarketsGlobal-Demo"
    ) == {"proven": True, "source": "PERSISTED_PROOF"}
    # ...but only for that exact login/server/mode.
    assert broker_proof.proof_status(
        path, "HFM", "DEMO", "87654321", "HFMarketsGlobal-Demo"
    )["proven"] is False
    assert broker_proof.proof_status(
        path, "HFM", "LIVE", "12345678", "HFMarketsGlobal-Demo"
    )["proven"] is False


def test_claim_must_be_connected_matched_funded_and_17_of_17():
    base = ("HFM", "DEMO", "12345678", "HFMarketsGlobal-Demo")
    assert broker_proof.claim_proves(_claim(), *base) is True
    assert broker_proof.claim_proves(_claim(connected=False), *base) is False
    assert broker_proof.claim_proves(_claim(balance=0), *base) is False
    assert broker_proof.claim_proves(_claim(balance=None), *base) is False
    assert broker_proof.claim_proves(_claim(login="999"), *base) is False
    assert broker_proof.claim_proves(_claim(server="Other-Demo"), *base) is False
    assert broker_proof.claim_proves(_claim(broker="FBS"), *base) is False
    assert broker_proof.claim_proves(_claim(account_mode="LIVE"), *base) is False
    assert broker_proof.claim_proves(
        _claim(scanner={"universe_resolved": 16, "universe_missing": 1,
                        "universe_total": 17}), *base) is False
    assert broker_proof.claim_proves(_claim(scanner={}), *base) is False
    assert broker_proof.claim_proves(None, *base) is False


def test_observe_claim_records_only_proving_claims(tmp_path):
    path = tmp_path / "broker_proof.json"
    assert broker_proof.observe_claim(path, _claim(balance=0)) is False
    assert not path.exists()
    assert broker_proof.observe_claim(path, _claim()) is True
    assert broker_proof.observe_claim(path, _claim()) is True  # idempotent
    assert len(json.loads(path.read_text())["proofs"]) == 1


def test_app_gate_wiring_present_and_upload_not_referenced_by_app():
    root = Path(__file__).parent.parent
    app_py = (root / "bridge" / "app.py").read_text()
    # Gate on execution START (file + HTTP) and opening orders (file + HTTP).
    assert app_py.count("_require_broker_proven(") >= 5  # def + 4 call sites
    assert "BROKER_NOT_PROVEN" in app_py
    assert "_ensure_catalogue_seed,'startup'" in app_py
    assert "_ensure_catalogue_seed('login')" in app_py
    # App must not reference the ops upload endpoint or any upload UI.
    kotlin = "\n".join(
        path.read_text(errors="ignore")
        for path in (root / "app" / "src" / "main").rglob("*.kt")
    )
    assert "servers-dat" not in kotlin
    assert "uploadServersDat" not in kotlin
    assert "onUploadServersDat" not in kotlin
    assert "upload_servers_dat" not in kotlin

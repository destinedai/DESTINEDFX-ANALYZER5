import os, uuid
os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
os.environ.setdefault('BRIDGE_DB_PATH', f'/tmp/destinedfx-bridge-attest-{os.getpid()}-{uuid.uuid4().hex}.sqlite3')
import pytest
from fastapi.testclient import TestClient
import app
import host_identity as hi

client = TestClient(app.app, base_url='https://testserver')


@pytest.fixture
def persistent(tmp_path, monkeypatch):
    enrol_dir, data = tmp_path / "enrol", tmp_path / "data"
    data.mkdir()
    e = hi.enrol(enrol_dir, data)
    for name in ("CODESPACES", "CODESPACE_NAME"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setattr(hi, "TRUSTED_OWNER_UID", os.getuid())   # test-only: CI is not root
    monkeypatch.setattr(hi, "filesystem_type", lambda *a, **k: "ext4")
    monkeypatch.setattr(app, "HOST_ENROLMENT_DIR", str(enrol_dir))
    monkeypatch.setattr(app, "DB_PATH", str(data / "bridge.sqlite3"))
    monkeypatch.setattr(app, "HOST_PROFILE", "PERSISTENT")
    monkeypatch.setattr(app, "HOST_CHALLENGES", hi.ChallengeBook())
    app._HOST_PROFILE_CHECK.update(at=0.0, profile="PERSISTENT")
    return e, enrol_dir, data


def attest():
    c = client.post("/v1/host/challenge").json()["challenge"]
    return c, client.post("/v1/host/attest", json={"challenge": c})


def test_ephemeral_host_has_no_identity_endpoints(monkeypatch):
    monkeypatch.setattr(app, "HOST_PROFILE", "EPHEMERAL")
    assert client.get("/v1/host/identity").status_code == 404
    assert client.post("/v1/host/challenge").status_code == 404
    assert client.post("/v1/host/attest", json={"challenge": "A" * 43}).status_code == 404
    assert client.get("/health").json()["host_profile"] == "EPHEMERAL"


def test_signed_attestation_verifies_against_pinned_key(persistent):
    e, _, _ = persistent
    c, r = attest()
    assert r.status_code == 200
    st = hi.verify_statement(r.json(), e.public_key_spki_b64u, c)
    assert st["host_id"] == e.host_id and st["storage_id"] == e.storage_id
    assert "PRIVATE" not in r.text
    assert client.get("/v1/host/identity").json()["public_key_spki_b64u"] == e.public_key_spki_b64u


def test_replay_and_unissued_challenge_rejected(persistent):
    c, r = attest()
    assert r.status_code == 200
    assert client.post("/v1/host/attest", json={"challenge": c}).status_code == 409
    assert client.post("/v1/host/attest", json={"challenge": "B" * 43}).status_code == 409
    assert client.post("/v1/host/attest", json={"challenge": c, "extra": 1}).status_code == 422


def test_attestation_and_health_fail_closed_when_storage_identity_changes(persistent):
    e, enrol_dir, data = persistent
    assert client.get("/health").json()["host_profile"] == "PERSISTENT"
    (data / ".destinedfx-storage-id").unlink()
    c = client.post("/v1/host/challenge").json()["challenge"]
    r = client.post("/v1/host/attest", json={"challenge": c})
    assert r.status_code == 503 and r.json()["detail"]["code"] == "STORAGE_MARKER_MISSING"
    app._HOST_PROFILE_CHECK.update(at=0.0)
    assert client.get("/health").json()["host_profile"] == "EPHEMERAL"  # downgraded at runtime
    with pytest.raises(Exception):
        app.require_live_persistent_host()


def test_broken_signing_key_downgrades_health_and_blocks_live_immediately(persistent):
    _, enrol_dir, _ = persistent
    assert client.get("/health").json()["host_profile"] == "PERSISTENT"
    app.require_live_persistent_host()
    (enrol_dir / "host-signing-key.pem").unlink()
    # LIVE gating must not wait for the reporting cache to expire.
    with pytest.raises(app.HTTPException) as x:
        app.require_live_persistent_host()
    assert x.value.detail["code"] == "LIVE_REQUIRES_PERSISTENT_HOST"
    assert client.get("/health").json()["host_profile"] == "EPHEMERAL"
    _, r = attest()
    assert r.status_code == 503 and r.json()["detail"]["code"] == "SIGNING_KEY_MISSING"


def test_startup_refuses_persistent_without_a_usable_signing_key(persistent, monkeypatch):
    _, enrol_dir, data = persistent
    db = str(data / "bridge.sqlite3")
    monkeypatch.setenv("EXECUTION_STORAGE_DURABLE", "true")
    assert app.configured_host_profile("PERSISTENT", db_path=db) == "PERSISTENT"
    (enrol_dir / "host-signing-key.pem").write_text("broken")
    with pytest.raises(ValueError, match="SIGNING_KEY_UNAVAILABLE"):
        app.configured_host_profile("PERSISTENT", db_path=db)


def test_replaced_enrolment_changes_key_so_pinned_phone_rejects(persistent):
    e, enrol_dir, data = persistent
    hi.enrol(enrol_dir, data, replace=True, replace_confirm="REPLACE-HOST-IDENTITY")
    c, r = attest()
    assert r.status_code == 200
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_statement(r.json(), e.public_key_spki_b64u, c)
    assert x.value.code == "SIGNATURE_INVALID"


def test_codespaces_cannot_report_persistent_even_with_enrolment(persistent, monkeypatch):
    monkeypatch.setenv("CODESPACES", "true")
    app._HOST_PROFILE_CHECK.update(at=0.0)
    assert client.get("/health").json()["host_profile"] == "EPHEMERAL"

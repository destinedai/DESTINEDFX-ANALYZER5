def register(client, email="alice@example.com", owner_setup_token=None):
    body = {"email": email, "password": "Correct horse battery staple 92!"}
    if owner_setup_token is not None:
        body["owner_setup_token"] = owner_setup_token
    return client.post("/api/v1/auth/register", json=body)

def login(client, email="alice@example.com"):
    return client.post("/api/v1/auth/login", json={"email": email, "password": "Correct horse battery staple 92!"})


def test_owner_registration_requires_host_issued_token_and_is_single_admin(client, monkeypatch):
    from app import main
    from pydantic import SecretStr

    monkeypatch.setattr(main.settings, "admin_emails", "owner@example.com,second-owner@example.com")
    monkeypatch.setattr(main.settings, "owner_setup_token", SecretStr("owner-setup-" + "x" * 64))

    assert register(client, "owner@example.com").status_code == 403
    assert register(client, "owner@example.com", "wrong-" + "x" * 64).status_code == 403

    response = register(client, "owner@example.com", "owner-setup-" + "x" * 64)
    assert response.status_code == 201
    assert response.json()["email"] == "owner@example.com"

    assert register(client, "second-owner@example.com", "owner-setup-" + "x" * 64).status_code == 409
    assert register(client, "member@example.com").status_code == 201
    token = login(client, "owner@example.com").json()["access_token"]
    assert client.get("/api/v1/admin/audit-events", headers={"Authorization": "Bearer " + token}).status_code == 200
    member_token = login(client, "member@example.com").json()["access_token"]
    assert client.get("/api/v1/admin/audit-events", headers={"Authorization": "Bearer " + member_token}).status_code == 403


def test_auth_preferences_isolation_and_revoke(client):
    assert register(client).status_code == 201
    assert register(client, "bob@example.com").status_code == 201
    a, b = login(client).json(), login(client, "bob@example.com").json()
    ah = {"Authorization": "Bearer " + a["access_token"]}
    bh = {"Authorization": "Bearer " + b["access_token"]}
    assert client.put("/api/v1/preferences/theme", json={"value": {"mode": "dark"}}, headers=ah).status_code == 200
    assert client.get("/api/v1/preferences", headers=bh).json() == {}
    assert client.get("/api/v1/auth/me", headers=ah).json()["email"] == "alice@example.com"
    assert client.post("/api/v1/auth/logout", headers=ah).status_code == 204
    assert client.get("/api/v1/auth/me", headers=ah).status_code == 401

def test_device_notifications_and_public_allowlist(client):
    register(client)
    token = login(client).json()["access_token"]
    h = {"Authorization": "Bearer " + token}
    assert client.put("/api/v1/devices", json={"device_id": "phone-1", "platform": "android"}, headers=h).status_code == 200
    assert client.put("/api/v1/notification-preferences", json={"value": {"push": False}}, headers=h).json() == {"push": False}
    cfg = client.get("/api/v1/app-config").json()
    assert set(cfg) == {"minimum_supported_version", "maintenance"}
    assert "https://example.invalid" not in str(cfg)

def test_validation_correlation_and_health(client):
    r = client.post("/api/v1/auth/register", json={"email": "bad", "password": "short"})
    assert r.status_code == 422
    assert r.headers["X-Correlation-ID"]
    assert client.get("/health").json() == {"status": "ok"}
    assert client.get("/api/v1/admin/audit-events").status_code == 401
    assert client.get("/api/v1/service-status").json()["database"] == "connected"

def test_service_status_reports_database_failure(client, monkeypatch):
    from app import main
    from sqlalchemy.orm import Session
    original_execute = Session.execute
    def unavailable(self, *args, **kwargs):
        raise RuntimeError("database unavailable")
    monkeypatch.setattr(Session, "execute", unavailable)
    response = client.get("/api/v1/service-status")
    assert response.status_code == 503
    assert response.json()["status"] == "degraded"
    assert response.json()["database"] == "unavailable"
    monkeypatch.setattr(Session, "execute", original_execute)


def test_live_step_up_requires_reauthentication_and_returns_signed_assertion(client, monkeypatch):
    from app import main
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    key = Ed25519PrivateKey.generate()
    pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode()
    monkeypatch.setattr(main.settings, "step_up_private_key_pem", type(main.settings.step_up_private_key_pem)(pem))
    register(client)
    token = login(client).json()["access_token"]
    headers = {"Authorization": "Bearer " + token}
    body = {
        "password": "Correct horse battery staple 92!",
        "pairing_id": "pairing-1",
        "challenge_id": "challenge-1",
        "typed_confirmation": "ARM LIVE FBS 700001",
        "broker_brand": "FBS",
        "login": "700001",
        "server": "FBS-Live",
        "account_mode": "LIVE",
        "credential_generation": "generation-1",
    }
    response = client.post("/api/v1/auth/live-step-up", json=body, headers=headers)
    assert response.status_code == 200
    assert len(response.json()["assertion"]) >= 100
    body["password"] = "wrong password"
    assert client.post("/api/v1/auth/live-step-up", json=body, headers=headers).status_code == 401



def test_bridge_verification_key_endpoint_publishes_only_ed25519_public_key(monkeypatch, client):
    from app import main
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

    key = Ed25519PrivateKey.generate()
    private_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode()
    monkeypatch.setattr(
        main.settings,
        "step_up_private_key_pem",
        type(main.settings.step_up_private_key_pem)(private_pem),
    )
    monkeypatch.setattr(main.settings, "step_up_issuer", " destinedfx-management \t")
    monkeypatch.setattr(main.settings, "step_up_audience", " destinedfx-bridge ")
    response = client.get("/api/v1/auth/bridge-verification-key")
    assert response.status_code == 200
    payload = response.json()
    assert payload["algorithm"] == "EdDSA"
    assert payload["issuer"] == "destinedfx-management"
    assert payload["audience"] == "destinedfx-bridge"
    assert "PRIVATE KEY" not in payload["public_key_pem"]
    exported = serialization.load_pem_public_key(payload["public_key_pem"].encode())
    assert exported.public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    ) == key.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )


def test_bridge_verification_key_endpoint_fails_closed_without_signing_key(monkeypatch, client):
    from app import main
    monkeypatch.setattr(
        main.settings,
        "step_up_private_key_pem",
        type(main.settings.step_up_private_key_pem)(""),
    )
    response = client.get("/api/v1/auth/bridge-verification-key")
    assert response.status_code == 503


def test_codespaces_owner_token_is_released_only_to_the_github_codespace_owner(client, monkeypatch):
    import json
    from app import main
    from pydantic import SecretStr

    owner_token = "owner-setup-" + "x" * 64
    monkeypatch.setattr(main.settings, "owner_setup_token", SecretStr(owner_token))
    monkeypatch.setattr(main.settings, "admin_emails", "")
    monkeypatch.setenv("CODESPACES", "true")
    monkeypatch.setenv("DESTINEDFX_CODESPACES_OWNER_BOOTSTRAP", "true")
    monkeypatch.setenv("GITHUB_USER", "destinedai")

    class GitHubResponse:
        status = 200
        def __enter__(self):
            return self
        def __exit__(self, *_args):
            return False
        def geturl(self):
            return "https://api.github.com/user"
        def read(self, _size):
            return json.dumps({"login": "destinedai"}).encode()

    calls = []
    def fake_urlopen(request, timeout):
        calls.append((request.full_url, request.get_header("Authorization"), timeout))
        return GitHubResponse()
    monkeypatch.setattr(main.urllib.request, "urlopen", fake_urlopen)

    response = client.get(
        "/api/v1/auth/owner-setup-token",
        headers={"X-GitHub-Owner-Authorization": "Bearer ghu_" + "a" * 48},
    )
    assert response.status_code == 200
    assert response.json() == {"owner_setup_token": owner_token}
    assert calls == [("https://api.github.com/user", "Bearer ghu_" + "a" * 48, 8)]

    # The fetched one-time token can register the first owner even when the
    # Codespaces host does not know the owner's email address in advance.
    registered = register(client, "phone-owner@example.com", owner_token)
    assert registered.status_code == 201
    assert registered.json()["email"] == "phone-owner@example.com"
    # A second token request is rejected only after the first admin exists.
    assert client.get(
        "/api/v1/auth/owner-setup-token",
        headers={"X-GitHub-Owner-Authorization": "Bearer ghu_" + "a" * 48},
    ).status_code == 409


def test_codespaces_owner_token_rejects_other_github_accounts_and_non_codespaces_hosts(client, monkeypatch):
    import json
    from app import main
    from pydantic import SecretStr

    monkeypatch.setattr(main.settings, "owner_setup_token", SecretStr("owner-setup-" + "x" * 64))
    monkeypatch.setenv("CODESPACES", "true")
    monkeypatch.setenv("DESTINEDFX_CODESPACES_OWNER_BOOTSTRAP", "true")
    monkeypatch.setenv("GITHUB_USER", "destinedai")

    class GitHubResponse:
        status = 200
        def __enter__(self):
            return self
        def __exit__(self, *_args):
            return False
        def geturl(self):
            return "https://api.github.com/user"
        def read(self, _size):
            return json.dumps({"login": "somebody-else"}).encode()

    monkeypatch.setattr(main.urllib.request, "urlopen", lambda *_args, **_kwargs: GitHubResponse())
    response = client.get(
        "/api/v1/auth/owner-setup-token",
        headers={"X-GitHub-Owner-Authorization": "Bearer ghu_" + "b" * 48},
    )
    assert response.status_code == 403

    monkeypatch.setenv("DESTINEDFX_CODESPACES_OWNER_BOOTSTRAP", "false")
    assert client.get(
        "/api/v1/auth/owner-setup-token",
        headers={"X-GitHub-Owner-Authorization": "Bearer ghu_" + "b" * 48},
    ).status_code == 404


def test_bridge_identity_generator_signs_with_normalized_issuer_and_audience(monkeypatch, client):
    from app import main
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

    key = Ed25519PrivateKey.generate()
    private_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode()
    monkeypatch.setattr(
        main.settings,
        "step_up_private_key_pem",
        type(main.settings.step_up_private_key_pem)(private_pem),
    )
    monkeypatch.setattr(main.settings, "step_up_issuer", " destinedfx-management \t")
    monkeypatch.setattr(main.settings, "step_up_audience", " destinedfx-bridge ")

    assert register(client).status_code == 201
    access_token = login(client).json()["access_token"]
    response = client.post(
        "/api/v1/auth/bridge-identity",
        headers={"Authorization": "Bearer " + access_token},
    )
    assert response.status_code == 200, response.text
    claims = main.jwt.decode(
        response.json()["assertion"],
        key.public_key(),
        algorithms=["EdDSA"],
        issuer="destinedfx-management",
        audience="destinedfx-bridge",
    )
    assert claims["iss"] == "destinedfx-management"
    assert claims["aud"] == "destinedfx-bridge"
    assert claims["purpose"] == "bridge_pairing"

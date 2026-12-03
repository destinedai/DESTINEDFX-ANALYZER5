import os

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from pydantic import ValidationError

from app.config import Settings


def _private_file(path, value):
    path.write_text(value, encoding="utf-8")
    path.chmod(0o600)
    return path


def test_settings_builds_postgres_url_from_protected_password_file(monkeypatch, tmp_path):
    password_file = _private_file(tmp_path / "postgres-password", "local-db:password/#")
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL_FILE", raising=False)
    monkeypatch.setenv("POSTGRES_PASSWORD_FILE", str(password_file))
    monkeypatch.setenv("POSTGRES_USER", "destinedfx_app")
    monkeypatch.setenv("POSTGRES_DB", "app_management")
    monkeypatch.setenv("POSTGRES_HOST", "127.0.0.1")
    monkeypatch.setenv("POSTGRES_PORT", "5433")

    settings = Settings(_env_file=None)
    url = settings.database_url.get_secret_value()
    assert url == (
        "postgresql+psycopg://destinedfx_app:local-db%3Apassword%2F%23"
        "@127.0.0.1:5433/app_management"
    )
    assert "local-db:password" not in url


def test_settings_rejects_world_readable_postgres_password_file(monkeypatch, tmp_path):
    password_file = tmp_path / "postgres-password"
    password_file.write_text("not-private", encoding="utf-8")
    password_file.chmod(0o644)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL_FILE", raising=False)
    monkeypatch.setenv("POSTGRES_PASSWORD_FILE", str(password_file))

    with pytest.raises(ValidationError):
        Settings(_env_file=None)


def test_settings_loads_management_signing_key_from_protected_credential(monkeypatch, tmp_path):
    key = Ed25519PrivateKey.generate()
    pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode("ascii")
    key_file = _private_file(tmp_path / "step-up-private-key", pem)
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.delenv("STEP_UP_PRIVATE_KEY_PEM", raising=False)
    monkeypatch.setenv("STEP_UP_PRIVATE_KEY_PEM_FILE", str(key_file))

    settings = Settings(_env_file=None)
    loaded = settings.step_up_private_key_pem.get_secret_value()
    restored = serialization.load_pem_private_key(loaded.encode("ascii"), password=None)
    assert restored.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    ) == key.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )


def test_settings_loads_owner_setup_token_from_protected_credential(monkeypatch, tmp_path):
    token_file = _private_file(tmp_path / "owner-setup-token", "owner-setup-" + "x" * 64)
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.delenv("OWNER_SETUP_TOKEN", raising=False)
    monkeypatch.setenv("OWNER_SETUP_TOKEN_FILE", str(token_file))
    settings = Settings(_env_file=None)
    assert settings.owner_setup_token.get_secret_value() == "owner-setup-" + "x" * 64


def test_settings_rejects_public_owner_setup_token_file(monkeypatch, tmp_path):
    token_file = tmp_path / "owner-setup-token"
    token_file.write_text("owner-setup-" + "x" * 64, encoding="ascii")
    token_file.chmod(0o644)
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.delenv("OWNER_SETUP_TOKEN", raising=False)
    monkeypatch.setenv("OWNER_SETUP_TOKEN_FILE", str(token_file))
    with pytest.raises(ValidationError):
        Settings(_env_file=None)


def test_settings_rejects_public_management_signing_key_file(monkeypatch, tmp_path):
    key = Ed25519PrivateKey.generate()
    pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode("ascii")
    key_file = tmp_path / "private.pem"
    key_file.write_text(pem, encoding="ascii")
    key_file.chmod(0o644)
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.delenv("STEP_UP_PRIVATE_KEY_PEM", raising=False)
    monkeypatch.setenv("STEP_UP_PRIVATE_KEY_PEM_FILE", str(key_file))

    with pytest.raises(ValidationError):
        Settings(_env_file=None)


def test_settings_trims_step_up_issuer_and_audience_environment(monkeypatch):
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.setenv("STEP_UP_ISSUER", " \tdestinedfx-management \r\n")
    monkeypatch.setenv("STEP_UP_AUDIENCE", " destinedfx-bridge ")
    settings = Settings(_env_file=None)
    assert settings.step_up_issuer == "destinedfx-management"
    assert settings.step_up_audience == "destinedfx-bridge"


@pytest.mark.parametrize(
    ("environment_name", "value"),
    [
        ("STEP_UP_ISSUER", "destinedfx-management\\u200b"),
        ("STEP_UP_AUDIENCE", "destinedfx-bridge\\u200b"),
    ],
)
def test_settings_rejects_invisible_unicode_in_step_up_identifiers(
    monkeypatch, environment_name, value
):
    monkeypatch.setenv("DATABASE_URL", "postgresql+psycopg://test:test@127.0.0.1/test")
    monkeypatch.setenv(environment_name, value)
    with pytest.raises(ValidationError):
        Settings(_env_file=None)

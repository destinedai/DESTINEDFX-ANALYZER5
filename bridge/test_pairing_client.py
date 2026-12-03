import json
from datetime import datetime, timezone
from urllib.error import HTTPError
from io import BytesIO

import pytest

from pairing_client import (
    PairingClientError,
    PairingConfig,
    check_pairing,
    config_from_env,
    parse_expiry_ms,
)


VALID_ENV = {
    "DESTINEDFX_BRIDGE_URL": "https://destinedfx-managed-bridge-free.onrender.com",
    "DESTINEDFX_PAIRING_CODE": "sample-code_123456",
    "DESTINEDFX_APP_TOKEN": "sample-app-token_" + "x" * 40,
    "DESTINEDFX_PAIRING_EXPIRES_AT": "2026-12-04T12:00:00.000Z",
}


class FakeResponse:
    status = 200

    def __init__(self, payload):
        self.payload = payload

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def getcode(self):
        return self.status

    def read(self, _limit):
        return json.dumps(self.payload).encode("utf-8")


def test_config_uses_required_environment_variables_and_render_origin_fallback():
    config = config_from_env(VALID_ENV)
    assert config.bridge_url == "https://destinedfx-managed-bridge-free.onrender.com"
    assert config.pairing_code == VALID_ENV["DESTINEDFX_PAIRING_CODE"]
    assert config.app_token == VALID_ENV["DESTINEDFX_APP_TOKEN"]

    fallback = dict(VALID_ENV)
    fallback.pop("DESTINEDFX_BRIDGE_URL")
    fallback["RENDER_EXTERNAL_URL"] = "https://bridge-from-render.onrender.com"
    assert config_from_env(fallback).bridge_url == "https://bridge-from-render.onrender.com"


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("DESTINEDFX_BRIDGE_URL", "http://bridge.example.com"),
        ("DESTINEDFX_PAIRING_CODE", ""),
        ("DESTINEDFX_APP_TOKEN", "short"),
        ("DESTINEDFX_PAIRING_EXPIRES_AT", "tomorrow"),
    ],
)
def test_invalid_pairing_environment_is_rejected(key, value):
    env = dict(VALID_ENV)
    env[key] = value
    with pytest.raises(PairingClientError):
        config_from_env(env)


def test_expiry_parser_requires_timezone_and_returns_epoch_milliseconds():
    expected = int(datetime(2026, 12, 4, 12, 0, tzinfo=timezone.utc).timestamp() * 1000)
    assert parse_expiry_ms("2026-12-04T12:00:00Z") == expected
    with pytest.raises(PairingClientError, match="timezone"):
        parse_expiry_ms("2026-12-04T12:00:00")


def test_check_uses_authenticated_state_endpoint_and_never_returns_full_token():
    config = config_from_env(VALID_ENV)
    captured = {}

    def opener(request, timeout):
        captured["url"] = request.full_url
        captured["authorization"] = request.get_header("Authorization")
        captured["timeout"] = timeout
        return FakeResponse({"terminal_connected": True, "heartbeat_fresh": True})

    expires = parse_expiry_ms(config.expires_at)
    result = check_pairing(config, opener=opener, now_ms=expires - 1)
    assert captured["url"].endswith("/v1/app/state")
    assert captured["authorization"] == "Bearer " + config.app_token
    assert result["status"] == "AUTHENTICATED"
    assert result["pairing_code_status"] == "WITHIN_CLAIM_WINDOW"
    assert result["app_token"] == config.app_token[:4] + "..."
    assert config.app_token not in json.dumps(result)


def test_expired_claim_code_is_reported_without_confusing_app_token_expiry():
    config = config_from_env(VALID_ENV)
    result = check_pairing(
        config,
        opener=lambda *_args, **_kwargs: FakeResponse({"terminal_connected": False}),
        now_ms=parse_expiry_ms(config.expires_at),
    )
    assert result["status"] == "PAIRING_CODE_EXPIRED"
    assert "App token is accepted" in result["message"]
    assert result["pairing_code_status"] == "EXPIRED"


def test_unauthorized_app_token_requires_repair_and_never_echoes_response_body():
    config = config_from_env(VALID_ENV)

    def opener(*_args, **_kwargs):
        raise HTTPError("https://bridge.example.com/v1/app/state", 401, "Unauthorized", {}, BytesIO(b"do-not-echo-token"))

    result = check_pairing(config, opener=opener, now_ms=0)
    assert result["status"] == "PAIRING_EXPIRED_REPAIR_REQUIRED"
    assert result["message"] == "Pairing expired or was revoked; re-pair in DestinedFX Settings."
    assert "do-not-echo-token" not in json.dumps(result)
    assert config.app_token not in json.dumps(result)

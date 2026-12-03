"""Safe, environment-driven smoke client for an existing DestinedFX Bridge pairing.

This client never creates a pairing. POST /v1/pairings creates a new pairing and
requires a signed Management identity. Existing app credentials are checked via
GET /v1/app/state. The expires_at value applies to the one-time terminal claim
code; the Bridge app token remains valid until it is revoked.
"""
from __future__ import annotations

import json
import os
import re
import sys
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Callable, Mapping
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen


@dataclass(frozen=True)
class PairingConfig:
    bridge_url: str
    pairing_code: str
    app_token: str
    expires_at: str


class PairingClientError(ValueError):
    pass


def parse_expiry_ms(value: str) -> int:
    raw = value.strip()
    if not raw:
        raise PairingClientError("DESTINEDFX_PAIRING_EXPIRES_AT is required.")
    try:
        parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
    except ValueError as exc:
        raise PairingClientError("Pairing expires_at must be an ISO-8601 timestamp.") from exc
    if parsed.tzinfo is None:
        raise PairingClientError("Pairing expires_at must include a timezone.")
    return int(parsed.astimezone(timezone.utc).timestamp() * 1000)


def config_from_env(env: Mapping[str, str] | None = None) -> PairingConfig:
    values = os.environ if env is None else env
    bridge_url = (
        values.get("DESTINEDFX_BRIDGE_URL", "").strip()
        or values.get("BRIDGE_BASE_URL", "").strip()
        or values.get("RENDER_EXTERNAL_URL", "").strip()
    ).rstrip("/")
    code = values.get("DESTINEDFX_PAIRING_CODE", "").strip()
    app_token = values.get("DESTINEDFX_APP_TOKEN", "").strip()
    expires_at = values.get("DESTINEDFX_PAIRING_EXPIRES_AT", "").strip()

    parsed = urlsplit(bridge_url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.path not in ("", "/") or parsed.query or parsed.fragment:
        raise PairingClientError("DESTINEDFX_BRIDGE_URL must be a trusted HTTPS origin.")
    if not code or len(code) > 200 or not re.fullmatch(r"[A-Za-z0-9_-]+", code):
        raise PairingClientError("DESTINEDFX_PAIRING_CODE is missing or malformed.")
    if not app_token or len(app_token) < 32 or len(app_token) > 200 or not re.fullmatch(r"[A-Za-z0-9_-]+", app_token):
        raise PairingClientError("DESTINEDFX_APP_TOKEN is missing or malformed.")
    parse_expiry_ms(expires_at)
    return PairingConfig(bridge_url, code, app_token, expires_at)


def token_hint(app_token: str) -> str:
    return app_token[:4] + "..."


def check_pairing(
    config: PairingConfig,
    *,
    opener: Callable = urlopen,
    now_ms: int | None = None,
    timeout_seconds: float = 8.0,
) -> dict:
    expires_ms = parse_expiry_ms(config.expires_at)
    current_ms = int(datetime.now(timezone.utc).timestamp() * 1000) if now_ms is None else int(now_ms)
    code_expired = expires_ms <= current_ms
    request = Request(
        config.bridge_url + "/v1/app/state",
        headers={
            "Accept": "application/json",
            "Authorization": "Bearer " + config.app_token,
        },
        method="GET",
    )
    base = {
        "pairing_code_status": "EXPIRED" if code_expired else "WITHIN_CLAIM_WINDOW",
        "expires_at": config.expires_at,
        "app_token": token_hint(config.app_token),
    }
    try:
        with opener(request, timeout=timeout_seconds) as response:
            status = int(getattr(response, "status", response.getcode()))
            payload = json.loads(response.read(128_000).decode("utf-8"))
            if status != 200 or not isinstance(payload, dict):
                return {
                    **base,
                    "status": "BRIDGE_RESPONSE_INVALID",
                    "message": "Bridge did not return a valid authenticated state response.",
                    "http_status": status,
                }
            if code_expired:
                return {
                    **base,
                    "status": "PAIRING_CODE_EXPIRED",
                    "message": "App token is accepted; the one-time terminal claim code has expired. Create a new pairing before claiming a terminal.",
                    "http_status": status,
                    "terminal_connected": bool(payload.get("terminal_connected", False)),
                }
            return {
                **base,
                "status": "AUTHENTICATED",
                "message": "Bridge accepted the saved app token.",
                "http_status": status,
                "terminal_connected": bool(payload.get("terminal_connected", False)),
                "heartbeat_fresh": bool(payload.get("heartbeat_fresh", False)),
            }
    except HTTPError as exc:
        if exc.code == 401:
            return {
                **base,
                "status": "PAIRING_EXPIRED_REPAIR_REQUIRED",
                "message": "Pairing expired or was revoked; re-pair in DestinedFX Settings.",
                "http_status": 401,
            }
        return {
            **base,
            "status": "BRIDGE_REQUEST_REJECTED",
            "message": f"Bridge rejected the authenticated state check (HTTP {exc.code}).",
            "http_status": exc.code,
        }
    except (URLError, TimeoutError, OSError):
        return {
            **base,
            "status": "BRIDGE_UNREACHABLE",
            "message": "Bridge is unreachable; pairing state was not verified.",
            "http_status": None,
        }


def main() -> int:
    try:
        config = config_from_env()
        result = check_pairing(config)
    except PairingClientError as exc:
        print(json.dumps({"status": "CONFIGURATION_REQUIRED", "message": str(exc)}))
        return 2
    except Exception:
        print(json.dumps({"status": "CHECK_FAILED", "message": "Pairing check failed without exposing credential data."}))
        return 3
    # The app-token field is deliberately only a 4-character hint plus ellipsis.
    print(json.dumps(result, sort_keys=True))
    return 0 if result["status"] in {"AUTHENTICATED", "PAIRING_CODE_EXPIRED"} else 1


if __name__ == "__main__":
    raise SystemExit(main())

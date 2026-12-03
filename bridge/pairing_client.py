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
    base = {
        "expires_at": config.expires_at,
        "app_token": token_hint(config.app_token),
    }

    def send(path: str, method: str, payload: dict | None = None) -> dict:
        data = None if payload is None else json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers = {
            "Accept": "application/json",
            "Authorization": "Bearer " + config.app_token,
        }
        if data is not None:
            headers["Content-Type"] = "application/json"
        request = Request(config.bridge_url + path, data=data, headers=headers, method=method)
        with opener(request, timeout=timeout_seconds) as response:
            status = int(getattr(response, "status", response.getcode()))
            body = json.loads(response.read(128_000).decode("utf-8"))
            if status != 200 or not isinstance(body, dict):
                raise PairingClientError("Bridge returned an invalid pairing verification response.")
            return body

    try:
        verification = send(
            "/v1/app/pairing/verify",
            "POST",
            {"pairing_code": config.pairing_code},
        )
        server_expiry = parse_expiry_ms(str(verification.get("expires_at", "")))
        if server_expiry != expires_ms:
            return {
                **base,
                "status": "PAIRING_DETAILS_MISMATCH",
                "message": "The supplied expires_at does not match the code issued by Bridge.",
                "http_status": 200,
            }
        code_status = str(verification.get("pairing_code_status", "")).upper()
        if code_status not in {"AVAILABLE", "CLAIMED", "EXPIRED"} or not verification.get("app_token_authenticated"):
            return {
                **base,
                "status": "PAIRING_VERIFICATION_INVALID",
                "message": "Bridge did not confirm that the pairing code and app token belong together.",
                "http_status": 200,
            }

        # Check normal app-token access separately: the one-time code expiry does not
        # automatically expire an app token that has already been issued.
        state = send("/v1/app/state", "GET")
        state_expiry = expires_ms <= (
            int(datetime.now(timezone.utc).timestamp() * 1000) if now_ms is None else int(now_ms)
        )
        if code_status == "EXPIRED" or (code_status == "AVAILABLE" and state_expiry):
            return {
                **base,
                "status": "PAIRING_CODE_EXPIRED",
                "pairing_code_status": "EXPIRED",
                "terminal_claimed": bool(verification.get("terminal_claimed", False)),
                "message": "App token is accepted; the one-time terminal claim code has expired. A fresh pairing is required only if the terminal has not claimed it.",
                "http_status": 200,
                "terminal_connected": bool(state.get("terminal_connected", False)),
            }
        return {
            **base,
            "status": "AUTHENTICATED",
            "pairing_code_status": code_status,
            "terminal_claimed": bool(verification.get("terminal_claimed", False)),
            "message": "Bridge confirmed that the pairing code and app token match.",
            "http_status": 200,
            "terminal_connected": bool(state.get("terminal_connected", False)),
            "heartbeat_fresh": bool(state.get("heartbeat_fresh", False)),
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
            "message": f"Bridge rejected the pairing check (HTTP {exc.code}).",
            "http_status": exc.code,
        }
    except PairingClientError as exc:
        return {
            **base,
            "status": "PAIRING_VERIFICATION_INVALID",
            "message": str(exc),
            "http_status": None,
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

#!/usr/bin/env python3
"""Register the Codespaces Main Bridge with Render Support and renew its local LIVE lease."""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey


ROOT = Path(__file__).resolve().parents[2]
STATE = Path(os.environ.get(
    "DESTINEDFX_CODESPACES_STATE_DIR",
    str(Path.home() / ".local/share/destinedfx-codespaces"),
))
RUNTIME = STATE / "runtime"
MANAGEMENT_DIR = STATE / "management"
MANIFEST = RUNTIME / "public-endpoints.json"
PRIVATE_KEY = MANAGEMENT_DIR / "step-up-private.pem"
LEASE_FILE = RUNTIME / "main-bridge-lease.json"
SUPPORT_URL_DEFAULT = "https://destinedfx-managed-bridge.onrender.com"
FORWARDING_DOMAINS = ("app.github.dev", "preview.app.github.dev", "githubpreview.dev")


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def fail_closed(reason: str) -> None:
    try:
        LEASE_FILE.unlink(missing_ok=True)
    except OSError:
        pass
    print(f"MAIN_REGISTRATION_BLOCKED: {reason}", file=sys.stderr)


def valid_bridge_url(url: str, codespace_name: str) -> bool:
    try:
        parsed = urlparse(url)
        host = (parsed.hostname or "").lower().rstrip(".")
        if parsed.scheme != "https" or parsed.port is not None or parsed.username or parsed.password:
            return False
        if parsed.path not in ("", "/") or parsed.query or parsed.fragment:
            return False
        return any(host == f"{codespace_name.lower()}-8000.{domain}" for domain in FORWARDING_DOMAINS)
    except ValueError:
        return False


def discover_bridge(codespace_name: str) -> str:
    # Preferred source: the existing public-endpoint verifier reads GitHub's
    # actual forwarded-port inventory, rather than assuming that DNS is ready.
    try:
        document = json.loads(MANIFEST.read_text(encoding="utf-8"))
        candidate = document["bridge_url"]
        if document.get("schema_version") == 1 and valid_bridge_url(candidate, codespace_name):
            return candidate
    except (OSError, ValueError, TypeError, KeyError):
        pass

    # Fallback: construct the documented GitHub Codespaces hostname only from
    # the environment-provided forwarding domain, then prove it with live health.
    domain = (os.environ.get("GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN") or "app.github.dev").lower()
    if domain not in FORWARDING_DOMAINS:
        raise RuntimeError("GitHub forwarded-port manifest unavailable and fallback domain not trusted")
    candidate = f"https://{codespace_name}-8000.{domain}"
    if not valid_bridge_url(candidate, codespace_name):
        raise RuntimeError("Codespaces forwarded Bridge URL failed strict validation")
    return candidate


CODESPACES_AUTH_MARKERS = ("github.com/codespaces/auth/", "name=\"authurl\"")


def is_codespaces_auth_page(text: str) -> bool:
    head = text[:4096].lower()
    return "<html" in head and any(marker in head for marker in CODESPACES_AUTH_MARKERS)


def request_json(url: str, *, method: str = "GET", payload: dict | None = None,
                 bearer: str = "", timeout: int = 5) -> dict:
    headers = {"Accept": "application/json", "X-Tunnel-Skip-AntiPhishing-Page": "true"}
    body = None
    if payload is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(payload, separators=(",", ":"), allow_nan=False).encode("utf-8")
    if bearer:
        headers["Authorization"] = "Bearer " + bearer
    attempts = 6 if method == "GET" else 1
    for attempt in range(1, attempts + 1):
        request = urllib.request.Request(url, data=body, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=max(timeout, 30)) as response:
                status = response.status
                ctype = response.headers.get("Content-Type", "")
                raw = response.read(32768)
        except urllib.error.HTTPError as exc:
            status, ctype, raw = exc.code, exc.headers.get("Content-Type", ""), exc.read(32768)
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            reason = getattr(exc, "reason", exc)
            print(f"{method} {url} attempt={attempt} unavailable ({type(exc).__name__}: {reason})", file=sys.stderr)
            if attempt < attempts:
                time.sleep(10)
                continue
            raise RuntimeError(f"{method} {url} unavailable ({type(exc).__name__}: {reason})") from None
        text = raw.decode("utf-8", "replace")
        preview = text[:200].replace("\n", " ")
        print(f"{method} {url} attempt={attempt} HTTP {status} content-type={ctype!r} body={preview!r}", file=sys.stderr)
        if status == 200 and text.strip() and "json" in ctype.lower():
            try:
                value = json.loads(text)
            except ValueError as exc:
                raise RuntimeError(f"{method} {url} -> HTTP {status} invalid JSON ({exc}) body={preview!r}") from None
            if not isinstance(value, dict):
                raise RuntimeError("support service returned a non-object JSON response")
            return value
        if is_codespaces_auth_page(text):
            # A private forwarded port answers with GitHub's sign-in page, not the
            # Bridge. Retrying cannot succeed and must not be reported as Render waking.
            raise RuntimeError(
                f"{url} returned the GitHub Codespaces sign-in page: forwarded port is PRIVATE "
                "(run deploy/codespaces/start.sh, which makes ports 8000/8010 public only after "
                "verify-public-ready.sh hardening checks pass; do not change port visibility manually)"
            )
        if attempt < attempts and (status >= 500 or status in (404, 408, 429) or not text.strip() or "<html" in text.lower()[:500]):
            print(f"discovery HTTP {status} body={preview!r}; Render may be waking, retry in 10s", file=sys.stderr)
            time.sleep(10)
            continue
        raise RuntimeError(f"{method} {url} -> HTTP {status} content-type={ctype!r} body={preview!r}")
    raise RuntimeError(f"{method} {url} unavailable after {attempts} attempts")


def sign_registration(codespace_name: str) -> str:
    if not PRIVATE_KEY.is_file() or PRIVATE_KEY.is_symlink():
        raise RuntimeError("Codespaces Management Ed25519 signing key is unavailable")
    key = serialization.load_pem_private_key(PRIVATE_KEY.read_bytes(), password=None)
    if not isinstance(key, Ed25519PrivateKey):
        raise RuntimeError("Codespaces Management signing key is not Ed25519")
    now = int(time.time())
    claims = {
        "iss": "destinedfx-management",
        "aud": "destinedfx-bridge",
        "sub": "codespaces-main",
        "iat": now,
        "exp": now + 90,
        "purpose": "codespaces-main-registration",
        "codespace_name": codespace_name,
    }
    return jwt.encode(claims, key, algorithm="EdDSA")


def renew_once(support_url: str) -> None:
    if os.environ.get("CODESPACES") != "true":
        raise RuntimeError("registration must run inside GitHub Codespaces")
    codespace_name = os.environ.get("CODESPACE_NAME", "")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,127}", codespace_name):
        raise RuntimeError("CODESPACE_NAME is missing or malformed")

    bridge_url = discover_bridge(codespace_name)
    health = request_json(bridge_url + "/health")
    if (health.get("status") != "ok" or health.get("bridge_role") != "MAIN"
            or health.get("live_execution_configured") is not True
            or health.get("expected_forwarded_host") != urlparse(bridge_url).hostname):
        raise RuntimeError("public Main Bridge health/role/forwarded-host verification failed")

    support = support_url.rstrip("/")
    payload = {
        "codespace_url": bridge_url,
        "codespace_name": codespace_name,
        "heartbeat": utc_now(),
        "auto_wake_status": "ACTIVE",
    }
    response = request_json(
        support + "/bridge/register",
        method="POST",
        payload=payload,
        bearer=sign_registration(codespace_name),
        timeout=5,
    )
    if response.get("registered") is not True or response.get("status") != "ONLINE":
        raise RuntimeError("Render Support did not accept the Main Bridge lease")

    lease_seconds = min(75, max(45, int(response.get("lease_seconds", 75))))
    now = time.time()
    lease = {
        "schema_version": 1,
        "codespace_name": codespace_name,
        "codespace_url": bridge_url,
        "last_heartbeat": response.get("last_heartbeat") or utc_now(),
        "registered_at_epoch": now,
        # Expire locally before the Render-side lease to avoid two hosts believing
        # that they both own LIVE execution during a network partition.
        "expires_at": now + lease_seconds - 10,
    }
    RUNTIME.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(RUNTIME, 0o700)
    temporary = LEASE_FILE.with_suffix(".tmp")
    temporary.write_text(json.dumps(lease, separators=(",", ":"), sort_keys=True) + "\n", encoding="utf-8")
    os.chmod(temporary, 0o600)
    temporary.replace(LEASE_FILE)
    print(f"MAIN_BRIDGE_REGISTERED: {codespace_name} · lease {lease_seconds}s · heartbeat {lease['last_heartbeat']}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--support-url", default=os.environ.get("DESTINEDFX_RENDER_SUPPORT_URL", SUPPORT_URL_DEFAULT))
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--interval", type=int, default=20)
    args = parser.parse_args()
    if not re.fullmatch(r"https://[A-Za-z0-9.-]+", args.support_url):
        fail_closed("Render Support origin is not a bare HTTPS URL")
        return 2
    if not 10 <= args.interval <= 60:
        fail_closed("registration interval must be between 10 and 60 seconds")
        return 2
    while True:
        try:
            renew_once(args.support_url)
        except Exception as exc:
            fail_closed(str(exc))
            if args.once:
                return 1
        if args.once:
            return 0
        time.sleep(args.interval)


if __name__ == "__main__":
    raise SystemExit(main())

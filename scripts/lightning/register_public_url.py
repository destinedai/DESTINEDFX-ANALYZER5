#!/usr/bin/env python3
"""Best-effort: publish this host's public URL to the Render Support relay.

Render Support accepts a registration only with a signed Codespaces Main
assertion, and only for a GitHub Codespaces forwarded URL. A Lightning URL is
therefore reported as SKIPPED, not faked. The local URL file is always written
first, so a restart keeps the same address.

    python scripts/lightning/register_public_url.py
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

import socket
from urllib.parse import urlparse

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
URL_FILE = os.path.join(ROOT, ".data", "bridge_public_url.txt")
SUPPORT = os.getenv("RENDER_SUPPORT_URL", "https://destinedfx-managed-bridge.onrender.com").rstrip("/")


def env_public_url():
    for name in ("BRIDGE_PUBLIC_URL", "LIGHTNING_PUBLIC_URL"):
        value = (os.getenv(name) or "").strip().rstrip("/")
        if value:
            return value
    proxy = (os.getenv("VSCODE_PROXY_URI") or "").strip()
    if proxy:
        port = (os.getenv("BRIDGE_PORT") or "8000").strip() or "8000"
        candidate = proxy.replace("{{port}}", port).rstrip("/")
        parsed = urlparse(candidate)
        if parsed.scheme == "https" and parsed.hostname:
            return candidate
    host = (os.getenv("LIGHTNING_CLOUDSPACE_HOST") or "").strip().split(".", 1)[0]
    if host:
        port = (os.getenv("BRIDGE_PORT") or "8000").strip() or "8000"
        return f"https://{port}-{host}.studios.litng.ai"
    return ""


def resolves(url):
    name = urlparse(url).hostname or ""
    if not name:
        return False
    try:
        socket.getaddrinfo(name, 443)
        return True
    except (OSError, UnicodeError):
        return False


def public_url():
    try:
        with open(URL_FILE, "r", encoding="utf-8") as stream:
            saved = stream.read().strip().rstrip("/")
        if saved and resolves(saved):
            return saved
    except OSError:
        pass
    built = env_public_url()
    return built if built and resolves(built) else ""


def main():
    url = public_url()
    if not url:
        print("SKIPPED: no public URL yet. Set BRIDGE_PUBLIC_URL or run start_all_lightning.sh.")
        return 0
    os.makedirs(os.path.dirname(URL_FILE), exist_ok=True)
    with open(URL_FILE, "w", encoding="utf-8") as stream:
        stream.write(url + "\n")
    os.chmod(URL_FILE, 0o600)
    print("Saved:", url)

    if "lightning.ai" in url or "litng.ai" in url:
        print("SKIPPED: Render Support discovery only accepts GitHub Codespaces URLs today.")
        print("        The URL is saved locally, so a restart keeps it.")
        return 0

    assertion = os.getenv("MAIN_REGISTRATION_ASSERTION", "").strip()
    if not assertion:
        print("SKIPPED: Render Support needs a signed Codespaces Main assertion.")
        return 0

    body = json.dumps({
        "url": url,
        "codespace_name": os.getenv("CODESPACE_NAME", ""),
        "status": "ONLINE",
        "auto_wake_status": "ACTIVE",
        "ts": time.time(),
    }).encode()
    request = urllib.request.Request(
        SUPPORT + "/bridge/register", data=body, method="POST",
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + assertion,
                 "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            print("Render Support:", response.status, response.read(400).decode("utf-8", "replace"))
    except (urllib.error.URLError, OSError) as error:
        print("Render Support registration failed:", type(error).__name__)
    return 0


if __name__ == "__main__":
    sys.exit(main())

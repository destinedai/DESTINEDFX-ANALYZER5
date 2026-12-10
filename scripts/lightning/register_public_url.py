#!/usr/bin/env python3
"""Best-effort: publish this host's public URL to the Render Support relay.

Render Support accepts a registration only with a signed Codespaces Main
assertion, and only for a GitHub Codespaces forwarded URL. A Lightning URL is
therefore reported as SKIPPED, not faked. The local URL file is always written
first, so a restart keeps the same address.

    .venv-bridge/bin/python scripts/lightning/register_public_url.py
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
URL_FILE = os.path.join(ROOT, ".data", "bridge_public_url.txt")
SUPPORT = os.getenv("RENDER_SUPPORT_URL", "https://destinedfx-managed-bridge.onrender.com").rstrip("/")


def public_url():
    value = (os.getenv("BRIDGE_PUBLIC_URL") or os.getenv("LIGHTNING_PUBLIC_URL") or "").strip()
    if value:
        return value.rstrip("/")
    try:
        with open(URL_FILE, "r", encoding="utf-8") as stream:
            return stream.read().strip().rstrip("/")
    except OSError:
        return ""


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

    if ".cloudspaces.litng.ai" in url or "lightning.ai" in url:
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

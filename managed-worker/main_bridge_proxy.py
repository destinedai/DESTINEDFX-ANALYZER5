#!/usr/bin/env python3
"""Loopback-only MT5 adapter that follows the current Codespaces Main URL via Render Support."""
from __future__ import annotations

import argparse
import json
import logging
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from worker import ProvisionError, discover_main_bridge_url

LOG = logging.getLogger("destinedfx.main-bridge-proxy")
DISCOVERY_TTL_SECONDS = 10
MAX_BODY_BYTES = 1_048_576
LOOPBACK_ADDRESS = ("127.0.0.1", 8000)
ALLOWED_PREFIXES = ("/v1/", "/health", "/bridge/discovery", "/account/live")


class MainOrigin:
    def __init__(self, support_url: str):
        self.support_url = support_url
        self._lock = threading.Lock()
        self._origin = ""
        self._checked_at = 0.0

    def get(self, force: bool = False) -> str:
        now = time.monotonic()
        with self._lock:
            if self._origin and not force and now - self._checked_at < DISCOVERY_TTL_SECONDS:
                return self._origin
            origin = discover_main_bridge_url(self.support_url)
            self._origin = origin
            self._checked_at = now
            return origin


class ProxyServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, handler, support_url: str):
        super().__init__(address, handler)
        self.main_origin = MainOrigin(support_url)


class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: ProxyServer

    def log_message(self, fmt, *args):
        # Never log query strings, headers, pairing codes or bearer tokens.
        LOG.info("local proxy %s %s", self.command, urlsplit(self.path).path[:96])

    def _reply_json(self, status: int, payload: dict):
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _proxy(self):
        path = urlsplit(self.path).path
        if not any(path.startswith(prefix) for prefix in ALLOWED_PREFIXES):
            self._reply_json(404, {"detail": {"code": "LOCAL_PROXY_PATH_NOT_ALLOWED"}})
            return
        if self.command not in {"GET", "POST", "PUT", "PATCH", "DELETE"}:
            self._reply_json(405, {"detail": {"code": "LOCAL_PROXY_METHOD_NOT_ALLOWED"}})
            return
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length < 0 or length > MAX_BODY_BYTES:
            self._reply_json(413, {"detail": {"code": "LOCAL_PROXY_BODY_TOO_LARGE"}})
            return
        body = self.rfile.read(length) if length else None
        try:
            origin = self.server.main_origin.get()
            headers = {"Accept": self.headers.get("Accept", "application/json"), "X-Tunnel-Skip-AntiPhishing-Page": "true"}
            for key in ("Authorization", "Content-Type", "Cf-Access-Client-Id", "Cf-Access-Client-Secret", "X-Owner-Bootstrap"):
                value = self.headers.get(key)
                if value:
                    headers[key] = value
            req = urllib.request.Request(origin + self.path, data=body, headers=headers, method=self.command)
            try:
                with urllib.request.urlopen(req, timeout=5) as response:
                    status, response_body = response.status, response.read(MAX_BODY_BYTES + 1)
                    response_type = response.headers.get("Content-Type", "application/json")
            except urllib.error.HTTPError as error:
                status, response_body = error.code, error.read(MAX_BODY_BYTES + 1)
                response_type = error.headers.get("Content-Type", "application/json")
            if len(response_body) > MAX_BODY_BYTES:
                self._reply_json(502, {"detail": {"code": "MAIN_BRIDGE_RESPONSE_TOO_LARGE"}})
                return
            self.send_response(status)
            self.send_header("Content-Type", response_type)
            self.send_header("Content-Length", str(len(response_body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if response_body:
                self.wfile.write(response_body)
        except ProvisionError as exc:
            self.server.main_origin._origin = ""
            self._reply_json(503, {
                "detail": {
                    "code": exc.code,
                    "message": "Codespaces Main Bridge OFFLINE - auto-wake and rediscovery in progress",
                }
            })
        except (urllib.error.URLError, TimeoutError, OSError, ValueError):
            self.server.main_origin._origin = ""
            self._reply_json(503, {
                "detail": {
                    "code": "MAIN_BRIDGE_UNAVAILABLE",
                    "message": "Codespaces Main Bridge unavailable; new entries are blocked",
                }
            })

    do_GET = _proxy
    do_POST = _proxy
    do_PUT = _proxy
    do_PATCH = _proxy
    do_DELETE = _proxy


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--support-url", required=True)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8000)
    args = parser.parse_args()
    if args.host != LOOPBACK_ADDRESS[0] or args.port != LOOPBACK_ADDRESS[1]:
        raise SystemExit("Main Bridge proxy is restricted to 127.0.0.1:8000")
    # Validate Support origin before opening the local listener.
    from worker import validate_origin
    support = validate_origin(args.support_url)
    if support is None:
        raise SystemExit("Invalid Render Support origin")
    server = ProxyServer(LOOPBACK_ADDRESS, ProxyHandler, support)
    LOG.info("loopback MT5 adapter listening on 127.0.0.1:8000; discovery follows Render Support")
    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    main()

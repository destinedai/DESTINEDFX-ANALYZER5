#!/usr/bin/env python3
from __future__ import annotations

from io import BytesIO
import json
from pathlib import Path
import sys
import unittest
from urllib.error import HTTPError
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent))
import destinedfx_readiness_audit as audit


class FakeResponse:
    def __init__(self, status: int, value: dict):
        self.status = status
        self._body = json.dumps(value).encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self, _limit: int = -1) -> bytes:
        return self._body

    def getcode(self) -> int:
        return self.status


class ReadinessAuditTests(unittest.TestCase):
    def test_validates_only_bare_https_origins(self):
        self.assertEqual(
            "https://bridge.example.org",
            audit.validate_bridge_origin(" https://bridge.example.org/ "),
        )
        for invalid in (
            "http://bridge.example.org",
            "https://user:password@bridge.example.org",
            "https://bridge.example.org/health",
            "https://bridge.example.org?token=secret",
            "https://localhost",
        ):
            with self.subTest(value=invalid):
                with self.assertRaises(ValueError):
                    audit.validate_bridge_origin(invalid)

    def test_static_source_audit_checks_real_repository_contracts(self):
        report = audit.audit_repository(audit.ROOT)
        self.assertEqual("PASS", report["status"], report["failed_checks"])
        names = {item["name"] for item in report["checks"]}
        self.assertIn("MT5 EA order and management path", names)
        self.assertIn("phone MT5 orders and position protection route through the Windows EA", names)
        self.assertIn("MT5 LIVE identity-bound confirmation policy", names)
        self.assertNotIn("EPHEMERAL LIVE allowed after explicit risk acceptance", names)
        self.assertIn("Analyzer Biquote-only market-data separation", names)
        self.assertIn("automatic Codespaces Main discovery and Render Support registration", names)
        self.assertIn("automatic Codespaces Management API discovery and owner bootstrap", names)
        self.assertIn("Linux Bridge configuration reflects root slot attestation", names)
        self.assertIn("four broker-specific MT5 DEMO paths", names)
        self.assertIn("isolated MT5 host memory floor", names)
        self.assertIn("persistent Azure host is not falsely marked ready", names)
        self.assertIn("Windows owner host background startup", names)

    def test_bridge_probe_distinguishes_ephemeral_liveness_from_readiness(self):
        requests = []

        def fake_open(request, timeout):
            path = urlsplit(request.full_url).path
            requests.append((path, request.get_header("Authorization")))
            if path == "/health":
                return FakeResponse(200, {
                    "status": "ok", "host_profile": "EPHEMERAL",
                    "public_exposure": True,
                })
            if path == "/health/config":
                return FakeResponse(200, {
                    "status": "configured", "database": "ok",
                    "managed_execution": "configured",
                    "per_user_terminal_isolation": "ready",
                })
            if path == "/health/ready":
                payload = json.dumps({
                    "status": "not_ready",
                    "detail": {"code": "EPHEMERAL_HOST"},
                }).encode("utf-8")
                raise HTTPError(
                    request.full_url, 503, "not ready", {}, BytesIO(payload)
                )
            raise AssertionError("Unexpected route: " + path)

        result = audit.probe_bridge(
            "https://codespace-8000.app.github.dev",
            opener=fake_open,
        )
        self.assertFalse(result["ready"])
        self.assertEqual("EPHEMERAL", result["health"]["host_profile"])
        self.assertEqual(503, result["readiness"]["http_status"])
        self.assertEqual("EPHEMERAL_HOST", result["readiness"]["error_code"])
        self.assertTrue(all(auth is None for _, auth in requests))

    def test_read_only_account_state_requires_fresh_heartbeat_and_verified_identity(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 3,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "LIVE",
                "requested_login": "987654321",
                "requested_server": "Broker-Live",
            },
            "account": {
                "login": "987654321", "server": "Broker-Live",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "LIVE", "balance": 250.0, "equity": 248.5,
                "margin": 10.0, "free_margin": 238.5,
            },
        }
        result = audit.assess_authenticated_account_state(200, valid)
        self.assertTrue(result["account_ready"])
        self.assertEqual("LIVE", result["account_mode"])
        self.assertNotIn("987654321", json.dumps(result))

        stale = dict(valid, heartbeat_age_seconds=16, heartbeat_fresh=True)
        result = audit.assess_authenticated_account_state(200, stale)
        self.assertFalse(result["account_ready"])
        self.assertIn("HEARTBEAT_STALE_OR_UNKNOWN", result["blockers"])

        wrong_identity = dict(valid, account_identity_verified=False)
        result = audit.assess_authenticated_account_state(200, wrong_identity)
        self.assertFalse(result["account_ready"])
        self.assertIn("ACCOUNT_IDENTITY_NOT_VERIFIED", result["blockers"])

    def test_read_only_account_state_rejects_incomplete_or_non_finite_financial_snapshot(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 10.0, "free_margin": 89.0,
            },
        }
        incomplete = dict(valid, account={**valid["account"], "balance": float("nan")})
        result = audit.assess_authenticated_account_state(200, incomplete)
        self.assertFalse(result["account_ready"])
        self.assertIn("ACCOUNT_SNAPSHOT_INCOMPLETE", result["blockers"])

        wrong_mode = dict(valid, account={**valid["account"], "account_mode": "UNKNOWN"})
        result = audit.assess_authenticated_account_state(200, wrong_mode)
        self.assertFalse(result["account_ready"])
        self.assertIn("ACCOUNT_MODE_UNKNOWN", result["blockers"])

    def test_read_only_account_state_requires_finite_margin_and_free_margin(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 0.0, "free_margin": 99.0,
            },
        }
        self.assertTrue(audit.assess_authenticated_account_state(200, valid)["account_ready"])

        for field, value in (("margin", None), ("free_margin", None),
                             ("margin", float("nan")), ("free_margin", float("inf"))):
            with self.subTest(field=field, value=value):
                account = {**valid["account"], field: value}
                result = audit.assess_authenticated_account_state(200, {**valid, "account": account})
                self.assertFalse(result["account_ready"])
                self.assertIn("ACCOUNT_SNAPSHOT_INCOMPLETE", result["blockers"])

    def test_read_only_account_state_rejects_non_positive_balance_or_equity(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 10.0, "free_margin": 89.0,
            },
        }
        for field, value in (("balance", 0.0), ("equity", 0.0), ("balance", -1.0), ("equity", -1.0)):
            with self.subTest(field=field, value=value):
                account = {**valid["account"], field: value}
                result = audit.assess_authenticated_account_state(200, {**valid, "account": account})
                self.assertFalse(result["account_ready"])
                self.assertIn("ACCOUNT_BALANCE_OR_EQUITY_NON_POSITIVE", result["blockers"])

    def test_read_only_account_state_requires_managed_and_worker_ready(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 10.0, "free_margin": 89.0,
            },
        }
        self.assertTrue(audit.assess_authenticated_account_state(200, valid)["account_ready"])

        cases = (
            ("managed status", {"status": "AUTHENTICATING"}, "MANAGED_ACCOUNT_NOT_READY"),
            ("worker status", {"worker_status": "FAILED"}, "MT5_WORKER_NOT_READY"),
        )
        for label, changes, blocker in cases:
            with self.subTest(component=label):
                managed = {**valid["managed_execution"], **changes}
                result = audit.assess_authenticated_account_state(
                    200, {**valid, "managed_execution": managed}
                )
                self.assertFalse(result["account_ready"])
                self.assertIn(blocker, result["blockers"])

    def test_read_only_account_state_rejects_registered_profile_mismatches(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 10.0, "free_margin": 89.0,
            },
        }
        self.assertTrue(audit.assess_authenticated_account_state(200, valid)["account_ready"])

        mismatches = (
            ("login", {"requested_login": "654321"}),
            ("server", {"requested_server": "Other-Demo"}),
            ("mode", {"account_mode": "LIVE"}),
        )
        for label, changes in mismatches:
            with self.subTest(field=label):
                managed = {**valid["managed_execution"], **changes}
                result = audit.assess_authenticated_account_state(
                    200, {**valid, "managed_execution": managed}
                )
                self.assertFalse(result["account_ready"])
                self.assertIn("MANAGED_ACCOUNT_IDENTITY_MISMATCH", result["blockers"])

        missing_profile = audit.assess_authenticated_account_state(
            200, {key: value for key, value in valid.items() if key != "managed_execution"}
        )
        self.assertFalse(missing_profile["account_ready"])
        self.assertIn("MANAGED_ACCOUNT_IDENTITY_MISMATCH", missing_profile["blockers"])

    def test_read_only_account_state_rejects_non_success_http_status(self):
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 100.0, "equity": 99.0,
                "margin": 10.0, "free_margin": 89.0,
            },
        }
        result = audit.assess_authenticated_account_state(401, valid)
        self.assertFalse(result["account_ready"])
        self.assertIn("APP_STATE_HTTP_NOT_OK", result["blockers"])

    def test_authenticated_state_requires_bridge_url(self):
        with self.assertRaises(SystemExit) as raised:
            audit.main(["--authenticated-state"])
        self.assertEqual(2, raised.exception.code)

    def test_oversized_json_integer_is_rejected_as_invalid_numeric_data(self):
        self.assertFalse(audit._finite_number(10 ** 10000))
        valid = {
            "pairing_status": "PAIRED",
            "terminal_online": True,
            "terminal_connected": True,
            "heartbeat_age_seconds": 2,
            "heartbeat_stale_seconds": 15,
            "account_identity_verified": True,
            "broker_identity_verified": True,
            "managed_execution": {
                "status": "READY",
                "worker_status": "READY",
                "account_mode": "DEMO",
                "requested_login": "123456",
                "requested_server": "Broker-Demo",
            },
            "account": {
                "login": "123456", "server": "Broker-Demo",
                "company": "Broker Ltd", "currency": "USD",
                "account_mode": "DEMO", "balance": 10 ** 10000, "equity": 99.0,
                "margin": 0.0, "free_margin": 99.0,
            },
        }
        result = audit.assess_authenticated_account_state(200, valid)
        self.assertFalse(result["account_ready"])
        self.assertIn("ACCOUNT_SNAPSHOT_INCOMPLETE", result["blockers"])

    def test_app_token_is_sent_only_to_authenticated_state_route(self):
        requests = []

        def fake_open(request, timeout):
            path = urlsplit(request.full_url).path
            auth = request.get_header("Authorization")
            requests.append((path, auth))
            if path == "/health":
                return FakeResponse(200, {"status": "ok", "host_profile": "PERSISTENT"})
            if path == "/health/config":
                return FakeResponse(200, {"status": "configured", "database": "ok"})
            if path == "/health/ready":
                return FakeResponse(200, {"status": "ready"})
            if path == "/v1/app/state":
                return FakeResponse(200, {
                    "pairing_status": "PAIRED",
                    "terminal_online": True,
                    "terminal_connected": True,
                    "heartbeat_age_seconds": 3,
                    "heartbeat_stale_seconds": 15,
                    "account_identity_verified": True,
                    "broker_identity_verified": True,
                    "managed_execution": {
                        "status": "READY", "worker_status": "READY",
                        "account_mode": "DEMO",
                        "requested_login": "12345678",
                        "requested_server": "Broker-Demo",
                    },
                    "account": {
                        "account_mode": "DEMO", "login": "12345678",
                        "server": "Broker-Demo", "company": "Broker Ltd",
                        "currency": "USD", "balance": 100.0, "equity": 101.5,
                        "margin": 10.0, "free_margin": 91.5,
                    },
                })
            raise AssertionError("Unexpected route: " + path)

        result = audit.probe_bridge(
            "https://bridge.example.org",
            app_token="never-print-this-token",
            opener=fake_open,
        )
        self.assertTrue(result["ready"])
        self.assertEqual("READY", result["authenticated_state"]["managed_state"])
        self.assertTrue(result["authenticated_state"]["managed_state_ready"])
        self.assertTrue(result["authenticated_state"]["worker_ready"])
        self.assertEqual("READY", result["authenticated_state"]["worker_status"])
        self.assertEqual("DEMO", result["authenticated_state"]["account_mode"])
        self.assertTrue(result["authenticated_state"]["account_ready"])
        self.assertTrue(result["authenticated_state"]["heartbeat_fresh"])
        self.assertTrue(result["authenticated_state"]["account_identity_verified"])
        self.assertTrue(result["authenticated_state"]["broker_identity_verified"])
        self.assertNotIn("12345678", json.dumps(result))
        for path, authorization in requests:
            if path == "/v1/app/state":
                self.assertEqual("Bearer never-print-this-token", authorization)
            else:
                self.assertIsNone(authorization)


if __name__ == "__main__":
    unittest.main(verbosity=2)

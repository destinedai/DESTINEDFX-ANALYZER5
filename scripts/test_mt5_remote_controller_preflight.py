from __future__ import annotations

from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import mt5_remote_controller_preflight as preflight


ROOT = Path(__file__).resolve().parents[1]


class RemoteControllerPreflightTests(unittest.TestCase):
    def test_repository_source_contract_passes_without_live_accounts_or_credentials(self):
        checks = preflight.source_checks(ROOT)
        self.assertTrue(checks, "source checks must not be empty")
        self.assertEqual([], [item for item in checks if item["status"] != "PASS"])
        self.assertIn("phone_position_stop_tightening_path", {item["name"] for item in checks})
        report = preflight.build_report(ROOT)
        self.assertEqual("SOURCE_READY_RUNTIME_NOT_CHECKED", report["overall_status"])
        self.assertTrue(any("No broker passwords" in item for item in report["non_actions"]))

    def test_service_origins_require_bare_https(self):
        self.assertEqual(
            "https://bridge.owner.ts.net",
            preflight.validate_origin(" https://bridge.owner.ts.net/ ", "BRIDGE"),
        )
        for value in (
            "http://bridge.owner.ts.net",
            "https://user:password@bridge.owner.ts.net",
            "https://bridge.owner.ts.net/health",
            "https://bridge.owner.ts.net?token=secret",
            "https://localhost",
            "https://bridge.example",
        ):
            with self.subTest(value=value):
                with self.assertRaises(ValueError):
                    preflight.validate_origin(value, "BRIDGE")

    def test_runtime_preflight_requires_both_service_origins(self):
        report = preflight.build_report(ROOT, management_url="https://management.owner.ts.net")
        self.assertEqual("BLOCKED", report["overall_status"])
        check = next(item for item in report["checks"] if item["name"] == "service_origins")
        self.assertEqual("BLOCKED", check["status"])

    def test_no_remote_probe_is_claimed_when_origins_are_not_supplied(self):
        report = preflight.build_report(ROOT)
        self.assertEqual("SOURCE_READY_RUNTIME_NOT_CHECKED", report["overall_status"])
        self.assertFalse(any(item["name"] == "management_backend" for item in report["checks"]))

    def test_default_and_variant_build_config_use_the_resolved_bridge_origin(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        resolved = 'buildConfigField("String", "MT5_MANAGED_SERVICE_URL", "\\"$mt5ManagedServiceUrlBuildValue\\"")'
        self.assertGreaterEqual(gradle.count(resolved), 3)
        self.assertNotIn(
            'buildConfigField("String", "MT5_MANAGED_SERVICE_URL", "\\"__CONFIGURATION_REQUIRED__\\"")',
            gradle,
        )

    def test_new_managed_account_registration_uses_permanent_auto_pairing(self):
        client = (ROOT / "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
        registration = client.split("suspend fun registerManagedAccount(", 1)[1].split(
            "suspend fun pair(", 1
        )[0]
        self.assertIn("secrets.isMT5BridgeAutoPaired(profile)", registration)
        self.assertIn("autoPairWithIdentity(deviceId, managementIdentityAssertion)", registration)
        self.assertNotIn("pair(ownerBootstrapCode, managementIdentityAssertion)", registration)

        self.assertIn('request("GET", "/v1/app/pairing/revocation-status")', registration)
        self.assertIn('request("DELETE", "/v1/app/pairing")', registration)
        self.assertIn("PAIRING_MIGRATION_PENDING", registration)
        # Shared-terminal switch (all brokers/modes): revoke is allowed only
        # through switchOutActive, gated on the AUTO_SWITCH_SAFE decision
        # (active account verified flat + bot stopped), and the preflight
        # decision runs before the password POST so a blocked switch never
        # transmits the typed password.
        self.assertIn("suspend fun switchOutActive(active: Snapshot)", registration)
        self.assertEqual(registration.count("revoke()"), 1)
        self.assertLess(
            registration.index("suspend fun switchOutActive"),
            registration.index("revoke()"),
        )
        self.assertIn(
            "if (decision == ActiveAccountSwitchDecision.AUTO_SWITCH_SAFE)",
            registration,
        )
        self.assertIn("throw blocked(active, decision)", registration)
        preflight = registration.index("if (activeDifferent && active != null)")
        self.assertLess(preflight, registration.index("postLogin()\n        } catch"))

    def test_codespaces_main_discovery_is_automated_single_route_and_bounded(self):
        bridge = (ROOT / "bridge/app.py").read_text(encoding="utf-8")
        self.assertEqual(1, bridge.count("@app.get('/bridge/discovery')"))
        self.assertIn("async def bridge_discovery()", bridge)
        self.assertIn("httpx.Timeout(5.0,connect=3.0)", bridge)
        self.assertIn("MAIN_REGISTRATION_FILE=os.getenv('MAIN_REGISTRATION_FILE','/tmp/destinedfx-main-bridge-registration.json')", bridge)
        self.assertIn("await asyncio.wait_for(request.json(),timeout=5.0)", bridge)

        codespaces = (ROOT / "deploy/codespaces/start.sh").read_text(encoding="utf-8")
        registrar = (ROOT / "scripts/host/register_main_bridge.py").read_text(encoding="utf-8")
        self.assertIn("start_main_registration", codespaces)
        self.assertIn("--interval 20", codespaces)
        self.assertIn("default=20", registrar)
        self.assertIn("timeout=5", registrar)
        self.assertIn("MAIN_BRIDGE_REGISTERED", registrar)

        android = (ROOT / "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
        bot = (ROOT / "app/src/main/java/com/example/ui/workstations/BotWorkstation.kt").read_text(encoding="utf-8")
        self.assertIn("suspend fun refreshMainBridgeDiscovery()", android)
        self.assertIn("$support/bridge/discovery", android)
        self.assertIn("delay(5_000L)", bot)
        self.assertNotIn("managed_bridge_url", bot)
        self.assertNotIn("SAVE BRIDGE URL", bot)
        self.assertNotIn("START HOST", (ROOT / "app/src/main/java/com/example/ui/workstations/CodespacesHostControls.kt").read_text(encoding="utf-8"))
        self.assertNotIn("DISCOVER BRIDGE URL", (ROOT / "app/src/main/java/com/example/ui/workstations/CodespacesHostControls.kt").read_text(encoding="utf-8"))
        self.assertIn('testTag("wake_main_bridge")', bot)
        self.assertIn('Text("RECONNECT")', bot)

        ea = (ROOT / "mt5-ea/DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
        self.assertIn('string g_bridgeBaseURL="http://127.0.0.1:8000";', ea)
        self.assertNotIn("input string InpBridgeBaseURL", ea)
        self.assertIn("MainExecutionLeaseReady()", ea)
        self.assertIn("g_lastMainDiscoveryCheck>=20", ea)

        worker = (ROOT / "scripts/linux-host/linux-slot-worker.py").read_text(encoding="utf-8")
        self.assertIn("MAIN_DISCOVERY_REFRESH_SECONDS = 20.0", worker)
        self.assertIn("MAIN_DISCOVERY_TIMEOUT_SECONDS = 5.0", worker)
        self.assertIn('CONTROL_URL + "/bridge/discovery"', worker)
        self.assertIn("or not main_bridge_online", worker)
    def test_codespaces_main_owns_live_login_balance_and_isolated_terminal_gate(self):
        bridge = (ROOT / "bridge/app.py").read_text(encoding="utf-8")
        live_account = bridge.split("@app.get('/account/live')", 1)[1].split("def _require_pairing_owner", 1)[0]
        self.assertIn("require_main_live_execution()", live_account)
        self.assertIn("if job and job['status']=='FAILED'", live_account)
        self.assertIn("error_code", live_account)
        self.assertIn("'authenticated_mt5_ea_heartbeat'", live_account)
        self.assertIn("'live_execution_configured':LIVE_EXECUTION_CONFIGURED", bridge)
        self.assertIn("SUPPORT_DISCOVERY_ONLY", bridge)
        self.assertIn("allowed_support_routes", bridge)
        self.assertIn("if BRIDGE_ROLE!='MAIN':\n        return", bridge)

        client = (ROOT / "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
        self.assertIn("suspend fun liveAccount(): JSONObject = request(\"GET\", \"/account/live\")", client)
        self.assertIn("val bridgeRole: String = \"UNKNOWN\"", client)
        self.assertIn("liveExecutionConfigured = body.optBoolean(\"live_execution_configured\", false)", client)
        self.assertIn("liveExecutionEnabled = body.optBoolean(\"live_execution_enabled\", false)", client)

        bot = (ROOT / "app/src/main/java/com/example/ui/workstations/BotWorkstation.kt").read_text(encoding="utf-8")
        self.assertIn("delay(5_000)", bot)
        self.assertIn("bridgeRole == \"MAIN\"", bot)
        self.assertIn("liveExecutionEnabled == true", bot)
        self.assertIn("Separate accounts:", bot)
        self.assertNotIn("Codespaces remains DEMO-only", bot)
        self.assertNotIn("hostProfile.equals(\"PERSISTENT\"", bot)
        self.assertNotIn("liveBackupVerified", bot)
        self.assertIn("provisioningErrorCode", bot)
    def test_render_bridge_blueprint_is_free_and_discovery_only(self):
        render = (ROOT / "render.yaml").read_text(encoding="utf-8")
        self.assertIn("plan: free", render)
        self.assertNotIn("mountPath: /data", render)
        self.assertNotIn("key: BRIDGE_DB_PATH", render)
        self.assertNotIn("CREDENTIALS_FERNET_KEY", render)
        self.assertNotIn("WORKER_BOOTSTRAP_TOKEN", render)
        self.assertIn('key: EXECUTION_STORAGE_DURABLE\n        value: "false"', render)
        self.assertIn("key: BRIDGE_HOST_PROFILE\n        value: EPHEMERAL", render)
        self.assertIn("value: SUPPORT", render)
        self.assertIn("key: MANAGEMENT_STEP_UP_PUBLIC_KEY", render)
        self.assertNotIn("key: WORKER_BOOTSTRAP_TOKEN", render)
        self.assertNotIn("key: CREDENTIALS_FERNET_KEY", render)
        self.assertNotIn("key: AUTO_PAIR_ON_BOOT", render)
        self.assertIn("SUPPORT_DISCOVERY_ONLY", (ROOT / "bridge/app.py").read_text(encoding="utf-8"))

    def test_render_disk_is_fixed_at_runtime_before_bridge_drops_privileges(self):
        dockerfile = (ROOT / "bridge/Dockerfile").read_text(encoding="utf-8")
        entrypoint = (ROOT / "bridge/docker-entrypoint.sh").read_text(encoding="utf-8")
        self.assertIn("gosu bridge:bridge", entrypoint)
        self.assertIn("chown bridge:bridge /data", entrypoint)
        self.assertIn("chmod 0700 /data", entrypoint)
        self.assertIn("bridge.sqlite3-wal", entrypoint)
        self.assertIn("ENTRYPOINT [\"/usr/local/bin/docker-entrypoint.sh\"]", dockerfile)
        self.assertIn("gosu", dockerfile)
        self.assertNotIn("USER bridge", dockerfile)


    def test_remote_preflight_requires_root_attested_persistent_linux_slots_and_real_pairing_evidence(self):
        management = "https://management.owner.ts.net"
        bridge = "https://bridge.owner.ts.net"
        payloads = {
            management + "/ready": (200, {"status": "ready"}),
            management + "/api/v1/auth/bridge-verification-key": (200, {
                "algorithm": "EdDSA", "public_key_pem": "test-public-key",
                "issuer": "destinedfx-management", "audience": "destinedfx-bridge",
            }),
            bridge + "/health/config": (200, {
                "status": "configured", "host_profile": "PERSISTENT", "linux_host_mode": True,
                "per_user_terminal_isolation": "VERIFIED", "multi_user_terminal_isolation": "VERIFIED",
                "isolated_slots": 2, "max_isolated_slots": 2, "news_provider_configured": True,
                "management_step_up_key_fingerprint_sha256": "fixture-fingerprint",
                "management_step_up_issuer": "destinedfx-management",
                "management_step_up_audience": "destinedfx-bridge",
            }),
            bridge + "/health/ready": (200, {
                "status": "ready", "per_user_terminal_isolation": "VERIFIED",
                "isolated_slots": 2, "max_isolated_slots": 2,
            }),
        }
        with patch.object(preflight, "get_json", side_effect=lambda url, timeout=8.0: payloads[url]), \
             patch.object(preflight, "public_key_fingerprint", return_value="fixture-fingerprint"):
            checks = preflight.remote_checks(management, bridge)
        by_name = {item["name"]: item for item in checks}
        self.assertEqual("PASS", by_name["persistent_linux_execution_host"]["status"])
        self.assertEqual("PASS", by_name["per_user_terminal_isolation"]["status"])
        self.assertEqual("PASS", by_name["live_terminal_slot_capacity"]["status"])
        self.assertEqual("PASS", by_name["bridge_host_runtime"]["status"])
        self.assertEqual("PENDING", by_name["verified_mt5_terminal"]["status"])
        self.assertIn("does not prove", by_name["bridge_host_runtime"]["detail"].lower())

    def test_remote_preflight_rejects_windows_identity_only_host_for_multi_user_live(self):
        management = "https://management.owner.ts.net"
        bridge = "https://bridge.owner.ts.net"
        payloads = {
            management + "/ready": (200, {"status": "ready"}),
            management + "/api/v1/auth/bridge-verification-key": (200, {
                "algorithm": "EdDSA", "public_key_pem": "test-public-key",
                "issuer": "destinedfx-management", "audience": "destinedfx-bridge",
            }),
            bridge + "/health/config": (200, {
                "status": "configured", "host_profile": "PERSISTENT", "linux_host_mode": False,
                "per_user_terminal_isolation": "WORKER_ATTESTATION_REQUIRED",
                "multi_user_terminal_isolation": "NOT_VERIFIED", "isolated_slots": 0,
                "max_isolated_slots": 0, "news_provider_configured": True,
                "management_step_up_key_fingerprint_sha256": "fixture-fingerprint",
                "management_step_up_issuer": "destinedfx-management",
                "management_step_up_audience": "destinedfx-bridge",
            }),
            bridge + "/health/ready": (503, {"detail": {"code": "NO_VERIFIED_TERMINAL_PAIRING"}}),
        }
        with patch.object(preflight, "get_json", side_effect=lambda url, timeout=8.0: payloads[url]), \
             patch.object(preflight, "public_key_fingerprint", return_value="fixture-fingerprint"):
            checks = preflight.remote_checks(management, bridge)
        by_name = {item["name"]: item for item in checks}
        self.assertEqual("BLOCKED", by_name["persistent_linux_execution_host"]["status"])
        self.assertEqual("BLOCKED", by_name["per_user_terminal_isolation"]["status"])
        self.assertEqual("BLOCKED", by_name["live_terminal_slot_capacity"]["status"])
        self.assertEqual("PASS", by_name["bridge_host_runtime"]["status"])
        self.assertEqual("PENDING", by_name["verified_mt5_terminal"]["status"])

if __name__ == "__main__":
    unittest.main()

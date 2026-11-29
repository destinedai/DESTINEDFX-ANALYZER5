import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).parent.parent
CONTRACT = ROOT / "docs/contracts/mt5-login.json"
sys.path.insert(0, str(ROOT / "managed-worker"))
from mt5_journal import classify_mt5_journal
sys.path.insert(0, str(ROOT / "managed-worker"))
import worker


def test_shared_contract_contains_all_required_statuses_and_fixture_label():
    payload = json.loads(CONTRACT.read_text())
    assert payload["fixture"] is True
    assert [item["stage"] for item in payload["statuses"]] == ["SENT", "TERMINAL_LOGGING_IN", "HEARTBEAT", "VERIFIED"]
    assert set(payload["failures"]) == {
        "WRONG_CREDENTIALS", "WRONG_PASSWORD", "INVALID_ACCOUNT", "ACCOUNT_OR_SERVER_MISMATCH",
        "NO_CONNECTION", "SERVER_NOT_FOUND", "TIMEOUT", "MT5_LOGIN_ERROR",
        "TERMINAL_OFFLINE", "EA_OFFLINE", "ALGO_TRADING_DISABLED", "WEBREQUEST_NOT_ALLOWED",
        "ACCOUNT_DISABLED", "OWNER_BOOTSTRAP_REQUIRED", "MANAGEMENT_SIGN_IN_REQUIRED", "MANAGEMENT_SERVICE_UNAVAILABLE", "WAITING_FOR_SPOTWARE_APPROVAL",
        "PROVIDER_AUTH_FAILED", "ACCOUNT_IDENTITY_MISMATCH", "PROVIDER_DATA_STALE",
        "SECURE_STORAGE_UNAVAILABLE", "CONNECT_TIMEOUT", "FORM_INCOMPLETE", "ACCOUNT_MODE_UNVERIFIED",
        "BRIDGE_NEEDS_BROWSER_APPROVAL", "BRIDGE_URL_CHANGED",
    }


def test_removed_live_login_gates_stay_absent_from_runtime():
    source_paths = (
        ROOT / "app/src/main/java/com/example/ui/bot/BrokerLoginModel.kt",
        ROOT / "app/src/main/java/com/example/ui/bot/MT5BridgeConnectBackend.kt",
        ROOT / "app/src/main/java/com/example/ui/bot/MetaTraderBrokerFlow.kt",
        ROOT / "bridge/app.py",
        ROOT / "scripts/linux-host/linux-slot-worker.py",
        ROOT / "docs/contracts/mt5-login.json",
        ROOT / "app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt",
        ROOT / "app/src/main/java/com/example/data/broker/ModeArmingPolicy.kt",
    )
    obsolete_codes = (
        "EPHEMERAL_HOST" + "_LIVE_BLOCKED",
        "LINUX_HOST_" + "DEMO_ONLY",
        "LINUX_LIVE_" + "PROVISIONING_DISABLED",
    )
    source = "\\n".join(path.read_text() for path in source_paths)
    for code in obsolete_codes:
        assert code not in source


def test_bridge_and_linux_failure_codes_are_present_in_the_shared_fixture():
    payload = json.loads(CONTRACT.read_text())
    bridge_source = (ROOT / "bridge/app.py").read_text()
    journal_source = (ROOT / "managed-worker/mt5_journal.py").read_text()
    assert payload["bridge_worker_failures"]
    assert all(code in bridge_source for code in payload["bridge_worker_failures"])
    assert all(code in journal_source for code in payload["linux_journal_failures"])


def test_linux_journal_runner_emits_each_contract_failure_code():
    payload = json.loads(CONTRACT.read_text())
    reasons = {
        "WRONG_PASSWORD": "Invalid password",
        "INVALID_ACCOUNT": "Invalid account",
        "NO_CONNECTION": "No connection",
        "SERVER_NOT_FOUND": "Server not found",
        "ACCOUNT_DISABLED": "Account disabled",
        "TIMEOUT": "Connection timed out",
        "TERMINAL_VERSION_UNSUPPORTED": "Client version too old",
        "MT5_LOGIN_ERROR": "Authorization failed",
    }
    assert set(reasons) == set(payload["linux_journal_failures"])
    for code, reason in reasons.items():
        journal = f"2026.11.08 07:01:00.000 Network '123456': authorization on Fixture-Demo failed ({reason})"
        assert classify_mt5_journal(journal) == code


def test_unknown_mt5_journal_reason_returns_specific_generic_error_with_raw_message():
    from mt5_journal import classify_mt5_journal_failure
    for journal in (
        "2026.11.08 07:04:00.000 Network '123456': authorization on Fixture-Demo failed (Unlisted response)",
        "unrelated network response",
        "",
    ):
        code, message = classify_mt5_journal_failure(journal)
        assert code == "MT5_LOGIN_ERROR"
        assert message



def test_fake_deriv_exness_and_xm_servers_share_the_same_worker_login_contract():
    base = {
        "job_id": "fixture_job", "pairing_id": "fixture_pair", "pairing_code": "abcdefgh1234",
        "bridge_url": "https://bridge.fixture.invalid",
        "account": {"login": "123456", "server": "Fixture-Demo", "password": "fixture-secret",
                    "access_type": "MASTER", "account_mode": "DEMO", "broker_brand": "DERIV"},
    }
    fixtures = (("DERIV", "Deriv-Demo"), ("EXNESS", "Exness-MT5Trial"), ("XM", "XMGlobal-MT5 2"))
    for brand, server in fixtures:
        for mode in ("DEMO", "LIVE"):
            job = {**base, "account": {**base["account"], "broker_brand": brand,
                                       "server": server, "account_mode": mode}}
            accepted = worker.validate_job(job)["account"]
            assert accepted["broker_brand"] == brand
            assert accepted["server"] == server
            assert accepted["account_mode"] == mode

def test_fake_terminal_harness_emits_utf16le_journal_and_heartbeat(tmp_path):
    journal, heartbeat = tmp_path / "journal.log", tmp_path / "heartbeat.json"
    subprocess.run([sys.executable, str(ROOT / "scripts/fake_mt5_login_harness.py"), "--journal", str(journal), "--heartbeat", str(heartbeat), "--scenario", "wrong_password"], check=True)
    raw = journal.read_bytes()
    assert raw.decode("utf-16le").find("authorization on Fixture-Demo failed (Invalid password)") >= 0
    report = json.loads(heartbeat.read_text())
    assert report["fixture"] is True and report["account"]["account_mode"] == "DEMO"
    assert "password" not in json.dumps(report).lower()

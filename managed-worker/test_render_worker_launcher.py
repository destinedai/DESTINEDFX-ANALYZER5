from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
WORKER_DIR = ROOT / "managed-worker"
LAUNCHER = (WORKER_DIR / "launch-worker.ps1").read_text(encoding="utf-8")
WORKER = (WORKER_DIR / "worker.py").read_text(encoding="utf-8")
JOURNAL = WORKER_DIR / "mt5_journal.py"
PROXY = WORKER_DIR / "main_bridge_proxy.py"
WORKFLOW = (ROOT / ".github/workflows/build-apk.yml").read_text(encoding="utf-8")


def test_render_launcher_validates_bridge_before_worker_enrolment():
    assert "/health/config" in LAUNCHER
    assert "automatic_pairing_ready" in LAUNCHER
    assert "management_identity_configured" in LAUNCHER
    assert "/v1/operator/workers" in LAUNCHER
    assert "/v1/operator/workers/$workerId/rotate" in LAUNCHER
    assert "/v1/worker/identity" in LAUNCHER


def test_render_launcher_sets_the_required_single_broker_worker_config():
    for required in (
        "single_broker_brand",
        "max_terminals = 1",
        "terminal_exe",
        "metaeditor_exe",
        "ea_source",
        "DESTINEDFX_WORKER_ID",
        "DESTINEDFX_WORKER_TOKEN",
    ):
        assert required in LAUNCHER


def test_worker_credentials_are_not_written_to_plaintext_config():
    assert "SaveCredential" in LAUNCHER
    assert "ConvertFrom-SecureString" in LAUNCHER
    assert "worker-credential.dpapi" in LAUNCHER
    assert "worker_token =" not in LAUNCHER
    assert "WORKER_BOOTSTRAP_TOKEN =" not in LAUNCHER


def test_worker_journal_import_is_included_in_packaged_kit():
    assert JOURNAL.is_file()
    assert "from mt5_journal import" in WORKER
    assert "managed-worker/mt5_journal.py" in WORKFLOW


def test_main_bridge_proxy_is_packaged_and_loopback_only():
    proxy = PROXY.read_text(encoding="utf-8")
    assert PROXY.is_file()
    assert '("127.0.0.1", 8000)' in proxy
    assert 'discover_main_bridge_url' in proxy
    assert 'Authorization' in proxy
    assert 'LIVE_EXECUTION_DISABLED' not in proxy


def test_worker_and_launcher_discover_main_without_manual_bridge_url():
    assert "def discover_main_bridge_url" in WORKER
    assert "support_discovery_url" in WORKER
    assert "main_bridge_proxy.py" in WORKER
    assert 'Read-Host "Render Bridge HTTPS origin"' not in LAUNCHER
    assert "main_bridge_proxy.py" in LAUNCHER
    assert "Render /bridge/discovery" in LAUNCHER or "/bridge/discovery" in LAUNCHER
    assert "https://destinedfx-managed-bridge.onrender.com" in LAUNCHER
    assert "InpBridgeBaseURL=" not in WORKER

"""The Bridge /health must prove a real terminal login from Program/logs."""
import os
import uuid

os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
os.environ.setdefault('BRIDGE_DB_PATH', f'/tmp/destinedfx-logproof-{os.getpid()}-{uuid.uuid4().hex}.sqlite3')

from fastapi.testclient import TestClient

import app

LOG_TEXT = (
    "11:33:27.493 Network '202946319': authorized on Deriv-Demo through Access Point 1\n"
    "11:33:29.619 Network '202946319': terminal synchronized with Deriv.com Limited: 0 positions, 0 orders, 730 symbols, 0 spreads\n"
    "11:33:29.619 Network '202946319': trading has been enabled, demo account - hedging mode\n"
)


def test_program_log_proof_and_health_utf16le(tmp_path, monkeypatch):
    prefix = tmp_path / 'wine'
    logs = prefix / 'drive_c/Program/logs'
    logs.mkdir(parents=True)
    (logs / '20261215.log').write_bytes(LOG_TEXT.encode('utf-16le'))
    monkeypatch.setenv('WINEPREFIX', str(prefix))
    monkeypatch.setattr(app, '_active_mt5_status', {
        'broker_login': False, 'proven': False, 'login': '', 'server': '', 'account_mode': '',
    })

    proof = app.mt5_log_proof()
    assert proof['broker_login'] is True
    assert proof['proven'] is True
    assert proof['login'] == '202946319'
    assert proof['server'] == 'Deriv-Demo'
    assert proof['account_mode'] == 'DEMO'
    assert 'authorized on Deriv-Demo' in proof['proof']

    client = TestClient(app.app, base_url='https://testserver')
    health = client.get('/health')
    status = health.json()['mt5_status']['broker_login']
    assert status['broker_login'] is True
    assert status['proven'] is True
    # /health is unauthenticated: login is masked and the raw log proof
    # lines / path (which embed the full login) are never published.
    assert status['login'] == '***319'
    assert '202946319' not in health.text
    assert 'proof' not in status and 'sync' not in status and 'log' not in status
    assert status['server'] == 'Deriv-Demo'
    assert status['account_mode'] == 'DEMO'


def test_program_log_proof_utf8_fallback(tmp_path, monkeypatch):
    prefix = tmp_path / 'wine'
    logs = prefix / 'drive_c/Program/logs'
    logs.mkdir(parents=True)
    (logs / '20261215.log').write_text(LOG_TEXT, encoding='utf-8')
    monkeypatch.setenv('WINEPREFIX', str(prefix))

    proof = app.mt5_log_proof()
    assert proof['proven'] is True
    assert proof['login'] == '202946319'
    assert proof['server'] == 'Deriv-Demo'

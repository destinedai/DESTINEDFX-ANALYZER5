"""Generic broker rule, multi-account save/switch and fast signal relay."""
import os
import time
import uuid

os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
os.environ.setdefault('BRIDGE_DB_PATH', f'/tmp/destinedfx-accounts-test-{os.getpid()}-{uuid.uuid4().hex}.sqlite3')

from cryptography.fernet import Fernet
from fastapi.testclient import TestClient

import app

client = TestClient(app.app, base_url='https://testserver')
APP_TOKEN = 'saved-accounts-test-token-' + uuid.uuid4().hex
HEADERS = {'Authorization': 'Bearer ' + APP_TOKEN}


def seed_pairing(monkeypatch=None):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', Fernet.generate_key().decode())
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN', 'bootstrap-secret-for-saved-accounts-test-2026')
    monkeypatch.setenv('BRIDGE_BASE_URL', 'https://bridge.destinedfx.internal')
    pairing_id = str(uuid.uuid4())
    with app.tx(True) as c:
        c.execute(
            'INSERT INTO pairings(id,code_hash,app_hash,expires,consumed,created,owner_subject,owner_tenant) '
            'VALUES(?,?,?,?,1,?,?,?)',
            (pairing_id, app.digest('code-' + pairing_id), app.digest(APP_TOKEN),
             time.time() + 600, time.time(), 'owner', 'owner'))
    seed_pairing.last_id = pairing_id
    return pairing_id


def test_any_broker_and_exact_server_match():
    assert app.broker_company_matches('XM', 'XM Global Limited')
    assert not app.broker_company_matches('XM', 'Exness Technologies Ltd')
    assert app.broker_company_matches('IC MARKETS', 'IC Markets Global')
    assert not app.broker_company_matches('UNKNOWN', 'FBS Markets Inc.')
    assert not app.broker_company_matches('', 'FBS Markets Inc.')
    assert app.broker_server_matches('XM', 'XMGlobal-MT5', 'XMGlobal-MT5')
    assert not app.broker_server_matches('XM', 'XMGlobal-MT5', 'XMGlobal-Real')
    assert not app.broker_server_matches('UNKNOWN', 'X-Demo', 'X-Demo')
    assert not app.broker_server_matches('FBS', 'FBS-Demo01', 'FBS-Real01')


def test_brand_valid_rule():
    assert app._broker_brand_valid('FBS')
    assert app._broker_brand_valid('IC MARKETS')
    assert app._broker_brand_valid('XM')
    assert not app._broker_brand_valid('UNKNOWN')
    assert not app._broker_brand_valid('')
    assert not app._broker_brand_valid('X')


def test_save_two_accounts_and_switch_without_password(monkeypatch):
    seed_pairing(monkeypatch)
    launched = []
    monkeypatch.setattr(app, '_host_apply_mt5_login', lambda account_id: launched.append(account_id) or True)

    first = client.post('/v1/app/accounts', headers=HEADERS, json={
        'login': '111222', 'server': 'FBS-Demo01', 'password': 'demo-secret-1',
        'broker_brand': 'FBS', 'account_mode': 'DEMO', 'nickname': 'FBS Demo'})
    assert first.status_code == 201, first.text
    assert 'demo-secret-1' not in first.text
    demo_id = first.json()['id']

    second = client.post('/v1/app/accounts', headers=HEADERS, json={
        'login': '999888', 'server': 'Exness-MT5Real', 'password': 'live-secret-2',
        'broker_brand': 'EXNESS', 'account_mode': 'LIVE', 'nickname': 'Exness Live'})
    assert second.status_code == 201, second.text
    assert 'live-secret-2' not in second.text
    live_id = second.json()['id']

    listed = client.get('/v1/app/accounts', headers=HEADERS).json()['accounts']
    assert len(listed) == 2
    assert all('password' not in row for row in listed)

    switched = client.post(f'/v1/app/accounts/{live_id}/switch', headers=HEADERS)
    assert switched.status_code == 200, switched.text
    assert launched == [live_id]
    assert switched.json()['active'] is True
    assert switched.json()['account_mode'] == 'LIVE'
    assert 'live-secret-2' not in switched.text

    with app.tx() as c:
        managed = c.execute('SELECT account_mode,broker_brand,revoked FROM managed_accounts WHERE pairing_id=?',
                            (seed_pairing.last_id,)).fetchone()
    assert managed['account_mode'] == 'LIVE' and managed['broker_brand'] == 'EXNESS' and not managed['revoked']

    health = client.get('/health')
    assert health.status_code == 200
    status = health.json()['mt5_status']['broker_login']
    assert status['broker_login'] is True
    assert status['login'] == '***888'
    assert '999888' not in health.text
    assert status['server'] == 'Exness-MT5Real'
    assert status['account_mode'] == 'LIVE'
    assert 'live-secret-2' not in health.text


def test_invalid_account_rejected(monkeypatch):
    seed_pairing(monkeypatch)
    bad = client.post('/v1/app/accounts', headers=HEADERS, json={
        'login': 'abc', 'server': 'X-Demo', 'password': 'secret',
        'broker_brand': 'XM', 'account_mode': 'DEMO'})
    assert bad.status_code == 422
    bad_brand = client.post('/v1/app/accounts', headers=HEADERS, json={
        'login': '123', 'server': 'X-Demo', 'password': 'secret',
        'broker_brand': 'UNKNOWN', 'account_mode': 'DEMO'})
    assert bad_brand.status_code == 422


def test_signal_relay_queues_notification_once(monkeypatch):
    seed_pairing(monkeypatch)
    app._last_signal_notify.clear()
    signal = {'state': 'ORDER_ACCEPTED', 'symbol': 'XAUUSD', 'direction': 'BUY',
              'timeframe': 'M15', 'entry': 2650.5, 'stop_loss': 2640.0, 'take_profit': 2670.0,
              'rationale': 'SMC confluence', 'confidence_percent': 72,
              'execution_state': 'FILLED', 'position': '12345', 'signal_key': 'TESTKEY1'}
    account = {'login': '111222', 'server': 'FBS-Demo01'}
    queued = app.relay_terminal_signal('pairing-test', account, signal, 'DEMO')
    assert queued >= 1
    assert app.relay_terminal_signal('pairing-test', account, signal, 'DEMO') == 0
    assert app.relay_terminal_signal('pairing-test', account, {'state': 'WAIT'}, 'DEMO') == 0

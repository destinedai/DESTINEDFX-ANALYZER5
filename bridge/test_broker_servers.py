import os
import time
import uuid

os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
os.environ.setdefault('BRIDGE_DB_PATH', f'/tmp/destinedfx-servers-test-{os.getpid()}-{uuid.uuid4().hex}.sqlite3')

from fastapi.testclient import TestClient

import app
import biquote_client

client = TestClient(app.app, base_url='https://testserver')
APP_TOKEN = 'server-registry-test-token-' + uuid.uuid4().hex
HEADERS = {'Authorization': 'Bearer ' + APP_TOKEN}


def seed_pairing():
    pairing_id = str(uuid.uuid4())
    with app.tx(True) as c:
        c.execute(
            'INSERT INTO pairings(id,code_hash,app_hash,expires,consumed,created,owner_subject,owner_tenant) '
            'VALUES(?,?,?,?,1,?,?,?)',
            (pairing_id, app.digest('code-' + pairing_id), app.digest(APP_TOKEN),
             time.time() + 600, time.time(), 'owner', 'owner'))
    return pairing_id


def test_server_registry_create_list_update_delete_and_readd():
    seed_pairing()
    created = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv-Demo-1', 'company': 'Deriv.com',
        'account_mode': 'DEMO'})
    assert created.status_code == 201, created.text
    server = created.json()
    assert server['server'] == 'Deriv-Demo-1'
    assert server['company'] == 'Deriv.com'
    assert server['enabled'] is True

    listed = client.get('/v1/app/servers?broker_brand=DERIV&account_mode=DEMO', headers=HEADERS)
    assert listed.status_code == 200
    assert [row['server'] for row in listed.json()['servers']] == ['Deriv-Demo-1']

    patched = client.patch(f"/v1/app/servers/{server['id']}", headers=HEADERS,
                           json={'company': 'Deriv.com', 'enabled': False})
    assert patched.status_code == 200
    assert patched.json()['enabled'] is False
    assert client.get('/v1/app/servers?broker_brand=DERIV', headers=HEADERS).json()['count'] == 0
    assert client.get('/v1/app/servers?broker_brand=DERIV&include_disabled=true',
                      headers=HEADERS).json()['count'] == 1

    deleted = client.delete(f"/v1/app/servers/{server['id']}", headers=HEADERS)
    assert deleted.status_code == 200 and deleted.json()['deleted'] is True
    assert client.delete(f"/v1/app/servers/{server['id']}", headers=HEADERS).status_code == 404

    readded = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv-Demo-1', 'company': 'Deriv.com',
        'account_mode': 'DEMO'})
    assert readded.status_code == 201

    events = client.get('/v1/app/servers/events', headers=HEADERS).json()['events']
    actions = [row['action'] for row in events]
    assert actions.count('CREATE') == 2
    assert 'UPDATE' in actions and 'DELETE' in actions


def test_server_validation_rejects_bad_names_brands_companies_and_duplicates():
    seed_pairing()
    bad_name = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv Demo', 'account_mode': 'DEMO'})
    assert bad_name.status_code == 422
    assert bad_name.json()['detail']['code'] == 'SERVER_INVALID'

    bracket = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv[Demo]', 'account_mode': 'DEMO'})
    assert bracket.status_code == 422

    bad_brand = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'UNKNOWN', 'server': 'Some-Demo', 'account_mode': 'DEMO'})
    assert bad_brand.status_code == 422
    assert bad_brand.json()['detail']['code'] == 'SERVER_BRAND_UNSUPPORTED'

    wrong_company = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv-Demo-2', 'company': 'FBS Markets',
        'account_mode': 'DEMO'})
    assert wrong_company.status_code == 422
    assert wrong_company.json()['detail']['code'] == 'SERVER_COMPANY_MISMATCH'

    ok = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv-Demo-2', 'company': 'Deriv.com',
        'account_mode': 'DEMO'})
    assert ok.status_code == 201
    duplicate = client.post('/v1/app/servers', headers=HEADERS, json={
        'broker_brand': 'DERIV', 'server': 'Deriv-Demo-2', 'account_mode': 'DEMO'})
    assert duplicate.status_code == 409
    assert duplicate.json()['detail']['code'] == 'SERVER_EXISTS'


def test_server_routes_require_app_token():
    assert client.get('/v1/app/servers').status_code == 401
    assert client.post('/v1/app/servers', json={}).status_code == 401
    assert client.get('/v1/app/servers/events').status_code == 401


def test_catalogue_sync_stores_only_real_labels(tmp_path, monkeypatch):
    seed_pairing()
    config = tmp_path / 'Config'
    config.mkdir()
    (config / 'servers.dat').write_bytes(
        '\x00'.join(['FBS-Demo', 'FBS-Real', 'Unrelated-Demo']).encode('utf-16le'))
    monkeypatch.setenv('DESTINEDFX_MT5_TERMINAL_TEMPLATE', str(tmp_path))
    synced = client.post('/v1/app/servers/sync', headers=HEADERS,
                         json={'broker_brand': 'FBS', 'account_mode': 'DEMO'})
    assert synced.status_code == 200, synced.text
    assert synced.json()['imported'] == ['FBS-Demo']
    listed = client.get('/v1/app/servers?broker_brand=FBS&account_mode=DEMO', headers=HEADERS)
    assert [row['server'] for row in listed.json()['servers']] == ['FBS-Demo']
    assert listed.json()['servers'][0]['source'] == 'MT5_CATALOGUE'


def test_catalogue_sync_genuine_obfuscated_imports_nothing_and_says_so(tmp_path, monkeypatch):
    import hashlib, struct
    header = bytearray(428)
    struct.pack_into("<I", header, 0, 503)
    copyright_bytes = "Copyright 2000-2026, MetaQuotes Ltd.".encode("utf-16le")
    header[4:4 + len(copyright_bytes)] = copyright_bytes
    type_bytes = "Servers".encode("utf-16le")
    header[132:132 + len(type_bytes)] = type_bytes
    body = bytearray(); counter = 0
    while len(header) + len(body) < 63224:
        body.extend(hashlib.sha256(b"fbs" + counter.to_bytes(4, "little")).digest())
        counter += 1
    config = tmp_path / 'Config'; config.mkdir()
    (config / 'servers.dat').write_bytes(bytes(header) + bytes(body[:63224 - len(header)]))
    monkeypatch.setenv('DESTINEDFX_MT5_TERMINAL_TEMPLATE', str(tmp_path))
    seed_pairing()
    synced = client.post('/v1/app/servers/sync', headers=HEADERS,
                         json={'broker_brand': 'FBS', 'account_mode': 'DEMO'})
    assert synced.status_code == 200, synced.text
    body_json = synced.json()
    assert body_json['imported'] == [] and body_json['count'] == 0
    assert body_json['catalog_available'] is True
    assert body_json['catalog_status'] == 'OBFUSCATED_LABELS_UNREADABLE'
    assert body_json['labels_readable'] is False


def test_biquote_monthly_interval_keeps_case_and_is_forwarded(monkeypatch):
    captured = {}

    async def fake_upstream(path, params):
        captured['path'] = path
        captured['params'] = params
        return {'symbol': 'EURUSD', 'interval': '1M', 'bars': []}

    monkeypatch.setattr(biquote_client, 'upstream', fake_upstream)
    monthly = client.get('/api/biquote/ohlc?symbol=EURUSD&interval=1M&limit=5')
    assert monthly.status_code == 200
    assert captured['path'] == '/api/EURUSD/ohlc'
    assert ('interval', '1M') in captured['params']

    minute = client.get('/api/biquote/ohlc?symbol=EURUSD&interval=1m&limit=5')
    assert minute.status_code == 200
    assert ('interval', '1m') in captured['params']

    assert client.get('/api/biquote/ohlc?symbol=EURUSD&interval=1w').status_code == 400
    assert client.get('/api/biquote/ohlc?symbol=BAD$SYMBOL&interval=1h').status_code == 400

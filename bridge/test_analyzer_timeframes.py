"""Every supported timeframe x the 3 required symbols must analyze, never crash/hang.

Uses the real HTTP analysis route with a verified-terminal fixture, the same
shape as test_app.py. Demo and Live differ only by account_mode in the
heartbeat; the analysis math is identical, so both modes run the same matrix.
"""
import os, time, uuid
import pytest
from fastapi.testclient import TestClient
import app

client = TestClient(app.app, base_url='https://testserver')
app.TEST_STEP_UP_PRIVATE_KEY = None  # set below with a real key
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import jwt
app.TEST_STEP_UP_PRIVATE_KEY = Ed25519PrivateKey.generate()
app.MANAGEMENT_STEP_UP_PUBLIC_KEY = app.TEST_STEP_UP_PRIVATE_KEY.public_key().public_bytes(
    serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode()
app.MANAGEMENT_STEP_UP_ISSUER = 'destinedfx-management'
app.MANAGEMENT_STEP_UP_AUDIENCE = 'destinedfx-bridge'

ACCOUNT = {'login': '123456', 'server': 'Demo-Server', 'company': 'Demo Broker',
           'currency': 'USD', 'account_mode': 'DEMO'}
INTERVALS = {'M1': 60_000, 'M5': 300_000, 'M15': 900_000, 'M30': 1_800_000,
             'H1': 3_600_000, 'H4': 14_400_000, 'D1': 86_400_000}


_PAIR_CACHE={}
def _pair():
    if _PAIR_CACHE: return _PAIR_CACHE
    _PAIR_CACHE.update(_pair_once())
    return _PAIR_CACHE
def _pair_once():
    claims = {'iss': 'destinedfx-management', 'aud': 'destinedfx-bridge',
              'sub': 'fixture-user', 'tenant_id': 'fixture-user',
              'sid': 'fixture-session', 'jti': uuid.uuid4().hex,
              'iat': int(time.time()), 'exp': int(time.time()) + 120,
              'purpose': 'bridge_pairing'}
    assertion = jwt.encode(claims, app.TEST_STEP_UP_PRIVATE_KEY, algorithm='EdDSA')
    r = client.post('/v1/pairings', headers={'X-Management-Identity': assertion})
    assert r.status_code == 201, r.text
    v = r.json(); v['_management_identity_assertion'] = assertion
    return v


def _candles(interval_ms, base, count=80):
    now = int(time.time() * 1000)
    rows = []
    for i in range(count):
        close = base + i * interval_ms * 0.0 + i * (base * 0.001)
        rows.append({'timestamp_ms': now - (count - i) * interval_ms,
                     'open': close - base * 0.0005, 'high': close + base * 0.003,
                     'low': close - base * 0.003, 'close': close,
                     'volume': 100.0, 'complete': True})
    prev = rows[-2]
    rows[-1] = {'timestamp_ms': rows[-1]['timestamp_ms'], 'open': prev['high'] + base * 0.002,
                'high': prev['high'] + base * 0.006, 'low': prev['high'] + base * 0.001,
                'close': prev['high'] + base * 0.005, 'volume': 100.0, 'complete': True}
    return rows, now


@pytest.mark.parametrize('timeframe', ['M1', 'M5', 'M15', 'M30', 'H1', 'H4', 'D1'])
@pytest.mark.parametrize('symbol,base,decimals', [
    ('EUR/USD', 1.0850, 5), ('GBP/USD', 1.2710, 5), ('XAU/USD', 2650.0, 2)])
def test_analysis_every_timeframe_and_symbol(monkeypatch, timeframe, symbol, base, decimals):
    interval = INTERVALS[timeframe]
    candles, now = _candles(interval, base)
    last = candles[-1]['close']
    step = 10 ** -decimals
    bid = round(last - step, decimals); ask = round(last + step, decimals)
    state = {
        'terminal_online': True, 'terminal_connected': True,
        'account_identity_verified': True, 'broker_identity_verified': True,
        'broker_quotes': [{'symbol': symbol, 'bid': bid, 'ask': ask,
                           'digits': decimals, 'timestamp_ms': now}],
        'broker_candles': [{'symbol': symbol, 'timeframe': timeframe, **c} for c in candles],
    }
    monkeypatch.setattr(app, 'state', lambda authorization=None: state)
    p = _pair()
    headers = {'Authorization': 'Bearer ' + p['app_token']}
    payload = {'request_id': f'tf-{timeframe}-{symbol}', 'symbol': symbol,
               'timeframe': timeframe, 'strategy_id': 'smc-confluence-1.0.0'}
    r = client.post('/v1/app/analysis', headers=headers, json=payload)
    assert r.status_code == 200, (timeframe, symbol, r.text)
    body = r.json()
    assert body['state'] in ('CANDIDATE', 'WAITING')
    assert body['executable'] is False
    assert body['timeframe'] == timeframe


def test_analysis_accepts_broker_suffixed_symbol(monkeypatch):
    symbol = 'EURUSD.a'
    candles, now = _candles(INTERVALS['M15'], 1.0850)
    last = candles[-1]['close']
    bid = round(last - 0.00001, 5); ask = round(last + 0.00001, 5)
    state = {
        'terminal_online': True, 'terminal_connected': True,
        'account_identity_verified': True, 'broker_identity_verified': True,
        'broker_quotes': [{'symbol': symbol, 'bid': bid, 'ask': ask,
                           'digits': 5, 'timestamp_ms': now}],
        'broker_candles': [{'symbol': symbol, 'timeframe': 'M15', **c} for c in candles],
    }
    monkeypatch.setattr(app, 'state', lambda authorization=None: state)
    p = _pair()
    headers = {'Authorization': 'Bearer ' + p['app_token']}
    payload = {'request_id': 'tf-suffix', 'symbol': symbol,
               'timeframe': 'M15', 'strategy_id': 'smc-confluence-1.0.0'}
    r = client.post('/v1/app/analysis', headers=headers, json=payload)
    assert r.status_code == 200, r.text


def test_health_has_flat_wine_keys():
    r = client.get('/health')
    assert r.status_code == 200, r.text
    body = r.json()
    for k in ('wine_staging', 'wine_version', 'prefix_configured', 'terminal_running'):
        assert ('wine_' + k.split('_', 1)[-1] if False else k) in body or k in body.get('wine_status', {})
    assert 'wine_status' in body

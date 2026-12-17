import http.server
import json
import os
import threading
import time
import uuid

os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
os.environ.setdefault('BRIDGE_DB_PATH', f'/tmp/destinedfx-notify-test-{os.getpid()}-{uuid.uuid4().hex}.sqlite3')

from fastapi.testclient import TestClient

import app
import notifications

client = TestClient(app.app, base_url='https://testserver')


class Receiver(http.server.BaseHTTPRequestHandler):
    received: list = []

    def do_POST(self):
        length = int(self.headers.get('Content-Length', '0'))
        body = json.loads(self.rfile.read(length) or b'{}')
        Receiver.received.append({'path': self.path, 'body': body,
                                  'auth': bool(self.headers.get('Authorization'))})
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.end_headers()
        self.wfile.write(b'{"ok":true}')

    def log_message(self, *args):
        pass


def test_event_is_recorded_once_and_sensitive_fields_are_dropped():
    pairing_id = 'pair-' + uuid.uuid4().hex
    key = 'dedupe-' + uuid.uuid4().hex
    with app.tx(True) as c:
        assert notifications.enqueue(c, pairing_id, 'trade.opened',
                                     {'login': '123456', 'volume': 1.0, 'password': 'never store'}, key) == 1
        assert notifications.enqueue(c, pairing_id, 'trade.opened', {'login': '123456'}, key) == 0
    events = notifications.history(app.DB_PATH, pairing_id)
    assert len(events) == 1
    assert events[0]['event'] == 'trade.opened'
    assert 'password' not in events[0]['payload']
    assert events[0]['payload']['login'] == '123456'


def test_trade_ledger_emits_open_and_close_notifications():
    pairing_id = 'pair-' + uuid.uuid4().hex
    account = {'login': '123456', 'server': 'Broker-Demo', 'company': 'Broker',
               'currency': 'USD', 'account_mode': 'DEMO'}
    signal = {'position': '501', 'symbol': 'EURUSD', 'direction': 'BUY',
              'executed_volume': 0.10, 'order': '9001', 'deal': '9002'}
    with app.tx(True) as c:
        c.execute('INSERT INTO pairings(id,code_hash,app_hash,expires,consumed,created) VALUES(?,?,?,?,1,?)',
                  (pairing_id, 'code-' + uuid.uuid4().hex, 'app-' + uuid.uuid4().hex, time.time() + 3600, time.time()))
    with app.tx(True) as c:
        app.ingest_trade_ledger(c, pairing_id, 'DEMO', {
            'account': account, 'last_signal': signal,
            'open_positions': [{'position_id': '501', 'symbol': 'EURUSD', 'volume': 0.10}],
            'closed_deals': [],
        }, time.time())
    opened = notifications.history(app.DB_PATH, pairing_id)
    assert [event['event'] for event in opened] == ['trade.opened']
    assert opened[0]['payload']['symbol'] == 'EURUSD'
    assert opened[0]['payload']['direction'] == 'BUY'
    with app.tx(True) as c:
        app.ingest_trade_ledger(c, pairing_id, 'DEMO', {
            'account': account, 'last_signal': signal, 'open_positions': [],
            'closed_deals': [{'position_id': '501', 'ticket': '9003', 'symbol': 'EURUSD',
                              'direction': 'BUY', 'volume': 0.10, 'profit': 12.5,
                              'commission': -0.2, 'swap': 0.0}],
        }, time.time())
    events = notifications.history(app.DB_PATH, pairing_id)
    assert [event['event'] for event in events] == ['trade.closed', 'trade.opened']
    assert events[0]['payload']['profit'] == 12.5
    assert events[0]['payload']['status'] == 'CLOSED'


def test_webhook_delivery_records_real_provider_status(monkeypatch):
    Receiver.received = []
    server = http.server.HTTPServer(('127.0.0.1', 0), Receiver)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        monkeypatch.setenv('NOTIFY_WEBHOOK_URL', f'http://127.0.0.1:{server.server_port}/notify')
        monkeypatch.setenv('NOTIFY_WEBHOOK_TOKEN', 'fixture-webhook-token')
        pairing_id = 'pair-' + uuid.uuid4().hex
        with app.tx(True) as c:
            notifications.enqueue(c, pairing_id, 'terminal.claimed',
                                  {'login': '123456', 'server': 'Broker-Demo', 'status': 'CONNECTED'},
                                  'delivery-' + uuid.uuid4().hex)
        attempted, delivered, failed = notifications.deliver_pending(app.DB_PATH)
        assert attempted >= 1 and delivered >= 1 and failed == 0
        events = notifications.history(app.DB_PATH, pairing_id)
        delivery = events[0]['deliveries'][0]
        assert delivery['channel'] == 'webhook'
        assert delivery['status'] == 'DELIVERED'
        assert delivery['provider_status'] == '200'
        assert Receiver.received
        claimed = [item for item in Receiver.received
                   if 'terminal.claimed' in item['body'].get('text', '')]
        assert claimed and claimed[-1]['path'] == '/notify'
        assert claimed[-1]['auth'] is True
    finally:
        server.shutdown()


def test_notification_channels_report_missing_configuration(monkeypatch):
    for name in ('NOTIFY_WEBHOOK_URL', 'WHATSAPP_TOKEN', 'WHATSAPP_PHONE_NUMBER_ID',
                 'WHATSAPP_TO', 'SMTP_HOST', 'SMTP_FROM', 'SMTP_TO'):
        monkeypatch.delenv(name, raising=False)
    status = notifications.status()
    assert status['configured'] is False
    assert set(status['missing']) == {'webhook', 'whatsapp', 'email'}


def test_notification_and_worker_status_routes_require_app_token():
    assert client.get('/v1/app/notifications').status_code == 401
    assert client.post('/v1/app/notifications/test').status_code == 401
    assert client.get('/v1/app/worker/status').status_code == 401

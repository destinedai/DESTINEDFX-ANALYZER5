import http.server
import json
import os
import threading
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

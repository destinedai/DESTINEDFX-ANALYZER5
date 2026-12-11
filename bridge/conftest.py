"""Shared test isolation: one process-isolated DB for every bridge test file.

test_app.py asserts its DB path is process-isolated; without this conftest a
second test module that imports app first (alphabetical collection) could set
a different DB_PATH and break that assertion. Loading order is collection
order, so set the env here before any test module imports app.
"""
import os as _os
import uuid as _uuid

_os.environ.setdefault('ALLOW_LOOPBACK_HTTP', 'true')
_os.environ.setdefault('BRIDGE_HOST_PROFILE', 'EPHEMERAL')
_os.environ.setdefault('EXECUTION_STORAGE_DURABLE', 'true')
_os.environ.setdefault('PAIR_RATE_LIMIT', '1000')
if not _os.environ.get('BRIDGE_DB_PATH', '').startswith('/tmp/destinedfx-bridge-test-'):
    _os.environ['BRIDGE_DB_PATH'] = (
        f'/tmp/destinedfx-bridge-test-{_os.getpid()}-{_uuid.uuid4().hex}.sqlite3')
try:
    _os.unlink(_os.environ['BRIDGE_DB_PATH'])
except FileNotFoundError:
    pass

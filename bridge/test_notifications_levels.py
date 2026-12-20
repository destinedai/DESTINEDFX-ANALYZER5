import os
import uuid

os.environ.setdefault("ALLOW_LOOPBACK_HTTP", "true")
os.environ.setdefault("EXECUTION_STORAGE_DURABLE", "true")
os.environ.setdefault("BRIDGE_HOST_PROFILE", "EPHEMERAL")
os.environ.setdefault("BRIDGE_DB_PATH", f"/tmp/destinedfx-notify-levels-{os.getpid()}-{uuid.uuid4().hex}.sqlite3")

import pytest

import app
import notifications


@pytest.fixture
def ledger():
    return f"pair-{uuid.uuid4().hex}"


def test_analysis_signal_keeps_levels_for_the_phone(ledger):
    payload = {
        "login": "123456",
        "symbol": "XAUUSD",
        "price": 2400.5,
        "entry": 2400.5,
        "stop_loss": 2390.0,
        "take_profit": 2420.0,
        "reward_to_risk": 1.95,
        "confidence": 82,
    }
    with app.tx(True) as c:
        assert notifications.enqueue(c, ledger, "analysis.signal", payload,
                                     f"analysis-{uuid.uuid4().hex}") == 1
    events = notifications.history(app.DB_PATH, ledger)
    stored = events[0]["payload"]
    for key in ("entry", "stop_loss", "take_profit", "reward_to_risk", "price", "confidence"):
        assert stored[key] == payload[key]


def test_trade_open_keeps_entry_and_targets(ledger):
    payload = {
        "login": "123456",
        "symbol": "EURUSD",
        "direction": "BUY",
        "volume": 0.10,
        "entry": 1.0850,
        "stop_loss": 1.0820,
        "take_profit": 1.0910,
        "reward_to_risk": 2.0,
    }
    with app.tx(True) as c:
        assert notifications.enqueue(c, ledger, "trade.opened", payload,
                                     f"trade-{uuid.uuid4().hex}") == 1
    stored = notifications.history(app.DB_PATH, ledger)[0]["payload"]
    assert stored["entry"] == 1.0850
    assert stored["stop_loss"] == 1.0820
    assert stored["take_profit"] == 1.0910
    assert stored["reward_to_risk"] == 2.0

"""File-bridge command gates mirror HTTP Place/close/tighten (magic scope)."""
import pytest
from fastapi import HTTPException

import app


class Cmd:
    def __init__(self, action, config):
        self.action = action
        self.config = config
        self.request_id = "00000000-0000-4000-8000-000000000001"


def claim(**over):
    base = {
        "positions": [
            {"ticket": "111", "position_id": "111", "managed_by_ea": True,
             "symbol": "EURUSDm", "direction": "BUY", "stop_loss": 1.05, "volume": 0.01},
            {"ticket": "222", "position_id": "222", "managed_by_ea": False,
             "symbol": "EURUSDm", "direction": "BUY", "stop_loss": 1.05, "volume": 0.01},
        ],
        "orders": [{"ticket": "333", "managed_by_ea": True}],
        "symbols": ["EURUSDm", "XAUUSD"],
        "broker_quotes": [{"symbol": "EURUSDm", "bid": 1.10, "ask": 1.1002,
                           "digits": 5, "timestamp_ms": 123456}],
        "risk_percent": 0.5, "max_concurrent_positions": 2,
        "sizing": {"volume_cap": 0.05},
    }
    base.update(over)
    return base


IDENT = {"account_login": "999", "account_server": "FBS-Demo", "account_mode": "DEMO"}


def validate(action, cfg, cl=None):
    return app._validate_file_position_command(
        Cmd(action, {**IDENT, **cfg}), cl or claim(), "999", "FBS-Demo", "DEMO")


def test_place_ok_and_normalized():
    out = validate("PLACE_MARKET_ORDER", {
        "symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
        "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.12,
        "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": 123456})
    assert out["symbol"] == "EURUSDm" and out["expires_at_epoch"] > 0


@pytest.mark.parametrize("cfg", [
    {"symbol": "GBPUSD"},                      # not resolved/configured
    {"risk_percent": 0.9},                     # above EA cap
    {"requested_volume": 5.0},                 # above volume ceiling (lot 5.0 bug class)
    {"stop_loss": 1.11},                       # wrong side
    {"quote_timestamp_ms": 999},               # stale/changed quote
])
def test_place_rejected(cfg):
    good = {"symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
            "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.12,
            "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": 123456}
    with pytest.raises(HTTPException):
        validate("PLACE_MARKET_ORDER", {**good, **cfg})


def test_close_magic_scope():
    assert validate("CLOSE_POSITION_SELECTED", {"tickets": ["111"]})["tickets"] == ["111"]
    with pytest.raises(HTTPException):  # manual position 222
        validate("CLOSE_POSITION_SELECTED", {"tickets": ["222"]})
    with pytest.raises(HTTPException):  # close-all must be exact managed set
        validate("CLOSE_ALL", {"tickets": ["111", "222"], "confirmation": "x"})
    assert validate("CLOSE_ALL", {"tickets": ["111"], "confirmation": "x"})["tickets"] == ["111"]


def test_tighten_magic_scope_and_monotonic():
    good = {"ticket": "111", "position_id": "111", "symbol": "EURUSDm", "direction": "BUY",
            "expected_stop_loss": 1.05, "new_stop_loss": 1.08,
            "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": 123456}
    assert validate("TIGHTEN_POSITION_SL", good)["new_stop_loss"] == 1.08
    with pytest.raises(HTTPException):  # widen
        validate("TIGHTEN_POSITION_SL", {**good, "new_stop_loss": 1.04})
    with pytest.raises(HTTPException):  # manual position
        validate("TIGHTEN_POSITION_SL", {**good, "ticket": "222", "position_id": "222"})


def test_cancel_magic_scope_and_identity():
    assert validate("CANCEL_EA_PENDING", {})["tickets"] == ["333"]
    with pytest.raises(HTTPException):
        app._validate_file_position_command(
            Cmd("CLOSE_POSITION_SELECTED", {**IDENT, "account_login": "888", "tickets": ["111"]}),
            claim(), "999", "FBS-Demo", "DEMO")


def test_demo_test_labelled_exception_gates():
    good = {"symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
            "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.12,
            "expected_bid": 1.10, "expected_ask": 1.1002,
            "quote_timestamp_ms": 123456, "manual_journal": True,
            "demo_test": True}
    out = validate("PLACE_MARKET_ORDER", good)
    assert out["demo_test"] is True and out["test_label"] == "DEMO_TEST"
    with pytest.raises(HTTPException):  # not minimum lot
        validate("PLACE_MARKET_ORDER", {**good, "requested_volume": 0.02})
    with pytest.raises(HTTPException):  # LIVE never
        app._validate_file_position_command(
            Cmd("PLACE_MARKET_ORDER",
                {**IDENT, **good, "account_mode": "LIVE"}),
            claim(), "999", "FBS-Demo", "LIVE")


def test_conveyed_lease_bound_or_zero():
    import time
    p = {"live_authorized_until": time.time() + 600,
         "live_authorized_login": "999", "live_authorized_server": "FBS-Real"}
    assert app._conveyed_live_lease(p, "999", "FBS-Real")["live_authorized_until"] > 0
    assert app._conveyed_live_lease(p, "999", "Other")["live_authorized_until"] == 0

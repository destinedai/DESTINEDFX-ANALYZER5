"""File-bridge command gates mirror HTTP Place/close/tighten (magic scope)."""
import pytest
from fastapi import HTTPException

import app

STAMP = 1767261600000  # Thu 2026-01-01 10:00 UTC (London, weekday)


@pytest.fixture(autouse=True)
def _gate_clock(monkeypatch):
    monkeypatch.setattr(app, "_forex_gate_now", lambda: STAMP / 1000.0)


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
                           "digits": 5, "timestamp_ms": STAMP,
                           "tick_value": 1.0, "tick_size": 0.00001,
                           "contract_size": 100000.0, "min_lot": 0.01,
                           "max_lot": 50.0, "lot_step": 0.01,
                           "stop_level_pts": 0.0, "freeze_level_pts": 0.0,
                           "margin_per_lot": 1000.0}],
        "balance": 10000.0, "equity": 10000.0, "free_margin": 10000.0,
        "leverage": 100.0, "currency": "USD", "connected": True,
        "daily_pnl": 0.0, "news_by_symbol": {"EURUSDm": "CLEAR"},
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
        "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.121,
        "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": STAMP},
        cl=claim(positions=[], orders=[]))
    assert out["symbol"] == "EURUSDm" and out["expires_at_epoch"] > 0
    assert out["forex_gate"]["allowed"] is True


@pytest.mark.parametrize("cfg", [
    {"symbol": "GBPUSD"},                      # not resolved/configured
    {"risk_percent": 0.9},                     # above EA cap
    {"requested_volume": 5.0},                 # above volume ceiling (lot 5.0 bug class)
    {"stop_loss": 1.11},                       # wrong side
    {"quote_timestamp_ms": 999},               # stale/changed quote
])
def test_place_rejected(cfg):
    good = {"symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
            "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.121,
            "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": STAMP}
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
            "expected_bid": 1.10, "expected_ask": 1.1002, "quote_timestamp_ms": STAMP}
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


def test_conveyed_lease_bound_or_zero():
    import time
    p = {"live_authorized_until": time.time() + 600,
         "live_authorized_login": "999", "live_authorized_server": "FBS-Real"}
    assert app._conveyed_live_lease(p, "999", "FBS-Real")["live_authorized_until"] > 0
    assert app._conveyed_live_lease(p, "999", "Other")["live_authorized_until"] == 0


def test_demo_test_labelled_exception_gates():
    good = {"symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
            "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.121,
            "expected_bid": 1.10, "expected_ask": 1.1002,
            "quote_timestamp_ms": STAMP, "manual_journal": True,
            "demo_test": True}
    out = validate("PLACE_MARKET_ORDER", good, cl=claim(positions=[], orders=[]))
    assert out["demo_test"] is True and out["test_label"] == "DEMO_TEST"
    # manual_journal is a carrier flag only: no risk/symbol relaxation.
    with pytest.raises(HTTPException):  # above EA cap despite manual flag
        validate("PLACE_MARKET_ORDER", {**good, "risk_percent": 0.9})
    with pytest.raises(HTTPException):  # not minimum lot
        validate("PLACE_MARKET_ORDER", {**good, "requested_volume": 0.02})
    with pytest.raises(HTTPException):  # wrong label
        validate("PLACE_MARKET_ORDER", {**good, "test_label": "OTHER"})
    with pytest.raises(HTTPException):  # LIVE never
        app._validate_file_position_command(
            Cmd("PLACE_MARKET_ORDER",
                {**IDENT, **good, "account_mode": "LIVE"}),
            claim(), "999", "FBS-Demo", "LIVE")
    # Without the manual carrier the narrow exception still applies.
    out2 = validate("PLACE_MARKET_ORDER",
                    {k: v for k, v in good.items() if k != "manual_journal"},
                    cl=claim(positions=[], orders=[]))
    assert out2["test_label"] == "DEMO_TEST" and "manual_journal" not in out2


def test_route_timeout_15s_only_post_app_commands(monkeypatch):
    import asyncio
    from types import SimpleNamespace
    seen = []

    async def fake_wait_for(coro, timeout=None):
        seen.append(timeout)
        return await coro

    monkeypatch.setattr(app.asyncio, "wait_for", fake_wait_for)

    async def call_next(_request):
        return "ok"

    for method, path in [("POST", "/v1/app/commands"),
                         ("GET", "/v1/app/commands"),
                         ("POST", "/v1/app/other")]:
        req = SimpleNamespace(method=method, url=SimpleNamespace(path=path))
        assert asyncio.run(
            app.render_support_execution_guard(req, call_next)) == "ok"
    assert seen == [15.0, 5.0, 5.0]


def test_closed_deal_is_fill_ack_proof(monkeypatch, tmp_path):
    """Filled-then-closed before the ack poll still acks APPLIED, and a
    pre-existing managed position alone never acks a new order."""
    import contextlib
    import json as _json

    state = {"ack": None, "config": None}
    managed = {"access_type": "MASTER", "revoked": 0, "account_mode": "DEMO",
               "broker_brand": "FBS", "login_enc": b"999", "server_enc": b"FBS-Demo"}

    class Cursor:
        def execute(self, sql, params=()):
            self.sql = sql
            if sql.startswith("INSERT INTO commands"):
                state["config"] = params[3]
            if sql.startswith("UPDATE commands SET ack"):
                state["ack"] = params[0]
            return self

        def fetchone(self):
            if "FROM managed_accounts" in self.sql:
                return managed
            if "request_id=?" in self.sql and state["config"] is None:
                return None
            return {"id": 7, "request_id": Cmd("x", {}).request_id,
                    "action": "PLACE_MARKET_ORDER", "config": state["config"],
                    "ack": state["ack"]}

    @contextlib.contextmanager
    def fake_tx(immediate=False):
        yield Cursor()

    class FakeFernet:
        def decrypt(self, value):
            return value

    base_claim = {**claim(positions=[], orders=[]), "tick_count": 10, "closed_deals": [
        {"position_id": "555", "symbol": "EURUSDm", "direction": "BUY",
         "profit": 1.0}]}
    # Poll 1: only the pre-existing managed position + old deal (no ack).
    # Poll 2: a NEW closed deal for the symbol/side (fill+close proof).
    polls = [
        {**base_claim, "tick_count": 11},
        {**base_claim, "tick_count": 12, "closed_deals": [
            *base_claim["closed_deals"],
            {"position_id": "777", "symbol": "EURUSDm", "direction": "BUY",
             "profit": -0.41}]},
    ]
    calls = {"n": 0}

    def fake_match(_broker, _mode, _login, _server):
        calls["n"] += 1
        if calls["n"] == 1:
            return base_claim, {"command_path": str(tmp_path / "cmd.json")}
        return polls.pop(0), {"command_path": str(tmp_path / "cmd.json")}

    monkeypatch.setattr(app, "tx", fake_tx)
    monkeypatch.setattr(app, "managed_config", lambda: (FakeFernet(), ""))
    monkeypatch.setattr(app, "_file_claim_match", fake_match)
    monkeypatch.setattr(app, "_require_broker_proven", lambda *a, **k: {})
    monkeypatch.setattr(app, "_file_trade_ready", lambda _claim: True)
    monkeypatch.setattr(app.file_bridge, "write_command",
                        lambda _path, _payload: None)
    monkeypatch.setattr(app.time, "sleep", lambda _s: None)

    cmd = Cmd("PLACE_MARKET_ORDER", {**IDENT,
              "symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
              "requested_volume": 0.01, "stop_loss": 1.09,
              "take_profit": 1.121, "expected_bid": 1.10,
              "expected_ask": 1.1002, "quote_timestamp_ms": STAMP,
              "demo_test": True, "test_label": "DEMO_TEST"})
    result = app._file_position_command(cmd, {"id": 1, "live_authorized_until": None,
              "live_authorized_login": None, "live_authorized_server": None})
    assert result["status"] == "acknowledged"
    ack = _json.loads(state["ack"])
    assert ack["outcome"] == "APPLIED"
    assert "FILLED and CLOSED" in ack["message"] and "777" in ack["message"]
    assert _json.loads(state["config"])["test_label"] == "DEMO_TEST"


def test_forex_gate_blocks_missing_data_and_wide_spread():
    good = {"symbol": "EURUSDm", "side": "BUY", "risk_percent": 0.5,
            "requested_volume": 0.01, "stop_loss": 1.09, "take_profit": 1.121,
            "expected_bid": 1.10, "expected_ask": 1.1002,
            "quote_timestamp_ms": STAMP}
    clean = claim(positions=[], orders=[])
    with pytest.raises(HTTPException) as exc:  # no news evidence
        validate("PLACE_MARKET_ORDER", good,
                 cl={**clean, "news_by_symbol": {}})
    assert exc.value.detail["code"] == "FOREX_GATE_BLOCKED"
    with pytest.raises(HTTPException):  # daily lock 1% of 10000
        validate("PLACE_MARKET_ORDER", good, cl={**clean, "daily_pnl": -100.0})
    with pytest.raises(HTTPException):  # correlated open BUY
        validate("PLACE_MARKET_ORDER", good, cl=claim(orders=[]))

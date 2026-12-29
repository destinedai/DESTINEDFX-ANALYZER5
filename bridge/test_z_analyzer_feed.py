from __future__ import annotations

import hashlib
import json
import os
import time

from fastapi.testclient import TestClient

import app as bridge


def _reset_feed():
    with bridge._ANALYZER_FEED_LOCK:
        bridge._ANALYZER_FEED_STATE.update({
            "heartbeat_at_ms": 0,
            "terminal_connected": False,
            "account_identity_sha256": "",
            "symbols": [],
            "broker_quotes": [],
            "broker_candles": [],
        })
        bridge._ANALYZER_MARKET_SELECTION.update({"symbol": "", "timeframe": "M15"})


def test_analyzer_feed_is_independent_of_bot_pairing_and_returns_terminal_prices():
    _reset_feed()
    now_ms = int(time.time() * 1000)
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))

    selected = client.post("/v1/analyzer/market-selection", json={
        "symbol": "XAUUSD.a", "timeframe": "M15",
    })
    assert selected.status_code == 200
    assert selected.json()["accepted"] is True

    pushed = client.post("/v1/analyzer/market-heartbeat", json={
        "terminal_connected": True,
        "account_login": "12345678",
        "account_server": "Broker-Demo",
        "account_mode": "DEMO",
        "symbols": ["XAUUSD.a", "EURUSD", "Volatility 75 Index"],
        "broker_quotes": [
            {"symbol": "XAUUSD.a", "bid": 3800.12, "ask": 3800.42,
             "digits": 2, "timestamp_ms": now_ms},
            {"symbol": "EURUSD", "bid": 1.08501, "ask": 1.08514,
             "digits": 5, "timestamp_ms": now_ms},
        ],
        "broker_candles": [
            {"symbol": "XAUUSD.a", "timeframe": "M15",
             "timestamp_ms": now_ms - 900_000, "open": 3799.0,
             "high": 3801.0, "low": 3798.0, "close": 3800.0,
             "volume": 120.0, "complete": True},
        ],
    })
    assert pushed.status_code == 200, pushed.text
    assert pushed.json()["accepted"] is True

    state = client.get("/v1/analyzer/market-state")
    assert state.status_code == 200
    payload = state.json()
    assert payload["connected"] is True
    assert payload["account_identity_sha256"] == hashlib.sha256(b"12345678|Broker-Demo|DEMO").hexdigest()
    assert "account_login" not in payload and "account_server" not in payload
    assert payload["selected_symbol"] == "XAUUSD.a"
    assert payload["selected_timeframe"] == "M15"
    assert "Volatility 75 Index" in payload["symbols"]
    gold = next(item for item in payload["broker_quotes"] if item["symbol"] == "XAUUSD.a")
    assert gold["bid"] == 3800.12
    assert gold["ask"] == 3800.42
    assert gold["source"] == "MT5_TERMINAL"
    assert payload["broker_candles"][0]["source"] == "MT5_TERMINAL"


def test_analyzer_feed_rejects_a_connected_publisher_without_verified_account_identity():
    _reset_feed()
    now_ms = int(time.time() * 1000)
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    response = client.post("/v1/analyzer/market-heartbeat", json={
        "terminal_connected": True,
        "symbols": ["EURUSD"],
        "broker_quotes": [{"symbol": "EURUSD", "bid": 1.1, "ask": 1.2,
                           "digits": 5, "timestamp_ms": now_ms}],
        "broker_candles": [],
    })
    assert response.status_code == 422


def test_analyzer_feed_rejects_public_market_data_publishers():
    _reset_feed()
    now_ms = int(time.time() * 1000)
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("203.0.113.10", 49152))
    response = client.post("/v1/analyzer/market-heartbeat", json={
        "terminal_connected": True,
        "account_login": "12345678",
        "account_server": "Broker-Demo",
        "account_mode": "DEMO",
        "symbols": ["EURUSD"],
        "broker_quotes": [{"symbol": "EURUSD", "bid": 1.1, "ask": 1.2,
                           "digits": 5, "timestamp_ms": now_ms}],
        "broker_candles": [],
    })
    assert response.status_code == 403
    assert response.json()["detail"]["code"] == "ANALYZER_FEED_LOCAL_PUBLISHER_ONLY"


def test_analyzer_feed_expires_after_terminal_stops_heartbeating():
    _reset_feed()
    with bridge._ANALYZER_FEED_LOCK:
        bridge._ANALYZER_FEED_STATE.update({
            "heartbeat_at_ms": int(time.time() * 1000) - 20_000,
            "terminal_connected": True,
        "account_login": "12345678",
        "account_server": "Broker-Demo",
        "account_mode": "DEMO",
            "symbols": ["EURUSD"],
            "broker_quotes": [{"symbol": "EURUSD", "bid": 1.1, "ask": 1.2,
                               "digits": 5, "timestamp_ms": int(time.time() * 1000)}],
            "broker_candles": [],
        })
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    payload = client.get("/v1/analyzer/market-state").json()
    assert payload["connected"] is False
    assert payload["symbols"] == []
    assert payload["broker_quotes"] == []
    assert payload["error_message"] == "MT5 not connected"



def test_local_analyzer_publisher_uses_host_scope_not_bot_or_cloudflare_pairing(monkeypatch):
    _reset_feed()
    monkeypatch.setattr(
        bridge, "cloudflare_access_settings",
        lambda: ("https://destinedfx.cloudflareaccess.com", "analyzer-audience"),
    )
    monkeypatch.setattr(bridge, "PUBLIC_EXPOSURE", True)
    monkeypatch.setattr(bridge, "EXPECTED_PUBLIC_HOST", "bridge.destinedfx.example")
    local = TestClient(bridge.app, base_url="http://127.0.0.1:8000",
                       client=("127.0.0.1", 49152))
    now_ms = int(time.time() * 1000)
    response = local.post("/v1/analyzer/market-heartbeat", json={
        "terminal_connected": True,
        "account_login": "12345678",
        "account_server": "Broker-Demo",
        "account_mode": "DEMO",
        "symbols": ["EURUSD"],
        "broker_quotes": [{"symbol": "EURUSD", "bid": 1.1, "ask": 1.1002,
                           "digits": 5, "timestamp_ms": now_ms}],
        "broker_candles": [],
    })
    assert response.status_code == 200, response.text

    remote = TestClient(bridge.app, base_url="https://bridge.destinedfx.example",
                        client=("203.0.113.20", 49152))
    blocked = remote.get("/v1/analyzer/market-state")
    assert blocked.status_code == 401
    assert blocked.json()["detail"]["code"] == "ACCESS_ASSERTION_REQUIRED"


def test_analyzer_feed_reads_the_ea_local_file_when_webrequest_is_blocked(tmp_path, monkeypatch):
    _reset_feed()
    now_ms = int(time.time() * 1000)
    payload = {
        "terminal_connected": True,
        "account_login": "492018695",
        "account_server": "Exness-MT5Trial9",
        "account_mode": "DEMO",
        "symbols": ["EURUSDm", "GBPUSDm", "XAUUSDm"],
        "broker_quotes": [
            {"symbol": "EURUSDm", "bid": 1.08501, "ask": 1.08514,
             "digits": 5, "timestamp_ms": now_ms},
        ],
        "broker_candles": [
            {"symbol": "EURUSDm", "timeframe": "M15", "timestamp_ms": now_ms - 900_000,
             "open": 1.0850, "high": 1.0860, "low": 1.0840, "close": 1.0855,
             "volume": 120.0, "complete": True},
            {"symbol": "GBPUSDm", "timeframe": "M15", "timestamp_ms": now_ms - 900_000,
             "open": 1.2700, "high": 1.2720, "low": 1.2690, "close": 1.2710,
             "volume": 100.0, "complete": True},
            {"symbol": "XAUUSDm", "timeframe": "M15", "timestamp_ms": now_ms - 900_000,
             "open": 3800.0, "high": 3802.0, "low": 3798.0, "close": 3801.0,
             "volume": 80.0, "complete": True},
        ],
    }
    feed = tmp_path / "destinedfx_analyzer_feed.json"
    feed.write_text(json.dumps(payload), encoding="utf-8")
    os.utime(feed, None)
    monkeypatch.setenv("DESTINEDFX_ANALYZER_FEED_FILE", str(feed))
    monkeypatch.setenv("WINEPREFIX", "")

    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    state = client.get("/v1/analyzer/market-state").json()
    assert state["connected"] is True, state
    assert state["error_message"] == ""
    counts = {}
    for candle in state["broker_candles"]:
        counts[(candle["symbol"], candle["timeframe"])] = counts.get((candle["symbol"], candle["timeframe"]), 0) + 1
    assert counts[("EURUSDm", "M15")] == 1
    assert counts[("GBPUSDm", "M15")] == 1
    assert counts[("XAUUSDm", "M15")] == 1


def test_analyzer_feed_accepts_more_than_one_thousand_candles():
    _reset_feed()
    now_ms = int(time.time() * 1000)
    candles = []
    for index in range(1200):
        candles.append({
            "symbol": "EURUSDm", "timeframe": "M1",
            "timestamp_ms": now_ms - (index + 1) * 60_000,
            "open": 1.0850, "high": 1.0860, "low": 1.0840, "close": 1.0855,
            "volume": 10.0, "complete": True,
        })
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    response = client.post("/v1/analyzer/market-heartbeat", json={
        "terminal_connected": True,
        "account_login": "492018695",
        "account_server": "Exness-MT5Trial9",
        "account_mode": "DEMO",
        "symbols": ["EURUSDm"],
        "broker_quotes": [],
        "broker_candles": candles,
    })
    assert response.status_code == 200, response.text
    assert response.json()["candle_count"] == 1200

def test_analyzer_feed_discovers_the_wine_terminal_file(tmp_path, monkeypatch):
    _reset_feed()
    now_ms = int(time.time() * 1000)
    payload = {
        "terminal_connected": True,
        "account_login": "492018695",
        "account_server": "Exness-MT5Trial9",
        "account_mode": "DEMO",
        "symbols": ["EURUSDm"],
        "broker_quotes": [],
        "broker_candles": [
            {"symbol": "EURUSDm", "timeframe": "M15", "timestamp_ms": now_ms - 900_000,
             "open": 1.0850, "high": 1.0860, "low": 1.0840, "close": 1.0855,
             "volume": 120.0, "complete": True},
        ],
    }
    prefix = tmp_path / "wine"
    feed = prefix / "drive_c" / "Program Files" / "Exness MT5" / "MQL5" / "Files" / "destinedfx_analyzer_feed.json"
    feed.parent.mkdir(parents=True)
    feed.write_text(json.dumps(payload), encoding="utf-8")
    os.utime(feed, None)
    monkeypatch.delenv("DESTINEDFX_ANALYZER_FEED_FILE", raising=False)
    monkeypatch.setenv("WINEPREFIX", str(prefix))

    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    state = client.get("/v1/analyzer/market-state").json()
    assert state["connected"] is True, state
    assert [(c["symbol"], c["timeframe"]) for c in state["broker_candles"]] == [("EURUSDm", "M15")]



def test_market_state_falls_back_to_trader_ea_claim_without_analyzer_feed_ea(tmp_path, monkeypatch):
    """Live-terminal regression: only DestinedFXTraderEA attaches via MT5
    StartUp, so destinedfx_analyzer_feed.json never exists while the claim
    carries fresh quotes/candles. Market-state must serve the validated
    claim instead of disconnected/empty."""
    _reset_feed()
    now_ms = int(time.time() * 1000)
    candles = []
    for symbol in ("XAUUSD", "EURUSD", "US SP 500"):
        for index in range(80):
            candles.append({
                "symbol": symbol, "timeframe": "M5",
                "timestamp_ms": now_ms - (index + 1) * 300_000,
                "open": 100.0, "high": 101.0, "low": 99.0, "close": 100.5,
                "volume": 10.0, "complete": True,
            })
    claim = {
        "login": 12345678, "server": "Deriv-Demo", "mode": "DEMO",
        "broker": "DERIV", "balance": 99999.8, "equity": 99999.8,
        "ts": now_ms // 1000, "connected": True, "ea_state": "STOPPED",
        "scan_only": True, "symbols": ["XAUUSD", "EURUSD", "US SP 500"],
        "broker_quotes": [
            {"symbol": "XAUUSD", "bid": 3611.69, "ask": 3611.85,
             "digits": 2, "timestamp_ms": now_ms,
             # EA forex-gate spec fields must not break the feed.
             "tick_value": 1.0, "tick_size": 0.01, "contract_size": 100.0,
             "min_lot": 0.01, "max_lot": 50.0, "lot_step": 0.01,
             "stop_level_pts": 20, "freeze_level_pts": 3,
             "margin_per_lot": 361.0, "unexpected_future_field": 1},
            {"symbol": "EURUSD", "bid": 1.06657, "ask": 1.06666,
             "digits": 5, "timestamp_ms": now_ms},
        ],
        "broker_candles": candles, "positions": [], "orders": [],
    }
    claim_path = tmp_path / "destinedfx_claim.json"
    claim_path.write_text(json.dumps(claim), encoding="utf-8")
    profile_path = tmp_path / "ea_file_bridge.json"
    profile_path.write_text(json.dumps({"profiles": [{
        "broker": "DERIV", "mode": "DEMO", "login": "12345678",
        "server": "Deriv-Demo", "claim_path": str(claim_path),
        "command_path": str(tmp_path / "destinedfx_command.json"),
    }]}), encoding="utf-8")
    monkeypatch.setenv("DESTINEDFX_FILE_BRIDGE_PROFILE", str(profile_path))
    monkeypatch.delenv("DESTINEDFX_ANALYZER_FEED_FILE", raising=False)
    monkeypatch.setenv("WINEPREFIX", str(tmp_path / "no-wine"))

    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    payload = client.get("/v1/analyzer/market-state").json()
    assert payload["connected"] is True, payload
    assert payload["heartbeat_fresh"] is True
    assert payload["error_message"] == ""
    assert payload["account_identity_sha256"] == hashlib.sha256(
        b"12345678|Deriv-Demo|DEMO").hexdigest()
    assert "12345678" not in json.dumps(payload)
    gold = next(q for q in payload["broker_quotes"] if q["symbol"] == "XAUUSD")
    assert gold["bid"] == 3611.69 and gold["ask"] == 3611.85
    assert len(payload["broker_candles"]) == 240
    assert {c["symbol"] for c in payload["broker_candles"]} == {
        "XAUUSD", "EURUSD", "US SP 500"}


def test_market_state_claim_fallback_rejects_stale_claim(tmp_path, monkeypatch):
    _reset_feed()
    now_ms = int(time.time() * 1000)
    claim = {
        "login": 12345678, "server": "Deriv-Demo", "mode": "DEMO",
        "broker": "DERIV", "balance": 100.0, "equity": 100.0,
        "ts": now_ms // 1000 - 3600, "connected": True,
        "symbols": ["EURUSD"],
        "broker_quotes": [{"symbol": "EURUSD", "bid": 1.1, "ask": 1.1002,
                           "digits": 5, "timestamp_ms": now_ms}],
        "broker_candles": [], "positions": [], "orders": [],
    }
    claim_path = tmp_path / "destinedfx_claim.json"
    claim_path.write_text(json.dumps(claim), encoding="utf-8")
    profile_path = tmp_path / "ea_file_bridge.json"
    profile_path.write_text(json.dumps({"profiles": [{
        "broker": "DERIV", "mode": "DEMO", "login": "12345678",
        "server": "Deriv-Demo", "claim_path": str(claim_path),
        "command_path": str(tmp_path / "cmd.json"),
    }]}), encoding="utf-8")
    monkeypatch.setenv("DESTINEDFX_FILE_BRIDGE_PROFILE", str(profile_path))
    monkeypatch.delenv("DESTINEDFX_ANALYZER_FEED_FILE", raising=False)
    monkeypatch.setenv("WINEPREFIX", str(tmp_path / "no-wine"))
    client = TestClient(bridge.app, base_url="https://bridge.test",
                        client=("127.0.0.1", 49152))
    payload = client.get("/v1/analyzer/market-state").json()
    assert payload["connected"] is False
    assert payload["broker_quotes"] == []

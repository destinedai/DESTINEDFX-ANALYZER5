import json
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

import file_bridge

HOST_TOKEN = "test-host-token-0123456789abcdef"


def write_profile(tmp_path, broker="DERIV", mode="DEMO", login="202946319", server="Deriv-Demo"):
    claim = tmp_path / "destinedfx_claim.json"
    command = tmp_path / "destinedfx_command.json"
    profile = tmp_path / "ea_file_bridge.json"
    profile.write_text(json.dumps({
        "broker": broker,
        "mode": mode,
        "login": login,
        "server": server,
        "claim_path": str(claim),
        "command_path": str(command),
    }), encoding="utf-8")
    return profile, claim, command


def write_claim(claim, **overrides):
    payload = {
        "login": 202946319,
        "server": "Deriv-Demo",
        "mode": "DEMO",
        "broker": "DERIV",
        "symbol": "EURUSD",
        "period": "M15",
        "balance": 1000.0,
        "equity": 1001.0,
        "ts": int(time.time()),
        "actual_mode": "LIVE",
    }
    payload.update(overrides)
    claim.write_text(json.dumps(payload), encoding="utf-8")


@pytest.mark.parametrize("broker,login,server", [
    ("DERIV", "202946319", "Deriv-Demo"),
    ("FBS", "12345678", "FBS-Demo"),
    ("EXNESS", "87654321", "Exness-Demo"),
    ("ICMARKETS", "55555555", "ICMarketsSC-Demo"),
])
@pytest.mark.parametrize("mode", ["DEMO", "LIVE"])
def test_fresh_file_claim_is_connected(tmp_path, broker, login, server, mode):
    profile_path, claim, _ = write_profile(tmp_path, broker, mode, login, server)
    write_claim(claim, login=int(login), server=server, mode=mode, broker=broker)
    state = file_bridge.state_for_profile(profile_path, f"{broker}_{mode}")
    assert state["connected"] is True
    assert state["ea_state"] == "ONLINE"
    assert state["login"] == login
    assert state["server"] == server
    assert state["account_mode"] == mode
    assert state["broker"] == broker
    assert state["via"] == "file"
    assert state["last_error"] == ""


def test_fresh_claim_exposes_tick_and_account_gate_fields(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, connected=True, terminal_trade_allowed=True,
                mql_trade_allowed=True, account_trade_allowed=False,
                account_trade_expert=False, trading_enabled=True,
                trade_allowed=False, mode_match=True, actual_mode="DEMO",
                claim_ts=1700000000, claim_ts_gmt=1700000000, tick_count=42)
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["connected"] is True
    assert state["claim_ts"] == 1700000000
    assert state["claim_ts_gmt"] == 1700000000
    assert state["tick_count"] == 42
    assert state["account_trade_allowed"] is False
    assert state["account_trade_expert"] is False
    assert state["terminal_trade_allowed"] is True
    assert state["mql_trade_allowed"] is True
    assert state["trade_allowed"] is False


def test_fresh_claim_with_connected_false_is_not_connected(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, connected=False, trading_enabled=True, trade_allowed=True,
                account_trade_allowed=True, account_trade_expert=True,
                tick_count=1, claim_ts=1700000000)
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["connected"] is False
    assert state["ea_state"] == "DEGRADED"
    assert state["trade_allowed"] is False


def test_missing_trade_flags_are_not_trusted(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim)
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["trading_enabled"] is False
    assert state["trade_allowed"] is False


def test_trade_enabled_claim_is_reported(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, trading_enabled=True, trade_allowed=True,
                terminal_trade_allowed=True, mql_trade_allowed=True,
                account_trade_allowed=True, account_trade_expert=True)
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["trading_enabled"] is True
    assert state["trade_allowed"] is True


def test_stopped_bot_with_permission_is_trade_allowed(tmp_path):
    # Regression 1.0.78: EA reported trade_allowed=false while STOPPED
    # (trading_enabled=false), so the app START gate blocked itself with
    # "Broker or terminal trade permission is unavailable."
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, connected=True, trading_enabled=False, trade_allowed=False,
                ea_state="STOPPED", terminal_trade_allowed=True,
                mql_trade_allowed=True, account_trade_allowed=True,
                account_trade_expert=True,
                broker_quotes=[{"symbol": "EURUSD", "bid": 1.1, "ask": 1.1002,
                                "digits": 5, "timestamp_ms": 1}])
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["trading_enabled"] is False
    assert state["trade_allowed"] is True
    assert state["broker_quotes"][0]["symbol"] == "EURUSD"


def test_file_claim_mismatch_is_rejected(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, mode="LIVE")
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["connected"] is False
    assert state["ea_state"] == "OFFLINE"
    assert "claim failed via=file expected=" in state["last_error"]
    assert "actual=login=202946319 server=Deriv-Demo mode=LIVE broker=DERIV" in state["last_error"]


def test_stale_file_claim_is_rejected(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, ts=int(time.time()) - 16)
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["connected"] is False
    assert "claim file stale" in state["last_error"]


def test_host_state_returns_file_claim(monkeypatch, tmp_path):
    import app

    monkeypatch.setenv("WORKER_BOOTSTRAP_TOKEN", HOST_TOKEN)
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim)
    monkeypatch.setattr(app, "_FILE_BRIDGE_PROFILE_PATH", str(profile_path))
    app._file_bridge_tick()
    client = TestClient(app.app, base_url="https://testserver", client=("127.0.0.1", 50000))
    response = client.get(
        "/v1/host/state?profile=DERIV_DEMO",
        headers={"X-DestinedFX-Host-Token": HOST_TOKEN},
    )
    assert response.status_code == 200
    body = response.json()
    assert body["connected"] is True
    assert body["ea_state"] == "ONLINE"
    assert body["login"] == "202946319"
    assert body["server"] == "Deriv-Demo"
    assert body["account_mode"] == "DEMO"
    assert body["broker"] == "DERIV"
    assert body["via"] == "file"


def test_host_state_returns_file_mismatch(monkeypatch, tmp_path):
    import app

    monkeypatch.setenv("WORKER_BOOTSTRAP_TOKEN", HOST_TOKEN)
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, mode="LIVE")
    monkeypatch.setattr(app, "_FILE_BRIDGE_PROFILE_PATH", str(profile_path))
    app._file_bridge_tick()
    client = TestClient(app.app, base_url="https://testserver", client=("127.0.0.1", 50000))
    response = client.get(
        "/v1/host/state?profile=DERIV_DEMO",
        headers={"X-DestinedFX-Host-Token": HOST_TOKEN},
    )
    assert response.status_code == 200
    body = response.json()
    assert body["connected"] is False
    assert body["ea_state"] == "OFFLINE"
    assert "claim failed via=file expected=" in body["last_error"]


def test_host_state_accepts_icmarkets(monkeypatch, tmp_path):
    import app

    monkeypatch.setenv("WORKER_BOOTSTRAP_TOKEN", HOST_TOKEN)
    profile_path, claim, _ = write_profile(tmp_path, "ICMARKETS", "DEMO", "55555555", "ICMarketsSC-Demo")
    write_claim(claim, login=55555555, server="ICMarketsSC-Demo", broker="ICMARKETS")
    monkeypatch.setattr(app, "_FILE_BRIDGE_PROFILE_PATH", str(profile_path))
    app._file_bridge_tick()
    client = TestClient(app.app, base_url="https://testserver", client=("127.0.0.1", 50000))
    response = client.get(
        "/v1/host/state?profile=ICMARKETS_DEMO",
        headers={"X-DestinedFX-Host-Token": HOST_TOKEN},
    )
    assert response.status_code == 200
    body = response.json()
    assert body["connected"] is True
    assert body["broker"] == "ICMARKETS"
    assert body["login"] == "55555555"


def test_ea_command_writes_command_file(monkeypatch, tmp_path):
    import app

    monkeypatch.setenv("WORKER_BOOTSTRAP_TOKEN", HOST_TOKEN)
    profile_path, _, command_path = write_profile(tmp_path)
    monkeypatch.setattr(app, "_FILE_BRIDGE_PROFILE_PATH", str(profile_path))
    client = TestClient(app.app, base_url="https://testserver", client=("127.0.0.1", 50000))
    response = client.post(
        "/v1/host/ea-command",
        headers={"X-DestinedFX-Host-Token": HOST_TOKEN},
        json={"profile": "DERIV_DEMO", "command": {"action": "PAUSE"}},
    )
    assert response.status_code == 200
    assert response.json()["accepted"] is True
    written = json.loads(command_path.read_text(encoding="utf-8"))
    assert written["action"] == "PAUSE"
    assert written["issued_at"] > 0 and written["request_id"]
    # Opening/destructive actions must not bypass the gated app route.
    blocked = client.post(
        "/v1/host/ea-command",
        headers={"X-DestinedFX-Host-Token": HOST_TOKEN},
        json={"profile": "DERIV_DEMO", "command": {"action": "PLACE_MARKET_ORDER", "config": {}}},
    )
    assert blocked.status_code == 422


def test_claim_exposes_ea_state_positions_and_deals(tmp_path):
    profile_path, claim, _ = write_profile(tmp_path)
    write_claim(claim, connected=True, ea_state="RUNNING", margin=12.5,
                free_margin=987.5, margin_level=8000.0, leverage=100, sizing={"calculated_lot":0.03,"risk_budget":250.0}, last_error="",
                positions=[{"ticket": "111", "symbol": "EURUSD", "direction": "BUY", "volume": 0.01}],
                closed_deals=[{"ticket": "99", "symbol": "GBPUSD", "profit": 3.25}])
    state = file_bridge.state_for_profile(profile_path, "DERIV_DEMO")
    assert state["ea_state"] == "RUNNING"
    assert state["open_positions"] == 1
    assert state["positions"][0]["ticket"] == "111"
    assert state["closed_deals"][0]["profit"] == 3.25
    assert state["margin"] == 12.5
    assert state["free_margin"] == 987.5
    assert state["margin_level"] == 8000.0
    assert state["leverage"] == 100
    assert state["sizing"]["calculated_lot"] == 0.03
    assert isinstance(state["sizing"], dict)

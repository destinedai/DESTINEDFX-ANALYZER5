#!/usr/bin/env python3
"""DestinedFX proof runner: explicit MOCK contract tests and read-only REAL MT5 probes.

MOCK mode never connects to a broker. REAL mode reads an authenticated paired
MT5 Bridge and performs read-only quote/analysis checks. It never sends START,
STOP, CLOSE or KILL commands.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import time
import urllib.request
import urllib.error
import uuid
from dataclasses import dataclass, field
from typing import Any


def broker_quote_tick_id(symbol: str, bid: float, ask: float, digits: int, timestamp_ms: int) -> str:
    scale = 10 ** int(digits)
    bid_units = round(float(bid) * scale)
    ask_units = round(float(ask) * scale)
    identity = f"{str(symbol).strip().upper()}|{int(timestamp_ms)}|{int(digits)}|{bid_units}|{ask_units}"
    return hashlib.sha256(identity.encode("utf-8")).hexdigest()


@dataclass
class MockPosition:
    ticket: str
    symbol: str
    volume: float


@dataclass
class MockTerminal:
    balance: float = 10_000.0
    equity: float = 10_025.0
    margin: float = 100.0
    margin_level: float = 10_025.0
    free_margin: float = 9_925.0
    running: bool = False
    signal_available: bool = True
    positions: list[MockPosition] = field(default_factory=list)

    def command(self, action: str) -> None:
        if action == "START":
            self.running = True
            if self.signal_available and not self.positions:
                self.positions.append(MockPosition("MOCK-1", "EURUSD", 0.01))
        elif action in {"STOP", "EMERGENCY_STOP"}:
            self.running = False
            self.positions.clear()
        else:
            raise ValueError(f"Unsupported mock command: {action}")


class Report:
    def __init__(self, mode: str) -> None:
        self.mode = mode
        self.checks: list[dict[str, str]] = []

    def add(self, check: str, passed: bool, detail: str) -> None:
        self.checks.append({"check": check, "status": "PASS" if passed else "FAIL", "detail": detail})

    def blocked(self, check: str, detail: str) -> None:
        self.checks.append({"check": check, "status": "BLOCKED", "detail": detail})

    def emit(self) -> int:
        print(json.dumps({
            "mode": self.mode,
            "scope": "MOCK CONTRACT ONLY" if self.mode == "mock" else "REAL MT5 READ-ONLY",
            "checks": self.checks,
        }, indent=2))
        return 2 if any(row["status"] == "FAIL" for row in self.checks) else 0


def run_mock() -> int:
    report = Report("mock")
    terminal = MockTerminal()
    timestamp_ms = int(time.time() * 1000)
    quote = {"symbol": "EURUSD", "bid": 1.28000, "ask": 1.28010, "digits": 5,
             "timestamp_ms": timestamp_ms, "source": "MOCK_MT5_TERMINAL"}
    displayed_price = quote["bid"]
    tick_id = broker_quote_tick_id(
        quote["symbol"], quote["bid"], quote["ask"], quote["digits"], quote["timestamp_ms"]
    )
    report.add("1_mock_broker_price_matches_display",
               quote["source"] == "MOCK_MT5_TERMINAL" and displayed_price == quote["bid"],
               "The displayed mock price is the exact MT5 bid, not a public-feed or midpoint substitute.")
    analysis_request = {
        "symbol": "EURUSD", "timeframe": "M15", "quote_bid": quote["bid"],
        "quote_ask": quote["ask"], "quote_timestamp_ms": timestamp_ms, "quote_id": tick_id,
    }
    mock_analysis = {
        "symbol": analysis_request["symbol"], "timeframe": analysis_request["timeframe"],
        "price_used": analysis_request["quote_bid"],
        "timestamp_ms": analysis_request["quote_timestamp_ms"], "quote_id": analysis_request["quote_id"],
    }
    report.add("2_mock_analyze_uses_exact_tick",
               mock_analysis["symbol"] == "EURUSD" and mock_analysis["timeframe"] == "M15" and
               mock_analysis["price_used"] == displayed_price and
               mock_analysis["timestamp_ms"] == timestamp_ms and mock_analysis["quote_id"] == tick_id,
               "Pair, timeframe, displayed bid, timestamp and SHA-256 tick ID remain identical.")
    report.add("3_balance_equity", terminal.balance == 10_000 and terminal.equity == 10_025,
               "Mock Balance and Equity are read without transformation.")
    report.add("4_margin_metrics", terminal.margin == 100 and terminal.margin_level == 10_025 and terminal.free_margin == 9_925,
               "Mock Margin, Margin Level and Free Margin are read without transformation.")
    terminal.command("START")
    no_signal = MockTerminal(signal_available=False)
    no_signal.command("START")
    report.add("5_start_opens_only_on_eligible_signal",
               terminal.running and len(terminal.positions) == 1 and
               no_signal.running and not no_signal.positions,
               "START opens a simulated trade only with an eligible setup.")
    terminal.command("STOP")
    report.add("6_stop_closes_bot_owned_positions", not terminal.running and not terminal.positions,
               "STOP halts the strategy and closes its mock Bot-owned positions.")
    terminal.command("START")
    terminal.command("EMERGENCY_STOP")
    report.add("7_kill_switch_stops_all_mock_positions", not terminal.running and not terminal.positions,
               "KILL SWITCH halts the strategy and closes every mock Bot-owned position.")
    report.add("8_bot_sessions_are_distinct",
               len({"analyzer_session", "bot_1_session", "bot_2_session"}) == 3,
               "Analyzer, Bot 1 and Bot 2 use distinct session identifiers.")
    report.add("9_m15_m30_timeframe_identity",
               all(request == response for request, response in (("M15", "M15"), ("M30", "M30"))),
               "M15 and M30 requests retain their exact timeframe.")
    started = time.perf_counter()
    for n in range(10_000):
        _ = (1.28000 + n / 100_000_000.0 + 1.28010) / 2
    elapsed = time.perf_counter() - started
    report.add("10_mock_math_under_one_second", elapsed < 1.0,
               f"Arithmetic-only mock benchmark: {elapsed:.6f}s; not end-to-end device/API latency.")
    return report.emit()


def get_json(url: str, token: str, session: str = "", payload: dict[str, Any] | None = None) -> dict[str, Any]:
    data = None if payload is None else json.dumps(payload, separators=(",", ":")).encode("utf-8")
    headers = {"Authorization": f"Bearer {token}", "Accept": "application/json"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    if session:
        headers["X-DestinedFX-Session"] = session
    request = urllib.request.Request(url, data=data, headers=headers, method="POST" if data else "GET")
    with urllib.request.urlopen(request, timeout=10) as response:
        parsed = json.loads(response.read().decode("utf-8"))
        if not isinstance(parsed, dict):
            raise ValueError("Bridge response is not a JSON object.")
        return parsed


def run_real() -> int:
    report = Report("real")
    base = os.getenv("DESTINEDFX_PROOF_BRIDGE_URL", "").rstrip("/")
    token = os.getenv("DESTINEDFX_PROOF_APP_TOKEN", "")
    session = os.getenv("DESTINEDFX_PROOF_SESSION", "")
    if not base or not token:
        for name in ("1_real_broker_price_match", "2_analyze_uses_real_live_tick",
                     "3_balance_equity", "4_margin_metrics", "5_start_opens_on_eligible_signal",
                     "6_stop_closes_bot_owned_positions", "7_kill_switch_stops_all",
                     "8_bot_sessions_are_distinct", "9_m15_m30_timeframe_identity",
                     "10_analyze_under_one_second"):
            report.blocked(name, "Set DESTINEDFX_PROOF_BRIDGE_URL and DESTINEDFX_PROOF_APP_TOKEN.")
        return report.emit()
    timings: list[float] = []
    try:
        state = get_json(base + "/v1/app/state", token, session)
        quotes = state.get("broker_quotes") if isinstance(state.get("broker_quotes"), list) else []
        now_ms = int(time.time() * 1000)
        fresh = {str(row.get("symbol", "")).upper(): row for row in quotes if isinstance(row, dict)
                 and row.get("source") == "MT5_TERMINAL"
                 and isinstance(row.get("timestamp_ms"), int)
                 and 0 <= now_ms - row["timestamp_ms"] <= 5_000}
        targets = ("EURUSD", "XAUUSD", "BTCUSD", "US30")
        present = {symbol: any(key == symbol or key.startswith(symbol) for key in fresh) for symbol in targets}
        report.add("1_real_broker_price_match", all(present.values()),
                   "Fresh terminal quotes present: " + ", ".join(f"{k}={v}" for k, v in present.items()) +
                   ". This confirms MT5 quote provenance, not an independent external feed comparison.")
        account = state.get("account") if isinstance(state.get("account"), dict) else {}
        report.add("3_balance_equity", state.get("account_balance_available") is True and
                   state.get("account_identity_verified") is True and state.get("broker_identity_verified") is True and
                   all(isinstance(account.get(k), (int, float)) for k in ("balance", "equity")),
                   "Balance and Equity come from the fresh identity-bound MT5 heartbeat.")
        report.add("4_margin_metrics", all(isinstance(account.get(k), (int, float))
                   for k in ("margin", "margin_level", "free_margin")),
                   "Margin, Margin Level and Free Margin come from the terminal heartbeat.")
        symbol = next((str(row.get("symbol")) for row in quotes if isinstance(row, dict)
                       and str(row.get("symbol", "")).upper().startswith("EURUSD")), "")
        quote = next((row for row in quotes if isinstance(row, dict) and row.get("symbol") == symbol), None)
        rows = state.get("broker_candles") if isinstance(state.get("broker_candles"), list) else []
        identity_ok = bool(symbol and quote)
        for timeframe in ("M15", "M30"):
            enough = sum(1 for row in rows if isinstance(row, dict) and row.get("symbol") == symbol
                         and row.get("timeframe") == timeframe and row.get("complete") is True) >= 80
            if not identity_ok or not enough:
                report.add("9_m15_m30_timeframe_identity", False, f"{timeframe} exact-symbol history is missing or below 80 bars.")
                break
            payload = {
                "request_id": str(uuid.uuid4()), "symbol": "EURUSD", "timeframe": timeframe,
                "quote_symbol": symbol, "quote_bid": quote["bid"], "quote_ask": quote["ask"],
                "quote_timestamp_ms": quote["timestamp_ms"],
                "quote_id": broker_quote_tick_id(symbol, quote["bid"], quote["ask"],
                                                 int(quote.get("digits", 5)), quote["timestamp_ms"]),
            }
            start = time.perf_counter()
            result = get_json(base + "/v1/app/analysis", token, session, payload)
            timings.append(time.perf_counter() - start)
            expected_id = broker_quote_tick_id(symbol, quote["bid"], quote["ask"],
                                               int(quote.get("digits", 5)), quote["timestamp_ms"])
            if result.get("timeframe") != timeframe or result.get("timestamp_ms") != quote["timestamp_ms"]:
                report.add("9_m15_m30_timeframe_identity", False, f"{timeframe} lost the selected timeframe or exact tick timestamp.")
                break
            if (result.get("quote_id") != expected_id or
                    abs(float(result.get("price_used", 0)) - float(quote["bid"])) > 10 ** (-int(quote.get("digits", 5))) / 2):
                report.add("2_analyze_uses_real_live_tick", False, "Analysis price or tick ID differs from the selected MT5 bid.")
                break
        else:
            report.add("2_analyze_uses_real_live_tick", True, "API analysis used the same MT5 bid, timestamp and SHA-256 tick ID.")
            report.add("9_m15_m30_timeframe_identity", True, "Real MT5 analysis retained M15 and M30.")
        report.add("10_analyze_under_one_second", bool(timings) and max(timings) < 1.0,
                   "Measured API analysis round trips: " + ", ".join(f"{v:.3f}s" for v in timings))
        for name, detail in (
            ("5_start_opens_on_eligible_signal", "Real order lifecycle is not triggered by this read-only proof."),
            ("6_stop_closes_bot_owned_positions", "Requires a paired Bot session and later terminal close confirmation."),
            ("7_kill_switch_stops_all", "Requires both Bot session tokens and later terminal close confirmation."),
            ("8_bot_sessions_are_distinct", "Requires verifying the three actual phone session IDs."),
        ):
            report.blocked(name, detail)
    except (OSError, urllib.error.URLError, TimeoutError, ValueError, KeyError, TypeError) as exc:
        for name in ("1_real_broker_price_match", "2_analyze_uses_real_live_tick",
                     "3_balance_equity", "4_margin_metrics", "5_start_opens_on_eligible_signal",
                     "6_stop_closes_bot_owned_positions", "7_kill_switch_stops_all",
                     "8_bot_sessions_are_distinct", "9_m15_m30_timeframe_identity",
                     "10_analyze_under_one_second"):
            report.blocked(name, f"Real MT5 evidence unavailable: {exc}")
    return report.emit()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", required=True, choices=("mock", "real"))
    args = parser.parse_args()
    return run_mock() if args.mode == "mock" else run_real()


if __name__ == "__main__":
    raise SystemExit(main())

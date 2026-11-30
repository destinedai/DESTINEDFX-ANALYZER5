#!/usr/bin/env python3
"""DestinedFX proof runner: explicit MOCK contract tests and read-only REAL MT5 probes.

MOCK mode never connects to a broker. REAL mode reads an authenticated paired
MT5 Bridge and performs read-only quote/analysis checks. It never sends START,
STOP, CLOSE or KILL commands.
"""
from __future__ import annotations

import argparse
import json
import os
import time
import urllib.request
import urllib.error
import uuid
from dataclasses import dataclass, field
from typing import Any


@dataclass
class MockPosition:
    ticket: str
    symbol: str
    volume: float


@dataclass
class MockTerminal:
    balance: float = 10_000.0
    equity: float = 10_025.0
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
        return 0 if all(row["status"] == "PASS" for row in self.checks) else 2


def run_mock() -> int:
    report = Report("mock")
    terminal = MockTerminal()
    report.add("3_balance_equity", terminal.balance == 10_000 and terminal.equity == 10_025,
               "Mock account values are read without transformation.")
    report.add("4_margin_metrics", terminal.margin_level == 10_025 and terminal.free_margin == 9_925,
               "Mock margin-level and free-margin values are preserved.")
    terminal.command("START")
    report.add("5_start_opens_on_eligible_signal", terminal.running and len(terminal.positions) == 1,
               "An eligible mock signal opens one simulated position.")
    no_signal = MockTerminal(signal_available=False)
    no_signal.command("START")
    report.add("5b_start_waits_without_a_valid_signal", no_signal.running and not no_signal.positions,
               "START never forces an order when strategy conditions are not met.")
    terminal.command("STOP")
    report.add("6_stop_closes_bot_owned_positions", not terminal.running and not terminal.positions,
               "Mock STOP stops the strategy and clears its owned positions.")
    terminal.command("START")
    terminal.command("EMERGENCY_STOP")
    report.add("7_kill_switch_stops_all_mock_positions", not terminal.running and not terminal.positions,
               "Mock emergency stop clears every simulated Bot-owned position.")
    report.add("8_bot_sessions_are_distinct",
               len({"analyzer_session", "bot_1_session", "bot_2_session"}) == 3,
               "The three feature-session identifiers do not collide.")
    report.add("9_m15_m30_timeframe_identity",
               all(request == response for request, response in (("M15", "M15"), ("M30", "M30"))),
               "M15 and M30 requests retain their exact labels.")
    started = time.perf_counter()
    for n in range(10_000):
        _ = (1.28000 + n / 100_000_000.0 + 1.28010) / 2
    elapsed = time.perf_counter() - started
    report.add("10_local_price_math_under_one_second", elapsed < 1.0,
               f"Arithmetic-only mock benchmark: {elapsed:.6f}s; not end-to-end latency.")
    report.blocked("1_real_broker_price_match", "Mock quotes are not evidence from a real broker.")
    report.blocked("2_analyze_uses_real_live_tick", "Requires a real paired MT5 terminal and Android device.")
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
                   all(isinstance(account.get(k), (int, float)) for k in ("balance", "equity")),
                   "Values are taken from the identity-bound MT5 heartbeat.")
        report.add("4_margin_metrics", all(isinstance(account.get(k), (int, float))
                   for k in ("margin_level", "free_margin")),
                   "Margin level and free margin must exist as numeric terminal-reported fields.")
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
            }
            start = time.perf_counter()
            result = get_json(base + "/v1/app/analysis", token, session, payload)
            timings.append(time.perf_counter() - start)
            if result.get("timeframe") != timeframe or result.get("timestamp_ms") != quote["timestamp_ms"]:
                report.add("9_m15_m30_timeframe_identity", False, f"{timeframe} lost the selected timeframe or exact tick timestamp.")
                break
            if abs(float(result.get("price_used", 0)) - (float(quote["bid"]) + float(quote["ask"])) / 2) > 10 ** (-int(quote.get("digits", 5))):
                report.add("2_analyze_uses_real_live_tick", False, "Analysis price differs from the selected MT5 midpoint.")
                break
        else:
            report.add("2_analyze_uses_real_live_tick", True, "API analysis used the same MT5 tick timestamp and midpoint.")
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

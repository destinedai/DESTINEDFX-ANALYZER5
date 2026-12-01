#!/usr/bin/env python3
from __future__ import annotations

from io import BytesIO
import json
from pathlib import Path
import sys
import unittest
from urllib.error import HTTPError
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent))
import destinedfx_readiness_audit as audit


class FakeResponse:
    def __init__(self, status: int, value: dict):
        self.status = status
        self._body = json.dumps(value).encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self, _limit: int = -1) -> bytes:
        return self._body

    def getcode(self) -> int:
        return self.status


class ReadinessAuditTests(unittest.TestCase):
    def test_validates_only_bare_https_origins(self):
        self.assertEqual(
            "https://bridge.example.org",
            audit.validate_bridge_origin(" https://bridge.example.org/ "),
        )
        for invalid in (
            "http://bridge.example.org",
            "https://user:password@bridge.example.org",
            "https://bridge.example.org/health",
            "https://bridge.example.org?token=secret",
            "https://localhost",
        ):
            with self.subTest(value=invalid):
                with self.assertRaises(ValueError):
                    audit.validate_bridge_origin(invalid)

    def test_static_source_audit_checks_real_repository_contracts(self):
        report = audit.audit_repository(audit.ROOT)
        self.assertEqual("PASS", report["status"], report["failed_checks"])
        self.assertEqual([], report["failed_checks"])
        names = {item["name"] for item in report["checks"]}
        self.assertIn("MT5 EA order and management path", names)
        self.assertIn("phone MT5 orders and position protection route through the Windows EA", names)
        self.assertIn("EPHEMERAL LIVE allowed after explicit risk acceptance", names)
        self.assertNotIn("fail-closed persistent-host Live policy", names)
        self.assertIn("Analyzer ByQuote-only, TradingView display-only and Bot MT5-only separation", names)
        self.assertIn("Three-screen clean native navigation", names)
        self.assertIn("Independent Analyzer and Bot feature sessions", names)
        self.assertIn("Native C++ quote cache and indicator hot path", names)
        self.assertIn("Paper is the default Bot execution mode", names)
        self.assertIn("One-touch Bot start stop and emergency kill switch", names)
        self.assertIn("Bot risk and per-symbol position caps", names)
        self.assertIn("automatic Codespaces Bridge discovery", names)
        self.assertIn("automatic Codespaces Management API discovery and owner bootstrap", names)
        self.assertIn("Linux Bridge configuration reflects root slot attestation", names)
        self.assertIn("four broker-specific MT5 DEMO paths", names)
        self.assertIn("isolated MT5 host memory floor", names)
        self.assertIn("persistent Azure host is not falsely marked ready", names)
        self.assertIn("Windows owner host background startup", names)

    def test_analyzer_is_byquote_only_and_tradingview_is_display_only(self):
        root = audit.ROOT
        source = (root / "app/src/main/java/com/example/ui/SuperiorAnalyzerDashboard.kt").read_text()
        client = (root / "app/src/main/java/com/example/data/market/MarketEngineClient.kt").read_text()
        chart = (root / "app/src/main/java/com/example/ui/chart/TradingViewDisplayOnlyChart.kt").read_text()
        for forbidden in ("MT5RemoteBridgeClient", "brokerQuotes", "brokerCandles", "MT5_TERMINAL", "analyzeBrokerMarket", "TradingViewWebView", "LightweightCharts"):
            self.assertNotIn(forbidden, source)
        for forbidden in ("MT5RemoteBridgeClient", "brokerQuotes", "brokerCandles", "MT5_TERMINAL", "TradingView", "LightweightCharts"):
            self.assertNotIn(forbidden, client)
        self.assertIn("ByQuote ONLY", source)
        self.assertIn("MarketEngineClient", source)
        self.assertIn("client.analyze(exactTick, strategyId)", source)
        self.assertIn("quote_id", client)
        self.assertIn("quote_bid", client)
        self.assertIn("quote_ask", client)
        self.assertIn("quote_timestamp_ms", client)
        self.assertIn('source != "BIQUOTE"', client)
        self.assertIn("TradingViewDisplayOnlyChart(", source)
        self.assertIn("symbol: String", chart)
        self.assertIn("timeframe: String", chart)
        self.assertIn("embed-widget-advanced-chart.js", chart)
        signature = chart.split("fun TradingViewDisplayOnlyChart(", 1)[1].split(") {", 1)[0]
        for forbidden in ("price", "quote", "bid", "ask", "candle", "ohlc"):
            self.assertNotIn(forbidden, signature.lower())
        bot = (root / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text()
        self.assertIn("MT5RemoteBridgeClient", bot)
        self.assertNotIn("MarketEngineClient", bot)
        self.assertNotIn("BIQUOTE", bot)
        self.assertNotIn("ByQuote", bot)
        engine = (root / "bridge/market_engine.py").read_text()
        self.assertNotIn("broker_snapshot", engine)
        self.assertNotIn("broker_synced", engine)
        self.assertNotIn("calibrate(", engine)
        self.assertNotIn("MT5_TERMINAL", engine)
        self.assertIn("BIQUOTE_TICK_CHANGED", engine)
        bridge = (root / "bridge/app.py").read_text()
        self.assertNotIn("/v1/app/analysis", bridge)
        self.assertNotIn("/v1/terminal/analysis", bridge)
        provider = (root / "bridge/market.py").read_text()
        self.assertNotIn("fetch_yahoo_latest", provider)
        self.assertNotIn("Yahoo fallback", provider)
        ea = (root / "mt5-ea/DestinedFXTraderEA.mq5").read_text()
        self.assertIn("CopyRates(", ea)
        self.assertNotIn("AnalyzerConfidencePass", ea)
        self.assertNotIn("FastAnalysisApi", ea)

    def test_server_market_engine_checks_freshness_divergence_and_calibration(self):
        engine = (audit.ROOT / "bridge/market_engine.py").read_text()
        bridge = (audit.ROOT / "bridge/app.py").read_text()
        client = (audit.ROOT / "app/src/main/java/com/example/data/market/MarketEngineClient.kt").read_text()
        self.assertIn("MAX_TICK_AGE_MS = 5_000", engine)
        self.assertIn("MAX_FUTURE_SKEW_MS = 0", engine)
        self.assertIn("def calibrate(", engine)
        self.assertIn("biquote_tick_id(", engine)
        self.assertIn("BIQUOTE_TICK_CHANGED", engine)
        self.assertIn("quote_timestamp_ms", bridge)
        self.assertIn("MarketAnalysisRequest", bridge)
        self.assertIn("MIN_BACKTEST_BARS = 80", engine)        self.assertIn("MIN_BACKTEST_BARS = 80", engine)
        self.assertIn("MIN_DIRECTIONAL_BACKTEST_TRADES = 20", engine)
        self.assertIn("MIN_CALIBRATED_CONFIDENCE = 70", engine)
        self.assertIn("@app.websocket('/v1/market/stream')", bridge)
        self.assertIn("@app.post('/v1/market/analyze')", bridge)
        self.assertIn("source_hidden", client)
        self.assertNotIn("wss://stream", client)

    def test_native_core_and_paper_default_are_present(self):
        core = (audit.ROOT / "app/src/main/java/com/example/data/market/NativeMarketCore.kt").read_text()
        cpp = (audit.ROOT / "app/src/main/cpp/market_core.cpp").read_text()
        bot = (audit.ROOT / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text()
        self.assertIn('System.loadLibrary("destinedfx_native_core")', core)
        self.assertIn("fastFeaturesNative", core)
        self.assertIn("MAX_CACHED_QUOTES = 128", cpp)
        self.assertIn("Java_com_example_data_market_NativeMarketCore_fastFeaturesNative", cpp)
        self.assertIn('var mt5Mode by remember { mutableStateOf("DEMO") }', bot)
        self.assertIn('Text("PAPER"', bot)
        self.assertIn('Text(if (running) "STOP BOT" else "START BOT"', bot)
        self.assertIn('Text("KILL SWITCH"', bot)
        self.assertIn('command(UUID.randomUUID().toString(), "EMERGENCY_STOP")', bot)

    def test_only_analyzer_bot_and_trade_review_are_navigable(self):
        screens = (audit.ROOT / "app/src/main/java/com/example/ui/DestinedFXScreen.kt").read_text()
        app = (audit.ROOT / "app/src/main/java/com/example/ui/DestinedFXApp.kt").read_text()
        self.assertIn("listOf(Analyzer, Bot, TradeReview)", screens)
        self.assertIn("get() = emptyList()", screens)
        self.assertIn("DestinedFXScreen.Analyzer -> SimplifiedAnalyzerTab(viewModel)", app)
        self.assertIn("DestinedFXScreen.Bot -> SimplifiedBotWorkstation(viewModel)", app)
        self.assertIn("DestinedFXScreen.TradeReview -> TradeReviewScreen(viewModel)", app)
        self.assertNotIn("MoreTab(viewModel)", app)
        self.assertNotIn("SettingsTab(viewModel)", app)

    def test_bridge_probe_distinguishes_ephemeral_liveness_from_readiness(self):
        requests = []

        def fake_open(request, timeout):
            path = urlsplit(request.full_url).path
            requests.append((path, request.get_header("Authorization")))
            if path == "/health":
                return FakeResponse(200, {
                    "status": "ok", "host_profile": "EPHEMERAL",
                    "public_exposure": True,
                })
            if path == "/health/config":
                return FakeResponse(200, {
                    "status": "configured", "database": "ok",
                    "managed_execution": "configured",
                    "per_user_terminal_isolation": "ready",
                })
            if path == "/health/ready":
                payload = json.dumps({
                    "status": "not_ready",
                    "detail": {"code": "EPHEMERAL_HOST"},
                }).encode("utf-8")
                raise HTTPError(
                    request.full_url, 503, "not ready", {}, BytesIO(payload)
                )
            raise AssertionError("Unexpected route: " + path)

        result = audit.probe_bridge(
            "https://codespace-8000.app.github.dev",
            opener=fake_open,
        )
        self.assertFalse(result["ready"])
        self.assertEqual("EPHEMERAL", result["health"]["host_profile"])
        self.assertEqual(503, result["readiness"]["http_status"])
        self.assertEqual("EPHEMERAL_HOST", result["readiness"]["error_code"])
        self.assertTrue(all(auth is None for _, auth in requests))

    def test_app_token_is_sent_only_to_authenticated_state_route(self):
        requests = []

        def fake_open(request, timeout):
            path = urlsplit(request.full_url).path
            auth = request.get_header("Authorization")
            requests.append((path, auth))
            if path == "/health":
                return FakeResponse(200, {"status": "ok", "host_profile": "PERSISTENT"})
            if path == "/health/config":
                return FakeResponse(200, {"status": "configured", "database": "ok"})
            if path == "/health/ready":
                return FakeResponse(200, {"status": "ready"})
            if path == "/v1/app/state":
                return FakeResponse(200, {
                    "terminal_online": True,
                    "heartbeat_fresh": True,
                    "broker_identity_verified": True,
                    "managed_execution": {"state": "READY", "worker_status": "READY"},
                    "account": {"account_mode": "DEMO", "login": "12345678"},
                })
            raise AssertionError("Unexpected route: " + path)

        result = audit.probe_bridge(
            "https://bridge.example.org",
            app_token="never-print-this-token",
            opener=fake_open,
        )
        self.assertTrue(result["ready"])
        self.assertEqual("READY", result["authenticated_state"]["managed_state"])
        self.assertEqual("DEMO", result["authenticated_state"]["account_mode"])
        self.assertNotIn("12345678", json.dumps(result))
        for path, authorization in requests:
            if path == "/v1/app/state":
                self.assertEqual("Bearer never-print-this-token", authorization)
            else:
                self.assertIsNone(authorization)


if __name__ == "__main__":
    unittest.main(verbosity=2)

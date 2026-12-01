from __future__ import annotations

import tempfile
import time
import unittest
from collections import deque

from market_engine import (
    DestinedFXMarketEngine,
    MarketEngineConflict,
    MarketEngineUnavailable,
    MAX_TICK_AGE_MS,
    normalize_quote,
    canonical_symbol,
    SUPPORTED_SYMBOLS,
    ASSET_CLASS,
    BACKTEST_HISTORY_BARS,
)


class MarketEngineTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.engine = DestinedFXMarketEngine(self.temp.name + "/market.sqlite3")

    def tearDown(self):
        self.engine.close()
        self.temp.cleanup()

    def analyze_byquote(self, symbol, timeframe, request_id, strategy_id="smc-confluence-1.0.0"):
        snapshot = self.engine.snapshot(symbol, timeframe)
        if snapshot is None:
            raise AssertionError(f"No ByQuote snapshot for {symbol} {timeframe}")
        return self.engine.analyze(
            symbol, timeframe, request_id,
            quote_id=snapshot["quote_id"],
            quote_bid=snapshot["bid"],
            quote_ask=snapshot["ask"],
            quote_timestamp_ms=snapshot["timestamp_ms"],
            strategy_id=strategy_id,
        )

    def quote(self, symbol="EURUSD", source="biquote", mid=1.1000, stamp=None):
        now_ms = int(time.time() * 1000)
        return self.engine.ingest_source_quote(
            symbol, source, mid - 0.00005, mid + 0.00005,
            timestamp_ms=stamp or now_ms, received_ms=now_ms,
        )

    def test_supported_instruments_are_exactly_the_approved_31_pairs(self):
        requested = {
            "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "NZDUSD", "USDCAD",
            "EURGBP", "EURJPY", "GBPJPY", "EURAUD", "GBPAUD", "AUDJPY", "NZDJPY",
            "EURCAD", "GBPCAD", "AUDCAD", "CHFJPY", "CADJPY", "EURCHF", "GBPCHF", "AUDCHF",
            "XAUUSD", "XAGUSD",
            "BTCUSD", "ETHUSD", "SOLUSD", "BNBUSD", "XRPUSD", "DOGEUSD", "LTCUSD",
        }
        self.assertEqual(requested, SUPPORTED_SYMBOLS)
        self.assertEqual("XAUUSD", canonical_symbol("GOLD"))
        self.assertEqual("XAGUSD", canonical_symbol("SILVER"))
        self.assertEqual("", canonical_symbol("US30"))
        self.assertEqual("", canonical_symbol("US100"))
        self.assertEqual("METAL", ASSET_CLASS["XAUUSD"])
        self.assertEqual("METAL", ASSET_CLASS["XAGUSD"])
        self.assertEqual("CRYPTO", ASSET_CLASS["BNBUSD"])

    def test_five_second_analysis_cache_reuses_the_same_market_tick(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        first = self.analyze_byquote("EURUSD", "M15", "cache-one")
        second = self.analyze_byquote("EURUSD", "M15", "cache-two")
        self.assertEqual(first["timestamp_ms"], second["timestamp_ms"])
        self.assertEqual(first["analyzed_at_ms"], second["analyzed_at_ms"])
        self.assertEqual(first, second)

    def test_quote_normalization_and_jpy_inverse(self):
        bid, ask = normalize_quote("USDJPY", 0.00670, 0.00671, inverse=True)
        self.assertAlmostEqual(bid, 1.0 / 0.00671, places=8)
        self.assertAlmostEqual(ask, 1.0 / 0.00670, places=8)
        self.assertLess(bid, ask)

    def test_only_biquote_source_is_accepted(self):
        self.assertFalse(self.quote("EURUSD", "other-source", 1.1000))
        self.assertTrue(self.quote("EURUSD", "biquote", 1.1000))
        snapshot = self.engine.snapshot("EURUSD", "M15")
        self.assertIsNotNone(snapshot)
        self.assertEqual("LIVE", snapshot["status"])
        self.assertTrue(snapshot["source_hidden"])
        self.assertEqual("BIQUOTE", snapshot["source"])
        self.assertRegex(snapshot["quote_id"], r"^[0-9a-f]{64}$")
        self.assertNotIn("provider", snapshot)

    def test_reject_stale_tick_over_5000ms(self):
        now_ms = int(time.time() * 1000)
        accepted = self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.0999, 1.1001,
            timestamp_ms=now_ms - MAX_TICK_AGE_MS - 1,
            received_ms=now_ms,
        )
        self.assertFalse(accepted)
        self.assertIsNone(self.engine.snapshot("EURUSD", "M15"))

    def test_accept_tick_at_exact_5000ms_boundary(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.0999, 1.1001,
            timestamp_ms=now_ms - 5_000, received_ms=now_ms, validation_now_ms=now_ms,
        ))
        self.assertIsNotNone(self.engine.snapshot("EURUSD", "M15", now_ms=now_ms))

    def test_byquote_engine_has_no_broker_calibration_path(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        snapshot = self.engine.snapshot("EURUSD", "M15", now_ms=now_ms)
        self.assertIsNotNone(snapshot)
        self.assertAlmostEqual(snapshot["mid"], 1.10005, places=8)
        self.assertNotIn("broker_synced", snapshot)
        self.assertFalse(hasattr(self.engine, "calibrate"))


    def test_display_price_chart_close_and_analysis_price_are_one_snapshot(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        key = ("EURUSD", "M15")
        self.engine._closed[key] = deque([
            {
                "timestamp_ms": now_ms - (23 - index) * 900_000,
                "open": 1.0950 + index * 0.0001,
                "high": 1.0952 + index * 0.0001,
                "low": 1.0948 + index * 0.0001,
                "close": 1.0951 + index * 0.0001,
                "volume": 0.0,
                "complete": True,
            }
            for index in range(23)
        ], maxlen=499)
        snapshot = self.engine.snapshot("EURUSD", "M15", now_ms=now_ms)
        result = self.analyze_byquote("EURUSD", "M15", "one-click-analysis")
        self.assertEqual(snapshot["mid"], snapshot["candles"][-1]["close"])
        self.assertAlmostEqual(result["price_used"], result["chart_price"], places=10)
        self.assertLessEqual(abs(result["price_used"] - snapshot["mid"]), snapshot["tick_size"])
        self.assertLessEqual(result["tick_age_ms"], MAX_TICK_AGE_MS)
        self.assertFalse(result["executable"])

    def test_analysis_request_id_is_idempotent_and_payload_bound(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        first = self.analyze_byquote("EURUSD", "M15", "same-click")
        second = self.analyze_byquote("EURUSD", "M15", "same-click")
        self.assertEqual(first, second)
        self.quote("GBPUSD", "biquote", 1.2700)
        with self.assertRaises(MarketEngineConflict):
            self.analyze_byquote("GBPUSD", "M15", "same-click")




    def test_backtest_confidence_is_a_wilson_lower_bound_not_a_raw_percent(self):
        from market_engine import _wilson_lower_bound_pct

        self.assertGreaterEqual(_wilson_lower_bound_pct(19, 20), 70)
        self.assertLess(_wilson_lower_bound_pct(18, 20), 70)
        self.assertEqual(_wilson_lower_bound_pct(0, 0), 0)

    def test_linear_backtest_setups_match_single_bar_reference(self):
        from market_engine import _directional_setup, _directional_setups

        bars = []
        for index in range(140):
            close = 100.0 + index * 0.02 + (0.15 if index % 7 == 0 else 0.0)
            bars.append({
                "open": close - 0.01, "high": close + 0.08,
                "low": close - 0.08, "close": close,
            })
        optimized = _directional_setups(bars)
        self.assertEqual(len(optimized), len(bars))
        for index in range(55, len(bars)):
            self.assertEqual(optimized[index], _directional_setup(bars, index))

    def test_calibration_status_reports_real_collector_count_and_wait_state(self):
        status = self.engine.calibration_status("EURUSD")
        self.assertEqual(status["symbol"], "EURUSD")
        self.assertEqual(status["timeframe"], "M15")
        self.assertEqual(status["completed_bars"], 0)
        self.assertEqual(status["backtest_status"], "INSUFFICIENT_HISTORY")
        self.assertEqual(status["win_rate_pct"], None)
        self.assertEqual(status["calibrated_directions"], [])

    def test_backtest_waits_without_real_spread_aware_m15_history(self):
        from market_engine import _walk_forward_backtest

        result = _walk_forward_backtest("EURUSD", [])
        self.assertEqual(result["status"], "INSUFFICIENT_HISTORY")
        self.assertEqual(result["total_trades"], 0)
        self.assertIsNone(result["win_rate_pct"])
        self.assertEqual(result["confidence_score"], 0)
        self.assertEqual(result["cost_model"], "HISTORICAL_BID_ASK_OHLC_INCLUDES_SPREAD")

    def test_backtest_rejects_intraday_cadence_gaps_instead_of_filling_them(self):
        from market_engine import _walk_forward_backtest

        rows = []
        start = 1_800_000_000_000
        for index in range(90):
            bid = 1.10 + index * 0.00001
            ask = bid + 0.00010
            rows.append({
                "timestamp_ms": start + index * 900_000 + (900_000 if index >= 45 else 0),
                "bid_open": bid, "bid_high": bid + 0.00005,
                "bid_low": bid - 0.00005, "bid_close": bid,
                "ask_open": ask, "ask_high": ask + 0.00005,
                "ask_low": ask - 0.00005, "ask_close": ask,
            })
        result = _walk_forward_backtest("EURUSD", rows)
        self.assertEqual(result["status"], "INSUFFICIENT_HISTORY")
        self.assertEqual(result["valid_segments"], 0)
        self.assertEqual(result["total_trades"], 0)

    def test_live_analysis_stays_waiting_until_directional_backtest_is_calibrated(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        key = ("EURUSD", "M15")
        self.engine._closed[key] = deque([
            {
                "timestamp_ms": now_ms - (23 - index) * 900_000,
                "open": 1.0950 + index * 0.0001,
                "high": 1.0952 + index * 0.0001,
                "low": 1.0948 + index * 0.0001,
                "close": 1.0951 + index * 0.0001,
                "volume": 0.0, "complete": True,
            }
            for index in range(23)
        ], maxlen=BACKTEST_HISTORY_BARS - 1)
        result = self.analyze_byquote("EURUSD", "M15", "no-history-calibration")
        self.assertEqual(result["direction"], "WAIT")
        self.assertEqual(result["confidence_score"], 0)
        self.assertEqual(result["calibration_status"], "INSUFFICIENT_HISTORY")
        self.assertEqual(result["backtest_trade_count"], 0)
        self.assertFalse(result["executable"])

    def test_analysis_binds_exact_byquote_tick_and_selected_strategy(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.28000, 1.28010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        snapshot = self.engine.snapshot("EURUSD", "M15", now_ms=now_ms)
        result = self.engine.analyze(
            "EURUSD", "M15", "byquote-exact-price-proof",
            quote_id=snapshot["quote_id"], quote_bid=snapshot["bid"],
            quote_ask=snapshot["ask"], quote_timestamp_ms=snapshot["timestamp_ms"],
            strategy_id="ict-silver-bullet",
        )
        self.assertEqual("BIQUOTE", snapshot["source"])
        self.assertEqual(snapshot["quote_id"], result["quote_id"])
        self.assertEqual(snapshot["timestamp_ms"], result["timestamp_ms"])
        self.assertEqual(snapshot["mid"], result["price_used"])
        self.assertEqual(result["price_used"], result["chart_price"])
        self.assertEqual("BIQUOTE", result["quote_source"])
        self.assertEqual("ict-silver-bullet", result["strategy_id"])

    def test_analysis_rejects_changed_and_stale_byquote_ticks(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        snapshot = self.engine.snapshot("EURUSD", "M30", now_ms=now_ms)
        args = {
            "quote_id": snapshot["quote_id"], "quote_bid": snapshot["bid"],
            "quote_ask": snapshot["ask"], "quote_timestamp_ms": snapshot["timestamp_ms"],
            "strategy_id": "smc-confluence-1.0.0",
        }
        with self.assertRaises(MarketEngineConflict):
            self.engine.analyze("EURUSD", "M30", "byquote-changed-tick",
                **{**args, "quote_id": "0" * 64})
        self.engine._latest["EURUSD"]["timestamp_ms"] = now_ms - 5_001
        with self.assertRaises(MarketEngineUnavailable):
            self.engine.analyze("EURUSD", "M30", "byquote-stale-tick", **args)



if __name__ == "__main__":
    unittest.main(verbosity=2)

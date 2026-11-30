from __future__ import annotations

import tempfile
import time
import unittest
from collections import deque

from market_engine import (
    DestinedFXMarketEngine,
    MarketEngineConflict,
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

    def quote(self, symbol="EURUSD", source="biquote", mid=1.1000, stamp=None):
        now_ms = int(time.time() * 1000)
        return self.engine.ingest_source_quote(
            symbol, source, mid - 0.00005, mid + 0.00005,
            timestamp_ms=stamp or now_ms, received_ms=now_ms,
        )

    def test_all_requested_instruments_and_display_aliases_are_supported(self):
        requested = {
            "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
            "EURGBP", "EURJPY", "GBPJPY", "AUDJPY", "EURAUD", "GBPAUD", "CADJPY", "CHFJPY",
            "BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "BNBUSD",
            "XAUUSD", "XAGUSD", "XPTUSD", "US30", "US100", "US500", "USOIL", "UKOIL",
        }
        self.assertTrue(requested.issubset(SUPPORTED_SYMBOLS))
        self.assertEqual("US100", canonical_symbol("NAS100"))
        self.assertEqual("US500", canonical_symbol("SPX500"))
        self.assertEqual("INDEX", ASSET_CLASS["US100"])
        self.assertEqual("ENERGY", ASSET_CLASS["USOIL"])
        self.assertEqual("CRYPTO", ASSET_CLASS["BNBUSD"])
        self.assertEqual("METAL", ASSET_CLASS["XPTUSD"])

    def test_five_second_analysis_cache_reuses_the_same_market_tick(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        first = self.engine.analyze("EURUSD", "M15", "cache-one")
        second = self.engine.analyze("EURUSD", "M15", "cache-two")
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
        self.assertNotIn("source", snapshot)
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

    def test_broker_calibration_never_changes_biquote_prices(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        self.assertFalse(self.engine.calibrate(
            "EURUSD", 1.10020, 1.10030, now_ms, now_ms=now_ms
        ))
        snapshot = self.engine.snapshot("EURUSD", "M15", now_ms=now_ms)
        self.assertIsNotNone(snapshot)
        self.assertAlmostEqual(snapshot["mid"], 1.10005, places=8)
        self.assertFalse(snapshot["broker_synced"])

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
        result = self.engine.analyze("EURUSD", "M15", "one-click-analysis")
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
        first = self.engine.analyze("EURUSD", "M15", "same-click")
        second = self.engine.analyze("EURUSD", "M15", "same-click")
        self.assertEqual(first, second)
        with self.assertRaises(MarketEngineConflict):
            self.engine.analyze("GBPUSD", "M15", "same-click")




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
        result = self.engine.analyze("EURUSD", "M15", "no-history-calibration")
        self.assertEqual(result["direction"], "WAIT")
        self.assertEqual(result["confidence_score"], 0)
        self.assertEqual(result["calibration_status"], "INSUFFICIENT_HISTORY")
        self.assertEqual(result["backtest_trade_count"], 0)
        self.assertFalse(result["executable"])

    def test_mt5_broker_snapshot_analysis_uses_the_exact_displayed_price(self):
        now_ms = int(time.time() * 1000)
        bars = []
        price = 1.2800
        for index in range(80):
            close = price + 0.00002
            bars.append({
                "timestamp_ms": now_ms - (79 - index) * 900_000,
                "open": price, "high": close + 0.00005,
                "low": price - 0.00005, "close": close,
                "volume": 100.0, "complete": True,
            })
            price = close
        snapshot = {
            "symbol": "EURUSD", "timeframe": "M15",
            "bid": 1.28000, "ask": 1.28010, "mid": 1.28005,
            "timestamp_ms": now_ms, "age_ms": 0,
            "tick_size": 0.00001, "broker_synced": True, "candles": bars,
        }
        result = self.engine.analyze("EURUSD", "M15", "mt5-price-proof", broker_snapshot=snapshot)
        self.assertEqual(result["timestamp_ms"], now_ms)
        self.assertEqual(result["price_used"], 1.28005)
        self.assertEqual(result["timeframe"], "M15")
        self.assertLessEqual(result["tick_age_ms"], 5_000)
        self.assertFalse(result["executable"])

    def test_mt5_broker_snapshot_rejects_stale_quotes_and_preserves_m30(self):
        now_ms = int(time.time() * 1000)
        bars = [{
            "timestamp_ms": now_ms - (79 - index) * 1_800_000,
            "open": 1.1000, "high": 1.1002, "low": 1.0998,
            "close": 1.1001, "volume": 20.0, "complete": True,
        } for index in range(80)]
        stale = {
            "symbol": "EURUSD", "timeframe": "M30",
            "bid": 1.1000, "ask": 1.1001, "mid": 1.10005,
            "timestamp_ms": now_ms - 5_001, "age_ms": 5_001,
            "tick_size": 0.00001, "broker_synced": True, "candles": bars,
        }
        with self.assertRaises(Exception):
            self.engine.analyze("EURUSD", "M30", "mt5-stale-proof", broker_snapshot=stale)
        fresh = dict(stale, timestamp_ms=now_ms, age_ms=0)
        result = self.engine.analyze("EURUSD", "M30", "mt5-m30-proof", broker_snapshot=fresh)
        self.assertEqual(result["timeframe"], "M30")
        self.assertEqual(result["timestamp_ms"], now_ms)
        self.assertEqual(result["price_used"], 1.10005)


if __name__ == "__main__":
    unittest.main(verbosity=2)

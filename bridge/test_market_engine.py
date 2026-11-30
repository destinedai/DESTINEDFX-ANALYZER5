from __future__ import annotations

import tempfile
import time
import unittest
from collections import deque

from market_engine import (
    DestinedFXMarketEngine,
    MarketEngineConflict,
    MAX_TICK_AGE_MS,
    OFFSET_MAX_AGE_MS,
    normalize_bybit_market_price,
    normalize_quote,
    offset_is_fresh,
)


class MarketEngineTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.engine = DestinedFXMarketEngine(self.temp.name + "/market.sqlite3")

    def tearDown(self):
        self.engine.close()
        self.temp.cleanup()

    def quote(self, symbol="EURUSD", source="bybit", mid=1.1000, stamp=None):
        now_ms = int(time.time() * 1000)
        return self.engine.ingest_source_quote(
            symbol, source, mid - 0.00005, mid + 0.00005,
            timestamp_ms=stamp or now_ms, received_ms=now_ms,
        )

    def test_jpy_inversion(self):
        bid, ask = normalize_quote("USDJPY", 0.00670, 0.00671, inverse=True)
        self.assertAlmostEqual(bid, 1.0 / 0.00671, places=8)
        self.assertAlmostEqual(ask, 1.0 / 0.00670, places=8)
        self.assertLess(bid, ask)
        jpy_usd_usdt = 0.00670
        usd_jpy = normalize_bybit_market_price("JPYUSDUSDT", jpy_usd_usdt)
        self.assertAlmostEqual(usd_jpy, 1.0 / jpy_usd_usdt, places=10)

    def test_reject_stale_tick(self):
        now_ms = int(time.time() * 1000)
        accepted = self.engine.ingest_source_quote(
            "EURUSD", "bybit", 1.0999, 1.1001,
            timestamp_ms=now_ms - MAX_TICK_AGE_MS - 1,
            received_ms=now_ms,
        )
        self.assertFalse(accepted)
        self.assertIsNone(self.engine.snapshot("EURUSD", "M15"))

    def test_offset_expires_after_30s(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(offset_is_fresh(now_ms, now_ms))
        self.assertTrue(offset_is_fresh(now_ms, now_ms + OFFSET_MAX_AGE_MS - 1))
        self.assertFalse(offset_is_fresh(now_ms, now_ms + OFFSET_MAX_AGE_MS))
        self.assertFalse(offset_is_fresh(now_ms, now_ms + OFFSET_MAX_AGE_MS + 1))
        self.assertFalse(offset_is_fresh(now_ms + 1, now_ms))
    def test_divergence_above_five_basis_points_rejects_new_tick(self):
        self.assertTrue(self.quote("EURUSD", "bybit", 1.1000))
        accepted = self.quote("EURUSD", "binance", 1.1010)
        self.assertFalse(accepted)
        snapshot = self.engine.snapshot("EURUSD", "M15")
        self.assertIsNotNone(snapshot)
        self.assertAlmostEqual(snapshot["mid"], 1.1000, places=5)

    def test_single_fresh_source_is_valid_when_other_lane_is_absent(self):
        self.assertTrue(self.quote("GBPUSD", "bybit", 1.2500))
        snapshot = self.engine.snapshot("GBPUSD", "M15")
        self.assertIsNotNone(snapshot)
        self.assertEqual("LIVE", snapshot["status"])
        self.assertTrue(snapshot["source_hidden"])
        self.assertNotIn("source", snapshot)
        self.assertNotIn("provider", snapshot)

    def test_calibration_offsets_public_mid_to_broker_within_two_pips(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "bybit", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        broker_mid = 1.10025
        calibrated = self.engine.calibrate(
            "EURUSD", 1.10020, 1.10030, now_ms, now_ms=now_ms
        )
        self.assertTrue(calibrated)
        snapshot = self.engine.snapshot("EURUSD", "M15", now_ms=now_ms)
        self.assertIsNotNone(snapshot)
        self.assertTrue(snapshot["broker_synced"])
        self.assertLessEqual(abs(snapshot["mid"] - broker_mid), 2 * 0.0001)
        self.assertAlmostEqual(snapshot["offset"], broker_mid - 1.10005, places=8)

    def test_display_price_chart_close_and_analysis_price_are_one_snapshot(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "bybit", 1.10000, 1.10010,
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
        self.assertLess(result["tick_age_ms"], MAX_TICK_AGE_MS)
        self.assertFalse(result["executable"])

    def test_analysis_request_id_is_idempotent_and_payload_bound(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "bybit", 1.10000, 1.10010,
            timestamp_ms=now_ms, received_ms=now_ms,
        ))
        first = self.engine.analyze("EURUSD", "M15", "same-click")
        second = self.engine.analyze("EURUSD", "M15", "same-click")
        self.assertEqual(first, second)
        with self.assertRaises(MarketEngineConflict):
            self.engine.analyze("GBPUSD", "M15", "same-click")


if __name__ == "__main__":
    unittest.main(verbosity=2)

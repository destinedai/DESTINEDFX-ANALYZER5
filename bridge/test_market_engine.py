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

    def test_reject_stale_tick_over_1500ms(self):
        now_ms = int(time.time() * 1000)
        accepted = self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.0999, 1.1001,
            timestamp_ms=now_ms - MAX_TICK_AGE_MS - 1,
            received_ms=now_ms,
        )
        self.assertFalse(accepted)
        self.assertIsNone(self.engine.snapshot("EURUSD", "M15"))

    def test_accept_tick_at_exact_1500ms_boundary(self):
        now_ms = int(time.time() * 1000)
        self.assertTrue(self.engine.ingest_source_quote(
            "EURUSD", "biquote", 1.0999, 1.1001,
            timestamp_ms=now_ms - 1_500, received_ms=now_ms,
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


if __name__ == "__main__":
    unittest.main(verbosity=2)

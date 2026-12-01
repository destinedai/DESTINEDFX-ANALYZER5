from __future__ import annotations
import unittest
from urllib.parse import parse_qs, urlparse

from market import MAX_TICK_AGE_MS, REST_TEST_SYMBOLS, SYMBOLS, latest_url, normalize_latest, normalize_tick


class BiquoteMarketTests(unittest.TestCase):
    def test_rest_request_contains_every_symbol_once_in_one_batch(self):
        parsed = urlparse(latest_url())
        requested = parse_qs(parsed.query).get("symbols", [])
        self.assertEqual("https://biquote.io", parsed.scheme + "://" + parsed.netloc)
        self.assertEqual("/api/latest", parsed.path)
        self.assertEqual(SYMBOLS, REST_TEST_SYMBOLS)
        self.assertEqual(len(SYMBOLS), len(requested))
        self.assertEqual(set(SYMBOLS), set(requested))
        self.assertEqual(len(requested), len(set(requested)))

    def test_all_requested_asset_groups_are_present(self):
        required = {
            "EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD",
            "EURGBP", "EURJPY", "GBPJPY", "AUDJPY", "EURAUD", "GBPAUD", "CADJPY", "CHFJPY",
            "BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "BNBUSD",
            "XAUUSD", "XAGUSD", "XPTUSD", "US30", "US100", "US500", "USOIL", "UKOIL",
        }
        self.assertTrue(required.issubset(set(SYMBOLS)))
        self.assertEqual(57, len(SYMBOLS))

    def test_normalizes_bid_ask_mid_timestamp_and_source(self):
        now = 1_800_000_000_000
        tick = normalize_tick({
            "symbol": "EURUSD", "bid": 1.10001, "ask": 1.10003,
            "mid": 1.10002, "timestamp": now, "stale": False,
        }, now_ms=now)
        self.assertIsNotNone(tick)
        self.assertEqual("EURUSD", tick["symbol"])
        self.assertEqual(1.10001, tick["bid"])
        self.assertEqual(1.10003, tick["ask"])
        self.assertEqual(1.10002, tick["mid"])
        self.assertEqual(now, tick["timestamp_ms"])
        self.assertFalse(tick["stale"])
        self.assertEqual("BIQUOTE", tick["source"])

    def test_accepts_age_at_five_seconds_and_rejects_older_ticks(self):
        now = 1_800_000_000_000
        row = {"symbol": "EURUSD", "bid": 1.1, "ask": 1.1001, "timestamp_ms": now - 5000}
        self.assertIsNotNone(normalize_tick(row, now_ms=now))
        row["timestamp_ms"] -= 1
        self.assertIsNone(normalize_tick(row, now_ms=now))
        self.assertEqual(5000, MAX_TICK_AGE_MS)

    def test_stale_flag_is_skipped_without_aborting_the_batch(self):
        now = 1_800_000_000_000
        rows = [
            {"symbol": "EURUSD", "bid": 1.1, "ask": 1.1001, "mid": 1.10005, "timestamp_ms": now, "stale": True},
            {"symbol": "XAUUSD", "bid": 2300.0, "ask": 2300.2, "timestamp_ms": now, "stale": False},
            {"symbol": "BTCUSD", "bid": 60000.0, "ask": 60001.0, "timestamp_ms": now, "stale": False},
        ]
        result = normalize_latest(rows, now_ms=now)
        self.assertEqual(["XAUUSD", "BTCUSD"], [row["symbol"] for row in result])

    def test_rejects_unknown_future_closed_and_invalid_quotes(self):
        now = 1_800_000_000_000
        base = {"bid": 1.1, "ask": 1.1001, "timestamp_ms": now}
        self.assertIsNone(normalize_tick({**base, "symbol": "NOTREAL"}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "timestamp_ms": now + 1}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "marketState": "closed"}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "ask": 1.0}, now_ms=now))
    def test_byquote_failure_returns_empty_without_fallback(self):
        from unittest.mock import patch
        market_module = __import__("market")
        with patch("market.check_health", return_value={"status": "healthy"}), \
             patch("market.fetch_latest", side_effect=RuntimeError("ByQuote offline")):
            health, raw, quotes = market_module.fetch_market_snapshot(("EURUSD",))
        self.assertEqual({"status": "healthy"}, health)
        self.assertIsNone(raw)
        self.assertEqual([], quotes)


if __name__ == "__main__":
    unittest.main()

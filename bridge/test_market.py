from __future__ import annotations
import unittest
from market import MAX_TICK_AGE_MS, REST_TEST_SYMBOLS, SYMBOLS, latest_url, normalize_latest, normalize_tick


class BiquoteMarketTests(unittest.TestCase):
    def test_rest_smoke_url_matches_requested_batch(self):
        self.assertEqual(
            "https://biquote.io/api/latest?symbols=EURUSD&symbols=GBPUSD&symbols=XAUUSD",
            latest_url(),
        )
        self.assertEqual(("EURUSD", "GBPUSD", "XAUUSD"), REST_TEST_SYMBOLS)

    def test_symbol_universe_contains_all_18_requested_pairs_and_metals(self):
        self.assertEqual(18, len(SYMBOLS))
        self.assertEqual(
            ("EURUSD", "GBPUSD", "USDJPY", "AUDUSD", "NZDUSD", "USDCAD",
             "EURJPY", "GBPJPY", "AUDJPY", "EURGBP", "EURAUD", "GBPAUD",
             "EURCHF", "USDCHF", "AUDCAD", "NZDJPY", "XAUUSD", "XAGUSD"),
            SYMBOLS,
        )

    def test_normalizes_to_exact_four_field_contract(self):
        now = 1_800_000_000_000
        tick = normalize_tick({
            "symbol": "EURUSD", "bid": 1.10001, "ask": 1.10003, "timestamp_ms": now,
        }, now_ms=now)
        self.assertEqual(
            {"symbol": "EURUSD", "bid": 1.10001, "ask": 1.10003, "timestamp_ms": now},
            tick,
        )

    def test_accepts_age_at_1500_and_rejects_age_over_1500(self):
        now = 1_800_000_000_000
        row = {"symbol": "EURUSD", "bid": 1.1, "ask": 1.1001, "timestamp_ms": now - 1500}
        self.assertIsNotNone(normalize_tick(row, now_ms=now))
        row["timestamp_ms"] -= 1
        self.assertIsNone(normalize_tick(row, now_ms=now))
        self.assertEqual(1500, MAX_TICK_AGE_MS)

    def test_rejects_unknown_future_closed_stale_and_invalid_quotes(self):
        now = 1_800_000_000_000
        base = {"bid": 1.1, "ask": 1.1001, "timestamp_ms": now}
        self.assertIsNone(normalize_tick({**base, "symbol": "BTCUSD"}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "timestamp_ms": now + 1}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "marketState": "closed"}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "stale": True}, now_ms=now))
        self.assertIsNone(normalize_tick({**base, "symbol": "EURUSD", "ask": 1.0}, now_ms=now))

    def test_latest_parser_filters_stale_timestamps(self):
        now = 1_800_000_000_000
        rows = [
            {"symbol": "GBPUSD", "bid": 1.25, "ask": 1.2501, "timestamp_ms": now},
            {"symbol": "EURUSD", "bid": 1.1, "ask": 1.1001, "timestamp_ms": now - 1501},
        ]
        self.assertEqual(["GBPUSD"], [q["symbol"] for q in normalize_latest(rows, now_ms=now)])


if __name__ == "__main__":
    unittest.main()

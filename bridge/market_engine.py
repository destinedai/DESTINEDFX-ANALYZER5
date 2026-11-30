"""Server-side, source-hidden Analyzer fed only by BIQUOTE ticks."""
from __future__ import annotations

import asyncio
from collections import defaultdict, deque
from dataclasses import dataclass
import hashlib
import json
import logging
import math
import os
import sqlite3
import threading
import time
from typing import Any
from market import SYMBOLS as BIQUOTE_SYMBOLS, iter_live_ticks

from quantitative import analyze_json

LOG = logging.getLogger("destinedfx.market")
MAX_TICK_AGE_MS = 5_000
MAX_FUTURE_SKEW_MS = 0
OFFSET_MAX_AGE_MS = 30_000
TIMEFRAMES_MS = {
    "M1": 60_000, "M5": 300_000, "M15": 900_000, "M30": 1_800_000,
    "H1": 3_600_000, "H4": 14_400_000, "D1": 86_400_000, "W1": 604_800_000,
}
SUPPORTED_SYMBOLS = set(BIQUOTE_SYMBOLS)
SYMBOL_ALIASES = {"NAS100": "US100", "SPX500": "US500", "GOLD": "XAUUSD"}
METALS = {"XAUUSD", "XAGUSD", "XPTUSD", "XPDUSD"}
INDICES = {"US30", "US100", "US500", "UK100", "DE40", "JP225", "AU200"}
ENERGY = {"USOIL", "UKOIL", "NGAS"}
CRYPTO = {"BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "LTCUSD", "BNBUSD"}
PIP_SIZE = {
    symbol: (
        0.01 if symbol.endswith("JPY") or symbol in {"XAUUSD", "XAGUSD"} else
        0.1 if symbol in METALS | INDICES | ENERGY else
        0.01 if symbol in CRYPTO else
        0.0001
    )
    for symbol in SUPPORTED_SYMBOLS
}
ASSET_CLASS = {symbol: "FOREX" for symbol in SUPPORTED_SYMBOLS}
ASSET_CLASS.update({symbol: "METAL" for symbol in METALS})
ASSET_CLASS.update({symbol: "INDEX" for symbol in INDICES})
ASSET_CLASS.update({symbol: "ENERGY" for symbol in ENERGY})
ASSET_CLASS.update({symbol: "CRYPTO" for symbol in CRYPTO})


# A real calibration set is built only from completed M15 BIQUOTE bid/ask bars.
# Mid-only candles cannot estimate historical execution costs and are never used
# to authorize a calibrated direction.
BACKTEST_HISTORY_BARS = 10_000
MIN_BACKTEST_BARS = 80
BACKTEST_HORIZON_BARS = 24
MIN_DIRECTIONAL_BACKTEST_TRADES = 20
MIN_CALIBRATED_CONFIDENCE = 70
M15_DURATION_MS = 900_000


def _wilson_lower_bound_pct(wins: int, trades: int) -> int:
    """Conservative 95% Wilson lower bound for a directional historical hit rate."""
    if trades <= 0 or wins < 0 or wins > trades:
        return 0
    z = 1.96
    p = wins / trades
    z2 = z * z
    denominator = 1.0 + z2 / trades
    center = p + z2 / (2.0 * trades)
    margin = z * math.sqrt((p * (1.0 - p) + z2 / (4.0 * trades)) / trades)
    return max(0, min(100, int(math.floor(100.0 * (center - margin) / denominator))))


def _midpoint_execution_bars(rows: list[dict[str, Any]]) -> list[dict[str, float]]:
    """Derive indicator OHLC from paired, same-bar BIQUOTE bid/ask observations."""
    result = []
    for row in rows:
        try:
            result.append({
                "open": (float(row["bid_open"]) + float(row["ask_open"])) / 2.0,
                "high": (float(row["bid_high"]) + float(row["ask_high"])) / 2.0,
                "low": (float(row["bid_low"]) + float(row["ask_low"])) / 2.0,
                "close": (float(row["bid_close"]) + float(row["ask_close"])) / 2.0,
            })
        except (KeyError, TypeError, ValueError, OverflowError):
            return []
    return result


def _series_ema(values: list[float], period: int) -> float | None:
    if len(values) < period:
        return None
    alpha = 2.0 / (period + 1.0)
    value = sum(values[:period]) / period
    for item in values[period:]:
        value = alpha * item + (1.0 - alpha) * value
    return value


def _series_rsi(values: list[float], period: int = 14) -> float | None:
    if len(values) <= period:
        return None
    changes = [right - left for left, right in zip(values, values[1:])]
    gains = sum(max(change, 0.0) for change in changes[-period:]) / period
    losses = sum(max(-change, 0.0) for change in changes[-period:]) / period
    if losses == 0:
        return 100.0 if gains > 0 else 50.0
    return 100.0 - 100.0 / (1.0 + gains / losses)


def _series_atr(bars: list[dict[str, float]], period: int = 14) -> float | None:
    if len(bars) < period + 1:
        return None
    ranges = [
        max(
            bars[index]["high"] - bars[index]["low"],
            abs(bars[index]["high"] - bars[index - 1]["close"]),
            abs(bars[index]["low"] - bars[index - 1]["close"]),
        )
        for index in range(1, len(bars))
    ]
    value = sum(ranges[-period:]) / period
    return value if math.isfinite(value) and value > 0 else None


def _directional_setup(mid_bars: list[dict[str, float]], index: int) -> str:
    """Require structure break, aligned EMA trend, EMA slope and RSI/ROC momentum."""
    if index < 55 or index >= len(mid_bars):
        return "WAIT"
    history = mid_bars[:index + 1]
    closes = [bar["close"] for bar in history]
    ema20 = _series_ema(closes, 20)
    ema50 = _series_ema(closes, 50)
    ema20_before = _series_ema(closes[:-5], 20)
    rsi = _series_rsi(closes, 14)
    if ema20 is None or ema50 is None or ema20_before is None or rsi is None:
        return "WAIT"
    current = history[-1]
    previous = history[-21:-1]
    if len(previous) != 20:
        return "WAIT"
    prior_high = max(bar["high"] for bar in previous)
    prior_low = min(bar["low"] for bar in previous)
    roc5 = closes[-1] - closes[-6]
    long_ok = (
        current["close"] > prior_high
        and current["close"] > ema20 > ema50
        and ema20 > ema20_before
        and 55.0 <= rsi <= 75.0
        and roc5 > 0
    )
    short_ok = (
        current["close"] < prior_low
        and current["close"] < ema20 < ema50
        and ema20 < ema20_before
        and 25.0 <= rsi <= 45.0
        and roc5 < 0
    )
    if long_ok:
        return "LONG"
    if short_ok:
        return "SHORT"
    return "WAIT"


def _ema_series(values: list[float], period: int) -> list[float | None]:
    result: list[float | None] = [None] * len(values)
    if len(values) < period:
        return result
    value = sum(values[:period]) / period
    result[period - 1] = value
    alpha = 2.0 / (period + 1.0)
    for index in range(period, len(values)):
        value = alpha * values[index] + (1.0 - alpha) * value
        result[index] = value
    return result


def _directional_setups(mid_bars: list[dict[str, float]]) -> list[str]:
    """Calculate the same trend/momentum/structure setup in linear time."""
    closes = [bar["close"] for bar in mid_bars]
    ema20 = _ema_series(closes, 20)
    ema50 = _ema_series(closes, 50)
    changes = [0.0] + [right - left for left, right in zip(closes, closes[1:])]
    gains = [max(value, 0.0) for value in changes]
    losses = [max(-value, 0.0) for value in changes]
    setups = ["WAIT"] * len(mid_bars)
    for index in range(55, len(mid_bars)):
        fast, slow = ema20[index], ema50[index]
        fast_before = ema20[index - 5]
        if fast is None or slow is None or fast_before is None:
            continue
        gain = sum(gains[index - 13:index + 1]) / 14.0
        loss = sum(losses[index - 13:index + 1]) / 14.0
        rsi = 100.0 if loss == 0 and gain > 0 else (
            50.0 if loss == 0 else 100.0 - 100.0 / (1.0 + gain / loss)
        )
        current = mid_bars[index]
        previous = mid_bars[index - 20:index]
        prior_high = max(bar["high"] for bar in previous)
        prior_low = min(bar["low"] for bar in previous)
        roc5 = closes[index] - closes[index - 5]
        if (
            current["close"] > prior_high
            and current["close"] > fast > slow
            and fast > fast_before
            and 55.0 <= rsi <= 75.0
            and roc5 > 0
        ):
            setups[index] = "LONG"
        elif (
            current["close"] < prior_low
            and current["close"] < fast < slow
            and fast < fast_before
            and 25.0 <= rsi <= 45.0
            and roc5 < 0
        ):
            setups[index] = "SHORT"
    return setups


def _walk_forward_backtest(symbol: str, execution_bars: list[dict[str, Any]]) -> dict[str, Any]:
    """Chronological, spread-aware M15 simulation; unresolved horizons are excluded.

    Entries use the next bar's executable side (ask for long, bid for short).
    Long exits use bid OHLC; short exits use ask OHLC. If SL and TP are touched
    in one bar, SL wins. A trade still open after 24 bars is conservatively a loss.
    No synthetic candles, mid-only backfill, overlapping positions, or more than
    two entries per UTC day are included.
    """
    def direction_stats(wins: int, losses: int) -> dict[str, Any]:
        count = wins + losses
        win_rate = round(100.0 * wins / count, 2) if count else None
        lower_bound = (
            _wilson_lower_bound_pct(wins, count)
            if count >= MIN_DIRECTIONAL_BACKTEST_TRADES else 0
        )
        return {
            "trades": count, "wins": wins, "losses": losses,
            "win_rate_pct": win_rate, "confidence_score": lower_bound,
        }

    empty = {
        "method": "CHRONOLOGICAL_WALK_FORWARD_M15",
        "data_source": "BIQUOTE_TICK_AGGREGATED_BID_ASK",
        "cost_model": "HISTORICAL_BID_ASK_OHLC_INCLUDES_SPREAD",
        "commission_and_swap_included": False,
        "horizon_bars": BACKTEST_HORIZON_BARS,
        "minimum_directional_trades": MIN_DIRECTIONAL_BACKTEST_TRADES,
        "total_trades": 0, "wins": 0, "losses": 0, "win_rate_pct": None,
        "confidence_score": 0,
        "by_direction": {
            "LONG": direction_stats(0, 0),
            "SHORT": direction_stats(0, 0),
        },
        "same_bar_priority": "STOP_FIRST",
        "time_expiry": "LOSS",
        "max_entries_per_utc_day": 2,
    }
    bars = list(execution_bars or [])
    if len(bars) < MIN_BACKTEST_BARS:
        return {**empty, "status": "INSUFFICIENT_HISTORY", "bars": len(bars)}

    required = (
        "timestamp_ms", "bid_open", "bid_high", "bid_low", "bid_close",
        "ask_open", "ask_high", "ask_low", "ask_close",
    )
    previous_timestamp = None
    segments: list[list[dict[str, Any]]] = []
    segment_start = 0
    for bar_index, bar in enumerate(bars):
        try:
            timestamp = int(bar["timestamp_ms"])
            bid = [float(bar[key]) for key in required[1:5]]
            ask = [float(bar[key]) for key in required[5:9]]
        except (KeyError, TypeError, ValueError, OverflowError):
            return {**empty, "status": "INVALID_HISTORY", "bars": len(bars)}
        if timestamp <= 0 or (previous_timestamp is not None and timestamp <= previous_timestamp):
            return {**empty, "status": "INVALID_HISTORY", "bars": len(bars)}
        if (not all(math.isfinite(value) and value > 0 for value in bid + ask)
                or bid[1] < max(bid[0], bid[2], bid[3])
                or bid[2] > min(bid[0], bid[1], bid[3])
                or ask[1] < max(ask[0], ask[2], ask[3])
                or ask[2] > min(ask[0], ask[1], ask[3])):
            return {**empty, "status": "INVALID_HISTORY", "bars": len(bars)}
        if any(ask_value <= bid_value for bid_value, ask_value in zip(bid, ask)):
            return {**empty, "status": "INVALID_HISTORY", "bars": len(bars)}
        if previous_timestamp is not None:
            delta = timestamp - previous_timestamp
            weekend_gap = (
                ASSET_CLASS.get(symbol) in {"FOREX", "METAL"}
                and 2 * 86_400_000 <= delta <= 3 * 86_400_000
            )
            if delta != M15_DURATION_MS and not weekend_gap:
                # Never synthesize the missing interval: restart the sample after the gap.
                segment = bars[segment_start:bar_index]
                if len(segment) >= 80:
                    segments.append(segment)
                segment_start = bar_index
        previous_timestamp = timestamp
    final_segment = bars[segment_start:]
    if len(final_segment) >= 80:
        segments.append(final_segment)
    if not segments:
        return {**empty, "status": "INSUFFICIENT_HISTORY", "bars": len(bars), "valid_segments": 0}

    wins = {"LONG": 0, "SHORT": 0}
    losses = {"LONG": 0, "SHORT": 0}
    entries_per_day: dict[int, int] = {}
    evaluated_bars = 0
    for segment in segments:
        mids = _midpoint_execution_bars(segment)
        if len(mids) != len(segment):
            return {**empty, "status": "INVALID_HISTORY", "bars": len(bars)}
        evaluated_bars += len(segment)
        setups = _directional_setups(mids)
        index = 55
        while index + BACKTEST_HORIZON_BARS < len(segment):
            direction = setups[index]
            if direction == "WAIT":
                index += 1
                continue
            day_key = int(segment[index]["timestamp_ms"]) // 86_400_000
            if entries_per_day.get(day_key, 0) >= 2:
                index += 1
                continue

            sample = mids[max(0, index - 14):index + 1]
            atr = _series_atr(sample)
            if atr is None:
                index += 1
                continue
            swing = segment[max(0, index - 4):index + 1]
            entry_bar = segment[index + 1]
            if direction == "LONG":
                entry = float(entry_bar["ask_open"])
                stop = min(float(row["bid_low"]) for row in swing) - 0.25 * atr
                risk = entry - stop
                target = entry + 2.0 * risk
            else:
                entry = float(entry_bar["bid_open"])
                stop = max(float(row["ask_high"]) for row in swing) + 0.25 * atr
                risk = stop - entry
                target = entry - 2.0 * risk
            if not all(math.isfinite(value) for value in (entry, stop, risk, target)) or risk <= 0:
                index += 1
                continue

            entries_per_day[day_key] = entries_per_day.get(day_key, 0) + 1
            outcome = "LOSS"
            exit_index = index + BACKTEST_HORIZON_BARS
            for future_index in range(index + 1, index + BACKTEST_HORIZON_BARS + 1):
                future = segment[future_index]
                if direction == "LONG":
                    stop_hit = float(future["bid_low"]) <= stop
                    target_hit = float(future["bid_high"]) >= target
                else:
                    stop_hit = float(future["ask_high"]) >= stop
                    target_hit = float(future["ask_low"]) <= target
                if stop_hit:
                    outcome = "LOSS"  # conservative when both stop and target touch in one M15 bar
                    exit_index = future_index
                    break
                if target_hit:
                    outcome = "WIN"
                    exit_index = future_index
                    break
            if outcome == "WIN":
                wins[direction] += 1
            else:
                losses[direction] += 1
            index = exit_index + 1

    directional = {
        direction: direction_stats(wins[direction], losses[direction])
        for direction in ("LONG", "SHORT")
    }
    total_wins = sum(wins.values())
    total_losses = sum(losses.values())
    total = total_wins + total_losses
    total_stats = direction_stats(total_wins, total_losses)
    ready = any(
        stats["trades"] >= MIN_DIRECTIONAL_BACKTEST_TRADES
        and stats["confidence_score"] >= MIN_CALIBRATED_CONFIDENCE
        for stats in directional.values()
    )
    return {
        **empty,
        "status": "CALIBRATED" if ready else (
            "INSUFFICIENT_DIRECTIONAL_SAMPLE"
            if any(stats["trades"] < MIN_DIRECTIONAL_BACKTEST_TRADES for stats in directional.values())
            else "CONFIDENCE_BELOW_70"
        ),
        "bars": len(bars),
        "valid_segments": len(segments),
        "evaluated_bars": evaluated_bars,
        "total_trades": total,
        "wins": total_wins,
        "losses": total_losses,
        "win_rate_pct": total_stats["win_rate_pct"],
        "confidence_score": total_stats["confidence_score"],
        "by_direction": directional,
        "sample_start_ms": int(bars[0]["timestamp_ms"]),
        "sample_end_ms": int(bars[-1]["timestamp_ms"]),
    }


def offset_is_fresh(updated_ms: int, now_ms: int) -> bool:
    return updated_ms > 0 and 0 <= now_ms - updated_ms < OFFSET_MAX_AGE_MS


def canonical_symbol(raw: str) -> str:
    compact = "".join(ch for ch in str(raw).upper() if ch.isalnum())
    compact = SYMBOL_ALIASES.get(compact, compact)
    for symbol in SUPPORTED_SYMBOLS:
        if compact == symbol or compact.startswith(symbol):
            return symbol
    return ""


def normalize_quote(symbol: str, bid: float, ask: float, *, inverse: bool = False) -> tuple[float, float]:
    if not all(math.isfinite(v) and v > 0 for v in (bid, ask)) or ask < bid:
        raise ValueError("INVALID_BID_ASK")
    if inverse:
        bid, ask = 1.0 / ask, 1.0 / bid
    if not math.isfinite(bid) or not math.isfinite(ask) or ask < bid:
        raise ValueError("INVALID_NORMALIZED_QUOTE")
    return bid, ask


@dataclass(frozen=True)
class SourceQuote:
    symbol: str
    source: str
    bid: float
    ask: float
    timestamp_ms: int
    received_ms: int
    mark_price: float | None = None

    @property
    def mid(self) -> float:
        return (self.bid + self.ask) / 2.0


class MarketEngineUnavailable(RuntimeError):
    pass


class MarketEngineConflict(RuntimeError):
    pass


class DestinedFXMarketEngine:
    """Owns public WS connections, validation, offset calibration, candles and analysis."""

    def __init__(self, storage_path: str):
        self.storage_path = storage_path
        self._lock = threading.RLock()
        self._quotes: dict[str, dict[str, SourceQuote]] = defaultdict(dict)
        self._partial: dict[tuple[str, str], dict[str, Any]] = defaultdict(dict)
        self._raw_latest: dict[str, SourceQuote] = {}
        self._latest: dict[str, dict[str, Any]] = {}
        self._offsets: dict[str, tuple[float, int]] = {}
        self._closed: dict[tuple[str, str], deque[dict[str, Any]]] = {}
        self._m15_exec_closed: dict[str, deque[dict[str, Any]]] = {}
        self._m15_exec_forming: dict[str, dict[str, Any]] = {}
        self._forming: dict[tuple[str, str], dict[str, Any]] = {}
        self._subscribers: dict[str, set[asyncio.Queue]] = defaultdict(set)
        self._analysis_cache: dict[str, tuple[str, int, dict[str, Any]]] = {}
        # Same-tick analysis reuse avoids rerunning indicators for 5 seconds;
        # a new accepted tick automatically creates a different cache key.
        self._snapshot_analysis_cache: dict[tuple[str, str, int], tuple[int, dict[str, Any]]] = {}
        self._tasks: list[asyncio.Task] = []
        self._stopping = False
        self._last_latency_log_ms = 0
        self._db = sqlite3.connect(self.storage_path, check_same_thread=False)
        self._db.execute("PRAGMA journal_mode=WAL")
        self._db.execute("PRAGMA synchronous=NORMAL")
        self._db.executescript("""
            CREATE TABLE IF NOT EXISTS market_engine_offsets(
                symbol TEXT PRIMARY KEY, offset REAL NOT NULL, updated_ms INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS market_engine_candles(
                symbol TEXT NOT NULL, timeframe TEXT NOT NULL, timestamp_ms INTEGER NOT NULL,
                open REAL NOT NULL, high REAL NOT NULL, low REAL NOT NULL, close REAL NOT NULL,
                volume REAL NOT NULL DEFAULT 0, complete INTEGER NOT NULL,
                updated_ms INTEGER NOT NULL,
                PRIMARY KEY(symbol,timeframe,timestamp_ms)
            );
            CREATE INDEX IF NOT EXISTS idx_market_engine_candles_recent
                ON market_engine_candles(symbol,timeframe,timestamp_ms DESC);
            CREATE TABLE IF NOT EXISTS market_engine_m15_execution_candles(
                symbol TEXT NOT NULL, timestamp_ms INTEGER NOT NULL,
                bid_open REAL NOT NULL, bid_high REAL NOT NULL, bid_low REAL NOT NULL, bid_close REAL NOT NULL,
                ask_open REAL NOT NULL, ask_high REAL NOT NULL, ask_low REAL NOT NULL, ask_close REAL NOT NULL,
                tick_count INTEGER NOT NULL, updated_ms INTEGER NOT NULL,
                PRIMARY KEY(symbol,timestamp_ms)
            );
            CREATE INDEX IF NOT EXISTS idx_market_engine_m15_execution_recent
                ON market_engine_m15_execution_candles(symbol,timestamp_ms DESC);
        """)
        self._load_state()

    def _load_state(self) -> None:
        now_ms = int(time.time() * 1000)
        for symbol, offset, updated_ms in self._db.execute(
            "SELECT symbol,offset,updated_ms FROM market_engine_offsets"
        ):
            if symbol in SUPPORTED_SYMBOLS and offset_is_fresh(int(updated_ms), now_ms):
                self._offsets[symbol] = (float(offset), int(updated_ms))
        for symbol, timeframe in self._db.execute(
            "SELECT DISTINCT symbol,timeframe FROM market_engine_candles"
        ):
            limit = BACKTEST_HISTORY_BARS - 1 if timeframe == "M15" else 499
            rows = self._db.execute(
                """SELECT timestamp_ms,open,high,low,close,volume,complete
                   FROM market_engine_candles WHERE symbol=? AND timeframe=?
                   ORDER BY timestamp_ms DESC LIMIT ?""", (symbol, timeframe, limit)
            ).fetchall()
            self._closed[(symbol, timeframe)] = deque(
                [self._candle_dict(row) for row in reversed(rows)], maxlen=limit
            )
        for symbol, in self._db.execute(
            "SELECT DISTINCT symbol FROM market_engine_m15_execution_candles"
        ):
            rows = self._db.execute(
                """SELECT timestamp_ms,bid_open,bid_high,bid_low,bid_close,
                          ask_open,ask_high,ask_low,ask_close,tick_count
                   FROM market_engine_m15_execution_candles WHERE symbol=?
                   ORDER BY timestamp_ms DESC LIMIT ?""",
                (symbol, BACKTEST_HISTORY_BARS - 1),
            ).fetchall()
            self._m15_exec_closed[symbol] = deque([
                {
                    "timestamp_ms": int(row[0]), "bid_open": float(row[1]),
                    "bid_high": float(row[2]), "bid_low": float(row[3]), "bid_close": float(row[4]),
                    "ask_open": float(row[5]), "ask_high": float(row[6]), "ask_low": float(row[7]),
                    "ask_close": float(row[8]), "tick_count": int(row[9]),
                } for row in reversed(rows)
            ], maxlen=BACKTEST_HISTORY_BARS - 1)

    @staticmethod
    def _candle_dict(row: tuple[Any, ...]) -> dict[str, Any]:
        return {
            "timestamp_ms": int(row[0]), "open": float(row[1]), "high": float(row[2]),
            "low": float(row[3]), "close": float(row[4]), "volume": float(row[5]),
            "complete": bool(row[6]),
        }

    async def start(self) -> None:
        if self._tasks:
            return
        self._stopping = False
        self._tasks = [asyncio.create_task(self._biquote_loop(), name="biquote-signalr-feed")]

    async def stop(self) -> None:
        self._stopping = True
        tasks, self._tasks = self._tasks, []
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        # Keep the connection open across repeated FastAPI lifespan cycles in tests;
        # the process closes it naturally on shutdown.
        with self._lock:
            self._db.commit()

    async def _biquote_loop(self) -> None:
        async for tick in iter_live_ticks():
            if self._stopping:
                return
            received_ms = int(time.time() * 1000)
            self.ingest_source_quote(
                tick["symbol"], "biquote", tick["bid"], tick["ask"],
                timestamp_ms=tick["timestamp_ms"], received_ms=received_ms,
            )

    def ingest_source_quote(self, symbol: str, source: str, bid: float, ask: float, *,
                            timestamp_ms: int, received_ms: int,
                            mark_price: float | None = None,
                            validation_now_ms: int | None = None) -> bool:
        symbol = canonical_symbol(symbol)
        if not symbol or source != "biquote":
            return False
        try:
            bid, ask = normalize_quote(symbol, float(bid), float(ask))
            timestamp_ms = int(timestamp_ms); received_ms = int(received_ms)
        except (ValueError, TypeError, OverflowError):
            return False
        age_ms = received_ms - timestamp_ms
        if timestamp_ms <= 0 or received_ms <= 0 or age_ms < -MAX_FUTURE_SKEW_MS or age_ms > MAX_TICK_AGE_MS:
            return False
        if mark_price is not None and (not math.isfinite(mark_price) or mark_price <= 0):
            mark_price = None
        quote = SourceQuote(symbol, source, bid, ask, timestamp_ms, received_ms, mark_price)
        with self._lock:
            self._quotes[symbol][source] = quote
            now_ms = int(time.time() * 1000) if validation_now_ms is None else int(validation_now_ms)
            fresh = [
                item for item in self._quotes[symbol].values()
                if item.source == "biquote"
                and 0 <= now_ms - item.received_ms <= MAX_TICK_AGE_MS
                and 0 <= now_ms - item.timestamp_ms <= MAX_TICK_AGE_MS
            ]
            if not fresh:
                return False
            selected = max(fresh, key=lambda item: item.received_ms)
            self._raw_latest[symbol] = selected
            offset, offset_at = (0.0, 0)
            offset_valid = False
            applied_offset = 0.0
            display_bid = selected.bid + applied_offset
            display_ask = selected.ask + applied_offset
            display_mid = selected.mid + applied_offset
            if min(display_bid, display_ask, display_mid) <= 0:
                return False
            self._latest[symbol] = {
                "symbol": symbol, "bid": display_bid, "ask": display_ask,
                "mid": display_mid, "mark_price": (
                    selected.mark_price + applied_offset if selected.mark_price else display_mid
                ),
                "timestamp_ms": selected.timestamp_ms,
                "received_ms": selected.received_ms,
                "offset": applied_offset,
                "offset_at_ms": offset_at if offset_valid else 0,
                "broker_synced": bool(offset_valid),
                "age_ms": max(0, now_ms - selected.timestamp_ms),
            }
            self._update_candles_locked(symbol, display_mid, selected.timestamp_ms)
            self._update_m15_execution_locked(symbol, display_bid, display_ask, selected.timestamp_ms)
            if now_ms - self._last_latency_log_ms >= 1_000:
                self._last_latency_log_ms = now_ms
                LOG.info("Market tick accepted age_ms=%d feed_age_ms=%d", self._latest[symbol]["age_ms"], max(0, now_ms - selected.timestamp_ms))
            self._notify_locked(symbol)
            return True

    def calibrate(self, symbol: str, broker_bid: float, broker_ask: float,
                  broker_timestamp_ms: int, *, now_ms: int | None = None) -> bool:
        # BIQUOTE is the sole Analyzer quote source; broker quotes never rewrite it.
        return False

    def _update_candles_locked(self, symbol: str, price: float, timestamp_ms: int) -> None:
        for timeframe, duration in TIMEFRAMES_MS.items():
            key = (symbol, timeframe)
            bucket = timestamp_ms - (timestamp_ms % duration)
            current = self._forming.get(key)
            if current and bucket < current["timestamp_ms"]:
                continue
            if current and bucket > current["timestamp_ms"]:
                completed = dict(current)
                completed["complete"] = True
                history_limit = BACKTEST_HISTORY_BARS - 1 if timeframe == "M15" else 499
                self._closed.setdefault(key, deque(maxlen=history_limit)).append(completed)
                self._db.execute(
                    """INSERT OR REPLACE INTO market_engine_candles
                       (symbol,timeframe,timestamp_ms,open,high,low,close,volume,complete,updated_ms)
                       VALUES(?,?,?,?,?,?,?,?,1,?)""",
                    (symbol, timeframe, completed["timestamp_ms"], completed["open"],
                     completed["high"], completed["low"], completed["close"],
                     completed["volume"], timestamp_ms),
                )
                retention = BACKTEST_HISTORY_BARS if timeframe == "M15" else 500
                self._db.execute(
                    """DELETE FROM market_engine_candles WHERE symbol=? AND timeframe=?
                       AND timestamp_ms NOT IN (SELECT timestamp_ms FROM market_engine_candles
                       WHERE symbol=? AND timeframe=? ORDER BY timestamp_ms DESC LIMIT ?)""",
                    (symbol, timeframe, symbol, timeframe, retention),
                )
                self._db.commit()
                current = None
            if current is None:
                current = {
                    "timestamp_ms": bucket, "open": price, "high": price, "low": price,
                    "close": price, "volume": 0.0, "complete": False,
                }
                self._forming[key] = current
            else:
                current["high"] = max(current["high"], price)
                current["low"] = min(current["low"], price)
                current["close"] = price

    def _update_m15_execution_locked(self, symbol: str, bid: float, ask: float, timestamp_ms: int) -> None:
        """Aggregate accepted live BIQUOTE bid/ask ticks into persistent M15 execution bars."""
        bucket = timestamp_ms - (timestamp_ms % M15_DURATION_MS)
        current = self._m15_exec_forming.get(symbol)
        if current is not None and bucket < current["timestamp_ms"]:
            return
        if current is not None and bucket > current["timestamp_ms"]:
            completed = dict(current)
            if completed.get("valid") and int(completed.get("tick_count", 0)) >= 2:
                self._m15_exec_closed.setdefault(
                    symbol, deque(maxlen=BACKTEST_HISTORY_BARS - 1)
                ).append(completed)
                self._db.execute(
                    """INSERT OR REPLACE INTO market_engine_m15_execution_candles
                       (symbol,timestamp_ms,bid_open,bid_high,bid_low,bid_close,
                        ask_open,ask_high,ask_low,ask_close,tick_count,updated_ms)
                       VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                    (
                        symbol, completed["timestamp_ms"], completed["bid_open"],
                        completed["bid_high"], completed["bid_low"], completed["bid_close"],
                        completed["ask_open"], completed["ask_high"], completed["ask_low"],
                        completed["ask_close"], completed["tick_count"], timestamp_ms,
                    ),
                )
                self._db.execute(
                    """DELETE FROM market_engine_m15_execution_candles WHERE symbol=?
                       AND timestamp_ms NOT IN (
                           SELECT timestamp_ms FROM market_engine_m15_execution_candles
                           WHERE symbol=? ORDER BY timestamp_ms DESC LIMIT ?
                       )""",
                    (symbol, symbol, BACKTEST_HISTORY_BARS),
                )
                self._db.commit()
            current = None
        if current is None:
            current = {
                "timestamp_ms": bucket,
                "bid_open": bid, "bid_high": bid, "bid_low": bid, "bid_close": bid,
                "ask_open": ask, "ask_high": ask, "ask_low": ask, "ask_close": ask,
                "tick_count": 1,
                "valid": timestamp_ms - bucket <= 30_000,
            }
            self._m15_exec_forming[symbol] = current
            return
        current["bid_high"] = max(current["bid_high"], bid)
        current["bid_low"] = min(current["bid_low"], bid)
        current["bid_close"] = bid
        current["ask_high"] = max(current["ask_high"], ask)
        current["ask_low"] = min(current["ask_low"], ask)
        current["ask_close"] = ask
        current["tick_count"] += 1

    def _snapshot_locked(self, symbol: str, timeframe: str, now_ms: int) -> dict[str, Any] | None:
        latest = self._latest.get(symbol)
        if not latest:
            return None
        age_ms = now_ms - int(latest["timestamp_ms"])
        if age_ms < 0 or age_ms > MAX_TICK_AGE_MS:
            return None
        key = (symbol, timeframe)
        closed = list(self._closed.get(key, ()))
        forming = self._forming.get(key)
        candles = closed + ([dict(forming)] if forming else [])
        candles = candles[-500:]
        values = [float(c["close"]) for c in candles]
        ema20 = self._ema(values, 20)
        rsi14 = self._rsi(values, 14)
        recent = candles[-20:]
        offset_age = now_ms - int(latest.get("offset_at_ms") or 0) if latest.get("offset_at_ms") else None
        offset_fresh = offset_age is not None and offset_age < OFFSET_MAX_AGE_MS
        return {
            "type": "market",
            "symbol": symbol,
            "timeframe": timeframe,
            "bid": float(latest["bid"]),
            "ask": float(latest["ask"]),
            "mid": float(latest["mid"]),
            "mark_price": float(latest["mark_price"]),
            "spread": float(latest["ask"] - latest["bid"]),
            "timestamp_ms": int(latest["timestamp_ms"]),
            "age_ms": age_ms,
            "offset": float(latest["offset"]),
            "offset_age_ms": offset_age,
            "broker_synced": bool(latest["broker_synced"] and offset_fresh),
            "status": "LIVE",
            "source_hidden": True,
            "candles": candles,
            "support": min((float(c["low"]) for c in recent), default=None),
            "resistance": max((float(c["high"]) for c in recent), default=None),
            "ema20": ema20,
            "rsi14": rsi14,
            "tick_size": PIP_SIZE[symbol] / 10.0,
        }

    @staticmethod
    def _ema(values: list[float], period: int) -> float | None:
        if len(values) < period:
            return None
        alpha = 2.0 / (period + 1.0)
        value = sum(values[:period]) / period
        for item in values[period:]:
            value = alpha * item + (1.0 - alpha) * value
        return value

    @staticmethod
    def _rsi(values: list[float], period: int) -> float | None:
        if len(values) <= period:
            return None
        changes = [b - a for a, b in zip(values, values[1:])]
        gains = sum(max(change, 0.0) for change in changes[-period:]) / period
        losses = sum(max(-change, 0.0) for change in changes[-period:]) / period
        if losses == 0:
            return 100.0 if gains > 0 else 50.0
        return 100.0 - (100.0 / (1.0 + gains / losses))

    def snapshot(self, symbol: str, timeframe: str = "M15",
                 *, now_ms: int | None = None) -> dict[str, Any] | None:
        symbol = canonical_symbol(symbol)
        timeframe = str(timeframe).upper()
        if symbol not in SUPPORTED_SYMBOLS or timeframe not in TIMEFRAMES_MS:
            return None
        with self._lock:
            result = self._snapshot_locked(symbol, timeframe, int(now_ms or time.time() * 1000))
            return dict(result) if result else None

    def analyze(self, symbol: str, timeframe: str, request_id: str,
                broker_snapshot: dict[str, Any] | None = None) -> dict[str, Any]:
        symbol = canonical_symbol(symbol)
        timeframe = str(timeframe).upper()
        if symbol not in SUPPORTED_SYMBOLS or timeframe not in TIMEFRAMES_MS:
            raise ValueError("UNSUPPORTED_SYMBOL_OR_TIMEFRAME")
        if not isinstance(request_id, str) or not request_id.strip() or len(request_id) > 64:
            raise ValueError("INVALID_REQUEST_ID")
        now_ms = int(time.time() * 1000)
        cache_key = request_id.strip()
        quote_identity = ""
        if broker_snapshot is not None:
            if not isinstance(broker_snapshot, dict):
                raise MarketEngineUnavailable("BROKER_SNAPSHOT_INVALID")
            try:
                quote_identity = "|".join(str(broker_snapshot[key]) for key in ("timestamp_ms", "bid", "ask"))
            except KeyError:
                raise MarketEngineUnavailable("BROKER_SNAPSHOT_INVALID")
        identity = hashlib.sha256(f"{symbol}|{timeframe}|{quote_identity}".encode()).hexdigest()
        with self._lock:
            cached = self._analysis_cache.get(cache_key)
            if cached:
                if cached[0] != identity:
                    raise MarketEngineConflict("REQUEST_ID_REUSED")
                return dict(cached[2])
            if broker_snapshot is not None:
                snap = dict(broker_snapshot)
                numeric = ("bid", "ask", "mid", "timestamp_ms", "age_ms", "tick_size")
                if (snap.get("symbol") != symbol or snap.get("timeframe") != timeframe or
                    not all(isinstance(snap.get(key), (int, float)) and
                            math.isfinite(float(snap[key])) for key in numeric) or
                    snap["bid"] <= 0 or snap["ask"] < snap["bid"] or
                    snap["mid"] <= 0 or snap["age_ms"] < 0 or
                    snap["age_ms"] > MAX_TICK_AGE_MS or snap["tick_size"] <= 0 or
                    not isinstance(snap.get("candles"), list)):
                    raise MarketEngineUnavailable("BROKER_SNAPSHOT_INVALID_OR_STALE")
                candles = [c for c in snap["candles"] if isinstance(c, dict) and c.get("complete") is True]
                if len(candles) < 80:
                    raise MarketEngineUnavailable("BROKER_CANDLE_HISTORY_INSUFFICIENT")
                snap["candles"] = candles
                snapshot_cache_key = None
            else:
                snap = self.snapshot(symbol, timeframe, now_ms=now_ms)
                if not snap or snap["age_ms"] > MAX_TICK_AGE_MS:
                    raise MarketEngineUnavailable("NO_FRESH_MARKET_TICK")
                snapshot_cache_key = (symbol, timeframe, int(snap["timestamp_ms"]))
                snapshot_cached = self._snapshot_analysis_cache.get(snapshot_cache_key)
                if snapshot_cached and 0 <= now_ms - snapshot_cached[0] <= 5_000:
                    cached_result = dict(snapshot_cached[1])
                    self._analysis_cache[cache_key] = (identity, now_ms, cached_result)
                    return cached_result
                candles = [c for c in snap["candles"] if c["complete"]]
            if len(candles) < 80:
                result = {
                    "symbol": symbol, "timeframe": timeframe, "direction": "WAIT",
                    "state": "DATA_UNAVAILABLE", "confidence_score": 0,
                    "entry": None, "stop_loss": None, "take_profit": None,
                    "reward_to_risk": None, "reason": "BUILDING_CLOSED_CANDLE_HISTORY",
                    "evidence": [], "price_used": snap["mid"],
                }
            else:
                duration = TIMEFRAMES_MS[timeframe]
                max_age_ms = max(duration * 4, 3 * 24 * 60 * 60 * 1000)
                rows = [{
                    "timestamp_ms": int(c["timestamp_ms"]), "open": float(c["open"]),
                    "high": float(c["high"]), "low": float(c["low"]),
                    "close": float(c["close"]), "volume": float(c["volume"]),
                    "complete": True, "source": "MT5_TERMINAL" if broker_snapshot is not None else "MARKET_ENGINE",
                    "retrieved_at_ms": now_ms,
                } for c in candles[-500:]]
                payload = {
                    "symbol": symbol, "timeframe": timeframe,
                    "strategy_id": "smc-confluence-1.0.0",
                    "source": "MARKET_ENGINE", "now_ms": now_ms,
                    "provider_retrieved_at_ms": now_ms,
                    "max_candle_age_ms": max_age_ms,
                    "asset_class": ASSET_CLASS[symbol],
                    "allow_session_gaps": ASSET_CLASS[symbol] in {"FOREX", "METAL"},
                    "quote_bid": snap["bid"], "quote_ask": snap["ask"],
                    "candles": rows,
                }
                result = json.loads(analyze_json(json.dumps(payload, separators=(",", ":"))))
            base_direction = str(result.get("direction", "WAIT")).upper()
            entry = result.get("entry")
            stop = result.get("stop_loss")
            risk = (float(entry) - float(stop)) if base_direction == "LONG" and entry is not None and stop is not None else (
                (float(stop) - float(entry)) if base_direction == "SHORT" and entry is not None and stop is not None else None
            )
            take_profit_2 = (
                float(entry) + 3.0 * risk if base_direction == "LONG" and risk is not None and risk > 0 else
                float(entry) - 3.0 * risk if base_direction == "SHORT" and risk is not None and risk > 0 else None
            )
            execution_bars = list(self._m15_exec_closed.get(symbol, ()))
            backtest = _walk_forward_backtest(symbol, execution_bars)
            midpoint_bars = _midpoint_execution_bars(execution_bars)
            live_setup = (
                _directional_setup(midpoint_bars, len(midpoint_bars) - 1)
                if midpoint_bars else "WAIT"
            )
            directional_stats = backtest["by_direction"].get(base_direction, {})
            directional_trades = int(directional_stats.get("trades") or 0)
            calibrated_score = int(directional_stats.get("confidence_score") or 0)
            calibrated = bool(
                base_direction in ("LONG", "SHORT")
                and live_setup == base_direction
                and directional_trades >= MIN_DIRECTIONAL_BACKTEST_TRADES
                and calibrated_score >= MIN_CALIBRATED_CONFIDENCE
            )
            if base_direction not in ("LONG", "SHORT"):
                rejection_reason = str(result.get("reason") or "NO_CONFIRMED_STRUCTURE")
            elif live_setup == "WAIT":
                rejection_reason = "TREND_MOMENTUM_STRUCTURE_DISAGREE"
            elif live_setup != base_direction:
                rejection_reason = "STRATEGY_STRUCTURE_MISMATCH"
            elif directional_trades < MIN_DIRECTIONAL_BACKTEST_TRADES:
                rejection_reason = "BACKTEST_INSUFFICIENT_DIRECTIONAL_SAMPLE"
            elif calibrated_score < MIN_CALIBRATED_CONFIDENCE:
                rejection_reason = "BACKTEST_CONFIDENCE_BELOW_70"
            else:
                rejection_reason = str(result.get("reason") or "CALIBRATED_SETUP")

            if not calibrated:
                result.update({
                    "state": "WAITING",
                    "direction": "WAIT",
                    "entry": None, "stop_loss": None, "take_profit": None,
                    "take_profit_2": None, "reward_to_risk": None,
                    "confidence_score": 0,
                    "reason": rejection_reason,
                })
            else:
                result.update({
                    "direction": base_direction,
                    "confidence_score": calibrated_score,
                    "reason": "TREND_MOMENTUM_STRUCTURE_CONFIRMED_AND_BACKTEST_CALIBRATED",
                })
            result.update({
                "symbol": symbol, "timeframe": timeframe,
                "take_profit_2": take_profit_2 if calibrated else None,
                "price_used": snap["mid"],
                "chart_price": snap["candles"][-1]["close"] if snap["candles"] else snap["mid"],
                "timestamp_ms": snap["timestamp_ms"],
                "analyzed_at_ms": now_ms,
                "tick_age_ms": snap["age_ms"],
                "tick_size": snap["tick_size"],
                "broker_synced": snap["broker_synced"],
                "backtest": backtest,
                "confidence_calibrated": calibrated,
                "backtest_win_rate_pct": directional_stats.get("win_rate_pct"),
                "backtest_trade_count": directional_trades,
                "backtest_confidence_score": calibrated_score,
                "live_setup_direction": live_setup,
                "confidence_method": "95_PERCENT_WILSON_LOWER_BOUND",
                "calibration_status": "CALIBRATED" if calibrated else backtest["status"],
                "executable": False,
                "source_hidden": True,
            })
            # Confidence is assigned only from the spread-aware M15 walk-forward sample above.
            self._analysis_cache[cache_key] = (identity, now_ms, dict(result))
            if broker_snapshot is None and snapshot_cache_key is not None:
                self._snapshot_analysis_cache[snapshot_cache_key] = (now_ms, dict(result))
            for key, value in list(self._snapshot_analysis_cache.items()):
                if now_ms - value[0] > 5_000:
                    self._snapshot_analysis_cache.pop(key, None)
            for key, value in list(self._analysis_cache.items()):
                if now_ms - value[1] > 10 * 60 * 1000:
                    self._analysis_cache.pop(key, None)
            return result


    def calibration_status(self, symbol: str) -> dict[str, Any]:
        symbol = canonical_symbol(symbol)
        if symbol not in SUPPORTED_SYMBOLS:
            raise ValueError("UNSUPPORTED_SYMBOL")
        with self._lock:
            rows = list(self._m15_exec_closed.get(symbol, ()))
            forming = self._m15_exec_forming.get(symbol)
            latest = self._latest.get(symbol)
            now_ms = int(time.time() * 1000)
            backtest = _walk_forward_backtest(symbol, rows)
            directions = backtest.get("by_direction", {})
            calibrated_directions = [
                direction for direction in ("LONG", "SHORT")
                if int(directions.get(direction, {}).get("trades") or 0) >= MIN_DIRECTIONAL_BACKTEST_TRADES
                and int(directions.get(direction, {}).get("confidence_score") or 0) >= MIN_CALIBRATED_CONFIDENCE
            ]
            return {
                "symbol": symbol,
                "timeframe": "M15",
                "completed_bars": len(rows),
                "forming_bar": bool(forming),
                "minimum_bars_for_backtest": MIN_BACKTEST_BARS,
                "minimum_directional_trades": MIN_DIRECTIONAL_BACKTEST_TRADES,
                "minimum_calibrated_confidence": MIN_CALIBRATED_CONFIDENCE,
                "backtest_status": backtest.get("status"),
                "valid_segments": backtest.get("valid_segments", 0),
                "evaluated_bars": backtest.get("evaluated_bars", 0),
                "total_trades": backtest.get("total_trades", 0),
                "win_rate_pct": backtest.get("win_rate_pct"),
                "by_direction": directions,
                "calibrated_directions": calibrated_directions,
                "collector_task_active": any(not task.done() for task in self._tasks),
                "last_tick_age_ms": (
                    max(0, now_ms - int(latest["timestamp_ms"])) if latest else None
                ),
            }

    def subscribe(self, symbol: str, timeframe: str = "M15") -> asyncio.Queue:
        symbol = canonical_symbol(symbol)
        if symbol not in SUPPORTED_SYMBOLS or timeframe not in TIMEFRAMES_MS:
            raise ValueError("UNSUPPORTED_SYMBOL_OR_TIMEFRAME")
        queue: asyncio.Queue = asyncio.Queue(maxsize=1)
        self._subscribers[symbol].add(queue)
        snap = self.snapshot(symbol, timeframe)
        if snap:
            queue.put_nowait(snap)
        return queue

    def unsubscribe(self, symbol: str, queue: asyncio.Queue) -> None:
        symbol = canonical_symbol(symbol)
        self._subscribers[symbol].discard(queue)

    def _notify_locked(self, symbol: str) -> None:
        for queue in tuple(self._subscribers.get(symbol, ())):
            try:
                snap = self._snapshot_locked(symbol, "M15", int(time.time() * 1000))
                if snap is None:
                    continue
                if queue.full():
                    queue.get_nowait()
                queue.put_nowait(snap)
            except (asyncio.QueueEmpty, asyncio.QueueFull):
                continue

    async def stream(self, symbol: str, timeframe: str = "M15"):
        symbol = canonical_symbol(symbol)
        queue = self.subscribe(symbol, timeframe)
        try:
            while True:
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=0.5)
                    # The client requested timeframe-specific candles; rebuild the snapshot
                    # for that timeframe while retaining the same accepted live tick.
                    snapshot = self.snapshot(symbol, timeframe)
                    if snapshot:
                        yield snapshot
                    else:
                        yield {"type": "heartbeat", "symbol": symbol,
                               "timestamp_ms": int(time.time() * 1000), "age_ms": MAX_TICK_AGE_MS + 1}
                except asyncio.TimeoutError:
                    snapshot = self.snapshot(symbol, timeframe)
                    yield snapshot or {
                        "type": "heartbeat", "symbol": symbol,
                        "timestamp_ms": int(time.time() * 1000), "age_ms": MAX_TICK_AGE_MS + 1,
                    }
        finally:
            self.unsubscribe(symbol, queue)

    def close(self) -> None:
        with self._lock:
            if getattr(self, "_db", None) is not None:
                self._db.commit()
                self._db.close()
                self._db = None

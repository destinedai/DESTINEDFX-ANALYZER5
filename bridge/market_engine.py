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
MAX_TICK_AGE_MS = 1_500
MAX_FUTURE_SKEW_MS = 0
OFFSET_MAX_AGE_MS = 30_000
TIMEFRAMES_MS = {
    "M1": 60_000, "M5": 300_000, "M15": 900_000, "M30": 1_800_000,
    "H1": 3_600_000, "H4": 14_400_000, "D1": 86_400_000, "W1": 604_800_000,
}
SUPPORTED_SYMBOLS = set(BIQUOTE_SYMBOLS)
SYMBOL_ALIASES = {"NAS100": "US100", "SPX500": "US500"}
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
            rows = self._db.execute(
                """SELECT timestamp_ms,open,high,low,close,volume,complete
                   FROM market_engine_candles WHERE symbol=? AND timeframe=?
                   ORDER BY timestamp_ms DESC LIMIT 499""", (symbol, timeframe)
            ).fetchall()
            self._closed[(symbol, timeframe)] = deque(
                [self._candle_dict(row) for row in reversed(rows)], maxlen=499
            )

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
                            mark_price: float | None = None) -> bool:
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
            now_ms = int(time.time() * 1000)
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
            self._update_candles_locked(symbol, display_mid, selected.received_ms)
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
            if current and current["timestamp_ms"] != bucket:
                completed = dict(current)
                completed["complete"] = True
                self._closed.setdefault(key, deque(maxlen=499)).append(completed)
                self._db.execute(
                    """INSERT OR REPLACE INTO market_engine_candles
                       (symbol,timeframe,timestamp_ms,open,high,low,close,volume,complete,updated_ms)
                       VALUES(?,?,?,?,?,?,?,?,1,?)""",
                    (symbol, timeframe, completed["timestamp_ms"], completed["open"],
                     completed["high"], completed["low"], completed["close"],
                     completed["volume"], timestamp_ms),
                )
                self._db.execute(
                    """DELETE FROM market_engine_candles WHERE symbol=? AND timeframe=?
                       AND timestamp_ms NOT IN (SELECT timestamp_ms FROM market_engine_candles
                       WHERE symbol=? AND timeframe=? ORDER BY timestamp_ms DESC LIMIT 500)""",
                    (symbol, timeframe, symbol, timeframe),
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

    def analyze(self, symbol: str, timeframe: str, request_id: str) -> dict[str, Any]:
        symbol = canonical_symbol(symbol)
        timeframe = str(timeframe).upper()
        if symbol not in SUPPORTED_SYMBOLS or timeframe not in TIMEFRAMES_MS:
            raise ValueError("UNSUPPORTED_SYMBOL_OR_TIMEFRAME")
        if not isinstance(request_id, str) or not request_id.strip() or len(request_id) > 64:
            raise ValueError("INVALID_REQUEST_ID")
        now_ms = int(time.time() * 1000)
        cache_key = request_id.strip()
        identity = hashlib.sha256(f"{symbol}|{timeframe}".encode()).hexdigest()
        with self._lock:
            cached = self._analysis_cache.get(cache_key)
            if cached:
                if cached[0] != identity:
                    raise MarketEngineConflict("REQUEST_ID_REUSED")
                return dict(cached[2])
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
            if len(candles) < 22:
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
                    "complete": True, "source": "MARKET_ENGINE",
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
            direction = str(result.get("direction", "WAIT")).upper()
            entry = result.get("entry")
            stop = result.get("stop_loss")
            risk = (float(entry) - float(stop)) if direction == "LONG" and entry is not None and stop is not None else (
                (float(stop) - float(entry)) if direction == "SHORT" and entry is not None and stop is not None else None
            )
            take_profit_2 = (
                float(entry) + 3.0 * risk if direction == "LONG" and risk is not None and risk > 0 else
                float(entry) - 3.0 * risk if direction == "SHORT" and risk is not None and risk > 0 else None
            )
            result.update({
                "symbol": symbol, "timeframe": timeframe,
                "take_profit_2": take_profit_2,
                "direction": {"LONG": "LONG", "SHORT": "SHORT"}.get(result.get("direction"), "WAIT"),
                "price_used": snap["mid"],
                "chart_price": snap["candles"][-1]["close"] if snap["candles"] else snap["mid"],
                "timestamp_ms": snap["timestamp_ms"],
                "analyzed_at_ms": now_ms,
                "tick_age_ms": snap["age_ms"],
                "tick_size": snap["tick_size"],
                "broker_synced": snap["broker_synced"],
                "confidence_score": int(result.get("confidence_score") or 0),
                "executable": False,
                "source_hidden": True,
            })
            # Confidence is intentionally zero until an empirical calibration dataset exists.
            self._analysis_cache[cache_key] = (identity, now_ms, dict(result))
            self._snapshot_analysis_cache[snapshot_cache_key] = (now_ms, dict(result))
            for key, value in list(self._snapshot_analysis_cache.items()):
                if now_ms - value[1] > 5_000:
                    self._snapshot_analysis_cache.pop(key, None)
            for key, value in list(self._analysis_cache.items()):
                if now_ms - value[1] > 10 * 60 * 1000:
                    self._analysis_cache.pop(key, None)
            return result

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

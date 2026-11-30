"""Server-side, source-hidden market data engine for the Analyzer.

Only public market streams and an optional owner-configured institutional stream are
used. Provider identifiers stay inside this module; client payloads never include them.
"""
from __future__ import annotations

import asyncio
from collections import defaultdict, deque
from dataclasses import dataclass
import hashlib
import inspect
import json
import logging
import math
import os
import sqlite3
import threading
import time
from typing import Any
from urllib.request import Request, urlopen

import websockets

from quantitative import analyze_json

LOG = logging.getLogger("destinedfx.market")
MAX_TICK_AGE_MS = 2_000
MAX_FUTURE_SKEW_MS = 3_000
MAX_SOURCE_DIVERGENCE = 0.0005
OFFSET_MAX_AGE_MS = 30_000
TIMEFRAMES_MS = {
    "M5": 300_000,
    "M15": 900_000,
    "H1": 3_600_000,
    "H4": 14_400_000,
    "D1": 86_400_000,
}
BYBIT_SYMBOLS = {
    "EURUSD": ("EURUSDUSDT", False),
    "GBPUSD": ("GBPUSDUSDT", False),
    "USDJPY": ("JPYUSDUSDT", True),
    "XAUUSD": ("XAUUSDT", False),
    "XAGUSD": ("XAGUSDT", False),
}
INSTITUTIONAL_SYMBOLS = {
    "AUDUSD", "NZDUSD", "USDCAD", "EURGBP", "EURJPY", "GBPJPY", "USDCHF",
}
SUPPORTED_SYMBOLS = set(BYBIT_SYMBOLS) | INSTITUTIONAL_SYMBOLS
BINANCE_CANDIDATES = {
    "EURUSD": (("EURUSDUSDT", False),),
    "GBPUSD": (("GBPUSDUSDT", False),),
    "USDJPY": (("USDJPYUSDT", False),),
    "XAUUSD": (("XAUUSDT", False),),
    "XAGUSD": (("XAGUSDT", False),),
}
PIP_SIZE = {"EURUSD": 0.0001, "GBPUSD": 0.0001, "USDJPY": 0.01,
            "XAUUSD": 0.01, "XAGUSD": 0.01, "AUDUSD": 0.0001, "NZDUSD": 0.0001,
    "USDCAD": 0.0001, "EURGBP": 0.0001, "EURJPY": 0.01, "GBPJPY": 0.01, "USDCHF": 0.0001}
ASSET_CLASS = {symbol: "FOREX" for symbol in SUPPORTED_SYMBOLS}
ASSET_CLASS.update({"XAUUSD": "METAL", "XAGUSD": "METAL"})


def offset_is_fresh(updated_ms: int, now_ms: int) -> bool:
    return updated_ms > 0 and 0 <= now_ms - updated_ms < OFFSET_MAX_AGE_MS


def canonical_symbol(raw: str) -> str:
    compact = "".join(ch for ch in str(raw).upper() if ch.isalnum())
    aliases = {
        "EURUSD": "EURUSD", "EURUSDUSDT": "EURUSD", "EURUSDT": "EURUSD",
        "GBPUSD": "GBPUSD", "GBPUSDUSDT": "GBPUSD", "GBPUSDT": "GBPUSD",
        "USDJPY": "USDJPY", "USDJPYUSDT": "USDJPY",
        "JPYUSDUSDT": "USDJPY", "JPYUSDT": "USDJPY",
        "XAUUSD": "XAUUSD", "XAUUSDT": "XAUUSD", "XAUUSDUSDT": "XAUUSD",
        "XAGUSD": "XAGUSD", "XAGUSDT": "XAGUSD", "XAGUSDUSDT": "XAGUSD",
        "AUDUSD": "AUDUSD", "AUDUSDUSDT": "AUDUSD",
        "NZDUSD": "NZDUSD", "NZDUSDUSDT": "NZDUSD",
        "USDCAD": "USDCAD", "USDCADUSDT": "USDCAD",
        "EURGBP": "EURGBP", "EURGBPUSDT": "EURGBP",
        "EURJPY": "EURJPY", "EURJPYUSDT": "EURJPY",
        "GBPJPY": "GBPJPY", "GBPJPYUSDT": "GBPJPY",
        "USDCHF": "USDCHF", "USDCHFUSDT": "USDCHF",
    }
    exact = aliases.get(compact)
    if exact:
        return exact
    # Broker symbols may carry suffixes (for example EURUSDm); match only a
    # known canonical prefix, never an arbitrary substring.
    for prefix in ("EURUSD", "GBPUSD", "USDJPY", "XAUUSD", "XAGUSD"):
        if compact.startswith(prefix):
            return prefix
    return ""


def normalize_bybit_market_price(venue_symbol: str, price: float) -> float:
    if not math.isfinite(price) or price <= 0:
        raise ValueError("INVALID_MARK_PRICE")
    if venue_symbol.upper() == "JPYUSDUSDT":
        jpy_usd_usdt = price
        usd_jpy = 1.0 / jpy_usd_usdt
        return usd_jpy
    return price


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

    def __init__(self, storage_path: str, *, institutional_ws_url: str = "",
                 institutional_key: str = ""):
        self.storage_path = storage_path
        self.institutional_ws_url = institutional_ws_url.strip()
        self.institutional_key = institutional_key.strip()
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
        self._tasks = [
            asyncio.create_task(self._bybit_loop(), name="market-fast-lane-a"),
            asyncio.create_task(self._binance_loop(), name="market-fast-lane-b"),
        ]
        if self.institutional_ws_url and self.institutional_key:
            self._tasks.append(asyncio.create_task(
                self._institutional_loop(), name="market-institutional-slot"
            ))
        else:
            LOG.info("Optional institutional feed slot is not configured; public feeds remain enabled")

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

    async def _connect(self, url: str, headers: dict[str, str] | None = None):
        options: dict[str, Any] = {
            "ping_interval": 20, "ping_timeout": 10, "close_timeout": 3,
            "max_size": 1_048_576,
        }
        if headers:
            header_arg = "additional_headers" if "additional_headers" in inspect.signature(websockets.connect).parameters else "extra_headers"
            options[header_arg] = headers
        return await websockets.connect(url, **options)

    async def _bybit_loop(self) -> None:
        delay_s = 0.5
        url = "wss://stream.bybit.com/v5/public/linear"
        topics = [f"tickers.{venue_symbol}" for venue_symbol, _ in BYBIT_SYMBOLS.values()]
        while not self._stopping:
            try:
                async with await self._connect(url) as socket:
                    await socket.send(json.dumps({"op": "subscribe", "args": topics}))
                    delay_s = 0.5
                    async for raw in socket:
                        received_ms = int(time.time() * 1000)
                        try:
                            self.ingest_bybit(json.loads(raw), received_ms=received_ms)
                        except (ValueError, TypeError, KeyError, OverflowError):
                            continue
            except asyncio.CancelledError:
                raise
            except Exception as error:
                LOG.warning("Market stream A reconnecting (%s)", type(error).__name__)
            await asyncio.sleep(delay_s)
            delay_s = min(5.0, delay_s * 1.7)

    def ingest_bybit(self, message: dict[str, Any], *, received_ms: int | None = None) -> bool:
        received_ms = int(time.time() * 1000) if received_ms is None else int(received_ms)
        if not isinstance(message, dict) or not str(message.get("topic", "")).startswith("tickers."):
            return False
        data = message.get("data")
        rows = data if isinstance(data, list) else [data]
        accepted = False
        for row in rows:
            if not isinstance(row, dict):
                continue
            venue_symbol = str(row.get("symbol") or message.get("topic", "").split(".")[-1]).upper()
            matched = next(((symbol, inverse) for symbol, (name, inverse) in BYBIT_SYMBOLS.items()
                            if name == venue_symbol), None)
            if not matched:
                continue
            symbol, inverse = matched
            key = ("bybit", venue_symbol)
            state = self._partial[key]
            state.update({k: v for k, v in row.items() if v not in (None, "")})
            bid = float(state.get("bid1Price", "nan"))
            ask = float(state.get("ask1Price", "nan"))
            mark = float(state.get("markPrice", state.get("lastPrice", "nan")))
            stamp = int(message.get("ts") or received_ms)
            try:
                bid, ask = normalize_quote(symbol, bid, ask, inverse=inverse)
                mark = normalize_bybit_market_price(venue_symbol, mark)
                accepted |= self.ingest_source_quote(
                    symbol, "bybit", bid, ask, timestamp_ms=stamp,
                    received_ms=received_ms, mark_price=mark
                )
            except (ValueError, TypeError, OverflowError):
                continue
        return accepted

    def discover_binance_symbols(self) -> dict[str, tuple[str, bool]]:
        """Discover only listed TradFi perpetuals; never assume an unlisted contract exists."""
        request = Request(
            "https://fapi.binance.com/fapi/v1/exchangeInfo",
            headers={"Accept": "application/json", "User-Agent": "DestinedFX-Market"},
        )
        try:
            with urlopen(request, timeout=6) as response:
                payload = json.loads(response.read(8_000_000))
        except Exception as error:
            LOG.warning("Market stream B discovery unavailable (%s)", type(error).__name__)
            return {}
        listed = {
            str(item.get("symbol", "")).upper()
            for item in payload.get("symbols", [])
            if isinstance(item, dict)
            and str(item.get("contractType", "")).upper() == "PERPETUAL"
            and str(item.get("status", "")).upper() == "TRADING"
        }
        result = {}
        for canonical, candidates in BINANCE_CANDIDATES.items():
            match = next(((venue, inverse) for venue, inverse in candidates if venue in listed), None)
            if match:
                result[canonical] = match
        return result

    async def _binance_loop(self) -> None:
        delay_s = 1.0
        url = "wss://fstream.binance.com/public/stream"
        while not self._stopping:
            try:
                instruments = await asyncio.to_thread(self.discover_binance_symbols)
                if not instruments:
                    await asyncio.sleep(5.0)
                    continue
                mapping = {venue: (canonical, inverse) for canonical, (venue, inverse) in instruments.items()}
                streams = [f"{venue.lower()}@bookTicker" for venue in mapping]
                async with await self._connect(url) as socket:
                    await socket.send(json.dumps({"method": "SUBSCRIBE", "params": streams, "id": 1}))
                    delay_s = 1.0
                    async for raw in socket:
                        received_ms = int(time.time() * 1000)
                        try:
                            envelope = json.loads(raw)
                            row = envelope.get("data", envelope)
                            if not isinstance(row, dict):
                                continue
                            venue_symbol = str(row.get("s", "")).upper()
                            target = mapping.get(venue_symbol)
                            if not target:
                                continue
                            canonical, inverse = target
                            bid, ask = normalize_quote(
                                canonical, float(row.get("b")), float(row.get("a")), inverse=inverse
                            )
                            stamp = int(row.get("E") or row.get("T") or received_ms)
                            self.ingest_source_quote(
                                canonical, "binance", bid, ask,
                                timestamp_ms=stamp, received_ms=received_ms
                            )
                        except (ValueError, TypeError, KeyError, OverflowError):
                            continue
            except asyncio.CancelledError:
                raise
            except Exception as error:
                LOG.warning("Market stream B reconnecting (%s)", type(error).__name__)
            await asyncio.sleep(delay_s)
            delay_s = min(8.0, delay_s * 1.7)

    async def _institutional_loop(self) -> None:
        """Optional owner-configured feed adapter using the documented normalized JSON contract."""
        delay_s = 1.0
        while not self._stopping:
            try:
                async with await self._connect(
                    self.institutional_ws_url,
                    {"Authorization": "Bearer " + self.institutional_key},
                ) as socket:
                    await socket.send(json.dumps({
                        "op": "subscribe", "symbols": sorted(SUPPORTED_SYMBOLS),
                        "timeframes": list(TIMEFRAMES_MS),
                    }))
                    delay_s = 1.0
                    async for raw in socket:
                        received_ms = int(time.time() * 1000)
                        try:
                            row = json.loads(raw)
                            symbol = canonical_symbol(row.get("symbol", ""))
                            if not symbol:
                                continue
                            bid = float(row["bid"]); ask = float(row["ask"])
                            self.ingest_source_quote(
                                symbol, "institutional", bid, ask,
                                timestamp_ms=int(row.get("timestamp_ms") or received_ms),
                                received_ms=received_ms,
                                mark_price=float(row["mark_price"]) if row.get("mark_price") is not None else None,
                            )
                        except (ValueError, TypeError, KeyError, OverflowError):
                            continue
            except asyncio.CancelledError:
                raise
            except Exception as error:
                LOG.warning("Optional institutional stream reconnecting (%s)", type(error).__name__)
            await asyncio.sleep(delay_s)
            delay_s = min(8.0, delay_s * 1.7)

    def ingest_source_quote(self, symbol: str, source: str, bid: float, ask: float, *,
                            timestamp_ms: int, received_ms: int,
                            mark_price: float | None = None) -> bool:
        symbol = canonical_symbol(symbol)
        if not symbol or source not in {"bybit", "binance", "institutional"}:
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
                if 0 <= now_ms - item.received_ms <= MAX_TICK_AGE_MS
                and -MAX_FUTURE_SKEW_MS <= now_ms - item.timestamp_ms <= MAX_TICK_AGE_MS
            ]
            if len(fresh) >= 2:
                mids = [item.mid for item in fresh]
                divergence = (max(mids) - min(mids)) / (sum(mids) / len(mids))
                if divergence > MAX_SOURCE_DIVERGENCE:
                    return False
            if not fresh:
                return False
            selected = max(fresh, key=lambda item: item.received_ms)
            self._raw_latest[symbol] = selected
            offset, offset_at = self._offsets.get(symbol, (0.0, 0))
            offset_valid = offset_is_fresh(offset_at, now_ms)
            applied_offset = offset if offset_valid else 0.0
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
                "age_ms": max(0, now_ms - selected.received_ms),
            }
            self._update_candles_locked(symbol, display_mid, selected.received_ms)
            if now_ms - self._last_latency_log_ms >= 1_000:
                self._last_latency_log_ms = now_ms
                LOG.info("Market tick accepted age_ms=%d feed_age_ms=%d", self._latest[symbol]["age_ms"], max(0, now_ms - selected.timestamp_ms))
            self._notify_locked(symbol)
            return True

    def calibrate(self, symbol: str, broker_bid: float, broker_ask: float,
                  broker_timestamp_ms: int, *, now_ms: int | None = None) -> bool:
        symbol = canonical_symbol(symbol)
        now_ms = int(time.time() * 1000) if now_ms is None else int(now_ms)
        try:
            broker_bid, broker_ask = normalize_quote(symbol, float(broker_bid), float(broker_ask))
        except (ValueError, TypeError, OverflowError):
            return False
        if now_ms - int(broker_timestamp_ms) < 0 or now_ms - int(broker_timestamp_ms) > MAX_TICK_AGE_MS:
            return False
        with self._lock:
            raw = self._raw_latest.get(symbol)
            if not raw or now_ms - raw.received_ms > MAX_TICK_AGE_MS:
                return False
            offset = (broker_bid + broker_ask) / 2.0 - raw.mid
            if not math.isfinite(offset):
                return False
            self._offsets[symbol] = (offset, now_ms)
            self._db.execute(
                "INSERT OR REPLACE INTO market_engine_offsets(symbol,offset,updated_ms) VALUES(?,?,?)",
                (symbol, offset, now_ms),
            )
            self._db.commit()
            LOG.info("Broker price offset calibrated symbol=%s offset=%.8f", symbol, offset)
            # Reapply the exact offset immediately; calibration and displayed price share
            # one server-side snapshot, avoiding a chart/verdict split during the write.
            chosen = raw
            self._latest[symbol] = {
                "symbol": symbol, "bid": chosen.bid + offset, "ask": chosen.ask + offset,
                "mid": chosen.mid + offset, "mark_price": (
                    chosen.mark_price + offset if chosen.mark_price else chosen.mid + offset
                ),
                "timestamp_ms": chosen.timestamp_ms, "received_ms": chosen.received_ms,
                "offset": offset, "offset_at_ms": now_ms, "broker_synced": True,
                "age_ms": max(0, now_ms - chosen.received_ms),
            }
            self._update_candles_locked(symbol, self._latest[symbol]["mid"], chosen.received_ms)
            return True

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
        age_ms = max(0, now_ms - int(latest["received_ms"]))
        if age_ms > MAX_TICK_AGE_MS:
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
        snap = self.snapshot(symbol, timeframe, now_ms=now_ms)
        if not snap or snap["age_ms"] >= MAX_TICK_AGE_MS:
            raise MarketEngineUnavailable("NO_FRESH_MARKET_TICK")
        cache_key = request_id.strip()
        identity = hashlib.sha256(f"{symbol}|{timeframe}".encode()).hexdigest()
        with self._lock:
            cached = self._analysis_cache.get(cache_key)
            if cached:
                if cached[0] != identity:
                    raise MarketEngineConflict("REQUEST_ID_REUSED")
                return dict(cached[2])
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

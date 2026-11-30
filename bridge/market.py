"""BIQUOTE-only market feed: one batched REST check, then one SignalR stream."""
from __future__ import annotations
import argparse
import asyncio
from datetime import datetime, timezone
import json
import logging
import time
from typing import Any, AsyncIterator
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen
import websockets

BASE_URL = "https://biquote.io"
HEALTH_URL = f"{BASE_URL}/health"
REST_PATH = "/api/latest"
HUB_URL = "wss://biquote.io/hubs/tick"
REST_TEST_SYMBOLS = ("EURUSD", "GBPUSD", "XAUUSD")
SYMBOLS = (
    "EURUSD", "GBPUSD", "USDJPY", "AUDUSD", "NZDUSD", "USDCAD",
    "EURJPY", "GBPJPY", "AUDJPY", "EURGBP", "EURAUD", "GBPAUD",
    "EURCHF", "USDCHF", "AUDCAD", "NZDJPY", "XAUUSD", "XAGUSD",
)
MAX_TICK_AGE_MS = 1_500
RECORD_SEPARATOR = "\x1e"
LOG = logging.getLogger("destinedfx.biquote")


class BiquoteError(RuntimeError):
    """A BIQUOTE HTTP, health, protocol, or normalization error."""


def _read_json(url: str, *, method: str = "GET", timeout: float = 12.0) -> Any:
    request = Request(
        url, data=b"" if method == "POST" else None, method=method,
        headers={"Accept": "application/json", "User-Agent": "DestinedFX/1.0 market-feed"},
    )
    try:
        with urlopen(request, timeout=timeout) as response:
            raw = response.read(2_000_001)
            if len(raw) > 2_000_000:
                raise BiquoteError("BIQUOTE_RESPONSE_TOO_LARGE")
            return json.loads(raw.decode("utf-8"))
    except HTTPError as error:
        body = error.read(2_000).decode("utf-8", errors="replace").strip()
        raise BiquoteError(f"BIQUOTE_HTTP_{error.code} {url} {body[:500]}") from error
    except URLError as error:
        raise BiquoteError(f"BIQUOTE_NETWORK_ERROR {url}: {error.reason}") from error
    except (TimeoutError, OSError, UnicodeError, json.JSONDecodeError) as error:
        raise BiquoteError(f"BIQUOTE_REQUEST_ERROR {url}: {type(error).__name__}") from error


def check_health() -> dict[str, Any]:
    payload = _read_json(HEALTH_URL)
    if not isinstance(payload, dict) or str(payload.get("status", "")).lower() != "healthy":
        raise BiquoteError(f"BIQUOTE_HEALTH_NOT_HEALTHY {json.dumps(payload)[:500]}")
    redis = payload.get("redis") if isinstance(payload.get("redis"), dict) else {}
    signalr = payload.get("signalR") if isinstance(payload.get("signalR"), dict) else {}
    LOG.info("feed health=healthy redis_connected=%s signalr_connections=%s",
             redis.get("connected"), signalr.get("connectionCount"))
    return payload


def latest_url(symbols: tuple[str, ...] = REST_TEST_SYMBOLS) -> str:
    query = urlencode([("symbols", symbol) for symbol in symbols])
    return f"{BASE_URL}{REST_PATH}?{query}"


def fetch_latest(symbols: tuple[str, ...] = REST_TEST_SYMBOLS) -> Any:
    return _read_json(latest_url(symbols))


def _rows(payload: Any) -> list[dict[str, Any]]:
    if isinstance(payload, list):
        return [row for row in payload if isinstance(row, dict)]
    if not isinstance(payload, dict):
        return []
    for key in ("items", "data", "ticks", "quotes", "results"):
        value = payload.get(key)
        if isinstance(value, list):
            return [row for row in value if isinstance(row, dict)]
        if isinstance(value, dict):
            return [row for row in value.values() if isinstance(row, dict)]
    return [row for row in payload.values() if isinstance(row, dict)]


def _timestamp_ms(value: Any) -> int:
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        stamp = int(value)
        return stamp * 1000 if 0 < stamp < 100_000_000_000 else stamp
    raw = str(value or "").strip()
    if not raw:
        return 0
    if raw.isdigit():
        stamp = int(raw)
        return stamp * 1000 if stamp < 100_000_000_000 else stamp
    try:
        parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return int(parsed.timestamp() * 1000)
    except ValueError:
        return 0


def normalize_tick(row: dict[str, Any], *, now_ms: int | None = None,
                   max_age_ms: int = MAX_TICK_AGE_MS) -> dict[str, Any] | None:
    now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    symbol = str(row.get("symbol") or row.get("name") or "").strip().upper()
    if symbol not in SYMBOLS or row.get("stale") is True:
        return None
    if str(row.get("marketState", "")).lower() == "closed":
        return None
    try:
        bid = float(row["bid"])
        ask = float(row["ask"])
        stamp = _timestamp_ms(row.get("timestamp_ms") or row.get("timestamp")
                              or row.get("lastQuoteAt") or row.get("time"))
    except (KeyError, TypeError, ValueError, OverflowError):
        return None
    age_ms = now - stamp
    if stamp <= 0 or age_ms < 0 or age_ms > max_age_ms or not (0 < bid <= ask):
        return None
    return {"symbol": symbol, "bid": bid, "ask": ask, "timestamp_ms": stamp}


def normalize_latest(payload: Any, *, now_ms: int | None = None) -> list[dict[str, Any]]:
    now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    quotes: dict[str, dict[str, Any]] = {}
    for row in _rows(payload):
        tick = normalize_tick(row, now_ms=now)
        if tick is not None:
            quotes[tick["symbol"]] = tick
    return [quotes[symbol] for symbol in SYMBOLS if symbol in quotes]


def rest_check() -> tuple[dict[str, Any], Any, list[dict[str, Any]]]:
    health = check_health()
    raw = fetch_latest(REST_TEST_SYMBOLS)
    quotes = normalize_latest(raw)
    LOG.info("REST smoke test fresh_quotes=%d/%d", len(quotes), len(REST_TEST_SYMBOLS))
    return health, raw, quotes


def _negotiate() -> str:
    endpoint = f"{BASE_URL}/hubs/tick/negotiate?negotiateVersion=1"
    payload = _read_json(endpoint, method="POST")
    token = payload.get("connectionToken") if isinstance(payload, dict) else None
    if not token and isinstance(payload, dict):
        token = payload.get("connectionId")
    if not isinstance(token, str) or not token:
        raise BiquoteError(f"BIQUOTE_SIGNALR_NEGOTIATE_INVALID {json.dumps(payload)[:500]}")
    return token


def _decode_signalr_records(frame: str) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for raw in frame.split(RECORD_SEPARATOR):
        if raw.strip():
            value = json.loads(raw)
            if isinstance(value, dict):
                records.append(value)
    return records


async def iter_live_ticks() -> AsyncIterator[dict[str, Any]]:
    backoff_s = 1.0
    while True:
        try:
            await asyncio.to_thread(check_health)
            initial = await asyncio.to_thread(fetch_latest, REST_TEST_SYMBOLS)
            accepted = normalize_latest(initial)
            LOG.info("REST smoke test fresh_quotes=%d/%d", len(accepted), len(REST_TEST_SYMBOLS))
            for tick in accepted:
                yield tick

            token = await asyncio.to_thread(_negotiate)
            ws_url = f"{HUB_URL}?id={quote(token, safe='')}"
            LOG.info("SignalR connecting; subscription_symbols=%d", len(SYMBOLS))
            async with websockets.connect(
                ws_url, open_timeout=12, close_timeout=4,
                ping_interval=15, ping_timeout=10, max_size=1_048_576,
            ) as socket:
                await socket.send(json.dumps({"protocol": "json", "version": 1}) + RECORD_SEPARATOR)
                handshake = await asyncio.wait_for(socket.recv(), timeout=10)
                handshake_text = handshake.decode("utf-8") if isinstance(handshake, bytes) else handshake
                handshake_records = _decode_signalr_records(handshake_text)
                if not handshake_records or handshake_records[0].get("error"):
                    raise BiquoteError(f"BIQUOTE_SIGNALR_HANDSHAKE_FAILED {handshake_text[:300]}")
                symbols_json = json.dumps(list(SYMBOLS), separators=(",", ":"))
                invocation = (
                    '{"type":1,"invocationId":"1","target":"Subscribe","arguments":['
                    + symbols_json + "]}"
                )
                await socket.send(invocation + RECORD_SEPARATOR)
                LOG.info("SignalR connected; subscribed_symbols=%d", len(SYMBOLS))
                backoff_s = 1.0
                while True:
                    try:
                        frame = await asyncio.wait_for(socket.recv(), timeout=15)
                    except asyncio.TimeoutError:
                        await socket.send('{"type":6}' + RECORD_SEPARATOR)
                        continue
                    frame_text = frame.decode("utf-8") if isinstance(frame, bytes) else frame
                    for message in _decode_signalr_records(frame_text):
                        if message.get("type") == 7:
                            raise BiquoteError("BIQUOTE_SIGNALR_CLOSED " + str(message.get("error", ""))[:300])
                        if message.get("type") != 1 or message.get("target") != "ReceiveTick":
                            continue
                        arguments = message.get("arguments")
                        if not isinstance(arguments, list):
                            continue
                        for row in arguments:
                            if isinstance(row, dict):
                                tick = normalize_tick(row)
                                if tick is not None:
                                    yield tick
        except asyncio.CancelledError:
            raise
        except Exception as error:
            LOG.warning("SignalR feed reconnecting: %s", str(error)[:500])
            await asyncio.sleep(backoff_s)
            backoff_s = min(15.0, backoff_s * 2.0)


def main() -> int:
    parser = argparse.ArgumentParser(description="Check BIQUOTE health and latest live quotes.")
    parser.add_argument("--check", action="store_true", help="check /health then the exact REST smoke test")
    args = parser.parse_args()
    if not args.check:
        parser.error("use --check to run the one-shot live REST validation")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    try:
        health, raw, quotes = rest_check()
    except BiquoteError as error:
        print(str(error))
        return 2
    print("GET " + HEALTH_URL)
    print(json.dumps(health, indent=2, sort_keys=True))
    print("GET " + latest_url(REST_TEST_SYMBOLS))
    print(json.dumps(raw, indent=2, sort_keys=True))
    print("NORMALIZED FRESH QUOTES (age <= 1500ms)")
    for quote_row in quotes:
        print(json.dumps(quote_row, sort_keys=True))
    if not quotes:
        print("BIQUOTE returned no quote within 1500ms for EURUSD, GBPUSD and XAUUSD.")
        return 3
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

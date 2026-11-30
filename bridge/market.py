"""BIQUOTE market feed with one batched REST request and Yahoo fallback."""
from __future__ import annotations
import argparse
import asyncio
from concurrent.futures import ThreadPoolExecutor, as_completed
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

# All configured symbols are sent in one repeated-symbols REST request.
FOREX_MAJORS = ("EURUSD", "GBPUSD", "USDJPY", "USDCHF", "AUDUSD", "USDCAD", "NZDUSD")
FOREX_CROSSES = (
    "EURGBP", "EURJPY", "EURCHF", "EURAUD", "EURCAD", "GBPEUR", "GBPJPY",
    "GBPCHF", "GBPAUD", "GBPCAD", "AUDJPY", "AUDCHF", "AUDCAD", "CADJPY",
    "CHFJPY", "NZDJPY", "NZDCHF", "NZDCAD", "EURNZD", "GBPNZD", "AUDNZD",
)
EXOTICS = ("USDNGN", "USDZAR", "USDMXN", "USDTRY", "USDBRL", "USDINR", "USDKES", "USDGHS")
METALS = ("XAUUSD", "XAGUSD", "XPTUSD", "XPDUSD")
INDICES = ("US30", "US100", "US500", "UK100", "DE40", "JP225", "AU200")
ENERGY = ("USOIL", "UKOIL", "NGAS")
CRYPTO = ("BTCUSD", "ETHUSD", "SOLUSD", "XRPUSD", "DOGEUSD", "LTCUSD", "BNBUSD")
SYMBOLS = FOREX_MAJORS + FOREX_CROSSES + EXOTICS + METALS + INDICES + ENERGY + CRYPTO
REST_TEST_SYMBOLS = SYMBOLS
MAX_TICK_AGE_MS = 5_000
YAHOO_MAX_AGE_MS = 300_000
RECORD_SEPARATOR = "\x1e"
LOG = logging.getLogger("destinedfx.market")

YAHOO_SPECIAL_TICKERS = {
    "XAUUSD": "GC=F", "XAGUSD": "SI=F", "XPTUSD": "PL=F", "XPDUSD": "PA=F",
    "US30": "^DJI", "US100": "^NDX", "US500": "^GSPC", "UK100": "^FTSE",
    "DE40": "^GDAXI", "JP225": "^N225", "AU200": "^AXJO",
    "USOIL": "CL=F", "UKOIL": "BZ=F", "NGAS": "NG=F",
    "BTCUSD": "BTC-USD", "ETHUSD": "ETH-USD", "SOLUSD": "SOL-USD",
    "XRPUSD": "XRP-USD", "DOGEUSD": "DOGE-USD", "LTCUSD": "LTC-USD", "BNBUSD": "BNB-USD",
}


class BiquoteError(RuntimeError):
    """BIQUOTE HTTP, health, protocol, or normalization error."""


def _read_json(url: str, *, method: str = "GET", timeout: float = 12.0) -> Any:
    request = Request(
        url, data=b"" if method == "POST" else None, method=method,
        headers={"Accept": "application/json", "User-Agent": "DestinedFX/1.0 market-feed"},
    )
    try:
        with urlopen(request, timeout=timeout) as response:
            raw = response.read(2_000_001)
            if len(raw) > 2_000_000:
                raise BiquoteError("MARKET_RESPONSE_TOO_LARGE")
            return json.loads(raw.decode("utf-8"))
    except HTTPError as error:
        body = error.read(2_000).decode("utf-8", errors="replace").strip()
        raise BiquoteError(f"MARKET_HTTP_{error.code} {url} {body[:500]}") from error
    except URLError as error:
        raise BiquoteError(f"MARKET_NETWORK_ERROR {url}: {error.reason}") from error
    except (TimeoutError, OSError, UnicodeError, json.JSONDecodeError) as error:
        raise BiquoteError(f"MARKET_REQUEST_ERROR {url}: {type(error).__name__}") from error


def check_health() -> dict[str, Any]:
    payload = _read_json(HEALTH_URL)
    if not isinstance(payload, dict) or str(payload.get("status", "")).lower() != "healthy":
        raise BiquoteError(f"BIQUOTE_HEALTH_NOT_HEALTHY {json.dumps(payload)[:500]}")
    redis = payload.get("redis") if isinstance(payload.get("redis"), dict) else {}
    signalr = payload.get("signalR") if isinstance(payload.get("signalR"), dict) else {}
    LOG.info("BIQUOTE health=healthy redis_connected=%s signalr_connections=%s",
             redis.get("connected"), signalr.get("connectionCount"))
    return payload


def latest_url(symbols: tuple[str, ...] = SYMBOLS) -> str:
    query = urlencode([("symbols", symbol) for symbol in symbols])
    return f"{BASE_URL}{REST_PATH}?{query}"


def fetch_latest(symbols: tuple[str, ...] = SYMBOLS) -> Any:
    """Fetch every requested instrument in exactly one BIQUOTE REST request."""
    return _read_json(latest_url(symbols))


def _rows(payload: Any) -> list[dict[str, Any]]:
    if isinstance(payload, list):
        return [row for row in payload if isinstance(row, dict)]
    if not isinstance(payload, dict):
        return []
    if payload.get("symbol") or payload.get("name"):
        return [payload]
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
        return stamp * 1000 if int(raw) < 100_000_000_000 else int(raw)
    try:
        parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return int(parsed.timestamp() * 1000)
    except ValueError:
        return 0


def _is_stale(value: Any) -> bool:
    return value is True or str(value).strip().lower() in {"1", "true", "yes"}


def normalize_tick(
    row: dict[str, Any], *, now_ms: int | None = None,
    max_age_ms: int = MAX_TICK_AGE_MS, source: str = "BIQUOTE",
) -> dict[str, Any] | None:
    now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    symbol = str(row.get("symbol") or row.get("name") or "").strip().upper()
    if symbol not in SYMBOLS or _is_stale(row.get("stale", False)):
        return None
    if str(row.get("marketState", "")).lower() == "closed":
        return None
    try:
        raw_mid, raw_bid, raw_ask = row.get("mid"), row.get("bid"), row.get("ask")
        if raw_bid is None and raw_ask is None and raw_mid is not None:
            bid = ask = float(raw_mid)
        else:
            bid, ask = float(raw_bid), float(raw_ask)
        mid = float(raw_mid) if raw_mid is not None else (bid + ask) / 2.0
        stamp = _timestamp_ms(
            row.get("timestamp_ms") or row.get("timestamp")
            or row.get("lastQuoteAt") or row.get("time")
        )
    except (TypeError, ValueError, OverflowError):
        return None
    age_ms = now - stamp
    if stamp <= 0 or age_ms < 0 or age_ms > max_age_ms:
        return None
    if not (0 < bid <= ask) or not (0 < mid):
        return None
    timestamp_iso = datetime.fromtimestamp(stamp / 1000, tz=timezone.utc).isoformat()
    return {
        "symbol": symbol, "bid": bid, "ask": ask, "mid": mid,
        "timestamp": timestamp_iso, "timestamp_ms": stamp,
        "stale": False, "age_ms": age_ms, "source": source,
    }


def normalize_latest(
    payload: Any, *, now_ms: int | None = None, symbols: tuple[str, ...] = SYMBOLS,
    source: str = "BIQUOTE", max_age_ms: int = MAX_TICK_AGE_MS,
) -> list[dict[str, Any]]:
    now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    quotes: dict[str, dict[str, Any]] = {}
    for row in _rows(payload):
        tick = normalize_tick(row, now_ms=now, max_age_ms=max_age_ms, source=source)
        if tick is not None and tick["symbol"] in symbols:
            quotes[tick["symbol"]] = tick
    return [quotes[symbol] for symbol in symbols if symbol in quotes]


def _yahoo_ticker(symbol: str) -> str:
    return YAHOO_SPECIAL_TICKERS.get(symbol, f"{symbol}=X")


def _fetch_yahoo_quote(symbol: str) -> dict[str, Any] | None:
    ticker = _yahoo_ticker(symbol)
    endpoint = (
        "https://query1.finance.yahoo.com/v8/finance/chart/"
        + quote(ticker, safe="") + "?range=1d&interval=1m"
    )
    payload = _read_json(endpoint, timeout=15.0)
    chart = payload.get("chart", {}) if isinstance(payload, dict) else {}
    if chart.get("error"):
        raise BiquoteError(f"YAHOO_CHART_ERROR {symbol}: {chart['error']}")
    results = chart.get("result") or []
    if not results or not isinstance(results[0], dict):
        return None
    result = results[0]
    meta = result.get("meta") if isinstance(result.get("meta"), dict) else {}
    indicators = result.get("indicators") if isinstance(result.get("indicators"), dict) else {}
    quote_sets = indicators.get("quote") or []
    quote_set = quote_sets[0] if quote_sets and isinstance(quote_sets[0], dict) else {}
    closes, timestamps = quote_set.get("close") or [], result.get("timestamp") or []
    price, stamp = meta.get("regularMarketPrice"), meta.get("regularMarketTime")
    if price is None:
        valid_closes = [value for value in closes if isinstance(value, (int, float))]
        if not valid_closes:
            return None
        price = valid_closes[-1]
    if stamp is None:
        stamp = timestamps[-1] if timestamps else 0
    row = {
        "symbol": symbol, "mid": price, "bid": meta.get("bid"), "ask": meta.get("ask"),
        "timestamp": stamp, "stale": False, "marketState": meta.get("marketState", "REGULAR"),
    }
    return normalize_tick(row, max_age_ms=YAHOO_MAX_AGE_MS, source="YAHOO")


def fetch_yahoo_latest(symbols: tuple[str, ...] = SYMBOLS) -> list[dict[str, Any]]:
    """Yahoo fallback quotes are indicative snapshots, not executable bid/ask."""
    quotes: dict[str, dict[str, Any]] = {}
    failures = 0
    with ThreadPoolExecutor(max_workers=min(12, max(1, len(symbols)))) as executor:
        futures = {executor.submit(_fetch_yahoo_quote, symbol): symbol for symbol in symbols}
        for future in as_completed(futures):
            symbol = futures[future]
            try:
                tick = future.result()
                if tick is not None:
                    quotes[symbol] = tick
            except Exception as error:
                failures += 1
                LOG.debug("Yahoo fallback skipped %s: %s", symbol, str(error)[:180])
    result = [quotes[symbol] for symbol in symbols if symbol in quotes]
    LOG.info("market source succeeded: YAHOO indicative_quotes=%d/%d failures=%d",
             len(result), len(symbols), failures)
    return result


def fetch_market_snapshot(
    symbols: tuple[str, ...] = SYMBOLS,
) -> tuple[dict[str, Any] | None, Any, list[dict[str, Any]]]:
    """Prefer BIQUOTE; fall back to Yahoo only when its REST quote request fails."""
    health: dict[str, Any] | None = None
    try:
        health = check_health()
    except Exception as error:
        LOG.warning("BIQUOTE health check unavailable: %s", str(error)[:300])
    try:
        raw = fetch_latest(symbols)
        rows = _rows(raw)
        quotes = normalize_latest(raw, symbols=symbols)
        stale_count = sum(1 for row in rows if _is_stale(row.get("stale", False)))
        LOG.info("market source succeeded: BIQUOTE fresh_quotes=%d/%d stale_skipped=%d",
                 len(quotes), len(symbols), stale_count)
        return health, raw, quotes
    except Exception as error:
        LOG.warning("BIQUOTE REST failed; switching to Yahoo fallback: %s", str(error)[:500])
        return health, None, fetch_yahoo_latest(symbols)


def rest_check() -> tuple[dict[str, Any] | None, Any, list[dict[str, Any]]]:
    return fetch_market_snapshot(SYMBOLS)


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
            _, _, initial = await asyncio.to_thread(fetch_market_snapshot, SYMBOLS)
            for tick in initial:
                yield tick
            token = await asyncio.to_thread(_negotiate)
            ws_url = f"{HUB_URL}?id={quote(token, safe='')}"
            LOG.info("BIQUOTE SignalR connecting; subscription_symbols=%d", len(SYMBOLS))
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
                LOG.info("BIQUOTE SignalR connected; subscribed_symbols=%d", len(SYMBOLS))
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
                            raise BiquoteError(
                                "BIQUOTE_SIGNALR_CLOSED " + str(message.get("error", ""))[:300]
                            )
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
            LOG.warning("Market feed reconnecting: %s", str(error)[:500])
            await asyncio.sleep(backoff_s)
            backoff_s = min(15.0, backoff_s * 2.0)


def main() -> int:
    parser = argparse.ArgumentParser(description="Check BIQUOTE and Yahoo market snapshots.")
    parser.add_argument("--check", action="store_true", help="fetch all configured symbols once")
    args = parser.parse_args()
    if not args.check:
        parser.error("use --check to run the one-shot market validation")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    _, raw, quotes = rest_check()
    print("GET " + latest_url(SYMBOLS))
    print("SOURCE " + (quotes[0]["source"] if quotes else "NO_FRESH_SOURCE"))
    if raw is not None:
        print(json.dumps(raw, indent=2, sort_keys=True))
    print("NORMALIZED FRESH QUOTES")
    for quote_row in quotes:
        print(json.dumps(quote_row, sort_keys=True))
    print(f"FRESH {len(quotes)}/{len(SYMBOLS)}")
    return 0 if quotes else 3


if __name__ == "__main__":
    raise SystemExit(main())

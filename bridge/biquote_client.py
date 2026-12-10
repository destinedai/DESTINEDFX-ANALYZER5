"""Anonymous read-only Biquote API proxy with a 500ms batch cache."""
from __future__ import annotations

import asyncio
import re
import time
from typing import Any

import httpx
from fastapi import APIRouter, HTTPException, Query

BASE_URL = "https://biquote.io"
router = APIRouter(prefix="/api/biquote", tags=["biquote"])
client = httpx.AsyncClient(base_url=BASE_URL, timeout=httpx.Timeout(6.0, connect=3.0))
lock = asyncio.Lock()
cache: dict[tuple[str, ...], tuple[float, Any]] = {}
symbol_pattern = re.compile(r"^[A-Z0-9._]{1,32}$")
# Biquote is case-sensitive: 1m is one minute, 1M is one month.
intervals = {"1m", "5m", "15m", "30m", "1h", "4h", "1d", "1M"}


def normalize_symbol(raw: str) -> str:
    symbol = (raw or "").strip().upper()
    for prefix in ("OANDA:", "FX:"):
        if symbol.startswith(prefix):
            symbol = symbol[len(prefix):]
            break
    symbol = symbol.replace("/", "").replace(" ", "")
    if symbol == "US30USD":
        symbol = "US30"
    if not symbol_pattern.fullmatch(symbol):
        raise HTTPException(400, detail="Invalid symbol")
    return symbol


async def upstream(path: str, params: list[tuple[str, str]]) -> Any:
    try:
        response = await client.get(path, params=params, headers={"Accept": "application/json"})
        response.raise_for_status()
        return response.json()
    except httpx.HTTPStatusError as exc:
        status = exc.response.status_code
        raise HTTPException(status if status in (400, 404, 429, 503) else 502,
                            detail="Biquote market data is temporarily unavailable") from exc
    except (httpx.TimeoutException, httpx.NetworkError, ValueError) as exc:
        raise HTTPException(502, detail="Biquote market data is temporarily unavailable") from exc


@router.get("/latest")
async def latest(symbols: list[str] = Query(..., min_length=1)) -> Any:
    clean = tuple(dict.fromkeys(normalize_symbol(value) for value in symbols))
    now = time.monotonic()
    async with lock:
        hit = cache.get(clean)
        if hit and now - hit[0] <= 0.5:
            return hit[1]
    # The upstream API requires repeated symbols query parameters, never a comma list.
    payload = await upstream("/api/latest", [("symbols", value) for value in clean])
    async with lock:
        cache[clean] = (time.monotonic(), payload)
        for key, (created, _) in list(cache.items()):
            if time.monotonic() - created > 2.0:
                cache.pop(key, None)
    return payload


@router.get("/ohlc")
async def ohlc(
    symbol: str = Query(..., min_length=1, max_length=32),
    interval: str = Query("1h"),
    limit: int = Query(100, ge=1, le=1000),
) -> Any:
    clean_symbol = normalize_symbol(symbol)
    clean_interval = interval.strip()
    if clean_interval not in intervals:
        raise HTTPException(400, detail="Unsupported interval")
    return await upstream(
        f"/api/{clean_symbol}/ohlc",
        [("interval", clean_interval), ("limit", str(limit))],
    )

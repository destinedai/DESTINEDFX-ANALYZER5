"""Forward AUTO scanner core — locked spec 2026-12-26 (Option B).

Model = HTF+structure only, exactly as pre-registered
(research_notes/htf-structure-untouched-20261225/PREREGISTRATION.md)
and backtested in run_untouched.py: H1 structure HH/HL or LH/LL +
H1/H4 EMA50 slopes + close vs EMA50 bias, regime TRENDING/EXPANSION
(efficiency>=0.35), M5 liquidity sweep of a confirmed swing in the
last 6 closed M5 bars, POI = sweep-candle midpoint, price within
0.6xM5-ATR of POI on the correct side, SL beyond sweep extreme
+0.1 ATR, risk>=0.25 ATR, TP2 = destination swing capped at
2.5xM15-ATR, blended RR (50% at 1R + breakeven, 50% TP2) >= 1.5,
cost_R <= 0.10 hard gate. Score /40 (HTF 20 + structure 20) is
LOG-ONLY with a descriptive grade — never a filter, never a
threshold. Ranking cards by score is presentation only; every
setup passing the gates is eligible.

Live differences from the backtest, stated honestly:
- cost_R uses 1.2 x CURRENT terminal spread / SL distance
  (backtest: 1.2 x median bar spread).
- Entry is semi-auto market Execute near the POI (the only
  executor route); the backtest modelled a pending limit at POI.
  Fill-shift preserves SL/TP distance (existing executor).
- Session windows are the backtest UTC windows, plus a Mon-Fri
  market-open gate for non-crypto (backtest data had no weekend
  bars to gate).
- Stale/missing quote or bars fail closed per symbol.

Risk: $1,200 virtual, 0.5% max = $6.00 full / $3.00 half /
$1.50 quarter, daily lockout -$12.00 (1% virtual). Lot floored
to broker step, never rounded up; actual risk incl. spread must
be <= budget (+$0.00 deviation). Min-lot risk over budget =
skip + log, never oversize. Throttle on closed-auto base-R DD
(1 base-R = $6 full-size risk) with locked hysteresis.

Demo only. No live path here; execution goes through the existing
BridgeExecutor mode gates. Entries hard-paused before the
2027-01-04 07:00 WAT start check (enforced in telegram_checklist).
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import datetime, timezone

try:
    from .manual_risk import SymbolSpec
except ImportError:  # pragma: no cover - flat import in tests/runner
    from manual_risk import SymbolSpec

UNIVERSE = ["XAUUSD", "XAGUSD", "BTCUSD", "ETHUSD", "EURUSD", "GBPUSD",
            "USDJPY", "AUDUSD", "USDCAD", "USDCHF", "NZDUSD", "GBPJPY",
            "EURJPY", "EURGBP", "Wall Street 30", "US Tech 100",
            "US SP 500"]
METALS = {"XAUUSD", "XAGUSD"}
CRYPTO = {"BTCUSD", "ETHUSD"}
INDICES = {"Wall Street 30", "US Tech 100", "US SP 500"}
# Locked clusters: one idea each (spec header). EUR trio = EURUSD/
# EURJPY/EURGBP.
CLUSTERS = [{"EURUSD", "EURJPY", "EURGBP"}, {"XAUUSD", "XAGUSD"},
            {"BTCUSD", "ETHUSD"}]

VIRTUAL_BALANCE = 1200.0
FULL_BUDGET = 6.00          # 0.5% of $1,200
DAILY_LOCKOUT_USD = 12.00   # 1.0% virtual, hard
# HTF Demo test (Ezekiel 2026-12-29, decision (a)): SAME HTF geometry
# and blended RR (0.5 + 0.5*TP2R >= 1.5, i.e. +1R partial 50% + BE,
# NO Plan C), separate $2,400 virtual ledger, 0.25%/trade fixed
# budgets FULL $6 / HALF $3 / QUARTER $1.50 (same dollars, half the
# percent), daily cap -$9 (=-1.5 base-R = -0.375% virtual, WAT day).
# Demo only; forward epoch/ledger/pause untouched.
HTF_VIRTUAL_BALANCE = 2400.0
HTF_RISK_PERCENT = 0.25
HTF_FULL_BUDGET = 6.00
HTF_DAILY_LOCKOUT_USD = 9.00
HTF_SOURCE = "htf_demo_test"
HTF_PHASE = "htf_demo_test"
HTF_PLAN = "HTF_PARTIAL_BE_1R"
COST_R_LIMIT = 0.10
QUOTE_MAX_AGE_S = 15.0      # matches bridge BROKER_QUOTE_MAX_AGE_MS
M5_MAX_AGE_S = 900.0        # last closed M5 bar close <=15 min old
CARD_TTL_S = 600.0
SIZE_FACTOR = {"FULL": 1.0, "HALF": 0.5, "QUARTER": 0.25, "HALTED": 0.0}

# Deriv-Demo specs terminal-verified 2026-12-25 (universe_probe.txt):
# contract, tick_size, tick_value_at_probe, volume_min, step, max,
# typical spread at probe (holiday; live spread always from quote).
# tick_value for non-USD-profit FX moves with the FX rate and is
# refreshed from live quotes in spec_for(); re-verify all specs at
# the 2027-01-04 start check.
DERIV_SPECS = {
    "XAUUSD": (100, 0.01, 1.0, 0.01, 0.01, 10, 0.29),
    "XAGUSD": (5000, 0.001, 5.0, 0.01, 0.01, 15, 0.042),
    "BTCUSD": (1, 0.001, 0.001, 0.01, 0.01, 5, 18.424),
    "ETHUSD": (1, 0.00001, 0.00001, 0.10, 0.01, 10, 1.58),
    "EURUSD": (100000, 0.00001, 1.0, 0.01, 0.01, 50, 0.0001),
    "GBPUSD": (100000, 0.00001, 1.0, 0.01, 0.01, 50, 0.0001),
    "USDJPY": (100000, 0.001, 0.61729919, 0.01, 0.01, 50, 0.009),
    "AUDUSD": (100000, 0.00001, 1.0, 0.01, 0.01, 50, 0.00007),
    "USDCAD": (100000, 0.00001, 0.69696125, 0.01, 0.01, 50, 0.0001),
    "USDCHF": (100000, 0.00001, 1.15841297, 0.01, 0.01, 50, 0.00006),
    "NZDUSD": (100000, 0.00001, 1.0, 0.01, 0.01, 50, 0.0005),
    "GBPJPY": (100000, 0.001, 0.61729919, 0.01, 0.01, 50, 0.094),
    "EURJPY": (100000, 0.001, 0.61729919, 0.01, 0.01, 20, 0.208),
    "EURGBP": (100000, 0.00001, 1.27811, 0.01, 0.01, 20, 0.00204),
    "Wall Street 30": (1, 0.01, 0.01, 0.10, 0.10, 100, 14.80),
    "US Tech 100": (1, 0.01, 0.01, 0.10, 0.10, 100, 1.10),
    "US SP 500": (1, 0.01, 0.01, 0.10, 0.10, 150, 0.36),
}
# Profit currency != USD: USD value per price unit per lot =
# contract / price (JPY, CAD, CHF crosses quoted as XXX/YYY with
# USD conversion via the pair itself for USDJPY/USDCAD/USDCHF and
# via USDJPY for GBPJPY/EURJPY), EURGBP via GBPUSD.
_JPY_PROFIT = {"USDJPY", "GBPJPY", "EURJPY"}


def spec_for(symbol: str, quotes: dict, broker: str = "DERIV",
             mode: str = "DEMO") -> SymbolSpec | None:
    """SymbolSpec with live spread + live tick_value where the
    profit currency is not USD. quotes: symbol -> {bid, ask}.
    Returns None if the symbol has no verified spec.

    DERIV_SPECS are Deriv-Demo terminal-verified only (contract,
    tick, volume limits and index names differ per broker). For any
    other selected account (e.g. FBS Live) return None so the scan
    fails closed per symbol instead of sizing from Deriv specs;
    specs must be resolved from that account's terminal first."""
    if str(broker or "").strip().upper() != "DERIV" \
            or str(mode or "").strip().upper() != "DEMO":
        return None
    row = DERIV_SPECS.get(symbol)
    if row is None:
        return None
    contract, tick_size, tick_value, vmin, vstep, vmax, spread = row
    q = quotes.get(symbol) or {}
    if q.get("bid") and q.get("ask"):
        spread = float(q["ask"]) - float(q["bid"])
    def mid(sym):
        qq = quotes.get(sym) or {}
        return (float(qq["bid"]) + float(qq["ask"])) / 2 if qq.get("bid") else None
    if symbol in _JPY_PROFIT:
        usdjpy = mid("USDJPY")
        if usdjpy:
            tick_value = contract * tick_size / usdjpy
    elif symbol in ("USDCAD", "USDCHF"):
        p = mid(symbol)
        if p:
            tick_value = contract * tick_size / p
    elif symbol == "EURGBP":
        gbpusd = mid("GBPUSD")
        if gbpusd:
            tick_value = contract * tick_size * gbpusd
    return SymbolSpec(symbol, contract, tick_size, tick_value,
                      vmin, vstep, vmax, spread)


def session_ok(symbol: str, ts_utc: float) -> bool:
    """Backtest UTC session windows + Mon-Fri gate (non-crypto)."""
    dt = datetime.fromtimestamp(ts_utc, tz=timezone.utc)
    if symbol in CRYPTO:
        return True
    if dt.weekday() >= 5:
        return False
    m = dt.hour * 60 + dt.minute
    if symbol in METALS:
        return 420 <= m < 1260
    if symbol in INDICES:
        return 870 <= m < 1260
    return (480 <= m < 720) or (780 <= m < 1020)


# -- indicators (exact backtest formulas) ----------------------------

def _ema(closes, n=50):
    k = 2 / (n + 1)
    out, e = [], closes[0]
    for i, x in enumerate(closes):
        e = x if i == 0 else x * k + e * (1 - k)
        out.append(e)
    return out


def _atr(bars, n=14):
    """Simple mean of last n ranges (backtest atr_series)."""
    if len(bars) < n:
        return 0.0
    return sum(b["high"] - b["low"] for b in bars[-n:]) / n


def _atr_series(bars, n=14):
    out = [0.0] * len(bars)
    run = 0.0
    for i, b in enumerate(bars):
        run += b["high"] - b["low"]
        if i >= n:
            run -= bars[i - n]["high"] - bars[i - n]["low"]
        if i >= n - 1:
            out[i] = run / n
    return out


def _swings(bars):
    """Confirmed 2-bar swings: (confirm_index, price). A swing at
    bar j is known only at j+2 — causal, as backtested."""
    hi, lo = [], []
    for j in range(2, len(bars) - 2):
        h, l = bars[j]["high"], bars[j]["low"]
        if h > bars[j-1]["high"] and h > bars[j-2]["high"] \
                and h > bars[j+1]["high"] and h > bars[j+2]["high"]:
            hi.append((j + 2, h))
        if l < bars[j-1]["low"] and l < bars[j-2]["low"] \
                and l < bars[j+1]["low"] and l < bars[j+2]["low"]:
            lo.append((j + 2, l))
    return hi, lo


def htf_state(h1: list, h4: list) -> dict | None:
    """Bias/quality/regime from closed H1/H4 bars only. Needs the
    same warm-up as the backtest (>=60 H1, >=55 H4 closed before
    the last H1 close)."""
    if len(h1) < 60:
        return None
    h1_close_t = h1[-1]["time"] + 3600
    h4_closed = [b for b in h4 if b["time"] + 14400 <= h1_close_t]
    if len(h4_closed) < 55:
        return None
    e1 = _ema([b["close"] for b in h1])
    e4 = _ema([b["close"] for b in h4_closed])
    a1 = _atr_series(h1)
    a = a1[-1]
    if a <= 0:
        return None
    sh, sl = _swings(h1)
    n = len(h1)
    sh = [p for c, p in sh if c <= n - 1]
    sl = [p for c, p in sl if c <= n - 1]
    struct = 0
    if len(sh) >= 2 and len(sl) >= 2:
        if sh[-1] > sh[-2] and sl[-1] > sl[-2]:
            struct = 1
        elif sh[-1] < sh[-2] and sl[-1] < sl[-2]:
            struct = -1
    slope1 = (e1[-1] - e1[-6]) / a
    slope4 = (e4[-1] - e4[-6]) / a
    pos1 = (h1[-1]["close"] - e1[-1]) / a
    seg = [b["close"] for b in h1[-25:]]
    denom = sum(abs(seg[i+1] - seg[i]) for i in range(len(seg) - 1))
    eff = abs(seg[-1] - seg[0]) / denom if denom > 0 else 0.0
    window = sorted(x for x in a1[-100:] if x > 0)
    pct = 100.0 * sum(1 for x in window if x < a) / len(window) if window else 50.0
    bias = 0
    if struct == 1 and slope1 > 0 and slope4 > 0 and pos1 > 0:
        bias = 1
    elif struct == -1 and slope1 < 0 and slope4 < 0 and pos1 < 0:
        bias = -1
    if bias:
        quality = (0.35 * min(1, abs(slope1) / 0.5)
                   + 0.25 * min(1, abs(slope4) / 0.5)
                   + 0.2 * min(1, abs(pos1) / 1.5)
                   + 0.2 * min(1, eff / 0.6))
    else:
        quality = 0.3 * eff
    if pct >= 80 and eff >= 0.35 and bias:
        regime = "EXPANSION"
    elif bias and eff >= 0.35:
        regime = "TRENDING"
    elif pct <= 25 and eff < 0.35:
        regime = "COMPRESSION"
    elif eff < 0.35:
        regime = "RANGING"
    else:
        regime = "TRANSITION"
    return {"bias": bias, "quality": quality, "regime": regime,
            "struct": struct, "eff": eff, "atr_pct": pct}


def grade(score: float) -> str:
    """Descriptive log-only grade. NOT a filter/threshold."""
    return "A" if score >= 32 else ("B" if score >= 24 else "C")


# -- LOG-ONLY structure / pattern detectors ---------------------------
# Display + journal context ONLY. Locked spec is HTF+structure with
# score log-only; BOS/CHOCH/candle patterns must NEVER gate, rank or
# size an entry (any entry-rule change restarts the forward clock).
# evaluate_symbol() attaches this context after every gate decision
# is already made from the locked rules alone.

def structure_event(bars, lookback=18):
    """Most recent BOS/CHOCH on closed bars, or None. A break = a
    closed bar closing through the latest swing confirmed BEFORE
    that bar (causal, same 2-bar swings as the locked model).
    BOS = break with prior HH/HL or LH/LL structure; CHOCH = break
    against it; BREAK = prior structure mixed/unknown."""
    if len(bars) < 8:
        return None
    sh, sl = _swings(bars)          # (confirm_index, price)
    n = len(bars)
    for k in range(n - 1, max(n - 1 - lookback, 0), -1):
        highs = [p for c, p in sh if c < k]
        lows = [p for c, p in sl if c < k]
        if not highs or not lows:
            continue
        close = bars[k]["close"]
        if close > highs[-1]:
            direction, level = "BUY", highs[-1]
        elif close < lows[-1]:
            direction, level = "SELL", lows[-1]
        else:
            continue
        prior = 0
        if len(highs) >= 2 and len(lows) >= 2:
            if highs[-1] > highs[-2] and lows[-1] > lows[-2]:
                prior = 1
            elif highs[-1] < highs[-2] and lows[-1] < lows[-2]:
                prior = -1
        sign = 1 if direction == "BUY" else -1
        kind = ("BOS" if prior == sign else
                "CHOCH" if prior == -sign else "BREAK")
        return {"kind": kind, "direction": direction, "level": level,
                "bars_ago": n - 1 - k}
    return None


def candle_patterns(bars):
    """Homma-style patterns on the last closed bars (EA parity
    subset). Returns [{name, direction}]; [] = none. Log-only."""
    if len(bars) < 3:
        return []
    r0, r1, r2 = bars[-1], bars[-2], bars[-3]
    atr = _atr(bars)
    if atr <= 0:
        return []
    def body(r): return abs(r["close"] - r["open"])
    def up(r): return r["close"] > r["open"]
    rng = r0["high"] - r0["low"]
    if rng <= 0:
        return []
    lw = min(r0["open"], r0["close"]) - r0["low"]
    uw = r0["high"] - max(r0["open"], r0["close"])
    out = []
    if up(r0) and not up(r1) and r0["close"] >= r1["open"] \
            and r0["open"] <= r1["close"] and body(r0) >= 0.5 * atr:
        out.append({"name": "bullish-engulfing", "direction": "BUY"})
    if not up(r0) and up(r1) and r0["close"] <= r1["open"] \
            and r0["open"] >= r1["close"] and body(r0) >= 0.5 * atr:
        out.append({"name": "bearish-engulfing", "direction": "SELL"})
    if lw >= 2.0 * max(body(r0), 0.05 * atr) and uw <= 0.35 * rng \
            and r0["close"] >= r0["low"] + 0.6 * rng:
        out.append({"name": "hammer", "direction": "BUY"})
    if uw >= 2.0 * max(body(r0), 0.05 * atr) and lw <= 0.35 * rng \
            and r0["close"] <= r0["high"] - 0.6 * rng:
        out.append({"name": "shooting-star", "direction": "SELL"})
    if not up(r2) and body(r2) >= 0.5 * atr and body(r1) <= 0.35 * body(r2) \
            and up(r0) and r0["close"] > r2["open"] - 0.5 * body(r2):
        out.append({"name": "morning-star", "direction": "BUY"})
    if up(r2) and body(r2) >= 0.5 * atr and body(r1) <= 0.35 * body(r2) \
            and not up(r0) and r0["close"] < r2["open"] + 0.5 * body(r2):
        out.append({"name": "evening-star", "direction": "SELL"})
    if body(r0) <= 0.1 * rng and rng >= 0.5 * atr:
        out.append({"name": "doji", "direction": "NEUTRAL"})
    return out


def fair_value_gaps(bars, lookback=30):
    """Recent 3-bar FVGs, most recent first (cap 4). Bullish gap:
    low[i] > high[i-2], zone [high[i-2], low[i]]; bearish mirror.
    filled = a later closed bar traded through the whole zone."""
    out, n = [], len(bars)
    for i in range(n - 1, max(n - 1 - lookback, 1), -1):
        if bars[i]["low"] > bars[i - 2]["high"]:
            direction, lo, hi = "BUY", bars[i - 2]["high"], bars[i]["low"]
        elif bars[i]["high"] < bars[i - 2]["low"]:
            direction, lo, hi = "SELL", bars[i]["high"], bars[i - 2]["low"]
        else:
            continue
        filled = any(b["low"] <= lo if direction == "BUY"
                     else b["high"] >= hi for b in bars[i + 1:])
        out.append({"direction": direction, "low": lo, "high": hi,
                    "mid": (lo + hi) / 2, "bars_ago": n - 1 - i,
                    "filled": filled})
        if len(out) >= 4:
            break
    return out


def liquidity_zones(bars):
    """Buy-side (above swing/equal highs) and sell-side (below
    swing/equal lows) liquidity. Equal levels = >=2 confirmed
    swings within 0.1 ATR. Cap 4, nearest kind first."""
    if len(bars) < 8:
        return []
    atr = _atr(bars)
    if atr <= 0:
        return []
    sh, sl = _swings(bars)
    out = []
    for swings, kind, direction in ((sh, "buy-side", "BUY"),
                                    (sl, "sell-side", "SELL")):
        prices = [p for _, p in swings]
        if not prices:
            continue
        out.append({"kind": kind, "direction": direction,
                    "level": prices[-1], "touches": 1, "equal": False})
        for p in prices:
            touches = sum(1 for q in prices if abs(q - p) <= 0.1 * atr)
            if touches >= 2:
                out.append({"kind": kind, "direction": direction,
                            "level": p, "touches": touches, "equal": True})
                break
    return out[:4]


def liquidity_sweep(bars, lookback=18):
    """Most recent sweep/trap: wick beyond a swing confirmed BEFORE
    that bar, close back inside (reclaim). Sweep of lows = BUY-side
    trap of sellers; mirror for highs. None if no reclaim."""
    if len(bars) < 8:
        return None
    sh, sl = _swings(bars)
    n = len(bars)
    for k in range(n - 1, max(n - 1 - lookback, 0), -1):
        highs = [p for c, p in sh if c < k]
        lows = [p for c, p in sl if c < k]
        b = bars[k]
        if lows and b["low"] < lows[-1] and b["close"] > lows[-1]:
            return {"kind": "sweep-low", "direction": "BUY",
                    "level": lows[-1], "extreme": b["low"],
                    "bars_ago": n - 1 - k, "reclaimed": True}
        if highs and b["high"] > highs[-1] and b["close"] < highs[-1]:
            return {"kind": "sweep-high", "direction": "SELL",
                    "level": highs[-1], "extreme": b["high"],
                    "bars_ago": n - 1 - k, "reclaimed": True}
    return None


def order_blocks(bars, lookback=30):
    """Most recent order block each direction (cap 2): last opposite
    candle before a displacement close through the prior confirmed
    swing. Zone = that candle's [low, high]; mitigated = a later
    closed bar traded back into the zone."""
    if len(bars) < 8:
        return []
    sh, sl = _swings(bars)
    n, found = len(bars), {}
    for k in range(n - 1, max(n - 1 - lookback, 1), -1):
        if len(found) == 2:
            break
        highs = [p for c, p in sh if c < k]
        lows = [p for c, p in sl if c < k]
        close = bars[k]["close"]
        direction = ("BUY" if highs and close > highs[-1] else
                     "SELL" if lows and close < lows[-1] else None)
        if not direction or direction in found:
            continue
        for j in range(k - 1, max(k - 6, -1), -1):
            c = bars[j]
            opposite = (c["close"] < c["open"] if direction == "BUY"
                        else c["close"] > c["open"])
            if opposite:
                mitigated = any(c["low"] <= b["low"] <= c["high"] or
                                c["low"] <= b["high"] <= c["high"]
                                for b in bars[k + 1:])
                found[direction] = {
                    "direction": direction, "low": c["low"],
                    "high": c["high"], "mid": (c["low"] + c["high"]) / 2,
                    "bars_ago": n - 1 - j, "mitigated": mitigated}
                break
    return [found[d] for d in ("BUY", "SELL") if d in found]


def log_only_context(m5, h1):
    """Full professional context for display/journal: BOS/CHOCH
    (M5+H1), FVG, liquidity zones, sweep/trap, order blocks, M5
    candle patterns. Never an entry filter, ranking or sizing
    input — the locked HTF+structure gate alone decides entries,
    and it is trend-aligned only (bias != 0 + TRENDING/EXPANSION).
    htf_bias/regime are annotated by evaluate_symbol from the same
    locked htf_state the gate uses."""
    # Capped windows: log-only context must stay cheap on any feed size.
    w = m5[-60:]
    return {"structure_m5": structure_event(w),
            "structure_h1": structure_event(h1[-60:]),
            "fvg_m5": fair_value_gaps(w),
            "liquidity_m5": liquidity_zones(w),
            "sweep_m5": liquidity_sweep(w),
            "order_blocks_m5": order_blocks(w),
            "patterns_m5": candle_patterns(m5[-20:]),
            "htf_bias": None, "htf_regime": None,
            "note": "log-only display; not an entry filter "
                    "(locked HTF+structure model)"}


def log_only_text(ctx):
    if not ctx:
        return "log-only: unavailable"
    def ev(e):
        return (f"{e['kind']} {e['direction']} @{e['level']:.5g} "
                f"({e['bars_ago']} bars ago)" if e else "none")
    pats = ", ".join(f"{p['name']} {p['direction']}"
                     for p in ctx.get("patterns_m5") or []) or "none"
    fvgs = [f for f in ctx.get("fvg_m5") or [] if not f["filled"]]
    fvg = (f"{fvgs[0]['direction']} {fvgs[0]['low']:.5g}-"
           f"{fvgs[0]['high']:.5g} ({fvgs[0]['bars_ago']} bars ago, "
           f"unfilled)" if fvgs else "none unfilled")
    liq = ", ".join(
        f"{z['kind']} @{z['level']:.5g}"
        + (f" equal x{z['touches']}" if z["equal"] else "")
        for z in ctx.get("liquidity_m5") or []) or "none"
    sw = ctx.get("sweep_m5")
    sweep = (f"{sw['kind']} {sw['direction']} level {sw['level']:.5g} "
             f"extreme {sw['extreme']:.5g} reclaimed "
             f"({sw['bars_ago']} bars ago)" if sw else "none")
    obs = ctx.get("order_blocks_m5") or []
    ob = ", ".join(
        f"{o['direction']} {o['low']:.5g}-{o['high']:.5g}"
        + (" mitigated" if o["mitigated"] else " fresh")
        for o in obs) or "none"
    bias = ctx.get("htf_bias") or "n/a"
    regime = ctx.get("htf_regime") or ""
    return (f"log-only (not a filter): HTF bias {bias} {regime} · "
            f"M5 {ev(ctx.get('structure_m5'))} · "
            f"H1 {ev(ctx.get('structure_h1'))}\n"
            f"FVG {fvg} · liquidity {liq}\n"
            f"sweep/trap {sweep} · order block {ob} · patterns {pats}")


@dataclass
class Setup:
    symbol: str
    direction: str
    entry: float            # POI (planned entry)
    sl: float
    tp: float               # TP2 destination
    planned_r: float        # blended RR
    cost_r: float
    spread: float
    score: float            # /40 log-only
    components: dict
    regime: str
    atr_m5: float
    reason: str
    lot: float = 0.0
    dollar_risk: float = 0.0
    budget: float = 0.0
    min_lot_risk: float = 0.0
    undershoot: float = 0.0
    partial_fallback: bool = False   # lot < 2x min: BE-only (PARTIAL_SKIPPED_MINLOT)
    log_only: dict = field(default_factory=dict)  # BOS/CHOCH/patterns, display only

    @property
    def grade(self):
        return grade(self.score)

    def levels(self, mode: str = "forward"):
        """Entry/exit/invalidation levels for card + journal.
        Forward (default, unchanged): Plan C partial trigger = entry
        +/- 2R then SL to breakeven. HTF Demo test mode only: +1R
        partial 50% + breakeven (backtest parity, NO Plan C)."""
        risk = abs(self.entry - self.sl)
        sign = 1 if self.direction == "BUY" else -1
        if mode == HTF_PHASE:
            return {"entry": self.entry, "invalidation_sl": self.sl,
                    "exit_tp2": self.tp,
                    "partial_trigger_1r": self.entry + sign * risk,
                    "breakeven": self.entry, "risk_distance": risk,
                    "planned_r_blended": self.planned_r,
                    "management": HTF_PLAN}
        return {"entry": self.entry, "invalidation_sl": self.sl,
                "exit_tp2": self.tp,
                "partial_trigger_2r": self.entry + sign * 2 * risk,
                "breakeven": self.entry, "risk_distance": risk,
                "planned_r_blended": self.planned_r}

    def as_dict(self):
        return {**self.__dict__, "grade": self.grade,
                "levels": self.levels()}


@dataclass
class Verdict:
    symbol: str
    status: str             # setup | skip | no_setup | stale
    reason: str = ""        # locked skip reason code when skip
    detail: str = ""
    setup: Setup | None = None
    score: float | None = None
    log_only: dict = field(default_factory=dict)  # display only, never gates


def size_setup(setup: Setup, spec: SymbolSpec, budget: float) -> str:
    """Floor lot to step; actual risk incl. spread <= budget.
    Returns '' on success, 'min-lot-budget' if min lot overshoots.
    Never rounds up, never oversizes to min lot."""
    dist = abs(setup.entry - setup.sl)
    per_lot = (dist + spec.spread_price) * spec.value_per_price_unit_per_lot
    setup.budget = budget
    setup.min_lot_risk = per_lot * spec.volume_min
    if per_lot <= 0:
        return "min-lot-budget"
    raw = budget / per_lot
    lot = math.floor(min(raw, spec.volume_max) / spec.volume_step + 1e-9) \
        * spec.volume_step
    lot = round(lot, 8)
    if lot < spec.volume_min:
        setup.lot = 0.0
        return "min-lot-budget"
    setup.lot = lot
    setup.dollar_risk = per_lot * lot
    setup.undershoot = budget - setup.dollar_risk
    setup.partial_fallback = lot < 2 * spec.volume_min - 1e-9
    return ""


def evaluate_symbol(symbol: str, m5: list, h1: list, h4: list,
                    quote: dict | None, spec: SymbolSpec | None,
                    now_ts: float) -> Verdict:
    """One symbol at the latest closed M5 bar. Fail closed on
    stale/missing data; no setup is a normal verdict, not a skip."""
    if not m5 or not h1 or not h4:
        return Verdict(symbol, "stale", "stale-quote",
                       "missing bars (M5/H1/H4) — fail closed")
    if not quote or not quote.get("bid") or not quote.get("ask"):
        return Verdict(symbol, "stale", "stale-quote",
                       "no fresh terminal quote — fail closed")
    q_age = now_ts - float(quote.get("timestamp_ms", 0)) / 1000.0 \
        if quote.get("timestamp_ms") else 0.0
    if q_age > QUOTE_MAX_AGE_S:
        return Verdict(symbol, "stale", "stale-quote",
                       f"quote {q_age:.0f}s old > {QUOTE_MAX_AGE_S:.0f}s")
    last_m5_close = m5[-1]["time"] + 300
    if now_ts - last_m5_close > M5_MAX_AGE_S:
        return Verdict(symbol, "stale", "stale-quote",
                       f"last closed M5 {(now_ts-last_m5_close)/60:.0f}min old")
    if spec is None:
        return Verdict(symbol, "stale", "stale-quote",
                       "no verified symbol spec — fail closed")
    if not session_ok(symbol, now_ts):
        return Verdict(symbol, "no_setup", "session",
                       "outside locked session window (UTC)")
    ctx = log_only_context(m5, h1)  # display only; gates below ignore it
    st = htf_state(h1, h4)
    if st is None:
        return Verdict(symbol, "stale", "stale-quote",
                       "insufficient closed H1/H4 warm-up bars",
                       log_only=ctx)
    # Annotate display context from the locked gate state (read-only).
    ctx["htf_bias"] = ("BUY" if st["bias"] > 0 else
                       "SELL" if st["bias"] < 0 else "NONE")
    ctx["htf_regime"] = st["regime"]
    ctx["htf_struct"] = st["struct"]
    if st["regime"] not in ("TRENDING", "EXPANSION") or st["bias"] == 0:
        return Verdict(symbol, "no_setup", "",
                       f"HTF bias {st['bias']} regime {st['regime']} eff {st['eff']:.2f}", log_only=ctx)
    bull = st["bias"] > 0
    atr = _atr(m5)
    if atr <= 0:
        return Verdict(symbol, "stale", "stale-quote", "M5 ATR unavailable", log_only=ctx)
    i = len(m5) - 1
    sw_hi, sw_lo = _swings(m5)

    def last_level(swings, idx):
        lvl = None
        for c, p in swings:
            if c <= idx:
                lvl = p
        return lvl

    level = last_level(sw_lo if bull else sw_hi, i - 6)
    if level is None:
        return Verdict(symbol, "no_setup", "", "no confirmed M5 swing level", log_only=ctx)
    sweep = None
    for k in range(i, max(i - 6, -1), -1):
        if bull and m5[k]["low"] < level and m5[k]["close"] > level:
            sweep = k; break
        if not bull and m5[k]["high"] > level and m5[k]["close"] < level:
            sweep = k; break
    if sweep is None:
        return Verdict(symbol, "no_setup", "",
                       "no liquidity sweep in last 6 closed M5 bars", log_only=ctx)
    extreme = m5[sweep]["low"] if bull else m5[sweep]["high"]
    poi = (m5[sweep]["low"] + m5[sweep]["high"]) / 2
    price = m5[i]["close"]
    if abs(price - poi) / atr > 0.6:
        return Verdict(symbol, "no_setup", "",
                       f"price {abs(price-poi)/atr:.2f} ATR from POI (>0.6)", log_only=ctx)
    if bull and price <= poi or not bull and price >= poi:
        return Verdict(symbol, "no_setup", "", "price wrong side of POI", log_only=ctx)
    sl = extreme - 0.1 * atr if bull else extreme + 0.1 * atr
    risk = abs(poi - sl)
    if risk < 0.25 * atr:
        return Verdict(symbol, "no_setup", "", "risk < 0.25 ATR", log_only=ctx)
    dest = last_level(sw_hi if bull else sw_lo, i)
    if dest is None:
        return Verdict(symbol, "no_setup", "", "no destination swing", log_only=ctx)
    cap = poi + 2.5 * atr * math.sqrt(3) if bull else poi - 2.5 * atr * math.sqrt(3)
    tp2 = min(dest, cap) if bull else max(dest, cap)
    tp2_r = abs(tp2 - poi) / risk
    blended = 0.5 + 0.5 * tp2_r
    if blended < 1.5:
        return Verdict(symbol, "no_setup", "",
                       f"blended RR {blended:.2f} < 1.5", log_only=ctx)
    spread = float(quote["ask"]) - float(quote["bid"])
    cost_r = 1.2 * spread / risk
    comp = {"htf": 20 * max(0.0, min(1.0, st["quality"])),
            "structure": 20 * (0.5 * (1 if st["struct"] == st["bias"] else 0)
                               + 0.5 * min(1, st["eff"] / 0.6))}
    score = sum(comp.values())
    setup = Setup(symbol, "BUY" if bull else "SELL", poi, sl, tp2,
                  blended, cost_r, spread, score, comp, st["regime"], atr,
                  f"{st['regime']} HTF bias {'bull' if bull else 'bear'}, "
                  f"M5 sweep of {level:.5g}, POI retest zone", log_only=ctx)
    if cost_r > COST_R_LIMIT:
        return Verdict(symbol, "skip", "cost_R",
                       f"cost_R {cost_r:.3f} > {COST_R_LIMIT:.2f}", setup, score, ctx)
    return Verdict(symbol, "setup", "", "", setup, score, ctx)


# -- throttle / base-R ledger -----------------------------------------

def base_r_of(close_rec: dict) -> float:
    """1 base-R = $6 full-size risk. Prefer recorded base_r."""
    if close_rec.get("base_r") is not None:
        return float(close_rec["base_r"])
    return float(close_rec.get("pnl") or 0.0) / FULL_BUDGET


def dd_base_r(closes: list) -> tuple[float, float]:
    """(current DD, max DD) in base-R from closed auto trades."""
    cum = peak = max_dd = 0.0
    for r in closes:
        cum += base_r_of(r)
        peak = max(peak, cum)
        max_dd = max(max_dd, peak - cum)
    return peak - cum, max_dd


def throttle_state(prev: str, dd: float) -> str:
    """Locked throttle with hysteresis, one step-up per evaluation.
    FULL dd<4; HALF 4<=dd<8 (up only dd<2); QUARTER 8<=dd<10
    (up to HALF only dd<6, never direct to FULL); dd>=10 HALTED."""
    if dd >= 10:
        return "HALTED"
    if prev == "HALTED":
        return "HALTED"          # halt = FAIL, Ezekiel review only
    if dd >= 8:
        return "QUARTER"
    if prev == "QUARTER":
        return "HALF" if dd < 6 else "QUARTER"
    if dd >= 4:
        return "HALF"
    if prev == "HALF":
        return "FULL" if dd < 2 else "HALF"
    return "FULL"


def cluster_of(symbol: str):
    for c in CLUSTERS:
        if symbol in c:
            return c
    return {symbol}


def scan(market: dict, open_positions: list, throttle: str,
         daily_pnl_usd: float, now_ts: float,
         full_budget: float = FULL_BUDGET,
         daily_lockout_usd: float = DAILY_LOCKOUT_USD) -> dict:
    """Full 17-symbol scan. market: symbol -> {m5,h1,h4,quote,spec}.
    Returns ranked eligible setups (score order, presentation
    only), per-symbol verdicts and locked-reason skips for setups
    that reached geometry but failed cost/min-lot/cluster/
    concurrency/daily-lock/throttle gates. Pure: caller journals."""
    budget = full_budget * SIZE_FACTOR[throttle]
    verdicts, setups, skips = [], [], []
    open_syms = [str(p.get("symbol")) for p in open_positions]
    for symbol in UNIVERSE:
        d = market.get(symbol) or {}
        v = evaluate_symbol(symbol, d.get("m5") or [], d.get("h1") or [],
                            d.get("h4") or [], d.get("quote"),
                            d.get("spec"), now_ts)
        verdicts.append(v)
        if v.status == "skip":                    # cost_R gate
            v.setup.budget = budget
            spec = d.get("spec")
            if spec is not None:
                dist = abs(v.setup.entry - v.setup.sl)
                v.setup.min_lot_risk = (dist + spec.spread_price) \
                    * spec.value_per_price_unit_per_lot * spec.volume_min
            skips.append(v)
            continue
        if v.status != "setup":
            continue
        s = v.setup
        gate = ""
        if throttle == "HALTED":
            gate = "throttle"
        elif daily_pnl_usd <= -daily_lockout_usd:
            gate = "daily-lock"
        elif len(open_positions) >= 2:
            gate = "concurrency"
        elif cluster_of(symbol) & set(open_syms):
            gate = "cluster"
        else:
            gate = size_setup(s, d["spec"], budget)
        if gate:
            if not s.budget:
                s.budget = budget
                spec = d.get("spec")
                if spec is not None and not s.min_lot_risk:
                    dist = abs(s.entry - s.sl)
                    s.min_lot_risk = (dist + spec.spread_price) \
                        * spec.value_per_price_unit_per_lot * spec.volume_min
            v.status, v.reason = "skip", gate
            v.detail = {
                "throttle": "DD >=10 base-R HALTED = forward FAIL",
                "daily-lock": f"daily P/L ${daily_pnl_usd:.2f} <= -${daily_lockout_usd:.2f} lockout",
                "concurrency": "max 2 concurrent positions open",
                "cluster": f"cluster {sorted(cluster_of(symbol))} already open",
                "min-lot-budget": f"min-lot risk ${s.min_lot_risk:.2f} > "
                                  f"{throttle} budget ${budget:.2f}; never oversized",
            }[gate]
            skips.append(v)
        else:
            setups.append(s)
    setups.sort(key=lambda s: -s.score)
    return {"setups": setups, "skips": skips, "verdicts": verdicts,
            "throttle": throttle, "budget": budget}

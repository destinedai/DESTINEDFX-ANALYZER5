"""A+ Setup Ranking Engine — pure-logic mirror of the EA scanner.

The EA (mt5-ea/DestinedFXTraderEA.mq5) is the execution engine; this module
mirrors its constants and decision math so strength, scoring, threshold,
risk/lot, daily-stop, session/news/spread guards and the 1-trade rule are
unit-testable off-terminal. Keep constants in sync with APLUS_* in the EA.
"""
from __future__ import annotations

UNIVERSE = ("XAUUSD", "EURUSD", "GBPUSD", "USDJPY", "AUDUSD", "USDCAD", "NZDUSD", "USDCHF", "GBPJPY", "EURJPY")  # GBPCHF excluded: not quoted/no Deriv-Demo history
CURRENCIES = ("USD", "EUR", "GBP", "JPY", "AUD", "CAD", "NZD", "CHF")
THRESHOLD = 80.0
RISK_PERCENT = 0.5
MAX_OPEN = 1
MAX_TRADES_DAY = 3
MAX_LOSSES_DAY = 2
DAILY_STOP_PERCENT = 1.0  # locked spec (was 1.5)
MIN_RR = 2.0
NEWS_BLACKOUT_SECONDS = 900
SPREAD_MAX_RATIO = 1.5
TOP_N = 3
WEIGHTS = {"htf": 25.0, "strength": 20.0, "trigger": 25.0, "poi": 15.0, "conditions": 15.0}
# Plan C (locked): partial 50% + breakeven only at +2R. The old +1R
# breakeven is superseded; no SL widening, no martingale/grid/averaging.
BREAKEVEN_AT_R = 2.0


def currency_strength(h1_moves_pct: dict[str, float]) -> dict[str, float]:
    """Strength per currency from H1 % moves across crosses, normalized.

    Pair move = strength(base) - strength(quote); average signed
    contributions per currency, divide by mean absolute strength.
    XAUUSD is excluded (treated separately via USD inverse + own trend).
    """
    totals = {c: 0.0 for c in CURRENCIES}
    counts = {c: 0 for c in CURRENCIES}
    for symbol, move in h1_moves_pct.items():
        base, quote = symbol[:3], symbol[3:6]
        if base == "XAU" or base not in totals or quote not in totals:
            continue
        totals[base] += move
        counts[base] += 1
        totals[quote] -= move
        counts[quote] += 1
    strength = {c: (totals[c] / counts[c] if counts[c] else 0.0) for c in CURRENCIES}
    present = [abs(v) for c, v in strength.items() if counts[c]]
    mean_abs = sum(present) / len(present) if present else 0.0
    if mean_abs > 0:
        strength = {c: v / mean_abs for c, v in strength.items()}
    return strength


def strength_differential(symbol: str, bias: int, strength: dict[str, float],
                          xau_move_pct: float | None = None) -> float:
    """Signed differential in the bias direction; <=0 disqualifies."""
    base, quote = symbol[:3], symbol[3:6]
    if base == "XAU":
        if xau_move_pct is None:
            return -1.0
        return bias * xau_move_pct - 0.5 * bias * strength.get("USD", 0.0)
    return bias * (strength.get(base, 0.0) - strength.get(quote, 0.0))


def score(htf_quality: float, differential: float, trigger: float, poi: float,
          session_ok: bool, spread_ratio: float, news_clear: bool) -> float:
    """Quality score 0-100 with directive weights."""
    conditions = (6.0 if session_ok else 0.0)
    conditions += 5.0 if spread_ratio <= SPREAD_MAX_RATIO else (2.0 if spread_ratio <= 2.0 else 0.0)
    conditions += 4.0 if news_clear else 0.0
    return (
        WEIGHTS["htf"] * max(0.0, min(1.0, htf_quality))
        + WEIGHTS["strength"] * max(0.0, min(1.0, differential / 2.0))
        + WEIGHTS["trigger"] * max(0.0, min(1.0, trigger))
        + WEIGHTS["poi"] * max(0.0, min(1.0, poi))
        + conditions
    )


def qualifies(total: float) -> bool:
    return total >= THRESHOLD


def session_ok(hour_gmt: int, minute_gmt: int = 0) -> bool:
    m = hour_gmt * 60 + minute_gmt
    return (480 <= m < 720) or (780 <= m < 1020)  # London 08-12, NY 13-17 GMT


def spread_ok(current_spread: float, normal_spread: float) -> bool:
    return normal_spread > 0 and current_spread <= SPREAD_MAX_RATIO * normal_spread


def news_ok(seconds_to_event: float | None) -> bool:
    return seconds_to_event is None or abs(seconds_to_event) > NEWS_BLACKOUT_SECONDS


def lot_size(equity: float, sl_distance: float, tick_value: float, tick_size: float,
             volume_min: float, volume_step: float, volume_max: float,
             cost_per_lot: float = 0.0) -> float | None:
    """Exact lot from 0.5% equity risk; None if min lot exceeds risk cap."""
    if equity <= 0 or sl_distance <= 0 or tick_value <= 0 or tick_size <= 0:
        return None
    budget = equity * RISK_PERCENT / 100.0
    loss_per_lot = sl_distance / tick_size * tick_value + cost_per_lot
    if loss_per_lot <= 0:
        return None
    raw = min(budget / loss_per_lot, volume_max)
    lot = int(raw / volume_step + 1e-9) * volume_step
    lot = round(lot, 8)
    return lot if lot >= volume_min else None


def daily_pause(trades_today: int, losses_today: int, daily_pnl: float,
                day_start_equity: float) -> str:
    if trades_today >= MAX_TRADES_DAY:
        return "Daily trade limit reached"
    if losses_today >= MAX_LOSSES_DAY:
        return "Daily stop: 2 losses"
    if day_start_equity > 0 and daily_pnl <= -day_start_equity * DAILY_STOP_PERCENT / 100.0:
        return "Daily stop: -1% equity"
    return ""


def can_open(open_bot_trades: int) -> bool:
    return open_bot_trades < MAX_OPEN

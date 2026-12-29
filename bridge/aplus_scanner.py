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


# ---------------------------------------------------------------------------
# Stateful armed-setup tracker (opportunity-expansion lane, 2026-12-29).
#
# LOG-ONLY / SCAN-ONLY infrastructure. Backtest verdict (seen-data
# exploratory, archived MT5 2019-2026, research_notes/
# opportunity-expansion-20261229/): trend-aligned pullback-confirmation
# (20 signals/~8y), armed pullback-limit (249 taken, -0.057R, PF 0.92) and
# displacement breakout (370 taken, -0.075R, PF 0.90) ALL failed the
# pre-registered acceptance gates; no expansion family is wired to entries.
# This tracker exists so armed POI/pullback setups can be observed and
# journalled in a labelled scan-only sample (sweep -> CHoCH -> retest with
# expiry) without touching execution. Enabling any family for entries is a
# new entry rule: it restarts the forward-demo clock per locked spec and
# needs its own pre-registration + acceptance evidence first.
#
# Locked gates enforced at arm time, unchanged: score Tier B >= 70
# (Tier A >= 80), RR >= MIN_RR, cost_R = spread/SL-distance <= 0.10,
# spread_ratio <= SPREAD_MAX_RATIO, London/NY session. The tracker never
# places, modifies or closes orders; it only emits events for logging.
# ---------------------------------------------------------------------------
TIER_B_MIN = 70.0
MAX_COST_R = 0.10
ARMED_EXPIRY_SECONDS = 8 * 900  # 8x M15 bars (2h), capped at session end by caller
ARMED_COOLDOWN_SECONDS = 4 * 3600  # per symbol after fill/expiry/cancel


def pullback_limit_levels(direction: int, ema20: float, atr: float,
                          pivot_extreme: float, tp: float,
                          spread: float) -> dict | None:
    """Family-B geometry: limit at the trend mean, SL beyond the last
    confirmed pivot, TP at the prior-range liquidity draw.

    Returns levels + rr/cost_r, or None if geometry is invalid. Pure math;
    gate checks live in ArmedSetupTracker.arm so rejects are logged."""
    if direction not in (1, -1) or atr <= 0 or spread < 0:
        return None
    limit = ema20 + direction * 0.10 * atr
    buffer_ = max(0.15 * atr, 2 * spread)
    sl = pivot_extreme - direction * buffer_
    dist = abs(limit - sl)
    if dist <= 0 or (tp - limit) * direction <= 0:
        return None
    if dist < 0.4 * atr or dist > 2.0 * atr:
        return None
    return {"limit": limit, "sl": sl, "tp": tp, "dist": dist,
            "rr": abs(tp - limit) / dist, "cost_r": spread / dist}


class ArmedSetupTracker:
    """One armed setup per symbol; fill / expiry / invalidation events.

    Caller feeds closed-bar/tick observations via update(); HTF alignment
    is re-checked at fill time (locked gate: direction + q >= 0.75)."""

    def __init__(self, expiry_seconds: int = ARMED_EXPIRY_SECONDS,
                 cooldown_seconds: int = ARMED_COOLDOWN_SECONDS):
        self.expiry_seconds = expiry_seconds
        self.cooldown_seconds = cooldown_seconds
        self._armed: dict[str, dict] = {}
        self._cooldown_until: dict[str, float] = {}
        self.events: list[dict] = []

    def _emit(self, kind: str, setup: dict, now: float, reason: str = "") -> dict:
        event = {"event": kind, "symbol": setup["symbol"],
                 "direction": setup["direction"], "family": setup["family"],
                 "limit": setup["limit"], "sl": setup["sl"], "tp": setup["tp"],
                 "score": setup["score"], "tier": setup["tier"],
                 "armed_at": setup["armed_at"], "at": now, "reason": reason,
                 "log_only": True}
        self.events.append(event)
        return event

    def arm(self, symbol: str, direction: int, limit: float, sl: float,
            tp: float, score: float, spread: float, spread_ratio: float,
            hour_gmt: int, minute_gmt: int, now: float,
            family: str = "armed_pullback_limit",
            session_end: float | None = None) -> tuple[bool, str]:
        """Validate locked gates and arm. Returns (armed, reject_reason)."""
        if direction not in (1, -1):
            return False, "invalid direction"
        if symbol in self._armed:
            return False, "already armed"
        if now < self._cooldown_until.get(symbol, 0):
            return False, "cooldown"
        if not session_ok(hour_gmt, minute_gmt):
            return False, "outside London/New York session"
        if spread_ratio > SPREAD_MAX_RATIO:
            return False, "spread ratio above 1.5"
        if score < TIER_B_MIN:
            return False, "score below Tier B 70"
        dist = abs(limit - sl)
        if dist <= 0 or (tp - limit) * direction <= 0 or (limit - sl) * direction <= 0:
            return False, "invalid levels"
        if abs(tp - limit) / dist < MIN_RR:
            return False, "RR below 2"
        if spread / dist > MAX_COST_R:
            return False, "cost_R above 0.10"
        expiry = now + self.expiry_seconds
        if session_end is not None:
            expiry = min(expiry, session_end)
        setup = {"symbol": symbol, "direction": direction, "limit": limit,
                 "sl": sl, "tp": tp, "score": score,
                 "tier": "A" if score >= THRESHOLD else "B",
                 "family": family, "armed_at": now, "expiry": expiry}
        self._armed[symbol] = setup
        self._emit("ARMED", setup, now)
        return True, ""

    def update(self, symbol: str, now: float, bar_high: float, bar_low: float,
               m15_close: float | None = None, ema20: float | None = None,
               atr: float | None = None, htf_bias: int = 0,
               htf_quality: float = 0.0) -> dict | None:
        """Advance one armed setup. Returns the terminal event or None.

        Fill = price touches the limit; invalidation = M15 close through
        EMA20 -/+ 0.5*ATR against the direction (trend break) checked
        before fill on the same observation; HTF must still be aligned
        with q >= 0.75 at fill or the setup is cancelled, not filled."""
        setup = self._armed.get(symbol)
        if setup is None:
            return None
        direction = setup["direction"]
        terminal = None
        if (m15_close is not None and ema20 is not None and atr is not None
                and (m15_close - (ema20 - direction * 0.5 * atr)) * direction < 0):
            terminal = self._emit("CANCELLED", setup, now, "trend break")
        elif now >= setup["expiry"]:
            terminal = self._emit("EXPIRED", setup, now, "expiry")
        elif (direction == 1 and bar_low <= setup["limit"]) or \
                (direction == -1 and bar_high >= setup["limit"]):
            if htf_bias == direction and htf_quality >= 0.75:
                terminal = self._emit("FILLED_LOG_ONLY", setup, now)
            else:
                terminal = self._emit("CANCELLED", setup, now,
                                      "HTF no longer aligned at fill")
        if terminal is not None:
            del self._armed[symbol]
            self._cooldown_until[symbol] = now + self.cooldown_seconds
        return terminal

    def armed(self, symbol: str) -> dict | None:
        setup = self._armed.get(symbol)
        return dict(setup) if setup else None

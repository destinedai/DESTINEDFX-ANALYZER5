"""Unified live-trade gate for DestinedFX (pure standard library).

This module is a *risk / eligibility gate only*.  It does not generate
signals and does not duplicate the existing modules:

* ``quantitative.py``  -- ATR / structure / session calculations
* ``market_brain.py``  -- regime / liquidity / news-cancel intelligence
* ``aplus_scanner.py`` -- scanner ranking, spread/news/lot/daily checks

Callers pass already-computed state in; :func:`evaluate_trade` combines
account, symbol-spec, market and setup facts into one fail-closed
:class:`Decision`.  No profit, win-rate or expectancy claim is made here.

Locked-spec alignment (do not silently conflict)
------------------------------------------------
Defaults in :class:`RiskConfig` follow the locked forward-demo spec
(Plan C management, max 2 open / max 1 per correlated cluster,
``cost_R <= 0.10``, 1% daily lock, 0.5% max risk per trade) and the
existing ``aplus_scanner`` constants where they agree with it
(``MIN_RR=2.0``, news blackout 900s = 15 min, ``SPREAD_MAX_RATIO=1.5``;
scanner ``MAX_OPEN=1`` is the scanner's own one-at-a-time rule, while
this gate enforces the locked forward max of 2).

Known discrepancy, resolved explicitly: ``aplus_scanner`` historically
used ``BREAKEVEN_AT_R=1.0``.  That is superseded for forward/AUTO (and
manual Plan C is the same) by the locked rule: partial close 50% and
move stop to breakeven only at ``+2R``.  :func:`management_decision`
therefore never moves to breakeven at +1R.

Clock-restart warning: if this gate is used as an *entry filter* for
the locked forward demo (rather than as a read-only advisory check),
that changes the locked entry rules and restarts the forward-demo
clock under the locked spec.  Do not wire it in as a filter silently.

Amount semantics (read before using ``user_amount``)
----------------------------------------------------
``Setup.user_amount`` is a *risk amount* in account currency: the most
the user is willing to lose on this trade (before the equity cap).
``Decision.min_safe_amount`` is therefore the minimum such risk amount
that covers one minimum lot: ``min_lot_risk + min_lot_spread_cost``.
``Decision.min_safe_capital`` answers the other common question -- how
much account capital is needed so that the configured risk percentage
of it covers a minimum lot:
``min_safe_amount / (effective_risk_pct / 100)``.
"""

from __future__ import annotations

import math
from collections import Counter
from dataclasses import dataclass, field
from typing import Any, Iterable, Mapping, Optional, Tuple, Union

__all__ = [
    "RiskConfig", "Position", "AccountState", "SymbolSpec", "MarketState",
    "Setup", "Decision", "ManagementDecision", "evaluate_trade",
    "management_decision", "explain_decision", "replay_guard",
    "asset_class_for", "cluster_for_symbol", "session_for",
]

_CRYPTO = ("BTC", "ETH", "SOL", "XRP", "ADA", "DOGE", "LTC", "BNB")
_METALS = ("XAU", "XAG", "XPT", "XPD")
_INDEX_HINTS = ("US30", "WS30", "DJ30", "US100", "USTEC", "NAS", "US500",
                "SPX", "SP500", "GER", "DAX", "DE40", "UK100", "FTSE",
                "JP225", "NIKKEI", "AUS200", "EU50", "FRA40")
_CURRENCIES = ("USD", "EUR", "GBP", "JPY", "CHF", "AUD", "NZD", "CAD",
               "SGD", "HKD", "ZAR", "MXN", "SEK", "NOK", "DKK", "PLN")


@dataclass(frozen=True)
class RiskConfig:
    """Gate thresholds; defaults = locked forward spec (see module doc)."""

    max_risk_pct: float = 0.5          # hard cap, % of equity per trade
    daily_lock_pct: float = 1.0        # daily loss lock, % of equity
    cost_r_max: float = 0.10           # spread cost / stop distance
    min_rr: float = 2.0                # aplus_scanner MIN_RR
    news_blackout_min: float = 15.0    # aplus_scanner 900s
    spread_ratio_max: float = 1.5      # aplus_scanner SPREAD_MAX_RATIO
    max_open: int = 2                  # locked forward max concurrent
    cluster_max: int = 1               # locked forward max per cluster
    stale_max_s: float = 10.0
    spike_atr_max: float = 2.5
    margin_buffer_pct: float = 20.0    # keep this % of free margin free
    drawdown_halt_r: float = 10.0


@dataclass(frozen=True)
class Position:
    """One open position, as needed for count/correlation checks."""

    symbol: str
    direction: str = "BUY"             # BUY/SELL (LONG/SHORT accepted)
    lot: float = 0.0


@dataclass(frozen=True)
class AccountState:
    balance: float
    equity: float
    free_margin: float
    leverage: float = 1.0
    currency: str = "USD"
    positions: Union[Tuple[Position, ...], int] = ()
    pending: int = 0
    daily_pnl: float = 0.0             # account currency, today
    drawdown_r: float = 0.0            # realised drawdown, in R (>=0)
    connected: bool = True


@dataclass(frozen=True)
class SymbolSpec:
    """Broker symbol specification. ``spread`` is in price units."""

    symbol: str
    contract_size: float = 100_000.0
    tick_value: float = 0.0            # account ccy per tick, per 1.0 lot
    tick_size: float = 0.0             # price units per tick
    min_lot: float = 0.01
    max_lot: float = 50.0
    lot_step: float = 0.01
    stop_level_pts: float = 0.0        # broker minimum SL/TP distance
    freeze_level_pts: float = 0.0      # broker freeze distance
    margin_per_lot: float = 0.0        # 0 => estimate from leverage
    spread: float = 0.0                # fallback if bid/ask unavailable
    swap_long: float = 0.0
    swap_short: float = 0.0
    digits: int = 5
    trade_allowed: bool = True
    session_open: bool = True


@dataclass(frozen=True)
class MarketState:
    bid: float = 0.0
    ask: float = 0.0
    quote_age_s: float = 0.0
    atr: Optional[float] = None
    atr_baseline: Optional[float] = None
    trend: str = ""                    # e.g. "up"/"down"/"range"/""
    range: bool = False                # ranging / consolidation flag
    support: Optional[float] = None
    resistance: Optional[float] = None
    liquidity_sweep: bool = False
    fake_breakout: bool = False
    news_minutes_to_event: Optional[float] = None  # signed; None=unknown
    spike_atr_multiple: Optional[float] = None     # last move / ATR
    utc_hour: int = 12
    utc_minute: int = 0
    weekday: int = 0                   # Mon=0 .. Sun=6 (UTC)
    spread_baseline: Optional[float] = None  # typical spread, price units


@dataclass(frozen=True)
class Setup:
    direction: str                     # BUY/SELL (LONG/SHORT accepted)
    entry: float
    sl: float
    tp: float
    confirmation: Union[bool, str] = False  # reversal/entry confirmation
    invalidation_price: Optional[float] = None
    risk_pct: float = 0.5              # requested % of equity
    user_amount: Optional[float] = None     # risk amount, account ccy


@dataclass(frozen=True)
class Decision:
    allowed: bool
    lot: float
    risk_amount: float                 # planned loss at SL incl. spread
    risk_pct_actual: float             # risk_amount as % of equity
    min_safe_amount: float             # min risk amount covering min lot
    margin_required: float
    reasons: Tuple[str, ...] = ()      # blocking codes; empty iff allowed
    explanation: str = ""
    checks: Mapping[str, bool] = field(default_factory=dict)
    session: str = ""
    asset_class: str = ""
    warnings: Tuple[str, ...] = ()     # non-blocking codes
    min_safe_capital: float = 0.0      # capital so risk% covers min lot
    rr: float = 0.0
    cost_r: float = 0.0


@dataclass(frozen=True)
class ManagementDecision:
    action: str                        # HOLD/PARTIAL_BE/TRAIL/CLOSE
    justification: str
    partial_pct: float = 0.0           # % to close now (PARTIAL_BE: 50)
    move_sl_to_breakeven: bool = False


# ---------------------------------------------------------------- helpers

def _norm_direction(direction: str) -> str:
    d = str(direction or "").strip().upper()
    return {"LONG": "BUY", "SHORT": "SELL"}.get(d, d)


def _clean_symbol(symbol: str) -> str:
    s = "".join(ch for ch in str(symbol or "").upper() if ch.isalnum())
    for suffix in ("M", "MICRO", "PRO", "ECN", "RAW"):  # broker suffixes
        if len(s) > 6 and s.endswith(suffix) and s[:6].isalpha():
            return s[:6]
    return s


def asset_class_for(symbol: str) -> str:
    """Return 'crypto' | 'metal' | 'index' | 'fx' | 'other'."""
    s = _clean_symbol(symbol)
    if s.startswith(_CRYPTO):
        return "crypto"
    if s.startswith(_METALS):
        return "metal"
    if any(h in s for h in _INDEX_HINTS):
        return "index"
    if len(s) >= 6 and s[:3] in _CURRENCIES and s[3:6] in _CURRENCIES:
        return "fx"
    return "other"


def cluster_for_symbol(symbol: str) -> frozenset:
    """Correlation cluster keys for ``symbol``.

    FX pairs cluster on *both* currencies (EURUSD and GBPUSD share USD;
    EURUSD and USDJPY share USD).  Metals share ``METAL`` plus their own
    code, crypto shares ``CRYPTO``, indices share ``INDEX`` -- so two
    same-direction positions sharing any key count as correlated.
    """
    s = _clean_symbol(symbol)
    cls = asset_class_for(s)
    if cls == "fx":
        return frozenset({s[:3], s[3:6]})
    if cls == "metal":
        return frozenset({"METAL", s[:3]})
    if cls == "crypto":
        return frozenset({"CRYPTO", s[:3]})
    if cls == "index":
        return frozenset({"INDEX"})
    return frozenset({s})


def session_for(utc_hour: int, utc_minute: int = 0) -> str:
    """UTC session: asia 0-7, london 7-12, overlap 12-16, ny 16-21:55,
    rollover 21:55-22:10, off_hours 22:10-24."""
    mins = (int(utc_hour) % 24) * 60 + int(utc_minute)
    for end, name in ((7 * 60, "asia"), (12 * 60, "london"),
                      (16 * 60, "overlap"), (21 * 60 + 55, "ny"),
                      (22 * 60 + 10, "rollover")):
        if mins < end:
            return name
    return "off_hours"


def _rollover_block(utc_hour: int, utc_minute: int) -> bool:
    return session_for(utc_hour, utc_minute) == "rollover"


def _floor_to_step(value: float, step: float) -> float:
    if step <= 0:
        return 0.0
    floored = math.floor(value / step + 1e-9) * step  # never round up
    decimals = max(0, -int(math.floor(math.log10(step)))) if step < 1 else 0
    return round(floored, decimals + 2)


_MESSAGES = {
    "DISCONNECTED": "terminal/account is disconnected",
    "STALE_QUOTE": "quote is stale (older than the limit)",
    "INVALID_ACCOUNT": "account equity/leverage is not usable",
    "INVALID_SPEC": "symbol specification cannot price risk (tick value/size)",
    "INVALID_SETUP": "setup levels are missing or non-positive",
    "DIRECTION_INVALID": "direction must be BUY or SELL",
    "SL_TP_WRONG_SIDE": "stop-loss/take-profit are on the wrong side of entry",
    "RR_TOO_LOW": "reward-to-risk is below the minimum",
    "NO_CONFIRMATION": "no entry/reversal confirmation yet",
    "INVALIDATION_CROSSED": "price has crossed the invalidation level",
    "INVALIDATION_WRONG_SIDE": "invalidation level is on the wrong side",
    "MARKET_CLOSED": "market/session is closed or trading is not allowed",
    "WEEKEND_CLOSED": "weekend: this market is closed",
    "ROLLOVER": "daily rollover window (wide spreads / swaps)",
    "SESSION_BLOCKED": "outside the permitted session for this asset",
    "SPREAD_COST_TOO_HIGH": "spread cost is too large versus the stop",
    "SPREAD_ABNORMAL": "spread is abnormally wide versus its baseline",
    "NEWS_BLACKOUT": "high-impact news is too close",
    "SPIKE": "price spiked too far versus ATR; do not chase",
    "STOP_TOO_CLOSE": "stop is closer than the broker stop level",
    "FREEZE_LEVEL": "stop/target sits inside the broker freeze level",
    "DAILY_LOCK": "daily loss lock reached; no new trades today",
    "DRAWDOWN_HALT": "drawdown halt reached (R limit)",
    "MAX_OPEN_TRADES": "maximum concurrent trades already open",
    "CORRELATED_EXPOSURE": "a same-direction correlated trade is already open",
    "MARGIN_INSUFFICIENT": "free margin cannot cover margin plus buffer",
    "AMOUNT_TOO_SMALL": "amount is too small for the minimum lot at this stop",
    "INVALID_QUOTE": "bid/ask quote is missing or crossed",
}


# ------------------------------------------------------------------- gate

def evaluate_trade(account: AccountState, spec: SymbolSpec,
                   market: MarketState, setup: Setup,
                   config: Optional[RiskConfig] = None) -> Decision:
    """Evaluate one proposed trade.  Fail-closed: any doubt blocks.

    Returns a :class:`Decision`; ``allowed`` is True only when
    ``reasons`` is empty.  ``lot`` is floored to the lot step, never
    rounded up, and capped by both the equity risk cap and max lot.
    """
    cfg = config or RiskConfig()
    reasons: list = []
    warnings: list = []
    checks: dict = {}

    def block(code: str, check: str) -> None:
        if code not in reasons:
            reasons.append(code)
        checks[check] = False

    def warn(code: str) -> None:
        if code not in warnings:
            warnings.append(code)

    symbol = _clean_symbol(spec.symbol)
    asset = asset_class_for(symbol)
    session = session_for(market.utc_hour, market.utc_minute)
    direction = _norm_direction(setup.direction)
    weekend = market.weekday >= 5

    # --- connectivity / quote freshness -------------------------------
    checks["connected"] = bool(account.connected)
    if not account.connected:
        block("DISCONNECTED", "connected")
    checks["quote_fresh"] = 0 <= market.quote_age_s <= cfg.stale_max_s
    if not checks["quote_fresh"]:
        block("STALE_QUOTE", "quote_fresh")
    quote_ok = market.bid > 0 and market.ask >= market.bid
    checks["quote_valid"] = quote_ok or spec.spread > 0
    if not checks["quote_valid"]:
        block("INVALID_QUOTE", "quote_valid")
    mid = (market.bid + market.ask) / 2.0 if quote_ok else setup.entry
    spread_dist = (market.ask - market.bid) if quote_ok else max(spec.spread, 0.0)

    # --- account-level halts ------------------------------------------
    account_ok = account.equity > 0 and account.leverage > 0
    checks["account_valid"] = account_ok
    if not account_ok:
        block("INVALID_ACCOUNT", "account_valid")
    daily_limit = account.equity * cfg.daily_lock_pct / 100.0
    checks["daily_lock_clear"] = account.daily_pnl > -daily_limit
    if account_ok and not checks["daily_lock_clear"]:
        block("DAILY_LOCK", "daily_lock_clear")
    checks["drawdown_clear"] = account.drawdown_r < cfg.drawdown_halt_r
    if not checks["drawdown_clear"]:
        block("DRAWDOWN_HALT", "drawdown_clear")

    positions = account.positions
    if isinstance(positions, int):
        open_count, open_positions = positions, ()
    else:
        open_positions = tuple(positions or ())
        open_count = len(open_positions)
    checks["max_open_clear"] = open_count + max(account.pending, 0) < cfg.max_open
    if not checks["max_open_clear"]:
        block("MAX_OPEN_TRADES", "max_open_clear")

    cluster = cluster_for_symbol(symbol)
    correlated = 0
    for pos in open_positions:
        if cluster & cluster_for_symbol(pos.symbol):
            if _norm_direction(pos.direction) == direction:
                correlated += 1
            else:
                warn("OPPOSITE_CORRELATED_EXPOSURE")
    checks["correlation_clear"] = correlated < cfg.cluster_max
    if not checks["correlation_clear"]:
        block("CORRELATED_EXPOSURE", "correlation_clear")

    # --- market open / session ----------------------------------------
    checks["market_open"] = bool(spec.trade_allowed and spec.session_open)
    if not checks["market_open"]:
        block("MARKET_CLOSED", "market_open")
    if weekend and asset != "crypto":
        block("WEEKEND_CLOSED", "market_open")
    if weekend and asset == "crypto":
        warn("CRYPTO_WEEKEND_LOW_LIQUIDITY")
    if _rollover_block(market.utc_hour, market.utc_minute):
        if asset in ("fx", "metal"):
            block("ROLLOVER", "rollover_clear")
        elif asset != "crypto":               # crypto exempt
            warn("ROLLOVER")
        checks.setdefault("rollover_clear", asset == "crypto")
    else:
        checks["rollover_clear"] = True

    # Session preference: warning, except indices outside overlap/NY.
    checks["session_ok"] = True
    if asset == "index" and session not in ("overlap", "ny"):
        block("SESSION_BLOCKED", "session_ok")
    elif asset == "fx":
        if "JPY" in cluster:
            if session not in ("asia", "london", "overlap", "ny"):
                warn("SESSION_MISMATCH")
        elif cluster & {"GBP", "EUR"} and session not in ("london", "overlap"):
            warn("SESSION_MISMATCH")          # GBP/EUR prefer London/overlap
        elif session in ("asia", "off_hours"):
            warn("SESSION_MISMATCH")
    elif asset == "metal" and session not in ("london", "overlap", "ny"):
        warn("SESSION_MISMATCH")              # XAU/XAG prefer London/NY
    elif asset == "crypto" and session in ("asia", "off_hours"):
        warn("CRYPTO_LOW_LIQUIDITY_SESSION")
    if spec.swap_long or spec.swap_short:
        warn("SWAP_APPLIES_IF_HELD_OVERNIGHT")

    # --- setup geometry ------------------------------------------------
    checks["direction_valid"] = direction in ("BUY", "SELL")
    if not checks["direction_valid"]:
        block("DIRECTION_INVALID", "direction_valid")
    levels_ok = setup.entry > 0 and setup.sl > 0 and setup.tp > 0
    checks["levels_valid"] = levels_ok
    if not levels_ok:
        block("INVALID_SETUP", "levels_valid")
    stop_dist = abs(setup.entry - setup.sl)
    target_dist = abs(setup.tp - setup.entry)
    rr = target_dist / stop_dist if stop_dist > 0 else 0.0
    sides_ok = levels_ok and (
        (direction == "BUY" and setup.sl < setup.entry < setup.tp) or
        (direction == "SELL" and setup.tp < setup.entry < setup.sl))
    checks["sl_tp_sides"] = bool(sides_ok)
    if levels_ok and direction in ("BUY", "SELL") and not sides_ok:
        block("SL_TP_WRONG_SIDE", "sl_tp_sides")
    checks["rr_ok"] = rr >= cfg.min_rr - 1e-9  # float-safe at exactly 2.0
    if sides_ok and not checks["rr_ok"]:
        block("RR_TOO_LOW", "rr_ok")

    confirmed = bool(setup.confirmation) and str(setup.confirmation).strip() \
        .lower() not in ("", "false", "none", "no")
    checks["confirmation"] = confirmed
    if not confirmed:
        block("NO_CONFIRMATION", "confirmation")

    checks["invalidation_clear"] = True
    if setup.invalidation_price is not None and setup.invalidation_price > 0:
        inv = setup.invalidation_price
        wrong = (direction == "BUY" and inv >= setup.entry) or \
                (direction == "SELL" and inv <= setup.entry)
        crossed = (direction == "BUY" and mid <= inv) or \
                  (direction == "SELL" and mid >= inv)
        if wrong:
            block("INVALIDATION_WRONG_SIDE", "invalidation_clear")
        elif crossed:
            block("INVALIDATION_CROSSED", "invalidation_clear")

    point = 10.0 ** (-int(spec.digits)) if spec.digits >= 0 else 0.0
    if point > 0 and stop_dist > 0:
        checks["stop_level_clear"] = \
            stop_dist / point >= spec.stop_level_pts and \
            target_dist / point >= spec.stop_level_pts
        if not checks["stop_level_clear"]:
            block("STOP_TOO_CLOSE", "stop_level_clear")
        freeze_hit = spec.freeze_level_pts > 0 and min(
            abs(mid - setup.sl), abs(mid - setup.tp)) / point \
            < spec.freeze_level_pts
        checks["freeze_clear"] = not freeze_hit
        if freeze_hit:
            block("FREEZE_LEVEL", "freeze_clear")
    else:
        checks["stop_level_clear"] = checks["freeze_clear"] = stop_dist > 0

    # --- spread / news / spike ----------------------------------------
    cost_r = spread_dist / stop_dist if stop_dist > 0 else float("inf")
    checks["spread_cost_ok"] = cost_r <= cfg.cost_r_max
    if stop_dist > 0 and not checks["spread_cost_ok"]:
        block("SPREAD_COST_TOO_HIGH", "spread_cost_ok")
    if market.spread_baseline and market.spread_baseline > 0:
        ratio = spread_dist / market.spread_baseline
        checks["spread_ratio_ok"] = ratio <= cfg.spread_ratio_max
        if not checks["spread_ratio_ok"]:
            block("SPREAD_ABNORMAL", "spread_ratio_ok")
    else:
        checks["spread_ratio_ok"] = True      # no baseline supplied

    if market.news_minutes_to_event is None:
        checks["news_clear"] = True
        warn("NEWS_TIME_UNKNOWN")
    else:
        checks["news_clear"] = \
            abs(market.news_minutes_to_event) > cfg.news_blackout_min
        if not checks["news_clear"]:
            block("NEWS_BLACKOUT", "news_clear")

    spike = market.spike_atr_multiple
    if spike is None and market.atr and market.atr_baseline:
        spike = None                          # baseline alone proves nothing
    checks["spike_clear"] = spike is None or spike <= cfg.spike_atr_max
    if not checks["spike_clear"]:
        block("SPIKE", "spike_clear")
    if market.atr is not None and market.atr <= 0:
        warn("ATR_UNAVAILABLE")

    # Context warnings only -- strategy judgement stays upstream.
    trend = str(market.trend or "").strip().lower()
    if (direction == "BUY" and trend in ("down", "bearish")) or \
       (direction == "SELL" and trend in ("up", "bullish")):
        warn("COUNTER_TREND")
    if market.range:
        warn("RANGE_MARKET")
    if market.fake_breakout:
        warn("FAKE_BREAKOUT_RISK")
    if market.liquidity_sweep:
        warn("LIQUIDITY_SWEEP_PRESENT")
    if direction == "BUY" and market.resistance and \
            setup.entry < market.resistance < setup.tp:
        warn("RESISTANCE_BEFORE_TARGET")
    if direction == "SELL" and market.support and \
            setup.tp < market.support < setup.entry:
        warn("SUPPORT_BEFORE_TARGET")

    # --- lot sizing -----------------------------------------------------
    spec_ok = spec.tick_value > 0 and spec.tick_size > 0 and \
        0 < spec.min_lot <= spec.max_lot and spec.lot_step > 0
    checks["spec_valid"] = spec_ok
    if not spec_ok:
        block("INVALID_SPEC", "spec_valid")
    risk_per_lot = (stop_dist / spec.tick_size * spec.tick_value
                    if spec_ok and stop_dist > 0 else 0.0)
    spread_per_lot = (spread_dist / spec.tick_size * spec.tick_value
                      if spec_ok else 0.0)
    total_per_lot = risk_per_lot + spread_per_lot
    min_safe_amount = total_per_lot * spec.min_lot if spec_ok else 0.0
    effective_pct = min(max(setup.risk_pct, 0.0), cfg.max_risk_pct)
    min_safe_capital = (min_safe_amount / (effective_pct / 100.0)
                        if effective_pct > 0 else 0.0)

    cap_amount = account.equity * cfg.max_risk_pct / 100.0
    requested = setup.user_amount if setup.user_amount is not None \
        else account.equity * max(setup.risk_pct, 0.0) / 100.0
    if requested > cap_amount:
        warn("AMOUNT_CAPPED_TO_RISK_LIMIT")
    budget = min(requested, cap_amount)

    lot = 0.0
    checks["amount_sufficient"] = True
    if spec_ok and total_per_lot > 0:
        if budget < min_safe_amount:
            block("AMOUNT_TOO_SMALL", "amount_sufficient")
        else:
            lot = _floor_to_step(budget / total_per_lot, spec.lot_step)
            if lot > spec.max_lot:
                lot = _floor_to_step(spec.max_lot, spec.lot_step)
                warn("LOT_CAPPED_TO_MAX")
            if lot < spec.min_lot:
                lot = 0.0
                block("AMOUNT_TOO_SMALL", "amount_sufficient")
    elif spec_ok:
        block("INVALID_SETUP", "amount_sufficient")

    risk_amount = total_per_lot * lot
    risk_pct_actual = (risk_amount / account.equity * 100.0
                       if account.equity > 0 else 0.0)

    margin_per_lot = spec.margin_per_lot
    if margin_per_lot <= 0 and account.leverage > 0 and setup.entry > 0:
        margin_per_lot = setup.entry * spec.contract_size / account.leverage
        if lot > 0:
            warn("MARGIN_ESTIMATED_FROM_LEVERAGE")
    margin_required = margin_per_lot * lot
    usable_margin = account.free_margin * (1.0 - cfg.margin_buffer_pct / 100.0)
    checks["margin_ok"] = lot == 0 or margin_required <= usable_margin
    if lot > 0 and not checks["margin_ok"]:
        block("MARGIN_INSUFFICIENT", "margin_ok")

    allowed = not reasons and lot >= spec.min_lot
    if allowed:
        explanation = (
            f"Allowed: {direction} {symbol} {lot:g} lot, risk "
            f"{risk_amount:.2f} {account.currency} "
            f"({risk_pct_actual:.2f}% of equity), RR {rr:.2f}, "
            f"spread cost {cost_r:.3f}R, session {session}.")
        if warnings:
            explanation += " Warnings: " + ", ".join(warnings) + "."
    else:
        parts = [_MESSAGES.get(r, r.lower().replace("_", " "))
                 for r in reasons] or ["lot size is zero"]
        explanation = "Blocked: " + "; ".join(parts) + "."
        if "AMOUNT_TOO_SMALL" in reasons and min_safe_amount > 0:
            explanation += (
                f" Minimum safe risk amount for {spec.min_lot:g} lot at "
                f"this stop is {min_safe_amount:.2f} {account.currency} "
                f"(needs about {min_safe_capital:.2f} {account.currency} "
                f"capital at {effective_pct:g}% risk). Widening the "
                f"amount, not the stop, is the fix; do not force it.")
        if warnings:
            explanation += " Warnings: " + ", ".join(warnings) + "."

    return Decision(
        allowed=allowed, lot=lot, risk_amount=round(risk_amount, 2),
        risk_pct_actual=round(risk_pct_actual, 4),
        min_safe_amount=round(min_safe_amount, 2),
        margin_required=round(margin_required, 2),
        reasons=tuple(reasons), explanation=explanation,
        checks=dict(checks), session=session, asset_class=asset,
        warnings=tuple(warnings),
        min_safe_capital=round(min_safe_capital, 2),
        rr=round(rr, 4), cost_r=round(cost_r, 4) if math.isfinite(cost_r) else cost_r,
    )


# ------------------------------------------------------------- management

def management_decision(profit_r: float, age: float, invalidated: bool,
                        spread_ok: bool, *, trending: bool = False,
                        config: Optional[RiskConfig] = None) -> ManagementDecision:
    """Locked Plan C management for an open trade.

    ``age`` is minutes open.  Partial 50% + breakeven only at >= +2R
    (the old aplus_scanner +1R breakeven is superseded, see module
    docstring); trailing only at >= +3R while trending; invalidation
    always closes.  Age alone never forces a close.
    """
    if invalidated:
        return ManagementDecision(
            "CLOSE", "Setup invalidated; close regardless of profit/age.")
    if profit_r <= -1.0:
        return ManagementDecision(
            "CLOSE", "Loss reached -1R; stop should have executed, close now.")
    if profit_r >= 3.0 and trending and spread_ok:
        return ManagementDecision(
            "TRAIL", "+3R or more and still trending; trail the stop, "
                     "keep the remainder running.")
    if profit_r >= 2.0:
        note = "" if spread_ok else " Spread is poor; use limit care."
        return ManagementDecision(
            "PARTIAL_BE",
            "Plan C at +2R: close 50%, move stop to breakeven." + note,
            partial_pct=50.0, move_sl_to_breakeven=True)
    if not spread_ok and profit_r > 0:
        return ManagementDecision(
            "HOLD", "In profit but spread is abnormal; hold, do not add "
                    "or move the stop into the spread.")
    stale = " Open a long time with little progress; review manually." \
        if age >= 480 and abs(profit_r) < 0.5 else ""
    return ManagementDecision(
        "HOLD", f"No Plan C trigger yet ({profit_r:+.2f}R; partial+BE "
                f"needs +2R, trail needs +3R trending)." + stale)


def explain_decision(decision: Decision) -> str:
    """One-line log representation (no credentials, no profit claim)."""
    verdict = "ALLOW" if decision.allowed else "BLOCK"
    return (f"[{verdict}] lot={decision.lot:g} risk={decision.risk_amount:.2f} "
            f"({decision.risk_pct_actual:.2f}%) rr={decision.rr:.2f} "
            f"cost_r={decision.cost_r:.3f} session={decision.session} "
            f"asset={decision.asset_class} "
            f"reasons={','.join(decision.reasons) or '-'} "
            f"warnings={','.join(decision.warnings) or '-'} :: "
            f"{decision.explanation}")


def replay_guard(cases: Iterable[Any],
                 config: Optional[RiskConfig] = None) -> dict:
    """Run the gate over historical/proposed cases and count outcomes.

    Each case is a ``Decision``, a mapping with account/spec/market/setup
    keys, or a 4-tuple in that order.  Counts only -- this says nothing
    about profitability of allowed or blocked trades.
    """
    total = allowed = 0
    reason_counts: Counter = Counter()
    warning_counts: Counter = Counter()
    for case in cases:
        if isinstance(case, Decision):
            decision = case
        elif isinstance(case, Mapping):
            decision = evaluate_trade(case["account"], case["spec"],
                                      case["market"], case["setup"], config)
        else:
            account, spec, market, setup = case  # type: ignore[misc]
            decision = evaluate_trade(account, spec, market, setup, config)
        total += 1
        allowed += int(decision.allowed)
        reason_counts.update(decision.reasons)
        warning_counts.update(decision.warnings)
    return {"total": total, "allowed": allowed, "blocked": total - allowed,
            "reasons": dict(reason_counts), "warnings": dict(warning_counts)}

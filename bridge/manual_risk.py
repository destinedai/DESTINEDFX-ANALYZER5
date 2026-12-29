"""Manual-method journal bot: auto risk engine with virtual balance.

Approved decisions (2026-12-25): risk cap 2% demo, daily lockout 4%
(two losses stop), session 07:00-13:00 WAT warn + explicit override
logged (no hard block initially), management C (+2R close 50%, SL to
breakeven), Telegram input later, existing Deriv Demo with virtual
balance simulation ($300 journal phase) for lot sizing, EA manages + alert
on disconnect. SL widening blocked; attempts logged as violations.

Trader inputs only: symbol, direction, entry, SL, TP, checklist.
Bot reads live balance/specs; sizing uses virtual balance when set.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import datetime
from zoneinfo import ZoneInfo

RISK_CAP_PERCENT = 2.0
DAILY_LOCKOUT_PERCENT = 4.0
COST_R_LIMIT = 0.10
SESSION_START_WAT = 7
SESSION_END_WAT = 13
DEFAULT_VIRTUAL_BALANCE = 300.0
SYMBOLS = ("BTCUSD", "XAUUSD")


@dataclass(frozen=True)
class SymbolSpec:
    symbol: str
    contract_size: float
    tick_size: float
    tick_value: float  # account currency per tick per 1.0 lot
    volume_min: float
    volume_step: float
    volume_max: float
    spread_price: float  # current ask-bid in price units
    slippage_price: float = 0.0

    @property
    def value_per_price_unit_per_lot(self) -> float:
        return self.tick_value / self.tick_size


@dataclass
class RiskResult:
    ok: bool
    reason: str
    symbol: str
    virtual_balance: float
    risk_budget: float
    sl_distance: float
    planned_r: float
    cost_r: float
    lot: float
    dollar_risk: float
    risk_percent: float
    min_lot_dollar_risk: float
    min_lot_risk_percent: float
    max_sl_distance_for_cap: float
    session_override_required: bool = False
    warnings: list = field(default_factory=list)


def session_state(now: datetime | None = None) -> dict:
    now = now or datetime.now(ZoneInfo("Africa/Lagos"))
    wat = now.astimezone(ZoneInfo("Africa/Lagos"))
    in_session = SESSION_START_WAT <= wat.hour < SESSION_END_WAT
    return {
        "wat": wat.isoformat(),
        "in_morning_session": in_session,
        "override_required": not in_session,
        "weekend": wat.weekday() >= 5,
        "sunday": wat.weekday() == 6,
    }


def daily_locked(day_start_virtual: float, realized_pnl_today: float,
                 losses_today: int) -> str:
    if losses_today >= 2:
        return "Daily lockout: two losses, stop for today (hard, no override)"
    if day_start_virtual > 0 and realized_pnl_today <= -day_start_virtual * DAILY_LOCKOUT_PERCENT / 100.0:
        return "Daily lockout: -4% virtual balance (hard, no override)"
    return ""


def assess(spec: SymbolSpec, direction: str, entry: float, sl: float, tp: float,
           virtual_balance: float = DEFAULT_VIRTUAL_BALANCE,
           risk_cap_percent: float = RISK_CAP_PERCENT,
           cost_r_limit: float = COST_R_LIMIT,
           now: datetime | None = None) -> RiskResult:
    if spec.symbol not in SYMBOLS:
        raise ValueError(f"symbol {spec.symbol} not in MVP scope {SYMBOLS}")
    direction = direction.upper()
    sl_distance = abs(entry - sl)
    tp_distance = abs(tp - entry)
    planned_r = tp_distance / sl_distance if sl_distance > 0 else 0.0
    cost_r = (spec.spread_price + spec.slippage_price) / sl_distance if sl_distance > 0 else math.inf
    budget = virtual_balance * risk_cap_percent / 100.0
    per_lot_loss = sl_distance * spec.value_per_price_unit_per_lot
    cost_per_lot = (spec.spread_price + spec.slippage_price) * spec.value_per_price_unit_per_lot
    min_risk = (per_lot_loss + cost_per_lot) * spec.volume_min
    max_sl = (budget / spec.volume_min - cost_per_lot) / spec.value_per_price_unit_per_lot \
        if spec.value_per_price_unit_per_lot > 0 else 0.0
    sess = session_state(now)
    warnings = []
    if sess["override_required"]:
        warnings.append("Outside 07:00-13:00 WAT: explicit override confirmation required, logged")
    if sess["weekend"]:
        warnings.append("Weekend trade flagged in journal" + (" (Sunday)" if sess["sunday"] else ""))

    def result(ok, reason, lot=0.0):
        dollar = (per_lot_loss + cost_per_lot) * lot
        return RiskResult(ok, reason, spec.symbol, virtual_balance, budget,
                          sl_distance, planned_r, cost_r, lot, dollar,
                          dollar / virtual_balance * 100 if virtual_balance else 0.0,
                          min_risk, min_risk / virtual_balance * 100 if virtual_balance else 0.0,
                          max_sl, sess["override_required"], warnings)

    if direction not in ("BUY", "SELL"):
        return result(False, "Direction must be BUY or SELL")
    if sl_distance <= 0 or tp_distance <= 0:
        return result(False, "Entry, SL and TP must be distinct")
    if direction == "BUY" and not (sl < entry < tp):
        return result(False, "BUY requires SL < entry < TP")
    if direction == "SELL" and not (tp < entry < sl):
        return result(False, "SELL requires TP < entry < SL")
    if cost_r > cost_r_limit:
        return result(False, f"cost_R {cost_r:.3f} exceeds {cost_r_limit:.2f} limit; "
                             f"SL distance must be at least {(spec.spread_price + spec.slippage_price) / cost_r_limit:.4f}")
    raw = budget / (per_lot_loss + cost_per_lot) if per_lot_loss + cost_per_lot > 0 else 0.0
    lot = math.floor(min(raw, spec.volume_max) / spec.volume_step + 1e-9) * spec.volume_step
    lot = round(lot, 8)
    if lot < spec.volume_min:
        return result(False, f"Min lot {spec.volume_min} risks ${min_risk:.2f} "
                             f"({min_risk / virtual_balance * 100:.1f}% of ${virtual_balance:.2f} virtual) "
                             f"above {risk_cap_percent:.1f}% cap. Trade not takeable at this account size. "
                             f"SL would need to be <= {max_sl:.4f} away to fit cap. Skip logged.")
    return result(True, "Within risk cap", lot)


def sl_widening_blocked(direction: str, original_sl: float, proposed_sl: float) -> bool:
    """SL may only move toward entry/profit. True = widening attempt, block + log."""
    if direction.upper() == "BUY":
        return proposed_sl < original_sl
    return proposed_sl > original_sl

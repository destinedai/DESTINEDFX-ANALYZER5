"""Bridge enforcement adapter for the forex_rules gate.

Every bridge opening-order route (file-bridge PLACE_MARKET_ORDER incl.
manual-journal carrier and labelled DEMO_TEST, and the HTTP phone
market-order route) must pass through :func:`gate_opening_order`
before a command is written/queued.  The EA mirrors the same checks
at execution (spread cost_R, stale, freeze/stop level, margin buffer,
daily lock, correlation) because quotes move between bridge and
terminal; the bridge gate is the account/spec/market decision of
record and its plain-language explanation is logged and returned.

Fail-closed data rule: symbol spec (tick value/size, lot limits,
stop/freeze levels), daily P/L and news evidence must come from the
fresh EA claim/heartbeat.  Missing data blocks with
``GATE_DATA_MISSING`` -- it is never guessed.  An EA build that does
not publish specs/daily_pnl/news therefore cannot open trades until
redeployed; scan/close/tighten routes are unaffected.

Locked-spec calibration (single source: forex_rules.RiskConfig):
0.5% max risk/trade, 1% daily lock, cost_R <= 0.10, RR >= 2,
Plan C partial+breakeven at +2R.  This supersedes the older 1%
per-trade / 2% daily / 1.5% A+ daily-stop / +1R breakeven values
wherever they conflicted.  Wiring this gate as an entry filter for
the locked forward demo changes entry rules and restarts the
forward clock under the locked spec (Ezekiel approved enforcement;
the 1-hour demo test is a separate labelled sample, not forward).
"""
from __future__ import annotations

import math
import time
from datetime import datetime, timezone

from forex_rules import (AccountState, Decision, MarketState, Position,
                         RiskConfig, Setup, SymbolSpec, evaluate_trade,
                         explain_decision)

__all__ = ["gate_opening_order", "gate_summary", "LOCKED_CONFIG"]

LOCKED_CONFIG = RiskConfig()  # 0.5% / 1% daily / cost_R 0.10 / RR 2

_SPEC_FIELDS = ("tick_value", "tick_size", "contract_size", "min_lot",
                "max_lot", "lot_step", "stop_level_pts", "freeze_level_pts")


def _num(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    value = float(value)
    return value if math.isfinite(value) else None


def _blocked(code: str, explanation: str) -> Decision:
    return Decision(allowed=False, lot=0.0, risk_amount=0.0,
                    risk_pct_actual=0.0, min_safe_amount=0.0,
                    margin_required=0.0, reasons=(code,),
                    explanation=explanation)


def gate_opening_order(*, account: dict, quote: dict, positions,
                       pending: int, symbol: str, side: str,
                       stop_loss: float, take_profit: float,
                       risk_percent: float, requested_volume: float,
                       daily_pnl, news_minutes_to_event,
                       confirmation: bool = True,
                       now_epoch: float | None = None) -> Decision:
    """Evaluate one opening order against live account/spec/market data.

    ``account`` keys: balance, equity, free_margin, leverage, currency,
    connected.  ``quote`` keys: bid, ask, digits, timestamp_ms plus the
    EA-published spec fields.  ``daily_pnl``/``news_minutes_to_event``
    of None mean the evidence is missing and the order is blocked.
    """
    now = time.time() if now_epoch is None else float(now_epoch)
    missing = [f for f in _SPEC_FIELDS if _num(quote.get(f)) is None]
    if daily_pnl is None or _num(daily_pnl) is None:
        missing.append("daily_pnl")
    if news_minutes_to_event is None or _num(news_minutes_to_event) is None:
        missing.append("news_evidence")
    for field in ("balance", "equity", "free_margin", "leverage"):
        if _num(account.get(field)) is None:
            missing.append(field)
    if missing:
        return _blocked(
            "GATE_DATA_MISSING",
            "Blocked: live gate data is missing from the terminal "
            f"({', '.join(sorted(set(missing)))}); no order was sent. "
            "The EA must publish symbol specs, daily P/L and news "
            "evidence before entries are allowed.")

    bid, ask = _num(quote.get("bid")) or 0.0, _num(quote.get("ask")) or 0.0
    stamp_ms = _num(quote.get("timestamp_ms")) or 0.0
    quote_age_s = max(0.0, now - stamp_ms / 1000.0) if stamp_ms > 0 else 9999.0
    entry = ask if str(side).upper() == "BUY" else bid
    utc = datetime.fromtimestamp(now, tz=timezone.utc)

    open_positions = tuple(
        Position(symbol=str(p.get("symbol", "")),
                 direction=str(p.get("direction", "BUY")),
                 lot=_num(p.get("volume")) or 0.0)
        for p in (positions or []) if isinstance(p, dict) and p.get("symbol"))
    decision = evaluate_trade(
        AccountState(
            balance=_num(account["balance"]), equity=_num(account["equity"]),
            free_margin=_num(account["free_margin"]),
            leverage=_num(account["leverage"]),
            currency=str(account.get("currency") or "USD"),
            positions=open_positions, pending=max(int(pending or 0), 0),
            daily_pnl=_num(daily_pnl),
            connected=bool(account.get("connected", True))),
        SymbolSpec(
            symbol=symbol, contract_size=_num(quote["contract_size"]),
            tick_value=_num(quote["tick_value"]),
            tick_size=_num(quote["tick_size"]),
            min_lot=_num(quote["min_lot"]), max_lot=_num(quote["max_lot"]),
            lot_step=_num(quote["lot_step"]),
            stop_level_pts=_num(quote["stop_level_pts"]),
            freeze_level_pts=_num(quote["freeze_level_pts"]),
            margin_per_lot=_num(quote.get("margin_per_lot")) or 0.0,
            spread=max(ask - bid, 0.0),
            digits=int(_num(quote.get("digits")) or 5)),
        MarketState(
            bid=bid, ask=ask, quote_age_s=quote_age_s,
            news_minutes_to_event=_num(news_minutes_to_event),
            utc_hour=utc.hour, utc_minute=utc.minute, weekday=utc.weekday()),
        Setup(direction=side, entry=entry, sl=float(stop_loss),
              tp=float(take_profit), confirmation=confirmation,
              risk_pct=float(risk_percent)),
        LOCKED_CONFIG)

    if decision.allowed:
        step = _num(quote["lot_step"]) or 0.01
        if requested_volume > decision.lot + step * 0.001:
            return _blocked(
                "VOLUME_EXCEEDS_SAFE_LOT",
                f"Blocked: requested {requested_volume:g} lot exceeds the "
                f"safe size {decision.lot:g} lot at {risk_percent:g}% risk "
                f"for this stop (risk {decision.risk_amount:.2f} "
                f"{account.get('currency') or 'USD'}). Reduce the lot or "
                "the stop distance; do not force it.")
        if requested_volume < (_num(quote["min_lot"]) or 0.01) - 1e-9:
            return _blocked(
                "AMOUNT_TOO_SMALL",
                "Blocked: requested volume is below the broker minimum "
                f"lot; minimum safe risk amount is "
                f"{decision.min_safe_amount:.2f} "
                f"{account.get('currency') or 'USD'}.")
    print(f"FOREX_GATE {side} {symbol} {explain_decision(decision)}",
          flush=True)
    return decision


def gate_summary(decision: Decision) -> dict:
    """Audit summary stored on the queued command (no credentials)."""
    return {"allowed": decision.allowed, "lot": decision.lot,
            "risk_amount": decision.risk_amount,
            "risk_pct_actual": decision.risk_pct_actual,
            "min_safe_amount": decision.min_safe_amount,
            "min_safe_capital": decision.min_safe_capital,
            "margin_required": decision.margin_required,
            "rr": decision.rr, "cost_r": decision.cost_r,
            "reasons": list(decision.reasons),
            "warnings": list(decision.warnings),
            "explanation": decision.explanation}

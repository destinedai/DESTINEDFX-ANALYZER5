"""Bridge forex gate adapter: fail-closed on missing live data."""
import time

from forex_gate import gate_opening_order, gate_summary

NOW = 1767225600.0  # 2026-01-01 00:00 UTC is Thu; use midday below
NOW = 1767261600.0  # 2026-01-01 10:00 UTC (London session, weekday)


def account(**kw):
    base = dict(balance=1200.0, equity=1200.0, free_margin=1200.0,
                leverage=100.0, currency="USD", connected=True)
    base.update(kw)
    return base


def quote(**kw):
    base = dict(symbol="EURUSD", bid=1.10000, ask=1.10010, digits=5,
                timestamp_ms=int(NOW * 1000), tick_value=1.0,
                tick_size=0.00001, contract_size=100000.0, min_lot=0.01,
                max_lot=50.0, lot_step=0.01, stop_level_pts=0.0,
                freeze_level_pts=0.0, margin_per_lot=1000.0)
    base.update(kw)
    return base


def gate(**kw):
    base = dict(account=account(), quote=quote(), positions=[], pending=0,
                symbol="EURUSD", side="BUY", stop_loss=1.09510,
                take_profit=1.11010, risk_percent=0.5,
                requested_volume=0.01, daily_pnl=0.0,
                news_minutes_to_event=999.0, now_epoch=NOW)
    base.update(kw)
    return gate_opening_order(**base)


def test_allowed_and_summary():
    d = gate()
    assert d.allowed, d.explanation
    s = gate_summary(d)
    assert s["allowed"] and s["lot"] == 0.01 and s["cost_r"] <= 0.10


def test_missing_spec_daily_or_news_blocks_fail_closed():
    q = quote()
    del q["tick_value"]
    assert "GATE_DATA_MISSING" in gate(quote=q).reasons
    assert "GATE_DATA_MISSING" in gate(daily_pnl=None).reasons
    assert "GATE_DATA_MISSING" in gate(news_minutes_to_event=None).reasons


def test_small_account_amount_too_small_message():
    d = gate(account=account(balance=100, equity=100, free_margin=100))
    assert not d.allowed and "AMOUNT_TOO_SMALL" in d.reasons
    assert "too small" in d.explanation.lower()
    assert d.min_safe_amount > 0 and d.min_safe_capital > 100


def test_huge_account_volume_above_safe_lot_blocked():
    d = gate(account=account(balance=10_000_000, equity=10_000_000,
                             free_margin=10_000_000),
             quote=quote(max_lot=5.0), requested_volume=50.0)
    assert not d.allowed and "VOLUME_EXCEEDS_SAFE_LOT" in d.reasons


def test_wide_spread_news_stale_margin_daily_block():
    assert not gate(quote=quote(ask=1.10100)).allowed  # cost_R 0.20
    assert "NEWS_BLACKOUT" in gate(news_minutes_to_event=5).reasons
    stale = quote(timestamp_ms=int((NOW - 60) * 1000))
    assert "STALE_QUOTE" in gate(quote=stale).reasons
    assert "MARGIN_INSUFFICIENT" in gate(
        account=account(free_margin=5.0)).reasons
    assert "DAILY_LOCK" in gate(daily_pnl=-12.0).reasons  # 1% of 1200


def test_risk_above_locked_cap_is_capped_not_honoured():
    d = gate(risk_percent=2.0)
    assert d.risk_pct_actual <= 0.5 + 1e-9


def test_correlated_open_position_blocks():
    d = gate(positions=[{"symbol": "GBPUSD", "direction": "BUY",
                         "volume": 0.01}])
    assert not d.allowed and "CORRELATED_EXPOSURE" in d.reasons

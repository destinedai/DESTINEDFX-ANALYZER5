"""Unit tests for forex_rules unified live gate (locked-spec defaults)."""
from forex_rules import (AccountState, MarketState, Position, Setup,
                         SymbolSpec, evaluate_trade, explain_decision,
                         management_decision, replay_guard, session_for)


def acct(**kw):
    base = dict(balance=1200.0, equity=1200.0, free_margin=1200.0,
                leverage=100.0, currency="USD")
    base.update(kw)
    return AccountState(**base)


def spec(**kw):
    base = dict(symbol="EURUSD", contract_size=100_000.0, tick_value=1.0,
                tick_size=0.00001, min_lot=0.01, max_lot=50.0,
                lot_step=0.01, stop_level_pts=0.0, freeze_level_pts=0.0,
                margin_per_lot=1000.0, spread=0.00010, digits=5)
    base.update(kw)
    return SymbolSpec(**base)


def mkt(**kw):
    base = dict(bid=1.10000, ask=1.10010, quote_age_s=1.0, atr=0.0010,
                utc_hour=13, utc_minute=0, weekday=2)  # Wed overlap
    base.update(kw)
    return MarketState(**base)


def setup(**kw):
    # stop 50 pips (0.0050), target 100 pips => RR 2.0
    base = dict(direction="BUY", entry=1.10010, sl=1.09510, tp=1.11010,
                confirmation=True)
    base.update(kw)
    return Setup(**base)


def test_allowed_lot_floored_never_up():
    d = evaluate_trade(acct(), spec(), mkt(), setup())
    assert d.allowed, d.explanation
    # budget 0.5% of 1200 = 6.00; risk/lot incl spread ~510 => 0.01 lot
    assert d.lot == 0.01
    assert d.risk_amount <= 6.0 + 1e-9
    assert "EURUSD" in explain_decision(d)


def test_small_account_amount_too_small_plain_language():
    d = evaluate_trade(acct(balance=100, equity=100, free_margin=100),
                       spec(), mkt(), setup(user_amount=0.50))
    assert not d.allowed and "AMOUNT_TOO_SMALL" in d.reasons
    assert d.min_safe_amount > 0.50
    assert d.min_safe_capital > 100
    assert "too small" in d.explanation.lower()


def test_huge_account_capped_by_risk_pct_and_max_lot():
    d = evaluate_trade(acct(balance=10_000_000, equity=10_000_000,
                            free_margin=10_000_000),
                       spec(max_lot=5.0, margin_per_lot=100.0), mkt(),
                       setup(user_amount=1_000_000))
    assert d.lot <= 5.0
    assert d.risk_pct_actual <= 0.5 + 1e-9 or d.lot == 5.0


def test_wide_spread_cost_r_blocks():
    d = evaluate_trade(acct(), spec(spread=0.0010),
                       mkt(ask=1.10100, spread_baseline=0.00010), setup())
    assert not d.allowed
    assert any("SPREAD" in r or "COST" in r for r in d.reasons)


def test_news_spike_stale_disconnected_block():
    for kw, code in [(dict(news_minutes_to_event=5), "NEWS"),
                     (dict(spike_atr_multiple=4.0), "SPIKE"),
                     (dict(quote_age_s=60), "STALE")]:
        d = evaluate_trade(acct(), spec(), mkt(**kw), setup())
        assert not d.allowed and any(code in r for r in d.reasons), (kw, d.reasons)
    d = evaluate_trade(acct(connected=False), spec(), mkt(), setup())
    assert not d.allowed


def test_margin_insufficient_and_daily_lock_and_drawdown():
    d = evaluate_trade(acct(free_margin=5.0), spec(margin_per_lot=1000.0),
                       mkt(), setup())
    assert not d.allowed and any("MARGIN" in r for r in d.reasons)
    d = evaluate_trade(acct(daily_pnl=-20.0), spec(), mkt(), setup())
    assert not d.allowed and any("DAILY" in r for r in d.reasons)
    d = evaluate_trade(acct(drawdown_r=10.0), spec(), mkt(), setup())
    assert not d.allowed


def test_correlation_and_max_open():
    d = evaluate_trade(acct(positions=(Position("GBPUSD", "BUY", 0.01),)),
                       spec(), mkt(), setup())
    assert not d.allowed and any("CORRELAT" in r or "CLUSTER" in r
                                 for r in d.reasons)
    d = evaluate_trade(acct(positions=(Position("USDJPY", "SELL", 0.01),
                                       Position("AUDCAD", "SELL", 0.01))),
                       spec(), mkt(), setup())
    assert not d.allowed


def test_no_confirmation_rr_and_wrong_side_block():
    assert not evaluate_trade(acct(), spec(), mkt(),
                              setup(confirmation=False)).allowed
    assert not evaluate_trade(acct(), spec(), mkt(),
                              setup(tp=1.10510)).allowed  # RR 1.0 < 2.0
    assert not evaluate_trade(acct(), spec(), mkt(),
                              setup(sl=1.10510)).allowed


def test_sessions_and_rollover_weekend():
    assert session_for(3, 0) == "asia"
    assert session_for(9, 0) == "london"
    assert session_for(14, 0) == "overlap"
    assert session_for(18, 0) == "ny"
    d = evaluate_trade(acct(), spec(), mkt(utc_hour=22, utc_minute=0), setup())
    assert not d.allowed
    d = evaluate_trade(acct(), spec(), mkt(weekday=5), setup())  # Saturday
    assert not d.allowed


def test_management_plan_c_only():
    assert management_decision(1.5, 60, False, True).action == "HOLD"
    m = management_decision(2.0, 60, False, True)
    assert m.action == "PARTIAL_BE" and m.move_sl_to_breakeven
    assert management_decision(3.5, 60, False, True,
                               trending=True).action == "TRAIL"
    assert management_decision(0.5, 60, True, True).action == "CLOSE"


def test_replay_guard_counts():
    cases = [(acct(), spec(), mkt(), setup()),
             (acct(connected=False), spec(), mkt(), setup())]
    r = replay_guard(cases)
    assert r["total"] == 2 and r["allowed"] == 1 and r["blocked"] == 1

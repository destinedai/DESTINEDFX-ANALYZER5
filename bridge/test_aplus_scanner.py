import aplus_scanner as a


def test_strength_strong_vs_weak():
    moves = {"EURUSD": 0.4, "GBPUSD": 0.2, "USDJPY": -0.3, "AUDUSD": 0.1,
             "USDCAD": -0.2, "NZDUSD": 0.0, "USDCHF": -0.1, "XAUUSD": 5.0}
    s = a.currency_strength(moves)
    assert s["EUR"] > s["JPY"] > s["USD"]
    assert a.strength_differential("EURUSD", 1, s) > 0
    assert a.strength_differential("EURUSD", -1, s) < 0  # weakest-pair chasing forbidden


def test_score_and_threshold():
    perfect = a.score(1.0, 2.0, 1.0, 1.0, True, 1.0, True)
    assert perfect == 100.0 and a.qualifies(perfect)
    weak = a.score(1.0, 0.5, 0.6, 0.33, True, 1.0, True)
    assert weak < a.THRESHOLD and not a.qualifies(weak)
    assert a.qualifies(80.0) and not a.qualifies(79.9)


def test_lot_size_per_symbol_and_min_lot_skip():
    # EURUSD: equity 100k, risk 500, SL 0.0020, tick 1.0/0.00001 -> 2.5 lots
    assert a.lot_size(100000, 0.0020, 1.0, 0.00001, 0.01, 0.01, 50.0) == 2.5
    # XAUUSD: SL 5.0, tick value 1.0 per 0.01 -> loss/lot 500 -> 1.0 lot
    assert a.lot_size(100000, 5.0, 1.0, 0.01, 0.01, 0.01, 50.0) == 1.0
    # tiny equity: min lot exceeds risk cap -> skip
    assert a.lot_size(100, 0.0020, 1.0, 0.00001, 0.01, 0.01, 50.0) is None


def test_daily_stop_logic():
    assert a.daily_pause(3, 0, 100, 100000)
    assert a.daily_pause(1, 2, -50, 100000)
    assert a.daily_pause(1, 1, -1500, 100000)
    assert a.daily_pause(1, 1, -100, 100000) == ""


def test_session_news_spread_guards():
    assert a.session_ok(9) and a.session_ok(14)
    assert not a.session_ok(7) and not a.session_ok(18)
    assert a.news_ok(901) and not a.news_ok(900) and a.news_ok(None)
    assert a.spread_ok(15, 10) and not a.spread_ok(16, 10)


def test_one_trade_enforcement():
    assert a.can_open(0) and not a.can_open(1)

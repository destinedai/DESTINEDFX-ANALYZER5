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


# --- Armed-setup tracker (log-only; expansion backtest failed acceptance) ---
def _arm(tracker, **over):
    kw = dict(symbol="EURUSD", direction=1, limit=1.1000, sl=1.0980,
              tp=1.1050, score=85.0, spread=0.00011, spread_ratio=1.0,
              hour_gmt=9, minute_gmt=0, now=1_000_000.0)
    kw.update(over)
    return tracker.arm(**kw)


def test_pullback_limit_levels_geometry():
    lv = a.pullback_limit_levels(1, ema20=1.1000, atr=0.0010,
                                 pivot_extreme=1.0985, tp=1.1050, spread=0.00011)
    assert lv is not None and lv["limit"] > 1.1000 and lv["sl"] < 1.0985
    assert lv["rr"] >= 2 and lv["cost_r"] <= 0.10
    # TP on wrong side / dist too wide -> invalid geometry
    assert a.pullback_limit_levels(1, 1.1000, 0.0010, 1.0985, 1.0990, 0.00011) is None
    assert a.pullback_limit_levels(1, 1.1000, 0.0010, 1.0900, 1.1050, 0.00011) is None
    short = a.pullback_limit_levels(-1, 1.1000, 0.0010, 1.1015, 1.0950, 0.00011)
    assert short is not None and short["limit"] < 1.1000 and short["sl"] > 1.1015


def test_armed_tracker_locked_gates_reject():
    t = a.ArmedSetupTracker()
    assert _arm(t, score=69.9)[0] is False          # Tier B floor
    assert _arm(t, tp=1.1030)[0] is False           # RR 1.5 < 2
    assert _arm(t, spread=0.00030)[0] is False      # cost_R 0.15 > 0.10
    assert _arm(t, spread_ratio=1.6)[0] is False    # spread ratio gate
    assert _arm(t, hour_gmt=18)[0] is False         # outside session
    assert _arm(t, sl=1.1010)[0] is False           # SL wrong side
    ok, _ = _arm(t)
    assert ok and t.armed("EURUSD")["tier"] == "A"
    assert _arm(t)[0] is False                      # one armed per symbol


def test_armed_tracker_fill_expiry_invalidation_cooldown():
    t = a.ArmedSetupTracker()
    assert _arm(t, score=75.0)[0]
    assert t.armed("EURUSD")["tier"] == "B"
    # no touch yet
    assert t.update("EURUSD", 1_000_300.0, 1.1010, 1.1005,
                    htf_bias=1, htf_quality=0.9) is None
    # touch with HTF still aligned -> log-only fill event, cooldown starts
    ev = t.update("EURUSD", 1_000_600.0, 1.1008, 1.0999,
                  htf_bias=1, htf_quality=0.9)
    assert ev["event"] == "FILLED_LOG_ONLY" and ev["log_only"] is True
    assert t.armed("EURUSD") is None
    assert _arm(t, now=1_000_900.0)[0] is False     # 4h cooldown
    assert _arm(t, now=1_000_600.0 + 4 * 3600 + 1)[0]
    # expiry
    ev = t.update("EURUSD", 1_000_600.0 + 4 * 3600 + 1 + 8 * 900,
                  1.1010, 1.1005, htf_bias=1, htf_quality=0.9)
    assert ev["event"] == "EXPIRED"
    # trend-break invalidation beats fill
    t2 = a.ArmedSetupTracker()
    assert _arm(t2)[0]
    ev = t2.update("EURUSD", 1_000_300.0, 1.1008, 1.0990,
                   m15_close=1.0990, ema20=1.1000, atr=0.0010,
                   htf_bias=1, htf_quality=0.9)
    assert ev["event"] == "CANCELLED" and ev["reason"] == "trend break"
    # HTF flipped at touch -> cancelled, never filled
    t3 = a.ArmedSetupTracker()
    assert _arm(t3)[0]
    ev = t3.update("EURUSD", 1_000_300.0, 1.1008, 1.0999,
                   htf_bias=-1, htf_quality=0.9)
    assert ev["event"] == "CANCELLED"
    # session-end caps expiry
    t4 = a.ArmedSetupTracker()
    assert _arm(t4, session_end=1_000_600.0)[0]
    assert t4.armed("EURUSD")["expiry"] == 1_000_600.0

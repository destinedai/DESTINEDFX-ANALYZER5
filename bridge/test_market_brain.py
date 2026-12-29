import market_brain as b

def test_regime_classifier_and_eligibility():
    assert b.classify_regime(1, 0.1, 50, 0.7, 0.5)["regime"] == "TRENDING"
    assert b.classify_regime(0, 0.0, 50, 0.2, 0.2)["regime"] == "RANGING"
    assert b.classify_regime(1, 0.1, 90, 0.7, 1.5)["regime"] == "EXPANSION"
    assert b.classify_regime(0, 0.0, 10, 0.2, 0.2)["regime"] == "COMPRESSION"
    assert b.classify_regime(-1, -0.1, 50, 0.5, 1.0, choch=True)["regime"] == "REVERSAL-RISK"
    assert "mean-reversion" not in b.classify_regime(1,0.1,90,0.7,1.5)["eligible_strategies"]
    assert "breakout-momentum" in b.classify_regime(0,0,10,0.2,0.2)["eligible_strategies"]

def test_liquidity_map_and_destination_rr():
    liq = b.liquidity_map(1.2700, [1.2740, 1.2800], [1.2660, 1.2600], 0.005)
    assert liq["nearest_above"] == 1.2740 and liq["nearest_below"] == 1.2660
    d = b.destination(1.2700, 1, liq, 1.2700, 1.2680)
    assert d["destination"] == 1.2740 and d["rr"] == 2.0 and d["tradable"]
    assert not b.destination(1.2700, 1, liq, 1.2700, 1.2670)["tradable"]  # <1:2 skip

def test_amd_filter_only():
    assert b.amd_phase(3, 1.0, False, False)["phase"] == "ACCUMULATION"
    assert b.amd_phase(9, 1.0, True, False)["phase"] == "MANIPULATION"
    assert b.amd_phase(14, 1.0, True, True)["phase"] == "DISTRIBUTION"
    assert b.amd_phase(9, 1.0, True, False)["filter_only"]

def test_pattern_detectors():
    atr = 0.0010
    assert b.detect_pattern([1.10,1.12,1.10],[1.08,1.085,1.09],atr)["type"] == "HEAD_AND_SHOULDERS"
    assert b.detect_pattern([1.12,1.115,1.11],[1.10,1.08,1.10],atr)["type"] == "INVERSE_HEAD_AND_SHOULDERS"
    assert b.detect_pattern([1.10,1.10],[1.08,1.09],atr)["type"] in ("DOUBLE_TOP","ASCENDING_TRIANGLE")
    assert b.detect_pattern([1.12,1.11],[1.10,1.10],atr)["type"] in ("DOUBLE_BOTTOM","DESCENDING_TRIANGLE")
    assert b.detect_pattern([1.10,1.10],[1.08,1.09],atr)["completion"] > 0
    p = b.detect_pattern([1.10,1.12,1.10],[1.08,1.085,1.09],atr)
    assert b.pattern_adjustment(p, -1, True, False, True) > 0
    assert b.pattern_adjustment(p, -1, True, True, False) < 0  # trap penalty
    assert b.detect_pattern([1.1],[1.0],atr)["type"] == "NONE"

def test_macro_unavailable_renormalizes():
    m = b.macro_score("EURUSD", 1, None, None, -1.0, 1.0)
    assert "DXY:UNAVAILABLE" in m["modules"] and 0 <= m["score"] <= 1
    assert b.macro_score("EURUSD", 1, -1, 0.5, -1.0, 2.0)["score"] == 1.0

def test_tier_gating():
    full = dict(sweep=True, bos_choch=True, poi_retest=True, regime_agreement=True, destination_rr=True)
    assert b.tier_gate(85, {}, 0) == {"trade": True, "tier": "A", "risk_percent": 0.5, "reason": "Tier A"}
    g = b.tier_gate(74, full, 0); assert g["trade"] and g["risk_percent"] == 0.25
    assert not b.tier_gate(74, {**full, "sweep": False}, 0)["trade"]
    assert not b.tier_gate(74, full, 1)["trade"]  # Tier B max 1/day
    assert not b.tier_gate(69.9, full, 0)["trade"]  # below 70 never trades

def test_focus_switch_hysteresis():
    ranked = [("GBPUSD", 74), ("EURUSD", 77)]
    assert b.focus_pair(ranked, "GBPUSD") == "GBPUSD"  # <5 overtake keeps focus
    assert b.focus_pair([("GBPUSD",74),("EURUSD",80)], "GBPUSD") == "EURUSD"
    assert b.focus_pair(ranked, None) == "EURUSD"

def test_ensemble_conflict_wait():
    votes = [{"strategy":"a","vote":1,"confidence":0.9,"regime_suitability":1},
             {"strategy":"b","vote":-1,"confidence":0.9,"regime_suitability":1}]
    assert b.ensemble(votes)["decision"] == 0
    votes[1]["vote"] = 1
    e = b.ensemble(votes); assert e["decision"] == 1 and e["agreement"] == 2
    assert b.ensemble([])["decision"] == 0

def test_lifecycle_rules():
    base = dict(profit_r=0, age_m5_candles=1, invalidated=False, destination_reached=False,
                opposite_choch=False, stalled=False, news_approaching=False,
                session_ended=False, partial_done=False)
    assert b.lifecycle(**{**base,"invalidated":True})["action"] == "CLOSE"
    assert b.lifecycle(**{**base,"destination_reached":True})["action"] == "CLOSE"
    assert b.lifecycle(**{**base,"age_m5_candles":12})["action"] == "CLOSE"  # time stop
    assert b.lifecycle(**{**base,"profit_r":1.0})["action"] == "HOLD"  # Plan C: no partial/BE at +1R
    assert b.lifecycle(**{**base,"profit_r":2.0})["action"] == "PARTIAL_BREAKEVEN"
    assert b.lifecycle(**{**base,"profit_r":1.3,"stalled":True})["action"] == "CLOSE"
    assert b.lifecycle(**{**base,"news_approaching":True})["action"] == "CLOSE"
    assert b.lifecycle(**base)["action"] == "HOLD"

def test_cooldown_loss_block_daily():
    assert not b.next_trade_gate(100, 200, "EURUSD", {}, 0, 0, 0)["trade"]
    assert not b.next_trade_gate(5000, 0, "EURUSD", {"EURUSD": 6000}, 0, 0, 0)["trade"]
    assert not b.next_trade_gate(5000, 0, "EURUSD", {}, 3, 0, 0)["trade"]
    assert b.next_trade_gate(5000, 0, "GBPUSD", {"EURUSD": 6000}, 1, 0, 0)["trade"]

def test_journal_expectancy_weights_disable():
    j = b.Journal()
    for r in [1.0, -0.5, 2.0]:
        j.record(strategy="smc", regime="TRENDING", session="London", symbol="EURUSD", outcome_r=r)
    for _ in range(10):
        j.record(strategy="bad", regime="RANGING", session="London", symbol="GBPUSD", outcome_r=-0.5)
    s = j.stats("strategy")
    assert s["smc"]["trades"] == 3 and s["smc"]["expectancy_r"] > 0
    assert j.weights()["bad"] == 0.0  # losing combo auto-disabled
    assert 0.5 <= j.weights()["smc"] <= 1.5
    assert j.best("session") == "London"

def test_live_pulse_responsiveness_without_forcing():
    # Graded HTF moves instead of binary freeze; entry needs quality>=0.75
    assert b.graded_htf(1, 1, 1, 1)["entry_grade"]
    weak = b.graded_htf(1, 0, 0, 1)
    assert 0 < weak["quality"] < 0.75 and not weak["entry_grade"]
    assert b.blended_strength_move(1.0, None, None) == 1.0
    assert b.blended_strength_move(None, None, None) is None
    assert b.blended_strength_move(0.0, 1.0, 2.0) > 0  # live M15/M5 move strength intra-hour
    # Partial confluence credit moves score before full setup
    t1, p1 = b.partial_trigger_points("SMC/ICT waiting BOS/CHOCH displacement", False, True)
    t2, p2 = b.partial_trigger_points("waiting POI retest BOS liquidity-sweep Homma FVG order-block discount", False, True)
    assert t2 > t1 and p2 > p1
    assert b.partial_trigger_points("setup", True, True) == (25.0, 15.0)
    # Pulse bounded and never authorizes entry; opposite Homma cancels momentum
    assert b.live_pulse(2, False, 2.0, 2.0, 0.5)["pulse_adj"] <= 6.0
    assert b.live_pulse(0, True, -2.0, 1.0, -0.5)["pulse_adj"] >= -6.0
    assert not b.live_pulse(2, False, 2.0, 2.0, 0.5)["authorizes_entry"]
    # Exact cancel reasons
    assert "session" in b.cancel_reason(False, 1.0, False, 1.0, 90, "x")
    assert "spread" in b.cancel_reason(True, 2.0, False, 1.0, 90, "x")
    assert "NEWS" in b.cancel_reason(True, 1.0, True, 1.0, 90, "x")
    assert "H4/H1" in b.cancel_reason(True, 1.0, False, 0.5, 90, "x")
    assert "below 70" in b.cancel_reason(True, 1.0, False, 1.0, 43, "x")

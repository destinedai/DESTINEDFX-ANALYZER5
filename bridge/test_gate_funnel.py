import gate_funnel as gf
import market_brain as b


def test_funnel_counts_first_indep_sole_and_pass():
    evs = [
        {"swing": True, "bos_choch": True, "_example": {"sym": "EURUSD"}},
        {"swing": True, "bos_choch": False},
        {"swing": False},
    ]
    # restrict to two gates for a hand-checkable funnel
    out = gf.funnel(evs, gates=("swing", "bos_choch"))
    assert out["total"] == 3 and out["passes"] == 1
    assert out["gates"]["swing"]["first_fail"] == 1
    assert out["gates"]["bos_choch"]["first_fail"] == 1
    assert out["gates"]["bos_choch"]["sole_blocker"] == 1
    assert out["gates"]["bos_choch"]["indep_fail"] == 1
    assert out["gates"]["bos_choch"]["indep_n"] == 2  # undefined after swing fail


def test_funnel_absent_gate_is_not_assumed_clear():
    out = gf.funnel([{"session": True}], gates=("session", "news_clear"))
    assert out["passes"] == 0  # news absent != news clear
    assert out["gates"]["news_clear"]["indep_n"] == 0


def test_macro_non_usd_pair_renormalizes_dxy():
    # EURGBP has no USD leg: DXY must not force a 0 part.
    m = b.macro_score("EURGBP", -1, 1, None, 0.4, 1.55)
    assert "DXY:n/a-nonUSD" in m["modules"]
    assert m["score"] == round(min(1.0, 1.55 / 2.0), 3)


def test_macro_flat_dxy_is_neutral_not_bearish():
    m = b.macro_score("EURUSD", 1, 0, None, 0.0, 2.0)
    assert m["score"] == 0.75  # (0.5 neutral + 1.0 strength) / 2


def test_macro_gold_is_log_only_context():
    with_gold = b.macro_score("EURUSD", 1, None, 0.5, -1.0, 1.0)
    without = b.macro_score("EURUSD", 1, None, None, -1.0, 1.0)
    assert with_gold["score"] == without["score"]  # gold never scored silently
    assert with_gold["gold_context"]["inverse_agree"] is True
    assert without["gold_context"] is None
    assert "DXY:UNAVAILABLE" in with_gold["modules"]

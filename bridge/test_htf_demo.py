"""HTF Demo test wiring (2026-12-29): separate $2,400 ledger, 0.25%
risk, +1R partial/BE (NO Plan C), DEMO only at every layer.
Forward $1,200/0.5% Plan C spec untouched."""
from pathlib import Path

import forward_scanner as fwd
import telegram_checklist as tg

ROOT = Path(__file__).resolve().parent.parent


def test_htf_config_separate_from_forward():
    assert fwd.HTF_VIRTUAL_BALANCE == 2400.0
    assert fwd.HTF_RISK_PERCENT == 0.25
    assert fwd.HTF_FULL_BUDGET == 6.00
    assert fwd.HTF_DAILY_LOCKOUT_USD == 9.00
    assert fwd.HTF_PLAN == "HTF_PARTIAL_BE_1R"
    assert fwd.HTF_SOURCE == "htf_demo_test"
    # Forward locked spec unchanged.
    assert fwd.VIRTUAL_BALANCE == 1200.0
    assert fwd.FULL_BUDGET == 6.00
    assert fwd.DAILY_LOCKOUT_USD == 12.00
    assert fwd.COST_R_LIMIT == 0.10


def test_htf_management_trigger_1r_not_plan_c():
    assert tg.management_action(
        "HTF_PARTIAL_BE_1R", "BUY", 100.0, 99.0, 101.0,
        False) == "CLOSE_50_AND_BREAKEVEN"
    assert tg.management_action(
        "HTF_PARTIAL_BE_1R", "BUY", 100.0, 99.0, 100.5,
        False) == "HOLD"
    assert tg.management_action(
        "C_PARTIAL_BE_2R", "BUY", 100.0, 99.0, 101.0,
        False) == "HOLD"


def test_bridge_htf_passthrough_demo_only():
    src = (ROOT / "bridge" / "app.py").read_text()
    assert "cfg.get('htf_demo_test') is True" in src
    assert "HTF Demo test is DEMO only; LIVE refused" in src
    assert "HTF Demo test requires HTF_PARTIAL_BE_1R plan" in src
    assert "HTF Demo test risk exceeds 0.25% cap" in src
    assert "out['test_label']='HTF_DEMO_TEST'" in src


def test_ea_htf_gate_and_plan():
    src = (ROOT / "mt5-ea" / "DestinedFXTraderEA.mq5").read_text()
    assert "bool HtfDemoGate(" in src
    assert "blended<1.5-0.001" in src
    assert "costR>0.10" in src
    assert "riskUsd>6.01" in src
    assert '"DFX HTF DEMO"' in src
    assert "HTF_DEMO_TEST LIVE hard-refused" in src
    assert "profitR>=1.0&&!PartialAlreadyDone(ticket)" in src

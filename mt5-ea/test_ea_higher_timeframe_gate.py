from pathlib import Path

EA = Path(__file__).with_name("DestinedFXTraderEA.mq5").read_text(encoding="utf-8")


def test_every_automatic_ea_entry_is_gated_by_closed_higher_timeframe_structure():
    gate_start = EA.index("bool ConfirmHigherTimeframeDirection(")
    gate_end = EA.index("int VolDigits(", gate_start)
    gate = EA[gate_start:gate_end]
    assert "HigherTimeframeFor(executionTf)" in gate
    assert "ClosedRates(sym,higherTf,higher,80)" in gate
    assert "HTF bias: HH/HL" in gate and "HTF bias: LH/LL" in gate
    assert "iADX" not in gate and "EmaClosed" not in gate  # structure only, no indicators
    assert "higherHigh&&higherLow" in gate
    assert "lowerHigh&&lowerLow" in gate
    assert "bool ranging=" in gate
    assert "if(ranging)" in gate
    assert 'if(bull&&!uptrend)' in gate
    assert 'if(!bull&&!downtrend)' in gate
    assert "No higher timeframe exists" in gate
    scan_start = EA.index("void Scan()")
    scan_end = EA.index("bool Ack(", scan_start)
    scan = EA[scan_start:scan_end]
    # Brain Scan: graded HTF bias gates entry before any Place() call.
    assert "AplusHtfBiasGraded(sym,htfQ)" in scan
    assert "bool htfOk=(bias!=0&&htfQ>=0.75)" in scan
    assert "if(rankHtfQ[i]<0.75)" in scan
    assert scan.index("FindSmcIctSetup(") < scan.index("Place(bestSym,PERIOD_M5,bestBull")
    assert scan.index("if(rankHtfQ[i]<0.75)") < scan.index("Place(bestSym,PERIOD_M5,bestBull")


def test_bot_start_keeps_market_watch_auto_scan_and_never_replaces_it_with_phone_symbol():
    assert 'StringCompare(symbols[0],"AUTO",false)==0' in EA
    assert "ExpandMarketWatchSymbols" in EA
    assert "APLUS_UNIVERSE[i]" in EA
    assert 'g_state="RUNNING"' in EA
    assert "Scan();" in EA

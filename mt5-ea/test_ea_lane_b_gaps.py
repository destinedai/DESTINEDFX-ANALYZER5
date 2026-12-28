"""Lane B EA fail-closed gaps: source contracts (no MT5 compiler here)."""
from pathlib import Path

EA = (Path(__file__).parent / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
POLL = EA[EA.index("void PollFileCommand(){"):EA.index("void Heartbeat(){")]


def test_universe_17_terminal_resolved_not_hardcoded_suffixes():
    assert 'APLUS_UNIVERSE[17]' in EA
    for sym in ("XAGUSD", "EURGBP", "BTCUSD", "ETHUSD", "US30", "US100", "SPX500"):
        assert f'"{sym}"' in EA
    assert "SymbolsTotal(false)" in EA  # full catalogue enumeration
    assert '".a",".pro",".raw"' not in EA  # no hardcoded suffix list
    assert "ambiguous terminal variants" in EA  # cent/micro ambiguity fails closed
    assert "SYMBOL_TRADE_MODE_FULL" in EA


def test_scanner_depth_and_arrays_17():
    assert "CandleDepthOk" in EA and "insufficient candle depth" in EA
    assert "syms[17]" in EA and "MathMin(17,ArraySize(g_symbols))" in EA
    assert "universe_resolved" in EA


def test_file_bridge_place_goes_through_gates_no_direct_buy_sell():
    assert "ExecutePhoneMarketOrder(cfg,requestId,outcome,msg)" in POLL
    assert "ExecutePhonePositionStopTighten(cfg,requestId,requestId,outcome,msg)" in POLL
    # Direct Buy/Sell exists ONLY in the narrow DEMO_TEST branch
    # (DEMO + exactly 0.01 + label); every other file order is gated.
    demo = POLL.split('JStr(ConfigObject(body),"demo_test","")=="true"', 1)[1]
    demo, rest = demo.split('}else if(action=="PLACE_MARKET_ORDER"){', 1)
    assert demo.count("trade.Buy(") == 1 and demo.count("trade.Sell(") == 1
    assert 'trade.Buy(0.01,sym,0,sl,tp,"DFX DEMO TEST")' in demo
    assert "trade.Buy(" not in rest and "trade.Sell(" not in rest
    assert "FILECMD duplicate request_id" in POLL
    assert "FILECMD stale/future command" in POLL


def test_magic_scope_close_tighten_cancel():
    assert POLL.count("POSITION_MAGIC") >= 1
    assert "no Bot-owned position matches" in POLL
    assert "Position is not Bot-owned (magic scope)" in EA
    assert "magic scope: manual/other-EA positions are never Bot close targets" in EA


def test_live_lease_conveyed_and_required_in_ea():
    assert "ApplyConveyedLiveLease" in EA
    assert "live_authorized_login" in EA and "live_authorized_server" in EA
    assert 'g_mainDiscoveryStatus=leaseOk?"ONLINE":"LIVE_LEASE_MISSING"' in EA
    assert "START without validated config rejected" in POLL


def test_risk_costs_swap_currency_spread_baseline():
    assert "SwapCostPerLot" in EA and "SYMBOL_SWAP_ROLLOVER3DAYS" in EA
    assert 'AccountInfoString(ACCOUNT_CURRENCY)!="USD"' in EA
    assert "TimeToStruct(TimeTradeServer(),now)" in EA  # server-time bucket
    assert "Sparse same-session sample: no baseline, fail closed" in EA
    assert "account_currency" in EA and "margin_mode" in EA


def test_news_fail_closed_both_modes():
    assert "DEMO entry allowed" not in EA
    assert "calendar event could not be resolved; entry blocked" in EA
    assert "NewsCurrencies" in EA


def test_history_scope_and_monitoring_magics():
    assert "BOT_MANAGED_MAGIC_90D_MAX100" in EA
    assert "emitted<100" in EA
    assert '\\"magic\\":%I64u' in EA
    # daily stats floating is own-magic, not ACCOUNT_PROFIT blend
    stats = EA[EA.index("void AplusDailyStats"):EA.index("BrainRegime")]
    assert "AccountInfoDouble(ACCOUNT_PROFIT)" not in stats

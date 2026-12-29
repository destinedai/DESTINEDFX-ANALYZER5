from pathlib import Path


def _scrub(source: str) -> str:
    out = []
    i = 0
    mode = "code"
    while i < len(source):
        if mode == "code":
            if source.startswith("//", i):
                mode = "line"
                i += 2
                continue
            if source.startswith("/*", i):
                mode = "block"
                i += 2
                continue
            if source[i] == '"':
                mode = "string"
                i += 1
                continue
            if source[i] == "'":
                mode = "char"
                i += 1
                continue
            out.append(source[i])
            i += 1
        elif mode == "line":
            if source[i] == "\n":
                mode = "code"
                out.append("\n")
            i += 1
        elif mode == "block":
            if source.startswith("*/", i):
                mode = "code"
                i += 2
            else:
                i += 1
        else:
            terminator = '"' if mode == "string" else "'"
            if source[i] == "\\":
                i += 2
            elif source[i] == terminator:
                mode = "code"
                i += 1
            else:
                i += 1
    return "".join(out)


def test_ea_source_contract_and_balanced_delimiters():
    root = Path(__file__).resolve().parent
    source = (root / "DestinedFXTraderEA.mq5").read_text()
    readme = (root / "README.md").read_text()
    heartbeat = source[source.index("void Heartbeat()") : source.index("int OnInit()")]
    checks = {
        "heartbeat cadence 5s": "InpHeartbeatSeconds=5" in source,
        "poll cadence 2s": "InpPollSeconds=2" in source and "EventSetTimer(g_fileBridge?2:" in source,
        "revoked token fails closed": "code==401||code==403" in source and "RevokeSession" in source and 'g_state="STOPPED"' in source and 'FileDelete("DestinedFX_terminal_token.txt")' in source and 'g_terminalToken=""' in source,
        "stale heartbeat fails closed": "HEARTBEAT_STALE_SECONDS 15" in source and "TimeGMT()-g_lastHeartbeatAcceptedUtc>=HEARTBEAT_STALE_SECONDS" in source and "No accepted heartbeat within HEARTBEAT_STALE_SECONDS=15" in source,
        "trade gate requires fresh accepted heartbeat": "g_lastHeartbeatAcceptedUtc==0||TimeGMT()-g_lastHeartbeatAcceptedUtc>=HEARTBEAT_STALE_SECONDS" in source and 'if(g_state!="RUNNING"' in source,
        "heartbeat excludes app-only fields": all(x not in heartbeat for x in ["pairing_status", "terminal_online", "heartbeat_age_seconds", "ea_state", "last_heartbeat_at", "last_command"]),
        "heartbeat required fields": all(('\\"' + x + '\\"') in heartbeat for x in ["state", "timestamp", "terminal_connected", "trade_allowed", "account", "account_mode", "configuration", "last_signal", "last_error", "open_positions", "active_orders", "closed_deals"]),
        "ISO UTC formatter": "T%02d:%02d:%02dZ" in source and "IsoUtc(TimeGMT())" in heartbeat and "TimeToString" not in source,
        "no body NUL sent": "if(n>0&&data[n-1]==0)ArrayResize(data,n-1)" in source,
        "nested command runtime config": "ConfigObject(obj)" in source and "ValidConfig(cfgobj,syms,tfs,risk,daily,concurrent,why)" in source,
        "all managed strategies accepted": all(x in source for x in ["smc-confluence-1.0.0", "ict-silver-bullet", "wyckoff-schematics", "supply-and-demand", "breakout-momentum", "mean-reversion", "trend-following", "liquidity-stop-hunts"]),
        "all managed strategies have actual setup paths": all(x in source for x in ["FindSmcSetup", "FindIctSetup", "FindWyckoffSetup", "FindSupplyDemandSetup", "FindBreakoutSetup", "FindMeanReversionSetup", "FindTrendSetup", "FindLiquiditySetup", "FindStrategySetup"]),
        "closed candle strategy evidence": all(x in source for x in ["CopyRates(sym,tf,1,need", "FindSmcIctSetup", "CHOCH", "liquidity-sweep/inducement", "order-block", "OTE", "killzone"]),
        "strategy selection reaches telemetry": "Esc(g_strategy)" in source and '\\"strategy\\":\\"%s\\"' in source,
        "conservative initial volume and controlled scaling": all(x in source for x in ["InpInitialVolume=0.01", "InpMaxVolume=0.01", "InpScalingEnabled=false", "g_scalingEnabled?g_maxVolume:g_initialVolume", "scaling_min_closed_trades"]),
        "runtime configuration applied": "ArrayCopy(g_symbols,syms)" in source and "g_maxConcurrent=concurrent" in source and "g_dailyLossPercent=daily" in source,
        "risk validated without clamping": "risk<=0||risk>1" in source and "g_riskPercent=risk" in source,
        "processed command retains original ack": "Ack(id,g_ackOutcomes[ai],g_ackMessages[ai])" in source and "g_ackOutcomes[intent]=outcome" in source and "g_ackOutcomes[intent]=\"IN_PROGRESS\"" in source,
        "persistent daily equity": "GlobalVariableSet(equityKey,baseline)" in source and "AccountInfoDouble(ACCOUNT_EQUITY)" in source,
        "rates readiness": "CopyRates(syms[si],mtf,0,80,hr)<50" in source and "MarketReady(syms[si],mtf)" in source,
        "trade permission readiness": "!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)" in source and "!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)" in source,
        "structured signal object": "LastSignalJson()" in source and '"last_signal\\":%s' in source and "ORDER_ACCEPTED" in source and "REJECTED" in source,
        "heartbeat reports active arrays": "JsonArray(g_symbols)" in source and "JsonArray(g_tfs)" in source and "g_riskPercent,g_dailyLossPercent,g_maxConcurrent" in source,
        "price refresh and tick normalization": "MathFloor(sl/tick)" in source and "MathCeil(tp/tick)" in source,
        "risk recheck before submission": 'if(!RiskDayOK()){g_lastReason="Daily loss cap changed before order"' in source,
        "claim persistence failure stops token use": 'if(!SaveToken(g_terminalToken)){g_terminalToken="";' in source,
        "mode comes from broker terminal enum": "AccountInfoInteger(ACCOUNT_TRADE_MODE)" in source and "ACCOUNT_TRADE_MODE_DEMO" in source and "ACCOUNT_TRADE_MODE_REAL" in source,
        "claim and heartbeat bind reported mode": 'InpExpectedAccountMode' in source and 'BrokerAccountMode()' in source and 'AccountIdentityMatches()' in source and '\\"account_mode\\":\\"%s\\"' in source,
        "actual identity checked before every order": 'bool Place(' in source and 'if(!AccountIdentityMatches())' in source and 'InpExpectedLogin' in source and 'InpExpectedServer' in source,
        "LIVE lease checked before every order": "g_liveAuthorizedUntil" in source and "LIVE authorization is absent or expired at the order boundary" in source and 'live_authorized_until' in heartbeat,
        "open-position fee unavailable": '\\"commission\\":null' in source,
        "pending and partial order evidence": "OrdersJson()" in source and "TRADE_RETCODE_PLACED" in source and "PARTIALLY_FILLED" in source and "executed_volume" in source,
        "commission history or verified cost is required for sizing": "ObservedCommissionPerLot" in source and "No verified broker commission cost" in source,
        "explicit cost models are validated": all(x in source for x in ["OBSERVED_ROUND_TURN", "CONFIGURED_ROUND_TURN", "CONFIGURED_PER_SIDE", "ZERO_COMMISSION_SPREAD_ONLY", "CostConfigurationValid", "InpCostEvidence"]),
        "cost uncertainty never assumes zero": "commissionLot<0" in source and "ZERO_COMMISSION_SPREAD_ONLY" in source and "assuming zero" in source,
        "spread-only mode still includes live computable spread costs": "spreadCostPerLot=MathAbs(spreadValue)" in source and "Unable to calculate live spread cost" in source,
        "representative observed history": "samples>=3" in source and "DEAL_ENTRY_IN" in source and "TimeCurrent()-86400*30" in source,
        "authoritative delayed-fill reconciliation": all(x in source for x in ["OnTradeTransaction", "ReconcileOrder", "HistoryOrderSelect", "DEAL_ORDER", "PARTIALLY_FILLED", "CANCELLED_OR_EXPIRED", "UNKNOWN_REQUIRES_RECONCILIATION"]),
        "restart-safe order identity": "PersistOrderState" in source and "LoadOrderState" in source and "DestinedFX_order_" in source,
        "cumulative executed volume": "g_sigExecutedVolume=executed" in source and "dealOrder!=order" in source,
        "authoritative news gate immediately before broker call": "bool NewsClear(string sym)" in source and "if(!NewsClear(sym))" in source and "trade.Buy" in source and "NEWS_BLOCKED" in source,
        "news verdict is timestamped and fail closed": all(x in source for x in ["retrieved_at_ms", "coverage_from_ms", "coverage_to_ms", "g_newsStatus=\"UNKNOWN\"", "NEWS UNKNOWN"]),
        "pending news cancellation is EA-owned only": "CancelNewsBlockedPendingOrders" in source and "ORDER_MAGIC" in source and "trade.OrderDelete" in source and "HistoryOrderSelect" in source,
        "signal dedupe persisted before submission": "if(!Remember(key))" in source and "PersistSeen()" in source and "ReadJournalRecovered" in source and "AtomicWrite" in source,
        "signal identity excludes direction": 'string SignalKey(string sym,ENUM_TIMEFRAMES tf,datetime bar){return g_strategy+"|"+sym+"|"+TFLabel(tf)+"|"+IntegerToString((int)bar);}' in source and "SignalKey(sym,PERIOD_M5,bt);" in source,
        "source persists signal dedupe": "PersistSeen()" in source and "SeenFile()" in source and "AtomicWrite" in source,
    }

    clean = _scrub(source)
    for opening, closing in [("(", ")"), ("{", "}"), ("[", "]")]:
        depth = 0
        valid = True
        for char in clean:
            if char == opening:
                depth += 1
            elif char == closing:
                depth -= 1
                if depth < 0:
                    valid = False
                    break
        checks[f"balanced {opening}{closing}"] = valid and depth == 0

    failed = [name for name, ok in checks.items() if not ok]
    assert not failed, "EA source contract checks failed: " + ", ".join(failed)


def test_bot_brain_scans_independently_after_start_without_analyzer_dependency():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    timer = source[source.index("void OnTimer()") : source.index("void OnTick()")]
    assert "InpManagedAnalyzerMode" not in source
    assert "Analyzer is brain" not in source
    assert timer.index("ProcessCommands();") < timer.index("Scan();")
    assert 'action=="START"' in source
    assert 'action=="STOP"' in source
    assert "void Scan()" in source and "Scan();" in timer
    assert "FindSmcIctSetup(sym,PERIOD_M5" in source  # A+ M5 trigger, top-3 only
    assert "bestScore" in source  # A+ ranking before Place


def test_bot_auto_market_watch_scan_expands_real_broker_symbols():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert 'input string InpSymbols="AUTO";' in source
    assert "bool ExpandMarketWatchSymbols(string &symbols[],string &why)" in source
    assert "APLUS_UNIVERSE" in source  # A+ v1: 8-symbol universe only
    assert "AplusInUniverse" in source
    assert "ExpandMarketWatchSymbols(syms,why)" in source
    assert "ExpandMarketWatchSymbols(g_symbols,autoWhy)" in source
    assert "Requested symbols/timeframes lack fresh quotes or sufficient history" in source


def test_analyzer_uses_active_terminal_chart_symbol_and_timeframe_from_mt5_heartbeat():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    quotes = source[source.index("string ActiveChartSymbol()") : source.index("ENUM_TIMEFRAMES AnalyzerChartTimeframe")]
    candles = source[source.index("string BrokerCandlesJson()") : source.index("bool BotProfitToday")]
    heartbeat = source[source.index("void Heartbeat()") : source.index("int OnInit()")]
    assert "ChartSymbol(0)" in quotes and "ActiveChartSymbol()" in quotes
    assert "ActiveChartSymbol()" in candles and "for(int ti=0;ti<8;ti++)" in candles
    assert "active_chart_symbol" in heartbeat and "active_chart_timeframe" in heartbeat
    assert "BrokerQuotesJson()" in heartbeat and "BrokerCandlesJson()" in heartbeat
    assert "SymbolsTotal(true)" in quotes and "SymbolName(i,true)" in quotes
    assert "g_analyzerSymbol" in quotes and "g_analyzerTimeframe" in quotes
    assert 'action=="SET_ANALYZER_CHART"' in source
    assert "Analyzer selection requires an exact Market Watch symbol" in source
    assert "CopyRates(sym,tf,1,80,rates)" in candles


def test_followup_safety_contracts():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert "requiredGrossReward=2.0*MathAbs(loss)+3.0*costPerLot" in source
    assert "netReward+0.01<2.0*netRisk" in source
    assert "costPerLot=commissionLot+spreadCostPerLot+slippageAllowancePerLot" in source
    assert "InpSlippageAllowancePoints=20" in source
    assert "DEAL_FEE" in source and "DEAL_SWAP" in source
    assert "totalCharges/totalEntered" in source and "samples>=3" in source
    assert "DEAL_MAGIC" in source and "ManagedClosedPosition" in source
    assert "MathAbs(exited-entered)<=MathMax" in source
    assert "effectiveMaxAge=MathMin" in source and "InpNewsFreshnessSeconds" in source


def test_quote_freshness_is_conservative_and_instrument_aware():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert "InpQuoteFreshnessSeconds=15" in source
    assert "QuoteFreshnessSeconds(string sym)" in source
    assert "StringFind(u,\"XAU\")" in source
    assert "StringFind(u,\"BTC\")" in source
    assert "!QuoteFresh(sym,q)" in source
    assert "InpQuoteFreshnessSeconds<=120" in source


def test_file_mode_news_calendar_server_time_and_empty_window():
    # 2026-12-28 FBS audit: calendar times are trade-server time, and
    # an empty window (count==0) is clear, not unavailable. The old
    # TimeGMT()+count<=0 form shifted the window by the broker offset
    # and blocked every LIVE entry outside news windows.
    source = (Path(__file__).resolve().parent / "DestinedFXTraderEA.mq5").read_text()
    fn = source[source.index("bool FileModeNewsClear("):source.index("bool NewsClear(")]
    assert "TimeTradeServer()" in fn
    assert "from=serverNow-" in fn and "from=TimeGMT()" not in fn
    assert "if(count<0)" in fn and "count<=0" not in fn
    insight = source[source.index("string BrainNewsInsight("):source.index("double BrainLivePulse(")]
    assert "TimeTradeServer()" in insight and "count<0" in insight
    assert "count<=0" not in insight


def test_news_block_is_checked_before_signal_is_consumed():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    news = source.index("if(!NewsClear(sym))")
    remember = source.index("if(!Remember(key))")
    assert news < remember, "a temporary news rejection must remain retryable"



def test_trade_report_fields_come_from_ea_owned_broker_history():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert r'\"actual_entry\":%.10f' in source
    assert r'\"submitted_at\":\"%s\"' in source
    assert r'\"opened_at\":\"%s\"' in source
    assert r'\"entry_price\":%.10f' in source
    assert r'\"volume\":%.4f,\"price\":%.10f' in source
    assert "HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic" in source
    assert 'PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic' in source
    assert 'OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic' in source
    assert "conversionDistance=MathMin(1.0,entry*0.1)" in source
    assert "entryCommission*share" in source
    assert "MathAbs(entryVolume-positionExitVolume-openVolume)<=tolerance" in source
    assert "emitted<100" in source  # history scope BOT_MANAGED_MAGIC_90D_MAX100
    assert "BOT_MANAGED_MAGIC_90D_MAX100" in source
    assert r'\"commission\":null' in source
    assert "closeSwap+entrySwap*share" in source


def test_ticket_operation_safety_contracts():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    workstation = (Path(__file__).resolve().parents[1] / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text()
    stop_start = source.index("string StopCloseoutKey()")
    stop_end = source.index("void ProcessCommands()", stop_start)
    stop_logic = source[stop_start:stop_end]
    checks = {
        "bridge operation actions": all(
            action in source
            for action in (
                "CANCEL_PENDING_SELECTED",
                "CANCEL_EA_PENDING",
                "CLOSE_POSITION_SELECTED",
                "CLOSE_ALL",
            )
        ),
        "poll tickets strictly canonical uint64": all(
            term in source
            for term in (
                'JArray(obj,"tickets")',
                "TicketTextToUlong",
                'StringGetCharacter(text,0)==\'0\'',
                '18446744073709551615',
                "ArraySize(ids)>0",
            )
        ),
        "account identity permissions freshness expiration": all(
            term in source
            for term in (
                "AccountIdentityMatches()",
                "TERMINAL_CONNECTED",
                "MQL_TRADE_ALLOWED",
                "ACCOUNT_TRADE_ALLOWED",
                'JStr(obj,"account_login",JStr(obj,"account_id",""))',
                'JStr(obj,"expires_at","")',
                "ValidIsoUtc(expiry)",
                "g_lastHeartbeatAcceptedUtc",
                "g_lastAuthenticatedBridgeUtc",
                "StringCompare(issued,IsoUtc(TimeGMT()-HEARTBEAT_STALE_SECONDS))<0",
            )
        ),
        "close all requires bridge confirmation token": 'JStr(obj,"confirmation","")==""' in source,
        "exact selected membership and close-all snapshot": all(
            term in source
            for term in (
                "ExactPendingSet(action,ids)",
                "ExactPositionSet(ids,true)",
                "CurrentPositionsWithinSnapshot(ids)",
                "ExactPositionSet(ids,false)",
                "HasPositionIdentifier(ids[j],ticket)",
            )
        ),
        "EA pending cancellation magic scoped": 'OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic' in source and "CANCEL_EA_PENDING" in source,
        "position close uses current ticket from identifier": "POSITION_IDENTIFIER)==id" in source and "POSITION_TICKET" in source and "trade.PositionClose(actualTicket)" in source,
        "trade result status checked, not HTTP success": all(
            term in source
            for term in (
                "trade.ResultRetcode()",
                "TRADE_RETCODE_DONE",
                "TRADE_RETCODE_PLACED",
                "TRADE_RETCODE_DONE_PARTIAL",
                r'\"status\":\""+g_opStatus[i]',
                'g_opStatus[i]="APPLIED"',
                'g_opStatus[i]="REJECTED"',
                'g_opStatus[oi]="UNKNOWN"',
            )
        ),
        "durable operation journal before broker call and replay guarded": all(
            term in source
            for term in (
                "PersistOperations()",
                'g_opPhase[n]="IN_PROGRESS"',
                'if(!created[t]){ReconcileOperation(oi);continue;}',
                "LoadOperations()",
                "OperationFile()",
            )
        ),
        "ack includes per-ticket results and persisted outcomes": all(
            term in source
            for term in (
                '\\"results\\":%s',
                'resultJson="[]"',
                'g_ackResults[intent]=results',
                '"ticket\\":\\"',
                '"message\\":\\"',
            )
        ),
        "fresh current positions plus authenticated history reconciliation": all(
            term in source
            for term in (
                "RecentExitDeal(id)",
                "g_lastHeartbeatAcceptedUtc>g_opStarted[i]",
                "HistoryOrderSelect(id)",
                "st==ORDER_STATE_FILLED",
                "cancellation not applied",
                "ReconcileOperations();",
            )
        ),
        "STOP closes Bot-owned positions and pending orders and confirms a fresh empty snapshot": (
            all(
                term in stop_logic
                for term in (
                    "OrderGetInteger(ORDER_MAGIC)!=InpMagic",
                    "trade.OrderDelete(ticket)",
                    "PositionGetInteger(POSITION_MAGIC)!=InpMagic",
                    "trade.PositionClose(ticket)",
                    "remainingPositions==0&&remainingOrders==0",
                    "PersistStopCloseoutIntent(true)",
                    "GlobalVariableSet(key,1.0)",
                    "GlobalVariablesFlush()",
                    "trade.SetAsyncMode(false)",
                    "TRADE_RETCODE_DONE_PARTIAL",
                    "RetryPendingStopCloseout()",
                    'outcome="APPLIED"',
                    'message="BOT STOPPED - All Bot trades closed"',
                )
            )
            and all(
                term in workstation
                for term in (
                    "private suspend fun stopManagedMt5AndConfirm(",
                    "client.command(UUID.randomUUID().toString(), action)",
                    "for (attempt in 0 until 60)",
                    "val fresh = client.state()",
                    'fresh.connected && fresh.heartbeatFresh && fresh.snapshotsValid && fresh.state == "STOPPED"',
                    "botPositions.isEmpty() && botOrders.isEmpty()",
                    'stopManagedMt5AndConfirm(client, "STOP")',
                    'stopManagedMt5AndConfirm(client, "EMERGENCY_STOP")',
                )
            )
        ),
    }
    failed = [name for name, ok in checks.items() if not ok]
    assert not failed, "Ticket operation source checks failed: " + ", ".join(failed)


def test_heartbeat_trade_records_mark_ea_ownership():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    positions = source[source.index("string PositionsJson()") : source.index("string OrdersJson()") ]
    orders = source[source.index("string OrdersJson()") : source.index("string DealsJson()") ]
    assert '\\"managed_by_ea\\":%s' in positions
    assert '\\"managed_by_ea\\":%s' in orders
    assert 'POSITION_MAGIC)==(ulong)InpMagic' in positions
    assert 'ORDER_MAGIC)==(long)InpMagic' in orders
    assert '\\"ticket\\":\\"%I64u' in positions and '\\"position_id\\":\\"%I64u' in positions
    assert '\\"ticket\\":\\"%I64u' in orders and '\\"position_id\\":\\"%I64d' in orders


def test_reconciliation_publishes_monotonic_ack_updates():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    publish = source[source.index("void PublishReconciledOperationAcks()") : source.index("void ReconcileOperations()") ]
    assert "OperationResults(request)" in publish
    assert "oldOutcome=g_ackOutcomes[ai]" in publish
    assert 'newOutcome=allApplied&&any?"APPLIED":(unknown?"UNKNOWN":"REJECTED")' in publish
    assert "if(!PersistProcessed())" in publish
    assert "Ack(request,newOutcome,newMessage,newResults)" in publish
    assert "PublishReconciledOperationAcks();" in source[source.index("void ReconcileOperations()") :]
    assert "if(!created[t]){ReconcileOperation(oi);continue;}" in source


def test_daily_risk_guard_is_account_equity_wide_persistent_and_closes_only_managed_exposure():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    snapshot = source[source.index("bool DailyRiskSnapshot") : source.index("bool RiskDayOK()")]
    emergency = source[source.index("void DailyEmergencyExit()") : source.index("void Heartbeat()")]
    assert "DailyRiskBaselineKey" in snapshot and "(nowServer-dayStart)>120" in snapshot
    assert "AccountInfoDouble(ACCOUNT_EQUITY)" in snapshot
    assert "netPnl=currentEquity-g_dayStartEquity" in snapshot
    # Missed-midnight baseline is reconstructed from today's closed deals + floating P/L.
    assert "HistorySelect(dayStart,nowServer)" in snapshot
    assert "baseline=equity-closedToday-floating" in snapshot
    assert "GlobalVariableSet(equityKey,baseline)" in snapshot
    assert "DEAL_MAGIC" not in snapshot and "POSITION_MAGIC" not in snapshot
    assert "DailyRiskWarningKey" in source and 'NotifyDailyRisk("80% WARNING"' in source
    assert 'NotifyDailyRisk("90% CRITICAL WARNING"' in source
    assert 'NotifyDailyRisk("100% LIMIT BREACHED"' in source
    assert 'string DailyRiskLockKey(){return DayKey()+"_LOCK";}' in source
    assert 'string DailyRiskWarningKey(string threshold){return DayKey()+"_WARN_"+threshold;}' in source
    assert "GlobalVariableSet(lockKey,1.0)" in source and "GlobalVariablesFlush()" in source
    assert "DailyEmergencyExit()" in source and "trade.OrderDelete(ticket)" in emergency
    assert "trade.PositionClose(ticket)" in emergency
    assert "ORDER_MAGIC)!=(long)InpMagic" in emergency
    assert "POSITION_MAGIC)!=(long)InpMagic" in emergency
    assert "OrderSelect(ticket)" in emergency and "HistoryOrderSelect(ticket)" in emergency
    assert "PositionSelectByTicket(ticket)" in emergency
    assert "g_dailyRiskStatus=\"EXIT_CONFIRMED\"" in source
    assert "g_dailyRiskStatus=\"EXIT_PENDING\"" in source
    assert "DAILY RISK DATA UNAVAILABLE" in source
    assert "daily_loss_used_percent" in source and "g_dailyRiskUsedPct" in source
    # Execution RESUME keeps lease+risk+trade gates; scan-only RESUME
    # (no orders possible) is exempt, identity+connection still required.
    assert "g_scanOnly||((g_expectedAccountMode!=\"LIVE\"||MainExecutionLeaseReady())&&RiskDayOK()" in source
    assert ")&&AccountIdentityMatches()&&TerminalInfoInteger(TERMINAL_CONNECTED))" in source


def test_daily_limit_blocks_start_resume_and_timer_keeps_exit_retrying():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert 'if(!g_scanOnly&&!RiskDayOK()){g_state="STOPPED";outcome="REJECTED";msg="DAILY RISK GUARD' in source
    assert 'else if((g_scanOnly||((g_expectedAccountMode!="LIVE"||MainExecutionLeaseReady())&&RiskDayOK()' in source
    timer = source[source.index("void OnTimer()") : source.index("void OnTick()")]
    assert 'if(!RiskDayOK()){' in timer
    assert 'if(DailyRiskLocked())DailyEmergencyExit();' in timer
    assert 'else if(g_state=="RUNNING"){' in timer


def test_journal_failure_contracts_fail_closed_before_ack_or_submission():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    atomic = source[source.index("bool AtomicWrite("):source.index("bool SaveToken(")]
    place = source[source.index("bool Place("):source.index("\nvoid SetWait")]
    commands = source[source.index("void ProcessCommands()"):source.index("void ReconcileOrder(")]
    scan_start = source.index("void Scan()")
    scan_end = source.index("bool Ack(", scan_start)
    scan = source[scan_start:scan_end]
    assert "uint written=encoded==0?0:FileWriteArray(h,bytes,0,encoded)" in atomic
    assert "FILE_WRITE|FILE_BIN" in atomic and "CP_UTF8" in atomic
    assert "FileFlush(h)" in atomic and "FileSize(h)" in atomic
    assert "ReadBinaryJournal(tmp,verified)" in atomic and "verified!=text" in atomic
    assert "FileMove(name,0,bak,FILE_REWRITE)" in atomic and "FileMove(bak,0,name,FILE_REWRITE)" in atomic
    assert "ReadJournalRecovered" in source and "manual recovery" in source
    assert "Periodic order-state journal persistence failed" in source
    assert place.index('g_sigExecutionState="SUBMISSION_INTENT"') < place.index("if(!PersistOrderState())") < place.index("trade.Buy")
    assert 'g_sigExecutionState="SUBMISSION_UNKNOWN"' in place and 'g_state="STOPPED"' in place
    assert 'persistedSignal=g_lastSignal;StringReplace(persistedSignal,"|","%7C")' in source
    assert 'AccountInfoInteger(ACCOUNT_LOGIN)' in source and 'AccountInfoString(ACCOUNT_SERVER)' in source
    assert 'g_sigExecutionState=="SUBMISSION_INTENT"' in source and 'g_state="STOPPED"' in source[source.index("void LoadOrderState()"):source.index("bool PersistSeen()")]
    intent_pos = commands.index('g_ackOutcomes[intent]="IN_PROGRESS"')
    intent_persist = commands.index("if(!PersistProcessed())", intent_pos)
    operation_pos = commands.index('ExecuteTicketOperation(id,action,obj', intent_persist)
    assert intent_pos < intent_persist < operation_pos
    assert commands.index("if(!PersistProcessed())", commands.index("g_ackOutcomes[intent]=outcome")) < commands.index("Ack(id,outcome,msg,results)")
    assert 'if(!SaveCursor())' in commands and 'g_cursor=previousCursor' in commands
    assert 'g_ackOutcomes[ai]=="IN_PROGRESS"' in commands and 'was not re-applied' in commands
    assert "if(PhoneTradeOutcomeUnresolved())" in scan


def test_real_terminal_fixes_are_fail_closed_and_telemetry_is_authoritative():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert "input int InpQuoteFreshnessSeconds=15;" in source
    assert "QuoteFresh(sym,q)" in source
    assert "QuoteFresh(syms[si],tq)" in source
    assert "InpQuoteFreshnessSeconds>=1&&InpQuoteFreshnessSeconds<=120" in source
    place = source[source.index("bool Place("):source.index("\nvoid SetWait", source.index("bool Place("))]
    assert place.index("if(!NewsClear(sym))") < place.index("if(!Remember(key))")
    assert "g_sigEntry=entry;g_sigSL=sl;g_sigTP=tp;" in place

def test_new_broker_orders_require_positive_valid_sl_and_tp():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    place = source[source.index("bool Place(") : source.index("void Heartbeat()")]
    assert "sl<=0||tp<=0" in place
    assert "Finite(sl)||!Finite(tp)" in place
    assert "trade.Buy(vol,sym,0,sl,tp" in place
    assert "trade.Sell(vol,sym,0,sl,tp" in place


def test_restart_recovery_precedes_start_resume_and_scanning():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    startup = source[source.index("bool StartupBrokerSnapshotReady()") : source.index("void OnTimer()") ]
    commands = source[source.index("void ProcessCommands()") : source.index("void ReconcileOrder()") ]
    scan_start = source.index("void Scan()")
    scan_end = source.index("bool Ack(", scan_start)
    scan = source[scan_start:scan_end]
    assert "g_journalsLoaded" in startup
    assert "TERMINAL_CONNECTED" in startup and "HistorySelect(" in startup
    assert "PositionGetTicket(i)" in startup and "PositionSelectByTicket(ticket)" in startup
    assert "OrderGetTicket(i)" in startup and "OrderSelect(ticket)" in startup
    assert "ReconcileOrder();" in startup and "ReconcileOperations();" in startup
    assert "PersistOrderState()||!PersistOperations()" in startup
    assert "g_ackOutcomes[k]==\"IN_PROGRESS\"" in startup
    assert "g_startupRecoveryReady" in commands and "START withheld" in commands
    assert "RESUME withheld" in commands
    assert "if(!g_startupRecoveryReady)" in scan
    timer = source[source.index("void OnTimer()") : source.index("void OnTick()")]
    assert timer.index("StartupBrokerSnapshotReady()") < timer.index("ProcessCommands()")


def test_unresolved_mt5_trade_states_block_new_orders_and_preserve_stop_confirmation():
    source = (Path(__file__).parent / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
    helper = source.split("bool PhoneTradeOutcomeUnresolved()", 1)[1].split("\n}", 1)[0]
    for state in (
        "SUBMISSION_INTENT", "SUBMISSION_UNKNOWN", "UNKNOWN_REQUIRES_RECONCILIATION",
        "ORDER_SUBMITTED", "PARTIALLY_FILLED", "FILLED", "FILLED_POSITION_NOT_FOUND",
        "POSITION_RECONCILED_SLTP_UNVERIFIED", "POSITION_SL_MODIFY_INTENT",
    ):
        assert f'g_sigExecutionState=="{state}"' in helper
    manual = source.split("bool ExecutePhoneMarketOrder(", 1)[1].split("bool ExecutePhonePositionStopTighten(", 1)[0]
    stop = source.split("bool ExecutePhonePositionStopTighten(", 1)[1].split("void ReconcilePhonePositionStopState(", 1)[0]
    scan = source.split("void Scan()", 1)[1].split("bool Ack(", 1)[0]
    assert "PhoneTradeOutcomeUnresolved()" in manual
    assert "PhoneTradeOutcomeUnresolved()" in stop
    assert "PhoneTradeOutcomeUnresolved()" in scan
    assert 'g_sigExecutionState=="POSITION_SL_TIGHTENED"||g_sigExecutionState=="POSITION_SL_NOT_APPLIED"' in scan
    assert "TimeGMT()-g_sigSubmittedAt<30" in scan


def test_phone_market_order_uses_durable_ea_risk_engine_and_never_trusts_phone_volume():
    source = (Path(__file__).parent / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
    assert 'action=="PLACE_MARKET_ORDER"' in source
    assert "ExecutePhoneMarketOrder(orderConfig,orderRequest,outcome,msg)" in source
    assert "bool ExecutePhoneMarketOrder(" in source
    assert 'Place(symbol,PERIOD_M5,side=="BUY"' in source
    assert '"MANUAL-"+requestId' in source
    assert "g_liveAuthorizedUntil<=0" in source
    assert "QuoteFresh(symbol,q)" in source
    assert "NewsClear(symbol)" in source
    assert "RiskDayOK()" in source
    assert "OrderCalcProfit" in source
    assert "OrderCalcMargin" in source
    assert "g_sigRequestedVolume=vol" in source
    assert "signal_key" in source
    manual = source.split("bool ExecutePhoneMarketOrder(", 1)[1].split("\nvoid SetWait", 1)[0]
    assert "JNum(cfg,\"volume\"" not in manual


def test_requested_phone_take_profit_must_meet_existing_cost_adjusted_net_two_r():
    source = (Path(__file__).parent / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
    assert "bool preserveRequestedTarget=false" in source
    assert "if(preserveRequestedTarget)" in source
    assert "suppliedDistance+tick*0.5<requiredTargetDistance" in source
    assert "Requested take-profit does not meet the cost-adjusted net 1:2 risk/reward requirement" in source


def test_phone_position_stop_edit_only_tightens_sl_and_preserves_tp():
    source = (Path(__file__).parent / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
    assert 'action=="TIGHTEN_POSITION_SL"' in source
    assert "bool ExecutePhonePositionStopTighten(" in source
    assert "PositionSelectByTicket(ticket)" in source
    assert "trade.PositionModify(ticket,newStop,currentTake)" in source
    assert "SYMBOL_TRADE_STOPS_LEVEL" in source
    assert "SYMBOL_TRADE_FREEZE_LEVEL" in source
    assert 'g_lastSignal="TIGHTEN-"+requestId' in source
    assert 'g_sigExecutionState="POSITION_SL_TIGHTENED"' in source
    assert 'g_sigCommandId=commandId' in source
    assert 'g_sigCommandId=ArraySize(p)>=18?p[17]:""' in source
    assert "RetryPhonePositionStopAck()" in source
    assert "bool Ack(string id,string outcome,string msg,string resultJson" in source
    assert 'Ack(g_sigCommandId,finalOutcome,g_sigRationale,"")' in source
    assert 'g_sigOrder=commandId' not in source


def test_stop_and_emergency_stop_have_identical_verified_closeout_semantics():
    root = Path(__file__).resolve().parents[1]
    workstation = (root / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text()
    protocol = (root / "docs/mt5-bridge-protocol.md").read_text()
    helper_start = workstation.index("private suspend fun stopManagedMt5AndConfirm(")
    helper_end = workstation.index("@Composable\nfun SimplifiedBotWorkstation", helper_start)
    helper = workstation[helper_start:helper_end]
    assert 'client.command(UUID.randomUUID().toString(), action)' in helper
    assert "for (attempt in 0 until 60)" in helper
    assert "fresh.heartbeatFresh && fresh.snapshotsValid && fresh.state == \"STOPPED\"" in helper
    assert "botPositions.isEmpty() && botOrders.isEmpty()" in helper
    assert 'stopManagedMt5AndConfirm(client, "STOP")' in workstation
    assert 'stopManagedMt5AndConfirm(client, "EMERGENCY_STOP")' in workstation
    assert "existing positions are not liquidated" not in workstation
    assert "EA-side liquidation of every DestinedFX-owned open position and pending order" in protocol
    assert "retries any remaining exposure on subsequent timer cycles" in protocol


def test_ea_has_no_manual_bridge_url_and_requires_codespaces_main_lease_for_live_entries():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert 'input string InpBridgeBaseURL' not in source
    assert 'string g_bridgeBaseURL="http://127.0.0.1:8000";' in source
    assert 'bool RefreshMainDiscovery()' in source
    assert 'Api("GET","/bridge/discovery","",false)' in source
    assert 'Api("GET","/health/main-summary","",false)' in source
    assert 'bool MainExecutionLeaseReady()' in source
    lease_guard = source[source.index("bool MainExecutionLeaseReady()"):source.index("bool FileModeNewsClear(", source.index("bool MainExecutionLeaseReady()"))]
    assert "return RefreshMainDiscovery();" in lease_guard
    assert "g_mainLeaseReady" not in lease_guard
    place = source[source.index("bool Place("):source.index("\n\nbool ExecutePhoneMarketOrder(", source.index("bool Place("))]
    assert 'g_expectedAccountMode=="LIVE"&&!MainExecutionLeaseReady()' in place
    phone = source.split("bool ExecutePhoneMarketOrder(", 1)[1].split("bool ExecutePhonePositionStopTighten(", 1)[0]
    assert 'mode=="LIVE"&&!MainExecutionLeaseReady()' in phone
    timer = source.split("void OnTimer()",1)[1].split("void OnTick()",1)[0]
    assert 'RefreshMainDiscovery()' in timer
    assert 'MainExecutionLeaseReady()' in place and 'MainExecutionLeaseReady()' in phone


def test_ea_mode_comes_from_the_provisioned_preset_and_is_never_guessed_live():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    assert "string ServerAccountMode()" in source
    assert "bool AccountModeMatches()" in source
    assert "MODE missing in ExpertParameters" in source
    assert "MODE CONFLICT preset=" in source
    assert 'Esc(g_expectedAccountMode));' in source
    assert 'Esc(g_expectedAccountMode),bal' in source
    assert 'g_expectedAccountMode,BrokerAccountMode(),g_broker,g_lastReason' in source


def test_ea_has_file_bridge_claim_and_command_files():
    source = (Path(__file__).resolve().parents[1] / "mt5-ea" / "DestinedFXTraderEA.mq5").read_text(encoding="utf-8")
    assert "InpFileBridge" in source
    assert "InpFileClaim" in source
    assert "InpFileCommand" in source
    assert "WriteClaimFile()" in source
    assert "AtomicWrite(InpFileClaim,body)" in source
    assert "PollFileCommand()" in source
    assert "DestinedFXTraderEA FILE BRIDGE" in source
    assert "if(g_fileBridge)return \"\"" in source
    assert "if(g_fileBridge){WriteClaimFile();return;}" in source


def test_ea_requires_internal_enable_and_real_terminal_flags():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    claim = source[source.index("bool WriteClaimFile(){") : source.index("void PollFileCommand(){")]
    assert "bool g_tradingEnabled=false;" in source
    # Claim trade_allowed is terminal permission (START must be allowed while
    # STOPPED); internal enable still gates START/RESUME in the command path.
    assert "bool eaTradeAllowed=terminalTradeAllowed&&mqlTradeAllowed;" in claim
    assert "bool tradeAllowed=connected&&terminalTradeAllowed&&mqlTradeAllowed&&accountTradeAllowed&&accountTradeExpert&&modeMatch&&g_configValid;" in claim
    # START/RESUME file path: FileStartReady checks identity, all four trade
    # permissions, balance, LIVE lease, candle depth and daily risk before
    # g_tradingEnabled/g_state=RUNNING are set.
    assert "bool FileStartReady" in source
    assert "!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)" in source
    assert "START without validated config rejected" in source
    assert '\\"trading_enabled\\":%s' in claim
    assert '\\"terminal_trade_allowed\\":%s' in claim
    assert '\\"mql_trade_allowed\\":%s' in claim
    assert '\\"account_trade_allowed\\":%s' in claim
    assert '\\"account_trade_expert\\":%s' in claim
    assert '\\"symbol_trade_mode\\":%d' in claim
    assert '\\"ea_trade_allowed\\":%s' in claim
    assert '\\"connected\\":%s' in claim
    assert '\\"mode_match\\":%s' in claim
    assert "bool modeMatch=ClaimModeMatches();" in claim
    assert "string actualMode=ClaimActualMode();" in claim
    assert 'action=="ENABLE_TRADING"' in source
    assert "g_tradingEnabled=true;g_state=\"RUNNING\"" in source  # only after FileStartReady
    assert "FileDelete(InpFileCommand)" in source


def test_oninit_writes_claim_and_never_removes_ea():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    init = source[source.index("int OnInit()") : source.index("void OnDeinit(")]
    claim_write = init.index("WriteClaimFile();")
    assert "return INIT_PARAMETERS_INCORRECT" not in init
    assert "return INIT_FAILED" not in init
    assert "ExpertRemove" not in init
    assert claim_write < init.index("return INIT_SUCCEEDED;")
    assert "trade_allowed=%s ea_trade_allowed=%s claim_written=%s" in init
    assert "claimWritten=WriteClaimFile();" in init
    assert "if(g_fileBridge){PollFileCommand();WriteClaimFile();}" in source
    assert "if(g_fileBridge)LogEaAlive();" in source


def test_file_claim_is_rewritten_fresh_on_timer_and_trade_events():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    writer = source[source.index("bool WriteClaimFile(){"):source.index("void PollFileCommand(){")]
    timer = source[source.index("void OnTimer()"):source.index("void OnTick()")]
    trade_event = source[source.index("void OnTradeTransaction("):source.index("void OnTimer()")]

    assert "EventSetTimer(g_fileBridge?2:MathMax(1,InpPollSeconds));" in source
    assert "WriteClaimFile();" in timer
    assert "if(g_fileBridge)WriteClaimFile();" in trade_event
    assert "tick_count" in writer and "nextTick=g_claimTick+1" in writer and "g_claimTick=nextTick" in writer
    assert "claim_ts" in writer and "(long)TimeCurrent()" in writer
    for fresh in [
        "TerminalInfoInteger(TERMINAL_CONNECTED)",
        "AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)",
        "AccountInfoInteger(ACCOUNT_TRADE_EXPERT)",
        "TerminalInfoInteger(TERMINAL_TRADE_ALLOWED)",
        "MQLInfoInteger(MQL_TRADE_ALLOWED)",
        "g_tradingEnabled",
        "modeMatch=ClaimModeMatches()",
        "Esc(actualMode)",
        "trade_allowed",
    ]:
        assert fresh in writer, fresh
    assert "CLAIM_REFRESH connected=%s account_trade_allowed=%s account_trade_expert=%s" in source


def test_ea_stays_alive_on_mode_conflict_and_logs_heartbeat():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    oninit = source[source.index("int OnInit(){"):source.index("void OnDeinit(")]
    assert "return INIT_PARAMETERS_INCORRECT" not in oninit
    assert "INIT_FAILED" not in source
    assert "ExpertRemove" not in source
    assert "EA_MODE_WARNING" in oninit and "warning only, EA stays alive" in oninit
    assert "EA_CONFIG_INVALID" in oninit and "EA_STAYS_ALIVE" in oninit
    assert "return INIT_SUCCEEDED;" in oninit
    assert "LogEaAlive();" in oninit
    assert "EventSetTimer(g_fileBridge?2:" in oninit
    assert "EA_ALIVE tick_count=%I64d" in source
    assert "claim_path=%s" in source
    assert "string ClaimActualMode()" in source
    assert "if(!TerminalInfoInteger(TERMINAL_CONNECTED))return g_expectedAccountMode;" in source
    assert "if(serverMode!=\"\")return serverMode;" in source
    assert "bool ClaimModeMatches()" in source
    writer = source[source.index("bool WriteClaimFile(){"):source.index("void PollFileCommand(){")]
    assert "bool modeMatch=ClaimModeMatches();" in writer
    assert "string actualMode=ClaimActualMode();" in writer
    assert "g_configValid" in writer

def test_smc_ict_concept_engine_no_indicators_and_signed_profit_r():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    for ind in ["iATR", "iMA(", "iRSI", "iBands", "iADX", "iMACD"]:
        assert ind not in source, ind
    for concept in ["BOS", "CHOCH", "displacement", "FVG", "order-block", "breaker/mitigation",
                    "liquidity-sweep/inducement", "equal-pool", "discount", "premium", "OTE",
                    "killzone", "HTF bias: HH/HL", "HTF bias: LH/LL"]:
        assert concept in source, concept
    assert "double profitR=(isBuy?(cur-openPrice):(openPrice-cur))/riskDist" in source
    assert "MathAbs(cur-openPrice)/riskDist" not in source
    assert "DFX_RISK_" in source  # original risk persisted across BE/trailing
    assert "score<needScore" in source
    for gate in ["wick-rejection","HH/HL","LH/LL","waiting POI retest","liquidity draw only","no A+ setup","DFX A+ "]:
        assert gate in source, gate

def test_ultra_engine_homma_wyckoff_profile_playbook_rotation():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    for concept in ["Homma bullish-engulfing","Homma morning-star","Homma three-soldiers","Homma hammer",
                    "Homma shooting-star","Homma opposite pattern vetoes",
                    "Wyckoff spring","Wyckoff upthrust","Wyckoff SOS","Wyckoff SOW","Wyckoff LPS",
                    "profile VAL-edge","profile VAH-edge","profile POC-magnet",
                    "PairPlaybook","playbook[","range-edge reversal","trend continuation",
                    "Winner banked","scanning next best pair","Stagnation exit","Invalidated: opposite displacement",
                    "Ultra confluence","waiting Homma or Wyckoff"]:
        assert concept in source, concept
    for ind in ["iATR","iMA(","iRSI","iBands","iADX","iMACD"]:
        assert ind not in source, ind

def test_aplus_ranking_engine():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    for concept in ["APLUS_THRESHOLD 80.0","APLUS_RISK_PERCENT 0.5","APLUS_MAX_OPEN 1",
                    "APLUS_MAX_TRADES_DAY 3","APLUS_DAILY_STOP_PERCENT 1.0",
                    '"XAUUSD","XAGUSD","EURUSD","GBPUSD","USDJPY","USDCHF","AUDUSD","USDCAD","NZDUSD","EURGBP","EURJPY","GBPJPY","BTCUSD","ETHUSD","US30","US100","SPX500"',
                    "AplusStrength","AplusHtfBias","AplusSessionOk","AplusSpreadRatio",
                    "Scanning — no A+ setup","BRAIN_SCAN","BRAIN_TRIGGER","BRAIN_ORDER",
                    "AplusScannerJson","Daily stop: 2 losses","TRADE_RETCODE_REQUOTE"]:
        assert concept in source, concept
    # locked 17 universe includes crypto/indices, terminal-resolved
    assert '"BTCUSD","ETHUSD"' in source
    assert "APLUS_UNIVERSE[17]" in source
    assert '"USDMXN","USDZAR"' not in source

def test_institutional_market_brain():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    for concept in ["BRAIN_TIER_B_MIN 70.0","BRAIN_TIER_B_RISK 0.25","BRAIN_FOCUS_SWITCH_POINTS 5.0",
                    "BrainRegime","TRENDING","RANGING","EXPANSION","COMPRESSION","REVERSAL-RISK",
                    "BrainLiquidityDest","BrainAmd","ACCUMULATION","MANIPULATION","DISTRIBUTION",
                    "BrainPattern","HEAD_AND_SHOULDERS","ASCENDING_TRIANGLE","RECTANGLE","BULL_FLAG",
                    "BrainMacro","DXY:UNAVAILABLE","BrainEnsemble","strong conflict = WAIT",
                    "Focus Watch","Waiting Trigger","In Trade Managing","Closed-Rescanning",
                    "Tier B","BrainJournalAppend","BrainStrategyWeight",
                    "auto-disabled until demo re-qualification","Invalidation close",
                    "Destination close","News protection close","Time stop",
                    "g_cooldownUntil","g_lossBlockSym","trail behind M15 swing","partial 50% at +2R + breakeven"]:
        assert concept in source, concept


def test_live_pulse_homma_news_cancel_1089():
    source = Path(__file__).resolve().parent.joinpath("DestinedFXTraderEA.mq5").read_text()
    for concept in ["BrainLivePulse","BrainNewsInsight","BrainCancelReason","AplusHtfBiasGraded",
                    "Homma marubozu/belt-hold","Homma piercing-line","Homma dark-cloud-cover",
                    "dragonfly/tweezer-bottom","gravestone/tweezer-top",
                    "closed_score","cancel_reason","next_check_sec",
                    "never authorizes entry","tick-volume proxy only",
                    "Re-rank every closed M1","entry-grade HTF",
                    "outside London/New York session","spread above 1.5x normal",
                    "closed score below 70"]:
        assert concept in source, concept


def test_ea_demo_test_narrow_gate():
    source = (Path(__file__).resolve().parent
              / "DestinedFXTraderEA.mq5").read_text()
    branch = source.split('JStr(ConfigObject(body),"demo_test","")=="true"', 1)[1]
    branch = branch.split('}else if(action=="PLACE_MARKET_ORDER"){', 1)[0]
    # Label + DEMO + exactly 0.01 + identity + permissions, fixed 0.01 lot.
    assert '"test_label","")=="DEMO_TEST"' in source
    assert 'g_expectedAccountMode!="DEMO"' in branch
    assert "MathAbs(vol-0.01)>0.0000001" in branch
    assert "AccountIdentityMatches()" in branch
    assert "ACCOUNT_TRADE_EXPERT" in branch
    assert 'trade.Buy(0.01,sym,0,sl,tp,"DFX DEMO TEST")' in branch
    assert 'trade.Sell(0.01,sym,0,sl,tp,"DFX DEMO TEST")' in branch
    # The exception never flips scan-only and grants no LIVE path.
    assert "g_scanOnly=false" not in branch
    assert '"LIVE"' not in branch
    # Generic orders still go through the gated phone path.
    assert "ExecutePhoneMarketOrder(cfg,requestId,outcome,msg)" in source


def test_ea_macro_context_log_only_and_poi_focus_gated():
    source = (Path(__file__).resolve().parent
              / "DestinedFXTraderEA.mq5").read_text()
    # Numeric macro context in scanner JSON; unavailable stays null.
    assert '\\"macro_score\\":%.3f' in source
    assert '\\"macro_gold_24h_pct\\":%s' in source
    assert 'g_brainGoldOk?DoubleToString(g_brainGold24hPct,3):"null"' in source
    assert 'g_brainDxyOk?IntegerToString(g_brainDxyBias):"null"' in source
    # Flat DXY neutral; non-USD pair renormalizes instead of forced 0.
    assert "dxyBiasOut=mv>0?1:(mv<0?-1:0)" in source
    assert "DXY:n/a-nonUSD" in source
    # Old mislabel (gold claimed, never read) is gone.
    assert "gold/USD-inverse strength" not in source
    # POI price reported only for the focus symbol (stale cross-symbol bug).
    assert "g_poiSym==g_focusSym?g_poiPrice:0" in source
    assert '\\"poi_symbol\\":\\"%s\\"' in source

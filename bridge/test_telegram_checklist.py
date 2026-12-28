"""Telegram checklist flow tests — run directly: python3 test_telegram_checklist.py"""
import sys, tempfile
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo
sys.path.insert(0, str(Path(__file__).parent))
from manual_risk import SymbolSpec
from telegram_checklist import (BridgeExecutor, ChecklistBot, Journal,
                                TelegramAdapter, main_menu_keyboard, management_action)

SPECS = {
    "XAUUSD": SymbolSpec("XAUUSD", 100, 0.01, 1.0, 0.01, 0.01, 10, 0.16),
    "BTCUSD": SymbolSpec("BTCUSD", 1, 0.001, 0.001, 0.01, 0.01, 5, 18.424),
}
IN_SESSION = lambda: datetime(2026, 12, 25, 10, 0, tzinfo=ZoneInfo("Africa/Lagos"))
OUT_SESSION = lambda: datetime(2026, 12, 25, 15, 0, tzinfo=ZoneInfo("Africa/Lagos"))


def make(now=IN_SESSION):
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    placed = []
    bot = ChecklistBot(journal, lambda s: SPECS[s],
                       lambda a, r: placed.append((a, r)) or {"outcome": "APPLIED", "ticket": "1"},
                       virtual_balance=300.0, now_fn=now, forward_start=None)
    return bot, journal, placed


def drive(bot, chat="1", structure="UPTREND_HH_HL", confirmation="YES",
          prices="3636.50 3631.50 3656.50"):
    bot.handle_text(chat, "/trade")
    for data in ["symbol:XAUUSD", "direction:BUY", "h1_bias:BULLISH",
                 f"structure:{structure}", "zone:FVG", "tags:BOS", "tags:CHOCH",
                 "tags:DONE", f"confirmation:{confirmation}", "entry_tf:M5"]:
        msg = bot.handle_callback(chat, data)
        if "BLOCKED" in msg["text"]:
            return msg
    bot.handle_text(chat, prices)
    return bot.handle_callback(chat, "management:C_PARTIAL_BE_2R")


def test_full_flow_places_and_journals():
    bot, journal, placed = make()
    msg = drive(bot)
    assert "lot 0.01" in msg["text"] and "cost_R 0.032" in msg["text"], msg
    assert msg["reply_markup"]["inline_keyboard"][0][0]["callback_data"] == "confirm:yes"
    msg = bot.handle_callback("1", "confirm:yes")
    assert "Journal entry created" in msg["text"] and "armed" in msg["text"]
    assert len(placed) == 1 and placed[0][1].lot == 0.01
    rec = [r for r in journal.read() if r["kind"] == "trade"][0]
    assert rec["management"]["plan"] == "C_PARTIAL_BE_2R" and rec["management"]["armed"]
    assert rec["answers"]["tags"] == ["BOS", "CHOCH"] and rec["virtual_balance"] == 300.0


def test_consolidation_and_no_confirmation_blocked_skip_logged():
    for kw, frag in [({"structure": "CONSOLIDATION"}, "Consolidation"),
                     ({"confirmation": "NO"}, "No reversal")]:
        bot, journal, placed = make()
        msg = drive(bot, **kw)
        assert "BLOCKED" in msg["text"] and frag in msg["text"], msg
        assert not placed and journal.read()[-1]["kind"] == "skip"


def test_incomplete_and_bad_prices_rejected():
    bot, journal, placed = make()
    bot.handle_text("1", "/trade")
    msg = bot.handle_callback("1", "direction:BUY")  # out of order
    assert "rejected" in msg["text"]
    bot2, _, _ = make()
    drive(bot2, prices="not prices")
    assert bot2.sessions["1"].step == "prices"


def test_outside_session_override_logged():
    bot, journal, placed = make(now=OUT_SESSION)
    msg = drive(bot)
    assert "Outside 07:00-13:00" in msg["text"]
    msg = bot.handle_callback("1", "override:yes")
    assert "Confirm order" in msg["text"]
    assert any(r["kind"] == "session_override" for r in journal.read())


def test_risk_over_cap_blocked():
    bot, journal, placed = make()
    msg = drive(bot, prices="3636.50 3606.50 3756.50")  # $30 SL: min lot $30.16 > 2% of $300
    assert "BLOCKED" in msg["text"] and "not takeable" in msg["text"], msg
    assert not placed


def test_sl_widen_blocked_logged_and_management():
    bot, journal, _ = make()
    assert bot.attempt_sl_change("BUY", 3631.5, 3620.0, "42")["blocked"]
    assert not bot.attempt_sl_change("BUY", 3631.5, 3636.5, "42")["blocked"]
    assert journal.read()[-1]["kind"] == "sl_widen_violation"
    assert management_action("C_PARTIAL_BE_2R", "BUY", 3636.5, 3631.5, 3646.5) == "CLOSE_50_AND_BREAKEVEN"
    assert management_action("C_PARTIAL_BE_2R", "BUY", 3636.5, 3631.5, 3640.0) == "HOLD"


def test_whitelist_only_ezekiel():
    bot, _, _ = make()
    ad = TelegramAdapter(bot, token="x:y", allowed_user_id="111")
    assert ad._allowed({"message": {"from": {"id": 111}, "chat": {"id": 111}, "text": "/trade"}})
    assert not ad._allowed({"message": {"from": {"id": 222}, "chat": {"id": 222}, "text": "/trade"}})
    assert not ad._allowed({"callback_query": {"from": {"id": 222}, "data": "confirm:yes"}})
    ad2 = TelegramAdapter(bot, token="x:y", allowed_user_id="")
    assert not ad2._allowed({"message": {"from": {"id": 111}}})  # fail closed unset


def test_command_routing_distinct_handlers():
    bot, journal, placed = make()
    bot.open_provider = lambda: []
    replies = {}
    for cmd in ["/start", "/trade", "/open", "/report", "/cancel"]:
        replies[cmd] = bot.handle_text("1", cmd)
    # /trade must start checklist with symbol buttons, NOT the start message
    trade = replies["/trade"]
    assert trade["text"] == "Checklist started. Symbol?", trade
    buttons = [r[0]["text"] for r in trade["reply_markup"]["inline_keyboard"]]
    assert buttons[:2] == ["BTCUSD", "XAUUSD"], buttons
    assert "connected" in replies["/start"]["text"] and "/trade" in replies["/start"]["text"]
    assert replies["/open"]["text"].startswith("No open trades.") and "Deriv DEMO" in replies["/open"]["text"]
    assert replies["/report"]["text"].startswith("Daily report 2026-12-25")
    assert replies["/cancel"]["text"].startswith("Cancelled.")
    texts = {c: replies[c]["text"] for c in replies}
    assert len(set(texts.values())) == len(texts), texts  # all distinct
    # /skip distinct flow: symbol buttons -> reason -> logged
    msg = bot.handle_text("1", "/skip")
    assert msg["text"] == "Log skip — symbol?", msg
    msg = bot.handle_callback("1", "skip_symbol:BTCUSD")
    assert msg["text"] == "Skip BTCUSD — reason?", msg
    msg = bot.handle_callback("1", "skip_reason:CONSOLIDATION")
    assert msg["text"] == "Skip logged: BTCUSD — CONSOLIDATION. Nothing placed.", msg
    assert journal.read()[-1]["kind"] == "skip"
    # bot-username suffix + unknown command never fall through to /start
    assert bot.handle_text("1", "/trade@destined_fx_trade_journal_bot")["text"] == \
        "Checklist started. Symbol?"
    assert "Unknown command /bogus" in bot.handle_text("1", "/bogus")["text"]
    assert not placed


def test_adapter_dispatch_exact_telegram_payloads():
    bot, journal, placed = make()
    bot.open_provider = lambda: [{"symbol": "BTCUSD", "side": "BUY", "volume": 0.01,
                                  "open_price": 50000, "stop_loss": 49500,
                                  "take_profit": 52000, "ticket": 42}]
    ad = TelegramAdapter(bot, token="x:y", allowed_user_id="111")

    def upd(text):
        return {"update_id": 1, "message": {"from": {"id": 111},
                                            "chat": {"id": 111}, "text": text}}
    assert "connected" in ad.dispatch(upd("/start"))["text"]
    msg = ad.dispatch(upd("/trade"))
    assert msg["text"] == "Checklist started. Symbol?"
    assert [r[0]["callback_data"] for r in msg["reply_markup"]["inline_keyboard"]][:2] == \
        ["symbol:BTCUSD", "symbol:XAUUSD"]
    assert "BTCUSD BUY 0.01" in ad.dispatch(upd("/open"))["text"]
    assert ad.dispatch(upd("/report"))["text"].startswith("Daily report")
    assert ad.dispatch(upd("/cancel"))["text"].startswith("Cancelled.")
    assert ad.dispatch(upd("/skip"))["text"] == "Log skip — symbol?"
    assert ad.dispatch({"message": {"from": {"id": 222}, "chat": {"id": 222},
                                    "text": "/trade"}}) is None


def test_rejected_ack_not_journalled_as_trade():
    # Ack 79 regression: Bridge acknowledges REJECTED commands too
    # (retcode 10016 invalid stops). Must not journal a trade / arm plan.
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    bot = ChecklistBot(journal, lambda s: SPECS[s],
                       lambda a, r: {"id": 79, "status": "acknowledged",
                                     "filled": False, "outcome": "REJECTED",
                                     "message": "FILECMD order failed retcode 10016: invalid stops"},
                       virtual_balance=300.0, now_fn=IN_SESSION, forward_start=None)
    drive(bot)
    msg = bot.handle_callback("1", "confirm:yes")
    assert "Order REJECTED" in msg["text"] and "10016" in msg["text"], msg
    assert "management NOT armed" in msg["text"]
    kinds = [r["kind"] for r in journal.read()]
    assert "trade" not in kinds and kinds[-1] == "order_rejected", kinds


def test_open_shows_entry_sl_tp_current_r():
    bot, journal, _ = make()
    bot.open_provider = lambda: [{"symbol": "BTCUSD", "direction": "BUY",
                                  "volume": 0.01, "open_price": 50000,
                                  "stop_loss": 50000, "take_profit": 52000,
                                  "original_sl": 49500, "current_price": 51000,
                                  "floating_profit": 10.0, "ticket": 42}]
    text = bot.handle_text("1", "/open")["text"]
    assert "BTCUSD BUY 0.01 @ 50000" in text and "SL 50000" in text, text
    assert "TP 52000" in text and "current +2.00R" in text, text
    assert "ticket 42" in text




def test_close_detection_report_counts_and_virtual():
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl", now_fn=IN_SESSION)
    # ack79-style false trade voided by correction; ack80 filled then
    # manually closed in Deriv (ticket gone, closed deal present)
    journal.append("trade", {"chat_id": "1", "ack": {"id": 79},
                             "answers": {"symbol": "BTCUSD", "direction": "SELL",
                                         "entry": 87000, "sl": 87509, "tp": 85500}})
    journal.append("order_rejected", {"correction_of_ack_id": 79})
    journal.append("trade", {"chat_id": "1", "planned_r": 3.0,
                             "ack": {"id": 80, "position": {
                                 "ticket": "9941984487", "open_price": 50258.004}},
                             "answers": {"symbol": "BTCUSD", "direction": "SELL",
                                         "entry": 50350, "sl": 50850, "tp": 48850}})
    state = {"open_positions": [], "closed_deals": [
        {"ticket": "55", "position_id": "9941984487", "symbol": "BTCUSD",
         "price": 50008.004, "volume": 0.01, "profit": 2.50,
         "commission": 0.0, "swap": 0.0, "fees": 0.0,
         "closed_at": "2026-12-25 10:00:00 (broker server time)"}]}
    bot = ChecklistBot(journal, lambda s: SPECS[s], lambda a, r: {},
                       virtual_balance=300.0, now_fn=IN_SESSION, forward_start=None,
                       open_provider=lambda: [],
                       state_provider=lambda: state)
    msgs = bot.poll_closes()
    assert len(msgs) == 1 and "Trade closed" in msgs[0]["text"], msgs
    assert "+0.50R" in msgs[0]["text"] and "$+2.50" in msgs[0]["text"]
    assert bot.virtual_balance == 302.50
    assert bot.poll_closes() == []  # idempotent
    rec = [r for r in journal.read() if r["kind"] == "trade_closed"][0]
    assert rec["exit_price"] == 50008.004 and rec["r_multiple"] == 0.5
    text = bot.handle_text("1", "/report")["text"]
    assert "Filled trades: 1" in text and "Rejected orders: 1" in text, text
    assert "Closed: 1" in text and "Wins 1" in text and "+0.50R" in text
    assert "Virtual balance: $302.50" in text and "Open trades: 0" in text


def test_close_command_and_help():
    bot, journal, _ = make()
    bot.open_provider = lambda: [{"symbol": "BTCUSD", "direction": "SELL",
                                  "volume": 0.01, "open_price": 50258.004,
                                  "stop_loss": 50850, "take_profit": 48850,
                                  "ticket": "9941984487"}]
    closed = []
    bot.closer = lambda t: closed.append(t) or {"closed": True}
    msg = bot.handle_text("1", "/close")
    assert msg["text"].startswith("Close which trade on Deriv DEMO"), msg
    btn = msg["reply_markup"]["inline_keyboard"][0][0]
    assert btn["callback_data"] == "close:9941984487"
    msg = bot.handle_callback("1", btn["callback_data"])
    assert "Confirm close ticket 9941984487" in msg["text"]
    msg = bot.handle_callback("1", "close_confirm:9941984487")
    assert "Close sent for ticket 9941984487" in msg["text"] and closed
    assert "/close" in bot.handle_text("1", "/help")["text"]
    bot.open_provider = lambda: []
    assert bot.handle_text("1", "/close")["text"].startswith("No open trades to close on Deriv DEMO")


def test_fill_shift_reported():
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    bot = ChecklistBot(journal, lambda s: SPECS[s],
                       lambda a, r: {"id": 81, "filled": True, "outcome": "APPLIED",
                                     "position": {"ticket": "7", "symbol": "XAUUSD",
                                                  "direction": "BUY", "volume": 0.01,
                                                  "open_price": 3637.50,
                                                  "stop_loss": 3632.50,
                                                  "take_profit": 3657.50}},
                       virtual_balance=300.0, now_fn=IN_SESSION, forward_start=None)
    drive(bot)
    msg = bot.handle_callback("1", "confirm:yes")
    assert "Fill shift +1.00" in msg["text"], msg
    assert "planned 4.00R" in msg["text"] and "actual 4.00R" in msg["text"]
    rec = [r for r in journal.read() if r["kind"] == "trade"][0]
    assert rec["fill_shift"] == 1.0 and rec["fill_price"] == 3637.50




def test_control_buttons_pause_kill_resume_logged():
    bot, journal, placed = make()
    bot.open_provider = lambda: []
    labels = [b["text"] for row in main_menu_keyboard()["inline_keyboard"] for b in row]
    assert labels == ["Start bot", "Stop bot", "Status", "Positions",
                      "Equity/DD", "Trades today", "Skips",
                      "Pause new entries", "Resume", "Kill switch",
                      "Weekly report", "Scan AUTO", "Account"], labels
    assert [len(r) for r in main_menu_keyboard()["inline_keyboard"]] == [3, 3, 3, 3, 1]
    assert "Deriv DEMO" in bot.handle_text("1", "/start")["text"]
    for data, frag in [("ctl:status", "Entries: ACTIVE"),
                       ("ctl:positions", "No open trades."),
                       ("ctl:equity", "Virtual equity: $300.00"),
                       ("ctl:trades_today", "filled 0"),
                       ("ctl:skips", "Skips today"),
                       ("ctl:weekly", "Weekly report")]:
        assert frag in bot.handle_callback("1", data)["text"], data
    # Pause requires confirmation tap, then blocks new entries
    assert "Confirm Pause" in bot.handle_callback("1", "ctl:pause")["text"]
    assert not bot.paused
    assert "Paused" in bot.handle_callback("1", "ctl_confirm:pause")["text"]
    assert bot.paused and "Paused" in bot.handle_text("1", "/trade")["text"]
    assert "Resumed" in bot.handle_callback("1", "ctl:resume")["text"]
    # Kill requires confirmation; resume from kill requires confirmation
    assert "Confirm KILL" in bot.handle_callback("1", "ctl:kill")["text"]
    assert "Kill switch ACTIVE" in bot.handle_callback("1", "ctl_confirm:kill")["text"]
    assert bot.killed and "Kill switch" in bot.handle_text("1", "/trade")["text"]
    assert "Confirm you reviewed" in bot.handle_callback("1", "ctl:resume")["text"]
    assert bot.killed
    assert "Resumed" in bot.handle_callback("1", "ctl_confirm:resume")["text"]
    # Every button action logged with timestamp + account mode
    acts = [r for r in journal.read() if r["kind"] == "button_action"]
    assert len(acts) >= 12 and all(r["account_mode"] == "DEMO" and r["ts_wat"]
                                   and r["server"] == "Deriv-Demo" for r in acts), acts
    # Pause state persists across restart via journal
    bot.handle_callback("1", "ctl:pause"); bot.handle_callback("1", "ctl_confirm:pause")
    bot2 = ChecklistBot(journal, lambda s: SPECS[s], lambda a, r: {},
                        virtual_balance=300.0, now_fn=IN_SESSION, forward_start=None)
    assert bot2.paused and not bot2.killed
    assert not placed


def test_live_parity_same_path_mode_gates():
    # Same bot/buttons, LIVE config: label shows red LIVE, buttons work
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl", now_fn=IN_SESSION)
    bot = ChecklistBot(journal, lambda s: SPECS[s], lambda a, r: {},
                       virtual_balance=1200.0, now_fn=IN_SESSION, forward_start=None,
                       account_mode="LIVE", broker="Deriv", server="DerivSVG-Server")
    bot.open_provider = lambda: []
    assert "🔴 LIVE" in bot.handle_callback("1", "ctl:status")["text"]
    assert journal.read()[-1]["account_mode"] == "LIVE"
    # Start/Stop buttons identical on LIVE config, logged as LIVE
    assert "already running" in bot.handle_callback("1", "ctl:start_bot")["text"]
    assert "Confirm Stop bot" in bot.handle_callback("1", "ctl:stop_bot")["text"]
    assert "Bot stopped" in bot.handle_callback("1", "ctl_confirm:stop_bot")["text"]
    assert "Bot started" in bot.handle_callback("1", "ctl:start_bot")["text"]
    acts = [r for r in journal.read() if r["kind"] == "button_action"]
    assert [r["action"] for r in acts[-4:]] == \
        ["start_bot", "stop_bot", "stop_bot_confirmed", "start_bot"], acts
    assert all(r["account_mode"] == "LIVE" and r["ts_wat"] for r in acts)
    # Executor: live not enabled -> refuse before any order; mismatch refuse
    ex = BridgeExecutor("http://127.0.0.1:9", "LIVE", live_enabled=False)
    try:
        ex._assert_mode({"account": {"account_mode": "LIVE"}}, "order"); assert False
    except ValueError as e:
        assert "LIVE not enabled" in str(e)
    ex2 = BridgeExecutor("http://127.0.0.1:9", "DEMO")
    try:
        ex2._assert_mode({"account": {"account_mode": "LIVE"}}, "order"); assert False
    except ValueError as e:
        assert "Mode mismatch" in str(e)
    # Enabled live + matching terminal passes the gate (no order placed here)
    BridgeExecutor("http://127.0.0.1:9", "LIVE", live_enabled=True)._assert_mode(
        {"account": {"account_mode": "LIVE"}}, "order")


def test_forward_ledger_reset_and_prestart_pause():
    # Ezekiel 2026-12-26 Status mismatch: manual journal $298.55 /
    # DD 0.29R must not leak into locked forward $1,200 / DD 0.
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl",
                      now_fn=lambda: datetime(2026, 12, 25, 11, 0,
                                              tzinfo=ZoneInfo("Africa/Lagos")))
    journal.append("trade_closed", {"ticket": "1", "pnl": -1.42,
                                    "r_multiple": -0.28})
    journal.append("trade_closed", {"ticket": "2", "pnl": -0.03,
                                    "r_multiple": -0.01})
    placed = []
    bot = ChecklistBot(
        journal, lambda s: SPECS[s],
        lambda a, r: placed.append(a) or {"outcome": "APPLIED"},
        virtual_balance=300.0,
        now_fn=lambda: datetime(2026, 12, 26, 9, 13,
                                tzinfo=ZoneInfo("Africa/Lagos")),
        forward_start="2027-01-04T07:00:00+01:00",
        forward_virtual_balance=1200.0)
    bot.open_provider = lambda: []
    assert round(bot.virtual_balance, 2) == 298.55  # manual ledger kept
    status = bot.handle_callback("1", "ctl:status")["text"]
    assert "Entries: PAUSED until 2027-01-04 07:00 WAT" in status, status
    assert "Forward virtual equity: $1,200.00" in status, status
    assert "Forward DD: 0.00R" in status, status
    assert "Manual journal virtual: $298.55" in status, status
    equity = bot.handle_callback("1", "ctl:equity")["text"]
    assert "Forward virtual equity: $1,200.00" in equity, equity
    assert "Current DD 0.00R" in equity, equity
    # No entry path places before start; Resume cannot override.
    assert "No trades will place before then" in bot.handle_text("1", "/trade")["text"]
    assert "remain PAUSED until" in bot.handle_callback("1", "ctl:resume")["text"]
    assert "No trades will place before then" in bot.handle_text("1", "/trade")["text"]
    assert not placed
    # At/after start epoch entries activate; only auto closes count.
    bot.now_fn = lambda: datetime(2027, 1, 4, 7, 0,
                                  tzinfo=ZoneInfo("Africa/Lagos"))
    journal.now_fn = bot.now_fn
    assert "Entries: ACTIVE" in bot.handle_callback("1", "ctl:status")["text"]
    journal.append("trade_closed", {"source": "auto", "ticket": "9",
                                    "pnl": -6.0, "r_multiple": -1.0})
    assert bot.forward_equity() == 1194.0
    assert bot._dd_r() == (1.0, 1.0)


def test_start_stop_bot_buttons_prestart_and_after():
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    placed = []
    bot = ChecklistBot(
        journal, lambda s: SPECS[s],
        lambda a, r: placed.append(a) or {"outcome": "APPLIED"},
        virtual_balance=300.0,
        now_fn=lambda: datetime(2026, 12, 26, 9, 43,
                                tzinfo=ZoneInfo("Africa/Lagos")),
        forward_start="2027-01-04T07:00:00+01:00",
        forward_virtual_balance=1200.0)
    bot.open_provider = lambda: []
    start_text = bot.handle_text("1", "/start")["text"]
    assert "Bot: RUNNING" in start_text and "Start bot = EA scan-only RUNNING" in start_text
    assert "Bot: RUNNING" in bot.handle_callback("1", "ctl:status")["text"]
    # Before Jan 4 start check: Start blocked + logged with exact
    # reason, enables nothing, places nothing.
    msg = bot.handle_callback("1", "ctl:start_bot")
    assert ("entries paused until start check; "
            "Start will enable after check") in msg["text"], msg
    assert "2027-01-04 07:00 WAT" in msg["text"] and "nothing placed" in msg["text"]
    act = [r for r in journal.read() if r["kind"] == "button_action"][-1]
    assert act["action"] == "start_bot" and act["result"] == "blocked", act
    assert act["reason"] == ("entries paused until start check; "
                             "Start will enable after check"), act
    assert act["account_mode"] == "DEMO" and act["ts_wat"]
    assert "No trades will place before then" in bot.handle_text("1", "/trade")["text"]
    # Stop needs confirmation tap; stopping is safe pre-start and
    # persists (running False + paused) across restart.
    assert "Confirm Stop bot" in bot.handle_callback("1", "ctl:stop_bot")["text"]
    assert bot.running and not bot.paused
    msg = bot.handle_callback("1", "ctl_confirm:stop_bot")
    assert "Bot stopped" in msg["text"] and "not flattened" in msg["text"], msg
    assert not bot.running and bot.paused
    assert "Bot: STOPPED" in bot.handle_callback("1", "ctl:status")["text"]
    bot2 = ChecklistBot(journal, lambda s: SPECS[s], lambda a, r: {},
                        virtual_balance=300.0, now_fn=bot.now_fn,
                        forward_start="2027-01-04T07:00:00+01:00",
                        forward_virtual_balance=1200.0)
    assert not bot2.running and bot2.paused and not bot2.killed
    # Start pre-start cannot clear the stop either.
    assert "Start blocked" in bot.handle_callback("1", "ctl:start_bot")["text"]
    assert not bot.running and bot.paused and not placed
    # At/after start epoch Start enables entries again.
    bot.now_fn = lambda: datetime(2027, 1, 4, 7, 0,
                                  tzinfo=ZoneInfo("Africa/Lagos"))
    journal.now_fn = bot.now_fn
    msg = bot.handle_callback("1", "ctl:start_bot")
    assert "Bot started" in msg["text"] and "Entries ACTIVE" in msg["text"], msg
    assert bot.running and not bot.paused
    assert bot.handle_text("1", "/trade")["text"] == "Checklist started. Symbol?"
    bot.handle_text("1", "/cancel")
    # Stop again: new entries halted, no flatten; Start re-enables.
    bot.handle_callback("1", "ctl:stop_bot")
    bot.handle_callback("1", "ctl_confirm:stop_bot")
    assert "Paused" in bot.handle_text("1", "/trade")["text"]
    assert "already stopped" in bot.handle_callback("1", "ctl:stop_bot")["text"]
    assert "Bot started" in bot.handle_callback("1", "ctl:start_bot")["text"]
    assert "already running" in bot.handle_callback("1", "ctl:start_bot")["text"]
    # Start never bypasses the kill switch; Resume review clears it.
    bot.handle_callback("1", "ctl:kill")
    bot.handle_callback("1", "ctl_confirm:kill")
    msg = bot.handle_callback("1", "ctl:start_bot")
    assert "Start blocked" in msg["text"] and "kill switch" in msg["text"], msg
    assert bot.killed and not bot.running
    act = [r for r in journal.read() if r["kind"] == "button_action"][-1]
    assert act["action"] == "start_bot" and act["result"] == "blocked"
    bot.handle_callback("1", "ctl:resume")
    assert "Resumed" in bot.handle_callback("1", "ctl_confirm:resume")["text"]
    assert bot.running and not bot.killed and not bot.paused
    acts = [r["action"] for r in journal.read() if r["kind"] == "button_action"]
    assert "stop_bot" in acts and "stop_bot_confirmed" in acts, acts
    assert not placed


def test_start_stop_drive_ea_ack_scan_only_no_flatten():
    # Lane B 2026-12-26: Start/Stop wire to Bridge EA command ack
    # RUNNING/STOPPED, scan-only, entries paused pre-Jan4, Stop no flatten.
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    calls = []
    def controller(action):
        calls.append(action)
        if action == "START":
            return {"outcome": "APPLIED", "state": "RUNNING",
                    "message": "EA RUNNING via file bridge",
                    "command_id": 101, "request_id": "r-start",
                    "scan_only": True, "open_positions": 0}
        return {"outcome": "APPLIED", "state": "STOPPED",
                "message": "EA STOPPED via file bridge (no flatten)",
                "command_id": 102, "request_id": "r-stop",
                "open_positions": 1}
    bot = ChecklistBot(
        journal, lambda s: SPECS[s], lambda a, r: {"outcome": "APPLIED"},
        virtual_balance=300.0,
        now_fn=lambda: datetime(2026, 12, 26, 16, 47,
                                tzinfo=ZoneInfo("Africa/Lagos")),
        forward_start="2027-01-04T07:00:00+01:00",
        forward_virtual_balance=1200.0,
        ea_controller=controller, ea_state_provider=lambda: "RUNNING")
    bot.open_provider = lambda: [{"symbol": "BTCUSD", "direction": "BUY",
                                  "volume": 0.01, "open_price": 97000,
                                  "stop_loss": 96500, "take_profit": 98000,
                                  "ticket": "7"}]
    # Every button exercised + logged.
    for data in ["ctl:status", "ctl:positions", "ctl:equity",
                 "ctl:trades_today", "ctl:skips", "ctl:weekly"]:
        assert bot.handle_callback("1", data)["text"], data
    assert "EA: RUNNING" in bot.handle_callback("1", "ctl:status")["text"]
    msg = bot.handle_callback("1", "ctl:start_bot")
    assert "EA ack RUNNING" in msg["text"] and "SCAN-ONLY" in msg["text"], msg
    assert "Entries PAUSED until 2027-01-04 07:00 WAT" in msg["text"]
    assert bot.running and bot.paused  # scanning, entries halted
    assert "No trades will place" in bot.handle_text("1", "/trade")["text"]
    assert "Confirm Stop bot" in bot.handle_callback("1", "ctl:stop_bot")["text"]
    msg = bot.handle_callback("1", "ctl_confirm:stop_bot")
    assert "EA ack STOPPED" in msg["text"] and "not flattened" in msg["text"], msg
    assert not bot.running and bot.paused
    # Pause/Kill/Resume also drive EA ack, never flatten.
    bot.handle_callback("1", "ctl:start_bot")
    bot.handle_callback("1", "ctl:pause")
    assert "EA ack STOPPED" in bot.handle_callback("1", "ctl_confirm:pause")["text"]
    assert "EA ack RUNNING" in bot.handle_callback("1", "ctl:resume")["text"]
    assert bot.running and bot.paused  # scan-only resume, entries paused
    bot.handle_callback("1", "ctl:kill")
    assert "EA ack STOPPED" in bot.handle_callback("1", "ctl_confirm:kill")["text"]
    assert bot.killed and not bot.running
    assert "Start blocked" in bot.handle_callback("1", "ctl:start_bot")["text"]
    assert calls == ["START", "STOP_NO_FLATTEN", "START", "STOP_NO_FLATTEN",
                     "START", "STOP_NO_FLATTEN"], calls
    ea = [r for r in journal.read() if r["kind"] == "ea_command"]
    assert [r["action"] for r in ea] == calls
    assert all(r["outcome"] == "APPLIED" and r["ts_wat"]
               and r["account_mode"] == "DEMO" for r in ea), ea
    assert ea[0]["ea_state"] == "RUNNING" and ea[0]["scan_only"] is True
    assert ea[1]["ea_state"] == "STOPPED" and ea[1]["open_positions"] == 1
    acts = [r for r in journal.read() if r["kind"] == "button_action"]
    assert len(acts) >= 15 and all(r["ts_wat"] for r in acts), acts


def test_ea_ack_failure_leaves_state_unchanged():
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl")
    bot = ChecklistBot(
        journal, lambda s: SPECS[s], lambda a, r: {},
        virtual_balance=300.0,
        now_fn=lambda: datetime(2026, 12, 26, 16, 47,
                                tzinfo=ZoneInfo("Africa/Lagos")),
        forward_start="2027-01-04T07:00:00+01:00",
        ea_controller=lambda action: {"outcome": "UNKNOWN", "state": "",
                                      "message": "no EA ack within 30s",
                                      "command_id": 55})
    bot.open_provider = lambda: []
    bot.running, bot.paused = False, True
    msg = bot.handle_callback("1", "ctl:start_bot")
    assert "Start FAILED" in msg["text"] and "no EA ack" in msg["text"], msg
    assert not bot.running and bot.paused  # never fake RUNNING
    bot.running, bot.paused = True, True
    bot.handle_callback("1", "ctl:stop_bot")
    msg = bot.handle_callback("1", "ctl_confirm:stop_bot")
    assert "Stop FAILED" in msg["text"], msg
    assert bot.running  # never fake STOPPED


if __name__ == "__main__":
    for name, fn in sorted(dict(globals()).items()):
        if name.startswith("test_"):
            fn(); print("PASS", name)
    print("ALL PASS")

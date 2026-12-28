"""Telegram MT5 account picker tests (2026-12-28): Account ->
Choose broker / account -> Deriv/Exness/HFM/FBS (honest status) ->
Demo/Live -> exact server (paginated, acct:... callbacks <=64B) ->
summary card + destinedfx:// deep link to app sign-in. FBS demo/live
enabled (not tested yet; app shows exact servers.dat/server-not-found
error, no fake success) with sign-in button. Selection journalled broker/mode/
server only, NO login/password. Check connection masked + balance.
Commands gated until terminal MATCH + CONFIRM SELECTED ACCOUNT;
Stop/Pause/Kill ungated. Password text still rejected.

Run directly: python3 test_telegram_account_picker.py
Fake login 123456789 below is a test fixture, never a real account.
"""
import json
import sys
import tempfile
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

sys.path.insert(0, str(Path(__file__).parent))
from manual_risk import SymbolSpec  # noqa: E402
from telegram_checklist import (  # noqa: E402
    ChecklistBot, Journal, TelegramAdapter, account_deep_link,
    account_servers, mask_login)

SPECS = {"BTCUSD": SymbolSpec("BTCUSD", 1, 0.001, 0.001, 0.01, 0.01, 5, 18.424)}
NOW = lambda: datetime(2026, 12, 28, 10, 30, tzinfo=ZoneInfo("Africa/Lagos"))
RAW = "123456789"


def make(terminal, ea_calls=None, journal=None):
    journal = journal or Journal(
        Path(tempfile.mkdtemp()) / "journal.jsonl", now_fn=NOW)
    bot = ChecklistBot(
        journal, lambda s: SPECS[s], lambda a, r: {"outcome": "APPLIED"},
        virtual_balance=300.0, now_fn=NOW, account_mode="DEMO",
        broker="Deriv", server="Deriv-Demo",
        account_provider=lambda: terminal,
        selected_login_masked=mask_login(RAW),
        ea_controller=(lambda action: ea_calls.append(action) or
                       {"outcome": "APPLIED",
                        "state": "RUNNING" if action == "START" else "STOPPED",
                        "command_id": 7}) if ea_calls is not None else None)
    bot.open_provider = lambda: []
    return bot, journal


def deriv_demo_terminal(balance=100000.0):
    return {"connected": True, "terminal_connected": True,
            "account": {"login": RAW, "server": "Deriv-Demo",
                        "account_mode": "DEMO", "company": "Deriv",
                        "balance": balance, "equity": balance,
                        "currency": "USD"}}


def buttons(msg):
    return [b for r in msg["reply_markup"]["inline_keyboard"] for b in r]


def callbacks(msg):
    out = [b["callback_data"] for b in buttons(msg) if "callback_data" in b]
    for cb in out:
        assert len(cb.encode()) <= 64, cb  # Telegram callback limit
    return out


def tap(bot, msg, text_frag):
    btn = next(b for b in buttons(msg) if text_frag in b["text"])
    return bot.handle_callback("1", btn["callback_data"])


def assert_no_raw(bot, journal):
    blob = json.dumps(bot.transcript) + json.dumps(journal.read())
    assert RAW not in blob, "raw login leaked into Telegram/journal"


def test_account_home_and_broker_list_all_four_honest_status():
    bot, journal = make(deriv_demo_terminal())
    msg = bot.handle_callback("1", "ctl:account")
    assert "Selected account: Deriv DEMO · Deriv-Demo · login ***789" in msg["text"]
    assert "Terminal account: Deriv DEMO · Deriv-Demo · login ***789" in msg["text"]
    assert "acct:brokers" in callbacks(msg)
    assert "acct:check" in callbacks(msg)
    brokers = tap(bot, msg, "Choose broker / account")
    for frag in ("Deriv — demo tested", "Exness — demo tested",
                 "HFM — not tested yet", "FBS — not tested yet"):
        assert frag in brokers["text"], brokers["text"]
    cbs = callbacks(brokers)
    for bid in ("DERIV", "EXNESS", "HFM", "FBS"):
        assert f"acct:broker:{bid}" in cbs
    assert_no_raw(bot, journal)


def test_mode_step_and_deriv_live_servers_exact_labels():
    bot, journal = make(deriv_demo_terminal())
    modes = bot.handle_callback("1", "acct:broker:DERIV")
    assert "Demo: Demo tested" in modes["text"]
    assert "Live: Live enabled, not yet proven" in modes["text"]
    assert "acct:mode:DERIV:DEMO" in callbacks(modes)
    assert "acct:mode:DERIV:LIVE" in callbacks(modes)
    live = bot.handle_callback("1", "acct:mode:DERIV:LIVE")
    texts = [b["text"] for b in buttons(live)]
    assert "Deriv-Server" in texts and "DerivBVI-Server-03" in texts
    assert "CONFIRM REAL TRADE" in live["text"]
    demo = bot.handle_callback("1", "acct:mode:DERIV:DEMO")
    assert [b["text"] for b in buttons(demo)][:2] == \
        ["Deriv-Demo", "DerivBVI-Demo"]
    # Exness proven demo server present; HFM demo exact labels.
    assert "Exness-MT5Trial10" in account_servers("EXNESS", "DEMO")
    assert account_servers("HFM", "DEMO")[0] == "HFMarketsGlobal-Demo"
    assert_no_raw(bot, journal)


def test_server_pagination_exness_live():
    bot, _ = make(deriv_demo_terminal())
    page0 = bot.handle_callback("1", "acct:mode:EXNESS:LIVE")
    assert "page 1/5" in page0["text"]
    assert "Exness-MT5Real3" in [b["text"] for b in buttons(page0)]
    assert "acct:servers:EXNESS:LIVE:1" in callbacks(page0)
    last = bot.handle_callback("1", "acct:servers:EXNESS:LIVE:4")
    assert "page 5/5" in last["text"]
    assert "ExnessCY-LP_Real1" in [b["text"] for b in buttons(last)]
    assert "acct:servers:EXNESS:LIVE:3" in callbacks(last)  # Prev
    # Out-of-range page clamps instead of crashing.
    assert "page 5/5" in bot.handle_callback(
        "1", "acct:servers:EXNESS:LIVE:99")["text"]


def test_deriv_demo_pick_summary_deep_link_and_selection_journal():
    bot, journal = make(deriv_demo_terminal())
    card = bot.handle_callback("1", "acct:server:DERIV:DEMO:0")
    for frag in ("Broker: Deriv", "Mode: DEMO", "Server: Deriv-Demo",
                 "Status: Demo tested",
                 "destinedfx://account?broker=DERIV&mode=DEMO&server=Deriv-Demo",
                 "ONLY in the DestinedFX app masked fields",
                 "never in Telegram", "Check connection"):
        assert frag in card["text"], card["text"]
    url_btns = [b for b in buttons(card) if "url" in b]
    assert url_btns == [{"text": "Open DestinedFX app to sign in",
                         "url": "destinedfx://account?broker=DERIV"
                                "&mode=DEMO&server=Deriv-Demo"}]
    sel = [r for r in journal.read() if r["kind"] == "account_selection"]
    assert len(sel) == 1
    assert sel[0]["broker_id"] == "DERIV" and sel[0]["mode"] == "DEMO"
    assert sel[0]["server"] == "Deriv-Demo" and sel[0]["supported"] is True
    for banned in ("login", "password", "login_masked", "credentials"):
        assert banned not in sel[0], sel[0]
    assert_no_raw(bot, journal)


def test_deep_link_encoding():
    assert account_deep_link("EXNESS", "LIVE", "ExnessUK-LP_Real1") == \
        "destinedfx://account?broker=EXNESS&mode=LIVE&server=ExnessUK-LP_Real1"
    # Reserved chars in a server label are percent-encoded, never raw.
    link = account_deep_link("DERIV", "DEMO", "A B&C=D")
    assert link == "destinedfx://account?broker=DERIV&mode=DEMO&server=A%20B%26C%3DD"


def test_fbs_demo_and_live_sign_in_button_selection_applied_gated():
    bot, journal = make(deriv_demo_terminal())
    modes = bot.handle_callback("1", "acct:broker:FBS")
    assert "Not tested yet" in modes["text"] and "servers.dat" in modes["text"]
    assert "Not supported" not in modes["text"]
    # Demo: exact servers, card carries sign-in button + deep link.
    servers = bot.handle_callback("1", "acct:mode:FBS:DEMO")
    assert "FBS-Demo" in [b["text"] for b in buttons(servers)]
    card = tap(bot, servers, "FBS-Demo")
    for frag in ("Selected account", "Broker: FBS", "Mode: DEMO",
                 "Server: FBS-Demo", "Not tested yet", "servers.dat",
                 "destinedfx://account?broker=FBS&mode=DEMO&server=FBS-Demo",
                 "ONLY in the DestinedFX app masked fields",
                 "never in Telegram", "Check connection"):
        assert frag in card["text"], card["text"]
    url_btns = [b for b in buttons(card) if "url" in b]
    assert url_btns == [{"text": "Open DestinedFX app to sign in",
                         "url": "destinedfx://account?broker=FBS"
                                "&mode=DEMO&server=FBS-Demo"}]
    # Selection applied, but terminal still Deriv Demo -> commands gated
    # until app sign-in MATCHes + CONFIRM (no fake success).
    assert (bot.broker, bot.account_mode, bot.server) == \
        ("FBS", "DEMO", "FBS-Demo")
    out = bot.handle_callback("1", "ctl:start_bot")
    assert "blocked" in out["text"] and "MISMATCH" in out["text"], out
    # Live: same form/button, typed-confirm note, exact FBS-Real link.
    servers = bot.handle_callback("1", "acct:mode:FBS:LIVE")
    assert "FBS-Real" in [b["text"] for b in buttons(servers)]
    assert "CONFIRM REAL TRADE" in servers["text"]
    card = tap(bot, servers, "FBS-Real")
    for frag in ("Broker: FBS", "Mode: 🔴 LIVE", "Server: FBS-Real",
                 "CONFIRM REAL TRADE",
                 "destinedfx://account?broker=FBS&mode=LIVE&server=FBS-Real"):
        assert frag in card["text"], card["text"]
    assert [b for b in buttons(card) if "url" in b]
    assert (bot.broker, bot.account_mode, bot.server) == \
        ("FBS", "LIVE", "FBS-Real")
    sel = [r for r in journal.read() if r["kind"] == "account_selection"]
    assert sel[-1]["broker_id"] == "FBS" and sel[-1]["supported"] is True
    for banned in ("login", "password", "login_masked", "credentials"):
        assert banned not in sel[-1], sel[-1]
    assert account_deep_link("FBS", "LIVE", "FBS-Real") == \
        "destinedfx://account?broker=FBS&mode=LIVE&server=FBS-Real"
    assert_no_raw(bot, journal)

def test_pick_live_gates_commands_until_match_confirm_safety_ungated():
    ea = []
    bot, journal = make(deriv_demo_terminal(), ea_calls=ea)
    # Confirm Deriv Demo first: Start reaches EA scan-only.
    bot.handle_callback("1", "ctl_confirm:account")
    assert "SCAN-ONLY" in bot.handle_callback("1", "ctl:start_bot")["text"]
    # Pick Deriv Live Deriv-Server: selection applies, confirmation
    # clears, terminal (still Demo) MISMATCHes -> commands gated.
    card = bot.handle_callback("1", "acct:server:DERIV:LIVE:0")
    assert "Server: Deriv-Server" in card["text"]
    assert "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server" \
        in card["text"]
    assert (bot.broker, bot.account_mode, bot.server) == \
        ("Deriv", "LIVE", "Deriv-Server")
    for data in ("ctl:start_bot", "ctl:resume"):
        out = bot.handle_callback("1", data)
        assert "blocked" in out["text"] and "MISMATCH" in out["text"], out
    assert "blocked" in bot.handle_text("1", "/scan")["text"]
    assert "blocked" in bot.handle_text("1", "/trade")["text"]
    assert ea == ["START"], ea  # no new EA command while gated
    # Stop/Pause/Kill are never gated.
    bot.handle_callback("1", "ctl:pause")
    assert "Paused" in bot.handle_callback("1", "ctl_confirm:pause")["text"]
    bot.handle_callback("1", "ctl:kill")
    assert "Kill switch ACTIVE" in bot.handle_callback(
        "1", "ctl_confirm:kill")["text"]
    assert ea == ["START", "STOP_NO_FLATTEN", "STOP_NO_FLATTEN"]
    # Selection survives restart via journal (broker/mode/server only).
    bot2, _ = make(deriv_demo_terminal(), journal=journal)
    assert (bot2.broker, bot2.account_mode, bot2.server) == \
        ("Deriv", "LIVE", "Deriv-Server")
    assert not bot2.account_snapshot()["confirmed"]
    assert_no_raw(bot, journal)


def test_check_connection_masked_balance_and_verdict():
    bot, journal = make(deriv_demo_terminal(balance=100000.0))
    out = bot.handle_callback("1", "acct:check")
    for frag in ("Check connection", "login ***789",
                 "server: Deriv-Demo", "Balance: 100,000.00 USD",
                 "Equity: 100,000.00 USD", "MATCH",
                 "CONFIRM SELECTED ACCOUNT"):
        assert frag in out["text"], out["text"]
    assert "ctl_confirm:account" in callbacks(out)
    bot.handle_callback("1", "ctl_confirm:account")
    out = bot.handle_callback("1", "acct:check")
    assert "CONFIRMED" in out["text"]
    # No balance from provider -> stated, never invented.
    term = deriv_demo_terminal()
    del term["account"]["balance"], term["account"]["equity"]
    bot2, journal2 = make(term)
    assert "Balance: not provided" in bot2.handle_callback(
        "1", "acct:check")["text"]
    assert_no_raw(bot, journal)
    assert_no_raw(bot2, journal2)


def test_repick_same_account_keeps_confirmation():
    # Live runner env BROKER=DERIV (id form) vs picker label Deriv:
    # re-picking the same account must not clear the confirmation.
    bot, journal = make(deriv_demo_terminal())
    bot.broker = "DERIV"
    bot.handle_callback("1", "ctl_confirm:account")
    assert bot.account_snapshot()["confirmed"]
    bot.handle_callback("1", "acct:server:DERIV:DEMO:0")
    assert bot.account_snapshot()["confirmed"]
    assert bot.selected_login_masked == "***789"
    assert_no_raw(bot, journal)


def test_password_text_still_rejected_and_help_updated():
    bot, journal = make(deriv_demo_terminal())
    out = bot.handle_text("1", "password: mysecretpw")
    assert "Never send a password" in out["text"]
    assert "mysecretpw" not in json.dumps(bot.transcript)
    assert "mysecretpw" not in json.dumps(journal.read())
    help_text = bot.handle_text("1", "/help")["text"]
    assert "Choose broker / account" in help_text
    assert "Check connection" in help_text
    assert "FBS is enabled but not" in help_text
    assert_no_raw(bot, journal)


def test_adapter_url_button_fallback_keeps_message():
    bot, _ = make(deriv_demo_terminal())
    adapter = TelegramAdapter(bot, token="test-token",
                              allowed_user_id="1")
    calls = []

    def fake_api(method, payload):
        calls.append(payload)
        if len(calls) == 1:
            raise ValueError("BUTTON_URL_INVALID")
        return {"ok": True}

    adapter._api = fake_api
    card = bot.handle_callback("1", "acct:server:DERIV:DEMO:0")
    adapter.send(card)
    assert len(calls) == 2
    assert any("url" in b for r in calls[0]["reply_markup"]["inline_keyboard"]
               for b in r)
    assert not any("url" in b
                   for r in calls[1]["reply_markup"]["inline_keyboard"]
                   for b in r)
    assert "destinedfx://account?" in calls[1]["text"]  # link survives


if __name__ == "__main__":
    for name, fn in sorted(dict(globals()).items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
    print("ALL PASS")

"""Telegram account interface tests (2026-12-28): selected vs terminal
account, masked login only, confirm-before-commands, NO password in
Telegram, no live login/trade, entries stay paused.

Run directly: python3 test_telegram_account.py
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
from telegram_checklist import (BridgeExecutor, ChecklistBot, Journal,  # noqa: E402
                                looks_like_credentials, mask_login)

SPECS = {"BTCUSD": SymbolSpec("BTCUSD", 1, 0.001, 0.001, 0.01, 0.01, 5, 18.424)}
NOW = lambda: datetime(2026, 12, 28, 8, 30, tzinfo=ZoneInfo("Africa/Lagos"))
RAW = "123456789"


def make(terminal, mode="DEMO", server="Deriv-Demo", ea_calls=None):
    journal = Journal(Path(tempfile.mkdtemp()) / "journal.jsonl", now_fn=NOW)
    bot = ChecklistBot(
        journal, lambda s: SPECS[s], lambda a, r: {"outcome": "APPLIED"},
        virtual_balance=300.0, now_fn=NOW, account_mode=mode,
        broker="Deriv", server=server,
        account_provider=lambda: terminal,
        selected_login_masked=mask_login(RAW),
        ea_controller=(lambda action: ea_calls.append(action) or
                       {"outcome": "APPLIED",
                        "state": "RUNNING" if action == "START" else "STOPPED",
                        "command_id": 7}) if ea_calls is not None else None)
    bot.open_provider = lambda: []
    return bot, journal


def match_terminal():
    return {"connected": True, "terminal_connected": True,
            "account": {"login": RAW, "server": "Deriv-Demo",
                        "account_mode": "DEMO", "company": "Deriv"}}


def assert_no_raw(bot, journal):
    blob = json.dumps(bot.transcript) + json.dumps(journal.read())
    assert RAW not in blob, "raw login leaked into Telegram/journal"


def test_mask_and_credential_detection():
    assert mask_login(RAW) == "***789"
    assert mask_login("") == "***???"
    assert looks_like_credentials("/login 123456789 secret")
    assert looks_like_credentials("my password is hunter2")
    assert not looks_like_credentials("/account")
    assert not looks_like_credentials("3636.50 3631.50 3656.50")


def test_account_match_confirm_gate_and_entries_stay_paused():
    ea = []
    bot, journal = make(match_terminal(), ea_calls=ea)
    msg = bot.handle_text("1", "/account")
    for frag in ("Selected account: Deriv DEMO · Deriv-Demo · login ***789",
                 "Terminal account: Deriv DEMO · Deriv-Demo · login ***789",
                 "MATCH — not yet confirmed", "never takes a password",
                 "Entries: PAUSED until 2027-01-04"):
        assert frag in msg["text"], msg["text"]
    btns = [b["callback_data"] for r in msg["reply_markup"]["inline_keyboard"]
            for b in r]
    assert "ctl_confirm:account" in btns
    # Acting commands blocked before confirm; EA never called.
    for data in ("ctl:start_bot", "ctl:resume"):
        out = bot.handle_callback("1", data)
        assert "blocked" in out["text"] and "not confirmed" in out["text"], out
    assert "blocked" in bot.handle_text("1", "/trade")["text"]
    assert "blocked" in bot.handle_text("1", "/scan")["text"]
    assert ea == [], ea
    # Status is read-only and shows the verdict.
    assert "MATCH — not yet confirmed" in bot.handle_callback("1", "ctl:status")["text"]
    # Confirm: journalled masked only; entries STILL paused pre-start.
    out = bot.handle_callback("1", "ctl_confirm:account")
    assert "CONFIRMED" in out["text"] and "does not enable entries" in out["text"]
    rec = [r for r in journal.read() if r["kind"] == "account_confirm"][0]
    assert rec["login_masked"] == "***789" and rec["server"] == "Deriv-Demo"
    assert "No trades will place" in bot.handle_text("1", "/trade")["text"]
    # Start now reaches EA scan-only; still no entries.
    out = bot.handle_callback("1", "ctl:start_bot")
    assert "SCAN-ONLY" in out["text"] and "Entries PAUSED" in out["text"], out
    assert ea == ["START"]
    assert_no_raw(bot, journal)
    # Confirmation persists across restart via journal.
    bot2, _ = make(match_terminal())
    bot2.journal = journal
    bot2._confirmed_account_key = rec["account_key"]
    assert bot2.account_snapshot()["confirmed"]


def test_mismatch_and_disconnected_refuse_confirm():
    term = match_terminal()
    term["account"] = {**term["account"], "server": "Deriv-Server",
                       "account_mode": "LIVE", "login": "987654321"}
    ea = []
    bot, journal = make(term, ea_calls=ea)
    msg = bot.handle_text("1", "/account")
    assert "MISMATCH" in msg["text"] and "***321" in msg["text"], msg["text"]
    btns = [b["callback_data"] for r in msg["reply_markup"]["inline_keyboard"]
            for b in r]
    assert "ctl_confirm:account" not in btns
    out = bot.handle_callback("1", "ctl_confirm:account")
    assert "Cannot confirm" in out["text"]
    assert "blocked" in bot.handle_callback("1", "ctl:start_bot")["text"]
    assert ea == []
    # Safety actions are never gated: kill still works unconfirmed.
    bot.handle_callback("1", "ctl:kill")
    assert "Kill switch ACTIVE" in bot.handle_callback(
        "1", "ctl_confirm:kill")["text"]
    assert_no_raw(bot, journal)
    # Disconnected terminal (2026-12-28 morning health shape).
    bot2, journal2 = make({"connected": False, "terminal_connected": False,
                           "account": None})
    msg = bot2.handle_text("1", "/account")
    assert "DISCONNECTED" in msg["text"] and "***789" in msg["text"]
    assert "DISCONNECTED" in bot2.handle_callback("1", "ctl:status")["text"]
    assert "blocked" in bot2.handle_text("1", "/scan")["text"]
    assert_no_raw(bot2, journal2)


def test_password_text_rejected_never_echoed_or_journalled():
    bot, journal = make(match_terminal())
    for text in ("/login 123456789 mysecretpw", "password: mysecretpw"):
        out = bot.handle_text("1", text)
        assert "Never send a password" in out["text"], out
        assert "mysecretpw" not in out["text"]
    blob = json.dumps(bot.transcript) + json.dumps(journal.read())
    assert "mysecretpw" not in blob
    assert_no_raw(bot, journal)


def test_close_alert_carries_account_and_live_confirm_enables_nothing():
    bot, journal = make(match_terminal())
    bot.notify_chat_id = "1"
    journal.append("trade", {"chat_id": "1", "source": "manual",
                             "answers": {"symbol": "BTCUSD", "direction": "SELL",
                                         "entry": 50000, "sl": 50500},
                             "ack": {"position": {"ticket": "42",
                                                  "open_price": 50000}}})
    bot.state_provider = lambda: {
        "open_positions": [], "terminal_connected": True,
        "account": match_terminal()["account"],
        "closed_deals": [{"position_id": "42", "ticket": "99",
                          "price": 49500, "profit": 5.0, "volume": 0.01}]}
    msgs = bot.poll_closes()
    assert msgs and "Selected account: Deriv DEMO" in msgs[0]["text"], msgs
    assert "***789" in msgs[0]["text"]
    assert_no_raw(bot, journal)
    # LIVE: confirming the account never enables live orders.
    live_term = {"connected": True, "terminal_connected": True,
                 "account": {"login": RAW, "server": "Deriv-Server",
                             "account_mode": "LIVE", "company": "Deriv"}}
    bot3, journal3 = make(live_term, mode="LIVE", server="Deriv-Server")
    out = bot3.handle_callback("1", "ctl_confirm:account")
    assert "🔴 LIVE" in out["text"] and "does not enable" in out["text"]
    ex = BridgeExecutor("http://127.0.0.1:9", "LIVE", live_enabled=False)
    try:
        ex._assert_mode({"account": {"account_mode": "LIVE"}}, "order")
        raise AssertionError("live order gate must refuse")
    except ValueError as e:
        assert "LIVE not enabled" in str(e)
    assert_no_raw(bot3, journal3)


def test_fbs_live_match_broker_connected_and_spec_guards():
    # FBS Live selected; terminal on same server/mode/login but a
    # different company must MISMATCH, never MATCH.
    bot, journal = make(match_terminal())
    bot.broker, bot.account_mode, bot.server = "FBS", "LIVE", "FBS-Real"
    term = {"connected": True, "terminal_connected": True,
            "account": {"login": RAW, "server": "FBS-Real",
                        "account_mode": "LIVE", "company": "Other Broker Ltd"}}
    snap = bot.account_snapshot(term)
    assert snap["verdict"] == "MISMATCH" and "broker" in snap["detail"], snap
    # Unknown company is unverified, not a MATCH.
    term["account"] = {**term["account"], "company": ""}
    assert bot.account_snapshot(term)["verdict"] == "MISMATCH"
    # Genuine FBS company matches the FBS selection.
    term["account"] = {**term["account"], "company": "FBS Markets Inc."}
    assert bot.account_snapshot(term)["verdict"] == "MATCH"
    # No explicit connected flag: stale claim must not MATCH.
    stale = {"account": dict(term["account"])}
    assert bot.account_snapshot(stale)["verdict"] == "DISCONNECTED"
    # Deriv-Demo specs must never size an FBS Live account.
    from forward_scanner import spec_for
    q = {"XAUUSD": {"bid": 2600.0, "ask": 2600.3}}
    assert spec_for("XAUUSD", q) is not None
    assert spec_for("XAUUSD", q, broker="FBS", mode="LIVE") is None
    assert spec_for("XAUUSD", q, broker="Deriv", mode="LIVE") is None
    # Manual risk sizing blocks on the FBS Live selection.
    class S:
        answers = {"symbol": "XAUUSD", "direction": "BUY",
                   "entry": 2600.0, "sl": 2590.0, "tp": 2620.0}
    risk = bot._risk(S())
    assert not risk.ok and "not verified for selected account" in risk.reason
    assert_no_raw(bot, journal)


if __name__ == "__main__":
    for name, fn in sorted(dict(globals()).items()):
        if name.startswith("test_"):
            fn()
            print("PASS", name)
    print("ALL PASS")

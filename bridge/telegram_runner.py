"""Live Telegram checklist runner for destiny.

Replaces the pairing watcher (which replied to every message with the
connected text and never routed commands — the 2026-12-25 /trade bug).
Reads TELEGRAM_BOT_TOKEN / TELEGRAM_ALLOWED_USER_ID from the secure
.env only; token is never printed.

Parity config (env, same code demo/live): ACCOUNT_MODE=DEMO|LIVE,
BROKER, MT5_SERVER, VIRTUAL_BALANCE (manual-journal capital),
FORWARD_VIRTUAL_BALANCE (locked $1,200) + FORWARD_START_AT
(2027-01-04T07:00:00+01:00; entries hard-paused before it, forward
equity/DD reset at that epoch), LIVE_ENABLED=1 only after Ezekiel
explicit approval + funded account. Default DEMO, live disabled.

Start bot / Stop bot buttons drive the EA directly via Bridge
/v1/app/commands: Start = EA START scan-only (EA scans, Place()
refuses every order; entries paused pre-start-check and scan-only
after it until forward AUTO Execute is approved), local state
changes only on EA ack RUNNING. Stop/Pause/Kill = EA
STOP_NO_FLATTEN, ack STOPPED, open positions never flattened.
Resume = EA START scan-only ack RUNNING. Every button + EA ack is
journalled with timestamp + demo/live.
"""
from __future__ import annotations

import json
import os
import pathlib
import sys
import urllib.request

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from manual_risk import SymbolSpec  # noqa: E402
from telegram_checklist import (FORWARD_START, BridgeExecutor,  # noqa: E402
                                ChecklistBot, Journal, TelegramAdapter,
                                mask_login)

ENV = pathlib.Path(os.environ.get(
    "DESTINEDFX_ENV", "/data/home/DESTINEDFX-ANALYZER5/.env"))
BRIDGE = os.environ.get("BRIDGE_LOCAL_URL", "http://127.0.0.1:8000")
JOURNAL = pathlib.Path(os.environ.get(
    "MANUAL_JOURNAL", "/data/home/telegram_journal/manual_journal.jsonl"))

# Live-verified Deriv-Demo specs 2026-12-25; spread refreshed per trade
# from Bridge quotes, typical spread only as fallback.
BASE_SPECS = {
    "BTCUSD": dict(contract_size=1, tick_size=0.001, tick_value=0.001,
                   volume_min=0.01, volume_step=0.01, volume_max=5,
                   spread_price=18.424),
    "XAUUSD": dict(contract_size=100, tick_size=0.01, tick_value=1.0,
                   volume_min=0.01, volume_step=0.01, volume_max=10,
                   spread_price=0.16),
}


def load_env() -> None:
    if ENV.exists():
        for line in ENV.read_text().splitlines():
            if "=" in line and not line.startswith("#"):
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip())


def bridge_state(executor: BridgeExecutor) -> dict:
    pairing = executor._call("GET", "/v1/pairing/auto")
    token = pairing.get("token") or pairing.get("pairing_token")
    return executor._call("GET", "/v1/app/state", token)


def main() -> None:
    load_env()
    account_mode = os.environ.get("ACCOUNT_MODE", "DEMO").upper()
    executor = BridgeExecutor(
        BRIDGE, account_mode,
        live_enabled=os.environ.get("LIVE_ENABLED", "") == "1")

    def spec_provider(symbol: str) -> SymbolSpec:
        spec = dict(BASE_SPECS[symbol])
        try:
            state = bridge_state(executor)
            for q in state.get("broker_quotes") or []:
                if q.get("symbol") == symbol and q.get("bid") and q.get("ask"):
                    spec["spread_price"] = float(q["ask"]) - float(q["bid"])
                    break
        except Exception:
            pass  # fallback typical spread; risk gate still applies
        return SymbolSpec(symbol, **spec)

    def open_provider():
        state = bridge_state(executor)
        positions = state.get("open_positions") or []
        quotes = {q.get("symbol"): q for q in state.get("broker_quotes") or []}
        # Original planned entry/SL from the journal so current R uses
        # the original risk distance even after SL moves to breakeven.
        planned = {}
        try:
            for line in JOURNAL.read_text().splitlines():
                rec = json.loads(line)
                if rec.get("kind") == "trade":
                    pos = (rec.get("ack") or {}).get("position") or {}
                    ticket = str(pos.get("ticket") or pos.get("position_id") or "")
                    if ticket:
                        planned[ticket] = rec.get("answers") or {}
        except Exception:
            pass
        for p in positions:
            q = quotes.get(p.get("symbol")) or {}
            direction = str(p.get("direction") or "").upper()
            # Exit-side price: BUY closes at bid, SELL closes at ask.
            p["current_price"] = q.get("bid") if direction == "BUY" else q.get("ask")
            ans = planned.get(str(p.get("ticket") or p.get("position_id"))) or {}
            if ans.get("sl") is not None:
                p["original_sl"] = ans["sl"]
        return positions

    def state_provider():
        state = bridge_state(executor)
        return {"open_positions": state.get("open_positions") or [],
                "closed_deals": state.get("closed_deals") or [],
                "account": state.get("account"),
                "terminal_connected": state.get("terminal_connected")}

    def account_provider():
        """Terminal account for Telegram Account/Status: broker/mode/
        server + login (masked inside ChecklistBot, never shown raw).
        No password exists in Bridge state and none is read here.
        Telegram cannot log in/switch; sign-in is app/phone only."""
        state = bridge_state(executor)
        return {"account": state.get("account"),
                "terminal_connected": bool(state.get("terminal_connected")),
                "connected": bool(state.get("terminal_connected")
                                  and state.get("account"))}

    def market_provider():
        """AUTO scanner feed: terminal broker_candles (closed M5/H1/H4)
        + fresh broker_quotes + verified specs with live spread/tick
        value. Symbols the EA does not emit candles for fail closed
        as stale in the scanner — never substituted."""
        from forward_scanner import UNIVERSE, spec_for
        state = bridge_state(executor)
        quotes = {q.get("symbol"): q
                  for q in state.get("broker_quotes") or []}
        bars = {}
        for c in state.get("broker_candles") or []:
            if c.get("timeframe") not in ("M5", "H1", "H4"):
                continue
            bars.setdefault((c.get("symbol"), c["timeframe"]), []).append({
                "time": int(c["timestamp_ms"]) // 1000,
                "open": float(c["open"]), "high": float(c["high"]),
                "low": float(c["low"]), "close": float(c["close"])})
        market = {}
        for symbol in UNIVERSE:
            market[symbol] = {
                "m5": sorted(bars.get((symbol, "M5"), []),
                             key=lambda b: b["time"]),
                "h1": sorted(bars.get((symbol, "H1"), []),
                             key=lambda b: b["time"]),
                "h4": sorted(bars.get((symbol, "H4"), []),
                             key=lambda b: b["time"]),
                "quote": quotes.get(symbol),
                # Deriv-Demo specs only; any other selected account
                # (e.g. FBS Live) fails closed until its terminal
                # specs are resolved. Never size from Deriv specs.
                "spec": spec_for(symbol, quotes,
                                 broker=os.environ.get("BROKER", "Deriv"),
                                 mode=account_mode)}
        return market

    load_env()
    bot = ChecklistBot(Journal(JOURNAL), spec_provider, executor,
                       virtual_balance=float(os.environ.get("VIRTUAL_BALANCE", "300")),
                       forward_start=os.environ.get(
                           "FORWARD_START_AT", FORWARD_START.isoformat()),
                       forward_virtual_balance=float(os.environ.get(
                           "FORWARD_VIRTUAL_BALANCE", "1200")),
                       account_mode=account_mode,
                       broker=os.environ.get("BROKER", "Deriv"),
                       server=os.environ.get("MT5_SERVER", "Deriv-Demo"),
                       open_provider=open_provider,
                       state_provider=state_provider,
                       closer=executor.close_position,
                       ea_controller=executor.ea_control,
                       ea_state_provider=lambda: executor.state().get("ea_state"),
                       market_provider=market_provider,
                       account_provider=account_provider,
                       # Masked at read time; raw login never enters
                       # the bot, journal or any Telegram message.
                       selected_login_masked=mask_login(
                           os.environ.get("MT5_LOGIN")
                           or os.environ.get("MT5_ACCOUNT_LOGIN") or "")
                       if (os.environ.get("MT5_LOGIN")
                           or os.environ.get("MT5_ACCOUNT_LOGIN")) else "",
                       notify_chat_id=os.environ.get("TELEGRAM_CHAT_ID"))
    adapter = TelegramAdapter(bot)  # token + whitelist from secure env
    if not adapter.allowed_user_id:
        raise SystemExit("TELEGRAM_ALLOWED_USER_ID unset; fail closed")
    print("telegram checklist runner up; whitelist set; account "
          + bot.account_label + "; entries " + bot._entries_state(),
          flush=True)
    adapter.run_forever()


if __name__ == "__main__":
    main()

"""Telegram checklist flow for the manual-method journal bot.

Approved decisions (2026-12-25): BTCUSD/XAUUSD only, virtual balance
$300 for journal phase, risk cap 2%, daily lockout 4% hard, session
07:00-13:00 WAT warn + explicit override logged, management C
(+2R close 50%, SL to breakeven) default, EA manages + alert on
disconnect, SL widening blocked + logged.

LIVE PARITY (locked 2026-12-26): demo is validation only; the bot is
built for the live account. One code path for demo and live — the
only config differences are account login, server and capital.
Strategy, risk, throttle, kill switch, logging, symbol specs,
min-lot skip rule and Telegram buttons are identical. Live orders
additionally require live_enabled (Ezekiel explicit approval +
funded account); until then a LIVE-configured executor refuses to
place/close, and any terminal/config mode mismatch refuses both
ways. Telegram token from env TELEGRAM_BOT_TOKEN only, never
printed or committed.
"""
from __future__ import annotations

import json
import os
import re
import time
import threading
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

try:  # package or flat import (tests run flat)
    from .manual_risk import (RiskResult, SymbolSpec, assess, daily_locked,
                              session_state, sl_widening_blocked)
    from . import forward_scanner as fwd
except ImportError:  # pragma: no cover
    from manual_risk import (RiskResult, SymbolSpec, assess, daily_locked,
                             session_state, sl_widening_blocked)
    import forward_scanner as fwd

VIRTUAL_BALANCE = 300.0  # manual-journal phase ledger (pre-forward)
# Locked forward-demo ledger (Option B, 2026-12-26): separate from the
# manual $300 journal. Forward equity/DD count ONLY auto closes at or
# after the forward start epoch, so December manual closes ($298.55,
# DD 0.29R) can never leak into the forward sample. Entries are
# hard-paused before the start check; Resume cannot override that.
FORWARD_VIRTUAL_BALANCE = 1200.0
FORWARD_START = datetime(2027, 1, 4, 7, 0, tzinfo=ZoneInfo("Africa/Lagos"))
# HTF Demo test (2026-12-29): separate $2,400 ledger, source/phase
# htf_demo_test, +1R partial 50% + BE (NO Plan C), 0.25% budgets
# $6/$3/$1.50, daily cap -$9 WAT. DEMO ONLY hard-refused on LIVE in
# every layer (bot, BridgeExecutor, bridge app, EA). Forward epoch,
# ledger and pre-start pause are untouched by this test.
STEPS = ["symbol", "direction", "h1_bias", "structure", "zone", "tags",
         "confirmation", "entry_tf", "prices", "management", "review"]
OPTIONS = {
    "symbol": ["BTCUSD", "XAUUSD"],
    "direction": ["BUY", "SELL"],
    "h1_bias": ["BULLISH", "BEARISH"],
    "structure": ["UPTREND_HH_HL", "DOWNTREND_LH_LL", "CONSOLIDATION"],
    "zone": ["SR", "LIQUIDITY", "ORDER_BLOCK", "FVG", "NONE"],
    "tags": ["BOS", "CHOCH", "LIQUIDITY_SWEEP", "FVG_ENTRY", "SR_BOUNCE"],
    "confirmation": ["YES", "NO"],
    "entry_tf": ["M5", "M15"],
    "management": ["A_HOLD", "B_BE_2R", "C_PARTIAL_BE_2R"],
}
CONTROL_BUTTONS = [
    ("Start bot", "ctl:start_bot"), ("Stop bot", "ctl:stop_bot"),
    ("Status", "ctl:status"), ("Positions", "ctl:positions"),
    ("Equity/DD", "ctl:equity"), ("Trades today", "ctl:trades_today"),
    ("Skips", "ctl:skips"), ("Pause new entries", "ctl:pause"),
    ("Resume", "ctl:resume"), ("Kill switch", "ctl:kill"),
    ("Weekly report", "ctl:weekly"), ("Scan AUTO", "ctl:scan"),
    ("Account", "ctl:account"),
]


# -- MT5 account picker (2026-12-28) -------------------------------------
# Exact server labels mirrored from the app catalog
# (Mt5ServerCatalog.kt, origin/isolated-mask-broker c2b49d0) for the
# four app brokers. Telegram only PICKS broker/mode/server and hands
# off to the app via deep link: Login ID + password are entered ONLY
# in the app masked fields, never in Telegram. Honest status:
# Deriv demo tested, Exness demo tested (Exness-MT5Trial10), HFM and
# FBS enabled but not tested yet. FBS demo/live get the same app
# sign-in button/deep link; if the terminal server list (servers.dat)
# lacks the exact FBS server, the app shows that exact masked error
# and nobody is signed in — never a fake success. Live is enabled in
# the app but unproven; typed CONFIRM REAL TRADE server lease still
# governs any live START/order.
ACCOUNT_BROKERS = [
    {"id": "DERIV", "label": "Deriv",
     "short": "demo tested ✓",
     "status": {"DEMO": "Demo tested ✓ (terminal sign-in proven)",
                "LIVE": "Live enabled, not yet proven"}},
    {"id": "EXNESS", "label": "Exness",
     "short": "demo tested ✓",
     "status": {"DEMO": "Demo tested ✓ (Exness-MT5Trial10 proven)",
                "LIVE": "Live enabled, not yet proven"}},
    {"id": "HFM", "label": "HFM",
     "short": "not tested yet",
     "status": {"DEMO": "Not tested yet (sign-in unproven)",
                "LIVE": "Not tested yet (live enabled, unproven)"}},
    {"id": "FBS", "label": "FBS",
     "short": "not tested yet",
     "status": {"DEMO": "Not tested yet (sign-in unproven)",
                "LIVE": "Not tested yet (live enabled, unproven)"}},
]
FBS_SERVER_NOTE = ("FBS sign-in is enabled in the app but not tested "
                   "yet. Use the exact server from your FBS account; "
                   "if the terminal server list (servers.dat) does "
                   "not contain it yet, the app will show that exact "
                   "error and you will not be signed in. Enter Login "
                   "ID + password ONLY in the app masked fields — "
                   "never in Telegram.")
ACCOUNT_SERVERS = {
    ("DERIV", "DEMO"): ["Deriv-Demo", "DerivBVI-Demo"],
    ("DERIV", "LIVE"): ["Deriv-Server", "Deriv-Server-02",
                        "DerivBVI-Server", "DerivBVI-Server-02",
                        "DerivBVI-Server-03"],
    ("EXNESS", "DEMO"): [
        "Exness-MT5Trial", "Exness-MT5Trial5", "Exness-MT5Trial9",
        "Exness-MT5Trial10", "Exness-MT5Trial11", "Exness-MT5Trial12",
        "ExnessBV-MT5Trial2", "ExnessBV-MT5Trial5",
        "ExnessSC-MT5Trial2", "ExnessSC-MT5Trial5",
        "ExnessUK-Demo", "ExnessCY-Demo"],
    ("EXNESS", "LIVE"): [
        "Exness-MT5Real3", "Exness-MT5Real7", "Exness-MT5Real8",
        "Exness-MT5Real10", "Exness-MT5Real11", "Exness-MT5Real12",
        "Exness-MT5Real14", "Exness-MT5Real15",
        "ExnessBV-MT5Real4", "ExnessBV-MT5Real7", "ExnessBV-MT5Real10",
        "ExnessBV-MT5Real11", "ExnessBV-MT5Real12", "ExnessBV-MT5Real14",
        "ExnessBV-MT5Real15",
        "ExnessSC-MT5Real4", "ExnessSC-MT5Real7", "ExnessSC-MT5Real9",
        "ExnessSC-MT5Real10", "ExnessSC-MT5Real11", "ExnessSC-MT5Real12",
        "ExnessSC-MT5Real14", "ExnessSC-MT5Real15",
        "ExnessMU-MT5Real2", "ExnessMU-MT5Real3", "ExnessMU-MT5Real4",
        "ExnessMU-MT5Real5", "ExnessMU-MT5Real10", "ExnessMU-MT5Real11",
        "ExnessMU-MT5Real12", "ExnessMU-MT5Real14", "ExnessMU-MT5Real15",
        "ExnessUK-LP_Real1", "ExnessCY-LP_Real1"],
    ("HFM", "DEMO"): ["HFMarketsGlobal-Demo", "HFMarketsGlobal-Demo3",
                      "HFMarketsGlobal-Demo4"],
    ("HFM", "LIVE"): [
        "HFMarketsGlobal-Live1", "HFMarketsGlobal-Live3",
        "HFMarketsGlobal-Live4", "HFMarketsGlobal-Live5",
        "HFMarketsGlobal-Live7", "HFMarketsGlobal-Live8",
        "HFMarketsGlobal-Live9", "HFMarketsGlobal-Live10",
        "HFMarketsGlobal-Live11", "HFMarketsGlobal-Live12",
        "HFMarketsGlobal-Live13", "HFMarketsGlobal-Live14",
        "HFMarketsGlobal-Live15", "HFMarketsGlobal-Live16",
        "HFMarketsGlobal-Live17", "HFMarketsGlobal-Live18",
        "HFMarketsGlobal-Live19", "HFMarketsGlobal-Live20",
        "HFMarkets-Live1", "HFMarketsSC-Live1", "HFMarketsSA-Live1"],
    ("FBS", "DEMO"): ["FBS-Demo", "FBSTradestone-Demo",
                      "FBSTradestone-Demo-01",
                      "FBSTradingSeychelles-Demo", "FBSOceania-Demo"],
    ("FBS", "LIVE"): ["FBS-Real", "FBSTradestone-Real",
                      "FBSTradestone-EU", "FBSTradingSeychelles-Real",
                      "FBSOceania-Real"],
}
ACCOUNT_PAGE_SIZE = 8


def account_broker(broker_id: str):
    bid = str(broker_id or "").strip().upper()
    return next((b for b in ACCOUNT_BROKERS if b["id"] == bid), None)


def account_servers(broker_id: str, mode: str) -> list:
    return list(ACCOUNT_SERVERS.get(
        (str(broker_id).upper(), str(mode).upper()), []))


def account_deep_link(broker_id: str, mode: str, server: str) -> str:
    """App sign-in handoff. Broker/mode/server only — never a login
    or password. Every picker broker (FBS demo/live included) gets
    the same deep link to the app secure sign-in form."""
    q = urllib.parse.urlencode(
        {"broker": str(broker_id).upper(), "mode": str(mode).upper(),
         "server": str(server)}, quote_via=urllib.parse.quote)
    return f"destinedfx://account?{q}"


def main_menu_keyboard() -> dict:
    rows, row = [], []
    for text, data in CONTROL_BUTTONS:
        row.append({"text": text, "callback_data": data})
        if len(row) == 3:
            rows.append(row); row = []
    if row:
        rows.append(row)
    return {"inline_keyboard": rows}


COMMANDS_TEXT = ("Buttons: Start bot = EA scan-only RUNNING (entries "
                 "paused, no orders) / Stop bot = EA STOPPED "
                 "(never flattens open positions)\n"
                 "/scan — AUTO scan 17 symbols (semi-auto Execute card)\n"
                 "/trade — start trade checklist\n"
                 "/skip — log a skipped setup\n"
                 "/open — view open trades\n"
                 "/close — close an open trade (confirm button)\n"
                 "/report — daily report\n"
                 "/cancel — cancel checklist midway\n"
                 "/account — selected vs terminal account (masked login) "
                 "+ Choose broker / account picker (Deriv/Exness/HFM/FBS "
                 "→ Demo/Live → exact server) + Check connection; "
                 "confirm before commands\n"
                 "/help — this command list\n"
                 "Never send a password in Telegram. The picker only "
                 "chooses broker/mode/server and opens the DestinedFX "
                 "app to sign in — enter Login ID + password ONLY in "
                 "the app masked fields. FBS is enabled but not "
                 "tested yet; the app shows the exact error if the "
                 "terminal cannot find the FBS server. After app "
                 "sign-in, tap Check "
                 "connection, then CONFIRM SELECTED ACCOUNT on MATCH.")
SKIP_REASONS = ["CONSOLIDATION", "NO_REVERSAL", "OUTSIDE_PLAN", "OTHER"]
PROMPTS = {
    "symbol": "Checklist started. Symbol?", "direction": "Direction?",
    "h1_bias": "H1 bias?", "structure": "Structure state?",
    "zone": "M15 zone type?", "tags": "Setup tags (tap all, then DONE):",
    "confirmation": "Reversal confirmation present?",
    "entry_tf": "Entry timeframe?",
    "prices": "Send entry, SL, TP as: entry sl tp  (e.g. 3636.50 3631.50 3656.50)",
    "management": "Management plan (default C)?",
}


def keyboard(step: str, selected=()) -> dict:
    rows = [[{"text": ("✓ " if o in selected else "") + o,
              "callback_data": f"{step}:{o}"}] for o in OPTIONS[step]]
    if step == "tags":
        rows.append([{"text": "DONE", "callback_data": "tags:DONE"}])
    rows.append([{"text": "Cancel", "callback_data": "cancel"}])
    return {"inline_keyboard": rows}


def mask_login(login) -> str:
    """Masked login for every Telegram/journal surface: *** + last 3.
    Raw login is never displayed, journalled or echoed by this bot."""
    digits = re.sub(r"\D", "", str(login or ""))
    return "***" + digits[-3:] if len(digits) >= 3 else "***???"

_CREDENTIAL_TEXT = re.compile(
    r"(?i)(^/(login|password|passwd|credentials?|signin|sign_in)\b"
    r"|\b(password|passwd|passcode|otp|2fa)\b"
    r"|\blogin\s*[:=]?\s*\d{4,}\b"
    r"|\b(server|account)\s*[:=]\s*\S+\s+\S*\d{4,})")

def looks_like_credentials(text: str) -> bool:
    return bool(_CREDENTIAL_TEXT.search(text or ""))

class Journal:
    def __init__(self, path, now_fn=None):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.now_fn = now_fn

    def append(self, kind: str, record: dict) -> dict:
        now = self.now_fn() if self.now_fn else datetime.now(ZoneInfo("Africa/Lagos"))
        rec = {"kind": kind, "ts_wat": now.astimezone(ZoneInfo("Africa/Lagos")).isoformat(), **record}
        with self.path.open("a") as f:
            f.write(json.dumps(rec) + "\n")
        return rec

    def read(self):
        if not self.path.exists():
            return []
        return [json.loads(x) for x in self.path.read_text().splitlines() if x.strip()]


@dataclass
class ChecklistSession:
    chat_id: str
    answers: dict = field(default_factory=dict)
    step_index: int = 0
    override_confirmed: bool = False
    done: bool = False
    blocked_reason: str = ""

    @property
    def step(self):
        return STEPS[min(self.step_index, len(STEPS) - 1)]


class ChecklistBot:
    """Transport-agnostic flow; Telegram adapter below feeds it updates."""

    def __init__(self, journal: Journal, spec_provider, executor,
                 virtual_balance: float = VIRTUAL_BALANCE, now_fn=None,
                 open_provider=None, state_provider=None, closer=None,
                 notify_chat_id=None, account_mode: str = "DEMO",
                 broker: str = "Deriv", server: str = "Deriv-Demo",
                 forward_start=FORWARD_START,
                 forward_virtual_balance: float = FORWARD_VIRTUAL_BALANCE,
                 ea_controller=None, ea_state_provider=None,
                 market_provider=None, account_provider=None,
                 selected_login_masked: str = ""):
        # Parity config: mode/broker/server/capital are the ONLY
        # demo-vs-live differences; every handler below is shared.
        self.account_mode = str(account_mode).upper()
        assert self.account_mode in ("DEMO", "LIVE")
        self.broker, self.server = broker, server
        # Account interface (2026-12-28): selected = config broker/mode/
        # server + masked login only. account_provider() -> terminal
        # account dict from Bridge state (login/server/mode/company +
        # connected); the live runner always wires it, so commands fail
        # closed until the terminal account MATCHES the selection and
        # Ezekiel taps CONFIRM SELECTED ACCOUNT. Telegram never logs
        # in, never switches accounts and never takes a password:
        # sign-in/select happens in the app (phone only), Telegram
        # only displays + confirms. Confirming never enables entries
        # or live orders (pre-start pause + live_enabled unchanged).
        self.account_provider = account_provider
        self.selected_login_masked = (selected_login_masked
                                      if str(selected_login_masked).startswith("***")
                                      else mask_login(selected_login_masked)
                                      if selected_login_masked else "")
        self._confirmed_account_key = ""
        self.journal = journal
        self.spec_provider = spec_provider      # symbol -> SymbolSpec (live)
        self.executor = executor                # (answers, risk) -> dict ack
        self.now_fn = now_fn or (lambda: datetime.now(ZoneInfo("Africa/Lagos")))
        if getattr(journal, "now_fn", None) is None:
            journal.now_fn = self.now_fn  # one clock for log + reports
        self.open_provider = open_provider      # () -> list[dict] live positions
        self.state_provider = state_provider    # () -> {open_positions, closed_deals}
        self.closer = closer                    # (ticket) -> dict ack
        # ea_controller(action) -> ack dict {outcome,state,message,...}
        # for START (scan-only) / STOP_NO_FLATTEN via Bridge->EA. When
        # wired (live runner always wires it), Start/Stop/Pause/Kill/
        # Resume change local state ONLY on the EA ack state; a failed
        # or missing ack leaves state unchanged and is reported exact.
        self.ea_controller = ea_controller
        self.ea_state_provider = ea_state_provider  # () -> EA state str
        self.notify_chat_id = str(notify_chat_id) if notify_chat_id else None
        # AUTO scanner: () -> {symbol: {m5,h1,h4,quote,spec}} from the
        # terminal feed. None = scanner unavailable, fail closed.
        self.market_provider = market_provider
        self.auto_cards: dict[str, dict] = {}
        if isinstance(forward_start, str):
            forward_start = datetime.fromisoformat(forward_start)
        self.forward_start = forward_start
        self.forward_start_virtual_balance = float(forward_virtual_balance)
        self.start_virtual_balance = virtual_balance
        # Virtual balance persists through the journal: start + realized
        # P/L of every journalled close (actual $ at virtual-sized lot).
        self.virtual_balance = virtual_balance + sum(
            float(r.get("pnl") or 0.0) for r in journal.read()
            if r.get("kind") in ("trade_closed", "partial_close")
            and r.get("source") not in ("auto", "htf_demo_test"))
        self.sessions: dict[str, ChecklistSession] = {}
        self.skip_sessions: dict[str, dict] = {}
        self.transcript: list[dict] = []
        # Pause/kill/running state persists in the journal (survives
        # restart, identical demo/live); last control_state record
        # wins. The runner process being up means the bot starts
        # RUNNING; entries are still gated by pause/kill and, before
        # the forward start check, the hard pre-start pause. Stop bot
        # sets running=False + paused=True; Start bot reverses that
        # (but never overrides the pre-start pause or the kill switch).
        self.paused = self.killed = False
        self.running = True
        for r in journal.read():
            if r.get("kind") == "account_selection" and r.get("supported"):
                # Picker selection (broker/mode/server only, never
                # credentials) becomes the selected account; a changed
                # selection clears any earlier confirmation + masked
                # login until the terminal MATCHes and is re-confirmed.
                broker = account_broker(r.get("broker_id") or r.get("broker"))
                mode = str(r.get("mode") or r.get("account_mode") or "").upper()
                server = str(r.get("server") or "")
                if broker and mode in ("DEMO", "LIVE") and server in \
                        account_servers(broker["id"], mode):
                    cur = account_broker(self.broker)
                    if not (cur and cur["id"] == broker["id"]
                            and mode == self.account_mode
                            and server == self.server):
                        self.selected_login_masked = ""
                        self._confirmed_account_key = ""
                    self.broker, self.account_mode, self.server = \
                        broker["label"], mode, server
            if r.get("kind") == "account_confirm":
                self._confirmed_account_key = str(r.get("account_key") or "")
                if str(r.get("login_masked") or "").startswith("***"):
                    self.selected_login_masked = str(r["login_masked"])
            if r.get("kind") == "control_state":
                self.paused = bool(r.get("paused"))
                self.killed = bool(r.get("killed"))
                if "running" in r:
                    self.running = bool(r.get("running"))

    @property
    def account_label(self) -> str:
        live = "🔴 LIVE" if self.account_mode == "LIVE" else "DEMO"
        masked = self.selected_login_masked or "***???"
        return f"{self.broker} {live} · {self.server} · login {masked}"

    def account_snapshot(self, raw=None) -> dict:
        """Selected (config) vs terminal (actual) account. Verdict:
        MATCH / MISMATCH / DISCONNECTED / UNVERIFIED. Masked login
        only; a raw login from the provider is masked here and never
        stored or shown."""
        selected = {"broker": self.broker, "mode": self.account_mode,
                    "server": self.server,
                    "login_masked": self.selected_login_masked or "***???"}
        if raw is None:
            if self.account_provider is None:
                return {"selected": selected, "terminal": None,
                        "verdict": "UNVERIFIED", "confirmed": False,
                        "detail": "no terminal account provider wired"}
            try:
                raw = self.account_provider() or {}
            except Exception as e:
                return {"selected": selected, "terminal": None,
                        "verdict": "UNVERIFIED", "confirmed": False,
                        "detail": f"terminal account check failed: {type(e).__name__}"}
        acct = raw.get("account") if isinstance(raw.get("account"), dict) else raw
        acct = acct or {}
        # Fail closed: a stale claim carrying login/server but no explicit
        # connected flag must never MATCH (2026-12-28 FBS audit).
        connected = bool(raw.get("connected", raw.get("terminal_connected", False))
                         and acct.get("login") and acct.get("server"))
        terminal = None
        if acct.get("login") or acct.get("server"):
            def _num(*keys):
                for src in (acct, raw):
                    for k in keys:
                        try:
                            if src.get(k) is not None:
                                return float(src[k])
                        except (TypeError, ValueError):
                            pass
                return None
            terminal = {
                "broker": str(acct.get("broker_brand") or acct.get("broker")
                              or acct.get("company") or "unknown"),
                "mode": str(acct.get("account_mode") or acct.get("mode") or "").upper(),
                "server": str(acct.get("server") or ""),
                "login_masked": mask_login(acct.get("login")),
                "balance": _num("balance"),
                "equity": _num("equity"),
                "currency": str(acct.get("currency")
                                or raw.get("currency") or "")}
        if not connected:
            return {"selected": selected, "terminal": terminal,
                    "verdict": "DISCONNECTED", "confirmed": False,
                    "detail": "terminal not connected to the selected account"}
        problems = []
        # Broker/company must agree too: mode+server+masked-login alone
        # would MATCH a different broker reusing a server name, and an
        # unknown company is unverified, never a MATCH.
        def _brand(v):
            return "".join(c for c in str(v or "").upper() if c.isalnum())
        sel_brand, term_brand = _brand(self.broker), _brand(terminal["broker"])
        if (not term_brand or term_brand == "UNKNOWN" or not sel_brand
                or (sel_brand not in term_brand and term_brand not in sel_brand)):
            problems.append(
                f"broker terminal {terminal['broker']} != selected {self.broker}")
        if terminal["mode"] != self.account_mode:
            problems.append(f"mode terminal {terminal['mode'] or '?'} != selected {self.account_mode}")
        if terminal["server"].lower() != str(self.server).lower():
            problems.append(f"server terminal {terminal['server']} != selected {self.server}")
        if (self.selected_login_masked
                and terminal["login_masked"] != self.selected_login_masked):
            problems.append(f"login terminal {terminal['login_masked']} != selected {self.selected_login_masked}")
        key = (f"{terminal['mode']}|{terminal['server'].lower()}"
               f"|{terminal['login_masked']}")
        verdict = "MISMATCH" if problems else "MATCH"
        return {"selected": selected, "terminal": terminal,
                "verdict": verdict, "account_key": key,
                "confirmed": verdict == "MATCH" and key == self._confirmed_account_key,
                "detail": "; ".join(problems)}

    def _account_lines(self, snap=None) -> str:
        snap = snap or self.account_snapshot()
        sel, term = snap["selected"], snap["terminal"]
        live = "🔴 LIVE" if sel["mode"] == "LIVE" else sel["mode"]
        lines = [f"Selected account: {sel['broker']} {live} · {sel['server']} "
                 f"· login {sel['login_masked']}"]
        if term:
            tlive = "🔴 LIVE" if term["mode"] == "LIVE" else (term["mode"] or "?")
            lines.append(f"Terminal account: {term['broker']} {tlive} · "
                         f"{term['server'] or '?'} · login {term['login_masked']}")
        else:
            lines.append("Terminal account: DISCONNECTED / unknown")
        state = ("CONFIRMED ✅" if snap["confirmed"] else
                 "MATCH — not yet confirmed" if snap["verdict"] == "MATCH"
                 else snap["verdict"])
        lines.append(f"Account check: {state}"
                     + (f" ({snap['detail']})" if snap.get("detail") else ""))
        return "\n".join(lines)

    def _account_gate(self, action: str):
        """Block message or None. Acting commands (start/resume/scan/
        trade/execute/close) require a confirmed MATCH when a terminal
        provider is wired (live runner always wires it). Safety
        actions (stop/pause/kill) are never gated. Read-only status/
        account/open/report stay available and show the verdict."""
        if self.account_provider is None:
            return None
        snap = self.account_snapshot()
        if snap["confirmed"]:
            return None
        if snap["verdict"] == "MATCH":
            why = "terminal matches the selected account but it is not confirmed yet"
        else:
            why = f"terminal account is {snap['verdict']}" + (f" ({snap['detail']})" if snap.get("detail") else "")
        return (f"⛔ {action} blocked — {why}. Nothing sent, nothing placed.\n"
                + self._account_lines(snap)
                + f"\nEntries: {self._entries_state()}. Tap Account → "
                  "Choose broker / account, sign in ONLY in the app, "
                  "then Check connection and CONFIRM SELECTED ACCOUNT "
                  "on MATCH. Stop/Pause/Kill stay available. Never "
                  "send a password in Telegram.")

    def ctl_account(self, chat_id, confirm=False):
        chat_id = str(chat_id)
        snap = self.account_snapshot()
        if confirm:
            if snap["verdict"] != "MATCH":
                return self._say(chat_id,
                                 "⛔ Cannot confirm — terminal does not match "
                                 "the selected account. Nothing changed.\n"
                                 + self._account_lines(snap)
                                 + f"\nEntries: {self._entries_state()}. "
                                   "Select/sign in in the app (phone only), "
                                   "then tap Account again. Never send a "
                                   "password in Telegram.",
                                 main_menu_keyboard())
            self._confirmed_account_key = snap["account_key"]
            self.selected_login_masked = snap["terminal"]["login_masked"]
            self.journal.append("account_confirm", {
                "chat_id": chat_id, "broker": self.broker,
                "account_mode": self.account_mode, "server": self.server,
                "login_masked": snap["terminal"]["login_masked"],
                "account_key": snap["account_key"]})
            snap = self.account_snapshot()
            return self._say(chat_id,
                             "✅ Selected account CONFIRMED.\n"
                             + self._account_lines(snap)
                             + f"\nEntries: {self._entries_state()} — "
                               "confirming does not enable entries or live "
                               "orders. Commands/alerts will show this account.",
                             main_menu_keyboard())
        text = ("Account — selected vs terminal\n" + self._account_lines(snap)
                + f"\nBot: {'RUNNING' if self.running else 'STOPPED'} · "
                  f"Entries: {self._entries_state()}\n"
                  "Telegram never takes a password. Choose broker / "
                  "account picks broker → Demo/Live → exact server, "
                  "then opens the DestinedFX app to sign in (Login ID "
                  "+ password ONLY in the app masked fields). After "
                  "app sign-in, tap Check connection, then CONFIRM "
                  "SELECTED ACCOUNT when it shows MATCH.")
        rows = [[{"text": "Choose broker / account",
                  "callback_data": "acct:brokers"}],
                [{"text": "Check connection",
                  "callback_data": "acct:check"}]]
        if snap["verdict"] == "MATCH" and not snap["confirmed"]:
            rows.append([{"text": "CONFIRM SELECTED ACCOUNT",
                          "callback_data": "ctl_confirm:account"}])
        rows += main_menu_keyboard()["inline_keyboard"]
        return self._say(chat_id, text, {"inline_keyboard": rows})

    # -- account picker: acct:* callbacks (all <=64 bytes) --------------
    def _acct_rows(self, snap=None, extra=()):
        rows = [list(r) for r in extra]
        snap = snap if snap is not None else self.account_snapshot()
        if snap["verdict"] == "MATCH" and not snap["confirmed"]:
            rows.append([{"text": "CONFIRM SELECTED ACCOUNT",
                          "callback_data": "ctl_confirm:account"}])
        rows.append([{"text": "Choose broker / account",
                      "callback_data": "acct:brokers"},
                     {"text": "Check connection",
                      "callback_data": "acct:check"}])
        rows += main_menu_keyboard()["inline_keyboard"]
        return {"inline_keyboard": rows}

    def acct_brokers(self, chat_id):
        lines = ["Choose broker / account — pick a broker:",
                 "Telegram never takes a password; sign-in is in the "
                 "DestinedFX app only."]
        rows = []
        for b in ACCOUNT_BROKERS:
            lines.append(f"• {b['label']} — {b['short']}")
            rows.append([{"text": f"{b['label']} — {b['short']}",
                          "callback_data": f"acct:broker:{b['id']}"}])
        rows.append([{"text": "⬅ Account", "callback_data": "ctl:account"}])
        return self._say(str(chat_id), "\n".join(lines),
                         {"inline_keyboard": rows})

    def acct_modes(self, chat_id, broker_id):
        b = account_broker(broker_id)
        if b is None:
            return self.acct_brokers(chat_id)
        text = (f"{b['label']} — Demo or Live?\n"
                f"Demo: {b['status']['DEMO']}\n"
                f"🔴 Live: {b['status']['LIVE']}")
        if b["id"] == "FBS":
            text += f"\n⚠️ {FBS_SERVER_NOTE}"
        rows = [[{"text": f"Demo — {b['status']['DEMO']}",
                  "callback_data": f"acct:mode:{b['id']}:DEMO"}],
                [{"text": f"🔴 Live — {b['status']['LIVE']}",
                  "callback_data": f"acct:mode:{b['id']}:LIVE"}],
                [{"text": "⬅ Brokers", "callback_data": "acct:brokers"}]]
        return self._say(str(chat_id), text, {"inline_keyboard": rows})

    def acct_servers(self, chat_id, broker_id, mode, page=0):
        b = account_broker(broker_id)
        mode = str(mode or "").upper()
        if b is None or mode not in ("DEMO", "LIVE"):
            return self.acct_brokers(chat_id)
        servers = account_servers(b["id"], mode)
        pages = max(1, -(-len(servers) // ACCOUNT_PAGE_SIZE))
        try:
            page = int(page)
        except (TypeError, ValueError):
            page = 0
        page = min(max(page, 0), pages - 1)
        chunk = servers[page * ACCOUNT_PAGE_SIZE:
                        (page + 1) * ACCOUNT_PAGE_SIZE]
        live = "🔴 LIVE" if mode == "LIVE" else "DEMO"
        text = (f"{b['label']} {live} — pick the exact MT5 server "
                f"(page {page + 1}/{pages}):\n"
                f"Status: {b['status'][mode]}")
        if b["id"] == "FBS":
            text += f"\n⚠️ {FBS_SERVER_NOTE}"
        if mode == "LIVE":
            text += ("\nLive is enabled but not yet proven. Typed "
                     "CONFIRM REAL TRADE lease still required before "
                     "any live START/order; picking here enables "
                     "nothing by itself.")
        rows = [[{"text": s,
                  "callback_data": "acct:server:%s:%s:%d" % (
                      b["id"], mode, page * ACCOUNT_PAGE_SIZE + i)}]
                for i, s in enumerate(chunk)]
        nav = []
        if page > 0:
            nav.append({"text": "⬅ Prev",
                        "callback_data": f"acct:servers:{b['id']}:{mode}:{page - 1}"})
        if page < pages - 1:
            nav.append({"text": "Next ➡",
                        "callback_data": f"acct:servers:{b['id']}:{mode}:{page + 1}"})
        if nav:
            rows.append(nav)
        rows.append([{"text": "⬅ Demo/Live",
                      "callback_data": f"acct:broker:{b['id']}"}])
        return self._say(str(chat_id), text, {"inline_keyboard": rows})

    def acct_pick_server(self, chat_id, broker_id, mode, index):
        chat_id = str(chat_id)
        b = account_broker(broker_id)
        mode = str(mode or "").upper()
        servers = account_servers(b["id"], mode) if b else []
        try:
            server = servers[int(index)]
        except (ValueError, IndexError):
            return self.acct_brokers(chat_id)
        # Every picker broker is sign-in enabled in the app (FBS
        # demo/live included); "supported" here only records that the
        # selection may be applied + deep-linked. Commands still stay
        # gated until the terminal MATCHes and the user confirms.
        supported = True
        # Selection journal: broker/mode/server ONLY — no login, no
        # password, nothing credential-shaped ever written here.
        self.journal.append("account_selection", {
            "chat_id": chat_id, "broker_id": b["id"], "broker": b["label"],
            "mode": mode, "server": server, "supported": supported})
        live = "🔴 LIVE" if mode == "LIVE" else "DEMO"
        head = (f"Broker: {b['label']}\nMode: {live}\nServer: {server}\n"
                f"Status: {b['status'][mode]}")
        cur = account_broker(self.broker)
        changed = not (cur and cur["id"] == b["id"]
                       and mode == self.account_mode
                       and server == self.server)
        self.broker, self.account_mode, self.server = b["label"], mode, server
        if changed:
            self.selected_login_masked = ""
            self._confirmed_account_key = ""
        link = account_deep_link(b["id"], mode, server)
        snap = self.account_snapshot()
        text = ("Selected account\n" + head
                + (f"\n⚠️ {FBS_SERVER_NOTE}" if b["id"] == "FBS"
                   else "\nBlocker: none known for sign-in")
                + ("\nLive enabled but not yet proven — typed CONFIRM "
                   "REAL TRADE lease still required before any live "
                   "START/order. Selecting here enables no live "
                   "trading." if mode == "LIVE" else "")
                + f"\nSign-in link: {link}\n"
                + "Enter your Login ID + password ONLY in the "
                  "DestinedFX app masked fields — never in Telegram.\n"
                + self._account_lines(snap)
                + f"\nEntries: {self._entries_state()}. Commands stay "
                  "gated until the terminal MATCHes this selection "
                  "and you tap CONFIRM SELECTED ACCOUNT. After app "
                  "sign-in, return here and tap Check connection.")
        extra = [[{"text": "Open DestinedFX app to sign in", "url": link}]]
        return self._say(chat_id, text, self._acct_rows(snap, extra))

    def acct_check(self, chat_id):
        """Check connection: re-read the terminal account fresh."""
        chat_id = str(chat_id)
        self._log_button(chat_id, "account_check_connection")
        snap = self.account_snapshot()
        term = snap["terminal"]
        lines = ["Check connection — fresh terminal read",
                 self._account_lines(snap)]
        if term:
            lines.append(f"Terminal login (masked): {term['login_masked']} "
                         f"· server: {term['server'] or '?'}")
            if term.get("balance") is not None:
                cur = f" {term['currency']}" if term.get("currency") else ""
                bal = f"Balance: {term['balance']:,.2f}{cur}"
                if term.get("equity") is not None:
                    bal += f" · Equity: {term['equity']:,.2f}{cur}"
                lines.append(bal)
            else:
                lines.append("Balance: not provided by terminal snapshot")
        verdict = ("CONFIRMED ✅ — commands may proceed (entries still "
                   "follow the pause/kill state below)."
                   if snap["confirmed"] else
                   "MATCH — tap CONFIRM SELECTED ACCOUNT to unlock "
                   "commands." if snap["verdict"] == "MATCH" else
                   f"{snap['verdict']} — commands stay gated. Sign in "
                   "to the selected account in the app, then Check "
                   "connection again. Stop/Pause/Kill stay available.")
        lines.append(f"Verdict: {verdict}")
        lines.append(f"Entries: {self._entries_state()} · Bot: "
                     f"{'RUNNING' if self.running else 'STOPPED'}")
        lines.append("Never send a password in Telegram; Login ID + "
                     "password go ONLY in the app masked fields.")
        return self._say(chat_id, "\n".join(lines), self._acct_rows(snap))

    def handle_account_picker(self, chat_id: str, data: str):
        parts = data.split(":")
        self._log_button(chat_id, "account_picker", picker=data[:48])
        if parts == ["acct", "brokers"]:
            return self.acct_brokers(chat_id)
        if parts == ["acct", "check"]:
            return self.acct_check(chat_id)
        if len(parts) == 3 and parts[1] == "broker":
            return self.acct_modes(chat_id, parts[2])
        if len(parts) == 4 and parts[1] == "mode":
            return self.acct_servers(chat_id, parts[2], parts[3], 0)
        if len(parts) == 5 and parts[1] == "servers":
            return self.acct_servers(chat_id, parts[2], parts[3], parts[4])
        if len(parts) == 5 and parts[1] == "server":
            return self.acct_pick_server(chat_id, parts[2], parts[3], parts[4])
        return self.acct_brokers(chat_id)

    def _pre_start(self) -> bool:
        return (self.forward_start is not None
                and self.now_fn() < self.forward_start)

    def _forward_closes(self):
        """Forward-sample closes only: auto source, at/after start epoch.
        Legacy/manual closes (no source, December) are excluded, which
        is the DD/equity reset at the 4 Jan start."""
        if self.forward_start is None:
            return []
        start = self.forward_start.astimezone(
            ZoneInfo("Africa/Lagos")).isoformat()
        return [r for r in self._effective(self.journal.read())
                if r.get("kind") in ("trade_closed", "partial_close")
                and r.get("source") == "auto"
                and str(r.get("ts_wat", "")) >= start]

    def forward_equity(self) -> float:
        return round(self.forward_start_virtual_balance + sum(
            float(r.get("pnl") or 0.0) for r in self._forward_closes()), 2)

    def _entries_state(self) -> str:
        if self.killed:
            return "KILLED"
        if self._pre_start():
            return ("PAUSED until "
                    + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                    + " start check")
        return "PAUSED" if self.paused else "ACTIVE"

    def _log_button(self, chat_id, action, **extra):
        """Every button action logged: timestamp (journal ts_wat) +
        account demo/live + broker/server."""
        return self.journal.append("button_action", {
            "chat_id": str(chat_id), "action": action,
            "account_mode": self.account_mode, "broker": self.broker,
            "server": self.server,
            "login_masked": self.selected_login_masked or "***???", **extra})

    def _set_control(self, chat_id, paused=None, killed=None, running=None,
                     reason=""):
        if paused is not None:
            self.paused = paused
        if killed is not None:
            self.killed = killed
        if running is not None:
            self.running = running
        self.journal.append("control_state", {
            "chat_id": str(chat_id), "paused": self.paused,
            "killed": self.killed, "running": self.running, "reason": reason,
            "account_mode": self.account_mode, "broker": self.broker,
            "server": self.server,
            "login_masked": self.selected_login_masked or "***???"})

    def _ea_control(self, chat_id, action):
        """Send one EA command via Bridge; journal the exact ack.
        Returns ack dict, or None when no controller is wired (unit
        tests only; the live runner always wires BridgeExecutor)."""
        if self.ea_controller is None:
            return None
        try:
            ack = self.ea_controller(action) or {}
        except Exception as e:
            ack = {"outcome": "FAILED", "state": "",
                   "message": f"{type(e).__name__}: {e}"[:240]}
        self.journal.append("ea_command", {
            "chat_id": str(chat_id), "action": action,
            "outcome": ack.get("outcome"), "ea_state": ack.get("state"),
            "message": ack.get("message"),
            "command_id": ack.get("command_id") or ack.get("id"),
            "request_id": ack.get("request_id"),
            "scan_only": ack.get("scan_only"),
            "open_positions": ack.get("open_positions"),
            "account_mode": self.account_mode, "broker": self.broker,
            "server": self.server,
            "login_masked": self.selected_login_masked or "***???"})
        return ack

    @staticmethod
    def _ack_ok(ack, want_state):
        return (ack is not None
                and str(ack.get("outcome") or "").upper() == "APPLIED"
                and str(ack.get("state") or "").upper() == want_state)

    def _entries_blocked(self):
        if self._pre_start():
            return ("Paused — forward demo starts "
                    + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                    + " after the start check. No trades will place "
                      "before then; Resume cannot override this.")
        if self.killed:
            return "Kill switch ACTIVE — new entries halted. Open positions keep server SL/TP."
        if self.paused:
            return "Paused — new entries halted. Open positions keep server SL/TP. Tap Resume to re-enable."
        return None

    # -- messaging helpers -------------------------------------------------
    def _say(self, chat_id, text, markup=None):
        msg = {"chat_id": chat_id, "text": text, "reply_markup": markup}
        self.transcript.append(msg)
        return msg

    def _prompt(self, s: ChecklistSession):
        step = s.step
        if step == "review":
            return self._review(s)
        return self._say(s.chat_id, PROMPTS[step],
                         None if step == "prices" else keyboard(step, s.answers.get("tags", ())))

    def start(self, chat_id: str):
        """Checklist start (/trade): first step is symbol buttons."""
        gate = self._account_gate("Trade checklist")
        if gate:
            return self._say(str(chat_id), gate, main_menu_keyboard())
        blocked = self._entries_blocked()
        if blocked:
            return self._say(str(chat_id),
                             f"Account: {self.account_label}\n" + blocked,
                             main_menu_keyboard())
        s = ChecklistSession(str(chat_id))
        self.sessions[s.chat_id] = s
        self.skip_sessions.pop(s.chat_id, None)
        return self._prompt(s)

    # -- distinct command handlers -----------------------------------------
    def cmd_start(self, chat_id: str):
        if self.forward_start is not None:
            virtual = (f"Forward virtual ${self.forward_equity():,.2f} "
                       f"(manual journal ${self.virtual_balance:.2f} separate)")
        else:
            virtual = f"Virtual ${self.virtual_balance:.2f}"
        return self._say(str(chat_id),
                         "✅ DestinedFX connected, Ezekiel. Whitelist active.\n"
                         + self._account_lines() + "\n"
                         f"Broker: {self.account_label} | {virtual} "
                         f"| Bot: {'RUNNING' if self.running else 'STOPPED'} "
                         f"| Entries: {self._entries_state()}\n\nCommands:\n" + COMMANDS_TEXT,
                         main_menu_keyboard())

    # -- control buttons (identical demo/live) ------------------------------
    def _today_recs(self):
        today = self.now_fn().astimezone(ZoneInfo("Africa/Lagos")).date().isoformat()
        return today, [r for r in self._effective(self.journal.read())
                       if str(r.get("ts_wat", "")).startswith(today)]

    def _dd_r(self):
        """Drawdown in R from closed-trade cumulative R peak. With a
        forward epoch configured this is the FORWARD DD: auto closes
        at/after start only, so it reads 0.00R before 4 Jan."""
        cum = peak = dd = 0.0
        recs = (self._forward_closes() if self.forward_start is not None
                else self._effective(self.journal.read()))
        for r in recs:
            if r.get("kind") in ("trade_closed", "partial_close"):
                # Forward DD is base-R ($6 full-size = 1R); manual
                # phase DD stays geometry-R.
                cum += (fwd.base_r_of(r) if self.forward_start is not None
                        else float(r.get("r_multiple") or 0))
                peak = max(peak, cum)
                dd = max(dd, peak - cum)
        return dd, peak - cum

    def ctl_status(self, chat_id):
        positions = []
        feed = "unknown (no provider)"
        if self.open_provider is not None:
            try:
                positions = self.open_provider() or []
                feed = "ok"
            except Exception as e:
                feed = f"FAIL {type(e).__name__}"
        today, todays = self._today_recs()
        ea_state = ""
        if self.ea_state_provider is not None:
            try:
                ea_state = str(self.ea_state_provider() or "")
            except Exception as e:
                ea_state = f"FAIL {type(e).__name__}"
        _, cur_dd = self._dd_r()
        if self.forward_start is not None:
            equity_line = (
                f"Forward virtual equity: ${self.forward_equity():,.2f} · "
                f"Forward DD: {cur_dd:.2f}R\n"
                f"Manual journal virtual: ${self.virtual_balance:.2f} "
                "(pre-forward phase, excluded from forward DD)")
        else:
            equity_line = (f"Virtual equity: ${self.virtual_balance:.2f} · "
                           f"DD: {cur_dd:.2f}R")
        return self._say(str(chat_id),
                         f"Status {today} WAT\n" + self._account_lines() + "\n"
                         f"Bot: {'RUNNING' if self.running else 'STOPPED'}"
                         + (f" · EA: {ea_state}" if ea_state else "")
                         + f" · Entries: {self._entries_state()} · Feed: {feed} · Open positions: {len(positions)}\n"
                         f"Trades today: {sum(1 for r in todays if r.get('kind') == 'trade')} · "
                         f"Skips today: {sum(1 for r in todays if r.get('kind') == 'skip')}\n"
                         + equity_line,
                         main_menu_keyboard())

    def ctl_equity(self, chat_id):
        max_dd, cur_dd = self._dd_r()
        if self.forward_start is not None:
            closed = self._forward_closes()
            total_r = sum(float(r.get("r_multiple") or 0) for r in closed)
            return self._say(str(chat_id),
                             f"Equity/DD — {self.account_label}\n"
                             f"Forward virtual equity: ${self.forward_equity():,.2f} "
                             f"(start ${self.forward_start_virtual_balance:,.2f}, "
                             f"epoch {self.forward_start.strftime('%Y-%m-%d %H:%M WAT')})\n"
                             f"Forward closed: {len(closed)} · Total {total_r:+.2f}R · "
                             f"Current DD {cur_dd:.2f}R · Max DD {max_dd:.2f}R\n"
                             f"Manual journal virtual: ${self.virtual_balance:.2f} "
                             "(pre-forward phase, excluded above)",
                             main_menu_keyboard())
        closed = [r for r in self._effective(self.journal.read())
                  if r.get("kind") in ("trade_closed", "partial_close")]
        total_r = sum(float(r.get("r_multiple") or 0) for r in closed)
        return self._say(str(chat_id),
                         f"Equity/DD — {self.account_label}\n"
                         f"Virtual equity: ${self.virtual_balance:.2f} "
                         f"(start ${self.start_virtual_balance:.2f})\n"
                         f"Closed: {len(closed)} · Total {total_r:+.2f}R · "
                         f"Current DD {cur_dd:.2f}R · Max DD {max_dd:.2f}R",
                         main_menu_keyboard())

    def ctl_trades_today(self, chat_id):
        today, todays = self._today_recs()
        filled = [r for r in todays if r.get("kind") == "trade"]
        closed = [r for r in todays if r.get("kind") in ("trade_closed", "partial_close")]
        lines = [f"Trades today {today} ({self.account_label}): "
                 f"filled {len(filled)} · closed {len(closed)} · "
                 f"rejected {sum(1 for r in todays if r.get('kind') == 'order_rejected')}"]
        for r in closed:
            lines.append(f"  closed {r.get('symbol')} {r.get('direction')} "
                         f"{float(r.get('r_multiple') or 0):+.2f}R "
                         f"${float(r.get('pnl') or 0):+.2f} ticket {r.get('ticket')}")
        return self._say(str(chat_id), "\n".join(lines), main_menu_keyboard())

    def ctl_skips(self, chat_id):
        today, todays = self._today_recs()
        skips = [r for r in todays if r.get("kind") in ("skip", "auto_skip")]
        lines = [f"Skips today {today}: {len(skips)}"]
        for r in skips:
            ans = r.get("answers") or {}
            lines.append(f"  {r.get('symbol') or ans.get('symbol') or '?'} — {r.get('reason')}")
        return self._say(str(chat_id), "\n".join(lines), main_menu_keyboard())

    def ctl_weekly(self, chat_id):
        from datetime import timedelta
        now = self.now_fn().astimezone(ZoneInfo("Africa/Lagos"))
        since = (now - timedelta(days=7)).date().isoformat()
        recs = [r for r in self._effective(self.journal.read())
                if str(r.get("ts_wat", ""))[:10] >= since]
        if self.forward_start is not None:
            # Forward weekly: auto sample only, from the start epoch.
            closed = [r for r in self._forward_closes()
                      if str(r.get("ts_wat", ""))[:10] >= since]
            filled = sum(1 for r in recs if r.get("kind") == "trade"
                         and r.get("source") == "auto")
        else:
            closed = [r for r in recs if r.get("kind") in ("trade_closed", "partial_close")]
            filled = sum(1 for r in recs if r.get("kind") == "trade")
        # Forward skip rate: forward-phase auto skips only (pre-start
        # dry-run excluded); manual phase counts manual skips.
        if self.forward_start is not None:
            skips = sum(1 for r in recs if r.get("kind") == "auto_skip"
                        and r.get("phase") == "forward")
        else:
            skips = sum(1 for r in recs if r.get("kind") == "skip")
        total_r = sum((fwd.base_r_of(r) if self.forward_start is not None
                       else float(r.get("r_multiple") or 0)) for r in closed)
        max_dd, cur_dd = self._dd_r()
        skip_rate = skips / (filled + skips) * 100 if (filled + skips) else 0.0
        return self._say(str(chat_id),
                         f"Weekly report since {since} ({self.account_label})\n"
                         f"Filled {filled} · Closed {len(closed)} · Skips {skips} "
                         f"(skip rate {skip_rate:.1f}%{' FLAG >30%' if skip_rate > 30 else ''})\n"
                         f"Total {total_r:+.2f}R · Virtual ${self.forward_equity() if self.forward_start is not None else self.virtual_balance:,.2f} · "
                         f"DD current {cur_dd:.2f}R / max {max_dd:.2f}R",
                         main_menu_keyboard())

    def handle_control(self, chat_id: str, data: str):
        """ctl:* buttons. Every action logged with timestamp + account
        mode. Pause/Kill require a confirmation tap."""
        chat_id = str(chat_id)
        action = data.split(":", 1)[1] if ":" in data else data
        confirm = data.startswith("ctl_confirm:")
        if confirm:
            action = data.split(":", 1)[1]
        # Start/Stop outcomes logged on the button_action record itself
        # (blocked starts carry the exact reason, not just the tap).
        log_extra = {}
        if action == "start_bot":
            if self._pre_start() and self.ea_controller is not None:
                log_extra = {"result": "scan_only_start",
                             "reason": "EA START scan-only; entries paused "
                                       "until start check"}
            elif self._pre_start():
                log_extra = {"result": "blocked",
                             "reason": "entries paused until start check; "
                                       "Start will enable after check"}
            elif self.killed:
                log_extra = {"result": "blocked",
                             "reason": "kill switch active; Resume review required"}
            elif self.running and not self.paused and self.ea_controller is None:
                log_extra = {"result": "already_running"}
            else:
                log_extra = {"result": "started"}
        elif action == "stop_bot":
            log_extra = {"result": "stopped" if confirm else
                         ("already_stopped" if not self.running and self.paused
                          else "confirm_requested")}
        self._log_button(chat_id, f"{action}_confirmed" if confirm else action,
                         **log_extra)
        if action == "account":
            return self.ctl_account(chat_id, confirm=confirm)
        if action == "status":
            return self.ctl_status(chat_id)
        if action == "positions":
            return self.cmd_open(chat_id)
        if action == "equity":
            return self.ctl_equity(chat_id)
        if action == "trades_today":
            return self.ctl_trades_today(chat_id)
        if action == "skips":
            return self.ctl_skips(chat_id)
        if action == "weekly":
            return self.ctl_weekly(chat_id)
        if action == "scan":
            return self.cmd_scan(chat_id)
        if action == "start_bot":
            gate = self._account_gate("Start bot")
            if gate:
                return self._say(chat_id, gate, main_menu_keyboard())
            # Start drives the EA directly via Bridge START (scan-only:
            # EA scans, Place() refuses every order) and local state
            # changes ONLY on the EA ack RUNNING. Entries stay paused
            # pre-start-check and scan-only after it until the locked
            # forward AUTO semi-auto Execute path is built/approved;
            # Start never enables autonomous EA entries and never
            # overrides the kill switch.
            if self.killed:
                return self._say(
                    chat_id,
                    f"Start blocked — kill switch ACTIVE on {self.account_label}. "
                    "Review, then tap Resume to clear the kill before starting. "
                    "Nothing enabled.",
                    main_menu_keyboard())
            if self.ea_controller is None:
                if self._pre_start():
                    return self._say(
                        chat_id,
                        "Start blocked — entries paused until start check; "
                        "Start will enable after check ("
                        + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                        + "). No entries enabled, nothing placed.",
                        main_menu_keyboard())
                if self.running and not self.paused:
                    return self._say(chat_id,
                                     f"Bot already running on {self.account_label}. "
                                     "Entries ACTIVE.",
                                     main_menu_keyboard())
                self._set_control(chat_id, paused=False, running=True,
                                  reason="button start bot")
                return self._say(chat_id,
                                 f"▶ Bot started on {self.account_label}. "
                                 "Entries ACTIVE. Open positions unchanged.",
                                 main_menu_keyboard())
            ack = self._ea_control(chat_id, "START")
            if not self._ack_ok(ack, "RUNNING"):
                return self._say(
                    chat_id,
                    f"Start FAILED on {self.account_label} — EA ack "
                    f"{ack.get('outcome') or 'none'}/{ack.get('state') or 'no state'}: "
                    f"{ack.get('message') or 'no ack from EA'}. "
                    "Bot state unchanged, nothing placed.",
                    main_menu_keyboard())
            self._set_control(chat_id, paused=True, running=True,
                              reason="button start bot EA RUNNING scan-only")
            paused_until = (
                " Entries PAUSED until "
                + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                + " start check." if self._pre_start() else
                " Entries PAUSED (scan-only until forward AUTO Execute "
                "is approved).")
            return self._say(
                chat_id,
                f"▶ Bot RUNNING on {self.account_label} — EA ack RUNNING "
                f"(command {ack.get('command_id') or ack.get('id')}), "
                "SCAN-ONLY: scanning, no orders will place."
                + paused_until + " Open positions unchanged.",
                main_menu_keyboard())
        if action == "stop_bot" and not confirm:
            if not self.running and self.paused and self.ea_controller is None:
                return self._say(chat_id,
                                 f"Bot already stopped on {self.account_label}. "
                                 "New entries halted; open positions keep "
                                 "server SL/TP.",
                                 main_menu_keyboard())
            return self._say(chat_id,
                             f"Confirm Stop bot on {self.account_label}? "
                             "Stops scanning/new entries; open positions keep server "
                             "SL/TP — Stop does not flatten positions.",
                             {"inline_keyboard": [
                                 [{"text": "CONFIRM STOP BOT",
                                   "callback_data": "ctl_confirm:stop_bot"}],
                                 [{"text": "Cancel", "callback_data": "ctl:status"}]]})
        if action == "stop_bot":
            ack = self._ea_control(chat_id, "STOP_NO_FLATTEN")
            if ack is not None and not self._ack_ok(ack, "STOPPED"):
                return self._say(
                    chat_id,
                    f"Stop FAILED on {self.account_label} — EA ack "
                    f"{ack.get('outcome') or 'none'}/{ack.get('state') or 'no state'}: "
                    f"{ack.get('message') or 'no ack from EA'}. "
                    "Bot state unchanged; open positions untouched.",
                    main_menu_keyboard())
            self._set_control(chat_id, paused=True, running=False,
                              reason="button stop bot EA STOPPED no-flatten")
            ack_text = (f" — EA ack STOPPED (command "
                        f"{ack.get('command_id') or ack.get('id')})"
                        if ack is not None else "")
            return self._say(chat_id,
                             f"⏹ Bot stopped on {self.account_label}{ack_text}. "
                             "New entries halted; open positions keep server "
                             "SL/TP (not flattened). Tap Start bot to restart scanning.",
                             main_menu_keyboard())
        if action in ("pause", "kill") and not confirm:
            label = "Pause new entries" if action == "pause" else "KILL SWITCH"
            return self._say(chat_id,
                             f"Confirm {label} on {self.account_label}? "
                             "Open positions keep server SL/TP; no flatten.",
                             {"inline_keyboard": [
                                 [{"text": f"CONFIRM {label.upper()}",
                                   "callback_data": f"ctl_confirm:{action}"}],
                                 [{"text": "Cancel", "callback_data": "ctl:status"}]]})
        if action == "pause":
            ack = self._ea_control(chat_id, "STOP_NO_FLATTEN")
            if ack is not None and not self._ack_ok(ack, "STOPPED"):
                return self._say(chat_id,
                                 f"Pause FAILED on {self.account_label} — EA ack "
                                 f"{ack.get('outcome') or 'none'}/{ack.get('state') or 'no state'}: "
                                 f"{ack.get('message') or 'no ack from EA'}. State unchanged.",
                                 main_menu_keyboard())
            self._set_control(chat_id, paused=True, running=False,
                              reason="button pause EA STOPPED no-flatten")
            return self._say(chat_id, f"Paused on {self.account_label}"
                                      + (" — EA ack STOPPED (no flatten)." if ack else ".")
                                      + " New entries halted; open positions keep server SL/TP.",
                             main_menu_keyboard())
        if action == "kill":
            ack = self._ea_control(chat_id, "STOP_NO_FLATTEN")
            if ack is not None and not self._ack_ok(ack, "STOPPED"):
                # Kill still halts locally even if EA ack fails: fail
                # closed on entries, report the EA failure exact.
                self._set_control(chat_id, paused=True, killed=True, running=False,
                                  reason="button kill switch EA ack FAILED")
                return self._say(chat_id,
                                 f"🛑 Kill switch ACTIVE on {self.account_label} (local halt), "
                                 f"but EA ack FAILED {ack.get('outcome') or 'none'}/"
                                 f"{ack.get('state') or 'no state'}: "
                                 f"{ack.get('message') or 'no ack from EA'}. "
                                 "Open positions keep server SL/TP. Resume requires your review tap.",
                                 main_menu_keyboard())
            self._set_control(chat_id, paused=True, killed=True, running=False,
                              reason="button kill switch EA STOPPED no-flatten")
            return self._say(chat_id, f"🛑 Kill switch ACTIVE on {self.account_label}"
                                      + (" — EA ack STOPPED (no flatten)." if ack else ".")
                                      + " New entries halted; open positions keep server SL/TP. "
                                      "Resume requires your review tap.",
                             main_menu_keyboard())
        if action == "resume":
            gate = self._account_gate("Resume")
            if gate:
                return self._say(chat_id, gate, main_menu_keyboard())
            if self.killed and not confirm:
                return self._say(chat_id,
                                 f"Kill switch is ACTIVE on {self.account_label}. "
                                 "Confirm you reviewed and resume entries?",
                                 {"inline_keyboard": [
                                     [{"text": "CONFIRM RESUME",
                                       "callback_data": "ctl_confirm:resume"}],
                                     [{"text": "Cancel", "callback_data": "ctl:status"}]]})
            ack = self._ea_control(chat_id, "START")
            if ack is not None and not self._ack_ok(ack, "RUNNING"):
                return self._say(chat_id,
                                 f"Resume FAILED on {self.account_label} — EA ack "
                                 f"{ack.get('outcome') or 'none'}/{ack.get('state') or 'no state'}: "
                                 f"{ack.get('message') or 'no ack from EA'}. State unchanged.",
                                 main_menu_keyboard())
            self._set_control(chat_id, paused=ack is not None,
                              killed=False, running=True,
                              reason="button resume EA RUNNING scan-only")
            if self._pre_start():
                return self._say(chat_id,
                                 f"Pause/kill cleared on {self.account_label}"
                                 + (" — EA ack RUNNING, SCAN-ONLY." if ack else ",")
                                 + " but entries remain PAUSED until "
                                 + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                                 + " start check. No trades will place before then.",
                                 main_menu_keyboard())
            if ack is not None:
                return self._say(chat_id,
                                 f"Resumed on {self.account_label} — EA ack RUNNING, "
                                 "SCAN-ONLY. Entries PAUSED until forward AUTO "
                                 "Execute is approved; no orders will place.",
                                 main_menu_keyboard())
            return self._say(chat_id, f"Resumed on {self.account_label}. Entries active.",
                             main_menu_keyboard())
        return self._say(chat_id, f"Unknown button {data}.", main_menu_keyboard())

    # -- forward AUTO scanner + semi-auto Execute card -------------------
    def _phase(self):
        return "pre_start_dry_run" if self._pre_start() else "forward"

    def _throttle(self):
        """(state, dd_base_r) from closed forward auto trades +
        persisted throttle state (hysteresis survives restarts).
        State change is journalled; HALTED also trips the kill."""
        prev = "FULL"
        for r in self.journal.read():
            if r.get("kind") == "throttle_state":
                prev = r.get("state") or prev
        dd, _ = fwd.dd_base_r(self._forward_closes())
        state = fwd.throttle_state(prev, dd)
        if state != prev:
            self.journal.append("throttle_state", {
                "state": state, "prev": prev, "dd_base_r": round(dd, 4),
                "account_mode": self.account_mode})
            if state == "HALTED" and not self.killed:
                self._set_control("system", paused=True, killed=True,
                                  running=False,
                                  reason="DD >=10 base-R HALTED = forward FAIL")
        return state, dd

    def _daily_auto_pnl(self):
        today = self.now_fn().astimezone(
            ZoneInfo("Africa/Lagos")).date().isoformat()
        return sum(float(r.get("pnl") or 0) for r in self._forward_closes()
                   if str(r.get("ts_wat", "")).startswith(today))

    def _skip_record(self, v, phase):
        s = v.setup
        return {"source": "auto", "phase": phase, "symbol": v.symbol,
                "direction": s.direction if s else None,
                "reason": v.reason, "detail": v.detail,
                "entry": s.entry if s else None, "sl": s.sl if s else None,
                "tp": s.tp if s else None,
                "planned_r": s.planned_r if s else None,
                "cost_r": s.cost_r if s else None,
                "score": s.score if s else None,
                "grade": s.grade if s else None,
                "throttle": getattr(self, "_scan_throttle", None),
                "budget": s.budget if s else None,
                "min_lot_risk": s.min_lot_risk if s else None,
                "levels": s.levels() if s else None,
                "log_only": (s.log_only if s else getattr(v, "log_only", {})),
                "account_mode": self.account_mode}

    def cmd_scan(self, chat_id: str):
        chat_id = str(chat_id)
        self._log_button(chat_id, "scan")
        gate = self._account_gate("AUTO scan")
        if gate:
            return self._say(chat_id, gate, main_menu_keyboard())
        if self.market_provider is None:
            return self._say(chat_id, "AUTO scanner unavailable: no terminal "
                             "market feed wired. Fail closed, nothing placed.",
                             main_menu_keyboard())
        try:
            market = self.market_provider() or {}
        except Exception as e:
            return self._say(chat_id, f"AUTO scan failed: {type(e).__name__}. "
                             "Fail closed, nothing placed.", main_menu_keyboard())
        positions = []
        if self.open_provider is not None:
            try:
                positions = self.open_provider() or []
            except Exception as e:
                return self._say(chat_id, f"AUTO scan blocked: positions "
                                 f"unavailable ({type(e).__name__}). Fail closed.",
                                 main_menu_keyboard())
        throttle, dd = self._throttle()
        self._scan_throttle = throttle
        now_ts = self.now_fn().timestamp()
        result = fwd.scan(market, positions, throttle,
                          self._daily_auto_pnl(), now_ts)
        phase = self._phase()
        for v in result["skips"]:
            self.journal.append("auto_skip", self._skip_record(v, phase))
        self.journal.append("auto_scan", {
            "source": "auto", "phase": phase, "throttle": throttle,
            "dd_base_r": round(dd, 4), "budget": result["budget"],
            "account_mode": self.account_mode, "broker": self.broker,
            "server": self.server,
            "verdicts": [{"symbol": v.symbol, "status": v.status,
                          "reason": v.reason, "detail": v.detail,
                          "score": v.score,
                          "log_only": v.log_only}
                         for v in result["verdicts"]],
            "setups": [s.as_dict() for s in result["setups"]]})
        head = (f"AUTO scan {self.account_label} · throttle {throttle} "
                f"(DD {dd:.2f} base-R, budget ${result['budget']:.2f})"
                + ("\nPRE-START dry-run — Execute blocked until "
                   + self.forward_start.strftime("%Y-%m-%d %H:%M WAT")
                   + " start check. Scans/skips tagged pre-start, excluded "
                     "from forward sample." if phase != "forward" else ""))
        if not result["setups"]:
            blockers = {}
            for v in result["verdicts"]:
                key = v.reason or v.detail.split(" ")[0] or v.status
                blockers[key] = blockers.get(key, 0) + 1
            top = ", ".join(f"{k} x{n}" for k, n in
                            sorted(blockers.items(), key=lambda x: -x[1])[:5])
            stale = [v.symbol for v in result["verdicts"] if v.status == "stale"]
            return self._say(chat_id, head + "\nNo setup meets the locked gates "
                             f"(17 symbols scanned). Blockers: {top}."
                             + (f"\nStale/no-data (fail closed): {', '.join(stale)}"
                                if stale else "")
                             + "\nNo forced trade. Scan logged.",
                             main_menu_keyboard())
        lines = [head, "Ranked setups (score /40 log-only, not a filter):"]
        for n, s in enumerate(result["setups"][:5], 1):
            lines.append(f"{n}. {s.symbol} {s.direction} score {s.score:.1f}/40 "
                         f"grade {s.grade} · entry {s.entry:.5g} SL {s.sl:.5g} "
                         f"TP {s.tp:.5g} · {s.planned_r:.2f}R blended · "
                         f"lot {s.lot} risk ${s.dollar_risk:.2f} · "
                         f"cost_R {s.cost_r:.3f}")
        best = result["setups"][0]
        card_id = uuid.uuid4().hex[:12]
        self.auto_cards[card_id] = {
            "setup": best, "created_ts": now_ts, "throttle": throttle,
            "phase": phase, "chat_id": chat_id}
        lines.append(f"\nCard: {best.symbol} {best.direction} — {best.reason}. "
                     f"Management C (+2R close 50% + breakeven"
                     + (", PARTIAL_SKIPPED_MINLOT: breakeven only at min lot"
                        if best.partial_fallback else "") + ").\n"
                     + f"Levels: entry {best.entry:.5g} · invalidation/SL "
                       f"{best.sl:.5g} · exit/TP2 {best.tp:.5g} · +2R partial "
                       f"{best.levels()['partial_trigger_2r']:.5g} then BE "
                       f"{best.entry:.5g}\n"
                     + fwd.log_only_text(best.log_only))
        return self._say(chat_id, "\n".join(lines), {"inline_keyboard": [[
            {"text": "✅ Execute", "callback_data": f"auto_exec:{card_id}"},
            {"text": "⏭ Skip", "callback_data": f"auto_skip:{card_id}"},
            {"text": "🔍 Details", "callback_data": f"auto_details:{card_id}"}]]})

    def _auto_card(self, chat_id, card_id):
        card = self.auto_cards.get(card_id)
        if card is None:
            return None, self._say(chat_id, "Card expired/unknown — /scan again. "
                                   "Nothing placed.", main_menu_keyboard())
        return card, None

    def auto_details(self, chat_id, card_id):
        card, err = self._auto_card(chat_id, card_id)
        if err:
            return err
        s = card["setup"]
        return self._say(chat_id,
                         f"{s.symbol} {s.direction} · {s.regime}\n"
                         f"Score {s.score:.1f}/40 grade {s.grade} (log-only, "
                         f"not a filter): HTF {s.components['htf']:.1f}/20 · "
                         f"structure {s.components['structure']:.1f}/20\n"
                         f"Entry (POI) {s.entry:.5g} · invalidation/SL {s.sl:.5g} "
                         f"· exit/TP2 {s.tp:.5g} · +2R partial "
                         f"{s.levels()['partial_trigger_2r']:.5g} then BE "
                         f"{s.entry:.5g} · blended {s.planned_r:.2f}R\n"
                         f"Lot {s.lot} · risk ${s.dollar_risk:.2f} of "
                         f"${s.budget:.2f} budget (undershoot ${s.undershoot:.2f}, "
                         f"never over) · min-lot risk ${s.min_lot_risk:.2f}\n"
                         f"Spread {s.spread:.5g} · cost_R {s.cost_r:.3f} "
                         f"(gate <=0.10) · throttle {card['throttle']}\n"
                         f"{s.reason}. Management C"
                         + (" — PARTIAL_SKIPPED_MINLOT fallback (BE only)"
                            if s.partial_fallback else "")
                         + f"\n{fwd.log_only_text(s.log_only)}"
                         + f"\nAccount: {self.account_label} · phase {card['phase']}",
                         {"inline_keyboard": [[
                             {"text": "✅ Execute",
                              "callback_data": f"auto_exec:{card_id}"},
                             {"text": "⏭ Skip",
                              "callback_data": f"auto_skip:{card_id}"}]]})

    def auto_skip_card(self, chat_id, card_id):
        card, err = self._auto_card(chat_id, card_id)
        if err:
            return err
        self.auto_cards.pop(card_id, None)
        self._scan_throttle = card["throttle"]
        from types import SimpleNamespace
        v = SimpleNamespace(symbol=card["setup"].symbol, setup=card["setup"],
                            reason="manual-skip", detail="Ezekiel Skip tap")
        self.journal.append("auto_skip", self._skip_record(v, self._phase()))
        return self._say(chat_id, f"Skip logged: {card['setup'].symbol} "
                         f"{card['setup'].direction} (manual-skip, counts in "
                         "skip rate). Nothing placed.", main_menu_keyboard())

    def auto_execute(self, chat_id, card_id):
        chat_id = str(chat_id)
        card, err = self._auto_card(chat_id, card_id)
        if err:
            return err
        s = card["setup"]
        self._log_button(chat_id, "auto_execute", symbol=s.symbol)
        gate = self._account_gate("AUTO Execute")
        if gate:
            self.journal.append("auto_execute_blocked", {
                "source": "auto", "phase": self._phase(), "symbol": s.symbol,
                "direction": s.direction, "reason": "account not confirmed",
                "account_mode": self.account_mode,
                "login_masked": self.selected_login_masked or "***???"})
            return self._say(chat_id, gate + " Execute NOT placed.",
                             main_menu_keyboard())
        blocked = self._entries_blocked()
        if blocked:  # pre-start / paused / killed: hard block, logged
            self.journal.append("auto_execute_blocked", {
                "source": "auto", "phase": self._phase(), "symbol": s.symbol,
                "direction": s.direction, "reason": blocked,
                "account_mode": self.account_mode})
            return self._say(chat_id, blocked + " Execute NOT placed. "
                             "Blocked attempt logged.", main_menu_keyboard())
        now_ts = self.now_fn().timestamp()
        if now_ts - card["created_ts"] > fwd.CARD_TTL_S:
            self.auto_cards.pop(card_id, None)
            return self._say(chat_id, "Card stale (>10min) — /scan again. "
                             "Nothing placed.", main_menu_keyboard())
        # Revalidate on fresh terminal data before any order.
        try:
            market = self.market_provider() or {}
            positions = self.open_provider() or [] if self.open_provider else []
        except Exception as e:
            return self._say(chat_id, f"Execute blocked: feed check failed "
                             f"({type(e).__name__}). Fail closed, nothing placed.")
        throttle, dd = self._throttle()
        self._scan_throttle = throttle
        result = fwd.scan(market, positions, throttle,
                          self._daily_auto_pnl(), now_ts)
        fresh = next((x for x in result["setups"]
                      if x.symbol == s.symbol and x.direction == s.direction),
                     None)
        if fresh is None:
            self.auto_cards.pop(card_id, None)
            v = next((x for x in result["verdicts"] if x.symbol == s.symbol),
                     None)
            if v is not None and v.status == "skip":
                self.journal.append("auto_skip",
                                    self._skip_record(v, self._phase()))
            return self._say(chat_id, f"Execute blocked: {s.symbol} setup no "
                             "longer passes locked gates on fresh data"
                             + (f" ({v.reason or v.detail})" if v else "")
                             + ". Nothing placed. /scan again.",
                             main_menu_keyboard())
        s = fresh
        self.auto_cards.pop(card_id, None)
        from types import SimpleNamespace
        answers = {"symbol": s.symbol, "direction": s.direction,
                   "entry": s.entry, "sl": s.sl, "tp": s.tp,
                   "management": "C_PARTIAL_BE_2R"}
        ack = self.executor(answers, SimpleNamespace(lot=s.lot))
        outcome = str((ack or {}).get("outcome") or "").upper()
        filled = (ack or {}).get("filled")
        if filled is None:
            filled = outcome == "APPLIED"
        if not filled:
            reason = (ack or {}).get("message") or outcome or "no fill verified"
            self.journal.append("order_rejected", {
                "source": "auto", "chat_id": chat_id, "answers": answers,
                "lot": s.lot, "planned_r": s.planned_r, "cost_r": s.cost_r,
                "score": s.score, "throttle": throttle, "ack": ack})
            # Kill switch: 3 consecutive auto rejections halt (spec §4).
            trailing = 0
            for r in reversed(self._effective(self.journal.read())):
                if r.get("kind") == "order_rejected" and r.get("source") == "auto":
                    trailing += 1
                elif r.get("kind") == "trade" and r.get("source") == "auto":
                    break
            halt = ""
            if trailing >= 3:
                self._set_control(chat_id, paused=True, killed=True,
                                  running=False,
                                  reason="3 consecutive auto rejections")
                halt = " KILL SWITCH tripped: 3 consecutive rejections — review required."
            return self._say(chat_id, f"AUTO order REJECTED — no position "
                             f"opened. {reason} Rejection journalled.{halt}")
        rec = self.journal.append("trade", {
            "source": "auto", "chat_id": chat_id, "answers": answers,
            "lot": s.lot, "dollar_risk": s.dollar_risk,
            "budget": s.budget, "undershoot": s.undershoot,
            "size_factor": fwd.SIZE_FACTOR[throttle], "throttle": throttle,
            "planned_r": s.planned_r, "cost_r": s.cost_r, "score": s.score,
            "grade": s.grade, "components": s.components,
            "management": {"plan": "C_PARTIAL_BE_2R", "armed": True,
                           "trigger_r": 2.0, "partial_percent": 50,
                           "sl_to_breakeven": True,
                           "partial_fallback": ("PARTIAL_SKIPPED_MINLOT"
                                                if s.partial_fallback else None)},
            "original_sl": s.sl, "levels": s.levels(),
            "log_only": s.log_only,
            "fill_price": ((ack or {}).get("position") or {}).get("open_price"),
            "ack": ack})
        pos = (ack or {}).get("position") or {}
        return self._say(chat_id,
                         f"AUTO order FILLED on {self.account_label} ticket "
                         f"{pos.get('ticket') or pos.get('position_id')} "
                         f"{s.symbol} {s.direction} {s.lot} @ "
                         f"{pos.get('open_price')} SL {pos.get('stop_loss')} "
                         f"TP {pos.get('take_profit')}. Risk ${s.dollar_risk:.2f} "
                         f"({throttle}), management C armed. Journalled source=auto.")

    # -- HTF Demo test (separate ledger, Demo only, +1R) -----------------
    def _htf_closes(self):
        return [r for r in self._effective(self.journal.read())
                if r.get("kind") in ("trade_closed", "partial_close")
                and r.get("source") == fwd.HTF_SOURCE]

    def htf_equity(self) -> float:
        return round(fwd.HTF_VIRTUAL_BALANCE + sum(
            float(r.get("pnl") or 0.0) for r in self._htf_closes()), 2)

    def _htf_throttle(self):
        prev = "FULL"
        for r in self.journal.read():
            if r.get("kind") == "htf_throttle_state":
                prev = r.get("state") or prev
        dd, max_dd = fwd.dd_base_r(self._htf_closes())
        state = fwd.throttle_state(prev, dd)
        if state != prev:
            self.journal.append("htf_throttle_state", {
                "source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
                "state": state, "prev": prev, "dd_base_r": round(dd, 4),
                "account_mode": self.account_mode})
        return state, dd, max_dd

    def _htf_daily_pnl(self):
        today = self.now_fn().astimezone(
            ZoneInfo("Africa/Lagos")).date().isoformat()
        return sum(float(r.get("pnl") or 0) for r in self._htf_closes()
                   if str(r.get("ts_wat", "")).startswith(today))

    def _htf_skip_record(self, v, throttle):
        s = v.setup
        return {"source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
                "symbol": v.symbol,
                "direction": s.direction if s else None,
                "reason": v.reason, "detail": v.detail,
                "entry": s.entry if s else None, "sl": s.sl if s else None,
                "tp": s.tp if s else None,
                "planned_r": s.planned_r if s else None,
                "cost_r": s.cost_r if s else None,
                "score": s.score if s else None,
                "grade": s.grade if s else None,
                "throttle": throttle,
                "budget": s.budget if s else None,
                "min_lot_risk": s.min_lot_risk if s else None,
                "partial_fallback": ("PARTIAL_SKIPPED_MINLOT"
                                     if s and s.partial_fallback else None),
                "levels": s.levels(fwd.HTF_PHASE) if s else None,
                "log_only": (s.log_only if s else getattr(v, "log_only", {})),
                "account_mode": self.account_mode}

    def cmd_htf(self, chat_id: str):
        """HTF Demo test scan; auto-executes the single best valid
        setup (Ezekiel authorized live Demo test 2026-12-29, no tap
        required for this labelled test). DEMO ONLY. Forward pause/
        epoch/ledger untouched; EA stays STOPPED scan-only so the
        autonomous Tier brain cannot place entries — only this
        labelled manual-journal route (bridge+EA HTF exception)."""
        chat_id = str(chat_id)
        self._log_button(chat_id, "htf_scan")
        if self.account_mode != "DEMO":
            self.journal.append("htf_blocked", {
                "source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
                "reason": "LIVE hard-refused: HTF Demo test is Demo only",
                "account_mode": self.account_mode})
            return self._say(chat_id, "⛔ HTF Demo test is DEMO ONLY — "
                             "LIVE refused, nothing placed.",
                             main_menu_keyboard())
        if self.killed:
            return self._say(chat_id, "Kill switch ACTIVE — HTF test "
                             "entries halted. Nothing placed.",
                             main_menu_keyboard())
        gate = self._account_gate("HTF Demo scan")
        if gate:
            return self._say(chat_id, gate, main_menu_keyboard())
        if self.market_provider is None:
            return self._say(chat_id, "HTF scanner unavailable: no "
                             "terminal market feed. Fail closed.",
                             main_menu_keyboard())
        self.poll_closes()
        try:
            market = self.market_provider() or {}
            positions = self.open_provider() or [] if self.open_provider else []
        except Exception as e:
            return self._say(chat_id, f"HTF scan failed: "
                             f"{type(e).__name__}. Fail closed, "
                             "nothing placed.", main_menu_keyboard())
        throttle, dd, max_dd = self._htf_throttle()
        daily = self._htf_daily_pnl()
        now_ts = self.now_fn().timestamp()
        result = fwd.scan(market, positions, throttle, daily, now_ts,
                          full_budget=fwd.HTF_FULL_BUDGET,
                          daily_lockout_usd=fwd.HTF_DAILY_LOCKOUT_USD)
        for v in result["skips"]:
            self.journal.append("htf_skip",
                                self._htf_skip_record(v, throttle))
        self.journal.append("htf_scan", {
            "source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
            "throttle": throttle, "dd_base_r": round(dd, 4),
            "max_dd_base_r": round(max_dd, 4),
            "budget": result["budget"], "daily_pnl": round(daily, 2),
            "daily_cap": -fwd.HTF_DAILY_LOCKOUT_USD,
            "virtual_balance": fwd.HTF_VIRTUAL_BALANCE,
            "virtual_equity": self.htf_equity(),
            "account_mode": self.account_mode, "broker": self.broker,
            "server": self.server,
            "verdicts": [{"symbol": v.symbol, "status": v.status,
                          "reason": v.reason, "detail": v.detail,
                          "score": v.score,
                          "log_only": v.log_only}
                         for v in result["verdicts"]],
            "setups": [{**s.as_dict(),
                        "levels": s.levels(fwd.HTF_PHASE)}
                       for s in result["setups"]]})
        head = (f"HTF Demo test {self.account_label} · virtual "
                f"${self.htf_equity():,.2f} of $2,400 · throttle "
                f"{throttle} (DD {dd:.2f} base-R, budget "
                f"${result['budget']:.2f}) · daily P/L ${daily:+.2f} "
                f"(cap -$9) · +1R partial 50% + BE, no Plan C")
        if not result["setups"]:
            lines = [head, "No setup meets HTF gates (17 scanned). "
                     "No forced trade. Scan logged source=htf_demo_test."]
            for v in result["verdicts"]:
                lines.append(f"{v.symbol}: {v.status} "
                             f"{v.reason} {v.detail}".strip())
            return self._say(chat_id, "\n".join(lines),
                             main_menu_keyboard())
        s = result["setups"][0]
        # Revalidate on fresh terminal data before any order.
        try:
            market2 = self.market_provider() or {}
            positions2 = (self.open_provider() or []
                          if self.open_provider else [])
        except Exception as e:
            return self._say(chat_id, head + f"\nExecute blocked: feed "
                             f"check failed ({type(e).__name__}). "
                             "Nothing placed.", main_menu_keyboard())
        throttle2, dd2, _ = self._htf_throttle()
        result2 = fwd.scan(market2, positions2, throttle2,
                           self._htf_daily_pnl(),
                           self.now_fn().timestamp(),
                           full_budget=fwd.HTF_FULL_BUDGET,
                           daily_lockout_usd=fwd.HTF_DAILY_LOCKOUT_USD)
        fresh = next((x for x in result2["setups"]
                      if x.symbol == s.symbol
                      and x.direction == s.direction), None)
        if fresh is None:
            v = next((x for x in result2["verdicts"]
                      if x.symbol == s.symbol), None)
            if v is not None and v.status == "skip":
                self.journal.append("htf_skip",
                                    self._htf_skip_record(v, throttle2))
            return self._say(chat_id, head + f"\nExecute blocked: "
                             f"{s.symbol} no longer passes HTF gates "
                             f"on fresh data"
                             + (f" ({v.reason or v.detail})" if v else "")
                             + ". Nothing placed.", main_menu_keyboard())
        s, throttle = fresh, throttle2
        if s.dollar_risk > s.budget + 1e-9 or s.budget > 6.0 + 1e-9:
            return self._say(chat_id, head + "\nExecute blocked: risk "
                             f"${s.dollar_risk:.2f} over budget "
                             f"${s.budget:.2f}. Nothing placed.",
                             main_menu_keyboard())
        from types import SimpleNamespace
        answers = {"symbol": s.symbol, "direction": s.direction,
                   "entry": s.entry, "sl": s.sl, "tp": s.tp,
                   "management": fwd.HTF_PLAN, "htf_demo_test": True}
        ack = self.executor(answers, SimpleNamespace(lot=s.lot))
        outcome = str((ack or {}).get("outcome") or "").upper()
        filled = (ack or {}).get("filled")
        if filled is None:
            filled = outcome == "APPLIED"
        if not filled:
            reason = (ack or {}).get("message") or outcome or "no fill"
            self.journal.append("order_rejected", {
                "source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
                "chat_id": chat_id, "answers": answers, "lot": s.lot,
                "planned_r": s.planned_r, "cost_r": s.cost_r,
                "score": s.score, "throttle": throttle, "ack": ack,
                "account_mode": self.account_mode})
            return self._say(chat_id, head + f"\nHTF order REJECTED — "
                             f"no position. {reason} Journalled.",
                             main_menu_keyboard())
        rec = self.journal.append("trade", {
            "source": fwd.HTF_SOURCE, "phase": fwd.HTF_PHASE,
            "chat_id": chat_id, "answers": answers, "lot": s.lot,
            "dollar_risk": s.dollar_risk, "budget": s.budget,
            "undershoot": s.undershoot,
            "size_factor": fwd.SIZE_FACTOR[throttle],
            "throttle": throttle, "planned_r": s.planned_r,
            "cost_r": s.cost_r, "score": s.score, "grade": s.grade,
            "components": s.components,
            "management": {"plan": fwd.HTF_PLAN, "armed": True,
                           "trigger_r": 1.0, "partial_percent": 50,
                           "sl_to_breakeven": True,
                           "partial_fallback": (
                               "PARTIAL_SKIPPED_MINLOT"
                               if s.partial_fallback else None)},
            "original_sl": s.sl, "levels": s.levels(fwd.HTF_PHASE),
            "log_only": s.log_only,
            "fill_price": ((ack or {}).get("position") or {}).get(
                "open_price"),
            "ack": ack, "account_mode": self.account_mode})
        pos = (ack or {}).get("position") or {}
        return self._say(chat_id, head +
                         f"\nHTF DEMO FILLED ticket "
                         f"{pos.get('ticket') or pos.get('position_id')} "
                         f"{s.symbol} {s.direction} {s.lot} @ "
                         f"{pos.get('open_price')} SL "
                         f"{pos.get('stop_loss')} TP "
                         f"{pos.get('take_profit')} · risk "
                         f"${s.dollar_risk:.2f} <= ${s.budget:.2f} · "
                         f"blended {s.planned_r:.2f}R cost_R "
                         f"{s.cost_r:.3f} score {s.score:.1f}/40 · "
                         f"+1R partial/BE armed"
                         + (" (PARTIAL_SKIPPED_MINLOT: BE only)"
                            if s.partial_fallback else "")
                         + ". Journalled source=htf_demo_test.",
                         main_menu_keyboard())

    def cmd_trade(self, chat_id: str):
        return self.start(chat_id)

    def cmd_skip(self, chat_id: str):
        chat_id = str(chat_id)
        s = self.sessions.get(chat_id)
        if s is not None and not s.done:
            s.done = True
            self.journal.append("skip", {"chat_id": chat_id, "reason": "Manual /skip",
                                         "answers": s.answers,
                                         "session": session_state(self.now_fn())})
            return self._say(chat_id, "Skip logged. Checklist closed, nothing placed.")
        self.skip_sessions[chat_id] = {}
        rows = [[{"text": o, "callback_data": f"skip_symbol:{o}"}] for o in OPTIONS["symbol"]]
        rows.append([{"text": "Cancel", "callback_data": "cancel"}])
        return self._say(chat_id, "Log skip — symbol?", {"inline_keyboard": rows})

    def cmd_open(self, chat_id: str):
        positions = []
        if self.open_provider is not None:
            try:
                positions = self.open_provider() or []
            except Exception as e:  # exact, never fake empty
                return self._say(str(chat_id),
                                 f"Open trades unavailable: {type(e).__name__}. "
                                 "Terminal/Bridge check needed.")
        if not positions:
            return self._say(str(chat_id),
                             f"No open trades.\nAccount: {self.account_label} · "
                             f"Entries: {self._entries_state()}")
        lines = [f"Open trades — {self.account_label}:"]
        for p in positions:
            entry = p.get('open_price') or p.get('price_open')
            sl = p.get('stop_loss') or p.get('sl')
            tp = p.get('take_profit') or p.get('tp')
            direction = str(p.get('side') or p.get('direction') or '').upper()
            current_r = p.get('current_r')
            if current_r is None:
                cur = p.get('current_price') or p.get('price_current')
                orig_sl = p.get('original_sl') or sl
                try:
                    risk_dist = abs(float(entry) - float(orig_sl))
                    if cur is not None and risk_dist > 0:
                        move = (float(cur) - float(entry)) if direction == "BUY" \
                            else (float(entry) - float(cur))
                        current_r = move / risk_dist
                except (TypeError, ValueError):
                    current_r = None
            r_text = f" current {float(current_r):+.2f}R" if current_r is not None else ""
            profit = p.get('floating_profit')
            profit_text = f" P/L ${float(profit):+.2f}" if profit is not None else ""
            lines.append(
                f"• {p.get('symbol')} {direction} "
                f"{p.get('volume') or p.get('lot') or ''} @ {entry or ''} "
                f"SL {sl or ''} TP {tp or ''}{r_text}{profit_text} "
                f"ticket {p.get('ticket') or p.get('position_id') or ''}".strip())
        return self._say(str(chat_id), "\n".join(lines))

    def cmd_report(self, chat_id: str):
        self.poll_closes()  # never report stale: detect closes first
        today = self.now_fn().astimezone(ZoneInfo("Africa/Lagos")).date().isoformat()
        recs = self._effective(self.journal.read())
        todays = [r for r in recs if str(r.get("ts_wat", "")).startswith(today)]
        filled = [r for r in todays if r.get("kind") == "trade"]
        rejected = [r for r in todays if r.get("kind") == "order_rejected"]
        closed = [r for r in todays if r.get("kind") in ("trade_closed", "partial_close")]
        wins = sum(1 for r in closed if float(r.get("pnl") or 0) > 0)
        losses = sum(1 for r in closed if float(r.get("pnl") or 0) < 0)
        total_r = sum(float(r.get("r_multiple") or 0) for r in closed)
        total_pnl = sum(float(r.get("pnl") or 0) for r in closed)
        counts = {}
        for r in todays:
            counts[r.get("kind", "?")] = counts.get(r.get("kind", "?"), 0) + 1
        open_lines = []
        if self.open_provider is not None:
            try:
                for p in self.open_provider() or []:
                    open_lines.append(
                        f"  • {p.get('symbol')} {str(p.get('direction') or '').upper()} "
                        f"{p.get('volume') or ''} @ {p.get('open_price') or ''} "
                        f"SL {p.get('stop_loss') or ''} TP {p.get('take_profit') or ''} "
                        f"ticket {p.get('ticket') or p.get('position_id') or ''}")
            except Exception as e:
                open_lines = [f"  unavailable: {type(e).__name__}"]
        sess = session_state(self.now_fn())
        lines = [f"Daily report {today} (Africa/Lagos)",
                 f"Account: {self.account_label} · Entries: {self._entries_state()}",
                 f"Filled trades: {len(filled)} · Rejected orders: {len(rejected)} "
                 f"· Closed: {len(closed)}",
                 f"Wins {wins} · Losses {losses} · Day total {total_r:+.2f}R "
                 f"(${total_pnl:+.2f})"]
        for r in closed:
            lines.append(f"  closed {r.get('symbol')} {r.get('direction')} "
                         f"exit {r.get('exit_price')} {float(r.get('r_multiple') or 0):+.2f}R "
                         f"${float(r.get('pnl') or 0):+.2f} ticket {r.get('ticket')}")
        lines.append(f"Open trades: {len(open_lines)}")
        lines += open_lines
        lines += [f"Skips logged: {counts.get('skip', 0)} · Cancels: {counts.get('cancel', 0)} "
                  f"· Session overrides: {counts.get('session_override', 0)} "
                  f"· SL widening violations: {counts.get('sl_widen_violation', 0)}",
                  f"Virtual balance: ${self.virtual_balance:.2f} (start "
                  f"${self.start_virtual_balance:.0f}) · risk cap 2% · daily lockout 4% hard",
                  f"Session now: {'07:00-13:00 WAT' if sess['in_morning_session'] else 'outside 07:00-13:00 WAT'}"
                  f"{' · weekend' if sess['weekend'] else ''}"]
        return self._say(str(chat_id), "\n".join(lines))

    def cmd_close(self, chat_id: str):
        chat_id = str(chat_id)
        positions = []
        if self.open_provider is not None:
            try:
                positions = self.open_provider() or []
            except Exception as e:
                return self._say(chat_id, f"Open trades unavailable: {type(e).__name__}.")
        if not positions:
            return self._say(chat_id, f"No open trades to close on {self.account_label}.")
        rows = [[{"text": f"Close {p.get('symbol')} {str(p.get('direction') or '').upper()} "
                          f"{p.get('volume') or ''} @ {p.get('open_price') or ''} "
                          f"(ticket {p.get('ticket') or p.get('position_id')})",
                  "callback_data": f"close:{p.get('ticket') or p.get('position_id')}"}]
                for p in positions]
        rows.append([{"text": "Cancel", "callback_data": "cancel"}])
        return self._say(chat_id, f"Close which trade on {self.account_label}?",
                         {"inline_keyboard": rows})

    def cmd_help(self, chat_id: str):
        return self._say(str(chat_id),
                         f"Account: {self.account_label} · Entries: "
                         f"{self._entries_state()}\nCommands:\n" + COMMANDS_TEXT,
                         main_menu_keyboard())

    def cmd_cancel(self, chat_id: str):
        chat_id = str(chat_id)
        s = self.sessions.get(chat_id)
        had_skip = self.skip_sessions.pop(chat_id, None) is not None
        if s is not None and not s.done:
            s.done = True
            self.journal.append("cancel", {"chat_id": chat_id, "answers": s.answers})
            return self._say(chat_id, "Cancelled. Checklist closed, nothing placed.")
        if had_skip:
            return self._say(chat_id, "Cancelled. Skip logging closed, nothing logged.")
        return self._say(chat_id, "Nothing to cancel. Send /trade to start a checklist.")


    # -- journal accounting -------------------------------------------------
    @staticmethod
    def _ack_id(rec):
        return (rec.get("ack") or {}).get("id")

    def _effective(self, recs):
        """Drop records voided by a later correction_of_ack_id entry
        (ack 79 false trade, ack 80 false rejection, 2026-12-25)."""
        voided = set()
        out = []
        for r in recs:
            corr = r.get("correction_of_ack_id")
            if corr is not None:
                voided.add(corr)
                out = [x for x in out if self._ack_id(x) != corr]
            out.append(r)
        return out

    def _trade_ticket(self, rec):
        pos = (rec.get("ack") or {}).get("position") or {}
        t = pos.get("ticket") or pos.get("position_id")
        return str(t) if t else None

    def poll_closes(self):
        """Close detection: a journalled ticket gone from open positions
        with a matching closed deal -> journal exit/P&L/R, update virtual
        balance, return Telegram notification messages. Partial closes
        (deal while position still open, e.g. +2R 50%) journal once each."""
        msgs = []
        if self.state_provider is None:
            return msgs
        try:
            state = self.state_provider() or {}
        except Exception:
            return msgs
        open_tickets = {str(p.get("ticket") or p.get("position_id"))
                        for p in state.get("open_positions") or []}
        deals = state.get("closed_deals") or []
        recs = self._effective(self.journal.read())
        done_deals = {str(r.get("deal_ticket")) for r in recs
                      if r.get("kind") in ("trade_closed", "partial_close")}
        closed_tickets = {str(r.get("ticket")) for r in recs
                          if r.get("kind") == "trade_closed"}
        for rec in recs:
            if rec.get("kind") != "trade":
                continue
            ticket = self._trade_ticket(rec)
            if not ticket or ticket in closed_tickets:
                continue
            ans = rec.get("answers") or {}
            pos = (rec.get("ack") or {}).get("position") or {}
            fill = float(pos.get("open_price") or ans.get("entry") or 0)
            # Risk distance after fill-shift = planned distance.
            risk_dist = abs(float(ans.get("entry") or fill) - float(ans.get("sl") or fill))
            for d in deals:
                if str(d.get("position_id")) != ticket:
                    continue
                deal_ticket = str(d.get("ticket"))
                if deal_ticket in done_deals:
                    continue
                still_open = ticket in open_tickets
                exit_price = float(d.get("price") or 0)
                pnl = sum(float(d.get(k) or 0) for k in
                          ("profit", "commission", "swap", "fees"))
                move = (exit_price - fill) if ans.get("direction") == "BUY" \
                    else (fill - exit_price)
                r_mult = move / risk_dist if risk_dist > 0 else 0.0
                kind = "partial_close" if still_open else "trade_closed"
                is_auto = rec.get("source") == "auto"
                is_htf = rec.get("source") == "htf_demo_test"
                if not is_auto and not is_htf:
                    self.virtual_balance = round(self.virtual_balance + pnl, 2)
                self.journal.append(kind, {
                    "source": rec.get("source") or "manual",
                    "phase": rec.get("phase"),
                    # base-R: $6 full-size risk = 1R (throttle/DD ledger);
                    # geometry-R stays in r_multiple.
                    "base_r": round(pnl / fwd.FULL_BUDGET, 4)
                    if (is_auto or is_htf) else None,
                    "size_factor": rec.get("size_factor"),
                    "ticket": ticket, "deal_ticket": deal_ticket,
                    "symbol": ans.get("symbol"), "direction": ans.get("direction"),
                    "entry_price": fill, "exit_price": exit_price,
                    "volume": d.get("volume"), "pnl": round(pnl, 2),
                    "r_multiple": round(r_mult, 4),
                    "planned_r": rec.get("planned_r"),
                    "closed_at": d.get("closed_at"),
                    "virtual_balance_after": (self.htf_equity()
                                              if is_htf else
                                              self.virtual_balance),
                    "chat_id": rec.get("chat_id")})
                done_deals.add(deal_ticket)
                if not still_open:
                    closed_tickets.add(ticket)
                chat = self.notify_chat_id or rec.get("chat_id")
                label = "Partial close" if still_open else "Trade closed"
                snap = (self.account_snapshot(state)
                        if isinstance(state, dict) and state.get("account")
                        else None)
                acct_note = (self._account_lines(snap) if snap else
                             f"Selected account: {self.account_label} · "
                             + ("CONFIRMED ✅" if self._confirmed_account_key
                                else "UNCONFIRMED — tap Account to verify"))
                msgs.append(self._say(str(chat),
                    f"{label} — {acct_note}\n"
                    f"{ans.get('symbol')} {ans.get('direction')} "
                    f"ticket {ticket} exit {exit_price} · {r_mult:+.2f}R · "
                    f"P/L ${pnl:+.2f} · virtual balance ${self.virtual_balance:.2f}"))
        return msgs

    def handle_command(self, chat_id: str, command: str):
        """Route each Telegram command to its own handler. No fallthrough
        to the /start message (the 2026-12-25 /trade bug)."""
        handlers = {"/start": self.cmd_start, "/account": self.ctl_account,
                    "/scan": self.cmd_scan, "/htf": self.cmd_htf,
                    "/trade": self.cmd_trade,
                    "/skip": self.cmd_skip, "/open": self.cmd_open,
                    "/close": self.cmd_close, "/report": self.cmd_report,
                    "/cancel": self.cmd_cancel, "/help": self.cmd_help}
        handler = handlers.get(command)
        if handler is None:
            return self._say(str(chat_id),
                             f"Unknown command {command}. Account: "
                             f"{self.account_label}\nCommands:\n" + COMMANDS_TEXT)
        return handler(chat_id)

    # -- validation ---------------------------------------------------------
    def _block_skip(self, s, reason):
        s.done, s.blocked_reason = True, reason
        self.journal.append("skip", {"chat_id": s.chat_id, "reason": reason,
                                     "answers": s.answers,
                                     "session": session_state(self.now_fn())})
        return self._say(s.chat_id, f"BLOCKED: {reason}. Skip logged.")

    def handle_callback(self, chat_id: str, data: str):
        chat_id = str(chat_id)
        if data.startswith("acct:"):
            return self.handle_account_picker(chat_id, data)
        if data.startswith("ctl:") or data.startswith("ctl_confirm:"):
            return self.handle_control(chat_id, data)
        if data.startswith("auto_exec:"):
            return self.auto_execute(chat_id, data.split(":", 1)[1])
        if data.startswith("auto_skip:"):
            return self.auto_skip_card(chat_id, data.split(":", 1)[1])
        if data.startswith("auto_details:"):
            return self.auto_details(chat_id, data.split(":", 1)[1])
        if data.startswith("close_confirm:"):
            gate = self._account_gate("Close trade")
            if gate:
                return self._say(chat_id, gate, main_menu_keyboard())
            ticket = data.split(":", 1)[1]
            if self.closer is None:
                return self._say(chat_id, "Close not available: no executor wired.")
            ack = self.closer(ticket)
            notes = self.poll_closes()
            note = ("\n" + notes[-1]["text"]) if notes else ""
            if (ack or {}).get("closed"):
                return self._say(chat_id, f"Close sent for ticket {ticket} on {self.account_label}."
                                          + (note or " /report will show final R once the deal lands."))
            return self._say(chat_id, f"Close FAILED for ticket {ticket}: "
                                      f"{(ack or {}).get('message') or 'not verified'}")
        if data.startswith("close:"):
            ticket = data.split(":", 1)[1]
            return self._say(chat_id, f"Confirm close ticket {ticket} at market "
                             f"on {self.account_label}?",
                             {"inline_keyboard": [
                                 [{"text": "CONFIRM CLOSE", "callback_data": f"close_confirm:{ticket}"}],
                                 [{"text": "Cancel", "callback_data": "cancel"}]]})
        if data == "cancel" and chat_id in self.skip_sessions:
            return self.cmd_cancel(chat_id)
        if data == "cancel" and (chat_id not in self.sessions
                                 or self.sessions[chat_id].done):
            return self._say(chat_id, "Cancelled. Nothing placed or closed.")
        if data.startswith("skip_symbol:") or data.startswith("skip_reason:"):
            return self._handle_skip_callback(chat_id, data)
        s = self.sessions.get(chat_id)
        if s is None or s.done:
            return self._say(chat_id, "Send /trade to start a checklist.")
        if data == "cancel":
            s.done = True
            self.journal.append("cancel", {"chat_id": s.chat_id, "answers": s.answers})
            return self._say(s.chat_id, "Cancelled. Nothing placed.")
        if data == "override:yes":
            s.override_confirmed = True
            self.journal.append("session_override", {"chat_id": s.chat_id, "answers": s.answers,
                                                     "session": session_state(self.now_fn())})
            return self._review(s)
        if data in ("confirm:yes", "confirm:no"):
            return self._confirm(s) if data == "confirm:yes" else self.handle_callback(chat_id, "cancel")
        step, _, value = data.partition(":")
        if step != s.step or (value not in OPTIONS.get(step, []) and value != "DONE"):
            return self._say(s.chat_id, f"Incomplete/out-of-order checklist rejected. Current step: {s.step}.",
                             None if s.step == "prices" else keyboard(s.step, s.answers.get("tags", ())))
        if step == "tags":
            if value == "DONE":
                if not s.answers.get("tags"):
                    return self._say(s.chat_id, "Select at least one setup tag.", keyboard("tags"))
                s.step_index += 1
                return self._prompt(s)
            tags = s.answers.setdefault("tags", [])
            tags.remove(value) if value in tags else tags.append(value)
            return self._prompt(s)
        s.answers[step] = value
        if step == "structure" and value == "CONSOLIDATION":
            return self._block_skip(s, "Consolidation — trader rule: skip")
        if step == "confirmation" and value == "NO":
            return self._block_skip(s, "No reversal confirmation — blocked")
        s.step_index += 1
        return self._prompt(s)

    def _handle_skip_callback(self, chat_id: str, data: str):
        skip = self.skip_sessions.get(chat_id)
        if skip is None:
            return self._say(chat_id, "Send /skip to log a skipped setup.")
        step, _, value = data.partition(":")
        if step == "skip_symbol" and value in OPTIONS["symbol"]:
            skip["symbol"] = value
            rows = [[{"text": o, "callback_data": f"skip_reason:{o}"}] for o in SKIP_REASONS]
            rows.append([{"text": "Cancel", "callback_data": "cancel"}])
            return self._say(chat_id, f"Skip {value} — reason?", {"inline_keyboard": rows})
        if step == "skip_reason" and value in SKIP_REASONS and skip.get("symbol"):
            self.journal.append("skip", {"chat_id": chat_id, "symbol": skip["symbol"],
                                         "reason": value, "answers": dict(skip),
                                         "session": session_state(self.now_fn())})
            self.skip_sessions.pop(chat_id, None)
            return self._say(chat_id, f"Skip logged: {skip['symbol']} — {value}. Nothing placed.")
        return self._say(chat_id, "Skip step rejected. Send /skip to restart skip logging.")

    def handle_text(self, chat_id: str, text: str):
        text = (text or "").strip()
        if looks_like_credentials(text):
            # Never echo, journal or use credential text. Telegram is
            # display/confirm only; sign-in is app/phone only.
            return self._say(str(chat_id),
                             "⛔ Never send a password or login credentials "
                             "in Telegram — that text was not stored or used. "
                             "Delete it from this chat and rotate it if it "
                             "was a real password. Account sign-in/select is "
                             f"app/phone only.\nAccount: {self.account_label} · "
                             f"Entries: {self._entries_state()}. Tap Account "
                             "to verify the selected account.",
                             main_menu_keyboard())
        if text.startswith("/"):
            command = text.split()[0].split("@")[0].lower()
            return self.handle_command(chat_id, command)
        s = self.sessions.get(str(chat_id))
        if s is None or s.done or s.step != "prices":
            return self._say(str(chat_id),
                             "No checklist step waiting for text.\nCommands:\n" + COMMANDS_TEXT)
        parts = text.replace(",", " ").split()
        try:
            entry, sl, tp = (float(x) for x in parts)
            assert len(parts) == 3 and all(x > 0 for x in (entry, sl, tp))
        except Exception:
            return self._say(s.chat_id, "Rejected: send exactly three positive prices: entry sl tp")
        s.answers.update(entry=entry, sl=sl, tp=tp)
        s.step_index += 1
        return self._prompt(s)

    def _risk(self, s):
        # Manual BTC/XAU specs are Deriv-Demo terminal-verified only.
        # On any other selected account (e.g. FBS Live) sizing from
        # those specs would be wrong; block until specs are resolved
        # from that terminal. Never substitute another broker's specs.
        if not (str(self.broker).strip().upper() == "DERIV"
                and self.account_mode == "DEMO"):
            entry = float(s.answers.get("entry") or 0)
            sl = float(s.answers.get("sl") or 0)
            tp = float(s.answers.get("tp") or 0)
            dist = abs(entry - sl)
            return RiskResult(
                False,
                f"symbol specs not verified for selected account "
                f"{self.broker} {self.account_mode}; manual sizing "
                f"blocked until terminal specs are resolved",
                s.answers.get("symbol") or "", self.virtual_balance, 0.0,
                dist, abs(tp - entry) / dist if dist else 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        spec = self.spec_provider(s.answers["symbol"])
        return assess(spec, s.answers["direction"], s.answers["entry"],
                      s.answers["sl"], s.answers["tp"],
                      virtual_balance=self.virtual_balance, now=self.now_fn())

    def _review(self, s: ChecklistSession):
        missing = [k for k in ("symbol", "direction", "h1_bias", "structure", "zone",
                               "tags", "confirmation", "entry_tf", "entry", "sl", "tp",
                               "management") if not s.answers.get(k)]
        if missing:
            return self._say(s.chat_id, f"Incomplete checklist rejected, missing: {', '.join(missing)}")
        today = self.now_fn().astimezone(ZoneInfo("Africa/Lagos")).date().isoformat()
        closed_today = [r for r in self._effective(self.journal.read())
                        if r.get("kind") in ("trade_closed", "partial_close")
                        and str(r.get("ts_wat", "")).startswith(today)]
        lock = daily_locked(self.start_virtual_balance,
                            sum(float(r.get("pnl") or 0) for r in closed_today),
                            sum(1 for r in closed_today if float(r.get("pnl") or 0) < 0))
        if lock:
            return self._block_skip(s, lock)
        risk = self._risk(s)
        a = s.answers
        text = (f"{a['symbol']} {a['direction']} entry {a['entry']} SL {a['sl']} TP {a['tp']}\n"
                f"H1 {a['h1_bias']} · {a['structure']} · zone {a['zone']} · tags {','.join(a['tags'])}\n"
                f"Confirmation YES · {a['entry_tf']} · plan {a['management']}\n"
                f"Virtual ${self.virtual_balance:.0f} · lot {risk.lot} · risk ${risk.dollar_risk:.2f} "
                f"({risk.risk_percent:.2f}%) · planned {risk.planned_r:.2f}R · cost_R {risk.cost_r:.3f}")
        if not risk.ok:
            return self._block_skip(s, risk.reason)
        if risk.session_override_required and not s.override_confirmed:
            return self._say(s.chat_id, text + "\nOutside 07:00-13:00 WAT. Override?",
                             {"inline_keyboard": [[{"text": "Override + log", "callback_data": "override:yes"},
                                                   {"text": "Cancel", "callback_data": "cancel"}]]})
        return self._say(s.chat_id, text + f"\nConfirm order on {self.account_label}?",
                         {"inline_keyboard": [[{"text": "CONFIRM", "callback_data": "confirm:yes"},
                                               {"text": "Cancel", "callback_data": "cancel"}]]})

    def _confirm(self, s: ChecklistSession):
        blocked = self._entries_blocked()
        if blocked:  # pause/kill tapped after review: never place
            s.done = True
            self.journal.append("skip", {"chat_id": s.chat_id,
                                         "reason": "paused/killed at confirm",
                                         "answers": s.answers,
                                         "account_mode": self.account_mode})
            return self._say(s.chat_id, blocked + " Order NOT placed. Skip logged.",
                             main_menu_keyboard())
        risk = self._risk(s)  # re-check on fresh spec before execution
        if not risk.ok:
            return self._block_skip(s, risk.reason)
        ack = self.executor(dict(s.answers), risk)
        s.done = True
        # An ack id / "acknowledged" status alone is NOT a fill: the
        # Bridge acknowledges REJECTED commands too (ack 79, retcode
        # 10016 invalid stops, 2026-12-25). Only journal a trade when
        # the executor verified a live terminal position.
        outcome = str((ack or {}).get("outcome") or "").upper()
        filled = (ack or {}).get("filled")
        if filled is None:
            filled = outcome == "APPLIED"
        if not filled:
            reason = (ack or {}).get("message") or outcome or "no fill verified"
            self.journal.append("order_rejected", {
                "chat_id": s.chat_id, "answers": s.answers,
                "session": session_state(self.now_fn()),
                "virtual_balance": self.virtual_balance, "lot": risk.lot,
                "planned_r": risk.planned_r, "cost_r": risk.cost_r,
                "management": {"plan": s.answers["management"], "armed": False},
                "ack": ack})
            return self._say(s.chat_id,
                             f"Order REJECTED — no position opened. {reason}\n"
                             f"Rejection journalled; management NOT armed. "
                             f"Check entry/SL/TP against current price, then /trade again.")
        rec = self.journal.append("trade", {
            "source": "manual",
            "chat_id": s.chat_id, "answers": s.answers,
            "session": session_state(self.now_fn()),
            "session_override": s.override_confirmed,
            "virtual_balance": self.virtual_balance, "lot": risk.lot,
            "dollar_risk": risk.dollar_risk, "risk_percent": risk.risk_percent,
            "planned_r": risk.planned_r, "cost_r": risk.cost_r,
            "management": {"plan": s.answers["management"], "armed": True,
                           "trigger_r": 2.0, "partial_percent": 50,
                           "sl_to_breakeven": True},
            "original_sl": s.answers["sl"],
            "fill_price": ((ack or {}).get("position") or {}).get("open_price"),
            "fill_shift": (((ack or {}).get("position") or {}).get("open_price") or s.answers["entry"])
                           - s.answers["entry"],
            "ack": ack})
        pos = (ack or {}).get("position") or {}
        pos_text = (f" Position ticket {pos.get('ticket') or pos.get('position_id')} "
                    f"{pos.get('symbol')} {pos.get('direction')} {pos.get('volume')} "
                    f"@ {pos.get('open_price')} SL {pos.get('stop_loss')} "
                    f"TP {pos.get('take_profit')}." if pos else "")
        shift_text = ""
        if pos.get("open_price") is not None:
            a = s.answers
            fill = float(pos["open_price"])
            delta = fill - float(a["entry"])
            risk_dist = abs(float(a["entry"]) - float(a["sl"]))
            actual_r = (abs(float(pos.get("take_profit") or a["tp"]) - fill)
                        / abs(fill - float(pos.get("stop_loss") or a["sl"])))
            shift_text = (f" Fill shift {delta:+.2f} vs planned entry {a['entry']}: "
                          f"planned {risk.planned_r:.2f}R / {risk.risk_percent:.2f}% risk -> "
                          f"actual {actual_r:.2f}R (SL/TP shifted by fill difference to "
                          f"preserve {risk_dist:.2f} risk distance"
                          f"{'' if abs(delta) < risk_dist else '; shift skipped, structure level crossed'}).")
        return self._say(s.chat_id, f"Order FILLED on {self.account_label} (ack id {(ack or {}).get('id')})."
                                    f"{pos_text} Journal entry created. "
                                    f"Management {s.answers['management']} armed (+2R partial 50% + breakeven)."
                                    f"{shift_text} Send /open to see it live.")

    # -- management / SL protection ----------------------------------------
    def attempt_sl_change(self, direction, original_sl, proposed_sl, ticket=""):
        if sl_widening_blocked(direction, original_sl, proposed_sl):
            self.journal.append("sl_widen_violation",
                                {"ticket": ticket, "direction": direction,
                                 "original_sl": original_sl, "proposed_sl": proposed_sl})
            return {"blocked": True, "reason": "SL widening blocked and logged"}
        return {"blocked": False, "reason": "SL tightening allowed"}


def management_action(plan: str, direction: str, entry: float, sl: float,
                      price: float, already_done: bool = False) -> str:
    """Plan C/B trigger check; EA executes the same rule on-terminal."""
    if already_done or plan == "A_HOLD":
        return "HOLD"
    risk_dist = abs(entry - sl)
    r = ((price - entry) if direction == "BUY" else (entry - price)) / risk_dist
    if plan == "HTF_PARTIAL_BE_1R":
        return "CLOSE_50_AND_BREAKEVEN" if r >= 1.0 else "HOLD"
    if r >= 2.0:
        return "CLOSE_50_AND_BREAKEVEN" if plan == "C_PARTIAL_BE_2R" else "BREAKEVEN"
    return "HOLD"


class BridgeExecutor:
    """One execution path for demo and live via the Bridge file-bridge
    PLACE_MARKET_ORDER route. Config only: account_mode/server/capital.
    Safety gates (identical logic both modes):
    - terminal account_mode must MATCH configured mode, else refuse
      (never trade demo config on live terminal or vice versa);
    - LIVE additionally requires live_enabled=True, set only after
      Ezekiel explicit approval + funded account + typed LIVE.
      Default False: live login/test allowed, no live orders."""

    def __init__(self, bridge_url: str, account_mode: str = "DEMO",
                 live_enabled: bool = False):
        self.account_mode = str(account_mode).upper()
        assert self.account_mode in ("DEMO", "LIVE")
        self.live_enabled = bool(live_enabled)
        self.bridge_url = bridge_url.rstrip("/")

    def _assert_mode(self, state, what="order"):
        acct = state.get("account") or {}
        terminal_mode = str(acct.get("account_mode")
                            or state.get("account_mode") or "DEMO").upper()
        if terminal_mode != self.account_mode:
            raise ValueError(
                f"Mode mismatch: config {self.account_mode} vs terminal "
                f"{terminal_mode} — {what} refused")
        if self.account_mode == "LIVE" and not self.live_enabled:
            raise ValueError(
                "LIVE not enabled (awaiting Ezekiel approval + funding) "
                f"— {what} refused, no live order attempted")

    def _call(self, method, path, token=None, payload=None):
        req = urllib.request.Request(self.bridge_url + path, method=method,
                                     data=json.dumps(payload).encode() if payload else None,
                                     headers={"Content-Type": "application/json",
                                              **({"Authorization": f"Bearer {token}"} if token else {})})
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read() or b"{}")

    def __call__(self, answers, risk):
        if answers.get("htf_demo_test") is True and self.account_mode != "DEMO":
            raise ValueError(
                "HTF Demo test is DEMO only — LIVE refused, "
                "no order attempted")
        pairing = self._call("GET", "/v1/pairing/auto")
        token = pairing.get("token") or pairing.get("pairing_token")
        state = self._call("GET", "/v1/app/state", token)
        self._assert_mode(state, "order")
        # Preflight stops against the LIVE quote: a market order fills at
        # current price, so SL/TP planned around a stale entry can be on
        # the wrong side of market (retcode 10016 invalid stops, ack 79).
        quote = next((q for q in state.get("broker_quotes") or []
                      if q.get("symbol") == answers["symbol"]), None)
        if quote and quote.get("bid") and quote.get("ask"):
            bid, ask = float(quote["bid"]), float(quote["ask"])
            sl, tp = float(answers["sl"]), float(answers["tp"])
            bad = (answers["direction"] == "BUY" and (sl >= bid or tp <= ask)) or \
                  (answers["direction"] == "SELL" and (sl <= ask or tp >= bid))
            if bad:
                return {"filled": False, "outcome": "REJECTED",
                        "message": (f"SL/TP invalid vs current {answers['symbol']} "
                                    f"bid {bid} / ask {ask}: market {answers['direction']} "
                                    f"needs SL/TP on the correct side of current price "
                                    f"(planned entry {answers['entry']} is stale). "
                                    f"Nothing sent to MT5.")}
        before = {str(p.get("ticket") or p.get("position_id"))
                  for p in state.get("open_positions") or []}
        # manual_journal=True only tells the EA this is a manual-journal
        # order (register management plan); it is not a fill confirmation.
        cfg = {"symbol": answers["symbol"], "side": answers["direction"],
               "requested_volume": risk.lot, "stop_loss": answers["sl"],
               "take_profit": answers["tp"], "planned_entry": answers["entry"],
               "shift_stops_to_fill": True,
               "management_plan": answers["management"],
               "manual_journal": True}
        if answers.get("htf_demo_test") is True:
            # HTF Demo test: DEMO only, hard-refuse LIVE here even if
            # live_enabled were ever set. Bridge + EA re-check.
            if self.account_mode != "DEMO":
                raise ValueError(
                    "HTF Demo test is DEMO only — LIVE refused, "
                    "no order attempted")
            cfg["htf_demo_test"] = True
            cfg["test_label"] = "HTF_DEMO_TEST"
            cfg["risk_percent"] = 0.25
        if answers.get("demo_test") is True:
            # Labelled DEMO TEST only: Bridge+EA enforce DEMO + 0.01.
            cfg["demo_test"] = True
            cfg["test_label"] = "DEMO_TEST"
        request_id = str(uuid.uuid4())
        result = self._call("POST", "/v1/app/commands", token,
                            {"request_id": request_id,
                             "action": "PLACE_MARKET_ORDER", "config": cfg})
        # The POST response status "acknowledged" only means the Bridge
        # recorded an ack — REJECTED acks are acknowledged too. Verify
        # outcome + a matching live position before claiming a fill.
        deadline = time.time() + 15
        outcome, message, position = "", "", None
        while time.time() < deadline:
            st = self._call("GET", "/v1/app/state", token)
            last = st.get("last_command") or {}
            if str(last.get("id")) == str(result.get("id")) or \
                    last.get("request_id") == request_id:
                outcome = str(last.get("outcome") or "").upper()
                message = str(last.get("message") or "")
            for p in st.get("open_positions") or []:
                ticket = str(p.get("ticket") or p.get("position_id"))
                if ticket not in before and p.get("symbol") == answers["symbol"] and \
                        str(p.get("direction") or "").upper() == answers["direction"]:
                    position = p
                    break
            if position:
                break
            # Never break on REJECTED alone: ack 80 (2026-12-25) was acked
            # REJECTED from the previous command's stale FILECMD error while
            # the BTC SELL actually filled (ticket 9941984487). Keep polling
            # the full window for a matching live position; a real fill
            # outranks a rejected ack.
            time.sleep(0.5)
        debug = {"bid_at_order": quote.get("bid") if quote else None,
                 "ask_at_order": quote.get("ask") if quote else None,
                 "order_request": {"type": "MARKET (EA trade.Buy/Sell, price=0 "
                                           "-> current market; planned entry is "
                                           "NOT sent as a pending price)",
                                   "symbol": cfg["symbol"], "side": cfg["side"],
                                   "volume": cfg["requested_volume"],
                                   "sl": cfg["stop_loss"], "tp": cfg["take_profit"],
                                   "deviation_points": 20,
                                   "filling": "SetTypeFillingBySymbol"}}
        if position:
            return {**result, "filled": True, "outcome": "APPLIED",
                    "message": message, "position": position, "debug": debug}
        return {**result, "filled": False,
                "outcome": outcome or "UNKNOWN", "debug": debug,
                "message": message or "No matching open position appeared on the "
                                      "terminal after the order ack; fill not verified."}


    def state(self):
        pairing = self._call("GET", "/v1/pairing/auto")
        token = pairing.get("token") or pairing.get("pairing_token")
        return self._call("GET", "/v1/app/state", token)

    # EA scan config: AUTO = EA A+ universe resolved in Market Watch.
    # scan_only=True always from Telegram: EA scans, Place() refuses
    # every autonomous order. Entries remain paused until the locked
    # forward AUTO semi-auto Execute path is built and approved.
    EA_START_CONFIG = {
        "strategy": "smc-confluence-1.0.0", "symbols": ["AUTO"],
        "timeframes": ["M5", "M15", "H1"], "risk_percent": 0.5,
        "initial_volume": 0.01, "max_volume": 0.01,
        "scaling_enabled": False, "max_daily_loss_percent": 1.0,
        "max_concurrent_positions": 2, "scan_only": True,
    }

    def ea_control(self, action: str) -> dict:
        """START (scan-only) / STOP_NO_FLATTEN direct to EA via Bridge
        /v1/app/commands. Returns the EA ack {outcome,state,message,
        command_id,request_id,scan_only,open_positions}; state is
        RUNNING/STOPPED only when the EA claim proves it (Bridge ack
        loop), never from the queued POST alone. STOP_NO_FLATTEN never
        closes positions (unlike EA STOP close-out)."""
        if action not in ("START", "STOP_NO_FLATTEN"):
            raise ValueError(f"unsupported EA control action {action!r}")
        pairing = self._call("GET", "/v1/pairing/auto")
        token = pairing.get("token") or pairing.get("pairing_token")
        state = self._call("GET", "/v1/app/state", token)
        self._assert_mode(state, f"EA {action}")
        config = dict(self.EA_START_CONFIG) if action == "START" else {
            "flatten": False, "source": "telegram"}
        request_id = str(uuid.uuid4())
        result = self._call("POST", "/v1/app/commands", token,
                            {"request_id": request_id, "action": action,
                             "config": config})
        want = "RUNNING" if action == "START" else "STOPPED"
        deadline = time.time() + 30
        outcome = message = ea_state = ""
        positions = None
        while time.time() < deadline:
            st = self._call("GET", "/v1/app/state", token)
            last = st.get("last_command") or {}
            if (str(last.get("id")) == str(result.get("id"))
                    or last.get("request_id") == request_id):
                outcome = str(last.get("outcome") or "").upper()
                message = str(last.get("message") or "")
                ea_state = str(last.get("state") or "").upper()
            positions = st.get("open_positions")
            live_state = str(st.get("ea_state") or "").upper()
            if outcome == "APPLIED" and ea_state == want:
                return {"outcome": outcome, "state": ea_state,
                        "message": message, "command_id": result.get("id"),
                        "request_id": request_id,
                        "scan_only": True if action == "START" else None,
                        "open_positions": (len(positions)
                                           if positions is not None else None),
                        "ea_state_live": live_state}
            if outcome == "REJECTED":
                break
            time.sleep(0.5)
        return {"outcome": outcome or "UNKNOWN", "state": ea_state,
                "message": message or (
                    f"no EA {want} ack within 30s for {action} "
                    f"(command {result.get('id')}, status "
                    f"{result.get('status')})"),
                "command_id": result.get("id"), "request_id": request_id,
                "scan_only": True if action == "START" else None,
                "open_positions": (len(positions)
                                   if positions is not None else None)}

    def close_position(self, ticket):
        """CLOSE_POSITION_SELECTED via Bridge file bridge; verified by the
        ticket disappearing from open positions, never by ack alone."""
        pairing = self._call("GET", "/v1/pairing/auto")
        token = pairing.get("token") or pairing.get("pairing_token")
        state = self._call("GET", "/v1/app/state", token)
        self._assert_mode(state, "close")
        result = self._call("POST", "/v1/app/commands", token,
                            {"request_id": str(uuid.uuid4()),
                             "action": "CLOSE_POSITION_SELECTED",
                             "config": {"tickets": [str(ticket)]}})
        deadline = time.time() + 15
        message = ""
        while time.time() < deadline:
            st = self._call("GET", "/v1/app/state", token)
            last = st.get("last_command") or {}
            if str(last.get("id")) == str(result.get("id")):
                message = str(last.get("message") or "")
            open_t = {str(p.get("ticket") or p.get("position_id"))
                      for p in st.get("open_positions") or []}
            if str(ticket) not in open_t:
                return {**result, "closed": True, "message": message}
            time.sleep(0.5)
        return {**result, "closed": False,
                "message": message or "ticket still open after close command"}


class TelegramAdapter:
    """Real Telegram Bot API long-polling; token from env only.

    Whitelist: only TELEGRAM_ALLOWED_USER_ID (Ezekiel) is served;
    every other Telegram user is ignored silently. Fail closed:
    if the whitelist env is unset, nobody is served.
    """

    def __init__(self, bot: ChecklistBot, token: str | None = None,
                 allowed_user_id: str | None = None):
        self.bot = bot
        self.token = token or os.environ.get("TELEGRAM_BOT_TOKEN", "")
        if not self.token:
            raise ValueError("TELEGRAM_BOT_TOKEN not set (secure env only, never chat)")
        self.allowed_user_id = str(
            allowed_user_id or os.environ.get("TELEGRAM_ALLOWED_USER_ID", "")).strip()

    def _allowed(self, update: dict) -> bool:
        if not self.allowed_user_id:
            return False
        src = update.get("callback_query") or update.get("message") or {}
        return str((src.get("from") or {}).get("id", "")) == self.allowed_user_id

    def _api(self, method, payload):
        req = urllib.request.Request(f"https://api.telegram.org/bot{self.token}/{method}",
                                     data=json.dumps(payload).encode(),
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=35) as resp:
            return json.loads(resp.read())

    def send(self, msg):
        payload = {"chat_id": msg["chat_id"], "text": msg["text"]}
        if msg.get("reply_markup"):
            payload["reply_markup"] = msg["reply_markup"]
        try:
            return self._api("sendMessage", payload)
        except Exception:
            # Telegram may reject a custom-scheme (destinedfx://) URL
            # button. Never lose the message: resend without URL
            # buttons — the deep link is also in the message text.
            markup = msg.get("reply_markup") or {}
            rows = [[b for b in row if "url" not in b]
                    for row in markup.get("inline_keyboard", [])]
            rows = [r for r in rows if r]
            if not any("url" in b for row in markup.get("inline_keyboard", [])
                       for b in row):
                raise
            retry = dict(payload)
            retry["reply_markup"] = {"inline_keyboard": rows}
            return self._api("sendMessage", retry)

    def dispatch(self, upd: dict):
        """One Telegram update -> reply message or None (non-whitelisted).
        Kept separate from the live loop so every command is testable with
        exact Bot API payloads before Ezekiel retests on his phone."""
        if not self._allowed(upd):
            return None  # whitelist: ignore all other users silently
        if "callback_query" in upd:
            cq = upd["callback_query"]
            return self.bot.handle_callback(str(cq["message"]["chat"]["id"]), cq["data"])
        if "message" in upd and "text" in upd["message"]:
            return self.bot.handle_text(str(upd["message"]["chat"]["id"]),
                                        upd["message"]["text"])
        return None

    def run_forever(self):  # pragma: no cover - live loop
        # Drain stale pending updates so commands sent before this
        # deploy (e.g. /trade answered by the old pairing watcher)
        # do not replay.
        offset = 0
        try:
            pending = self._api("getUpdates", {"offset": 0, "timeout": 0}).get("result", [])
            if pending:
                offset = pending[-1]["update_id"] + 1
                self._api("getUpdates", {"offset": offset, "timeout": 0})
        except Exception:
            pass
        def close_poller():  # notify Ezekiel when a trade closes anywhere
            while True:
                time.sleep(10)
                try:
                    for msg in self.bot.poll_closes():
                        self.send(msg)
                except Exception:
                    pass
        threading.Thread(target=close_poller, daemon=True).start()
        while True:
            try:
                updates = self._api(
                    "getUpdates", {"offset": offset, "timeout": 30}
                ).get("result", [])
            except Exception:
                # Poll timeout / network drop (e.g. InstaBox pause) must
                # not kill the runner; back off and poll again.
                time.sleep(5)
                continue
            for upd in updates:
                offset = upd["update_id"] + 1
                try:
                    msg = self.dispatch(upd)
                except Exception:
                    continue
                if msg is not None:
                    if "callback_query" in upd:
                        try:
                            self._api("answerCallbackQuery",
                                      {"callback_query_id": upd["callback_query"]["id"]})
                        except Exception:
                            pass
                    try:
                        self.send(msg)
                    except Exception:
                        pass
            time.sleep(0.2)

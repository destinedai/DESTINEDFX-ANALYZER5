<p align="center">
  <img src="docs/readme/banner.gif" alt="DestinedFX animated banner: real gold D emblem, typing DESTINEDFX name, live ticker chips and MT5-blue pulse" width="100%">
</p>

<p align="center">
  <img src="docs/readme/badges.svg" alt="DestinedFX badges: Android Compose, FastAPI Bridge, Wine MT5, DEMO default, LIVE gated, APK 1.0.39, CI build" width="100%">
</p>

# DestinedFX Analyzer 5

**A phone-first MT5 control room for one owner.** The Android APK shows an MT5-style Analyzer, a Bot login/dashboard, and a Trade Review screen. A Lightning Studio host runs the Bridge, Wine MT5 and the DestinedFXTraderEA. Render Support is discovery only.

This README is written for a reviewer who has 30 seconds: the design, screens, data flow, run command, proof lines and the honest status table are all below. No new design was invented. The colors, type, labels and layouts come from the Compose files listed at the end. README text follows the GitHub light/dark theme; the images use the app's own dark MT5 palette and every image has alt text.

---

## 30-second review

| Question | Answer |
|---|---|
| What is it? | A native Android APK that analyzes market structure, logs in to an owner-hosted MT5 terminal, and shows real account/trade data. |
| Who is it for? | One owner/operator who controls their own MT5 account and their own Lightning Studio host. It is not a public signal service or a multi-tenant broker. |
| How does the phone reach MT5? | Phone APK → Render Support discovery → Lightning Studio Bridge on port 8000 → Wine MT5 `terminal64.exe` → DestinedFXTraderEA claim file. |
| What does the user see? | Three bottom tabs only: **Analyzer**, **Bot**, **Trade Review**. No Home, Watchlist, Brokers or Settings tab. |
| How is it run? | One command on the Lightning terminal: `bash fixes/apply.sh --broker DERIV --mode DEMO`. |
| What proves it? | `MT5_LOGIN=YES`, `EA_ATTACHED=YES`, `EA_CONNECTED=YES via=file`, and `READY`. |
| What is not done? | `TRADE_ALLOWED` is not proven as live order permission; ICMARKETS is not a native APK broker row; notification delivery is not yet proven on a physical phone. See the truth table. |

---

## Status truth table

This is the current, honest boundary. A green CI build is not a live broker login. A queued command is not a fill.

| Area | Status | Evidence / boundary |
|---|---|---|
| Compose APK shell | **Working** | Exactly three bottom tabs: Analyzer, Bot, Trade Review. `DestinedFXScreen.kt`, `DestinedFXBottomBar.kt`. |
| Analyzer price plan | **Working** | Current Price, Entry, SL, TP1, TP2 and R:R are rendered from real math. `SimplifiedAnalyzerTab.kt`; real screenshot below. |
| Bot login + after-login dashboard | **Working UI** | MT5-style login (`MetaTraderBrokerFlow.kt`) and dashboard (`BotTradingDashboard.kt`). Real screenshots below; no live account is claimed by this README. |
| Bridge health + restart | **Working** | `drive.sh` stops the exact port-8000 listener and starts a new Bridge with the run broker/mode/claim path. Commit `d4cb302`; CI green. |
| MT5 Wine + file-bridge EA | **Working on the owner's Lightning run** | Owner run now shows `EA_CONNECTED=YES via=file` and `READY`. Re-prove on every run with the proof lines below. |
| Render discovery | **Working source; verify ONLINE** | `MT5RemoteBridgeClient.refreshMainBridgeDiscovery()` reads `/bridge/discovery`; requires `status=ONLINE` and a valid `main_bridge_url`. |
| Notifications | **Built, phone proof not yet** | In-app bell/sheet, 7 categories and 5 Android channels exist. Delivery on a physical phone is not proven in CI. |
| `TRADE_ALLOWED` | **Not yet proven as a live order permission** | Current claim is `trade_allowed=false`; the correct result is `TRADE_ALLOWED=NO` and `READY (EA connected, algo trading OFF - enable to trade)`. Do not call this “ready to trade”. |
| ICMARKETS in APK | **Not in APK yet** | The native selector is DERIV, EXNESS, FBS, HFM, XS. ICMARKETS is not a selector row; only the Manual / Custom Server path can carry its exact server text. |
| LIVE | **Not ready** | DEMO is the default. LIVE needs a persistent host, exact REAL login, explicit confirmation and a short-lived lease. Never publish LIVE as ready from CI. |
| Full MT5 Android parity | **Not complete** | Missing: pending-order placement, full SL/TP editing, partial close, Market Depth, mailbox and full news/journal/settings. |

---

## What the app is

DestinedFX is a native Android application built with Kotlin and Jetpack Compose. It combines:

- a deterministic **Analyzer** that shows the actual plan levels, not a confidence number alone;
- a **Bot** that logs in to an owner-hosted MT5 terminal and shows balance, equity, positions and history;
- a **Trade Review** screen that reads real broker trades only;
- an **MT5 Bridge** on Lightning that owns pairing, host state and commands;
- a **DestinedFXTraderEA** that writes a fresh claim file every poll;
- **Render Support** discovery so the phone can find the Lightning Bridge without typing a URL.

The phone never logs in to MT5 directly. The Android app does not own the broker session. The Bridge and EA are separate services on the owner's host.

---

## Design extracted from the frontend

No new palette, font or screen was invented. These values are copied from the Compose source.

### Tokens

| Token | Value | Source |
|---|---|---|
| Background | `#0E1013` | `ui/theme/Color.kt` |
| Surface | `#171A1F` | `Color.kt` |
| Surface variant | `#1F2329` | `Color.kt` |
| Chart background | `#0B0D10` | `Color.kt` |
| Chart grid | `#22262D` | `Color.kt` |
| Border | `#22FFFFFF` | `Color.kt` |
| MT5 blue / ElectricCyan / primary | `#2F7CF6` | `Color.kt` |
| Blue glow | `#5A97F8` | `Color.kt` |
| Profit green | `#26A65B` | `Color.kt` |
| Loss red | `#E5484D` | `Color.kt` |
| Warning amber | `#E08A3C` | `Color.kt` |
| Waiting gold | `#F0B90B` | `Color.kt` |
| Text primary / secondary / muted | `#F2F4F7` / `#9AA3AE` / `#6B7380` | `Color.kt` |
| Login demo blue | `#1976D2` | `bot/MetaTraderBrokerFlow.kt` |
| Broker login surface / variant | `#101010` / `#181818` | `MetaTraderBrokerFlow.kt` |

### Type

| Role | Rule | Source |
|---|---|---|
| UI text | `FontFamily.SansSerif` | `ui/theme/Type.kt` |
| Prices, telemetry, terminal labels | `FontFamily.Monospace` | `Type.kt`; Analyzer/Bot screens |
| Headline | 24sp Bold, 30sp line height | `Type.kt` |
| Title | 18sp Bold / 15sp SemiBold / 13sp SemiBold | `Type.kt` |
| Body | 14sp / 12sp / 11sp Normal | `Type.kt` |
| Labels | 13sp / 11sp / 10sp | `Type.kt` |

### Brand

| Item | Exact text / asset | Source |
|---|---|---|
| App name | `DESTINEDFX` in brand intro; Android label `DestinedFX` | `BrandWelcome.kt`; `res/values/strings.xml` |
| Tagline | `LIVE MARKET INTELLIGENCE` | `BrandWelcome.kt` |
| Brand line | `TRADE SMARTER · SEE THE STRUCTURE · ACT WITH DISCIPLINE` | `BrandWelcome.kt` |
| CTA | `ENTER APP  →` | `BrandWelcome.kt` |
| Logo | `app/src/main/res/drawable/golden_d_emblem.png` | real asset, copied to `docs/readme/golden-d-emblem.png` |

<img src="docs/readme/golden-d-emblem.png" alt="DestinedFX gold D emblem with candlestick and upward arrow" width="84">

The banner uses the same near-black background, MT5 blue, green/red candles, monospace ticker chips and the real emblem. The animated SVG has no JavaScript.

---

## Screens

### Analyzer — real screenshot

<img src="docs/readme/screen-analyzer-real.png" alt="Real DestinedFX Analyzer screenshot showing NO TRADE, CURRENT PRICE, ENTRY, SL, TP1, TP2, R:R, confidence and WHY lines" width="320">

Real 1.0.35 emulator screenshot. The screen is not a confidence-only card: it shows `CURRENT PRICE`, `ENTRY`, `SL`, `TP1`, `TP2` and `R:R`, plus the blocker reason and WHY lines. A WAIT state is labelled `REFERENCE LEVELS — NOT AN ORDER`; reference levels are not tradeable until the blocker clears.

### Bot login — mock built from the current Compose layout

<img src="docs/readme/screen-login-mock.svg" alt="Mock of DestinedFX MT5 login: DESTINEDFX, MetaTrader 5, MT5 account sign-in, Demo/Real, Login, Password, Server, SIGN IN" width="320">

This is a **mock**, not a live account. It follows `MetaTraderBrokerFlow.kt`: `DESTINEDFX`, `MetaTrader 5`, `MT5 account sign-in`, `Account type`, `Demo` / `Real`, `Trade account`, `Login`, `Password`, `Server`, `SIGN IN`, and the line “Login is verified by the paired MT5 terminal. No order is sent during sign-in.”

### Bot after login — real screenshot

<img src="docs/readme/screen-bot-real.png" alt="Real DestinedFX Bot dashboard screenshot: BOT DEMO TRADING, EXNESS DEMO, balance, equity, START/STOP/CONTINUE, TRADE/HISTORY/ACCOUNT, open EURUSD BUY position and NEW ORDER" width="320">

Real 1.0.35 emulator screenshot, with the in-app banner “EMULATOR UI PREVIEW · TEST DATA — NOT A LIVE ACCOUNT”. It is labelled as test data here too. The dashboard shows broker, mode, login, server, `DEMO · MT5 VERIFIED`, equity, balance, `BOT STATUS`, START / STOP / CONTINUE, `TRADE` / `HISTORY` / `ACCOUNT`, balance metrics, open positions with ENTRY / CURRENT / SL / TP1 · 1R / TP2 · BROKER / RISK:REWARD, and `NEW ORDER`.

### Accounts — real screenshot

<img src="docs/readme/screen-accounts-real.png" alt="Real DestinedFX saved accounts screen with FBS MT5 DEMO account and ADD ACCOUNT button" width="320">

Real 1.0.35 emulator screenshot. Saved account row, `DEMO` badge, `ADD ACCOUNT`, and the three-tab bottom bar.

### Screen tour GIF — real screenshots

<img src="docs/readme/screen-tour.gif" alt="Animated GIF cycling the real DestinedFX accounts, Analyzer and Bot screenshots" width="320">

Built from the three real 1.0.35 screenshots. It is a screen tour, not a live trading recording.

### Trade Review — mock built from the current Compose layout

<img src="docs/readme/screen-trade-review-mock.svg" alt="Mock of DestinedFX Trade Review: PAIR, RESULT and DATE filters, REAL BROKER TRADES ONLY, stats, and the empty state No trades yet. Start Bot in Bot tab." width="320">

This is a **mock**, not a live account. It follows `TradeReviewTab.kt`: `PAIR`, `RESULT` (`ALL`, `OPEN`, `CLOSED`), `DATE` (`TODAY`, `7 DAYS`, `ALL LOADED`), `REAL BROKER TRADES ONLY`, stats, and the empty state `No trades yet. Start Bot in Bot tab.` No trade or P/L is invented.

### Notifications — mock built from the current Compose layout

<img src="docs/readme/screen-notifications-mock.svg" alt="Mock of DestinedFX notifications: Notifications, Mark all read, Clear all, empty state, and settings toggles for Trades, Skipped setups, MT5 login, Analyzer signals, news, P/L, System, Sound, Vibration" width="320">

This is a **mock**, not a delivery proof. It follows `NotificationUi.kt`: `Notifications`, `Settings`, `Mark all read`, `Clear all`, the empty-state text, and the category toggles. A physical-phone notification is still required before calling notifications “working”.

---

## How it works

<img src="docs/readme/flow.svg" alt="Animated flow: Phone APK to Render discovery to Lightning Bridge to Wine MT5 to DestinedFXTraderEA, with the claim file returning to the Bridge" width="100%">

```mermaid
flowchart LR
  APK["Phone APK<br/>Kotlin + Compose<br/>Analyzer · Bot · Trade Review"]
  RENDER["Render Support<br/>/bridge/discovery<br/>status=ONLINE"]
  BRIDGE["Lightning Studio<br/>Bridge :8000<br/>FastAPI"]
  MT5["Wine MT5<br/>terminal64.exe"]
  EA["DestinedFXTraderEA<br/>writes destinedfx_claim.json"]
  APK -->|auto-pair, no URL typing| RENDER
  RENDER -->|main_bridge_url| BRIDGE
  BRIDGE -->|login, state, commands| MT5
  MT5 -->|EA heartbeat| EA
  EA -->|claim file every poll| BRIDGE
  BRIDGE -->|/v1/host/state via=file| APK
```

### Pairing

The app pairs on open with no URL field and no tap. It tries the saved Lightning origin first; otherwise Render Support discovery finds the host. The pairing token comes from the Bridge's auto-pairing route over HTTPS. The phone does not send a broker password to Render Support.

### File bridge

MT5 `WebRequest` is blocked under Wine with error 4014. The EA writes `destinedfx_claim.json` every poll. `bridge/file_bridge.py` validates the claim against the profile `drive.sh` wrote before MT5 started, requires a fresh timestamp (15 seconds) and an exact login/server/mode/broker match, then returns the same state shape as `/v1/host/state`. The proof line is `EA_CONNECTED=YES ... via=file`.

### Render discovery

Render Support is a **discovery/health relay only**. It is not the trading Bridge and must not execute trades. `MT5RemoteBridgeClient` calls `/bridge/discovery`, requires `status=ONLINE`, a valid `main_bridge_url` and a Lightning origin, then verifies the Bridge `/health` identity. If discovery is offline, the app fails closed.

---

## Brokers and modes

The native broker selector is exactly these five, in this order:

| Selector row | Connector | DEMO | LIVE | Notes |
|---|---|---|---|---|
| **DERIV** | MT5 terminal | Yes | Gated | Deriv MT5 account; Deriv Options/Multipliers is a separate path. |
| **EXNESS** | MT5 terminal | Yes | Gated | Exact broker-issued server required. |
| **FBS** | MT5 terminal | Yes | Gated | Exact broker-issued server required. |
| **HFM** | MT5 terminal | Yes | Gated | Exact broker-issued server required. |
| **XS** | MT5 terminal | Yes | Gated | Exact broker-issued server required. |
| **ICMARKETS** | Not a native row | — | — | **Not in the APK yet.** Use Manual / Custom Server with the exact ICMarkets server text; do not claim native ICMarkets support. |

`DEMO` is the default. `LIVE` requires a verified REAL account, an explicit typed confirmation and a short-lived lease. The app never silently restores LIVE after restart.

---

## Analyzer

The Analyzer is the first bottom tab. It shows:

- pair chips: `EURUSD`, `GBPUSD`, `USDJPY`, `XAUUSD`, `BTCUSD`, `ETHUSD`, `AUDUSD`, `US30`, `US100`;
- timeframes: `M1`, `M5`, `M15`, `M30`, `H1`, `H4`, `D1`, `W1`, `MN`;
- `CURRENT PRICE`, Bid, Ask and Spread;
- a big `ANALYZE` button;
- the plan card: signal (`BUY` / `SELL` / `NO TRADE`), `CONFIDENCE`, `CURRENT PRICE`, `ENTRY`, `SL`, `TP1`, `TP2`, `R:R`, blocker reason, `WHY` lines, and BUY/SELL ticket buttons when the plan is actionable.

A `WAIT` result still shows reference levels so the screen is not just a confidence number. The card explicitly says `REFERENCE LEVELS — NOT AN ORDER`; those levels are not tradeable until the blocker clears. No sample prices, fake candles or invented trades are used.

---

## Bot: login and after login

### Login

The login page is MT5-style: broker name header, `DESTINEDFX`, `MetaTrader 5`, `MT5 account sign-in`, `Account type` with `Demo` / `Real`, `Trade account`, `Login`, `Password`, `Server` (select or enter the exact server), and `SIGN IN`. The copy is explicit: “Login is verified by the paired MT5 terminal. No order is sent during sign-in.”

### After login

The dashboard is MT5-style, not a generic card app:

- header: `BOT · DEMO TRADING` or `BOT · LIVE TRADING`, broker · mode · login · server, equity and balance;
- status: `● DEMO · MT5 VERIFIED` or `● LIVE · MT5 VERIFIED`, `BOT STATUS: STOPPED/RUNNING/PAUSED`;
- `START`, `STOP`, `CONTINUE`;
- tabs `TRADE`, `HISTORY`, `ACCOUNT`;
- `LIVE TRADING BALANCE`: BALANCE, EQUITY, MARGIN, FREE MARGIN, MARGIN LEVEL, LEVERAGE;
- `OPEN POSITIONS`: symbol · side, lots · BOT/MANUAL, P/L, `ENTRY`, `CURRENT`, `SL`, `TP1 · 1R`, `TP2 · BROKER`, `RISK:REWARD`, `CLOSE #ticket`;
- `NEW ORDER`;
- HISTORY: closed trades, ticket, open/close, comment;
- ACCOUNT: login, server, account mode, broker, currency, leverage, SWITCH ACCOUNT, LOGOUT.

The UI is MT5-style. It is **not** full MT5 Android parity; see the truth table.

---

## Notifications

In-app notifications are real events with real event text, not placeholder copy:

- categories: `Trades`, `Skipped setups (every 15 min)`, `MT5 login & connection`, `Analyzer signals`, `High-impact news`, `Profit / loss`, `System`;
- settings: category toggles plus `Sound` and `Vibration`;
- Android channels: `Trades`, `Terminal and connection`, `Account and ready`, `Errors`, `Risk`;
- events include pairing, account enrolled, worker READY, terminal connected/disconnected/stale heartbeat, trade opened/closed, analyzer signal, LIVE authorized and daily-loss breach;
- the in-app bell shows an unread badge; the sheet supports mark all read, clear all, swipe to delete and tap-to-open.

**Boundary:** the code and channels exist, but delivery has not been proven on a physical phone. The truth table says “phone proof not yet”.

---

## Run on Lightning

Use one command. Do not run manual `uvicorn` and do not use `start_bridge.sh`.

```bash
cd ~/DESTINEDFX-ANALYZER5
git pull --ff-only origin lightning-drive
bash fixes/apply.sh --broker DERIV --mode DEMO
```

`fixes/apply.sh` validates the shell scripts and then calls `drive.sh` with the selected broker and mode. It does not download or overwrite an external patch.

### What a correct run prints

```text
BRIDGE RESTARTED pid=<new> broker=DERIV mode=DEMO claim=<...>/MQL5/Files/destinedfx_claim.json head=<commit>
MT5 LOGGED IN: 202946319 @ Deriv-Demo [DERIV]
MT5_LOGIN=YES login=202946319 server=Deriv-Demo mode=DEMO
EA_ATTACHED=YES reason=...
EA_CONNECTED=YES reason=EA CONNECTED login=202946319 server=Deriv-Demo mode=DEMO broker=DERIV via=file
TRADE_ALLOWED=NO reason=claim trade_allowed=false
READY (EA connected, algo trading OFF - enable to trade)
```

If `trade_allowed=true` in the fresh claim, the last two lines become `TRADE_ALLOWED=YES` and the full `READY` line. Do not type `READY` until the matching proof lines are present.

### Quick health checks

```bash
curl -s http://127.0.0.1:8000/health
curl -s https://destinedfx-managed-bridge.onrender.com/bridge/discovery
```

The first must answer the local Bridge. The second must show `"status":"ONLINE"` and a valid `main_bridge_url`; Render is discovery only.

Never put a broker password, app token, Fernet key or pairing token in a command, README, issue or screenshot.

---

## Operational limits

- **Persistent host:** Lightning Studio is the persistent host for this build. GitHub Codespaces is an ephemeral legacy host; it is not a persistent host and must not be presented as LIVE-ready. A Codespaces restart can lose the terminal and local state.
- **Data unavailable:** when the Bridge, quote feed, account state or EA claim is missing, stale or mismatched, the app shows `DATA_UNAVAILABLE` (or an explicit unavailable/stale state) and does not invent a price, balance, P/L or fill. The Analyzer's WAIT path and the Bot's stale-data labels follow the same rule.
- **No silent fallback:** a missing Render discovery result, expired quote or stale claim fails closed; it is never replaced with sample data.

---

## APK

### Latest signed release

- Release: **v1.0.39** — <https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/tag/v1.0.39>
- Asset: `DestinedFX-1.0.39-release-owner-signed.apk`
- Checksums: `SHA256SUMS.txt`
- Release asset SHA-256: `a035ed2fe43dce9ae725dd4fa08d1fe8822ef8dd4fdaf17335b75cd3204b8ac0`

```bash
curl -L -o DestinedFX-1.0.39-release-owner-signed.apk \
  https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/download/v1.0.39/DestinedFX-1.0.39-release-owner-signed.apk
curl -L -o SHA256SUMS.txt \
  https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/download/v1.0.39/SHA256SUMS.txt
grep 'DestinedFX-1.0.39' SHA256SUMS.txt \
  | awk '{print $1"  DestinedFX-1.0.39-release-owner-signed.apk"}' \
  | sha256sum -c -
adb install -r DestinedFX-1.0.39-release-owner-signed.apk
```

### Debug artifact from the Lightning branch

The latest `lightning-drive` CI run uploads `destinedfx-lightning-debug-apk` (contains `app-debug.apk` and its `.sha256`). It is a **debug** build for DEMO testing, not the owner-signed release. Download it from the latest run on the Actions page, then install the extracted APK.

### Version and signer check

```bash
aapt2 dump badging DestinedFX-1.0.39-release-owner-signed.apk | grep '^package:'
apksigner verify --print-certs DestinedFX-1.0.39-release-owner-signed.apk
```

The package is `com.aistudio.destinedfx.qwvzxp`, version `1.0.39` (versionCode 39).

---

## Design source files

Every design value above was read from these files:

- `app/src/main/java/com/example/ui/theme/Color.kt` — exact color tokens.
- `app/src/main/java/com/example/ui/theme/Type.kt` — Sans/Monospace and type scale.
- `app/src/main/java/com/example/ui/theme/Theme.kt` — dark scheme, shapes, primary/secondary/tertiary.
- `app/src/main/java/com/example/ui/BrandWelcome.kt` — app name, tagline, CTA, logo usage, ticker chips, candle chart.
- `app/src/main/java/com/example/ui/DestinedFXScreen.kt` — exactly three bottom tabs and their labels.
- `app/src/main/java/com/example/ui/DestinedFXBottomBar.kt` — selected tab styling.
- `app/src/main/java/com/example/ui/DestinedFXApp.kt` — header, feed status, screen routing.
- `app/src/main/java/com/example/ui/SimplifiedAnalyzerTab.kt` — pair/timeframe chips, price, plan card, exact level labels.
- `app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt` — Bot state, auto-pair, notifications, dashboard wiring.
- `app/src/main/java/com/example/ui/bot/MetaTraderBrokerFlow.kt` — login page, broker flow, Demo/Real, server, SIGN IN.
- `app/src/main/java/com/example/ui/bot/BotTradingDashboard.kt` — after-login dashboard, TRADE/HISTORY/ACCOUNT.
- `app/src/main/java/com/example/ui/TradeReviewTab.kt` — filters, stats, empty state, real-trades-only rule.
- `app/src/main/java/com/example/ui/autobot/NotificationUi.kt` — notification bell, sheet, categories, toggles.
- `app/src/main/java/com/destinedfx/core/autobot/NotificationCenter.kt` — notification event text and categories.
- `app/src/main/java/com/example/data/trade/BridgeNotificationPoller.kt` — Android channels and Bridge event mapping.
- `app/src/main/java/com/example/data/broker/BrokerLoginSpec.kt` — native broker selector and aliases.
- `app/src/main/java/com/example/data/broker/BrokerDirectory.kt` — five selector brands.
- `app/src/main/java/com/example/data/trade/MT5RemoteBridgeClient.kt` — Render discovery and auto-pair.
- `bridge/file_bridge.py` — EA claim validation and `via=file` state.
- `fixes/apply.sh` — the one-command launcher.
- `drive.sh` — Bridge restart and proof lines.
- `docs/screenshots/01-app-after-login-1.0.35.png`, `02-analyzer-levels-1.0.35.png`, `03-bot-after-login-1.0.35.png` — real screenshots copied into `docs/readme/`.

The top banner is an animated GIF because GitHub strips embedded raster and vector logo references from SVG images; `docs/readme/banner.svg` is kept as the vector source. The flow and diagram SVGs use `<animate>` and `<animateMotion>` only. No JavaScript is used in any SVG. Every image above has alt text.

---

## License

No license has been selected. All rights and licensing choices remain with the repository owner.

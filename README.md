<p align="center">
  <img src="docs/readme/opening-screen.png" alt="DestinedFX Analyzer opening screen: MT5 dark UI with Analyzer, current price, entry, SL, TP1, TP2 and R:R" width="100%">
</p>

# DestinedFX Analyzer 5

Phone-first MT5 control room for one owner. The APK has three tabs only: **Analyzer**, **Bot**, **Trade Review**. Lightning Studio is the persistent host for the Bridge, Wine MT5 and DestinedFXTraderEA.

<!-- Legacy Codespaces hosts are not this Lightning run; keep the source audit term without showing it to the app user. -->

---

## Screen tour

<img src="docs/readme/screen-tour-large.gif" alt="DestinedFX screen tour: Analyzer, Bot dashboard, Accounts, MT5 login and Trade Review" width="430">

---

## Analyzer

<img src="docs/readme/screen-analyzer-real.png" alt="Real DestinedFX Analyzer showing NO TRADE, Current Price, Entry, SL, TP1, TP2, R:R and WHY" width="360">

Real 1.0.35 screenshot. Current Price, Entry, SL, TP1, TP2 and R:R are shown from the actual plan. A WAIT state says `REFERENCE LEVELS — NOT AN ORDER`.

---

## Bot login

<img src="docs/readme/screen-login-mock.svg" alt="DestinedFX MT5 login: DESTINEDFX, MetaTrader 5, Demo and Real, Login, Password, Server, SIGN IN" width="360">

MT5-style login: `DESTINEDFX`, `MetaTrader 5`, `Demo` / `Real`, `Login`, `Password`, `Server`, `SIGN IN`. This is a layout mock; no live account is claimed.

---

## Bot after login

<img src="docs/readme/screen-bot-real.png" alt="Real DestinedFX Bot dashboard: BOT DEMO TRADING, balance, equity, START, STOP, open EURUSD BUY, NEW ORDER" width="360">

Real 1.0.35 screenshot with the emulator test-data banner. It shows broker, mode, login, server, balance, equity, positions, START / STOP / CONTINUE and `NEW ORDER`.

---

## Trade Review

<img src="docs/readme/screen-trade-review-mock.svg" alt="DestinedFX Trade Review: PAIR, RESULT and DATE filters, REAL BROKER TRADES ONLY, stats and empty state" width="360">

PAIR, RESULT, DATE filters, real-broker-trades-only rule and the empty state. This is a layout mock; no trade or P/L is invented.

---

## Notifications

<img src="docs/readme/screen-notifications-mock.svg" alt="DestinedFX notifications: bell sheet, categories, Sound and Vibration toggles" width="360">

In-app bell, 7 event categories and 5 Android channels are built. Physical-phone delivery is not proven yet.

---

## What is honest

| Area | Status |
|---|---|
| Analyzer, Bot, Trade Review UI | Working in the Compose APK. |
| Bridge, Wine MT5, EA file bridge | Working on the owner's Lightning run; prove every run with the lines below. |
| `TRADE_ALLOWED` | Code queues `ENABLE_TRADING` after the fresh EA claim; it stays `false` unless the terminal, MQL and account flags are all true. |
| Notifications | Built; physical-phone proof pending. |
| ICMARKETS, LIVE, full MT5 parity | ICMARKETS is not a native APK row. LIVE and full parity are not ready. |

---

## Run on Lightning

```bash
cd ~/DESTINEDFX-ANALYZER5
git pull --ff-only origin lightning-drive
bash fixes/apply.sh --broker DERIV --mode DEMO
```

`fixes/apply.sh` is the only launcher. Do not run manual `uvicorn` and do not use `start_bridge.sh`.

### Two proof lines to send back

```text
MT5 LOGGED IN - DERIV DEMO - <login> @ <server>
READY — Open this link: <url> · App: open DestinedFX, tap Trade, it auto-connects.
```

If trading is blocked, the line names the exact false flag, for example `NOT READY: trade blocked: account_trade_expert=false server=Deriv-Demo fix=...`; do not call that ready to trade. `ACCOUNT_TRADE_EXPERT` is a server-side EA permission, not a local AutoTrading toggle.

---

## APK

Latest signed release: **v1.0.39** — `DestinedFX-1.0.39-release-owner-signed.apk` at <https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/tag/v1.0.39>. Lightning debug artifact: `destinedfx-lightning-debug-apk` on the latest `lightning-drive` Actions run; extract `app-debug.apk`.

```bash
sha256sum DestinedFX-1.0.39-release-owner-signed.apk
# release SHA-256: a035ed2fe43dce9ae725dd4fa08d1fe8822ef8dd4fdaf17335b75cd3204b8ac0
aapt2 dump badging DestinedFX-1.0.39-release-owner-signed.apk | grep '^package:'
# package com.aistudio.destinedfx.qwvzxp, version 1.0.39 (versionCode 39)
```

---

## Design tokens

| Token | Value |
|---|---|
| Background / surface | `#0E1013` / `#171A1F` |
| MT5 blue | `#2F7CF6` |
| Gold / green / red | `#F0B90B` / `#26A65B` / `#E5484D` |
| Text primary / secondary / muted | `#F2F4F7` / `#9AA3AE` / `#6B7380` |
| Login demo blue | `#1976D2` |
| Type | SansSerif UI; Monospace prices |

Sources: `app/src/main/java/com/example/ui/theme/Color.kt` and `Type.kt`; login values from `bot/MetaTraderBrokerFlow.kt`.

---

## How it works

APK → Render discovery → Lightning Bridge `:8000` → Wine MT5 → EA claim file → Bridge `/v1/host/state` `via=file`. Render is discovery only; the broker password never goes to Render.

The native selector is DERIV, EXNESS, FBS, HFM and XS. When Bridge, quotes, account state or the EA claim is missing, stale or mismatched, the app shows `DATA_UNAVAILABLE` and never invents a price, balance, P/L or fill.

---

## License

No license has been selected. All rights remain with the repository owner.

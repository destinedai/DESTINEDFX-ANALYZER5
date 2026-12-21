# DestinedFX

<p align="center">
  <img src="docs/destinedfx-demo.svg" alt="DestinedFX Analyzer, Bot and Trade Review animated demo" width="100%">
</p>

<p align="center">
  <b>SMC/ICT Analyzer + MT5 Bot in one Android app.</b><br>
  Three tabs only: <b>Analyzer</b> · <b>Bot</b> · <b>Trade Review</b>
</p>

---

## Status (2026-12-21)

- **Latest published release: v1.0.58** (owner-signed APK).
- **v1.0.59 pushed, CI green, ready for owner tag** on `lightning-drive` (`88536c5`).
- **Analyzer: OK and frozen** — simple face below, no further changes.
- **Bot terminal:** moved to InstaBox Linux (4 vCPU / 8 GiB / 20 GiB); Bridge running, Deriv MT5 terminal installed.
- **Honest limit:** Bot login round-trip is **not yet live-proven** on phone (contract-verified, terminal login proof pending). No fake claims.

## Analyzer (frozen)

Symbol selector + timeframe chips + strategy chips with own %, big
TradingView-style chart, live price LIVE, one ANALYZE button, compact
result: BUY/SELL, confidence %, Entry, SL, TP1, TP2, R:R, one short reason.
SMC/ICT only — BOS, CHoCH, liquidity sweep, FVG, Order Block, OTE,
premium/discount, killzone. No indicator strategies. Biquote direct data,
independent of Bot login.

## Bot

- Broker selector: **FBS · Exness · HFM · Deriv** × **DEMO / LIVE** (8 combos)
- Server auto-selected from catalog, editable via dropdown only
- MT5 login, password show/hide, one SIGN IN button, exact human errors
- Dashboard: QUOTES / CHART / TRADE / HISTORY / ACCOUNT, real balance /
  equity / margin from terminal snapshot — no placeholders
- Big **START BOT / STOP BOT**: market scanner scans, picks a suitable
  pair for the selected strategy/risk/lot, and trades; Running · Scanning
  with exact wait reason when no setup

## Trade Review

Real closed trades only — P/L, win rate, share/CSV export, empty state if none.

## Install

**[Download DestinedFX APK](https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/latest)**

## How it works

APK → Render discovery → Bridge → Wine MT5 → DestinedFXTraderEA.
Render is discovery only; broker passwords never go to Render.
Terminal cycles are handled with silent reconnect and auto-recovery.

## License

No license has been selected. All rights remain with the repository owner.

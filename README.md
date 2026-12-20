# DestinedFX

<p align="center">
  <img src="docs/destinedfx-demo.svg" alt="DestinedFX Analyzer and MT5 Bot demo" width="360">
</p>

<p align="center">
  <b>SMC/ICT Analyzer + MT5 Bot in one Android app.</b><br>
  Three tabs only: <b>Analyzer</b> · <b>Bot</b> · <b>Trade Review</b>
</p>

---

## Analyzer

One live chart, SMC/ICT only — no indicator strategies.

- Structure HH/HL/LH/LL, BOS, CHoCH, liquidity sweep, inducement
- FVG, Order Block, breaker/mitigation, premium/discount, OTE, retest
- Killzone/session, HTF bias + LTF entry
- Valid setup: Bias, Current Price, Entry, SL, TP1, TP2, R:R, Confidence
- No setup: clear WAIT reason
- Zones and Entry/SL/TP drawn on the chart; card price = chart price = live quote
- Symbols: major FX, XAUUSD, BTCUSD, Volatility indices and broker Market Watch

## Bot

MT5 Android-style flow, DestinedFX branding.

- Open a demo account / Open a live account, search for your broker, saved accounts
- 4 brokers × Demo/Live: **FBS · Exness · HFM · Deriv**
- Login ID, password (show/hide), real server dropdown, SIGN IN
- After login: **QUOTES / CHART / TRADE / HISTORY / ACCOUNT**
- Big **START BOT / STOP BOT** with strategy, symbol, risk and lot selectors
- Notifications on login, bot start/stop, trade open/close and profit/loss

## Trade Review

Real closed trades only — profit/loss, win rate, share and CSV export.
Empty state when there are no trades. No fake data anywhere in the app.

## Install

Latest owner-signed release APK:

**[Download DestinedFX APK](https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/latest)**

## How it works

APK → Render discovery → Lightning Bridge → Wine MT5 → DestinedFXTraderEA.
Render is discovery only; broker passwords never go to Render.
When the terminal is temporarily off, the app reconnects silently and
recovers automatically — account, positions and settings stay safe.

## License

No license has been selected. All rights remain with the repository owner.
